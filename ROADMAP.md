# IsoVista 代码地图

> 代码核对：2026-12-09，阶段 3 的图契约与 Web 演示，基于阶段 2 提交 `1edfa0f`。
>
> 本文只维护当前代码事实、配置与运行、已知风险和执行入口。目标态设计在 [docs/plans/](docs/plans/README.md)，完整单人路线在 [11-roadmap](docs/plans/11-roadmap.md)；规划内容不得当作已实现能力。

## 1. 代码地图

### 1.1 三条主链路

- **Java CLI 核心**：生成或加载历史，调用 collector 在数据库执行，再由一个或多个 checker 验证。
- **FastAPI 编排层**：运行队列交给 worker 池，每次运行使用独立工作目录与结果目录，写入配置并启动 shaded JAR，读取 `current/` 与 `result/`。
- **Vue 展示层**：配置实验、查看运行与 bug，使用 G6 展示依赖图、ECharts 展示指标。

```text
properties / uploaded history
             │
             ▼
Generator / Loader ──▶ Collector ──▶ History ──▶ Checkers
                           │                       │
                           └──── observed values   ├─▶ current/bug_N
                                                   └─▶ profiles + result
FastAPI：queue → worker 池 → workspaces/run_<uid>/config.properties → java -jar → result/run_<uid>/
Vue：Configuration / RunList / RunView / BugList / BugView
```

### 1.2 目录与代码锚点

| 位置 | 当前职责 | 修改时先看 |
| --- | --- | --- |
| `src/main/java/Main.java` | CLI、注册、生成/加载、验证、参数扫描、结果收尾 | `run()`、`runOneShot` |
| `config/Config.java` | 实际配置键与默认路径 | `util/ConfigParser.java`、根目录配置 |
| `history/` | History/Session/Transaction/Operation、loader、serializer | `HistoryLoaderFactory`、对应测试 |
| `generator/general/` | RW-register 负载与键分布 | `GeneralGenerator.java` |
| `collector/` | JDBC 执行、读值回填、重试与清理 | `Collector.java`、`DBClient.java`、数据库子包 |
| `checker/C4/` | RC/RR/RA/TCC 图检查及 list 变体 | `C4.java`、`C4List.java` |
| `checker/PolySI/` | SI 图与约束检查 | `verifier/`、`graph/` |
| `checker/VeriStrong_{SI,SER}/` | 通过 JNI/MonoSAT 检查 SI/SER | 对应 `SMTChecker*` |
| `checker/{Viper,elle}/` | 外部进程 checker 适配 | 进程参数、PID 注册、输出解析 |
| `checker/result/` | 统一结果：`CheckerStatus`、`CheckerResult`、`CheckerRunner`（超时、OOM、错误分类与反例归档） | `CheckerRunner.run` |
| `regression/` | 回归套件与分进程 `CheckExecutor` | `RegressionSuite.run`、`benchmarks/regression/` |
| `util/` | 配置映射、profile、运行时记录、结果打包、输入指纹与版本信息 | `Profiler`、`Runtime*Recorder`、`RuntimeDataSerializer`、`RunRecord`、`HistoryFingerprint` |
| `backend/` | `main.py` 管理 API、任务队列与进程。`run_inputs.py` 管理上传及 Java 配置。`result_store.py` 索引运行和反例。`graph_view.py` 读取归档 DOT | 端点及其前端消费者 |
| `frontend/src/` | `features/` 按配置、运行、反例分组。`components/` 放通用导航。`api/` 封装请求 | `features/configuration`、`features/runs`、`features/bugs` |
| `src/test/java/` | SI/SER 算法、主流程、Elle 适配、统一结果、回归套件、结果归档与历史 round-trip | `TestSIVerifier`、`TestSERVerifier`、`MainTest`、`ElleTest`、`CheckerRunnerTest`、`RegressionSuiteTest`、`RuntimeDataSerializerTest`、`HistoryFingerprintTest` |
| `backend/test_main.py`、`backend/test_graph_view.py` | 后端存储、运行隔离、归档读写及 DOT 契约回归 | 使用临时目录，禁止真实 worker 启动 |
| `benchmarks/regression/` | 回归历史和用例清单，逐条声明 checker、隔离级别、预期 verdict 与依赖 | `regression.RegressionSuite` |
| `scripts/experiments/` | Docker 同预算 SI 实验、离线分析及 PolySI 历史归约 | [实验归档](docs/run-si-experiment.md) · [历史归约](docs/run-history-reduction.md) |
| `examples/histories/` | SI、SER、TCC 原始历史样例 | 预期结论已在回归用例中实际验证 |
| `scripts/standalone/` | MySQL、PostgreSQL 本地 Compose | 对应 compose 文件 |
| `third_party/` | Viper、MonoSAT、Elle CLI 等资产 | 不手改 |

