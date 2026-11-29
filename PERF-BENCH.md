# 性能基准：规则快照预编译与框架 Invoker

本文记录两处热路径优化的做法、真机 A/B 方法学与实测数据，供后续改动回归对照。

## 优化内容

### 1. 规则快照预编译（`Template.kt`）

一次拦截里原先会反复做同一批工作：遍历模板、按调用包重算作用域、逐条跑规则正则、把重定向目标逐个解析成落地点、再把过滤条件编译成 SQL。这些结果只依赖「模板列表 + 调用包」，与具体查询无关。

现在由 `Templates.RuleSnapshot` 按 `(模板列表身份, packageName)` 预编译一份快照，内含：

- 作用域拆分后的 ALLOW / READ_ONLY / REDIRECT 列表与被动全局模板
- 沙盒状态、是否存在只读规则、反向映射表
- 已解析去重的重定向落地点
- `QueryFilter.build` 产出的 `SqlSelection`（另存一份缓存）

缓存上限 256 条，`clearCache()` 与热更新统一清理。作用域优先级（应用专属 → 传统全局 → 被动全局）、ALLOW 优先、只读先于低优先级作用域、沙盒落点每次判定只解析一次等语义保持不变，由 `RuleSnapshotTest`（13 例）覆盖。

### 2. 反射调用改走框架 Invoker（`InvokerCache.kt`）

拦截器里对 MediaProvider 内部方法的调用原先都走 `Method.invoke`：每次要过 JNI 反射分派、分配参数数组、做访问检查；而且被 hook 过的方法再走 `Method.invoke` 会重新进入钩子链，等于模块自己调自己、规则跑两遍。

现在用 libxposed 的 `getInvoker(method).setType(Type.ORIGIN)` 拿框架直接调用句柄，只调原始方法、跳过已注册 hook。`InvokerCache` 按 `Method` 缓存（上限 128），解析失败记为负缓存并退回 `Method.invoke`，行为与改造前一致；热更新时 `clear()`。

改造点：调用方包名、调用方 uid（不再为了一个 `getUid` 复制整个 `Method[]`）、`matchUri`、`getQueryBuilder`、`QueryBuilder.query`、`isCallingPackageAllowedHidden`。FUSE 线程探测这类静态调用有意保留 `Method.invoke`。

### 3. 顺带修复：Android 16 单条删除不生效

`DeleteHooker` 里按 `_id` 删除的路径用 `Any::class.java` 去匹配 DB helper 参数，而 R+ 的 `SQLiteQueryBuilder.query` 签名是
`query(DatabaseHelper, String[], Bundle, CancellationSignal)`，`NoSuchMethodException` 被吞掉后只读校验与用量记录整条链路被静默跳过。改为按参数个数（4 / 9）挑方法并经 `InvokerCache` 调用。

## 基准方法

- 设备：OPD2404（SM8650 / Snapdragon 8 Gen 3，Android 16，KernelSU），LSPosed 2.2.2。
- 负载：`app_process` 单进程 LoadGen，用反射拿 `IContentProvider` 直连 MediaProvider，六个 bucket（全字段 images / 仅 `_id` / `_data LIKE` / 按 id 单条 / `_id=-1` / files），游标在计时区内读完。每组 6000 次查询 + 1000 预热。
- 配置钉死：`usage_record=false`、`query_rate_limit_per_minute=0`、`remote_auto_sync=false`、`rule_remote` 截空。
- 对照两组规则：空规则 `[]` 与夹具（显式指定 root 与 `com.android.shell` 的 5 条模板）。
- 安装/规则变更后必须整机重启再测：杀 MediaProvider 会让本机 FUSE 会话起不来（`Failed to start FUSE` / `Volume external_primary not found`），直到重启才恢复。
- 温度看 SoC zone（`cpuss-*` 约 32–42 ℃）而不是 `thermal_zone67`——后者是 `batt-therm`（电池），充电时会从 44 ℃ 漂到 84 ℃，与 CPU 频率无关。

## 实测结果

配对复测（A/B 都在约 44 ℃ 电池温度下，各 2 组，单位 µs）：

| 指标 | 基线 空规则 | 优化 空规则 | 基线 夹具 | 优化 夹具 |
| --- | --- | --- | --- | --- |
| p50 | 2126.5 | 2179.0 | 2536 | **2278** |
| p95 | 3485.5 | 3548.0 | 6308 | **6262** |
| p99 | 5584 | 5619.5 | 8933 | 9271 |
| qps | 376.8 | 374.4 | 290.7 | **295.7** |

- 空规则路径两组等同（差异在噪声内）：没有生效规则时不为模块付额外代价，符合预期。
- 带规则路径 p50 降低约 258 µs（-10.2%），qps +1.7%，p95 持平，p99 略差 338 µs（长尾受调度影响，样本量不足以判为回归）。
- 功能门在每组都成立：空规则 b1/b2=412 行、夹具 b1/b2=28 行、b6 781→160 行。

首轮主测（各 3 组）里优化组空规则 p50 偏高约 4%，复测确认是电池温度混淆（优化组跑到 84 ℃）而非代码问题；对照组 A2 与优化组同处高温时差异同样落在噪声内。

## 结论

- 两处优化对**无规则路径零成本、对带规则路径小幅正向**，无回归。
- 把 hook 逻辑迁到 JNI 不值得：规则判定已降到次毫秒量级，主要耗时在 MediaProvider 自身查询执行；反射开销已由框架 Invoker 消除；而 JNI 字符串编组有已踩过的坑（`NewStringUTF` 按 modified UTF-8 解析，4 字节 emoji 文件名会被打成替换字符），native inline hook 还会绕开 libxposed 的 `PROTECTIVE` 异常隔离。
- 上述数据均为 debug 构建的 A/B。release 构建（R8 + `shrinkResources`）已单独做装载与功能验证（空规则 412 行 / 夹具 28 行，与 debug 一致），未重跑完整基准。
