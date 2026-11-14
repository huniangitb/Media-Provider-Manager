# FUSE 事件联动 —— 跨项目接口约定（Fuse-Proxy ⇄ Media-Provider-Manager）

> 状态：**接口冻结 v6**（2026-11-14；五条通道语义 + 双向红线齐备）。实现进度：Fuse-Proxy P1 已落地（daemon 侧 `nsp_fs_events`/`nsp_fs_query`）；MPM 侧 **P2a/P2b/P3 已实现并真机验证**，P4 待做。
> 关联：config-broadcast.md（injector 配置广播，已接通；**只承载低频控制面**）
> 变更：v5 → v6 补三项（新增事件类型 `media_refresh`——FUSE 侧主动要求补扫；QUERY 响应加 `scope`/`rule` 归因，`rule=allow` 时对端不得用本地规则覆盖；层内次序明确为 `ALLOW > HIDE`，作用域次序不变）；v4 → v5 补两项（`write_denied` 带 `spath`；QUERY 请求入参改为**绝对 `spath`**，消除多用户/工作资料歧义）；v3 → v4 并入 MPM 复核的四项缺口（`uid` 语义、`busy`、`src_spath`、SEQPACKET 细节）；v2 → v3 采纳了 `spath`/`vol` 字段、SEQPACKET 查询通道、线程红线、里程碑拆分（P2a/P2b）、`reason` 枚举、`exists` 缓存 TTL、RO 优先于 REDIRECT。

---

## 1. 为什么必须联动

Android 原生 /storage/emulated 由 MediaProvider 自己当 FUSE 服务端（fuse-d / fuse-passthrough），文件视图与媒体索引同进程天然同步。Fuse-Proxy 替换了这一层，于是两个视图不同步：应用写入经我们落到 backing（可能被 REDIRECT 到别处，也可能被 RO 拒绝），MediaProvider 从没见过这次写入，只能等应用显式 scanFile 或 idle 维护扫描。

| 场景 | 现象 | 根因 |
|---|---|---|
| RO /Pictures | 目标应用保存超时；相册刷新异常慢 | 应用保存后 scan(/Pictures/x.jpg) 得到不存在 → 返回空 → 等 idle 扫描 |
| REDIRECT /相册 /DCIM/ | 文件已落盘，相册不出现 | 应用扫虚拟路径，MediaProvider 视图里没有该文件 |
| 任意经 Fuse-Proxy 的写入 | 过一阵才进相册 | 缺一次主动扫描 |

**已排除**：不是我们的时延问题（单次 IO 贡献 0；RO 拒绝 p50 25.9µs 比放行 62.7µs 更快；350 条规则只加约 6µs）。**RO 优先于 REDIRECT**：同一路径两者同时命中时，写被 RO 拒绝即无文件可扫，MPM 不得再扫。

---

## 2. 分工

| | Fuse-Proxy | Media-Provider-Manager |
|---|---|---|
| 事实 | 谁（uid/包名）对哪条**虚拟路径**做了什么、落到哪条**真实路径**、是否被拒 | 媒体库有哪些行、扫描进行中、scanFile 被谁调用 |
| 职责 | 提供事实（事件 + 同步查询），不做媒体语义 | 决定扫不扫、扫哪条、去抖、限速 |
| 明确不做 | 不 fork+exec content call、不内置 MediaStore 语义、**QUERY 处理器绝不回调 MediaProvider** | 不复刻 FUSE 规则语义（规则含变量/通配/多层作用域，复刻必然漂移） |

---

## 3. 接口 A：事件通道 nsp_fs_events（推送面）