### 1.3 Java 主流程

1. `Main.run()` 先扫描 `collector` 并校验 `db.type`，缺失或未知类型会在 checker 扫描和原生库初始化前失败；实现类以静态 `NAME` 注册，并需要 `Properties` 构造函数。
2. `workload.skipgeneration=false` 时生成并采集历史。每次采集在专用 `dbtest` 命名空间使用独立表，执行失败会传给调用者。为 `true` 时先快照 `history.path`，再按 `history.type` 解析。归档中 `history_source.txt` 或 `history_source.edn` 保留原始字节，`run.json` 记录相对路径及源 SHA-256。
3. 一个历史可依次运行多个 checker，每个 checker 由 `CheckerRunner` 包成一条 `CheckerResult`：`ACCEPT`/`REJECT` 是结论，`TIMEOUT`/`OOM`/`ERROR`/`SKIPPED` 是非结论状态，不会被写成 accept 或 reject。返回 `false` 时写入 `current/bug_N/`：text 历史保存为 `bug_hist.txt`，Elle 历史保存为 `bug_hist.edn`，`bug.json` 记录 checker、隔离级别、状态、反例引用与历史哈希。checker 未实现反例图时只保留历史并写明 `counterexample_format=none`，不伪造 `conflict.dot`。
4. `workload.variable` 支持单维批量扫描；每次覆盖一个 `workload.*` 值。
5. `RuntimeDataSerializer` 将配置、日志、profile 和 bug 写入 `<output.path>/<output.run_id>`，未指定 `output.run_id` 时使用 `run_<timestamp>`；归档配置使用副本并移除 `db.password`，同时将 `db.url` 的 userinfo 密码和敏感参数替换为 `<redacted>`，运行时原始配置不变。文件移动失败会向上传播，不再生成看似完整的成功结果。
6. 写入逐 checker 的 `results.yaml` 和运行清单 `run.json` 后发布终态 `metadata.json`。`CheckerResult` 与 `RunRecord` 均以 snake_case 序列化，`CheckerStatus` 写小写值。Viper 每次验证使用独立目录，成功退出并取得本次的布尔判定才进入语义结果。

CLI 失败会保留 `current/`。下次执行会把已有的非日志产物移到 `workspaces/cli_previous_<uid>/`。直接启动多个 CLI 时，每个进程需要自己的工作目录。

### 1.4 FastAPI 与 Vue 契约

- 后端从工作目录读取 `DBTest-1.0-SNAPSHOT-shaded.jar`，因此按仓库约定从根目录启动。
- `POST /upload/` 接受 multipart，返回 `upload_id`。`POST /run` 提交任务时将上传字节复制到运行工作目录。程序化调用也可使用 `examples/histories/` 或 `benchmarks/regression/` 中的历史。工作目录为 `workspaces/run_<uid>/`，结果归档为 `result/run_<uid>/`。
- `ISOVISTA_MAX_PARALLEL_RUNS` 默认 1。并行任务使用独立目录和采集表，仍共享 CPU、内存及数据库资源。
- 准备或执行异常会发布 `Failed`。`PUT /stop?run=<uid>` 支持指定运行中或待执行的任务，停止后归档为 `Stopped`。Linux 下 worker 向运行的进程组发送终止信号。
- `GET /run/{run_id}` 提供同一运行的活动或归档详情，列表和详情透传 `checker_results`。前端用 `run_uid` 定位详情、停止、日志和归档，用 `bug_uid` 定位反例和标签。归档读取端点继续接受旧数字 ID。实时端点支持 `?run=<uid>`，默认运行用启动和提交顺序裁决。
- `RunStore`、`BugStore` 每次扫描都重建计数与索引，损坏或字段不全的 metadata 会记录并跳过；实时信息来自该运行自己的 `current/`。
- `GET /view/{bug_id}` 返回 `schema_version: 1`、`name`、`nodes`、`edges`、`warnings` 和归档上下文 `context`，可附 `message` 与 `counterexample`。`in_cycle` 为布尔值，`style` 默认 `solid`，平行边使用独立 ID，`relate_to` 引用已解析的边 ID。解析失败、DOT 超过 4 MiB 或仅有 SVG 时返回说明。`GET /download_dot/{bug_id}` 直接下载归档字节。
- `BugView.vue` 首次布局聚焦 checker 标记的反例环，可选事务或依赖查看操作和推导，切换完整图并导出 PNG 或 TikZ。无环标记的归档可查看完整图，有超过 100 个节点或 250 条边的预览使用网格布局，大型无环标记图需要手动打开。图形导出记录 checker、隔离级别、运行和反例 ID 及导出时间，旧档案缺失字段时显示已有信息。
- bug/run 下载按请求创建独立临时 ZIP；前端分别使用 `bug-<id>.zip`、`run-<id>.zip` 文件名。配置写入 localStorage 前移除 `db.password`；Java 与后端的成功/失败归档还会清洗 `db.url` 内嵌凭据，实际运行仍使用当次输入的原始配置。运行列表区分 `Failed` 与 `Stopped`。
- 后端通过 `ISOVISTA_ROOT` 告知 Java 外部工具资产的根目录。浏览器可见的 API 地址由 `VITE_BACKEND_URL` 指定，默认是 `http://127.0.0.1:8000/`。

