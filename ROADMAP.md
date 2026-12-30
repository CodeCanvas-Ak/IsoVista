# IsoVista 代码地图

> 代码核对基线 `2d26495` 及其后的检查器、JDBC 和图表重构。初次运行见[快速开始](README.md#run-this-checkout-with-docker)，按任务查[使用指南](docs/README.md)，实测数据见[验证记录](#23-已记录验证状态)。

## 1. 代码地图

### 1.1 数据流

- **生成或重载**　`GeneralGenerator` 生成寄存器计划，显式计划还支持 SmallBank 和七种谓词。采集器执行事务，记录实际返回值和尝试轨迹，再把已提交历史交给检查器。
- **导入**　快照原始文件，加载 text、Elle 或谓词历史，跳过数据库。`CheckerRunner` 统一记录判定、反例和耗时。
- **Web**　Vue → FastAPI 队列 → 每次运行的独立目录 → Java CLI → 归档索引。Web 导入只开放 text 和 Elle。
- **批量实验**　Python 解析 YAML，导入 text 或在 PostgreSQL 采集，冻结历史，逐项在独立容器和 JVM 中检查，离线重建报告。 [寄存器覆盖工具](docs/guides/run-si-experiment.md#register-behaviour-coverage)按隔离级别汇总失败尝试的 SQLSTATE。可用 `--candidates` 从 Java 计划池补缺，附加 `--probe-retry` 时尝试反向写入顺序。[自适应实验](docs/guides/run-si-experiment.md#run-an-adaptive-coverage-campaign)按实际缺口选择受控调度或生成新计划，逐轮采集、检查和更新覆盖，支持离线复核。[定向合成](docs/guides/run-si-experiment.md#synthesize-register-plans-and-compare-schedules)支持 2 至 64 个会话组合七种读写目标及丢失更新、环形写偏斜。自适应实验加 `--directed --directed-sessions N` 可一次合成多个缺口。[逐边对照](docs/guides/run-si-experiment.md#break-a-write-skew-ring)用 `read_changes.py --directed-pair` 核对读值和写者，`cross_spec.py` 用相同历史分别验证 SI 和串行化。只有重新采集观察到的行为才算覆盖。
- **[依赖图实验](docs/guides/run-si-experiment.md#compile-a-dependency-graph)**　`dependency_graph.py` 根据 RW、WR 约束生成单写者寄存器计划、最少读值变化的串行对照和逐边翻转。可用 `graph_source.py` 从已提交历史提取图，`graph_report.py` 从真实轨迹重建依赖，输出 JSON 或桌面 HTML 对照。
- **[多写者与多事务](docs/guides/run-si-experiment.md#solve-version-and-session-orders)**　`version_experiment.py` 接收会话划分、写者集合、读来源和 WW 偏序。`version_order.py` 联合求解 WW、WR、RW 和会话顺序。[非等长会话和重复写](docs/guides/run-si-experiment.md#variable-sessions-and-repeated-writes)使用 `directed/v2`，每键只向外暴露事务的最后一次写。逐键版本组合超过 4,096 时，按共同写者的事务对搜索。实验配置 v2 可附带固定哈希的 `constraints.json`，采集、恢复、重采和离线报告均复核约束。`graph_report.py` 区分实测版本顺序和历史允许的其他解释。`version_report.py` 核对仅改变会话分组的对照。
- **反例归约**　[保留标记环](docs/guides/run-history-reduction.md#preserve-a-marked-cycle)可用 `--preserve-cycle` 指定 PolySI 的参考 DOT，逐次核对事务编号、方向和依赖标签。

### 1.2 按任务定位

| 任务 | 入口 | 关键实现 |
| --- | --- | --- |
| CLI 与参数 | [Main](src/main/java/Main.java) · [Config](src/main/java/config/Config.java) · [ConfigParser](src/main/java/util/ConfigParser.java) | `run`、`runPrepared`、单维扫描和 checker 映射 |
| 生成和执行 | [GeneralGenerator](src/main/java/generator/general/GeneralGenerator.java) · [RegisterCollector](src/main/java/collector/RegisterCollector.java) · [Collector](src/main/java/collector/Collector.java) · [DBClient](src/main/java/collector/DBClient.java) | 会话、采样、JDBC 重试与读值回填 |
| 历史与格式 | [history](src/main/java/history/) · [HistoryFingerprint](src/main/java/util/HistoryFingerprint.java) | 会话、事务、操作、loader、serializer 与指纹 |
| 算法与适配 | [checker](src/main/java/checker/) · [统一结果](src/main/java/checker/result/) | C4 和 PolySI 图检查、VeriStrong 原生实现、Viper 和 Elle 外部进程 |
| 归档与性能 | [RuntimeDataSerializer](src/main/java/util/RuntimeDataSerializer.java) · [RunRecord](src/main/java/util/RunRecord.java) | profile、运行清单、配置脱敏、文件移动 |
| 后端和前端 | [backend](backend/) · [前端代码地图](frontend/README.md#code-map) | `main.py` 管理队列，`run_inputs.py` 管理输入，`result_store.py` 索引归档，`graph_view.py` 解析 DOT |
| 回归 | [Java 测试](src/test/java/) · [回归执行器](src/main/java/regression/) · [固定用例](benchmarks/regression/) | [清单契约](src/test/java/regression/RegressionManifestContractTest.java)核对历史和每条预期判定。固定历史逐项派生独立进程 |
| 实验 | [脚本](scripts/experiments/) · [配置](benchmarks/experiments/) | [同预算 SI 对照](docs/guides/run-si-experiment.md)、离线分析、PolySI 反例归约 |

### 1.3 Java 主流程

1. [Main](src/main/java/Main.java) 按静态 `NAME` 发现具体采集器，跳过抽象基类。通用 JDBC 采集器共用会话执行、初始化和私有表清理，方言差异见[接入指南](docs/development/how-to-check-a-new-database.md)。导入模式可用 `db.type=NONE`。
2. [事务计划](docs/guides/transaction-plans.md)支持 `--save-plans DIR CONFIG`、`--load-plan FILE` 和 `--execute-plan FILE CONFIG`。重载可附 `--sha256 HASH`。未指定种子时整批选取一次。`plans/manifest.jsonl` 记录实例、种子、历史序号和计划哈希。SmallBank 显式计划仅限 H2 和 POSTGRES-SAVE，要求保留 trace，禁止外加调度，金额和版本[分别对账](src/main/java/collector/SmallBankLedger.java)。
3. [寄存器采集](docs/guides/capture-registers.md)在检查前写入 `captures/capture-N/`，含 `capture.json`、`history.txt` 和默认开启的 `trace.jsonl`。`--collect-only` 产生 `collected` 状态，没有判定。导入则保存 `history_source.txt`、`.edn` 或 `.json`。`history_source_sha256` 校验原字节，`history_sha256` 校验加载后的历史。
4. 同一历史可运行多个 checker。`accept`、`reject` 是判定，`timeout`、`oom`、`error`、`skipped` 分列。PolySI 和 PolySER 由 [PolyVerifier](src/main/java/checker/PolySI/verifier/PolyVerifier.java) 统一做内部一致性、约束合并、剪枝和反例输出。[PolySolver](src/main/java/checker/PolySI/verifier/PolySolver.java) 复用 MonoSAT 变量映射和冲突提取，[SI](src/main/java/checker/PolySI/verifier/SISolver.java) 检查组合图，[SER](src/main/java/checker/PolySI/verifier/SERSolver.java) 检查合并依赖图。
5. 拒绝时保留 `bug_N/bug.json`、`bug_hist.*` 和可用图。没有有效图时不提供图文件引用，原因见 `counterexample_note`。在 `<output.path>/<output.run_id>` 写入日志、profile、反例、`results.yaml` 和 `run.json`，最后发布 `metadata.json`。默认 ID 为 `run_<timestamp>`。配置副本移除密码并清洗 URL。
6. 归档失败时保留 `current/`，下次运行将已有非日志产物移入 `workspaces/cli_previous_<uid>/`。并发 CLI 必须使用独立工作目录。

[PredicateType](src/main/java/workload/PredicateType.java) 绑定七种谓词的计划、加载器、采集器、假设和检查入口。显式计划自带调度，观测不足时跳过检查。采集归档保留 `history.json`，检查时按类型保存差异证据。各子集的命令、输入和投影限制见下表。

| 历史类型与指南 | 核对内容 | 主要证据 |
| --- | --- | --- |
| [range](docs/guides/range-insert.md) | 闭区间两次读取间插入一个新键 | `range_diff.json`、`viper_range/` |
| [stock-level](docs/guides/stock-level.md) | 固定订单窗口中的商品身份、库存和阈值 | `stock_level_diff.json` |
| [ycsb-scan](docs/guides/ycsb-scan.md) | v1 单插入、v2 双插入与字段过滤、[v3 更新和删除](docs/guides/ycsb-scan.md#update-and-delete)，[v4 同键超时回滚与重试](docs/guides/ycsb-scan.md#same-key-retry-history)，[v5 三写者与多轮回滚](docs/guides/ycsb-scan.md#three-writers-and-repeated-rollbacks)，核对提交前后的升序前 N 行 | `scan_diff.json` |
| [smallbank-balance](docs/guides/smallbank-balance.md) | 转账前后分表读与联合读的金额、版本 | `balance_diff.json` |
| [rubis-bid](docs/guides/rubis-bid.md) | 公开出价、明细、最高价与领先者 | `auction_diff.json` |
| [twitter-timeline](docs/guides/twitter-timeline.md) | 关注列表与帖子在两次观测间的变化 | `timeline_diff.json` |
| [doctor-duty](docs/guides/doctor-duty.md) | 两笔条件更新、名单、提交尝试和最终人数 | `duty_diff.json`、`duty_versions.txt` |

医生值班的[数据库实测](docs/validation.md#milestones)包含 12 种产品。关系库的 CLI 路径见 [DutyCollector](src/main/java/collector/DutyCollector.java)。MongoDB、Dgraph、DB9 和 YDB 由产品脚本采集，再交给 Java 离线检查。复查前核对[脚本摘要与镜像身份](docs/guides/doctor-duty.md#replay-environment)。
### 1.4 FastAPI 与 Vue 契约

| 接口或边界 | 当前行为 |
| --- | --- |
| `GET /checkers`、`GET /packaged_histories` | `GET /checkers` 从共用的 `isovista-checkers.json` 返回支持 `text`/`elle` 的检查器目录与格式限制；`GET /packaged_histories` 列出 `examples/histories/` 与 `benchmarks/regression/` 内置历史。Vue 配置页动态加载目录并支持选择内置样例、超时与种子 |
| `POST /upload/`、`POST /run` | multipart 上传返回 `upload_id`，提交时将字节复制进 `workspaces/run_<uid>/`。也支持内置仓库样例和回归历史（`history_path`）。后端以私有标准输入管道向配套 JAR 发送 4 字节大端长度和 Java Properties 配置，工作目录不写运行配置。归档写入 `result/run_<uid>/` |
| `GET /run/{run_id}` | 列表与详情透传 `checker_results` 和归档反例索引 `bugs`（`bug_uid`、`checker`、`isolation`）。Vue 以 `run_uid` 定位详情、日志、停止和下载，运行详情页可展开各检查器归档的非空 `assumptions`，也可直接跳转到对应 `bug_uid` 的反例图。旧档仍可用数字 ID。实时端点支持 `?run=<uid>` |
| `PUT /stop?run=<uid>` | 可停止排队或执行中的任务。Linux 终止进程组，Windows 挂接 Job Object 后先通过专用标准输入管道通知 Java 退出，最多等 3 秒让 JDBC 退出钩子运行。仍在运行则用 `taskkill /T /F`，Job Object 兜底清理子孙进程。挂接失败时先发 T 信号给清理钩子，保留根进程供树终止。锁内仅标记状态，终止与归档收尾在线程池完成且不阻塞事件循环，启动中取消可能先返回，需按任务 ID 查询最终状态；归档时同步更新 `metadata.json` 与 `run.json`。主动停止归档为 `Stopped`，准备或执行异常为 `Failed`。Java 已完整产出合法 `Finished` 归档时不被迟到停止覆盖 |
| `GET /view/{bug_id}` | 版本 1 返回 `name`、`nodes`、`edges`、`warnings` 和 `context`，可附 `message` 与 `counterexample`。`in_cycle` 为布尔值，`style` 默认 `solid`，平行边各有 ID，`relate_to` 指向边 ID |
| 图预览和下载 | 聚焦标记环，可展开推导、切完整图、导出 PNG/TikZ。超过 100 个节点或 250 条边时使用网格。解析失败、DOT 超过 4 MiB 或仅有 SVG 时给出说明。`GET /download_dot/{bug_id}` 下载归档原字节 |
| `GET /run_profile/{run_id}` | 忽略旧版 CSV 末尾无名且全空的阶段列。缺失或非有限的测量值返回 `null`，图表保留空缺，实测零值仍为 0。 |
| 存储 | `RunStore`、`BugStore` 每次刷新共享目录清单和元数据，损坏记录单独跳过。后台线程在队列锁外构建索引，发布时同步移除已完成任务。标签写入按稳定 UID 与刷新串行执行。ZIP 按请求独立创建，下载名为 `run-<id>.zip` 或 `bug-<id>.zip`。前端保存配置前移除 `db.password`，后端归档也清洗 URL |
| 环境 | `ISOVISTA_MAX_PARALLEL_RUNS` 默认 1。`ISOVISTA_ROOT` 指向外部工具资产根目录。浏览器通过 `VITE_BACKEND_URL` 访问 API，默认 `http://127.0.0.1:8000/` |

## 2. 配置与运行

### 2.1 配置键

| 分组 | 当前键 |
| --- | --- |
| 数据库 | `db.url`、`db.username`、`db.password`、`db.type`、`db.isolation` |
| 负载 | `workload.type`（生成支持 general、ycsb，后者每事务一次操作，smallbank 仅重载）、`workload.skipgeneration`、`workload.history`、`workload.session`、`workload.transaction`、`workload.operation`、`workload.readproportion`、`workload.key`、`workload.distribution`、`workload.variable`、`workload.seed`（可选，有符号 64 位整数）、`workload.sampling=split`（可选，启用 general/v2 分离会话及用途的随机流，省略保持 v1 计划字节，见[共享前驱对照](docs/guides/run-si-experiment.md#compare-updates-with-a-shared-predecessor)） |
| 已有历史 | `history.path`、`history.type`（`text`、`elle` 或 CLI 专用的 `range`、`stock-level`、`ycsb-scan`、`smallbank-balance`、`rubis-bid`、`twitter-timeline`、`doctor-duty`） |
| checker | `checker.isolation`，支持单个值或列表字符串，`checker.timeout_ms`（0 表示不超时）、`checker.elle_plot`（可选，归档 Elle 的 SVG 反例图，需要 graphviz） |
| 输出与性能 | `profiler.enable`、`output.path`、`output.run_id`（仅允许 `[A-Za-z0-9._-]{1,128}`） |

`COCKROACHDB`、`YUGABYTEDB`、`OCEANBASE`、`TIDB-OPTIMISTIC`、`TIDB-PESSIMISTIC` 仅用于 `--execute-plan` 的 doctor-duty 路径。通用 Collector 注册名为 `MYSQL`、`POSTGRES`、`POSTGRES-SAVE`、`H2`、`MARIA`。其中 `POSTGRES` 指向 `collector.postgresql_reproduce`，普通 `collector.postgresql` 使用 `POSTGRES-SAVE`，不要按目录名猜配置。

`db.isolation` 决定数据库如何执行事务。`checker.isolation` 选择验证规格和实现。以[清单](src/main/resources/isovista-checkers.json)或打包 CLI 的 `--list-checkers` 为准。

| 配置值 | 实现 |
| --- | --- |
| `READ_COMMITTED` / `REPEATABLE_READ` / `READ_ATOMICITY` / `TRANSACTIONAL_CAUSAL_CONSISTENCY` | `C4` |
| `SNAPSHOT_ISOLATION` | `PolySI`，含受限 stock-level、ycsb-scan、smallbank-balance、rubis-bid、twitter-timeline 和 doctor-duty 版本投影 |
| `TIMELINE_SNAPSHOT_ISOLATION` | [TimelineSnapshot](src/main/java/checker/TimelineSnapshot.java)，仅 twitter-timeline |
| `AUCTION_SNAPSHOT_ISOLATION` | [AuctionSnapshot](src/main/java/checker/AuctionSnapshot.java)，仅 rubis-bid |
| `BALANCE_SNAPSHOT_ISOLATION` | [BalanceSnapshot](src/main/java/checker/BalanceSnapshot.java)，仅 smallbank-balance |
| `SCAN_SNAPSHOT_ISOLATION` | [ScanSnapshot](src/main/java/checker/ScanSnapshot.java)，仅 ycsb-scan |
| `STOCK_SNAPSHOT_ISOLATION` | [StockSnapshot](src/main/java/checker/StockSnapshot.java)，仅 stock-level |
| `SERIALIZABLE` | `SMT_SER` |
| `POLYSI_SERIALIZABLE` | `PolySER`，支持 text 和 doctor-duty 版本投影。与 `SMT_SER` 一样解析到 `SERIALIZABLE` |
| `VIPER_SNAPSHOT_ISOLATION` | `Viper`，支持 text 和受限 range |
| `RANGE_SNAPSHOT_ISOLATION` | [RangeSnapshot](src/main/java/checker/RangeSnapshot.java)，仅受控双读 range |
| `POLYSI+_SNAPSHOT_ISOLATION` | `SMT_SI` |
| `ELLE_TRANSACTIONAL_CAUSAL_CONSISTENCY` | `ELLE_TCC`。内部枚举为 `CAUSAL_CONSISTENCY`，Elle 命令使用 `causal-cerone` |

### 2.2 环境与常用命令

从仓库根目录运行。Java 用 **JDK 11** 和 Maven 3.9，JDK 25 与 Lombok 1.18.26 不兼容。Python CI 基线为 3.10，安装[后端依赖](backend/requirements.txt)和[实验依赖](scripts/experiments/requirements.txt)。前端用 Node 24。完整检查需要 Linux 兼容的原生库、求解器和外部工具，优先复用容器。

后端默认允许本机浏览器来源。额外来源通过 `ISOVISTA_WEB_ORIGINS` 传入逗号分隔的完整 origin。单文件持久化限额 `ISOVISTA_MAX_UPLOAD_BYTES` 默认 67108864 字节，超限返回 HTTP 413。代理仍需限制请求体、认证和存储配额。归档与运行中的 CSV 均由 [metrics.py](backend/metrics.py) 在线程池读取。

**局部快测**　按改动选择一项或一组。Maven 可直接替换测试类名。

```bash
mvn -B -DexcludedGroups=native test
python -m unittest discover -s backend
python -B -m unittest discover -s scripts/experiments
node --test "frontend/src/**/*.test.js"
```

**完整 Java 回归与打包**　`RegressionSuiteTest` 会派生子进程运行固定历史，留给涉及 checker、适配或交付的完整验证。同时核对 JUnit 实际发现数和清单中的跳过、错误数。

```bash
mvn -B clean test
mvn -B -DskipTests package
java -jar target/DBTest-1.0-SNAPSHOT-shaded.jar config.properties
```

仓库默认配置导入 Dgraph 样例，预期 PolySI 返回 `reject` 并生成 `conflict.dot`。如需单独验证打包产物，运行 `java -cp target/DBTest-1.0-SNAPSHOT-shaded.jar regression.RegressionSuite --strict benchmarks/regression`。Docker CI 按摘要选取运行镜像，执行 `regression.RegressionSuite --strict`。严格模式下未发现任何检查、缺少依赖、超时或判定不符均会失败。输出的 `total_ms` 含子进程开销，`verify_ms` 为 CheckerRunner 的测量值。单独用 `--probe --only si-` 探查 SI 用例时仅报告实际结果。

只有 Docker 时，先按[快速开始](README.md#run-this-checkout-with-docker)初始化子模块，在根目录构建测试环境。依赖已缓存时可为 Maven 加 `-o`。

```bash
docker build -t isovista:local .
docker build -f scripts/standalone/test-env.Dockerfile -t isovista-test-env:local .
docker run --init --rm -v "${PWD}:/workspace" -v isovista-m2:/root/.m2 -w /workspace isovista-test-env:local mvn -B clean test
```

**运行实验**　[工作负载默认例](docs/guides/workload-defaults.md)覆盖寄存器、list-append、blind-write、YCSB 点读写和 SmallBank。[对照指南](docs/guides/run-si-experiment.md)说明如何导入历史、按计划采集、扫描和续跑。`python scripts/experiments/sweep.py benchmarks/experiments/si-sweep.yaml` 可离线预览规模。实验切换脚本版本后，请用原版续跑旧归档。

**本地 Web**　请用同一版本打包 Java 和后端。将环境变量 `ISOVISTA_JAR` 指向新构建的 `target/DBTest-1.0-SNAPSHOT-shaded.jar`，也可将该文件复制到仓库根目录。旧 JAR 不支持内部参数 `--web-config`，后端不会退回明文文件。执行 `python backend/main.py`。另在 `frontend/` 执行 `npm ci`、`npm run dev`。生成负载需要[专用数据库](scripts/standalone/README.md)和建表、删表权限。只上传历史可用 [Docker 演示](README.md#run-this-checkout-with-docker)。构建与浏览器验证见[前端指南](frontend/README.md#browser-smoke-tests)。

### 2.3 已记录验证状态

- [历史实测](docs/validation.md)按[检查器与性能](docs/validation.md#checkers)、[重放、重采与 Web](docs/validation.md#delivery)、[M1–M7 数据库与负载](docs/validation.md#milestones)归档。数据库覆盖按产品去重，值班用例的覆盖范围不能外推到其他负载。
- [CI](.github/workflows/ci.yaml)运行非 native Java 测试、打包、Python 测试、前端构建和固定响应的浏览器测试。[Docker Image CI](.github/workflows/docker-image.yml)在同一镜像上执行严格回归与真实 Web 测试，两项通过后才更新主分支镜像标签。严格回归容器设置 [PYTHONHASHSEED=1](docs/guides/run-si-experiment.md#compare-viper-input-order) 以稳定 Viper 输入顺序，镜像默认环境不变。用当前提交的工作流和本地报告判断本轮验证结果。

## 3. 当前风险

- **停止与清理**　Windows 在 Job Object 挂接失败时也会给退出钩子 3 秒清理时间，再按根 PID 终止进程树。强制结束或 JDBC 阻塞仍可能留下私有表。新版 Web 与 JAR 会把未确认删除的寄存器表名写入失败或停止归档的 `error`，须在原库核实。`Stopped` 只表示任务停止。[三库停止探针](scripts/standalone/README.md#stop-a-running-jdbc-workload)核对会话、表和恢复。后端进程中断时，可用[只读核查工具](scripts/standalone/README.md#inspect-possible-jdbc-leftovers-without-modifying-the-database)汇总工作目录和归档证据，再与原库表清单比对。
- **超时**　支持当前格式的 PolySI、PolySER、SMT_SI、SMT_SER 在 `checker.timeout_ms>0` 时进入[独立 JVM](src/main/java/checker/result/IsolatedCheckerRunner.java)。超时销毁子进程树。固定回归每项自带独立 JVM，避免嵌套。外部工具使用独立进程，退出失败或缺失结果不能计作判定。
- **判定与解释**　读来源推断要求同键写值唯一，PolySI、PolySER 和 SMT 对重复写值报错。PolySI 和 PolySER 先复用首轮冲突，必要时再做一次无剪枝求解。无法确认有向环时保留拒绝和说明。更换版本或求解顺序可能改变所选环。Elle 的 SVG 依赖 Graphviz，Viper 无反例图。
- **SMT_SI 边界**　稀疏事务号在原生输入中压紧。寄存器历史的原生接受还要经过[写冲突、提交与事件顺序复核](docs/guides/run-si-experiment.md#how-smt_si-confirms-a-register-acceptance)。事件检查按每键隐式段扫描、读屏障压缩与延迟开启/写汇拓扑调度消除跨会话热键的二次项展开，在 2,048 事务和 8,192 事件以内使用有界搜索。超过任一限制、仍在 16,384 事务和 65,536 事件以内时，跳过可达矩阵，检查一次拓扑排序。必需边成环可判不可行，满足全部约束的顺序可判可行。候选顺序不满足约束、超过新上限或搜索耗尽时记录不完整并尝试投影复核（依次剥离只读观察者、未观测盲写与未观测写者）。投影可行不能证明原历史可行，仍可能漏判。
- **采集与重放**　同一计划可以有不同的交错和读值。硬中断可能丢失未刷新的 trace 尾部。提交意图缺少结果时不能推断提交成功。带 `incomplete` 标记的采集不能用于判定。v2 批量采集在写总清单前中断时，可[离线核对检查点](docs/guides/run-si-experiment.md#recover-an-interrupted-capture)，将可重放历史与需重采的案例分开。采集器启动前先写检查点。重采组中有启动或失败记录、采集目录或输入历史的案例列入 `possibly_executed`，原实例可能仍在执行或已提交。交付与恢复生成的 YAML 用 `input_sha256` 固定历史、计划和调度，整批复制后再次核对，通过后才执行。用 `--verify-recovery` 对照中断归档离线验收各非空组，单列未知预期的观测。text 导入保留提交结果，不能直接用于 JDBC 重放。
- **比较范围**　同预算比较限 text 寄存器历史，三种 SI 实现和两种 SER 实现各自成组。v2 采集矩阵与参数扫描均支持 PostgreSQL 的 RC、RR、SERIALIZABLE 及 SI/SER 检查（受控交错含 repeat-read 与 write-skew）。未知预期分组报告。谓词仅覆盖上表的受控场景。完整 TPC-C、任意 SQL 和任意多写者未验证。
- **性能口径**　[实验统计](docs/plans/checking-and-analysis.md#metrics)中的 `peak_cgroup_bytes` 包含子进程及计费缓存。`*-profile.csv` 的 `memory(KB)` 按 1024 字节计，取同一扫描点各次检查的最大采样值。JVM 堆由线程共享，阶段采样不能表示单线程独占内存。阶段时间取末次，缺失阶段填 0。`runtime_info.csv` 另计 JVM 堆和登记子进程 RSS。Web 并发共享机器和数据库资源。

## 4. 执行路线

[实施路线图](docs/plans/11-roadmap.md)维护阶段依赖与通过条件。[平台目标](docs/plans/README.md#criteria)区分已验证范围和剩余缺口。交付时分别验证[冻结输入重放和数据库重采](docs/guides/run-si-experiment.md#verify-replay-and-recapture)，按需比较[标记环和复现率](docs/guides/run-history-reduction.md#compare-marked-cycles)。