- 传输：AF_UNIX / SOCK_DGRAM / 抽象命名空间 nsp_fs_events；服务端 = fuse_daemon（root）。
- 订阅：客户端 bind 自己的抽象地址并发送 request（见下）；服务端据此回推（DGRAM 无连接，地址必须显式携带）。
- SO_PEERCRED 白名单（root / system / media_rw / 显式配置 uid），其余忽略。**它校验的是「通道对端是不是 MPM」，不是被查询应用的身份**：事件里的 uid/pkg 由 daemon 自行解析（它掌握写入方），与 QUERY 请求里的 uid 来源不同，二者不可混用。心跳 ping 每 5s，客户端 15s 无心跳视为断线并重订。
- 帧：NDJSON 单行，≤1KB。

    {"cmd":"SUBSCRIBE","reply":"nsp_fs_events.<pid>.<rand>","filter":{"types":["write_done"]}}

    {"v":1,"seq":10231,"ts":1761971234567,"type":"write_done","vol":"external_primary","uid":10337,"pkg":"com.larus.nova","op":"create","vpath":"/Pictures/a.jpg","spath":"/storage/emulated/0/Pictures/a.jpg","rpath":"/data/media/0/Pictures/a.jpg"}
    {"v":1,"seq":10232,"ts":1761971234601,"type":"write_done","vol":"external_primary","uid":10337,"pkg":"com.larus.nova","op":"rename","vpath":"/Pictures/a.jpg","spath":"/storage/emulated/0/Pictures/a.jpg","rpath":"/data/media/0/Pictures/a.jpg","src_vpath":"/Pictures/.tmp/a.jpg","src_spath":"/storage/emulated/0/Pictures/.tmp/a.jpg"}
    {"v":1,"seq":10233,"ts":1761971234902,"type":"write_denied","vol":"external_primary","uid":10337,"pkg":"com.larus.nova","op":"create","vpath":"/Pictures/b.jpg","spath":"/storage/emulated/0/Pictures/b.jpg","errno":"EROFS"}
    {"v":1,"seq":10234,"ts":1761971235500,"type":"ping","dropped":0}

| 字段 | 说明 |
|---|---|
| v | 协议版本 1 |
| seq | 服务端单调递增（消费端据跳变判丢帧） |
| vol | 卷标识：external_primary / <XXXX-XXXX>（多用户与外置卷必需） |
| type | write_done / write_denied / media_refresh / ping |
| op | create / mkdir / rename / close_write |
| vpath | 应用看到的路径（相对 /storage/emulated/<user>） |
| **spath** | **存储视图路径（/storage/emulated/<user>/...）——喂扫描的唯一正确路径域** |
| rpath | 真实落盘路径（/data/media/<user>/...），**仅供诊断/对齐**，不得直接喂扫描 |
| errno | 仅 write_denied：EROFS / ENOENT / EPERM / EACCES |
| _（write_denied 的 spath）_ | 仍然给出：**本应落到的存储视图路径**（写被拒时文件不存在，但 MPM 要用它把「保存被拒」提示定位到目录） |
| dropped | 仅 ping：自上次心跳以来因队列满丢弃的事件数 |
| reason | 仅 media_refresh：`redirect_write`（写落点被 REDIRECT/沙盒改写）/ `ftp_upload`（后端模块上传收尾完成） |
| media | 仅 media_refresh：`image` / `audio` / `video`（按落点扩展名判定；非媒体扩展名**整条不发**） |

**`media_refresh`（v6）：由 FUSE 侧主动要求「补一次扫描」**，语义与 `write_done` 不同——后者只说「有人写过这个路径」，前者说「这个落点现在需要立刻进媒体库」。因此它**不带 `op`**，带 `reason` 与 `media`，三域路径同义（`spath` 才是喂扫描的路径域，`rpath` 仅诊断）。两处触发：写操作落点被改写（落点 ≠ 默认真实路径）时在 `write_done` 之后追发一条；后端（FTP）写意图句柄的 FLUSH/FSYNC 收尾成功后发一条（后端内容不产生本地 `write` 事件，没有别的时机）。订阅需在 `filter.types` 里显式列 `media_refresh`——不列就只收旧两类（新类型不会让旧订阅者出错），列了空过滤（`types` 为空）仍按「全收」处理。合并键是「类型 + 路径」：同一路径的 `write_done` 与 `media_refresh` 是两条，不互相覆盖。
**生产端承诺（可测）**：默认 OFF（[GLOBAL] FUSE_EVENTS ON）；无订阅者零开销（一次 atomic 读即返回）；IO 路径绝不阻塞（有界环形队列 4096，独立线程 drain，满则丢最旧并累加 dropped）；200ms 内同 vpath 合并为最后一条（rename 的 src/dst 各成条）；不持久化，重启后 seq 归零由 ping 重新对齐。**事件线程与 QUERY 线程分离**（事件可丢、查询不可丢）。

---

## 4. 接口 B：同步查询 QUERY（拉取面，比事件更关键）

规则含变量/通配/多层作用域 + 远程配置默认不同步 ⇒ 翻译权必须留在 daemon（唯一真相源）。

