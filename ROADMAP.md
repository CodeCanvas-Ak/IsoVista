# IsoVista 代码地图

> 2026-12-29 · 基于 `51af2fb` 及本轮 SMT_SI 会话顺序复核。历史实测见[验证记录](#23-已记录验证状态)。[使用指南](docs/README.md)。

## 1. 代码地图

### 1.1 数据流

```text
计划    GeneralGenerator → TransactionPlan 或 SmallBankPlan 显式输入 → JDBC Collector → 实测历史 ─┐
范围    RangePlan → 双连接 RangeCollector → RangeHistory → RangeSnapshot / Viper
竞拍    AuctionPlan → AuctionCollector → AuctionHistory → AuctionSnapshot / PolySI
时间线  TimelinePlan → TimelineCollector → TimelineHistory → TimelineSnapshot / PolySI
值班    DutyPlan → DutyCollector → DutyHistory → PolySI / PolySER
余额    BalancePlan → BalanceCollector → BalanceHistory → BalanceSnapshot / PolySI
扫描    ScanPlan → ScanCollector → ScanHistory → ScanSnapshot / PolySI
库存    StockLevelPlan → StockLevelCollector → StockLevelHistory → StockSnapshot / PolySI
导入    text / Elle → 原始文件快照 → Loader → 历史 ──┴→ CheckerRunner → 结果、反例与运行归档

Web     Vue → FastAPI 队列 → 独立工作目录 → Java CLI → 归档索引 → Vue
实验    YAML → 导入 text 或按计划实测 PostgreSQL → 固定 text 快照 → 每项独立 Docker/JVM → 测量归档 → 离线分析
```

### 1.2 按任务定位

| 任务 | 入口 | 关键实现 |
| --- | --- | --- |
| CLI 与参数 | [Main](src/main/java/Main.java) · [Config](src/main/java/config/Config.java) · [ConfigParser](src/main/java/util/ConfigParser.java) | `run`、`runPrepared`、单维扫描和 checker 映射 |
| 生成和执行 | [GeneralGenerator](src/main/java/generator/general/GeneralGenerator.java) · [Collector](src/main/java/collector/Collector.java) · [DBClient](src/main/java/collector/DBClient.java) | 会话、采样、JDBC 重试与读值回填 |
| 历史与格式 | [history](src/main/java/history/) · [HistoryFingerprint](src/main/java/util/HistoryFingerprint.java) | 会话、事务、操作、loader、serializer 与指纹 |
| 算法与适配 | [checker](src/main/java/checker/) · [统一结果](src/main/java/checker/result/) | C4 和 PolySI 图检查、VeriStrong 原生实现、Viper 和 Elle 外部进程 |
| 归档与性能 | [RuntimeDataSerializer](src/main/java/util/RuntimeDataSerializer.java) · [RunRecord](src/main/java/util/RunRecord.java) | profile、运行清单、配置脱敏、文件移动 |
| 后端和前端 | [backend](backend/) · [前端代码地图](frontend/README.md#code-map) | `main.py` 管理队列，`run_inputs.py` 管理输入，`result_store.py` 索引归档，`graph_view.py` 解析 DOT |
| 回归 | [Java 测试](src/test/java/) · [回归执行器](src/main/java/regression/) · [固定用例](benchmarks/regression/) | `TestSIVerifier` 和 `TestSERVerifier` 共用 `VerifierCases`。固定历史用例按清单派生独立进程 |
| 实验 | [脚本](scripts/experiments/) · [配置](benchmarks/experiments/) | [同预算 SI 对照](docs/guides/run-si-experiment.md)、离线分析、PolySI 反例归约 |

七种谓词历史统一在 [PredicateType](src/main/java/workload/PredicateType.java) 绑定类型、加载器、计划、采集器、检查入口和假设。新增类型还需核对计划解析、检查器能力及适配实现。Web 仍只提供 text 和 elle。独立产品的值班实验通过 [duty_run.py](scripts/experiments/duty_run.py) 记录脚本摘要和镜像 ID，适用范围与旧档处理见[值班指南](docs/guides/doctor-duty.md#replay-environment)。

### 1.3 Java 主流程

[事务计划指南](docs/guides/transaction-plans.md)提供可执行样例。CLI 的 `--save-plans DIR CONFIG` 离线生成，`--load-plan FILE` 只读重载，`--execute-plan FILE CONFIG` 采集并检查单份计划。后两者可加 `--sha256 HASH`，也支持[显式 SmallBank 计划](docs/guides/workload-defaults.md#smallbank-transactions)。SmallBank 不含种子，仅支持 H2 和 POSTGRES-SAVE，要求开启 trace 且不指定调度。[业务对账](src/main/java/collector/SmallBankLedger.java)写入 `capture.json.smallbank`，操作事件的 `cents` 为余额，`value` 为写版本。FastAPI 和 Vue 保留原有通用负载流程。自动生成与执行重载文件都会在采集前写入 `plans/point-N-history-I.json` 和 `plans/manifest.jsonl`，随运行归档。清单包含 `instance_id`、种子、历史序号和 `plan_sha256`。生成计划未指定种子时整批选取一次。FastAPI 可透传字符串 `workload_seed`，Vue 默认省略。文件操作仅限 CLI。

[采集指南](docs/guides/capture-registers.md)介绍 `--collect-only`、`--no-trace` 和与 `--execute-plan` 配套的 `--schedule FILE`。每次采集在检查前写入 `captures/capture-N/`，包含 `capture.json`、`history.txt` 和默认开启的 `trace.jsonl`。归档的 `run.json.captures` 按执行顺序逐次引用文件和哈希，重复历史也各占一项。只采集时 `run.json.status=collected`，没有 checker 判定。FastAPI 继续读取 `metadata.json`，Vue 对空结果显示无检查详情。

1. `Main.run` 在扫描 checker 前校验 `db.type`。实现类按静态 `NAME` 发现，通过 `Properties` 构造。Java CLI 和回归共用 [CheckerCatalog](src/main/java/checker/CheckerCatalog.java)，`--list-checkers` 可独立输出 [JSON 清单](src/main/resources/isovista-checkers.json)。导入模式允许 `db.type=NONE`。
2. `workload.skipgeneration=false` 生成负载，在专用 `dbtest` 中为每次采集创建并清理独立表。为 `true` 时快照 `history.path`，再按 `history.type` 加载，跳过数据库。归档保留 `history_source.txt` 或 `history_source.edn` 的字节、相对路径和 SHA-256。
3. 每份历史可依次运行多个 checker。`accept` 和 `reject` 表示判定。`timeout`、`oom`、`error`、`skipped` 单列。Viper 使用独立目录，成功退出且取得本次布尔结果才计入判定。JNI checker（`NativeSMTChecker` 的 `SMT_SI`/`SMT_SER`、`PolySI`、`PolySER`）在 `timeout_ms>0` 且自身支持该 `historyType` 时，由 `CheckerRunner` 统一路由到 `IsolatedCheckerRunner` 独立工作 JVM 执行（覆盖 `text`、`elle` 和已支持谓词，含 CLI 与 Web `java -jar` 路径），超时硬杀子进程树；`timeout_ms<=0`、非 JNI checker 或不支持该格式时保持原进程内语义。`elle` 有原始导入文件时按原字节传给子 JVM，否则按 loader 兼容编码（含 `:fail`/abortedWrites）序列化；谓词经 `PredicateHistory.JSON` 传递并保留 `assumption` 和 `limitation` 语义，投影副文件（如 `duty_versions.txt`）回拷调用方归档目录。
4. 拒绝时保存 `current/bug_N/bug.json` 及 `bug_hist.txt` 或 `bug_hist.edn`。反例标明 checker、隔离、历史哈希和图格式。没有图时标明 `counterexample_format=none`。
5. 在 `<output.path>/<output.run_id>` 写入日志、profile、反例、`results.yaml` 和 `run.json`，最后发布 `metadata.json`。默认 ID 为 `run_<timestamp>`。清单按 snake_case 序列化，状态为小写。配置副本移除 `db.password` 并清洗 `db.url` 中的密码与敏感参数。
6. 文件移动失败向上传播。失败时保留 `current/`，下一次执行将已有非日志产物移入 `workspaces/cli_previous_<uid>/`。多个 CLI 进程要使用独立工作目录。

[范围查询指南](docs/guides/range-insert.md)使用同一 CLI 的 `--load-plan`、`--execute-plan`、`--collect-only` 和历史导入。显式 [RangePlan](src/main/java/generator/RangePlan.java) 自带交错顺序，要求保留 trace。仅 H2 和 POSTGRES-SAVE 的 RC、RR 可执行。[RangeCollector](src/main/java/collector/RangeCollector.java) 在独立表执行两次闭区间读取和一次新键插入，保存 `captures/capture-1/history.json`、SQL、实际隔离及每步返回证据。[RangeHistory](src/main/java/history/RangeHistory.java) 使用原始 JSON 文件的 SHA-256。导入快照为 `history_source.json`。不完整观测会跳过检查，完整观测生成 `range_diff.json`，拒绝时同时保留 `bug_hist.json`。Viper 的转换输入在 `viper_range/`。新增格式及选择仅用于 CLI，FastAPI 与 Vue 的输入仍限 text、Elle。

[Stock-Level 指南](docs/guides/stock-level.md)覆盖 TPC-C 的三表子集。显式 [StockLevelPlan](src/main/java/generator/tpcc/StockLevelPlan.java) 使用同一组 CLI 命令和固定调度。[StockLevelCollector](src/main/java/collector/StockLevelCollector.java) 记录订单窗口、去重后的本仓库存和低库存集合。[StockLevelHistory](src/main/java/history/StockLevelHistory.java) 与 range 共用有序采集和归档。结果包含 `stock_level_diff.json`，符合[投影约束](src/main/java/checker/PolySI/StockProjection.java)时 PolySI 另存 `stock_versions.txt`，拒绝时可输出 DOT。FastAPI 和 Vue 不开放 stock-level 输入。

[YCSB Scan 指南](docs/guides/ycsb-scan.md)使用独立的 [ScanPlan](src/main/java/generator/ycsb/ScanPlan.java) 和双连接 [ScanCollector](src/main/java/collector/ScanCollector.java)。在 H2 和 POSTGRES-SAVE 上从起始字符串键升序取前 N 条，B 在 A 的两次读之间插入并提交。[ScanHistory](src/main/java/history/ScanHistory.java) 记录起点、方向、上限和实际行序。`scan_diff.json` 并列初始窗口、插入后窗口及两次实际返回，单列被挤出的尾行。PolySI 仅在[可投影](src/main/java/checker/PolySI/ScanProjection.java)时输出 `scan_versions.txt`。限 CLI，FastAPI 和 Vue 仍只导入 text、Elle。

[SmallBank Balance 指南](docs/guides/smallbank-balance.md)使用独立的 [BalancePlan](src/main/java/generator/smallbank/BalancePlan.java)。[BalanceCollector](src/main/java/collector/BalanceCollector.java)建 Account、Savings、Checking 三张私有表，按姓名分两次读单客户余额或重复联合读取两位客户。两条读语句之间提交一次 Amalgamate。提交后从独立连接核对八条余额，在 `capture.json` 保留 `final_balances` 和 `final_cents`。[BalanceHistory](src/main/java/history/BalanceHistory.java) 保存金额和版本，生成 `balance_diff.json`。PolySI 在[可投影](src/main/java/checker/PolySI/BalanceProjection.java)时写入 `balance_versions.txt`。仅 CLI，FastAPI 和 Vue 沿用原有格式。

[RUBiS StoreBid 指南](docs/guides/rubis-bid.md)使用 [AuctionPlan](src/main/java/generator/rubis/AuctionPlan.java) 和 [AuctionCollector](src/main/java/collector/AuctionCollector.java)。A 分表读拍品摘要和出价明细，或重复两次 LEFT JOIN。B 在两条语句之间提交出价，同时更新笔数、最高价和领先者。提交后独立连接核对 `capture.json` 中的 `final_items`、`final_bids`。[AuctionHistory](src/main/java/history/AuctionHistory.java) 保留出价顺序，在 `auction_diff.json` 显示按明细重算的摘要。PolySI 在[可转换](src/main/java/checker/PolySI/AuctionProjection.java)时保存 `auction_versions.txt`。仅 CLI，FastAPI 和 Vue 仍只导入 text、Elle。

[Twitter 时间线指南](docs/guides/twitter-timeline.md)使用 [TimelinePlan](src/main/java/generator/twitter/TimelinePlan.java) 和 [TimelineCollector](src/main/java/collector/TimelineCollector.java)。A 先读关注列表再按原参数查询帖子，或重复两次 LEFT JOIN。B 在中间提交关注变化、发帖或两者。独立连接核对 `final_following` 和 `final_tweets`。[TimelineHistory](src/main/java/history/TimelineHistory.java) 在 `timeline_diff.json` 标明提交前后均不可见的帖子。[PolySI](src/main/java/checker/PolySI/TimelineProjection.java) 可投影时保存 `timeline_versions.txt`。仅 CLI，FastAPI 和 Vue 仍只导入 text、Elle。

[医生值班指南](docs/guides/doctor-duty.md)使用 [DutyPlan](src/main/java/generator/literature/DutyPlan.java) 和 [DutyCollector](src/main/java/collector/DutyCollector.java)。[ScheduledCollector](src/main/java/collector/ScheduledCollector.java) 共用连接、隔离校验、轨迹和归档。[PredicateCollector](src/main/java/collector/PredicateCollector.java) 保留已有单写者调度。值班实验记录两名写者更新后的计数、完整名单、事务终态和独立连接核对的最终状态。H2、POSTGRES-SAVE、MYSQL 和 MARIA 的值班谓词仅在并发调度额外支持 `db.isolation=TRANSACTION_SERIALIZATION`（JDBC 8）。两种 InnoDB 产品回读会话隔离和存储引擎，JDBC 8 并发计数记录 `count_intervals_ns`。死锁要求 `40001` 和 `1213`，锁等待超时 `1205` 保留不完整记录。[DutyHistory](src/main/java/history/DutyHistory.java) 生成 `duty_diff.json`，[版本投影](src/main/java/checker/PolySI/DutyProjection.java) 在 `duty_versions.txt` 中排除回滚及中止事务。仅 CLI，Web 导入仍限 text、Elle。

[CockroachDB 值班](docs/guides/doctor-duty.md#cockroachdb)仅开放 CLI 显式计划，五份计划均限 JDBC 8。pgJDBC 连接后先核对服务端版本，两会话分别回读隔离和 SQL 节点。并发组在 A 更新后才启动 B，B 首次使用 HIGH 优先级。[RetryingDuty](src/main/java/collector/RetryingDuty.java) 记录客户端可见尝试，每笔最多三次。遇到 40001 整笔回滚，首轮结束后重做更新、计数与业务决定。发生重试时 `schedule_complete=false`，不能当作原始交错。若最终可对账，仍可检查实际历史。[DutyAttempts](src/main/java/history/DutyAttempts.java) 按顺序验证 v2 所有尝试，投影只用最后确认提交的版本。40003、连接失败、取消和重试耗尽保留不完整标记。FastAPI 与 Vue 未增加数据库选项或新历史输入。

CockroachDB 的 `commits.jsonl` 在提交前强制写入意图，提交返回后再写结果。孤立意图只能说明结果待核实。轨迹写失败时停止采集，保留原始异常和诊断。数据库与文件系统之间仍有崩溃窗口。

[TiDB 双模式](docs/guides/doctor-duty.md#tidb)仅支持显式医生值班计划和 JDBC 4。复用 Connector/J，建表前核对产品，在两会话设置并回读事务模式、隔离及重试上限 0。历史沿用 v1。独立同键冲突对照走 MySQL 客户端，不进入检查历史。FastAPI 与 Vue 输入保持不变。

[Dgraph 值班](docs/guides/doctor-duty.md#dgraph) 由 Python 调用 DQL HTTP 接口，在独立容器内执行五份值班计划。用 UID 标识医生，核对 active 写入、完整名单、开始和提交时间戳。复查时按原响应重放客户端请求，并将 v1 历史交给 Java。与默认导入的 Dgraph 历史分开，无 JDBC 或 Web 新入口。

[YDB 值班](docs/guides/doctor-duty.md#ydb) 用 Python Query Service 的三个独立会话采集。v2 的 `ydb_aborted` 只接受原生 `errorCode=400040`，不填 SQLSTATE。实测脚本同时要求锁失效问题码 2001。未知结果 400170 不重试。沿用 Java 离线检查，无 FastAPI 或 Vue 新入口。

[DB9 云端值班](docs/guides/doctor-duty.md#db9) 用 psycopg 和校验主机名的 TLS 连接专用云库。三条会话核对产品及会话身份。写者回读实际隔离和事务号，第三条连接核对最终状态。按[请求日志](scripts/experiments/duty_journal.py)重建 v1 历史，交给 Java 离线检查。仅实验脚本读取环境变量，不新增 JDBC 配置、FastAPI 或 Vue 入口。

[MongoDB 值班](docs/guides/doctor-duty.md#mongodb) 由 Python 调用原生 mongosh 采集，复用五份计划与 v1 历史，Java 离线检查。事务使用 snapshot 读、majority 提交，分别校验会话重叠、读集、提交结果与最终名单。故障对照独立保存。没有新增 JDBC 注册名或 Web 入口。

[OceanBase 值班](docs/guides/doctor-duty.md#oceanbase) 只接入 CLI，使用 MySQL Connector/J。建表前核对 CE 版本、MySQL 模式与用户租户，两条连接回读隔离级别。JDBC 2、4 支持五组计划，8 仅限并发计划。沿用 v1 历史，不做客户端重试。Web 输入保持不变。

[YugabyteDB 值班](docs/guides/doctor-duty.md#yugabytedb) 仅支持显式 CLI 计划和 JDBC 2、4。复用 pgJDBC，核对 YSQL 版本并在每次更新后、计数前比较会话与实际隔离，拒绝 RC 回退至 RR。复用 v2 重试及提交日志，无优先级覆盖。Web 输入保持不变。

PolySI、PolySER 和 SMT 的读来源推断要求同键写值唯一。重复写值经公共校验返回 `error`，不计为隔离异常。该守卫同样保护原生 SMT：实测特定多笔重复写值触发原生 acyclic-minisat 的 `Assertion '0' failed`（SIGABRT）会终止整个 JVM。SMT 先检查内部一致性，再调用原生求解，每次使用独立临时目录。未生成有效解释时保留拒绝判定和说明，不引用空 DOT。性能 CSV 的 time 按当前点的检查计时平均值记录，不再用阶段和截断。阶段数值取最后一次检查，缺失阶段在 CSV 中填 0，不能据此推断该阶段实际耗时。

### 1.4 FastAPI 与 Vue 契约

| 接口或边界 | 当前行为 |
| --- | --- |
| `POST /upload/`、`POST /run` | multipart 上传返回 `upload_id`，提交时将字节复制进 `workspaces/run_<uid>/`。也支持仓库样例和回归历史。归档写入 `result/run_<uid>/` |
| `GET /run/{run_id}` | 列表与详情透传 `checker_results`。Vue 以 `run_uid` 定位详情、日志、停止和下载，以 `bug_uid` 定位反例。旧档仍可用数字 ID。实时端点支持 `?run=<uid>` |
| `PUT /stop?run=<uid>` | 可停止排队或执行中的任务；Linux 终止进程组，Windows 挂接 Job Object 后先通过专用标准输入管道通知 Java 退出，最多等 3 秒让 JDBC 退出钩子运行。仍在运行则用 `taskkill /T /F`，Job Object 兜底清理子孙进程。挂接失败时直接走强制停止。锁内仅标记状态，终止与归档收尾在线程池完成且不阻塞事件循环，返回前归档 `metadata.json` 与 `run.json` 已一致落盘。主动停止归档为 `Stopped`，准备或执行异常为 `Failed`；Java 已完整产出合法 `Finished` 归档时不被迟到停止覆盖 |
| `GET /view/{bug_id}` | 版本 1 返回 `name`、`nodes`、`edges`、`warnings` 和 `context`，可附 `message` 与 `counterexample`。`in_cycle` 为布尔值，`style` 默认 `solid`，平行边各有 ID，`relate_to` 指向边 ID |
| 图预览和下载 | 聚焦标记环，可展开推导、切完整图、导出 PNG/TikZ。超过 100 个节点或 250 条边时使用网格。解析失败、DOT 超过 4 MiB 或仅有 SVG 时给出说明。`GET /download_dot/{bug_id}` 下载归档原字节 |
| 存储 | `RunStore`、`BugStore` 每次刷新共享目录清单和元数据，损坏记录单独跳过。后台线程在队列锁外构建索引，发布时同步移除已完成任务。标签写入按稳定 UID 与刷新串行执行。ZIP 按请求独立创建，下载名为 `run-<id>.zip` 或 `bug-<id>.zip`。前端保存配置前移除 `db.password`，后端归档也清洗 URL |
| 环境 | `ISOVISTA_MAX_PARALLEL_RUNS` 默认 1。`ISOVISTA_ROOT` 指向外部工具资产根目录。浏览器通过 `VITE_BACKEND_URL` 访问 API，默认 `http://127.0.0.1:8000/` |

## 2. 配置与运行

### 2.1 配置键

| 分组 | 当前键 |
| --- | --- |
| 数据库 | `db.url`、`db.username`、`db.password`、`db.type`、`db.isolation` |
| 负载 | `workload.type`（生成支持 general、ycsb，后者每事务一次操作，smallbank 仅重载）、`workload.skipgeneration`、`workload.history`、`workload.session`、`workload.transaction`、`workload.operation`、`workload.readproportion`、`workload.key`、`workload.distribution`、`workload.variable`、`workload.seed`（可选，有符号 64 位整数） |
| 已有历史 | `history.path`、`history.type`（`text`、`elle` 或 CLI 专用的 `range`、`stock-level`、`ycsb-scan`、`smallbank-balance`、`rubis-bid`、`twitter-timeline`、`doctor-duty`） |
| checker | `checker.isolation`，支持单个值或列表字符串，`checker.timeout_ms`（0 表示不超时）、`checker.elle_plot`（可选，归档 Elle 的 SVG 反例图，需要 graphviz） |
| 输出与性能 | `profiler.enable`、`output.path`、`output.run_id`（仅允许 `[A-Za-z0-9._-]{1,128}`） |

`COCKROACHDB`、`YUGABYTEDB`、`OCEANBASE`、`TIDB-OPTIMISTIC`、`TIDB-PESSIMISTIC` 仅用于 `--execute-plan` 的 doctor-duty 路径。通用 Collector 注册名为 `MYSQL`、`POSTGRES`、`POSTGRES-SAVE`、`H2`、`MARIA`。其中 `POSTGRES` 指向 `collector.postgresql_reproduce`，普通 `collector.postgresql` 使用 `POSTGRES-SAVE`，不要按目录名猜配置。

`db.isolation` 决定数据库如何执行事务。`checker.isolation` 决定用何种实现和规格检查观测历史。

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

仓库默认配置导入 Dgraph 样例，预期 PolySI 返回 `reject` 并生成 `conflict.dot`。如需单独验证打包产物，运行 `java -cp target/DBTest-1.0-SNAPSHOT-shaded.jar regression.RegressionSuite benchmarks/regression`。Docker CI 按摘要选取运行镜像，执行 `regression.RegressionSuite --strict`。严格模式下未发现任何检查、缺少依赖、超时或判定不符均会失败。输出的 `total_ms` 含子进程开销，`verify_ms` 为 CheckerRunner 的测量值。追加 `--probe --only si-` 可探查 SI 用例，只报告实际结果。

只有 Docker 时，在根目录构建测试环境。依赖已缓存时可为 Maven 加 `-o`。

```bash
docker build -t isovista:local .
docker build -f scripts/standalone/test-env.Dockerfile -t isovista-test-env:local .
docker run --rm -v "${PWD}:/workspace" -v isovista-m2:/root/.m2 -w /workspace isovista-test-env:local mvn -B clean test
```

**库存谓词**　按[Stock-Level 指南](docs/guides/stock-level.md)准备镜像，运行 `python scripts/experiments/stock_level.py --output result/stock`。支持与范围双读相同的离线复查和重建参数。

**时间线**　按[时间线指南](docs/guides/twitter-timeline.md)准备镜像，运行 `python scripts/experiments/twitter_timeline.py --output result/feed-pg`，H2 使用 `--h2` 和独立输出目录。支持 `--recheck` 和 `--report-only`。

**医生值班**　按[值班指南](docs/guides/doctor-duty.md)准备镜像，运行[四库脚本](scripts/experiments/doctor_duty_matrix.py) `python scripts/experiments/doctor_duty_matrix.py --jobs 2 --output result/shift-matrix`。单库用 `doctor_duty.py`，默认 PostgreSQL，另可选 `--h2`、`--mysql`、`--maria`。支持 `--recheck` 和 `--report-only`。

**Dgraph 复制组**　按[指南](docs/guides/doctor-duty.md#dgraph)准备镜像，运行 `python scripts/experiments/dgraph_duty.py --output result/shift-dg`。另用 `--multi-group` 和新目录验证主副本失效与提交断连。两种模式均支持停库复查和离线重建。

**YDB 单节点**　按[指南](docs/guides/doctor-duty.md#ydb)准备环境，运行 `python scripts/experiments/ydb_duty.py --live --output result/shift-ydb`。复查与重建不需安装 YDB SDK。

**DB9 云端**　按[指南](docs/guides/doctor-duty.md#db9)准备独立实例、连接环境变量及镜像。运行 `python scripts/experiments/db9_duty.py --live --output result/shift-db9`。复查和重建只需原始归档，无需云端凭据。

**MongoDB 三节点**　按[指南](docs/guides/doctor-duty.md#mongodb)准备镜像，运行 `python scripts/experiments/mongo_duty.py --output result/shift-mongo`。支持停库复查和离线重建。

**OceanBase 单节点**　按[指南](docs/guides/doctor-duty.md#oceanbase)准备镜像，运行 `python scripts/experiments/oceanbase_duty.py --output result/shift-ob`。支持停库复查和离线重建。

**YugabyteDB 单节点**　按[指南](docs/guides/doctor-duty.md#yugabytedb)准备镜像，运行 `python scripts/experiments/yugabyte_duty.py --output result/shift-yb`，支持停库复查和离线重建。

**TiDB 双模式**　按[指南](docs/guides/doctor-duty.md#tidb)准备镜像，运行 `python scripts/experiments/tidb_duty.py --output result/shift-tidb`。支持停库复查和离线报告重建。

**CockroachDB 三节点**　按[指南](docs/guides/doctor-duty.md#cockroachdb)准备镜像，运行 `python scripts/experiments/cockroach_duty.py --output result/shift-crdb`。脚本单独注入重试错误，核对清理后在同一集群运行串行对照。支持 `--recheck` 和 `--report-only`。

**范围双读**　按[范围查询指南](docs/guides/range-insert.md)准备镜像后，运行 `python scripts/experiments/range_insert.py --output result/range`。脚本使用独立的 PostgreSQL 临时容器，采集完成后停库再检查，支持 `--recheck` 和不依赖 Docker 的 `--report-only`。

**负载与对照**　[默认实例](docs/guides/workload-defaults.md)支持寄存器、list-append、blind-write、YCSB 点读写和 SmallBank。v1 导入 text 做 [SI](benchmarks/experiments/si-comparison.yaml) 或 [SER](benchmarks/experiments/ser-comparison.yaml) 对照，[v2](benchmarks/experiments/si-captured.yaml)通过 `capture.connection_ref` 读取本地环境变量，逐项执行 `cases` 中的计划和可选调度。用 `python scripts/experiments/sweep.py benchmarks/experiments/si-sweep.yaml` 离线预览多维组合和串行预算，指定 `--output` 后生成计划并执行。按[运行指南](docs/guides/run-si-experiment.md)构建镜像并设置连接。生成清单后，`--resume` 复用冻结历史，无需数据库。离线分析只读归档，不依赖 Docker。实验 YAML 由 Python 独立解析。FastAPI 原样传递 `checker.isolation`，Vue 增加 PolySER 选项并限制输入为 text。实验脚本版本变更后需切回原版续跑旧实验。

**本地 Web**　打包后将 `target/DBTest-1.0-SNAPSHOT-shaded.jar` 复制到根目录，从根目录执行 `python backend/main.py`，再在 `frontend/` 执行 `npm ci` 和 `npm run dev`。构建和两类浏览器验证见[前端指南](frontend/README.md#browser-smoke-tests)。生成负载需[专用数据库](scripts/standalone/README.md)及建表、删表权限。只上传历史可直接用 [Docker 演示](README.md#run-this-checkout-with-docker)。

### 2.3 已记录验证状态

2026-12-29 [SMT_SI 会话内连续覆盖](src/test/java/checker/VeriStrong_SI/RegisterUpdateTest.java)。同一会话的 300 笔事务各自读键 1 的初值并覆盖键 3，再接 6 笔读改写和 3 笔冲突构造，含初始化共 310 笔。旧版对键 3 的 301 个写入段计入 45,150 对，超限后误接受违规例。新版按段首所属会话分组，同会话只连接相邻段，跨会话保留全部配对。该键只需 299 条固定顺序和 300 对跨会话选择。固定预算下独立 JAR 正反例均判对。另用 20,000 组六笔随机寄存器历史对照提交顺序枚举，无分歧或超限。大量不同会话写同一键仍可能耗尽预算。

2026-12-29 [PolySI 组合图内存复测](docs/guides/run-si-experiment.md#measure-polysi-composition-memory)。按中间事务和可达性过滤后的目标集合共享路径，保留自环。对下述 210 笔合法例，沿用同一 Linux 运行时，替换 JAR 直接运行 CheckExecutor。1 核、6 GiB、零交换，cgroup v1 容器峰值从 5,111.5 MiB 降到 891.9 MiB，求解图实际边数从 3,281,982 降至 538,962。2 GiB 下旧版报 Java 堆不足，新版正反例单独及双容器并发均判对。按指南重新生成输入并用实验脚本串行核对，两例通过。各条件单次观测，无法追溯此前退出 137 的具体原因，也不代表其他历史的降幅。组合路径的生成计时移到 SI_SOLVER_GEN_MONO_GRAPH。JDK 11 普通 172 项、原生 51 项、独立严格回归 88 项、实验脚本 111 项通过。

2026-12-29 [分段更新复核](docs/guides/run-si-experiment.md#how-smt_si-confirms-a-register-acceptance)。在下述 210 笔更新链中，把第 101 笔新增事务对键 3 的读取改为读取键 1 的初值，键 3 的更新链分成两段。`5e8f4ce` 的 SMT_SI 对两例都超出复核预算，误接受违规例。新版保留段内读来源，只比较段与段的先后，在相同预算下区分两例。另把 4 个双键写者的第一键拆成两段，3 个只读事务的 4,096 组读值逐项与提交顺序枚举一致，接受 64 组。28,529 份合成历史复测零差异、零回退。210 笔样本首次并行试跑时 PolySI 合法例退出 137，串行重跑三种实现 6 项均通过。JDK 11 普通 171 项、原生 50 项、严格回归 88 项及实验脚本 111 项通过。大量没有已知相邻关系的写者仍可能耗尽预算。

2026-12-29 [同键更新链](src/main/java/checker/VeriStrong_SI/SnapshotEvents.java)。在 si-long 两例的键 3 上增加 200 笔连续更新，并让原第一笔更新读取新增链的末版。两例各 210 笔，`0facf90` 的 SMT_SI 误接受违规例。完整更新链改按直接后继限制快照，原预算不变。新版 PolySI、SMT_SI、Viper 共 6 项符合预期。[边界测试](src/test/java/checker/VeriStrong_SI/RegisterUpdateTest.java)覆盖逆序输入的 2,048 笔历史、分叉与断链。另取 4 个双键写者和 3 个只读事务，枚举 4,096 组读值，事件图与提交顺序枚举均接受 64 组，逐项一致。下述 28,529 份合成历史复测零差异、零回退。JDK 11 普通 170 项、原生 49 项、独立严格回归 88 项、实验脚本 111 项通过。两轮 Viper 的 Dgraph 用例分别约 27 秒和 232 秒。

2026-12-28 [大组事件顺序复核](docs/guides/run-si-experiment.md#how-smt_si-confirms-a-register-acceptance)。[合法链](benchmarks/regression/si-long-accept/history.txt)与[违规链](benchmarks/regression/si-long-reject/history.txt)均为 10 笔事务，只差 T9 对键 2 的一次写入。`9cd9117` 的 SMT_SI 均接受，PolySI 和 Viper 只接受前者。新增 [Java 事件图](src/main/java/checker/VeriStrong_SI/SnapshotEvents.java)保留全部观察者，按读来源、会话顺序与同键写冲突约束开始和提交事件。[独立模型](scripts/experiments/si_cases.py)使用 `--writers 3 --append-writers 12` 生成 28,529 份 16 笔历史。直接调用 Java 复核层，接受 4,712 份，零差异、零预算回退。该批为合成数据，未采集数据库。另取第 5 和 200 号样本，以同一运行时镜像装入本轮 JAR，1 核、2 GiB、零交换、240 秒，三个 SI 适配器 6 项均符合预期。Linux JDK 11 普通 168 项、原生 48 项、独立严格回归 88 项及实验脚本 111 项通过。

2026-12-28 [盲写扩展反例](benchmarks/regression/si-write-chain-blind/history.txt)。原九行反例追加五笔同键盲写后，`4bf1d73` 的 SMT_SI 误接受，PolySI 和 Viper 拒绝。新增[投影复核](docs/guides/run-si-experiment.md#enumerate-small-si-histories)。给三写者枚举的每份历史追加 12 笔独立会话对键 1 的盲写，值为各自事务号 4 至 15。盲写可以全部排在原执行之后，删除它们也不改变原读来源。直接调用 SnapshotOrder，28,529 份中接受 4,712 份，与独立事件模型零差异。该批次仅验证 Java 复核逻辑。JDK 11 普通测试 160 项、原生测试 47 项、独立严格回归 82 项均通过，新增反例三个 SI 检查器均拒绝。两套回归中 Viper 的 Dgraph 用例分别约 221 秒和 91 秒，仍有长尾。

2026-12-28 [小历史独立枚举](docs/guides/run-si-experiment.md#enumerate-small-si-histories)。三写者、两可变键的 28,529 份合成历史中，`2979a13` 的 SMT_SI 仍误接受 192 份。独立模型枚举开始和提交事件，PolySI 全部一致。新增[九行回归](benchmarks/regression/si-write-chain/history.txt)和[提交顺序复核](src/main/java/checker/VeriStrong_SI/SnapshotOrder.java)。新版 SMT_SI 对 28,529 份三写者、441 份双写者历史分别接受 4,712 和 271 份，逐项与独立模型一致。分别添加独立写事务与只读观察者，总数为 8、9、16 笔的六组反例均拒绝。导出三写者 5、200 两例，三个 SI 实现 6 项判定均符合预期。合成枚举通过本地 JAR 批量调用适配器，未将该批次当作数据库采集或性能对照。最终版 JDK 11 普通 159 项、native 46 项、固定回归 79 项和实验脚本 110 项通过。中间版独立镜像回归曾在 Viper 的 Dgraph 用例上超过 300 秒，最终版原时限下该项约 31 秒。

2026-12-28 [写冲突与丢失更新](docs/guides/run-si-experiment.md#exercise-conflicting-register-writes)。从 seed 43 的 64 份计划选出第 17 和 42 份，在不同的 PostgreSQL 16.16 实例上按 RC 分批执行，每批每份计划各三轮。旧版同序写三轮均出现 PolySI、Viper 拒绝而 SMT_SI 接受。缩至[五行历史](benchmarks/regression/si-lost-update/history.txt)，直接调用原生 SI 库开关剪枝均误接受。适配层增加[写冲突检查](src/main/java/checker/VeriStrong_SI/RegisterWriteConflict.java)，未改原生库、SER 或 Elle。两事务、两键、先读初值再写非空键集的 144 个组合中，旧 SMT_SI 全部接受，修复后 SMT_SI 和 PolySI 均为 103 接受、41 拒绝，逐项符合枚举的串行顺序或无写冲突重叠条件。新 JAR 重放旧六份历史，SMT_SI 三拒绝、三接受。同序写三次均出现丢失更新。最终版反序写两次发生 40P01 后重试，另一次两笔事务直接提交，事务 2 对键 2 在自身写入前先读到 0、后读到 4。最终版新库 18 项检查无分歧，两次重试后均接受，其余四份历史均拒绝。结果取决于交错，实测计划不设固定预期。该检查仅处理上述必要条件，未证明原生求解器其余情况完备。JDK 11 普通 155 项、native 45 项、镜像固定回归 76 项通过，零跳过。Viper 的 Dgraph 用例在镜像和 native 套件分别耗时约 47 秒与 246 秒。

2026-12-28 [读值差异定位](docs/guides/run-si-experiment.md#locate-changed-reads)。对下述 RC 选中计划另建三库重采，连同首轮共四份历史，12 项检查均接受。四轮均出现五次同会话跨事务读和一次稳定重读。唯一读值差异是会话 2 事务 13 第 1 步读键 7。两次读 1 时事务 4 已确认提交，两次读 0 时客户端读取与提交区间重叠。另复核旧 RR 扫描 6 对执行，其中 3 对各有一处变化。报告保留双方最终提交尝试、读事务首操作、读值来源、提交区间及轨迹行号。客户端时间无法确定服务端快照时刻。

2026-12-27 复现工具增加反例元数据和规范历史核对。在独立副本中向 `bug_hist.txt` 追加一行，旧工具仍报告匹配，修复后拒绝。三份原始重采仍匹配 3/3。原归档未记录 DOT 文件摘要，不能仅凭本次计算的摘要证明图从未被替换。

2026-12-27 [寄存器行为覆盖](docs/guides/run-si-experiment.md#register-behaviour-coverage)。从既有扫描 12 份和三轮新库 12 份采集统计九类行为，按隔离分别计数。RR 18 份覆盖七类，RC 6 份覆盖五类。按缺项从 RR 选取 seed 43、双会话各八笔事务的冻结计划，在新 PostgreSQL 16.16 实例用 RC 执行。观察到五次同会话跨事务读和一次稳定重读，RC 增至七类。RR 曾发生的重试本次未出现。三种 SI 检查均接受，预期未知。样本跨批次，仅说明行为覆盖，不用于比较两种隔离的发生率。

2026-12-27 [反例候选与复现](docs/guides/run-history-reduction.md#compare-marked-cycles)。7 份 PolySI DOT 分为 3 组，含双读、双向 WR 和 Dgraph 归约样本。沿用交付验证的 a9b355f 镜像和冻结计划，另建并销毁三个 PostgreSQL 16.16 实例，驱动 42.7.2。四组计划各重采三次，每次运行三个 SI 检查器，36 项判定与基线一致。受控 RC 双读均为 0、1，PolySI 拒绝且同键 WR/RW 环匹配 3/3。RR 双读均为 0、0，两组自由并发也均接受。基线和离线重放不计入三次重采。重复轨迹和离线重放归档均被复现工具拒绝。分组只筛选候选，不能证明根因相同。

2026-12-27 [归档交付验证](docs/guides/run-si-experiment.md#verify-replay-and-recapture)。在已有 Linux 运行环境中装入 `a9b355f` 的 JAR 和后端，固定同一镜像 ID。从 `si-captured.yaml` 取四组计划，每种检查器各运行一次。第一套 PostgreSQL 16.16 采集后销毁数据库，以归档输入离线重放，再在全新 PostgreSQL 实例从归档计划和调度重采。每份归档 12 项，三份共 36 项均给出明确判定，输入哈希和判定逐项一致。受控双读在 RR 读到 0、0，PolySI、SMT_SI 和 Viper 均 accept；RC 读到 0、1，三者均 reject。自由并发两例本次均 accept，无预设判定。另在副本中分别改动 trace、改动输入、移走测量记录均被拒绝，恢复后通过。未把本轮单次测量用于性能排名。

2026-12-27 三库停止与交付验收。Windows 后端在 JDBC 事务持有写锁时发起停止。MariaDB 复测中曾出现表已删除但连接异常的告警。原实现允许主线程在退出钩子使用 DDL 连接时并发关闭它。`a9b355f` 让主线程等待退出钩子完成后再关闭连接。[三库探针](scripts/standalone/README.md#stop-a-running-jdbc-workload)修复后各三轮，停止请求耗时 PostgreSQL 16 为 156/125/109 ms，MySQL 9.3 为 2218/1891/1672 ms，MariaDB 11.4 为 109/93/109 ms。九次均验证停止归档、工作区、重复停止 409、会话归零、私有表清理、无关表保留与后续任务完成，未再观察到清理告警。数据仅用于功能验证。

核对反射注册和调用方后，`fbbd8c0` 移除未注册的备用 SISolver2 和未使用的 QuadConsumer。清理前后的 checker 注册契约不变。清理后及修正 JDBC 连接关闭顺序后，分别在 JDK 11 容器跑完普通测试 150/150、native 44/44、固定回归 73/73，均无跳过。Windows 后端 39/39，实验脚本 88/88，前端单测 8/8，生产构建浏览器 2/2。实际采集的 PostgreSQL RC 双读历史经 PolySI 离线归约和独立复核，仍为含初态的 3 个事务、5 个操作。浏览器上传后显示两条成环依赖，下载的 DOT 与归档一致。`fac1797` 加大双节点间距并移开标签。


2026-12-27 P0-9 Windows JDBC 停止。[复测步骤](scripts/standalone/README.md#stop-a-running-jdbc-workload)。Windows Python 3.12、JDK 25 运行 JDK 11 构建的 JAR，连接 Docker PostgreSQL 16。基线 `7729d38` 在 UPDATE 持有写锁时强杀，连接释放但留下本次采集表。修复后五轮停止请求耗时 63、62、78、140、109 ms。每轮均确认两份归档状态一致、工作目录清除、重复停止返回 409、JDBC 会话归零、仅保留预置的无关表，紧接着的短任务均完成。另测忽略停止信号的父子进程在 3.31 秒后均退出。模拟 Windows 禁止移动 `output.log` 220 ms，基线归档失败，修复后日志内容完整。仅 Windows 日志移动失败且目标不存在时每隔 100 ms 重试，最多五次。

2026-12-27 P1-4 画像采样。基线 `cea6a84` 上并发同名检查、嵌套阶段两项峰值断言均失败。修复后 JDK 11 定向测试 25/25，非 native 测试 150/150，native 测试 44/44，固定回归 73/73，均无跳过。用打包后的 JAR 启用 60 秒限时，后端从 Viper 和 Elle 的 CSV 分别读到 70,492 和 329,352 KiB。另在同一 JVM（`-Xmx128m`）用两个线程、同名计时和结束屏障并发运行 Viper（`si-valid-accept`）与 Elle（`elle-list-append-accept`），均为 accept，分别记录 78,524,416 和 330,174,464 字节。两次实测用于验证采样归属，数值随运行环境变化。

2026-12-27 归档索引。Windows Python 3.12 同机对照 `3bbbdf3`。复制 SmallBank Balance 实际归档，每 5 份包含 1 份有两个反例的归档和 4 份无反例归档，另放 1 份损坏的 metadata。1,000 份有效归档全量刷新 20 次，中位数 / 最近秩 P95 从 263.05 / 289.06 ms 降到 204.21 / 225.98 ms。另在首次读取 metadata 时并发请求本机 Uvicorn `/run_list`，10 次含 JSON 解析的中位数从 326.69 降至 92.64 ms。删除、同时间戳损坏再恢复、反例下载和标签持久化均已核验。刷新仍逐目录读取，不缓存跨轮结果。刷新期间列表可读取上一版索引，标签写入会等待刷新完成。


2026-12-26 P1-5 [Viper 哈希顺序对照](docs/guides/run-si-experiment.md#compare-viper-input-order)。实验 YAML 可选 `viper_hash_seed`（1–4294967295），仅为 Viper 任务容器设置 `PYTHONHASHSEED`。驱动在启动 Java 前核验，记录于 `limits.txt`，分析时交叉核对配置、清单和完成任务的实测值，并在 `measurements.csv` 中单列。省略时保留镜像默认值。Java、Web、固定回归和第三方代码未改。

与下方基线使用相同镜像、输入和预算。固定种子 1 后，10/10 判定一致，零超时。Dgraph 5 次墙钟中位数从 25.281 升至 41.250 秒，样本 P95 从 87.985 降至 44.656 秒。MonoSAT 求解中位数 / P95 为 21.196 / 22.703 秒。可用于复现实验，未观察到普遍加速。混合运行 PolySI、SMT_SI、Viper 仅后者记录种子，实验脚本 83 项通过。

独立诊断用同一份 Dgraph 序列化日志，交替启动 3 个固定种子和 3 个随机种子的 Python 进程。剪枝前规范化后均为相同的 4,946 条已知边和 14,283 组约束。随机组产生 3 种拓扑排名，固定组仅 1 种。按算法 6 的 11 个阈值分别回放 `k_bounded_constraints`，前 9 个阈值的剪枝结果随排名变化，最后 2 个恢复完整图。将排名替换为首个固定进程的排名后，6 × 11 组已知边和剩余约束的规范化摘要逐阈值一致。诊断在第一次 `Solve()` 前结束，只验证剪枝与首轮编码。耗时和判定来自独立完整复测，尚不能将全部耗时差异归因于拓扑排名。

2026-12-26 P1-4 / P1-5 性能基线。[Viper 长尾实验](docs/guides/run-si-experiment.md#measure-viper-tail-latency)在本地 Docker Desktop（i5-1340P、cgroup v1）使用同一本地运行时镜像，装入 `e5e5248` 打包的 JAR。每次启动独立容器，1 核配额、2 GiB、零交换、240 秒限时。交替导入小型正例和 Dgraph 拒绝历史各 5 次，10/10 符合预期，零超时。Dgraph 墙钟中位数 / P95 为 25.281 / 87.985 秒，容器 CPU 为 25.078 / 87.549 秒，峰值内存为 535.6 / 543.3 MiB。Viper 算法 6 的 MonoSAT 求解累计耗时为 6.835 / 69.628 秒。逐轮扣除求解时间后，墙钟剩余仅在 17.689–18.516 秒之间。此次长尾集中在求解阶段。5 个样本的最近秩 P95 等于最大值，不能外推总体分位数。未修改求解策略或第三方代码。

2026-12-26 P0-5 跨 JVM 反例选环（Linux JDK 11）。`SISolver` 和 `SERSolver` 通过 `Utils.orderedAssumptions` 合并已知边与约束假设，按 `Lit.toInt()` 升序传给 MonoSAT。原先 `HashMap` 按对象身份散列，遍历顺序会影响冲突选择。在 `43b0ea1` 的 4 轮诊断中，`si-dgraph-reject` 的 8 个独立 JVM 产生相同的 24,226 个假设编号和两种排列。交替回放两种排列各 3 次，每种都稳定重现各自的环。仅增加排序后，原测试 `smtRejectWitnessesMatchAcrossIndependentJvms` 连跑 12/12 通过，逐轮比较 SI 和 SER 的拒绝判定、环边、推导来源与事务操作。新增 `AssumptionOrderTest` 直接核对两组乱序输入的合并顺序和成员。最终代码在 Linux JDK 11 容器中通过非原生 145/145、原生 44/44（均零跳过）、打包与独立 JAR 严格回归 73/73。容器使用 UTF-8 locale，进程树测试使用 Docker `--init` 回收退出的子进程，固定回归需备齐 Viper 子模块。

2026-12-23 P0-6 剩余 JNI 超时隔离收口（Web/通用 `CheckerRunner` 与谓词/Elle 路径，Linux JDK 11 容器实测）：`CheckerRunner.run`/`runPredicate` 成为统一隔离入口，`Main` 删除自带 `IsolatedCheckerRunner` 特判改走 `CheckerRunner` 并传入实例配置与 `historySource`，Web（`backend/main.py` 起的 `java -jar` 子进程）在 `checker.timeout_ms>0` 时自动获得同样的独立 worker JVM 隔离。`IsolatedCheckerRunner` 支持 `text`/`elle`（原文件字节快照或保留 `:fail`/非密集 session 的 loader 兼容编码）及谓词（`PredicateHistory.load(type.id, ...)` 反序列化，父进程先算纯 Java `limitation` 决定是否隔离，worker 内 `runPredicate` 只加一次 `type.assumption`），保留 `type.id` 断言、`history_sha256` 和 `CheckerResult` 全部现有字段不变；worker 正常完成、超时确认杀净或异常退出时把 `workerArchiveDir` 投影文件（如 `duty_versions.txt`）拷回调用方 `archive`。隔离 REJECT 结果通过弱引用表暂存对应 `IsolatedRun`，`archiveCounterexample` 按对象引用身份取回 worker 已校验非空的 `conflict.dot` 拷入 `bug_<n>` 并立即 `close` 清理 `workDir`；`IsolatedRun.close()` 幂等，静态 `LIVE_WORK_DIRS` 与 JVM shutdown hook 兜底清理，worker 内设 `isovista.checker.dedicatedJvm=true` 且 `timeoutMs=0` 防嵌套，worker 的 `java.io.tmpdir` 指向 `workDir/tmp`。`RegressionSuite.forkCheck` 子 JVM 加 `-Disovista.checker.dedicatedJvm=true`，保留每用例独立 JVM 语义。顺带修复 `NativeSMTChecker.verify` `finally` 漏删 `ElleTextHistorySerializer` 额外写出的 `history.txt_ww` 导致 `elle` 每次抛 `DirectoryNotEmptyException` 变 `ERROR` 并泄漏 `isovista-smt-*` 目录的问题（未改全局 `ElleHistorySerializer`）。验证（均在容器原生 Linux `/src` 运行，避免 Windows bind mount I/O 抖动；镜像 `isovista-mvn-test:local` JDK 11.0.33 与 `isovista:quality-final`）：非 native `mvn -B -o -DexcludedGroups=native clean test` **145/145** 零失败零跳过（新增 `CheckerRunnerIsolationTest` 10 项，`IsolatedCheckerRunnerTest` 扩写仍 3 项）；native JUnit `mvn -B -o -Dgroups=native -Dtest='!RegressionSuiteTest' test` 取得完整单轮 **42/42** 通过零跳过（含新增 `IsolatedJniNativeIntegrationTest` 5 项：真实 `PolySI`/`PolySER` text 与谓词隔离对等、`duty_versions.txt` 逐字节一致、真实 `SMT_SI`/`PolySI` 在 3 组含 `:fail` 的 `elle` 场景下内存/源快照传输判定与反例对等且 `isovista-smt-*` 零残留、`Main` CLI PolySI/PolySER/1ms 超时端到端）；**已知基线偶发披露**：同轮首次运行 41/42，仅原有 `CounterexampleNativeIntegrationTest.smtRejectWitnessesMatchAcrossIndependentJvms` 报两 JVM 选出不同合法环边集——在未改一行的 `331d87f` 纯净导出基线上连跑该用例 8 次实测 **失败 2 次（25%）**，根因为 `SMT_SI` 判定只取 `libSMTCheckerSI.so` 布尔值而 DOT 由 `SMTCheckerSI.explain` 另起 MonoSAT `SIVerifier` 求解，原生 SAT 跨进程在多合法环历史上选出不同最小冲突集（P0-5 只保证同一冲突集构图确定，不约束跨进程选环），本轮未删除、未排除、未弱化该测试；`mvn -B -o -DskipTests package` 通过；`RegressionSuite --strict` 在运行时镜像内实测 `total=73 ok=73 skipped=0 mismatch=0 error=0`；后端 `python3 -m compileall -q backend` 通过、`unittest discover -s backend` **36/36 OK**；实验脚本宿主 `py -3.12 -m unittest discover -s scripts/experiments` **78/78 OK**；前端 `node --test "src/**/*.test.js"` **8/8** 通过、`npm run build` 通过；真实 uvicorn Web API 冒烟 4 场景全过（`SMT_SI` `text` 与 `elle` `POLYSI+_SNAPSHOT_ISOLATION` 60s 预算均 `Finished`/`reject` 且 `/download_dot` 返回非空 DOT、零 `isovista-smt-*` 泄漏；`PolySI` `text` `SNAPSHOT_ISOLATION` `Finished`/`reject`；`SMT_SI` 1ms 预算返回 `timeout` 且无 `isovista-checker-jvm-*` 残留）。该轮提交 `43b0ea1` 的 [CI](https://github.com/CodeCanvas-Ak/IsoVista/actions/runs/51248717506) 和 [Docker Image CI](https://github.com/CodeCanvas-Ak/IsoVista/actions/runs/51248717427) 均通过。

2026-12-23 P0-6 原生 JNI 超时隔离（Linux JDK 11 容器实测）：CLI 非谓词 `text` 路径上的 `NativeSMTChecker`（`SMT_SI`/`SMT_SER`）在 `checker.timeout_ms>0` 时由 `IsolatedCheckerRunner` 拉起独立工作 JVM 执行验证与反例归档（子 JVM 内关闭二次超时防嵌套），父进程以 `timeout_ms` 看门狗等待；超时用 `RuntimeInfoRecorder.destroyProcessTree` 销毁整棵子进程树并清理独立临时工作目录（前缀 `isovista-checker-jvm-`），返回 `status=timeout` 与原因说明而不让卡死的 JNI 调用拖死主进程；子 JVM 异常退出（含原生崩溃）记为 `error` 并附退出码与日志尾部，正常拒绝则把子 JVM 产出的 `conflict.dot` 拷入 `bug_<n>` 归档。谓词检查与 Elle 路径未改，仍保留原进程内执行边界。验证：非 native `mvn -B -o -DexcludedGroups=native clean test` 126/126 零跳过（新增 `IsolatedCheckerRunnerTest` 3 项）；native JUnit（`-Dgroups=native -Dtest='!RegressionSuiteTest'`，排除与 `--strict` 重复的非严格 `RegressionSuiteTest.defaultSuiteMatchesDeclaredVerdicts`）35/35 零跳过（新增 `IsolatedNativeSMTIntegrationTest` 2 项，实测真实原生 SMT 超时隔离）；`mvn -B -o -DskipTests package` 通过；`RegressionSuite --strict` 实测 `total=73 ok=73 skipped=0 mismatch=0 error=0`；打包 CLI 在 `si-dgraph-reject` 上以 `POLYSI+_SNAPSHOT_ISOLATION`（隔离路径）和 `SNAPSHOT_ISOLATION` 同跑，`SMT_SI` 与 `PolySI` 均返回 `reject`、各自归档非空 `conflict.dot`、`history_sha256` 一致且无残留隔离工作目录。远端 CI 尚未在本提交推送前复核。

2026-12-23 P0-5 反例确定性、二次求解收敛与无效 DOT 防线（Linux JDK 11 容器实测）：`AnomalyInterpreter` 对冲突左右集与边关系做稳定排序（事务先比 `id` 再比 `session.id`），用确定性回溯 DFS 在最终保留有向边上核验真实环并标记 `in_cycle=true`，找不到真实环时返回空而不产出误导性 DOT；`SIVerifier`/`SERVerifier` 的 `outputDotFile` 优先复用首轮 `audit(true)` 冲突证据（`interpretConflictsEvidence` 不再发起求解），仅当首轮证据解释不出时回退一次未剪枝 `audit(false)`（`SOLVE_PASSES` 计数）；`SMTChecker` 解释路径同样先复用首轮剪枝证据再回退；`CheckerRunner` 归档前核验 DOT 含非空图语句（剔除注释与分号后 `digraph { ... }` 非空），空 DOT 或无效 DOT 删除文件、保留 `reject` 并写入 `counterexample_note` 到 `bug.json` 与 `checker_results`。`GET /runs/{uid}` 保留 `status=reject` 与原因，无 DOT 时 `view_bug` 返回附原因的不可用说明（附带 `status=reject` 判定信息），前端 `RunView` Details 列展示 `Rejected, but counterexample graph is unavailable` 与原因，`BugView` 空图分支直接展示原因不渲染 G6 画布；`scripts/experiments/reduce.py` 离线归约安全边界未改。验证：非 native `mvn -B -o -DexcludedGroups=native test` 130/130 零跳过（含新增 `AnomalyInterpreterEvidenceTest` 4 项）；定向 native `CounterexampleNativeIntegrationTest` 2/2 通过（`si-dgraph-reject` 上 `SMT_SI` 与 `ser-pg-reject` 上 `SMT_SER` 在两个独立子 JVM 重跑，`verify` 判定、`in_cycle=true` 标记环边集合及每条推导边的 `label`/`relate_to`/两端读写内容完全一致；`PolySI`/`PolySER` 首轮证据复用时 `SOLVE_PASSES=0`、首轮证据置空后回退 `SOLVE_PASSES>0` 且仍产出带环 DOT）；Linux 后端 `unittest discover -s backend` 36/36 OK；实验脚本 `unittest discover -s scripts/experiments` 78/78 OK（Windows Python 3.12）；前端 `node --test "src/**/*.test.js"` 8/8 通过且 `npm run build` 通过；`RegressionSuite --strict` 实测 `total=73 ok=73 skipped=0 mismatch=0 error=0`。远端 CI 尚未在本提交推送前复核。

2026-12-23 P1-6 谓词入口异常收口：`CheckerRunner.runPredicate` 把 `PredicateType.of(history)` 与 `type.limitation(checker, history)` 包入 `try/catch (RuntimeException)`（精准捕获 `RuntimeException` 不吞 `Error`），捕获后用 `fail(...)` 返回带 checker/isolation/historySha256 的 `CheckerStatus.ERROR` 结果而非让 `IllegalArgumentException` 逃逸。定向验证：`mvn -B -o -DexcludedGroups=native -Dtest=CheckerRunnerTest test` 12/12 通过（新增未注册 `PredicateHistory` 子类返回 `ERROR`、`rangeLimitation` 抛异常返回 `ERROR`、已注册 `RangeSnapshot` 正常 `ACCEPT` 且保留 `assumption` 共 3 项）。

2026-12-23 CI-3 固定回归清单完整性契约：新增非 native JUnit5 契约测试 `src/test/java/regression/RegressionManifestContractTest.java`（GitHub `CI` 的 `-DexcludedGroups=native test` 自动发现并执行），显式锁定 `benchmarks/regression` 的 38 个 `case.yaml` ID 集合和 73 条 `caseId|checker|isolation|verdict` 元组集合与数量（增删用例需显式同步常量），防止静默删用例后 `--strict` 以缩水后的 `total` 仍报 `ok`。实测：正常基线 2/2 通过（含内存删 ID/删元组必抛 `AssertionFailedError` 自证测试）；在容器内故意删除 `si-valid-accept/case.yaml` 文件时 JUnit 失败并报 `expected: <38> but was: <37>`、Maven `BUILD FAILURE`（exit 1）；故意删除 `si-dgraph-reject/case.yaml` 中 `si-dgraph-reject|PolySI|SNAPSHOT_ISOLATION|reject` 一条 check 时 JUnit 报 `Regression check tuples changed (expected 73, got 72)`、Maven `BUILD FAILURE`（exit 1）；`finally` 恢复原字节并核对 SHA-256 一致后复跑 2/2 全绿，`benchmarks/` 无残留改动。

2026-12-23 第二轮复审补充：修复 `duty_run.py` 旧档 `--recheck` 对原生驱动 journal 归档（`images.json` 只有 `checker_cli`/`source_cli`）误读 `capture.json`/`cli` 抛 `KeyError`，以及缺镜像元数据时误报 `image` 漂移的两处问题；为 `C4.checkCMTAP` 同键跳过补上跨越 JVM Long 缓存边界（127/128）的非 native 回归测试（改回 `==` 时该测试按预期失败）。本轮 Linux JDK 11 非 native 测试 123/123 零跳过、`mvn -B -DskipTests package` 通过；后端 31/31、实验脚本 78/78（Windows 与 Linux Python 3.10 均通过）。本轮未改 Java 主代码，native 34 项与固定 73 条由推送后的远端 CI 复核。

2026-12-23 P0-9 修复（Windows 本机后端停止与收尾竞态）：原实现在事件循环内持 `run_lock` 同步 `taskkill`（模拟慢失败时并发 `/run_list` 最大延迟 2515 ms），`taskkill` 非零只降级杀根进程（模拟 `fail_fast`/`slow_fail` 下 9 个进程残留 8 个且工作目录残留），运行中停止的 `run.json` 缺失、`error` 误写为 `Java process exited with code 1`，排队取消缺 `run.json`。现改为锁外线程池终止并等待归档收尾、Job Object 清理整棵进程树、停止归档补写 `run.json` 并记录 `Run stopped (...)`、已完成归档优先保留、单次加锁完成详情查询。Windows 本机真实 uvicorn + 多层 `java → cmd → java` 进程树实测 5 场景：慢失败并发 HTTP 最大延迟由 2515 ms 降至 31 ms、快失败与慢失败残留进程均由 8/9 降为 0/9、排队与运行中停止归档 `Stopped/stopped` 一致、临界点两次停止状态唯一、stop 后立即新 run 互不干扰；Linux 与 Windows 后端单测均 34/34 通过（新增 3 项回归测试）。未在真实外部数据库 JDBC 长负载下重采停止用例（验证使用多层 Java/cmd 进程树桩）。

2026-12-22 本轮治理在 Linux JDK 11 分层通过普通 122 项、native 34 项，其中固定历史另计 73 条检查，零跳过。打包 CLI 的 SMT_SI 和 SMT_SER 拒绝图均通过 Graphviz 解析。后端 31 项、实验脚本 75 项、前端单测 4 项、生产构建浏览器 2 项、Docker Web 4 项通过。八个单产品实验复查 61 份已归档结果。本轮未重采外部数据库，Windows 进程树停止未验证。

| 范围 | 证据与限制 |
| --- | --- |
| M7 YDB，2026-12-22 | 本地 Docker 26.2.1.14，Python SDK 3.39.1。SerializableReadWrite 五份历史，PolySI、PolySER 全接受。三次提交中止后整笔重试，两份串行对照一次成功。实测快照写入被拒、同键更新冲突、独立读回、删表与容器回收。两次采集、停库复查与离线重建结果一致。多节点故障转移未验证 |
| M7 DB9，2026-12-20 | 云端 db9-server 0.1.0（ed96ba8，TiKV），psycopg 3.3.10，TLS 1.3。RC、RR 共 10 份历史，PolySI 接受 10 条，PolySER 拒绝 5 条，3 次空班。实测 SERIALIZABLE 降级警告及 RR 回读，同键更新提交时报 40001，整笔重试及清理成功。两轮采集、离线复查与重建结果一致。云基础设施故障未验证 |
| M7 Dgraph 双组，2026-12-20 | v24.1.4 同机一个 Zero、两组三副本。实测主副本被强停后重新选主，旧主停机时跨组提交，恢复后六个端点均读到 77。代理收到提交确认后关闭客户端 TCP 连接，客户端记为 unknown，独立读取 88 后再写 99 并清理。两次采集、离线复查、重建、单组旧档的五条历史及判定一致。未验证跨主机分区、Zero 失效和请求送达前断连 |
| M7 Dgraph，2026-12-17 | Docker v24.1.4，同机一个 Zero、三个 Alpha，Python DQL HTTP 客户端。五条值班历史，PolySI 全接受，PolySER 拒绝三条，两次空班。同键冲突后整笔重读并提交。跟随副本停机时写入，重启后三个端点均读到新值。重采、复查及离线重建结果一致。脚本 61 项通过 |
| M7 MongoDB，2026-12-17 | Docker 8.0.12 同机三节点，mongosh 2.5.6。五条 snapshot 值班历史，PolySI 全接受，PolySER 拒绝三条，其中两次无人值班。实测主节点退位后未提交事务报 251，同文档冲突 112 后重读、提交并清理。重采、停库复查及离线重建结果一致，脚本 57 项通过。分片、跨主机故障和真实提交断连未验证 |
| M7 OceanBase，2026-12-17 | Docker CE 4.4.2.1 单节点 MySQL 用户租户，Connector/J 8.0.33。五组 RC 和 RR 加 skew-ser，PolySI 接受 11 条，PolySER 拒绝 6 条。skew-ser 双提交、无人值班。同键写入在 RC 覆盖，在 RR 和 SERIALIZABLE 报 6235 / 25000，随后均能写入。重采、停库复查和报告重建结果一致。JDK 11 全量 149 项、固定历史 71 条、脚本 55 项通过。多节点、Oracle 模式未验证 |
| M7 YugabyteDB，2026-12-17 | 单节点 Docker 2025.1.0.0-b168、pgJDBC 42.7.2。五组各跑 RC 和 RR。PolySI 接受 10 条，PolySER 拒绝 4 条。staggered-rr 中 B 计数失败，整笔重试后回滚。实测 RC 回退拒绝、同键 40001 和恢复，重采、复查与报告重建结果一致。JDK 11 局部 22 项、值班固定回归 16 条、脚本 53 项通过。多节点及 SERIALIZABLE 未验证 |
| M7 TiDB，2026-12-17 | v8.5.3，单机 Docker 1 PD、3 TiKV、1 TiDB，Connector/J 8.0.33。乐观和悲观模式各 5 组 RR 历史，逐组相同。PolySI 接受 10 条，PolySER 拒绝 6 条。独立同键写入分别验证 9007 提交冲突和 1205 更新超时，核对最终值和恢复。其他隔离与多机部署未验证。JDK 11 全量 146 项、固定回归 69 条零跳过、脚本 51 项通过 |
| M7 CockroachDB，2026-12-17 | v25.4.2、pgJDBC 42.7.2，单机 Docker 三节点。5 组 SERIALIZABLE，PolySI、PolySER 共 10 次接受。两组并发均在 A 提交时返回 40001，重试后双人组回滚、三人组提交。三轮历史哈希一致，断库复查及报告重建一致。注入 40001 实测耗尽、清理和恢复。40003、提交断连仅模拟，真实故障未验证。JDK 11 全量 143 项、固定回归 69 条零跳过、脚本 49 项通过 |
| M7 医生值班四库，2026-12-13 | H2 2.2.222、PostgreSQL 16.16、MySQL 9.3.0、MariaDB 11.4.14 各 11 组。PolySI 接受 44 条，PolySER 拒绝 19 条。仅 staggered-rr 和 skew-ser 出现跨库差异。本次重采历史逐字节一致，复查与报告重建一致。两个 InnoDB 实例均实测 1205 不完整采集、清理和恢复。JDK 11 全量 138 项、固定回归 67 条零跳过、实验脚本 48 项通过 |
| M6 医生值班，2026-12-13 | JDK 11 全量 136 项、固定回归 65 条零跳过、实验脚本 45 项通过。H2 2.2.222 和 PostgreSQL 16.16 共 22 条历史，重采、离线复查与重建报告一致。PolySI 接受 22 条，PolySER 接受 11 条、拒绝 11 条。仅 skew-ser 两库历史不同 |
| M6 Twitter 时间线，2026-12-13 | JDK 11 全量 132 项、固定回归 55 条零跳过、脚本 42 项通过。H2 2.2.222 和 PostgreSQL 16.16 各跑 8 个计划 × RC、RR。32 条历史重采一致，离线复查与重建报告一致。两种 SI 检查共 61 次判定、3 次按预期跳过。仅 mixed-rr 和 split-post-rr 两库历史不同 |
| M6 RUBiS StoreBid，2026-12-13 | JDK 11 全量 126 项，固定回归 47 条零跳过，脚本 38 项通过。H2 2.2.222 和 PostgreSQL 16.16 各跑 6 个计划 × RC、RR。只有加价和同价的分表读在 RR 下两库结果不同。两种 SI 检查共 48 次判定符合预期 |
| M6 SmallBank Balance，2026-12-13 | JDK 11 全量 121 项、固定回归 37 条零跳过，脚本 35 项通过。H2 2.2.222 和 PostgreSQL 16.16 各跑 4 个计划 × RC、RR，32 次 SI 判定符合实测基线。仅 split-rr 历史不同，H2 混读 1000 分，PostgreSQL 读到 1200 分。两库各自重采历史一致，离线复查与重新生成的报告及 JSON 一致 |
| M6 YCSB Scan，2026-12-13 | JDK 11 全量 117 项、固定回归 31 条零跳过，脚本 32 项通过。H2 2.2.222 和 PostgreSQL 16.16 各跑 5 个计划 × RC、RR，逐组历史字节一致。窗口内插入、起点插入和未满窗增长仅在 RC 下被两种 SI 检查拒绝。重新采集、停库复查和纯 Python 重建的报告及 JSON 一致 |
| M6 Stock-Level，2026-12-12 | JDK 11 全量 112 项、固定回归 27 条零跳过，脚本 30 项通过。H2 2.2.222 和 PostgreSQL 16.16 的库存替换与窗口外更新各跑 RC、RR，四组历史逐字节相同，两个实现仅对 RC 下的替换拒绝。重新采集、停库复查与纯 Python 重建的 Markdown 和 JSON 一致。旧范围实验复跑与旧归档重建一致 |
| M6 范围双读，2026-12-12 | JDK 11 干净复跑 108 项，固定回归 23 条，零跳过。另一次全量里原有 Dgraph 的 Viper 检查超过 300 秒，复跑用时约 37 秒并返回 reject，原因未确定。实验脚本 28 项通过。H2 2.2.222 和 PostgreSQL 16.16 均实测区间内外 × RC、RR 四格，两个实现只在区间内 RC 拒绝。PostgreSQL 停库复查、禁用 Docker 后重建的报告和 JSON 与原件一致 |
| M5.5，2026-12-12 | JDK 11 全量 101 项、固定回归 16 条零跳过，脚本 26 项通过。五种默认例均运行，分别拒绝不兼容选择。SmallBank 在 H2 2.2.222、PostgreSQL 16.16 各 8 笔提交、1 笔余额不足回滚，最终 3700 分。PolySER 与离线 SMT_SER 均返回 accept，预期未知。YCSB 两份历史由 SMT_SI 离线复核，均与 PolySI 一致。两种新负载在其他数据库未验证 |
| M5.4，2026-12-12 | YCSB 子集固定计划在 H2 和 PostgreSQL 16.16 各实测 24 笔提交，PolySI 返回 accept。预期未知 |
| M5，2026-12-12 | JDK 11 完整测试 97 项、固定历史 16 条均通过，零跳过。SER 同预算 12 项符合预期。打包 CLI 验证 PolySER 的反例、阶段、错误、超时和跳过。脚本 25 项、后端 29 项、前端图逻辑 2 项通过。三个负载默认例和不兼容例已验证。Docker 浏览器实测 4 项通过，含选择 PolySER、上传、归档与原始 DOT 下载 |
| 已推送 `a0e039a` | M2、M3、M4 三笔一并推送。[CI](https://github.com/CodeCanvas-Ak/IsoVista/actions/runs/48937520599) 和 [Docker Image CI](https://github.com/CodeCanvas-Ak/IsoVista/actions/runs/48937520643) 通过 |
| M4，2026-12-12 | PostgreSQL 16.16 小规模矩阵 6 份计划、12 次独立采集、108 次检查全部完成，均为未知预期。续跑保留原始证据，10 个分析文件离线重建一致。试跑副本模拟缺一项，断库只补该项。另做读比例 × 键空间 4 点扫描。实验脚本 20 项通过 |
| M3，2026-12-12 | 原有 SI 矩阵 18 项符合预期。PostgreSQL 16.16 采集 4 份历史，受控双读 18 项符合预期，自由并发 18 项有判定。核对原始限额、输入和解析指纹，断库续跑不改归档，禁用 Docker 访问后离线重建两份报告共 15 个文件一致。RC 双读经独立 PolySI 复查保留标记环 |
| M2，2026-12-12 | JDK 11 全量 94 项零跳过，固定历史 14 条检查符合预期。H2 2.2.222 和 PostgreSQL 16.16 的受控双读均在 RC 得到 (0,1)，RR 得到 (0,0)。PostgreSQL 两份归档由三个 SI 实现分别离线重查。其他外部数据库未验证 |
| M1，2026-12-12 | 合并公共测试重构后，Linux JDK 11 完整测试 88 项零跳过，固定历史 14 条检查全部符合预期。打包 CLI 验证离线重载、哈希不符拒绝、H2 采集与归档、三种分布各两份计划及旧 text 导入。外部数据库未验证 |
| 本地回归，2026-12-12 | 在 `001b10c` 基础上整理测试后，用 Linux JDK 11 容器跑完 77 项，零跳过。9 份回归清单含 6 个实现、14 条检查，全部符合预期。另通过后端 29 项、实验脚本 11 项和图逻辑 2 项 |
| 已推送 `9fbf8e7` | [CI](https://github.com/CodeCanvas-Ak/IsoVista/actions/runs/49051565231) 和 [Docker Image CI](https://github.com/CodeCanvas-Ak/IsoVista/actions/runs/49051565137) 通过，覆盖此前的 YCSB Scan、SmallBank Balance 和 RUBiS StoreBid 改动 |
| 已发布基线 `001b10c` | [CI](https://github.com/CodeCanvas-Ak/IsoVista/actions/runs/48913621899) 和 [Docker Image CI](https://github.com/CodeCanvas-Ak/IsoVista/actions/runs/48913621903) 通过。前者使用固定 API 响应，后者按 digest 启动发布镜像，验证真实上传、队列、判定、归档和 DOT 下载 |
| 既有 SI 实验 | 18 条测量核对过预期、输入和限额，7 个分析文件离线重建一致。该归档的 `image_revision` 未知，无法归到当前版本 |
| 数据库 | 2026-12-09 曾验证 MySQL 9.3 并发采集与清理、PostgreSQL 16.16 两个策略、MariaDB 11.4.14。此次 H2 隔离测试已运行，外部数据库未重新验证 |

## 3. 当前风险

- **Windows 强制停止。** 退出钩子只清理本次采集器创建的私有表。旧版 JAR、无法挂接 Job Object、数据库阻塞或退出钩子未能及时完成时，强制终止仍可能留下表。`Stopped` 表示任务已停止，不保证外部数据库清理成功。实测覆盖 PostgreSQL 的 `POSTGRES-SAVE`、MySQL 的 `MYSQL` 和 MariaDB 的 `MARIA`，不推广到其他采集路径。

- **超时和反例。** JNI checker（`SMT_SI`、`SMT_SER`、`PolySI`、`PolySER`）在 `timeout_ms>0` 且支持对应 `historyType` 时（含谓词与 Elle 路径，以及 CLI、通用 `CheckerRunner` 和 Web 后端 `java -jar` 调用链）统一经 `IsolatedCheckerRunner` 在独立工作 JVM 执行，超时销毁子进程树并清理工作目录，主 JVM 不被 JNI 卡死拖住；`timeout_ms<=0`、非 JNI checker 或不支持该格式时保持原进程内语义（Viper 等外部进程仍走原 `Future.cancel` + 进程登记清理）。固定回归保留逐项独立 JVM（`CheckExecutor` 子 JVM 内设 `isovista.checker.dedicatedJvm=true` 防嵌套）。反例解释优先复用首轮剪枝求解的冲突证据做确定性图重建（0 次二次求解），解释不出时才回退一次未剪枝完整证据求解，且产出前核验真实有向环；无法核验出环或 DOT 无有效图语句时不归档 DOT、保留 `reject` 判定并附原因展示。SMT 适配器先检查内部一致性。`SMT_SI` 对寄存器额外检查两个提交事务从同一来源读取、互相覆盖对方所读的键且存在共同写键的情况，原生 SI 接受后按会话与共享键分组。至多 8 笔时枚举提交顺序，更大组先检查完整事件图。每组最多 2,048 笔、32,768 个约束计数单位、256 轮拓扑排序和 64 层递归。超限记录复核不完整，检查同会话版本回退后，按需移除只读事务、无保留读来源的纯写事务并重新分组。投影后可行不能证明原历史可行，未发现矛盾时沿用原生接受，仍可能漏判。DOT 仍分别经 `interpretSI` 和 `interpretSER` 调用 MonoSAT 生成。排序消除了已复现的假设遍历顺序差异。若历史建图时的字面量编号发生变化，或更换求解器版本，不保证仍选到同一环。限次解释失败不能推出历史合法。

- **计划边界。** v1 计划记录寄存器操作，跨会话读返回和提交确认由单独的调度文件约束。相同计划可能产生不同的数据库交错和读值。`TpccGenerator` 只生成 Stock-Level 子集的初始行，需显式重载计划。text 导入按首次出现重编号会话，拒绝跨会话重复事务号，加载后普通事务已成功，无法直接用于 JDBC 重放。
- **采集边界。** 逐事务尝试刷新 trace，硬中断可能丢失未刷新尾部。带 `incomplete` 标记的采集不能用于检查。采集失败时保留 `current/` 供诊断。导入的 `history_source_sha256` 校验原字节，`history_sha256` 校验解析后历史，两者可能不同。
- **比较范围有限。** 同预算比较限于 text 寄存器历史，三个 SI 实现和两个 SER 实现各自成组。寄存器实验采集和扫描仍限 PostgreSQL RC、RR 与 SI 检查。范围实验只对照正确性。按实际判定汇总未知预期，另列已知预期且符合的耗时。多维扫描由 Python 展开，每个组合单独调用 Java 生成计划。小规模样例用于验证流程，耗时含启动成本，无法据此判断算法扩展性。
- **模型与方言有别。** PostgreSQL 两个策略的初态、值域、写入方式和等待不同。Vue 只列 MYSQL、POSTGRES、MARIA。Elle 的 list-append EDN 与 C4 的寄存器 text 不可混用。范围双读限单表、一个写者、一次新键插入和相同主键区间的两次完整读取。两次都遗漏同一初始行时，RangeSnapshot 拒绝，Viper 跳过。Stock-Level 固定地区和订单，只更新库存。YCSB Scan 限单表字符串主键、一个字段和一次新键插入。SmallBank Balance 仅覆盖固定客户和一个转账事务。RUBiS 只含一次公开出价，不含代理竞价或结拍。Twitter 限固定关注图和一个写者，关注变化与发帖可在同一事务提交。医生值班限固定班次、两至三名初始在岗医生和两笔不同目标的更新。未覆盖一般 SQL、订单并发变动和任意删除。
- **外部工具限制。** SMT 原生输入压紧稀疏事务号，保留零起始和会话内递增校验。回归与对照每项独立 JVM，避免原生库重载。PolySI 与 SMT 可输出 DOT，Elle 绘制 SVG 依赖 Graphviz，Viper 无反例图。
- **性能统计口径。** 实验归档 `measurements.csv` 增加容器累计 `cpu_ms`，`summary.csv` 单列超时和每项指标的有效样本数、中位数、最近秩 P95、最小值与最大值。旧归档缺失的 CPU 计数留空。跨任务比较用独立容器的 `peak_cgroup_bytes`，包含子进程与计费缓存。Java `*-profile.csv` 的 `memory(KB)` 以 1024 字节为单位，取同一扫描点内该 checker 各次检查的最大采样值。样本来自计时边界处的 JVM 已用堆或所属 Viper、Elle 子进程的单次 RSS。父阶段包含子阶段的采样。JVM 堆仍由所有线程共享，不能从中推算单个线程的独占内存，也不涵盖 JNI 工作进程的堆。旧归档可能仅记录末次检查。独立的 `runtime_info.csv` 记录 JVM 堆与登记子进程 RSS 之和，CSV 列与 Web 接口均未变。
- **资源共享。** Web 并发仍竞争数据库和机器资源。实验使用串行调度并核验 cgroup，CPU 配额不保证独占核心。前端图与图表保留独立懒加载单元，修改分包时同时验证 Run 和 Bug 路由。

## 4. 执行路线

[交付复核](docs/guides/run-si-experiment.md#verify-replay-and-recapture)使用 `scripts/experiments/verify_delivery.py` 从完整的 PostgreSQL 实验归档生成两个配置。重放比较原始与解析后输入及判定；重新采集核对计划、调度、实际隔离、尝试轨迹及提交历史，允许自由并发改变交错。

[M7](docs/plans/11-roadmap.md#m7) 已覆盖 12 种独立产品，包含云 NewSQL 和 NoSQL，达到 C4 数量和类别要求。阶段依赖和通过条件只维护在[实施路线图](docs/plans/11-roadmap.md)，长期覆盖见[平台目标](docs/plans/README.md#criteria)。
