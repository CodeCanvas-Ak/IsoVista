# 如何接入一个新的检查器

本文描述 IsoVista 2.0 P2「检查器架构重构」后的正式接入方式。通用执行流程（`Main`、隔离 worker、反例归档、`regression.RegressionSuite`）只依赖统一清单、显式模块工厂和无状态适配器，**新增检查器或新工作负载格式都不需要修改通用执行代码，也不需要扩充公共 [`Checker`](../../src/main/java/checker/Checker.java) 接口**。

相关源码与验证记录：

- 清单文件：[`src/main/resources/isovista-checkers.json`](../../src/main/resources/isovista-checkers.json)
- 清单与绑定注册表：[`CheckerCatalog.java`](../../src/main/java/checker/CheckerCatalog.java)
- 显式内置模块表：[`BuiltinCheckerModules.java`](../../src/main/java/checker/BuiltinCheckerModules.java)
- 模块、工厂、适配器与策略：[`CheckerModule.java`](../../src/main/java/checker/CheckerModule.java)、[`CheckerFactory.java`](../../src/main/java/checker/CheckerFactory.java)、[`HistoryAdapter.java`](../../src/main/java/checker/HistoryAdapter.java)、[`ProcessIsolationPolicy.java`](../../src/main/java/checker/ProcessIsolationPolicy.java)
- 统一执行入口与配置模型：[`CheckerRunner.java`](../../src/main/java/checker/result/CheckerRunner.java)、[`CheckRequest.java`](../../src/main/java/checker/result/CheckRequest.java)、[`IsolatedCheckerConfig.java`](../../src/main/java/checker/result/IsolatedCheckerConfig.java)
- C1 最小外部工具样例（测试源码内）：[`C1SampleAdapter.java`](../../src/test/java/c1sample/C1SampleAdapter.java)（168 行，连同扩展入口 [`C1SampleExtension.java`](../../src/test/java/c1sample/C1SampleExtension.java) 18 行合计 186 行，均不超过 200 行）
- 验证记录：[历史验证记录](../validation.md)

## 1. 核心概念与依赖边界

一次可运行的检查由两部分配对决定：

1. **清单项 `Entry`**：声明选择键 `config`（如 `SNAPSHOT_ISOLATION`）、模块名 `checker`（如 `PolySI`）、解析后的隔离级别 `isolation`、运行环境 `runtime`、进程隔离策略 `processIsolation`、支持的历史格式 `formats`、反例格式 `counterexamples`、展示名 `label` 与是否参与寄存器比对 `registerComparison`。
2. **代码模块 `CheckerModule`**：声明模块名、`checkerClass`、显式 `CheckerFactory`（每次调用 `create(Properties)` 返回一个**全新无共享状态**的检查器实例）以及 `format -> HistoryAdapter` 映射。一个模块可支撑多个选择键（例如 `C4` 模块同时支撑 `READ_COMMITTED`、`REPEATABLE_READ`、`READ_ATOMICITY`、`TRANSACTIONAL_CAUSAL_CONSISTENCY` 四个键）。

规则要点：

- **选择键 + 历史格式（selection key + format）分派**：`CheckerRunner.runSelected(CheckRequest)` 先用 `selectionKey` 查 `Entry`，再确认 `format` 在 `Entry.formats` 中，随后从 `CheckerCatalog.findBinding(selectionKey, format)` 取得唯一绑定的 `HistoryAdapter`。
- **声明与适配双向一致**：启动校验 `validateStartupBindings()`（首次进入执行注册表或 `Main` 启动时触发）要求 `Entry.checker` 等于 `module.name`、`Entry.formats` 集合与 `module.formats` 键集合**精确相等**、工厂非空、`checkerClass` 为 public 非抽象类、适配器 `checkerType` 能接收 `module.checkerClass`。声明了格式却没有可运行绑定时返回 `ERROR`，绝不伪装成 `SKIPPED`。
- **`--list-checkers` 只读清单**：`CheckerCatalog.toJson()` 只序列化 `isovista-checkers.json` 的清单元数据，懒加载的 `RegistryHolder` 不会被触发，因此不会加载任何具体检查器实现类、`BuiltinCheckerModules` 或原生求解器库（由 `-Xlog:class+load` 子进程契约测试保证）。
- **不需要扩展公共 `Checker` 接口**：`Checker` 接口保持 5 个方法：`verify(History)`、`outputDotFile(String)`、`getProfileInfo()`，以及默认方法 `counterexampleFormat()`（默认 `"dot"`）和 `outputCounterexample(String)`（默认写 `conflict.dot`）。新工作负载格式只需新增 `History` 子类（或自定义输入 DTO）并在模块中注册对应的 `HistoryAdapter`，用 lambda 或方法引用把 `adapter.verify` 桥接到检查器自己的类型化方法（例如 `verifyDuty`、`verifyRange`、`verifyScan`）即可。

