# FUSE 事件联动 —— MPM 侧评估（对齐接口冻结 v5）

> 评估对象：[`FUSE-EVENTS.md`](./FUSE-EVENTS.md) **v5（接口冻结）**
> 评估基准：本仓库 `migrate-libxposed-api` 分支（libxposed API 102，hook 已真机验证 + 支持热加载）
> 修订：v1（初评，建议独立通道）→ v2（独立通道 + QUERY，重写）→ v3（复核版）→ v4（并入 4 项缺口）→ **v5（本次）**：最后 2 项提议（`write_denied` 的 `spath`、QUERY 绝对 `spath` 入参）已并入，接口层无遗留，本文转为实现清单。
> 关联文档完成后进入实现：P2a（`ScanHooker` 骨架，无外部依赖）。
> 关联：[`config-broadcast.md`](./config-broadcast.md)

---

## 0. 复核结论

| 项 | 结论 |
|---|---|
| 接口可行性 | **通过**。v4 冻结的两条通道（`nsp_fs_events` 推送面 / `nsp_fs_query` 拉取面）与 MPM 现有能力匹配，无需改动已上线的 hook 结构 |
| 已被 v3 采纳 | `spath`/`vol` 字段、`SOCK_SEQPACKET` 查询通道、MPM/Fuse-Proxy 双向红线（R1–R5 / F1–F4）、`reason` 枚举、`exists` TTL≤200ms 且 `write_done` 失效、RO 优先于 REDIRECT、里程碑拆 P2a/P2b、两层 hook 落点、§8 三问答复 |
| 已被 v4 采纳（本次复核） | ① `QUERY` 的 `uid` 是**发起应用**的身份、`SO_PEERCRED` 只校验通道对端；② `busy=1` 与 `ok=0` 分离（F2 + 响应表）；③ `src_spath` + rename 扫目标父目录；④ SEQPACKET 实现细节（`MSG_NOSIGNAL`、每线程连接、退避重连、accept 上限）；⑤ 熔断只计连续超时；⑥ `denied=1 && exists=0` 组合行 |
| 已被 v5 采纳（最后 2 项） | ① `write_denied` 补 `spath`（本应落到的存储视图路径，用于提示定位，§3.2）；② **QUERY 请求入参改为绝对 `spath`**，相对 `vpath` 只用于事件（多用户/工作资料不再有歧义，§4.10） |
| 接口层遗留 | **无**。后续只做实现（P2a → P2b → P3 → P4） |
| 本仓库实现侧注意 | 热加载后 native 通道要能重建/静默降级（实测过旧 APK 路径替换导致 `UnsatisfiedLinkError`）；调用方 uid 需新增 `Chain.callingUid` 扩展（与 `callingPackage` 同源读 `mCallingIdentity`） |
| 最大落地风险 | 改写路径后过不了 MediaProvider 的归属校验（`_owner_package_name`/`verifyCallingPackage`）——P2a 的第一步就该做设备实测，而不是先写完再验 |
| 工期修正 | v3 §8 说 native「复制一份 DGRAM 实现」：`SEQPACKET` 需要 `connect`/重连/`MSG_NOSIGNAL`，**不是复制改名**，P2b 的 native 部分按 3~4 天估（含设备联调） |

---

## 1. 版本演进对照（v1 → v4，便于回溯）

| 结论 | v1 评估 | v2 | v3（冻结） |
|---|---|---|---|
| 事件通道 | 建议独立 UDS | 已采纳 | 已冻结（`nsp_fs_events`，DGRAM + `reply` 地址） |
| 路径翻译 | 本地规则翻译（B1），**不需要反向查询** | 改为 daemon 权威 QUERY；本地翻译降级 | 已冻结（`nsp_fs_query`，SEQPACKET） |
| 路径域 | 必须给存储视图路径 | 未采纳 | **已采纳**（`spath` 为喂扫描的唯一路径域） |
| 线程红线 | 未展开 | 新增 R1–R6 | 已采纳 R1–R5，并加 F1–F4 |
| 里程碑 | B1 独立先上线 | 纠正「P2 可独立先上线」 | 已拆 P2a / P2b |
| 归属校验 | 建议 hook `call` 单层 | 提出两层 hook | 已采纳（设备实测后再定是否退化） |