## 2. 配置与运行

### 2.1 配置键

| 分组 | 当前键 |
| --- | --- |
| 数据库 | `db.url`、`db.username`、`db.password`、`db.type`、`db.isolation` |
| 负载 | `workload.type`、`workload.skipgeneration`、`workload.history/session/transaction/operation`、`workload.readproportion/key/distribution`、`workload.variable` |
| 已有历史 | `history.path`、`history.type`（`text` 或 `elle`） |
| checker | `checker.isolation`，支持单个值或列表字符串；`checker.timeout_ms`（0 表示不超时）；`checker.elle_plot`（可选，归档 Elle 的 SVG 反例图，需要 graphviz） |
| 输出与性能 | `profiler.enable`、`output.path`、`output.run_id`（仅允许 `[A-Za-z0-9._-]{1,128}`） |

Collector 注册名为 `MYSQL`、`POSTGRES`、`POSTGRES-SAVE`、`H2`、`MARIA`。其中 `POSTGRES` 指向 `collector.postgresql_reproduce`，普通 `collector.postgresql` 使用 `POSTGRES-SAVE`，不要按目录名猜配置。

`checker.isolation` 当前映射：

| 配置值 | 实现 |
| --- | --- |
| `READ_COMMITTED` / `REPEATABLE_READ` / `READ_ATOMICITY` / `TRANSACTIONAL_CAUSAL_CONSISTENCY` | `C4` |
| `SNAPSHOT_ISOLATION` | `PolySI` |
| `SERIALIZABLE` | `SMT_SER` |
| `VIPER_SNAPSHOT_ISOLATION` | `Viper` |
| `POLYSI+_SNAPSHOT_ISOLATION` | `SMT_SI` |
| `ELLE_TRANSACTIONAL_CAUSAL_CONSISTENCY` | `ELLE_TCC`；内部枚举为 `CAUSAL_CONSISTENCY`，Elle 命令使用 `causal-cerone` |

### 2.2 环境与常用命令

- Java 使用 **JDK 11**，前端使用 **Node 24**，Python 容器与 CI 使用 **3.10** 并安装 `backend/requirements.txt`。
- 所有相对路径以仓库根目录为基准。MonoSAT、Viper、Elle、VeriStrong 和数据库有额外依赖，完整验证优先 Linux/容器。

```bash
# Java：JDK 11
mvn -B -DskipTests package
mvn -B -Dtest=MainTest,HistoryLoaderSerializerTest,ElleTest,ConfigParserTest,RuntimeDataSerializerTest test
mvn -B clean test

# 回归套件：逐用例打印 checker、预期与实际 verdict；--probe 只报告不判定
java -cp target/DBTest-1.0-SNAPSHOT-shaded.jar regression.RegressionSuite benchmarks/regression
java -cp target/DBTest-1.0-SNAPSHOT-shaded.jar regression.RegressionSuite benchmarks/regression --probe [--only si-]

# 后端语法与隔离回归
python -m compileall -q backend
python -m unittest backend.test_main backend.test_graph_view

# 前端：在 frontend/ 下执行
npm ci
node --test src/features/bugs/graphPresentation.test.js
npm run build
npx playwright install --only-shell chromium
npm run test:browser
# 启动独立的应用容器后，从 frontend/ 验证真实上传与归档
npm run test:docker-web

# 正式集成镜像
docker build --no-cache -t isovista .

# 本机完整 Java 测试环境：先构建当前应用镜像，再复用其中的 JDK 11/native 资产
# 不要用 Maven 3.6.3 代替；旧 Surefire 可能报告 BUILD SUCCESS 但实际发现 0 个 JUnit 5 用例
docker build -t isovista:local .
docker build -f scripts/standalone/test-env.Dockerfile -t isovista-test-env:local .
docker run --rm -v "${PWD}:/workspace" -v isovista-m2:/root/.m2 -w /workspace isovista-test-env:local mvn -B clean test
# 本机只有 JDK 25 时上述命令必须走容器；离线加 -o，否则 Maven 会卡在依赖重解析
```