## 2. 内置检查器接入步骤

适用于代码在主仓库 `src/main/java` 内的检查器：

1. **实现 `Checker`**：类声明为 `public` 非抽象类，提供 `public 构造器(Properties config)`（或接受自定义配置对象的构造器并在模块工厂中构造），实现 `verify(History)`；不支持通用 `History` 入口时可让 `verify` 返回或抛错由类型化方法承载，只要对应格式的 `HistoryAdapter` 调用的是正确的类型化入口。若检查器输出反例图，覆写 `counterexampleFormat()` / `outputCounterexample(String)` 或在 `verify` 中记录内部冲突图供 `outputDotFile` 使用（参考 `PolySI`、`Viper`、`Elle`）。定义 `public static final String NAME` 作为模块名。
2. **声明清单项**：在 `isovista-checkers.json` 中新增一个 JSON 对象（所有 9 个字段必填，重复键或缺字段会被严格 JSON 解析拒绝）：

```json
{
  "config": "MY_CHECKER_SNAPSHOT_ISOLATION",
  "checker": "MyChecker",
  "isolation": "SNAPSHOT_ISOLATION",
  "label": "My Checker (SI)",
  "runtime": "jvm",
  "processIsolation": "never",
  "formats": ["text"],
  "counterexamples": ["dot"],
  "registerComparison": false
}
```

   - `runtime` 取值：`"jvm"`（纯 Java）、`"native"`（JNI/JNA 调用本地原生库，如 MonoSAT/SMT 检查器）、`"external"`（调用外部工具进程，如 Python/Viper/Elle 脚本）。`runtime` 与 `processIsolation` 是**两个独立维度**。
   - `processIsolation` 取值：
     - `"never"`：在调用方 JVM 进程内执行；
     - `"on_timeout"`：当 `timeoutMs > 0` 时放进独立 worker JVM 执行并受超时硬杀保护，`timeoutMs == 0` 时在进程内执行（与历史 JNI 隔离行为一致）；
     - `"always"`：总是放进独立 worker JVM（`timeoutMs == 0` 时使用默认 300 秒 worker 兜底上限），适合外部工具包装或要求强故障隔离的场景。任何已处于专用子 JVM（`-Disovista.checker.dedicatedJvm=true`）的执行上下文都不会再嵌套 spawn worker。
   - 约束：`registerComparison` 为 `true` 时必须满足 `isolation` 为 `SNAPSHOT_ISOLATION` 或 `SERIALIZABLE`、`formats` 含 `"text"`、`counterexamples` 恰为 1 项且同一 `checker` 不重复声明。
   - 若某选择键复用已有模块名（例如新增一个复用 `PolySI` 模块的新 SI 选择键），`Entry.formats` 必须等于该模块声明的全部格式集合；若只需要子集格式，请用独立模块名。

3. **注册显式模块**：在 `BuiltinCheckerModules.all()`（若属于现有检查器家族也可在 `PolySIModules` 这类家族工厂中）添加 `new CheckerModule(...)` 与格式适配器映射。工厂内用 `p -> new MyChecker(p)` 显式构造新实例，不使用 ServiceLoader 扫描具体检查器类。
4. **选择正确的适配器构造器**（`HistoryAdapter`）：
   - 输入是 `history.History` 子类：`HistoryAdapter.of(MyInput.class, MyChecker.class, (c, h, ctx) -> c.verifySpecific(h, ctx.getArchive()))`；需要前置不支持原因时用 `HistoryAdapter.limited(...)` 或 `HistoryAdapter.limitedByChecker(...)`。
   - `HistoryAdapter.limitation` 返回非 null 字符串表示该输入不满足模型/观测前提（例如缺少初始化读、投影不完整、求解器不支持某特征），通用执行器会在父 JVM 里、在 **spawn worker 之前**直接返回 `SKIPPED` 并附带该格式的假设说明；返回 `null` 才继续执行。
   - 若输入不是内置寄存器 `History` 或已注册的谓词类型（自定义 DTO），而模块 `processIsolation` 又需要 worker 隔离，请额外用 `adapter.withWorkerLoader(path -> ...)` 提供 worker 内从本地 `inputPath` 重建输入对象的方法，或确保调用方提供 `historySource` 文件。