> **v4（当前冻结版）**额外并入：`uid` 语义（请求 uid = 发起应用，`SO_PEERCRED` 只校验通道）、`busy=1`、`src_spath` + rename 扫父目录、SEQPACKET 实现细节（`MSG_NOSIGNAL`/每线程连接/退避重连/accept 上限）、熔断仅计连续超时、`denied=1 && exists=0`。

---

## 2. 与本仓库现状的事实核查

| 能力 | 现状 | 位置 |
|---|---|---|
| 规则模型（redirect / RO / filter / allow / sandbox，按调用应用作用域） | ✅ | `app/src/main/java/me/gm/cleaner/plugin/model/Template.kt` |
| 虚拟→真实路径翻译（最长前缀 + 目录边界 + 大小写不敏感，带缓存） | ✅ | 同上：`resolveRedirect(path)` / `resolveRedirect(applicableTemplates, path)` / `resolvedRulePathCache` |
| 反向映射（真实→虚拟，查询侧回显） | ✅ | 同上：`reverseRedirectMappings(...)` + `model/PathMapping.kt` |
| 规则来源（injector 配置广播 `SUBSCRIBE` + 重连） | ✅（远程自动同步**可选，默认关**） | `app/src/main/jni/nsp_bridge.c`、`ConfigSubscriptionManager.kt`、`RemoteConfigFetcher` |
| 抽象命名空间 UDS 客户端 | ✅ DGRAM（`nsp_bridge.c`）；SEQPACKET **需新写** | 同上 |
| MediaProvider 实例（进程内调 @hide） | ✅ | `xposed/hooker/MediaProviderHooker.kt` |
| 调用方包名 | ✅ | 同上：`Chain.callingPackage`（读 `mCallingIdentity` ThreadLocal → `getPackageName()`） |
| 调用方 **uid** | ⚠️ 尚未取 | 同源：`mCallingIdentity` 的 `getUid()`/`uid`；回退 `android.os.Binder.getCallingUid()`（见 §4.8） |
| FUSE 线程判定 | ✅ | 同上：`Chain.isFuseThread`（`ThreadLocal` 缓存 + `MediaProvider.isFuseThread()` 反射兜底） |
| 重入保护范式 | ✅ | `xposed/hooker/FileHooker.kt`：`ThreadLocal.withInitial { false }` |
| ManagerService 生命周期 | ✅ API 102 热加载（`onHotReloading`/`replaceHook`，`ServiceHolder` 惰性重建） | `xposed/XposedInit.kt`、`xposed/ServiceHolder.kt` |
| **scan hook** | ❌ 完全没有（只 hook `queryInternal`/`insertFile`/`deleteInternal`） | — |
| **FUSE 事件/查询消费** | ❌ 不存在 | — |

### 2.1 关键现状：规则快照可能过期

「远程配置自动同步」默认关闭 ⇒ 本地 `Template` 可能与 daemon 当前规则不同步。这是 v3 把翻译权交给 daemon 的根本理由，也是本地降级路径必须标注「规则可能过期」的原因。

### 2.2 两层 hook（v3 §5 已冻结，执行时仍需先验证）

`MediaScannerConnection.scanFile` / `MediaStore.scanFile` / `content call --method scan_file` 最终都进 `MediaProvider.call(method="scan_file", arg=<path>, extras)`。在 `call` 里改写参数的风险：dispatch 后会做「调用方 vs 路径归属」校验（`_owner_package_name`/`verifyCallingPackage`），把 `/Pictures/a.jpg` 改成 `/DCIM/a.jpg` 可能被拒。故：**捕获在 `call`、改写在 `scanFile(File)`/`scanFileInternal` 等内层入口**。