- 传输：AF_UNIX / **SOCK_SEQPACKET** / 抽象命名空间 nsp_fs_query（天然请求/响应配对，SO_PEERCRED 可校验对端；免去 DGRAM 的回复地址与 seq 多路复用）。
- 实现细节（不写清必踩）：① 客户端必须 `send(..., MSG_NOSIGNAL)`，否则对端关闭时 SIGPIPE 会杀掉 MediaProvider；② **每线程一条连接**（懒创建，上限 4–8），daemon 侧 accept 循环按连接起线程并限制 accept 数/读缓冲，避免共享连接导致的响应交错与 fd 耗尽；③ 断线（ECONNRESET/EPIPE）指数退避重连 100ms→2s（上限 5s），重连期走降级。
- 请求：{"cmd":"QUERY","v":1,"spath":"/storage/emulated/0/Pictures/a.jpg","uid":10337,"seq":7}
  **入参用绝对 `spath`（存储视图），不用相对 `vpath`**：MPM 从 `scan_file` 拿到的本来就是绝对路径；相对路径需要额外的 `user`/`vol` 上下文才能定位用户，工作资料（如 `/storage/emulated/10/...`）下极易解析到错用户。相对 `vpath` 只用于事件（daemon 已知道写入方上下文）。
  **uid 是发起应用（scan_file 的调用方）的 uid**：优先取 MediaProvider 的 mCallingIdentity.getUid()，取不到退 Binder.getCallingUid()（FUSE 线程上为自己的 uid，必须用 isFuseThread 挡住）。daemon 侧 SO_PEERCRED 只用于白名单校验，通过后**信任请求里的 uid**。
- 响应：{"v":1,"seq":7,"ok":1,"exists":1,"denied":0,"reason":"redirect","scope":"app","rule":"redirect","spath":"/storage/emulated/0/DCIM/a.jpg","rpath":"/data/media/0/DCIM/a.jpg","vol":"external_primary"}

| 响应组合 | 含义 | MPM 动作 |
|---|---|---|
| ok=1, exists=1, denied=0 | 正常翻译 | 改写为 spath 扫描 |
| ok=1, exists=1, denied=1 | 该 uid 访问不到（reason 说明） | **不扫**，只记录 |
| ok=1, exists=0 | 翻译成功但文件不存在 | 原样 proceed()（不伪造成功） |
| ok=0 | daemon 不认识该路径/规则未命中 | 原样 proceed() |
| ok=1, denied=1, exists=0 | 访问被拒且文件确实不存在 | 不扫，只记录（可与「RO 拦住写」区分） |
| **busy=1** | daemon 查询队列拥塞（不得复用 ok=0） | 降级本地翻译 + 计入熔断计数 |
| 超时/无回复/socket 错 | 通道不可用 | 本地规则降级 + 存在性检查，并计入熔断 |

reason **枚举化**：none | redirect | ro | hide | isolation | sandbox。vol 与事件同名同义。

**`scope`/`rule`（v6）：这条结论由谁裁决**。`reason` 说「表现成什么」，这两个字段说「是谁让它这样」，二者互补：`ALLOW` 与 `REDIRECT` 在 `is_redirect`/`reason` 上都表现为落点改写，只有 `rule` 能把「放行到自身真实路径」与「改写到别处」分开。

| 字段 | 取值 | 说明 |
|---|---|---|
| scope | app / cat / global / none | 给出结论的规则作用域；`none` = 无规则命中（直通）、沙盒、跨应用隔离、内建隐藏等无作用域声明的情形 |
| rule | allow / hide / ro / redirect / sandbox / isolation / none | 规则类别。`allow` = 用户点名放行（落点就是自身真实路径，`spath` 与请求同路径）；`isolation` = 跨应用隔离（默认边界，不是用户规则） |

**`rule=allow` 的消费口径（本版新增的硬约定）**：daemon 已明确放行这条路径时，MPM **不得**再用本地模板的 HIDE/RO 规则覆盖它——这正是「规则真值以 FUSE 侧为主」在跨进程上的落点，也是配置不同步窗口里唯一的正确取向（本地模板可能陈旧，daemon 的是即时真值）。旧 daemon 的响应里没有这两个字段，解析为空串，按未知处理时**维持原判定顺序**（不得因此放行）。

**rename 的旧行清理**：事件带 src_vpath/src_spath；MPM 对 op=rename **扫目标父目录**（目录扫描会清掉该目录下失效行），否则旧路径留成幽灵条目/裂图。

**性能与线程契约**：daemon 侧 p99 < 300µs（含查询队列等待；纯内存规则解析），**不在 QUERY 里做阻塞 IO**；exists 用 lstat + ≤200ms TTL 缓存，且 write_done 时失效（否则「刚写完立刻扫」会拿到 exists=0 而漏扫）。

---

## 5. 双方红线（不可协商）

**MPM 侧（QUERY 在 MediaProvider binder 线程上被同步调用）**