5. **补充 `PredicateType`（仅当是新的谓词工作负载）**：在工作负载枚举/注册中心 `PredicateType` 注册格式 id、`model` 名和假设说明（`assumption`），并提供从 JSON 加载的方法（参考现有 `DutyHistory`、`RangeHistory`）。这一步不需要改动 `Checker` 接口或 `Main`。
6. **测试与验收**：
   - 为工厂、适配器、格式不支持（`SKIPPED`）、`limitation`（`SKIPPED`）、反例归档与配置脱敏补充 JUnit 测试；
   - 若希望加入固定历史严格回归，在 `benchmarks/regression/` 的清单中增加 case（`isolation` 填选择键 `config`，`model` 与 `requires` 按实际填写），并确保 `reg --strict` 下 `mismatch=0, skipped=0, error=0`；
   - 按仓库根目录验收规范运行 L0 / L1 / L2（涉及原生库或外部工具时原生标签 0 跳过）与 `reg --strict`。实测记录见 [验证记录](../validation.md)。

## 3. 进程外 / 第三方检查器接入（`CheckerExtension` SPI）

不在 `src/main/java` 内的工具（外部研究原型、第三方检查器、测试探针）**不需要修改 `BuiltinCheckerModules` 或 `isovista-checkers.json`**，可通过 Java `ServiceLoader` 扩展点 `CheckerExtension` 注入：

1. 编写实现 `checker.CheckerExtension` 的 public 类，在 `registrations()` 中返回一个或多个 `new CheckerCatalog.Registration(entry, module)`（`entry.checker` 必须与 `module.name` 相同，模块名和选择键都不能与已注册的冲突，否则启动即报重复注册异常）。
2. 在 JAR（或 `src/test/resources`）的 `META-INF/services/checker.CheckerExtension` 文件中写入该实现类的全限定类名。Shade 打包已配置 `ServicesResourceTransformer` 合并服务描述文件。
3. 扩展模块同样受 `validateRegistration` 双向一致性校验约束；临时注册也可用 `CheckerCatalog.register(entry, module)`，它返回幂等的 `AutoCloseable`，`close()` 时移除该选择键及不再被引用的模块索引，方便测试隔离。
4. 注意：主 `isovista-checkers.json` 保持 16 项内置声明；`--list-checkers` 只输出该清单文件的内容（不触发扩展加载），而 `CheckerCatalog.find` / `runSelected` 在执行路径上能解析已加载的扩展选择键。

### C1 样例：168 行适配外部命令行工具

仓库测试源码中的 `c1sample` 包是一个完整可运行的 C1 参考实现：包装一个模拟「单写者约束」的外部 Java 命令行工具（`C1SampleTool`），演示了如何在不改动通用执行流程的前提下接入外部工具：

- `C1SampleAdapter`（168 行）实现 `Checker<Object, Object>`：在 `verify` 中启动外部 `java` 子进程执行 `C1SampleTool`，用 `RuntimeInfoRecorder.addPid` / `removePid` 登记子进程 PID 使超时强杀时能连带清理整棵进程树；外部工具非 0 退出码抛出 `IllegalStateException`，由 `CheckerRunner.execute` 统一转为 `ERROR` 而不是误判为 `REJECT`；`getProfileInfo()` 返回 `tool_parse_ms`、`tool_verify_ms` 和 `runner_pid`（用于验证代码是在父 JVM 还是隔离 worker JVM 中执行）。
- 格式适配用 `HistoryAdapter.of(textInputType, C1SampleAdapter.class, ...)` 桥接；模块的 `runtime` 设为 `EXTERNAL`。
- `C1SampleExtension`（18 行）通过 `ServiceLoader` 注册两个选择键：
  - `C1_SAMPLE_ISOLATION`：`processIsolation = ON_TIMEOUT`，设置超时预算时自动进入独立 worker JVM；
  - `C1_SAMPLE_ALWAYS`：`processIsolation = ALWAYS`，即使调用方在专用子 JVM 之外无超时运行也强制隔离 worker。