设备上要在这一步之前确认三件事（0.5 天）：① 改写后扫描是否真的入库；② 是否抛 `SecurityException`；③ `_data` 是否只有一行（不产生重复 media 行）。确认不满足才回退单层方案。

---

## 3. 事件面复核（v3 §3）

3.1 **已冻结项无异议**：DGRAM + 客户端 `bind` 抽象地址 + `reply` 字段、`SO_PEERCRED` 白名单、5s ping / 15s 重订、NDJSON ≤1KB、`vol`/`vpath`/`spath`/`rpath` 四元路径语义、生产端 5 条承诺。

3.2 **`write_denied` 的字段缺口**：示例里只有 `vpath`，没有 `spath`。MPM 对 `write_denied` 不扫描（v3 已定），但若要做「保存被拒绝」提示与记录，建议补 `spath`（或明确「denied 事件不保证 `spath`」），否则 UI 无法把提示定位到具体目录。

3.3 **合并窗口叠加**：生产端 200ms 按 `vpath` 合并 + 消费端 2s 按**父目录**去抖，两者不冗余（前者压带宽、后者压扫描次数）。建议文档把消费端去抖键写成「父目录」而非「路径」——一次目录扫描可覆盖多个新文件，比逐文件扫省一个数量级。

3.4 **消费端（MPM）必做**：接收线程只 `recv` + 入队（绝不扫描）；队列满丢最旧并计数；全局限速 ≤4 次/秒；扫描走进程内反射调用（已有 MediaProvider 实例），失败退 `ContentResolver.call`；重入保护用 `ThreadLocal`（复用 `FileHooker` 写法）。

---

## 4. `QUERY` 复核（v3 §4、§5）

### 4.1 已冻结项确认

`SOCK_SEQPACKET` + `nsp_fs_query` + `seq` 配对 + `spath` 权威 + 五类响应表 + `reason` 枚举 + p99<300µs + `exists` TTL —— 与 v2 评估一致，无需再议。

### 4.2 红线复核（v3 §5 的 R1–R5 / F1–F4）

全部认可。补充两条实现层提醒：

- **R2 熔断阈值**建议按「连续 N 次超时」而非「任意失败 N 次」：`ok=0`（无规则）是正常响应，不该计入熔断；
- **R3 的判定**要用 `Chain.isFuseThread`（已有缓存），且 MPM 不得在 `attachInfo` 阶段的 hook 里发起 QUERY（v3 R5），热加载后首次调用也要能容忍「通道尚未建立」。

### 4.3 `SOCK_SEQPACKET` 的三个实现细节（v3 未覆盖）

1. **SIGPIPE**：对端已关闭时 `send` 默认触发 `SIGPIPE`，在 MediaProvider 进程里等于整个进程被杀。必须用 `send(fd, buf, len, MSG_NOSIGNAL)`（或进程级 `signal(SIGPIPE, SIG_IGN)`，但动进程信号处理不可接受）。**这条比协议字段重要**。
2. **并发**：SEQPACKET 是面向连接的，多个 binder 线程共享一个连接时响应会交错，必须靠 `seq` 配对 + 条件变量等待（引入锁与唤醒开销，2ms 预算下不划算）。**建议每线程一个连接**（懒创建，上限 4–8），daemon 侧 `accept` 循环按连接起线程；连接数超限时返回 `busy=1`（见 §4.5）。
3. **重连与 fd**：daemon 重启/崩溃后连接变 `ECONNRESET`/`EPIPE`，需要指数退避重连（100ms→2s，上限 5s）并在重连期间走降级；daemon 侧要限制 accept 数与单连接读缓冲，避免被反复连接耗尽 fd。

另：v3 写的 `getpeereid` 是 BSD 说法，Linux/Android 上用 `SO_PEERCRED`（`getsockopt`）等价。

### 4.4 `spath` 与媒体行的自洽（已冻结，补充一处注意）

