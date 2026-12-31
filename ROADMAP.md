# IsoVista 代码地图

本页用于先定位现有实现、测试和运行入口再改代码。任务示例见[任务索引](docs/README.md)，历史测量见[验证记录](docs/validation.md)，实施顺序见[实施路线图](docs/plans/11-roadmap.md)。能写成测试或 `scripts/check_docs.py` 的规则放进代码，不在本页追加文字。

## 1. 代码地图

### 1.1 数据流

- 生成或重载计划 → JDBC 执行 → 按尝试记 trace → 冻结可检查历史。导入路径先快照原件、跳过 JDBC。
- [Main.runPrepared](src/main/java/Main.java) 对同一历史依次运行各检查器汇总 `checkerResults`：仅 `reject` 新建 `bug_N/` 写反例与 `bug.json`，随后由 [RuntimeDataSerializer.outputToPath](src/main/java/util/RuntimeDataSerializer.java) 统一归档。
- Web 为每个任务建独立工作目录；批量实验由 Python 编排，采集后冻结输入再按同一预算比较实现。

### 1.2 按任务定位

| 要改什么 | 优先复用 | 验证 |
| --- | --- | --- |
| CLI、配置与批次 | [Main](src/main/java/Main.java)（`--list-checkers` 列出实现）、[Config](src/main/java/config/Config.java)、[PlanBatch](src/main/java/generator/general/PlanBatch.java) | [MainTest](src/test/java/MainTest.java) |
| 生成、重载、会话随机流 | [GeneralGenerator](src/main/java/generator/general/GeneralGenerator.java)、[ExecutionPlan](src/main/java/generator/ExecutionPlan.java)、[采样边界](docs/plans/workload-and-history.md#plan) | [TransactionPlanTest](src/test/java/TransactionPlanTest.java) |
| JDBC 方言、重试与调度 | [CollectorRegistry](src/main/java/collector/CollectorRegistry.java) 显式注册 `Collector.NAME` 小写（测试与全扫描比对）；[RegisterCollector](src/main/java/collector/RegisterCollector.java)、[DBClient](src/main/java/collector/DBClient.java)（重试在 `RetryingDuty`）、[Schedule](src/main/java/collector/Schedule.java) | [RegisterCollectorTest](src/test/java/collector/RegisterCollectorTest.java) · [接入数据库](docs/development/how-to-check-a-new-database.md) |
| 历史格式、导出与指纹 | [加载器](src/main/java/history/loader/)、[序列化](src/main/java/history/serializer/)、[HistoryFingerprint](src/main/java/util/HistoryFingerprint.java) | [往返测试](src/test/java/HistoryLoaderSerializerTest.java) · [指纹测试](src/test/java/util/HistoryFingerprintTest.java) |
| 检查器适配与判定 | [CheckerCatalog](src/main/java/checker/CheckerCatalog.java)（显式类列表，非运行时 Reflections 扫描）与 [isovista-checkers.json](src/main/resources/isovista-checkers.json)、[CheckerRunner](src/main/java/checker/result/CheckerRunner.java) | [接入步骤](docs/development/how-to-implement-a-new-checker.md) · [清单测试](src/test/java/checker/CheckerCatalogTest.java) |
| PolySI、PolySER 共用逻辑 | [PolyVerifier](src/main/java/checker/PolySI/verifier/PolyVerifier.java)（约束/剪枝）、[PolySolver](src/main/java/checker/PolySI/verifier/PolySolver.java)（求解/冲突）、[MatrixGraph](src/main/java/checker/PolySI/graph/MatrixGraph.java)（可达性） | [PolySI 测试](src/test/java/checker/PolySI/) |
| 固定历史与预期 | [benchmarks/regression/](benchmarks/regression/) → [RegressionSuite](src/main/java/regression/RegressionSuite.java)（109 例） | [清单契约](src/test/java/regression/RegressionManifestContractTest.java) |
| 运行归档与脱敏 | [RunRecord](src/main/java/util/RunRecord.java)、[RuntimeDataSerializer](src/main/java/util/RuntimeDataSerializer.java) → [result_store.py](backend/result_store.py) | [归档测试](src/test/java/util/RuntimeDataSerializerTest.java) · [Web 测试](backend/test_main.py) |
| 配置页、队列、图表和反例 | [API 与存储](#14-fastapi-与-vue-契约) · [组件地图](frontend/README.md#code-map) · [交互规范](frontend/DESIGN.md) | [前端测试](frontend/README.md#browser-smoke-tests) |
| 参数矩阵、采集与复现 | [sweep](scripts/experiments/sweep.py)、[run](scripts/experiments/run.py)、[capture](scripts/experiments/capture.py)、[analyze](scripts/experiments/analyze.py) | [实验测试](scripts/experiments/test_experiment.py) · [交付核验](scripts/experiments/verify_delivery.py) |
| 覆盖目标、依赖图与版本序 | [coverage_campaign](scripts/experiments/coverage_campaign.py)、[directed](scripts/experiments/directed.py)、[dependency_graph](scripts/experiments/dependency_graph.py)、[version_order](scripts/experiments/version_order.py) | [版本顺序测试](scripts/experiments/test_version_order.py) · [轨迹重建](scripts/experiments/graph_report.py) |
| 反例归约和重采比较 | [reduce](scripts/experiments/reduce.py)、[reproduction](scripts/experiments/reproduction.py) | [保留指定环](docs/guides/run-history-reduction.md#preserve-a-marked-cycle) · [归约测试](scripts/experiments/test_reduction.py) |

### 1.3 Java 主流程

[计划](docs/guides/transaction-plans.md)描述事务，`--collect-only` 只采集。[Capture](src/main/java/collector/Capture.java) 构造时校验 `Schedule` 并记尝试，[SmallBankLedger](src/main/java/collector/SmallBankLedger.java) 对账金额与版本（`txn=-1` 为回滚写）。场景入口：[PredicateType](src/main/java/workload/PredicateType.java)、[双读谓词](docs/guides/predicates.md)、[有序扫描](docs/guides/ycsb-scan.md)、[医生值班](docs/guides/doctor-duty.md)、[predicate.py](scripts/experiments/predicate.py)、[duty_run.py](scripts/experiments/duty_run.py)。

- **归档**：`outputToPath` 先把 `current/` 文件移入归档目录，再写脱敏 `config.properties`、`results.yaml`（有结果时）、`run.json`（含 `checkerResults`），最后原子发布 `metadata.json`（含 `checker_results`）。`current/` 残留文件下次启动移入 `workspaces/cli_previous_<UUID>/`（`preservePreviousArtifacts`）；并发 CLI 用独立目录。
- **状态**：`CheckerStatus` 取 `accept`/`reject`/`timeout`/`oom`/`error`/`skipped`，仅前两者是判定；非判定看 `error`、`skipped_reason`、`counterexample_note`。
- **反例**：`reject` 写 `bug_N/bug.json`、`bug_hist.<ext>`（谓词为 `bug_hist.json` 加差异文件）；`counterexample_format=none` 不产图。哈希口径见[三种摘要](docs/plans/workload-and-history.md#projection)。

### 1.4 FastAPI 与 Vue 契约

[FastAPI 路由](backend/main.py)对应 [Vue 请求](frontend/src/api/api.js)；下表路由由 `backend/test_main.py` 对照 OpenAPI 自动校验。UI 细节见[交互规范](frontend/DESIGN.md)。

| 场景 | 查哪里 |
| --- | --- |
| 选择输入 | [run_inputs.py](backend/run_inputs.py) 按共享清单筛 text/Elle。`GET /checkers`、`GET /packaged_histories` 给选项；`POST /upload/` 返 `upload_id`，`POST /run` 收上传标识或 `history_path`。Web 经 stdin 发 `--web-config` 帧 |
| 日志、停止与下载 | `GET /run/{run_id}` 路径段传 `run_uid`；`GET /current_log` 和 `PUT /stop` 用查询参数 `run=<run_uid>`。省略 `run` 会命中最近启动的活跃任务，必须显式传 UID。终态以归档为准 |
| 图和原件 | [graph_view.py](backend/graph_view.py) 按边 ID 区分平行边。`GET /view/{bug_id}` 取图（传 `bug_uid`），预览受限用 `GET /download_dot/{bug_id}`（[图测试](backend/test_graph_view.py)） |
| 错误码与诊断包 | 错误经 `backend/diagnostics.py` 统一映射 `code` 与脱敏；`GET /diagnostics/bundle`（可选 `run` 查询参数）返回脱敏 zip；前端提取文案统一用 [errorMessage.js](frontend/src/utils/errorMessage.js) |
| 阶段和资源 | [metrics.py](backend/metrics.py)；`GET /run_profile/{run_id}` 保留零值、缺失/非有限值给 `null`。堆/RSS/容器口径见[指标范围](docs/plans/checking-and-analysis.md#metrics) |

## 2. 配置与运行

### 2.1 配置键

从[默认配置](config.properties)或[计划样例](examples/plans/)开始。用户键是 [Config.java](src/main/java/config/Config.java) 非 `DEFAULT_` 的 `String` 常量（CI 拒绝文档未知键）；`checker_class`、`history_sha256` 等是 worker 协议键，勿写入。实现与格式查[检查器清单](src/main/resources/isovista-checkers.json)或 `--list-checkers`。

- `checker.isolation` 只收裸单值 `SNAPSHOT_ISOLATION` 或单引号列表 `['SNAPSHOT_ISOLATION']`；双引号 `["X"]`、缺右括号、裸逗号 `A,B` 均失败（只剥 `[]`、空格、单引号）。`history.type` 忽略大小写。
- `db.type` 取 `Collector.NAME` 小写（或 duty-only 产品名），导入用 `db.type=NONE`。PostgreSQL 预装表用 [POSTGRES-SAVE](src/main/java/collector/postgresql/PostgreSQLCollector.java)，空表 upsert 用 [POSTGRES](src/main/java/collector/postgresql_reproduce/PostgreSQLCollector.java)。
- `db.isolation`（执行隔离）与 `checker.isolation`（验证规格）可不同。`workload.sampling=split` 改变计划字节（见[采样差异](docs/guides/run-si-experiment.md#compare-updates-with-a-shared-predecessor)）。
- [Web](README.md#run-this-checkout-with-docker) 默认单任务，`ISOVISTA_MAX_PARALLEL_RUNS` 控并行数，共享机器与数据库资源。

### 2.2 环境与常用命令

Java 用 Temurin JDK 25 + Maven 3.9（`maven.compiler.release` 固定为 `25`，Lombok `1.18.42` 显式声明注解处理器）。Python/Node 版本以 [CI](.github/workflows/ci.yaml) 与 [镜像 CI](.github/workflows/docker-image.yml) 为准。

`pom.xml` 默认排除 `native,slow`，裸 `mvn test` 只跑快速层，**不等于全量**。完整 JUnit 覆盖 = 下表两个互不重叠的门禁之和（非原生 `fast`+`slow`，以及全部 `native` 标签含慢原生测试）：

| 范围 | 命令 | CI |
| --- | --- | --- |
| 本地快速迭代 | `mvn -B test` | 无 |
| 非原生门禁 | `mvn -B -Pslow-tests package`（非原生 `fast`+`slow` 并打 JAR） | `ci.yaml` `java` |
| JDBC 驱动探测 | `java -cp target/DBTest-1.0-SNAPSHOT-shaded.jar scripts/standalone/CheckJdbcDrivers.java` | `ci.yaml` `java` |
| 原生门禁 | `mvn -B -Pnative-tests test`（需 Linux 原生库与外部检查器工具链；CI 与 `dev.py` 附 `--illegal-native-access=deny` 抓漏配并要求 0 跳过） | `ci.yaml` `java-native` |

分层门禁统一入口是 [dev.py](scripts/dev.py)（全局选项 `--backend`/`--container`/`--image` 放子命令前）。`--backend auto` 在 Linux 且本机 JDK 25 时原生跑 Maven，否则复用 `--container` 指定或自建的常驻容器（挂 `isovista-m2` 卷、按字节增量同步源码；创建或复用均校验 java、javac、Maven 为 Temurin 25，拒绝旧 JDK 11 容器；自建镜像默认 `isovista-test-env:local`，构建见 `scripts/standalone/README.md`）：

| 层 | 预算与时机 | 命令（子命令加 `-h` 看参数） | 范围 |
| --- | --- | --- | --- |
| L0 | <5s，改码随手跑 | `python scripts/dev.py l0` | 文档/链接/配置/CLI 参数、Java 包路径一致、Python AST、`git diff --check`；不编译 |
| L1 | <1min，本地定向 | `python scripts/dev.py l1` | 按改动映射 JUnit 类、Python 测试、前端单测与免打包 Vite 浏览器测试；三流并行、Java 文件锁串行；支持 `--files`/`--tests`（仅跑指定 Java 测试）/`--no-browser` |
| L2 | 合并前门禁 | `python scripts/dev.py l2` | 非原生 `package`、`CheckJdbcDrivers`、原生测试、Python 三套 unittest、前端单测/构建/Chromium |
| L3 | 发版前真实环境 | `python scripts/dev.py l3` | `docker build` 当前代码后跑严格回归、真实链路 IT 与 Docker Web 冒烟；有 `--image` 时直接测指定镜像 |

`reg` 用 `test-compile` 薄 classpath 直接跑 `RegressionSuite`（不触发 shade 打包）；`build` 跳过测试编译打 JAR；`diag` 在 `.local/diagnostics/` 导出脱敏诊断包：

```sh
python scripts/dev.py reg --only si-dgraph-reject --jobs 4
python scripts/dev.py build
python scripts/dev.py diag
```

- 默认 `java -jar target/DBTest-1.0-SNAPSHOT-shaded.jar config.properties` 导入 Dgraph 样例并预期 PolySI 拒绝、产出 `conflict.dot`。本地 Web 把 `ISOVISTA_JAR` 指向同版 JAR 绝对路径后运行 `python backend/main.py`，前端见[前端指南](frontend/README.md)；生成负载先备[专用数据库](scripts/standalone/README.md)。
- `RegressionSuite` 默认根目录 `benchmarks/regression`，支持 `--only`、`--probe`、`--jobs`、`--strict`（遇空集或非结论结果非零退出），子进程默认固定 `PYTHONHASHSEED=1`（已显式设置时尊重环境覆盖）。`l3` 与 `docker-image.yml` 一致，全绿后才允许发布 `:main`。

### 2.3 已记录验证状态

历史观测按[检查器与性能](docs/validation.md#checkers)、[重放、重采与 Web](docs/validation.md#delivery)、[数据库与负载](docs/validation.md#milestones)查阅；历史测试数不代表当前规模。12 种产品覆盖仅限医生值班场景。

## 3. 当前风险

- **停止**：`Stopped` 不保证 JDBC 表已删，强杀后先做[只读核查](scripts/standalone/README.md#inspect-possible-jdbc-leftovers-without-modifying-the-database)。
- **判定**：`checker.timeout_ms` 默认 0；设正超时后 `NativeSMTChecker`、`PolySI`、`PolySER` 等 JNI 检查可由 `IsolatedCheckerRunner` 隔离到独立 JVM。按值推断写来源依赖同键写值唯一；[SMT_SI 有界复核](docs/guides/run-si-experiment.md#how-smt_si-confirms-a-register-acceptance)耗尽预算回退投影可能漏判，标记环随求解顺序变化不能单独证明根因等价。
- **恢复**：提交请求未返回时数据库可能已提交。先查[中断检查点](docs/guides/run-si-experiment.md#recover-an-interrupted-capture)，区分冻结重放与重新采集；同一历史多次检查只计一次独立采集。

## 4. 执行路线

实施顺序与验收条件见[实施路线图](docs/plans/11-roadmap.md)，剩余覆盖缺口见[平台目标](docs/plans/README.md#criteria)。`docs/plans/` 只保留跨模块非显然语义和验收标准。