| # | 红线 | 违反后果 |
|---|---|---|
| R1 | 硬超时 ≤2ms，超时立即 fail-open 原样 proceed() | binder 线程池耗尽 → 全系统媒体查询卡死 |
| R2 | 同线程不重试；**连续超时** 5 次/30s 熔断（ok=0 是正常响应，不计入），熔断期走降级 | 每次 scan 白等 2ms |
| R3 | 禁止在 FUSE 线程调用（chain.isFuseThread 探测） | 与 daemon 互等自锁 |
| R4 | 不持有内部缓存锁时发起 QUERY | 超时路径放大锁持有时间 |
| R5 | 不在 provider 构造/attachInfo 早期调用 | 启动期崩溃、exists 无意义 |
| R6 | 收到 `rule=allow` 时**不得**用本地模板规则改写；旧 daemon 无该字段时维持原判定顺序 | 陈旧模板把已放行的路径改写到别处，文件在应用侧「消失」 |
| R7 | `media_refresh` 走**即时**投递，不排队等去抖窗口（同一路径仍可合并） | 落盘后补扫延迟到「下一次窗口」，「快速更新」名存实亡 |

**Fuse-Proxy 侧**

| # | 红线 |
|---|---|
| F1 | QUERY 处理器**绝不回调 MediaProvider**（不许 binder / content call），否则形成环 |
| F2 | QUERY 与事件走不同线程/不同队列；事件可丢、查询排队不可无限增长——**队列满回 busy=1，不得复用 ok=0** |
| F3 | 事件发布绝不阻塞 IO 路径；无订阅者零开销 |
| F4 | 不改写、不缓存 MediaProvider 语义（只答「这条路径是什么、在不在、能不能看」） |
| F5 | `media_refresh` 只表达「需要补扫」，**不**代替 MediaProvider 的鉴权/索引；非媒体扩展名不发；无活订阅者不入队 | 变成事实上的旁路扫描入口 |

**hook 落点（MPM）**：捕获层 hook MediaProvider.call(String,String,Bundle) 拿原始 vpath 与 callingPkg；**改写放在更内层的扫描入口**（scanFile(File)/scanFileInternal），即权限与归属校验之后——否则可能被 _owner_package_name/verifyCallingPackage 拒（设备实测确认后再决定是否退化为单层）。

---

## 6. 验收标准

**Fuse-Proxy 侧（可脱离设备）**

1. SUBSCRIBE 后写入 /Pictures/a.jpg → 一条 write_done，vpath/spath/rpath 三者自洽（REDIRECT 时 spath != vpath）；
2. RO 拒绝 → write_denied{errno:"EROFS"}；
3. 开关 ON 但无订阅者：FUSE IO 延迟与关闭时差 <2%；
4. 10k 写风暴：IO 不阻塞、内存有界、ping.dropped 正确；
5. QUERY p99 <300µs；ok/exists/denied/reason 五类响应与 daemon 实际行为逐条一致；exists 缓存 TTL 与 write_done 失效可复现（写完立刻查必须 exists=1）；
6. ok=0（无规则/不认识）与 denied=1 不得混淆。
7. 同一作用域内 `ALLOW` 与 `HIDE` 命中同一路径 → 放行生效（`test_rules.py` 3a/3b 端到端 + `同层次序` 四例）；仅写 `HIDE` 时照旧隐藏。
8. `media_refresh`：改写落点的写 → `write_done` 后紧跟一条 `media_refresh{reason=redirect_write,media=image}`；非媒体扩展名整条不发；`filter.types` 不含它时收不到。
9. QUERY 响应的 `scope`/`rule` 与 daemon 实际裁决逐条一致（`test_fw_events.py` 153 项含 allow/hide/ro/redirect/sandbox/isolation 六档归因）。

**联动后真机**

1. RO /Pictures：保存后相册 2 秒内出现（当前分钟级）；
2. REDIRECT：保存后立即出现，且 **_data 只有一行**（content query --where "_data LIKE '%a.jpg'" 计数为 1，不产生重复 media 行）；
3. rename 后旧路径不残留幽灵条目（扫目标父目录，`_data` 计数正确）；`busy=1` 与 `ok=0` 在设置页/日志里可区分；
4. 未启用开关/未装 MPM：行为与现状一致（无扫描抖动，MediaProvider CPU 与基线 139µs/query 同量级）；
5. kill fuse_daemon：MPM 不崩溃、不刷日志、自动重连；熔断打开后扫描延迟回到无 hook 水平且设置页可见「已降级」；
6. 工作资料（user 10）中的应用保存图片：相册在**对应用户**下 2 秒内出现，且不落到 user 0（`spath` 绝对入参的直接验收）。

**2026-11-01 真机验收（OPD2404 / Android 16 / Fuse-Proxy P1 + MPM beta12）**