REDIRECT 场景扫描 `spath`（真实位置）⇒ 媒体行落在目标目录；本仓库查询侧 `reverseRedirectMappings` 会把结果回显成源路径，用户视角一致 ✅。但要确保**扫描产生的内部查询不被我们自己的规则再拦一次**（`isSystemCallingPackage` / `isFuseThread` 两条放行已覆盖）。

### 4.5 响应表要补两行

| 响应 | 含义 | MPM 动作 |
|---|---|---|
| `ok=1, denied=1, exists=0` | 访问被拒且文件确实不存在 | 不扫，只记录（与 `denied=1` 同处理，但可用于区分「RO 拦住了写」与「隔离隐藏了文件」） |
| `busy=1`（v3 的「队列满」） | daemon 查询队列拥塞 | 降级本地翻译 + 计入熔断计数；**不要复用 `ok=0`**，否则「无规则」和「过载」在下游无法区分，运维看不出瓶颈 |

### 4.6 降级路径（v3 已冻结，实现要求）

降级 = 本地 `Templates.resolveRedirect(vpath, callingPkg)` + 一次存在性检查：命中且目标存在 → 扫目标；命中 RO 或目标不存在 → 原样 `proceed()`；设置页标注「本地规则降级中 / 规则可能过期」。这也是 **P2a 可独立先上线**的全部价值所在。

### 4.7 性能预算的两点提醒

1. 300µs 必须**含 daemon 队列等待**（F2 已承诺查询不无限排队，配合 `busy=1`）；MPM 侧 2ms 超时给的是总预算；
2. MPM 若缓存 `vpath→spath`，TTL 必须短（≤5s）且能被规则变更/重连事件失效，否则会出现「改了规则不生效」——这类问题最难排查。

### 4.8 **调用方 uid 的语义（v3 缺口，会直接决定权限判定对错）**

MPM 运行在 MediaProvider 进程里，`SO_PEERCRED` 看到的是 **MediaProvider 的 uid**（`media_rw`/`mediaprovider`），不是发起 `scan_file` 的应用。所以：

- 请求里的 `uid` 必须是**发起应用**的 uid：优先从 `mCallingIdentity`（与 `callingPackage` 同源，`getUid()`/字段 `uid`）读，取不到再退 `Binder.getCallingUid()`（binder 线程上有效，FUSE 线程上为自己的 uid，必须用 `isFuseThread` 挡住）；
- daemon 侧：`SO_PEERCRED` 只用于**校验对端是不是 MPM**（白名单 uid），**不能**用它当查询主体；对端校验通过后信任请求里的 `uid`；
- 因此 v3 §3 的 `SO_PEERCRED` 白名单语义要写清：**白名单校验的是通道身份，不是被查询的应用身份**；
- 同理，事件里的 `uid` 由 daemon 自行解析（它掌握写入方），与 QUERY 的 `uid` 字段来源不同，文档要区分。

### 4.9 **`rename` 的旧行清理（v3 缺口，会产生幽灵条目）**

`write_done` 只扫新路径时，若同一文件的旧路径已被扫描过（例如 `/Pictures/a.jpg` → `/Pictures/b.jpg`，或 REDIRECT 前后落在不同目录），旧行仍指向已不存在的文件 → 相册出现幽灵条目/缩略图裂图。

建议：

1. 事件补 `src_spath`（与 `src_vpath` 对齐），MPM 对 `op=rename` **扫目标父目录**（目录扫描会清理该目录下失效行），而不是只 `scanFile` 单文件；
2. 若 daemon 不提供 `src_spath`，MPM 只能扫目标父目录 + 依赖 idle 维护扫描清理源目录（兜底，不及时）。

### 4.10 **多用户：`QUERY` 用绝对 `spath` 入参（v5 已采纳）**

`vpath` 定义为「相对 `/storage/emulated/<user>`」，但请求里没有 `user`：