本地 Web 顺序：

1. 在 JDK 11 下打包，并将 `target/DBTest-1.0-SNAPSHOT-shaded.jar` 复制到仓库根目录。
2. 从根目录运行 `python backend/main.py`。
3. 在 `frontend/` 运行 `npm ci` 和 `npm run dev`。
4. 使用有权限在 `dbtest` 命名空间创建和删除私有表的专用测试数据库账号。

### 2.3 已记录验证状态

2026-12-09，阶段 3 Web 演示。当前检出的 Docker 应用镜像及 Node 24 生产构建通过，后端 29 项、图展示逻辑 2 项回归通过。浏览器上传同仓库的 SI 正反例和一行非法历史，分别得到 `accept`、`reject` 和 `Failed`。两份有效历史的原始字节与 run manifest 的 SHA-256 一致，独立下载的 DOT 与 run ZIP、bug ZIP 完全相同。实测反例环含 9 个事务和 9 条边，展开推导后显示 18 个事务和 21 条边，PNG 与 TikZ 导出已核对。合成的无标记图含 160 个事务和 280 条边，手动开启网格预览用时约 0.43 秒（单次本机浏览器观测）。非法 DOT 显示解析失败说明并保留原件下载。其他 checker 和活库沿用阶段 2 的验证记录。

2026-12-09，阶段 2 同预算对照。PolySI、SMT_SI、Viper 对两个 SI 历史各重复三次，18 项全部符合预期。每项均核实 1 CPU 配额、2 GiB 内存、零 swap 和 240 秒限额。Docker 定向验证了超时、OOM、遗留容器清理和续跑。离线重建的 CSV、SVG 与 Markdown 逐字节一致。

2026-12-09，阶段 2 输入与判定验收。

| 检查 | 结果 |
| --- | --- |
| Java 与外部 checker | Linux JDK 11 容器全量测试 77 项通过，0 跳过。打包回归 8 个用例、12 条检查全部通过。另以最终镜像确认 Elle 拒绝样例保留原始 EDN 和 SVG。 |
| 镜像与后端 | 应用镜像构建通过，镜像内 Python 回归 25 项通过。 |
| 数据库采集 | MySQL 9.3 的两次并发采集通过，完成和停止后无遗留测试表。PostgreSQL 16.16 的两个 collector 和 MariaDB 11.4.14 均通过活库冒烟。H2 回归覆盖并发表隔离、失败传播及下一次采集。 |
| Web | Node 24 生产构建及 Ego 浏览器验证通过。两份历史得到各自的判定，下载 ZIP 的源文件字节及 SHA-256 分别匹配。按 UID 停止第二个任务时第一个仍在运行，超时显示为 `Incomplete`。 |

阶段 1 的历史记录如下。

| 项目 | 当前记录 |
| --- | --- |
| 后端语法与回归 | 2026-11-24：`compileall` 通过；`backend.test_main` **18 项通过**，覆盖 URL 内嵌凭据清洗、Stopped、ZIP 异常清理、运行目录隔离、活动运行列表与指定 run 的实时端点 |
| 前端生产构建 | 2026-11-24：Vite build 通过且无 chunk 警告。`chart` 590.13 kB（gzip 197 kB）只由 RunView 懒加载，`graph` 1500.81 kB（gzip 445 kB）只由 BugView 懒加载；两者是 ECharts/G6 运行时本身，`chunkSizeWarningLimit` 提到 1600 kB 并注明原因 |
| Java 全量测试 | 2026-11-24：容器内 Linux JDK 11 `mvn -B -o clean test` 实际执行 **67 项，0 failure、0 error、0 skipped**，其中 `RegressionSuiteTest` 逐条 fork 子进程跑完 12 条检查 |
| 回归套件 | 2026-11-24：8 个用例 12 条检查全部 ok——SI 的 PolySI/SMT_SI/Viper 正反例、SER 的 SMT_SER 正反例、C4 正反例、Elle 正反例。过程中修正两处环境事实：SMT 求解器要求事务号从 0 开始，Elle 缺 graphviz 时会整次崩溃 |
| 后端并行与端到端 | 2026-11-24：容器内 `ISOVISTA_MAX_PARALLEL_RUNS=2` 同时提交两个运行，均 `Finished`，结果目录互不相同、`workspaces/` 运行后清空。修复配置文件相对路径导致 Java 找不到配置、输出目录双层嵌套、活动运行列表 500 三个问题 |
| 真实 MySQL 与 Viper | 2026-11-21：MySQL 9.3 专用 `dbtest` 正向生成/采集成功，PolySI `NO BUG`、Viper `sat: True`；同一已知 SI 异常经 PolySI 与 Viper 均检出（`sat: False`、`bug_count=2`）。修复了 text loader 未提交事务导致 Viper 忽略写操作的问题，普通提交与 aborted write 均有回归测试 |
| 真实 Elle/TCC 核验 | 2026-11-24：真实 elle-cli `causal-cerone` 对合法 list-append 正例返回 `true`，对 internal 违例负例返回 `false`（退出码 1），Java 均按 verdict 接收；C4 对 `yugabyte_tcc.txt` 判定为 `false`。Elle 的 SVG 反例图需要 graphviz，缺失时自动降级为不绘图且不影响 verdict |
| Docker、数据库、真实 Web 端到端 | 2026-11-21：完整 Ubuntu 22.04 镜像已实际构建并启动；Ego Browser 验证真实 MySQL 运行、历史上传、PolySI+Viper 双检出、Runs/Bugs 列表、Run 详情图表、Bug 详情图形组件、Run/Bug ZIP 下载与 Stop。2026-11-24 只重跑了后端容器冒烟，未重跑浏览器端到端 |