| # | 结论 | 证据 |
|---|---|---|
| 1 | ⚠️ 按语义改写后通过 | RO 目录内写入被 daemon 拒绝（注入应用命名空间写 `/storage/emulated/0/DCIM/ROTest/ro_ghost.jpg` → exit=1），媒体库无对应行；RO 下「保存」本身不会发生，原表述按「写入被拒 + 无幽灵行」验收。root 直接写会绕过 RO（已知限制）。 |
| 2 | ✅ | 写 `/Pictures/p4_ghost_1.jpg` → 实际落 `/DCIM/P4Test` → 2~3s 入库，日志 `scan(query_redirect)`，`_data LIKE '%p4_ghost_1%'` 计数 = 1 |
| 3 | ✅ | `p4_ghost_1 → p4_ghost_3` 改名后日志 `scan parent(rename): .../DCIM/P4Test`，旧行消失、新行入库；`busy=1` 与 `ok=0` 在 `ScanQuery` 日志 reason 中可区分 |
| 4 | ✅ | 关闭「改写媒体扫描路径」「事件补扫」并重启 MediaProvider：sys.log 不再出现新的「事件订阅已登记」，写文件不产生任何补扫日志；20 次 query 的 MediaProvider CPU = 6 ticks，与开启时相同 |
| 5 | ✅ | `kill -9 fuse_daemon`：MediaProvider 进程不变、无 FATAL、无刷屏，daemon 重启后自动重新登记订阅；短暂冻结 daemon 触发熔断 → 日志 `ScanQuery: channel unavailable (timeout) 5x, degrading to local rules for 30000ms`，设置页「FUSE 查询通道」显示「已降级（20 秒）」，冷却后恢复「可用」 |
| 6 | N/A | 本机 `pm list users` 只有 user 0（无工作资料） |

**验收中发现的环境问题（Fuse-Proxy，非 MPM）**：daemon 崩溃恢复后，**已经在运行**的被注入应用其 `/storage/emulated` 没有重新 bind 到 `/mnt/nsp_global`（injector 仍打印「FUSE 崩溃恢复重挂完成」），表现为该应用写入不再重定向、也不产生 FUSE 事件；重启该应用进程即恢复。需在 injector 恢复路径里对已运行目标重新执行绑定。

---

## 7. 里程碑（v3 修正依赖关系）

| 阶段 | 内容 | 依赖 | 归属 |
|---|---|---|---|
| P0 | 接口冻结（本文 v3） | — | 双方 |
| **P2a** ✅ | ScanHooker 骨架：捕获 + 内层改写 + **本地规则翻译降级** + 重入保护 + 开关/设置页 | 无（可独立先上线） | MPM（已上线 437c49d） |
| P1 ✅ | nsp_fs_events + nsp_fs_query + write_done/write_denied（默认 OFF） | — | Fuse-Proxy（已落地） |
| P2b ✅ | QUERY 翻译接入（2ms 超时 + 熔断 + 降级；native 每线程连接/退避重连/`MSG_NOSIGNAL`） | P1 | MPM（已实现并真机验证） |
| P3 ✅ | 事件订阅 + 按目录去抖（2s）+ 全局限速（≤4 次/秒）+ `write_denied` 记录 + `rename` 源目录清理 + QUERY 结果缓存 | P1 | MPM（已实现并真机验证） |
| **P4** ✅ | 真机验收（§6 全部；#1 按语义改写为「写入被拒 + 无幽灵行」，#6 本机无工作资料） | P2a/P2b/P3 | 双方（2026-11-01 OPD2404 验收） |

> v2 曾写「P2 可独立先上线」——不成立：QUERY 依赖 P1。可独立先上的是 **P2a 的本地翻译骨架**。

---

## 8. 已决事项（v2 §8 三问的答复）

1. **MPM 是否已有 scanFile hook 点**：没有（只 hook queryInternal/insertFile/deleteInternal）；按 §5 两层方案落点，工作量约 1~2 天（含设备验证归属校验）。
2. **MPM 能否连抽象 UDS**：能，app/src/main/jni/nsp_bridge.c 已有 DGRAM + poll + 重连实现，新通道复制一份并加请求/响应封装（LocalSocket 不支持抽象地址，故继续走 JNI）。
3. **是否需要按包名/时间过滤**：初期不需要，按 type 过滤足够；按 pkg 过滤会让包名映射出现两份真相。更值得的是 vol 与 spath（本条已生效）。

---

*接口一经冻结，两侧改动须同步更新本文件并各自记 CHANGELOG；冲突处以本文 v3 为准。*