- MPM 从 `scan_file` 拿到的是**绝对路径**（`/storage/emulated/10/Pictures/a.jpg`），必须自己剥前缀；
- daemon 若只用相对 `vpath` + `uid` 反推用户，要依赖 `uid → userId` 映射（工作资料 uid 与主用户 uid 不同，但外置卷/多用户场景下并不总是唯一可判）；
- 一旦推错用户，QUERY 会返回**另一个用户视图下**的 `spath`，扫描直接错档。

**v5 采纳的方案**：请求直接带绝对 `spath` 作为输入 —— `{"cmd":"QUERY","v":1,"spath":"/storage/emulated/10/Pictures/a.jpg","uid":10337,"seq":7}`，响应仍返回绝对 `spath`；相对 `vpath` 只出现在事件里（daemon 侧掌握写入方上下文，不需要 MPM 拼）。

验收补一条：工作资料（user 10）中的应用保存图片后，相册在对应用户下 2 秒内出现，且不落到 user 0。

---

## 5. MPM 落地计划（与 v4 里程碑对齐）

| 阶段 | 内容 | 依赖 | 工期 |
|---|---|---|---|
| **P2a** ✅ | `ScanHooker`：`call` 捕获 + 内层改写 + 本地规则降级 + `ThreadLocal` 重入保护 + `isFuseThread`/系统调用方放行 + root 偏好开关（默认开）+ 设置页展示 + **归属校验设备实测** | 无 | 1~2 天（已完成：437c49d；实测归属校验不拒绝改写路径，单层 `call` hook 足够） |
| P2b ✅ | `QUERY` 接入：native `nsp_fs_query` SEQPACKET 客户端（`connect`/`MSG_NOSIGNAL`/退避重连/每线程连接）+ 2ms 超时 + 熔断 + `spath` 改写 + `busy` 处理 | Fuse-Proxy P1（QUERY） | 已完成：`ScanQueryClient`（连续 5 次失败熔断 30s）+ `FuseQueryResult` + `ScanTranslation.decideWithQuery` + `NativeQueryBridge`/`nsp_bridge.c` 原生客户端 + 设置页状态行；真机验证 REDIRECT 由 daemon 权威裁定 |
| P3 ✅ | 事件订阅：`FuseEventBridge`（接收线程 → 有界队列 → 消费线程 → 父目录 2s 去抖 → ≤4 次/秒）+ `write_denied` 记录 + `rename` 目录清理 | Fuse-Proxy P1（事件） | 已完成：native 阻塞订阅（15s 无帧重订、reply 用抽象地址、帧按 byte[] 过 JNI）+ ScanDebouncer（父目录去抖 / 5s 封顶 / 目录上限 256）+ ScanQueryCache（正负 TTL 分离、写事件失效）+ ScanOrigin 防自翻译；真机写入 → 1.95s 后补扫入库；批量 3 个文件合并成 1 批、间隔 250ms（4 次/秒） |
| P4 | 真机验收（v4 §6 全部五条） | P2a/P2b/P3 | 0.5 天 |

实现约定：

1. `hook_operation` **不加** `scan`/`call` 类型——scan 是模块全局行为（root 偏好开关），避免用户误以为「不开模板就不生效」；
2. 单测覆盖 `translate()` 决策表（直通/REDIRECT/RO/`ok=0`/`busy`/超时/熔断/系统调用方）+ 重入标记 + 去抖窗口 + `rename` 目录清理，全部可在 JVM 单测完成；
3. P2b/P3 必须在「通道不可用」时静默降级——尤其**热加载之后**：我们实测过旧 APK 路径被替换导致 `NativeConfigBridge.ensureLoaded` 抛 `UnsatisfiedLinkError`（被 `runCatching` 吞掉），所以 native 通道要能重建、失败不刷日志。

---

## 6. 对 v3 §8 的补充/更正（v4 已并入 3 项）