## 3. 当前风险

### P1：影响实验与维护

- 前端 CI 在生产构建后使用 Chromium 和固定归档 API 响应，覆盖运行详情图表、反例环与完整图切换、无预览时下载原始 DOT。Docker Image CI 发布镜像后按 digest 启动独立容器，以 `npm run test:docker-web` 验证真实 FastAPI 上传、队列和 PolySI 归档。
- `yugabyte_tcc.txt` 是 text RW-register 历史，Elle 使用 list-append EDN；两者没有通用等价转换，当前分别用于 C4 与真实 EDN 核验，不得混用 verdict 口径。
- 反例图能力按 checker 不同：PolySI 与 SMT 输出 DOT，Elle 只能输出 SVG 且需要 graphviz（缺失时自动不绘图），Viper 当前没有反例图。`counterexample_format` 如实记录，Bug 页面可打开不等于该 checker 有冲突图。
- `chart` 与 `graph` 为避免运行时循环初始化错误而保留完整懒加载单元，体积即 ECharts/G6 运行时本身；后续优化必须同时验证 Run/Bug 路由。
- SMT 回归与对照实验每项使用独立 JVM，以避开同进程重载原生库的问题。text 适配器保留零起始和会话内递增检查，并紧凑映射稀疏事务号。旧 SMT_SI 在稀疏正例上发生原生数组越界，两个原生 checker 的新回归均通过。
- Web 并发运行仍竞争数据库及机器资源。独立实验 CLI 串行调度，按项验证 Docker CPU、内存与 swap 限额。论文测量宜使用空闲机器，CPU 配额允许限速但没有独占物理核心。

## 4. 执行路线

完整任务、依赖和阶段验收只维护在 [11 · 单人实施路线图](docs/plans/11-roadmap.md)。

| 顺序 | 目标 | 专题文档 |
| --- | --- | --- |
| 阶段 0 | JDK 11 基线、已知问题回归、CLI/Web 冒烟 | 本文当前风险 |
| 阶段 1 | 回归历史、统一 checker 结果与 run manifest | 02、06、10 |
| 阶段 2 | 参数矩阵、公平性能对比、可重建图表 | 03、09、10 |
| 阶段 3 | 图数据契约、异常解释与演示闭环 | 08 |
| 阶段 4 | 论文、干净环境复现与答辩交付 | 11 |

**阶段 2 已实现 SI 正反例的同预算 YAML 对照及离线报告。** 当前矩阵按导入历史、checker 和重复编号展开。参见 [实验运行指南](docs/run-si-experiment.md)。后续按课题需求扩展负载参数和代表性历史。

阶段 3 的本地入口见 [Docker 启动](README.md#run-this-checkout-with-docker) 和 [SI 演示](docs/use-cases.md#demonstrate-si-with-uploaded-histories)。演示使用上传历史，覆盖接受、拒绝和非法历史导致的运行失败。

主线后的离线历史归约支持带初始事务和唯一写值的文本历史。它保留 PolySI 的 SI 反例环，并在独立容器中复核最终历史。 [运行指南](docs/run-history-reduction.md)

修改目录、入口、配置键、API、结果字段或测试命令后，同步更新本文及直接消费者；阶段性流水账和长期设计细节不要写入本文件。