- 集成测试 `C1SampleIntegrationTest` 实测覆盖：进程内 accept/reject 与 DOT 归档、外部工具失败（exit 3）归为 `ERROR`、外部工具卡死超时（1.5s 预算杀掉 sleep 12s 的工具且验证无残留进程）、`ALWAYS` 隔离在 worker JVM 内执行、未改一行的 `Main` CLI 子进程通过 `ServiceLoader` 加载该扩展并把 `conflict.dot` 与 `bug.json` 归档到输出目录。

## 4. 配置模型与凭据安全硬约束

- 传给检查器工厂的 `Properties` 一律经过 `IsolatedCheckerConfig.forChecker(config, resolvedIsolation, format)` 过滤和固定：
  - **剔除**所有 `db.*` 键、键名包含 `password`/`passwd`/`pwd`/`secret`/`token`/`credential` 的项（不区分大小写）、以 `jdbc:` 开头的值、包含 `://user:pass@` 用户密码信息的值、包含 `password=`/`token=`/`secret=` 等 URL 参数的值，以及内部协议键（`checker_class`、`history_sha256`）；
  - **先校验冲突再强制 pin**：原始 `history.type` 非空且与目标 `format` 不一致，或原始 `checker.isolation` 是单值枚举名/选择键（非 `[A, B]` 多选规格）且解析出的隔离级别与 `resolvedIsolation` 不一致时，`forChecker` 立即抛出 `IllegalArgumentException`（`Conflicting checker.isolation` / `Conflicting history.type`），`CheckerRunner.runSelected` 在主入口将其归为 `status=error` 的配置错误且不创建、不运行检查器；无冲突时 `checker.isolation = resolvedIsolation.name()` 与 `history.type = format` 被固定为解析值，`forWorker` 亦执行同一冲突校验；
  - 每次返回独立副本，调用方与检查器实例之间不共享可变 `Properties`。
- 因此检查器代码内部不要依赖 `db.password` 或 JDBC URL 去连数据库：数据库采集属于 collector/runtime 层职责，检查器只消费历史输入与非敏感检查参数。隔离 worker 的 `config.properties` 临时文件同样只包含过滤后的配置，外加指向 worker 本地输入文件的 `history.path`。
- 进程内外一致性契约：同一选择键和输入下，进程内与 worker 内检查器看到的配置键集合和值完全相同（除 `history.path` 指向各自本地文件、以及 worker 本地路径自然不同外）；反例语义也一致——worker 内产生 `REJECT` 时由 worker 自己的检查器实例写出反例文件，`CheckOutcome.archiveCounterexample` 负责复制到调用方 `bug` 目录并清理 worker 临时目录。

## 5. 最小运行配置示例

一个合法的 `properties` 调用配置只需要选择键和历史类型（数据库参数可保留在采集侧完整配置中，但传入检查器前会被过滤）：

```properties
checker.isolation = SNAPSHOT_ISOLATION
history.type = text
```

在 Java 代码中推荐直接使用统一入口（无需关心具体检查器类名）：

```java
try (CheckOutcome outcome = CheckerRunner.runSelected(CheckRequest.builder()
        .selectionKey("MY_CHECKER_SNAPSHOT_ISOLATION")
        .format("text")
        .input(history)
        .config(config)
        .timeoutMs(30_000L)
        .build())) {
    CheckerResult result = outcome.getResult();
    if (result.getStatus() == CheckerStatus.REJECT) {
        String ref = outcome.archiveCounterexample(bugDir);
    }
}
```

若绕过 `runSelected` 直接用旧的 `CheckerRunner.run(...)` / `runPredicate(...)` 或 `IsolatedCheckerRunner` 入口传入具体 `Checker` 实例，这些 legacy 重载仍然保留原签名与行为，内部同样复用适配器与 `execute` 核心，便于渐进迁移既有脚本和测试。
