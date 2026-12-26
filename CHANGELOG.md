# 更新日志 / Changelog

## 1.1.0-dev — 未发布 / Unreleased

本分支在 `migrate-libxposed-api` 上跟进上游 [Mzdyl/Media-Provider-Manager](https://github.com/Mzdyl/Media-Provider-Manager) 的修复，并保留自身的重定向 / 远程配置能力。

### 规则作用域（重要行为变更）

- 修复**路径重定向与只读规则跨应用污染**：此前某应用（如小红书）把 `/DCIM` 重定向到 `/Pictures/小红书` 后，钉钉、系统相机写入 `/DCIM/Camera` 的文件也会被改写到该目录；规则解析现在严格按**调用应用**作用域，应用专属模板只对自己的应用生效。
- 修复「先来后到」：规则优先级固定为「应用专属 → 传统全局 → 被动全局」，不再由模板创建顺序决定。
- `apply_to_app` 为空（未绑定应用）的模板**一律不生效**（fail-closed）；无法解析调用方时只应用传统全局模板。
- 路径匹配按目录边界（`/DCIM` 不再误伤 `/DCIM2`）、忽略大小写、最长前缀优先、嵌套重定向幂等；规则里的尾斜杠会被归一化。
- 只读路径对重定向的 source / target 双向生效。

### 查询与性能

- **过滤下推到 SQL**：过滤条件合并进 `QUERY_ARG_SQL_SELECTION`，在分页之前生效，修复「先分页再过滤」导致的漏行、页长不足；过滤查询失败时退回未过滤查询（fail-open）。
- **按包查询熔断**：单个应用查询频率超过阈值（默认 600 次/分钟，可配 30–60000）时，冷却期（默认 30 秒）内直通原始查询，trip / recover 均有日志。
- 反射结果缓存：`findMethodUp` / `findFieldUp` / 类查找走缓存；**FUSE 探测按线程缓存**（线程角色在进程生命周期内不变，探测一次即够），热路径上的反射静态调用降为一次 `ThreadLocal.get()`。
- 模板缓存改为无锁 `ConcurrentHashMap`（原访问序 LRU 每次命中都要改链表并抢同一把 monitor，380 次/秒的并发查询会在锁上排队）。
- 热路径去冗余：`chain.getArgs()` 每次拦截只取一次；调用方 `targetSdkVersion` 按包缓存；缩略图表集合改为常量；规则路径解析结果缓存（`resolveRulePath` 原先每次都要跑正则 + 拼接）。
- 一次拦截只取一份模板快照：过滤 / 只读 / 重定向共用同一份 `getApplicableTemplates` 结果，不再各自加锁查缓存。
- 查询结果的反向重定向改为**预解析映射表**（`PathMapping`）：逐行改写只剩一次前缀比较，不再每行回头查模板缓存并重解析规则路径。
- 无规则快速放行提前到解析之前：插入在调用 `ensureUniqueFileColumns`（6–8 次反射）之前、删除在「先查一遍要删哪些行」之前就直通，应用没有生效规则且未开记录时不再为模块付任何代价。
- 日志清理：`QueryHooker` / `InsertHooker` 里调试期添加的逐次追踪日志（release 下 minLogLevel=ERROR 照样输出）删除或降级为 debug，且带参数的日志统一用 `if (L.isDebug)` 短路，避免 release 下白拼字符串。
- 模式规则缓存：`RulePattern.toRegex` 对同一条模式只编译一次 `Regex`（带上限的 `ConcurrentHashMap`），热路径命中不再每次重新拼正则、重新编译；语义不变。
- 规则判定去冗余：沙盒落点判定只解析一次落点（原来每个重定向目标都重跑一遍），变量引用检测先用 `'$' in` 短路正则。

- **规则快照预编译**：一次拦截内过滤 / 只读 / 重定向 / 沙盒判定共用同一份预编译快照（作用域拆分、反向映射、去重落点、`QueryFilter` 结果），按「模板列表身份 + 调用包」缓存并限 256 条，热路径不再反复遍历模板、按包重算作用域。
- **反射调用改走框架 Invoker**：热路径上的 `Method.invoke` 换成 libxposed `getInvoker(...).setType(ORIGIN)`（按 `Method` 缓存 + 负缓存 + 反射兜底，热更新时清理），覆盖调用方包名 / uid / `matchUri` / `getQueryBuilder` / `QueryBuilder.query` / `isCallingPackageAllowedHidden`；既省掉 JNI 反射分派，也不会让模块自己调自己、把规则跑两遍。

### 扫描路径改写（FUSE 联动 P2a）

- 应用保存图片后会 `scanFile(虚拟路径)`：该路径若被重定向，MediaProvider 视图里就是「文件不存在」，相册要等 idle 维护扫描才刷新（分钟级）。现在在 `ContentProvider.call("scan_file")` 上把虚拟路径翻译成真实路径再交给 MediaProvider 扫，REDIRECT 的文件保存后立即入库。
- 决策顺序固定：只读优先（拒绝即无文件可扫）→ 未命中重定向原样透传 → 目标不存在原样透传（不伪造成功）→ 命中且存在才改写；决策表由 `ScanTranslationTest` 覆盖。
- fail-open：拿不到服务、规则解析异常、调用方是系统（MediaProvider 自身扫描）或在 FUSE 线程上时，一律原样透传。
- 设置页新增「改写媒体扫描路径」开关（默认开启）。本地规则只是降级路径：等 Fuse-Proxy 的 `nsp_fs_query` 上线后，翻译改由 daemon 权威裁定（见 `FUSE-EVENTS.md` v5 与 `FUSE-EVENTS-REVIEW.md`）。

### FUSE 查询通道接入（FUSE 联动 P2b）

- `scan_file` 的路径翻译改为**先问 Fuse-Proxy daemon**（`nsp_fs_query`，AF_UNIX/SEQPACKET 抽象命名空间）：规则含变量、通配与多层作用域，daemon 是唯一真相源；本地规则只作为通道不可用时的降级路径。
- native 客户端（`nsp_bridge.c` 的 `nativeQuery`）：每线程一条连接、2ms 超时、`MSG_NOSIGNAL`（对端已关闭时 SIGPIPE 会杀掉 MediaProvider 进程）、超时即断开（迟到的响应会被下一次请求读成自己的结果）、`seq` 回显校验、断线指数退避 100ms→2s（退避期内直接降级，不阻塞扫描）。
- 熔断：连续 5 次超时 / 连不上 / 坏响应后 30 秒内直接走本地规则；`ok=0`、`denied=1`、`busy=1` 都是 daemon 正常作答，**不计入**熔断（否则「没有规则的路径」会把通道熔断掉），冷却结束自动试探恢复。
- 决策表按 daemon 响应分流：通道不可用 / `busy` → 本地降级；`ok=0` → 原样透传；`denied=1` → 不扫只记录；`exists=0` → 原样透传；`exists=1` → 扫 `spath`。
- 调用方 uid 取自 `MediaProvider.mCallingIdentity`（与 `callingPackage` 同源），FUSE 线程上不取 `Binder.getCallingUid()`；取不到 uid 就跳过 QUERY 直接走本地规则。
- 设置页新增「FUSE 查询通道」状态行（可用 / 已降级剩余秒数），并新增 AIDL `getScanQueryStatus()` 暴露通道计数与冷却状态。
- 真机验证（OPD2404 / Android 16 / Fuse-Proxy P1 在场）：daemon 侧临时加 `[com.android.shell] REDIRECT /Pictures /DCIM/QueryTest` 后，`content call --method scan_file /storage/emulated/0/Pictures/q1.jpg` 日志为 `scan_file rewrite(query_redirect)`，媒体行落在 `_data=/storage/emulated/0/DCIM/QueryTest/q1.jpg`；无规则路径为 `passthrough(missing)`（证明由 daemon 作答而非本地兜底）；测试规则与文件已清理。
- 单测：`ScanTranslationQueryTest`（8 例决策表）+ `ScanQueryClientTest`（7 例熔断 / 降级语义）。

### 事件补扫（FUSE 联动 P3）

- 订阅 Fuse-Proxy 的 `nsp_fs_events`：`write_done` 触发延迟补扫，解决「应用写完不自己扫描、相册要等 idle 维护（分钟级）」；`write_denied` 只记录不扫描；`ping` 用于心跳与丢帧计数。
- native 订阅（`nsp_bridge.c`）：抽象地址 `nsp_fs_events.<pid>.<n>`，`reply` 字段必须与 bind 地址一致（否则 daemon sendto 一律 ENOTCONN）；15s 收不到任何帧就重发 SUBSCRIBE；帧按 `byte[]` 过 JNI（`NewStringUTF` 期待 modified UTF-8，会把 4 字节序列的 emoji 文件名解成替换字符）。
- 三条线程分工：订阅线程（阻塞 poll）、解析线程（解析 → 失效缓存 → 入队）、扫描线程（去抖 → 限速 → 扫描）；native 回调只入有界队列（1024，满则丢最旧并计数），绝不阻塞。
- 扫描按**父目录**去抖 2s（同一目录的批量写入合并成一批），持续写入最多延迟 5s；全局限速 ≤4 次/秒；待扫目录上限 256。
- 扫描前按 P2b 的 QUERY 翻译路径（命中缓存不发通讯），`denied` / `exists=0` 直接跳过；`rename` 额外扫源父目录，让 MediaProvider 清掉旧行。
- 新增 `ScanQueryCache`：QUERY 结果按 (uid, 路径) 缓存，`exists=1`/`denied=1` 3s、`exists=0` 1s、`busy` 不入缓存；`write_done`/`write_denied` 到达时按路径失效（rename 连源路径一起失效）。
- 新增 `ScanOrigin`：模块自己的补扫调用 `scan_file` 前打线程标记，避免被自己的扫描改写 hook 二次翻译（不依赖调用方包名一定解析成系统包）。
- 设置页新增「事件补扫」开关（默认开启）与「事件通道」状态行（已连接 / 等待守护进程 / 未启用 + 补扫次数）。
- 真机验证（OPD2404 / Android 16 / Fuse-Proxy P1 在场）：经注入应用命名空间写 3 个文件 → 事件到达 → 1.95s 后一批扫完（3 次扫描间隔约 250ms），3 行全部入库；事件只对**被注入应用**的写入产生（shell/adb 直写不触发），daemon 不在时仅少一个加速器。
- 单测 158 项（新增 `FuseEventTest` 5、`ScanQueryCacheTest` 7、`ScanDebouncerTest` 7）。

### 真机验收（FUSE 联动 P4）

- rename 的补扫改为「先按 QUERY 翻译、再扫**真实父目录**」：重定向场景下源路径已不存在，此前直接扫视图父目录会扫到不存在的目录，旧行残留成幽灵条目（`ScanDebouncer.Request.scanParent` + `FuseEventBridge.scanParentOf`）。
- 补扫线程的 QUERY 超时放宽到 10ms（`SCAN_QUERY_TIMEOUT_MS`，`ScanQueryClient.query(spath, uid, timeoutMs)` 新增参数）：2ms 是给 MediaProvider binder 线程的红线，补扫线程首次查询含建连（~1ms），按 2ms 判会周期性把「能翻译」误判成「问不到」，重定向文件被扫了虚拟路径、相册里看不到。
- 真机验收（OPD2404 / Android 16，`FUSE-EVENTS.md` §6 六条）：REDIRECT 单行入库 ✅；rename 无幽灵行 ✅；开关关闭后不再登记订阅、写文件无补扫日志，20 次 query 的 MediaProvider CPU 与开启时同为 6 ticks ✅；kill daemon 后进程不崩溃、自动重连 ✅；短暂冻结 daemon 触发熔断，日志 `channel unavailable (timeout) 5x`，设置页显示「已降级（20 秒）」、冷却后恢复「可用」✅；RO 条目按「写入被拒 + 无幽灵行」验收；工作资料条目因本机只有 user 0 记 N/A。
- 单测 159→160 项（`ScanDebouncerTest` 新增「parent scan intent wins when the same path is queued twice」）。
### 裁决让位与媒体刷新（FUSE 联动 v6）

- QUERY 响应新增 `scope`/`rule` 归因字段（`FuseQueryResult.scope/rule`）：`rule=allow` 表示 daemon 已点名放行，`ScanTranslation.decideWithQuery` 直接返回「不改写」，不再被本地模板的 HIDE/RO 规则盖掉——陈旧模板把已放行路径改写到别处，会让文件在应用侧「消失」。旧 daemon 的响应里没有这两个字段，解析为空串，判定顺序与原来完全一致（不因缺字段放行）。
- 事件新增 `media_refresh`（`FuseEvent.TYPE_MEDIA_REFRESH`，带 `reason`/`media`）：daemon 主动要求补扫时按 **urgent** 投递——不排队等 `debounceMs`，也不受 `maxDelayMs` 约束（同一路径仍合并），落盘后立刻扫。订阅帧的 `filter.types` 同步补上该类型。
- `ScanDebouncer.Request` 新增 `urgent`：urgent 请求把 deadline 置为当前时刻；与普通请求合并时取逻辑或，并保留 `scanParent` 意图。
- 单测 218→226 项（`ScanTranslationQueryTest` 3、`ScanDebouncerTest` 3、`FuseEventTest` 2）。

### 用量记录

- 有界存储：表结构升级到 v4（`UsageRecord` + `RecordMaintenance`），记录按「应用 + 媒体集合 + 过滤状态 + 1 分钟窗口」聚合计数，明细只保留一次采样（≤16 条 / 8 KiB）。
- 上限：最多 5000 组、保留 7 天、日志库不超过 64 MiB；WAL 背压与磁盘不足时暂停写入；旧库按每轮 16 行有界回收，最多导入 2000 条摘要。
- 界面：展示存储占用 / 回收进度 / 丢弃计数、聚合次数、采样时间、过滤标记与「明细已截断」；清空改为二次确认。

### 模板编辑器

- 显式保存：未保存改动提示、返回二次确认、保存中禁用输入。
- 路径中的不可见 / 易混淆字符（NBSP、全角空格、零宽空格、RTL override、BOM、控制字符等）显示为 `[U+XXXX]`，保存仍使用原始字符串。

### 配置升级兼容

- 新增配置兼容层：解析前把历史 JSON 规整成当前 schema。
  - 历史键名迁移：`hide_paths`→`filter_path`、`allow_rules`→`allow_paths`、`read_only_paths`/`ro_rules`→`read_only_path`、`media_types`→`permitted_media_types`、`name`→`template_name`、`operations`→`hook_operation`（新旧字段并存时以新字段为准）。
  - 旧版本保存本地模板时会剥离 `global_inject`，反序列化会变成 `false`（模板从「传统全局」退化成「被动全局」）；现在缺省按 `true` 处理。缺失或空的 `hook_operation` 补成 `[query, insert]`。
  - **单条模板解析/校验失败只跳过该条并记日志**，不再让整份配置失效（旧实现一条坏模板会让所有规则被当成非法 JSON 清空）。重名模板保留第一条。
  - 校验在 JSON 层完成：Gson 会绕过 Kotlin 构造器，缺字段时非空属性为 null，解析后再校验会 NPE。
  - 设置页「从剪贴板恢复」现在会先把配置规整成当前 schema 再落盘。
- 数据库升级实测：v1 → v4、v3 → v4 均平滑迁移（旧记录按 16 条/轮有界导入为 legacy 摘要、旧表清空、`legacy_import_done=1`、Room identity hash 正常更新）。

### 远程配置

- 远程配置自动同步改为**可选开启**（设置页「远程自动同步」开关，默认关闭）：开启后通过订阅自动接收配置推送，关闭时仅保留「立即拉取」手动更新；开关改动即时生效（写回 root 偏好即启动/停止订阅，无需重启 MediaProvider），已拉取的远程配置在关闭后仍保留在本地缓存。

### libxposed API 规范与热加载

- hook 全部带上 **id**（`setId`）并显式声明 `ExceptionMode.PROTECTIVE`：hooker 自己抛异常时由框架记录并按「没有这个 hook」继续，调用方不会崩。
- **支持模块热加载**（`module.prop` 开启 `autoHotReload=true`，应用更新即触发）：`onHotReloading` 先退休旧 generation 的后台线程 / 文件句柄（`ManagerService.close()`），`onHotReloaded` 按 hook id 用 `HookHandle.replaceHook` **原子替换**成新代码的 hooker。因为包生命周期回调不会重放，`attachInfo` 不会再来一次，热加载后必须靠替换接管。
- `ManagerService` 改为**惰性持有**（`ServiceHolder`）：热加载后新代码拿不到旧 generation 的实例（classloader 不同），首次拦截时按 provider 的 `Context` 重建服务，规则从磁盘配置恢复。

### 构建与质量

- 修复 22 个既有 Android Lint error（`lintDebug` 此前一直是红的）：日志级别闸门改名去掉 `LogTagMismatch` 误报、Compose 里的资源读取提到组合期（`stringResource` / `LocalResources`）、Xposed 必需的 `attachInfo` 反射显式抑制并注明理由。
- 模块加载时记录框架能力（`apiVersion` / 框架名与版本，debug 日志）：hook id 与热加载要求 API 102，排查时一眼能看出框架支持到哪（实测 OPD2404 / LSPosed 2.2.1 为 API 102，热加载全程可用）。
- 单元测试增至 118 项（新增配置兼容 12 例、逐行路径映射 6 例、反向重定向映射 3 例）。

### 稳定性修复

- 修复 Android 17 上无法读取已安装应用列表的问题。当前用户通过系统公开接口查询，跨用户查询兼容新版系统从父类继承的 `getList()` 方法。
- `Templates` 解析期 `storagePathRegex` 初始化顺序导致的 NPE（会让所有模板被当作非法 JSON 清空）。
- `Template.source` 为非空字段却被 Gson 反序列化为 null，导致任何 `copy()` 抛 NPE。
- 用量记录页在包名解析失败（已卸载应用、root/shell 调用方）时崩溃。
- 远程配置后台重试后未重建 hook 侧模板，导致「界面显示新规则、实际仍用旧规则」；`rule_remote`（JSON 数组）写入被误判为非法 JSON。
- hook 安装改为**先校验参数签名再挂载**，并保证 attach 幂等；无法识别的签名整体放弃（fail-open）并 dump 方法签名。
- 解析期丢弃危险重定向规则（source 为 `/` 或 `?`、source == target），编辑器禁止把存储根设为 source。

- Android 16 上按 `_id` 单条删除不生效：`SQLiteQueryBuilder.query` 在 R+ 的签名是 `(DatabaseHelper, ..., Bundle, CancellationSignal)`，原代码按 `Any::class.java` 找方法抛 `NoSuchMethodException` 后被吞掉，只读校验与用量记录整条链路静默跳过。改为按参数个数挑方法并经 `InvokerCache` 调用。

### 上游同步对照

| 上游提交 | 内容 | 状态 |
|---|---|---|
| `1854555` `78df6cb` | 分页前 SQL 过滤 + 表能力映射 | 已移植 |
| `e8d527a` | 单元测试基建 + CI | 已移植 |
| `a0b75b0` | 空偏好恢复 | 已移植 |
| `ec87988` | 查询熔断 + 缓存/反射优化 | 已移植 |
| `85d1142` | 无法识别的 provider hook 放行 | 思路已移植 |
| `5c59a53` | 用量记录有界化 | 已移植（含 UI） |
| `5c06509` | 模板显式编辑 + 隐藏字符可视化 | 已移植 |
| `25bfb0d` `35d382a` | binder 移出主线程、有界 provider state | 本分支已有等价实现 |
| `589a1a9` 系列 | libxposed API 102 迁移 + 设备测试 | 本分支已有迁移；设备测试未移植 |
| `3bae5d5` `8a950c5` | 图标重设计、发版说明 | 图标未移植；本文件即发版说明 |

### 验证

- 单元测试 271 项（规则作用域 / 重定向 / 只读、查询过滤、熔断、规则快照、Invoker 缓存、记录缓冲与策略、路径揭示、模板编辑、工具类）。
- 真机（OPD2404 / Android 16 / KernelSU + LSPosed）回归：hook 安装 0 skipped、按应用过滤与重定向隔离、用量记录 v4 写入与界面、设置页熔断开关、熔断 trip/recover、用量记录页不再崩溃。
- 真机性能对照（SM8650 / Android 16，LoadGen 六 bucket，A/B 配对复测）：无规则路径两组等同，带规则路径 p50 −10.2%、qps +1.7%，无回归；方法与数据见 [PERF-BENCH.md](PERF-BENCH.md)。
- release 构建（R8 + `shrinkResources`）首次在真机验收：入口类、JNI 回调类与 `native*` 方法名未被混淆，`MainActivity` 冷启动正常，空规则 412 行 / 夹具 28 行与 debug 一致。
- 已知未覆盖：Room 迁移的运行时校验（结构已用 KSP 期望 + sqlite3 全链路验证）、Android 10/11/12 与其它厂商 ROM 的实机回归。