1. **scanFile hook 点**：确认没有；落点按 §2.2 两层方案，1~2 天含设备实测。
2. **抽象 UDS 能力**：DGRAM 部分现成（`nsp_bridge.c`），但 **SEQPACKET 是新增实现**（`connect`/accept 语义、`MSG_NOSIGNAL`、退避重连、每线程连接），不能按「复制改名」估工期。
3. **事件过滤**：初期只按 `type`，v3 已加 `vol`/`spath`，认可；不建议按 pkg 过滤（两份包名真相）。
4. **v4 已并入**：`src_spath`（§4.9）、`busy=1`（§4.5）、`uid` 语义（§4.8）、SEQPACKET 细节（§4.3）。
5. **v5 已并入**：`write_denied` 的 `spath`（§3.2）、`QUERY` 的绝对 `spath` 入参（§4.10）。接口层无遗留。
6. **实现顺序**：先 P2a（无依赖，`ScanHooker` 骨架 + 本地规则降级），再按 Fuse-Proxy P1 的节奏接 P2b/P3。

---

## 7. 风险清单

| 风险 | 后果 | 缓解 |
|---|---|---|
| `send` 触发 SIGPIPE（daemon 已死） | **MediaProvider 进程被杀** → 媒体库短时不可用 | `MSG_NOSIGNAL`（§4.3） |
| QUERY 无超时/超时过长 | binder 线程池耗尽 → 全系统媒体查询卡顿 | R1 2ms 硬超时 + fail-open + 熔断（v3 已冻结） |
| daemon 回调 MediaProvider | 环形等待 | F1 禁止 + MPM 超时兜底 |
| 改写路径过不了归属校验 | 扫描无效 / 抛异常 | 改写放内层入口 + P2a 先做设备实测 |
| `uid` 用错（用 MediaProvider 自己的 uid 或 `Binder.getCallingUid()` 在 FUSE 线程上的值） | 权限判定全错，可能把不该看的文件扫进来 | §4.8 的取值优先级 + `isFuseThread` 挡住 |
| `rename` 只扫新路径 | 相册幽灵条目/裂图 | 扫目标父目录（§4.9） |
| 多用户/工作资料下 QUERY 缺 `user` | 扫到另一个用户的视图，媒体行落错用户 | 请求传绝对 `spath` 或加 `user` 字段（§4.10） |
| daemon 侧连接堆积 | fd 耗尽、拒绝服务 | accept 上限 + 每连接读缓冲上限 + 超时踢除（§4.3） |
| 热加载后 native 通道失效 | 扫描静默不生效（最难发现） | 通道状态可观测 + 自动重建 + 设置页显示「已降级」 |
| 规则快照过期 → 本地降级翻错 | 扫错/漏扫 | 降级只在 QUERY 不可用时启用并显式标注 |

---

## 8. 验收补充（对齐本仓库基线）

1. P2a 完成：`RO /Pictures` 保存 → 相册 2 秒内出现；`REDIRECT` 保存 → 立即出现；**且 `_data` 只有一行**（`content query --uri content://media/external/images/media --where "_data LIKE '%a.jpg'"` 计数 1）；
2. 开关关闭时 `content query` 的 MediaProvider CPU 与基线一致（rule=[]、record=false 时约 139µs/query，12 次采样法）；
3. QUERY 熔断打开后扫描延迟回到「无 hook」水平，设置页可见「已降级」；
4. `kill fuse_daemon`：MPM 不崩溃、不刷日志、退避重连；连接恢复后自动从降级回到 QUERY；
5. 热加载（重装模块）后：native 通道能重建或静默降级，`logcat` 无「每帧报错」刷屏；
6. 工作资料（user 10）里应用保存图片：相册在**对应用户**下 2 秒内出现，且不落到 user 0（§4.10）。

---

*本文件为 MPM 侧评估；接口已冻结到 **v5**，提议项已全部并入 `FUSE-EVENTS.md`，本文此后作为实现清单（P2a/P2b/P3）与验收口径使用。*