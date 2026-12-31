# IsoVista 实施路线图

IsoVista 2.0 的 P0–P4 工程重构已完成，基线为 `eb72661`。下一轮先做 **[R · 第二轮架构收口](#r)**（R0–R2 必须在 P5.1 之前），再进入 [P5.1 · SmallBank 四库对账](#p51)。P5–P9 是待实施计划，完成范围以[实测记录](../validation.md)为准。平台目标见 [C1–C6](README.md#criteria)，原有验收条件见 [M1–M7](#milestones)。

## 执行顺序

| 顺序 | 首批交付 | 要回答的问题 | 平台目标 |
| --- | --- | --- | --- |
| 0 · [R0](#r0) → [R2](#r2) | 归档与执行语义的止血和收敛 | 归档里的代码版本、输入哈希、配置和判定是否都是真的？ | C1、C2、C5、C6 |
| 1 · [P5.1](#p51) → [P5.2](#p52) | 四库的余额与有序扫描对照 | 相同计划在不同数据库上读到哪些版本和行？ | C3、C4、C5 |
| 2 · [P6.1](#p6) | 订单窗口移动的 Stock-Level | 低库存商品数量不变时，能否发现商品集合变化？ | C3、C6 |
| 3 · [P7](#p7) | 同规格检查器分歧复查 | 两个判定是否可比，哪一步开始出现差异？ | C1、C2、C6 |
| 4 · [P8](#p8) | 自动找例、缩减和数据库重采 | 能否从一次异常观测得到可独立复核的小例子？ | C5、C6 |
| 5 · [P9](#p9) | CLI、Web 和离线报告共用实验归档 | 换一台机器，能否从报告追到原始证据并复查？ | C2、C5、C6 |

单线开发按表中顺序推进。R0–R2 必须先于 P5.1；[R3](#r3) 与 P5.1 同批实施，不单独空转；[R4](#r4) 成本极低，可随时插入；[R5](#r5) 为中期项，不阻塞 P5–P9。若并行开发，P7.1 可在 P5.1 后用已有寄存器历史独立开展。P5.3 和 P6.2 按负载逐项补齐，不阻塞 P7–P9 的首批交付。每项单列已验证和未验证组合，首批通过只计入对应子项。

<a id="r"></a>
## R · 第二轮架构收口（P5.1 之前）

依据 2026-12-31 的只读源码复核（`HEAD=eb72661`；未跑测试、未复现实验，结论均带文件与行号，实施时逐条复核）。核心判断：P0–P4 的合同内交付完成，但平台级不变量——输入同一性、代码身份真实、超时预算语义一致、配置契约严格——尚未收口。各项完成后按[实测记录](../validation.md)补实测数据。

<a id="r0"></a>
### R0 · 证据链止血

1. **代码身份**　[BuildInfo](../../src/main/java/util/BuildInfo.java) 改为构建期把真实提交写进 JAR 内属性，删除运行时读环境变量与进程当前目录 `git rev-parse` 的逻辑；`run.json` 增加运行时实测的当前 JAR SHA-256。已归档产物中的 `code_revision` 可能指向上一提交，需重打镜像并更正交接里的 JAR 摘要。
2. **脱敏统一**　[ConfigSanitizer](../../src/main/java/config/ConfigSanitizer.java) 与 [IsolatedCheckerConfig](../../src/main/java/checker/result/IsolatedCheckerConfig.java) 合并为同一套密钥过滤，归档、日志和 worker 传输共用。
3. **配置冲突可达**　[CheckerRunner](../../src/main/java/checker/result/CheckerRunner.java) 在改写 `checker.isolation`、`history.type` 之前校验冲突，使[接入指南](../development/how-to-implement-a-new-checker.md)承诺的矛盾即配置错误在主入口生效；上下文构造去掉异常时回退原配置的放行策略。
4. **结果契约与模型假设**　[CheckerResult](../../src/main/java/checker/result/CheckerResult.java) 的跳过时长与自身说明对齐；`assumptions` 补 text 导入重编 session、elle 导入丢弃在途事务、原生输入重编事务号等假设，用机器可读短码加文案。

**验收**　每份归档的代码提交、JAR 摘要、配置、输入哈希和判定都能自证；任何密钥不出现在归档、日志和 worker 文件；故意构造的配置矛盾在主入口报配置错误。

<a id="r1"></a>
### R1 · 输入冻结与哈希同源

同一份输入目前有三份不同源的表示：源文件字节、内存模型的规范序列化（[RunCollector](../../src/main/java/run/RunCollector.java)）、原生求解器输入（[NativeSMTChecker](../../src/main/java/checker/NativeSMTChecker.java) 经 [TextHistorySerializer](../../src/main/java/history/serializer/TextHistorySerializer.java) 重编事务号）。[TextHistoryLoader](../../src/main/java/history/loader/TextHistoryLoader.java) 按首次出现重编 session 号，稀疏 session 的文件其规范序列化与原字节不同。[HistoryFingerprint](../../src/main/java/util/HistoryFingerprint.java) 声称标识检查器实际消费的输入，需改为确实如此。

1. 采集或导入结束后定稿一份冻结输入（字节、摘要、类型），检查器输入、worker 输入文件、`bug_hist.*` 和记录哈希全部从这同一份字节派生。
2. 修 [History](../../src/main/java/history/History.java)：事务表与 session 列表一致、确定性遍历、初始化事务不再硬编码类型与编号。
3. [CheckOrchestrator](../../src/main/java/run/CheckOrchestrator.java) 不再把可变历史交给多个检查器；每个结果记录自己的输入摘要、采集标识和 point。

**验收**　归档历史文件字节、记录哈希与喂给求解器的字节三者恒等；多检查器同输入运行时，追加初始化事务的检查器不改变其他检查器看到的输入与归档摘要。

<a id="r2"></a>
### R2 · 单一执行生命周期与预算语义

进程内、嵌套 worker、专用 JVM 或容器三套生命周期并存，而严格回归与 Python 实验主链路都走专用 JVM 或容器（[RegressionSuite](../../src/main/java/regression/RegressionSuite.java) 传专用 JVM 开关、[run.py](../../scripts/experiments/run.py) 不写 `checker.timeout_ms`），嵌套 worker 反而缺少真实覆盖。

1. **删旧轨**　[CheckerRunner](../../src/main/java/checker/result/CheckerRunner.java) 与 [IsolatedCheckerRunner](../../src/main/java/checker/result/IsolatedCheckerRunner.java) 中只剩测试在调的旧入口、全局弱引用表与定时清理线程，以及 worker 内按类名反射的后门，迁到统一入口后物理删除。
2. **隔离边界**　构造与适用性检查移进 worker，父进程只用清单静态元数据预检；非隔离路径的适用性检查纳入计时与超时。
3. **预算拆分**　求解预算与证据预算分开：判定先落盘，反例与图在独立宽限预算里生成，失败或超时不得改写已得出的接受与拒绝。
4. **语义标注**　结果显式记录本次是否隔离执行与分段时间；`checker.timeout_ms=0` 明确为进程内无超时裸跑；非隔离超时后不再假装现场干净（终止批次或转隔离重跑）。

**验收**　新增一组集成测试强制真实内置检查器走嵌套 worker，验证超时硬杀、输入摘要校验和反例预算分离；任何超时、内存不足或崩溃都不改写已得判定，也不留下继续写共享归档的线程。

<a id="r3"></a>
### R3 · 扩展点注册化（与 P5.1 同批）

新增一种工作负载目前要改五处通用代码（[ExecutionPlan](../../src/main/java/generator/ExecutionPlan.java) 的模板分派、[PredicateType](../../src/main/java/workload/PredicateType.java) 的静态表、[RunArtifacts](../../src/main/java/run/RunArtifacts.java) 的格式分支、[RunCollector](../../src/main/java/run/RunCollector.java) 的两个输入槽位、[Main](../../src/main/java/Main.java) 的场景特判），而[接入指南](../development/how-to-implement-a-new-checker.md)承诺不需要修改通用执行代码。

1. `db.type` 拆成方言与预加载模式两个配置项，旧值保留兼容映射，删掉字符串黑名单与特判。
2. 建显式数据库能力注册表，收敛产品识别、支持的隔离级别、支持的负载、预加载要求、SQLState 重试分类和产品验证；[DutyCollector](../../src/main/java/collector/DutyCollector.java) 只保留业务事务与冲突规则。
3. 建工作负载描述符注册表，统一声明标识、历史格式、计划类、采集器、是否需 trace 与预加载、支持的调度。
4. [CheckerCatalog](../../src/main/java/checker/CheckerCatalog.java) 允许同一检查器模块的不同格式配不同隔离与预算策略；文档改写为当前真实支持边界。

**验收**　P5.1 四库 × 四计划 × 两隔离级别矩阵跑通，且新增一种负载不再修改通用执行代码。

<a id="r4"></a>
### R4 · 包边界

顶层包循环依赖组为 `checker`、`collector`、`generator`、`history`、`util`、`workload` 六个包，回边只有两条：[ConfigParser](../../src/main/java/util/ConfigParser.java) 指向检查器清单，以及 `util` 内三个历史相关的工厂与指纹类指向 `history`。把这些类移到所属包后 `util` 只依赖配置，顶层即无环。`checker`、`generator`、`collector` 三个包内循环是同一模式——接口与注册表同包，把接口下沉到独立子包即可。[LayeredDependencyArchitectureTest](../../src/test/java/checker/LayeredDependencyArchitectureTest.java) 需增加全局无环规则防止回退。不拆 Maven 多模块。

**验收**　顶层包无环且有测试守住，包级改动不改变任何行为。

<a id="r5"></a>
### R5 · 跨语言单一事实源（中期）

`scripts/` 与 `backend/` 的 Python 生产代码与 Java 主代码同量级，其中每个数据库产品各有一份脚本，与 [DutyCollector](../../src/main/java/collector/DutyCollector.java) 各写了一遍数据库知识。改为由 Java 导出能力清单（检查器、格式、隔离策略、运行时、数据库能力、失败分类、假设短码），Python 与 Web 只读；失败分类不再由 Python 另行定义优先级；每库一个脚本收敛为配置驱动的矩阵脚本。

**不做**　不换语言（原生求解器、进程级硬杀与 JDBC 采集是核心资产），不上 Spring Boot、微服务或全面虚拟线程，不拆 Maven 多模块，不上重型跨语言 Schema 工具链，也不在 Java 侧另造分析层（分析现在在 `scripts/experiments/`）。

<a id="p5"></a>
## P5 · 把同一业务计划放到四个数据库上跑

先覆盖 H2、PostgreSQL、MySQL、MariaDB。历史上的[医生值班实测](#m7)只证明该场景的覆盖范围。P4 时 Java 25 下 MySQL、MariaDB、Oracle 的真实服务连接均未验证。Oracle 暂不计入本轮四库。

<a id="p51"></a>
### P5.1 · SmallBank 四库对账

1. **先跑一组对照。** 从 [SmallBank Balance](../guides/predicates.md#smallbank-balance) 的 `split` 和 `outside` 开始。用同一份 Java 25 构建重跑 H2、PostgreSQL，再复用[医生值班四库脚本](../../scripts/experiments/doctor_duty_matrix.py)的产品配置接入 MySQL、MariaDB。记录源码提交、镜像摘要、数据库与驱动版本和各连接的实际隔离级别。后两库还需确认表引擎为 InnoDB。
2. **独立对账。** 扩展[采集器](../../src/main/java/collector/BalanceCollector.java)和[实验脚本](../../scripts/experiments/smallbank_balance.py)，显式记录产品。从实际读取的账户、金额和版本还原两次观测，核对写者更新的三行与最终八行共 12,000 分。保留旧版双库预期作回归参考。新产品的读值不能由库名或隔离级别推定。
3. **跑齐四个计划。** `split`、`pair`、`reverse`、`outside` 各跑 RC 和 RR。冻结每次采集的历史，分别交给 `BalanceSnapshot` 和 `PolySI`。报告并列展示读值、版本、业务对账、两项判定和差异文件。重点复核 `split-rr` 是否混读，以及双人总额相同但账户版本变化的情形。

**验收**　4 库 × 4 计划 × 2 隔离级别，计划首采 32 次、检查 64 次。逐格核对交错、提交和清理记录，停库复查同一历史，再独立重采核对。另验失败后的回滚、清理与重跑。重试、复查、重采另计。失败和跳过保留在[计划分母](checking-and-analysis.md#metrics)中，列明原因和未验证项。四库均有完整证据后才标记完成。RC 历史被 SI 检查拒绝不能单独证明数据库有缺陷。

<a id="p52"></a>
### P5.2 · YCSB Scan 四库对照

复用 P5.1 的产品配置、归档和清理流程。[有序扫描](../guides/ycsb-scan.md)先跑窗口内插入 `shift` 和窗口外对照 `beyond`，再补 `start`、`below`、`grow`。四库各跑 RC、RR，核对字符串排序、起点、返回行序和被挤出的尾行。

**验收**　计划首采 40 次、检查 80 次。用 `ScanSnapshot` 和 `PolySI` 复查同一份历史，报告能区分窗口移动、未满窗增长和窗口不变。沿用 P5.1 的失败与重采统计口径。

### P5.3 · 逐项扩展其他负载

先追加 YCSB 同键冲突、回滚与重试，再分别扩展 [RUBiS 出价](../guides/predicates.md#rubis-bid)、[Twitter 时间线](../guides/predicates.md#twitter-timeline)和固定窗口 Stock-Level。沿用各自的正例与对照，按产品、计划版本和隔离级别记录结果。锁等待、回滚确认和重试后的可见版本单独核对。

<a id="p6"></a>
## P6 · 让并发写入改变查询结果的成员

### P6.1 · Stock-Level 动态订单窗口

从现有 [Stock-Level 子集](../guides/predicates.md#stock-level)另建版本化计划，先跑 H2 和 PostgreSQL。读者查两次最近 20 个订单，写者在中间提交新订单、订单行并推进 `D_NEXT_O_ID`。保留固定窗口旧例，另设窗口不受影响的对照。

**验收**　能从两次窗口边界、进出窗口的订单行和库存版本，独立重建去重后的低库存商品集合。覆盖数量相同而成员不同的例子。旧版[投影](../../src/main/java/checker/PolySI/StockProjection.java)只支持固定成员，遇到无法表达的历史要明确给出不兼容原因。新版本只声明已支持的事务子集。

### P6.2 · 扩大并发范围

按 SmallBank 多笔转账、YCSB 多写者混合插入更新删除、医生值班多班次和多医生的顺序扩展。每项先说明相对[既有子集](#m6)新增的交错，再用一组触发例和一组对照证明能追踪每次提交或回滚。分别给出业务约束与隔离检查的结论。

<a id="p7"></a>
## P7 · 复查检查器分歧

- **P7.1 · 记录判定依据**　将 [SMT_SI 的二次核验](../guides/run-si-experiment.md#how-smt_si-confirms-a-register-acceptance)写入结构化结果。分别保存原生判定、核验范围、是否完成、限额和最终依据。用[可独立枚举的小历史](../guides/run-si-experiment.md#enumerate-small-si-histories)核对接受与拒绝，再用受限预算覆盖核验未完成的路径。仅靠投影未发现矛盾时，明确标记原生接受尚未获得完整确认。
- **P7.2 · 保存可复查的分歧**　先做寄存器 SI 组（PolySI、SMT_SI、Viper），SER 组（PolySER、SMT_SER）单列。按[比较条件](checking-and-analysis.md#checker)核对规格、输入、解析指纹和资源预算。仅将可比的接受与拒绝冲突记为判定分歧。超时、错误和不兼容单列。业务约束与版本图回答不同问题时也分开报告。

**验收**　对一个已知分歧样例，归档能还原各实现的输入、版本、参数、判定和反例，重复检查可定位差异。可用标明来源的模拟样例验收流程，真实运行中零分歧也如实报告。

<a id="p8"></a>
## P8 · 从一次异常观测得到可重采的小例子

先选一个能在 PostgreSQL 上受控触发的寄存器案例。沿用[覆盖实验](../guides/run-si-experiment.md#run-an-adaptive-coverage-campaign)找例，扩展[历史缩减](../guides/run-history-reduction.md#preserve-a-marked-cycle)。单个检查器拒绝时保留指定异常证据，P7 判定分歧则要求缩减后仍由同一组实现给出原方向的分歧。

**验收**　交付原始和缩减历史、事务映射、候选原因及其证据。对可构造的缩减例生成计划与交错约束，在干净数据库独立重采并记录命中次数和总尝试数。分别报告离线可重放、已重采复现、重采未命中和无法构造计划。至少一个真实案例走通重采复现。根因等价仍需人工确认。

<a id="p9"></a>
## P9 · 让实验结果可以交给别人复核

复用现有 CLI、Web 任务页和离线报告。先交付一份 P5 四库对照和一份 P8 缩减案例，统一实验标识、输入摘要、环境、预算、逐项结果和证据索引。归档排除凭据与机器私有路径。

**验收**　在干净环境按[交付指南](../guides/run-si-experiment.md#verify-replay-and-recapture)重建报告。三处的计划数、完成数、未完成原因和判定一致。能从差异行追到冻结历史和检查器证据，缺件或摘要不符时明确指出问题。数据库重采单独执行和记录。

<a id="milestones"></a>
## M1–M7 原有验收条件

M1 → M2 → M3 打通单次实验，M4 扩到批量，M5 验证可扩展性，M6 验证谓词。M7 的 KV 路径依赖 M2 和 M5，SQL 谓词还依赖 M6。各项实测范围见[验证记录](../validation.md#milestones)。

<a id="m1"></a>
### M1 · 保存并重载事务计划

以[寄存器样例](../../examples/plans/two-sessions.json)和[计划测试](../../src/test/java/TransactionPlanTest.java)核验确定性。固定生成器版本、参数、种子和历史序号，改变调度或扫描顺序仍应得到相同字节。重载后只有待执行操作，非法输入在连库前失败。

<a id="m2"></a>
### M2 · 执行并逐次归档

按[采集指南](../guides/capture-registers.md)在 H2 与 PostgreSQL 上核对 SQL、交错、重试和提交集合。只采集不产生判定。全失败、部分中止和写盘中断都要能追查。另测启用 trace 的开销。

<a id="m3"></a>
### M3 · 一份配置完成实测和 SI 对照

先用[已知正反例](../../benchmarks/experiments/si-comparison.yaml)核验三种 SI 实现及实际限额，再按[实测配置](../../benchmarks/experiments/si-captured.yaml)采集并冻结 PostgreSQL 历史。检查同一份输入，保留分歧和反例。

受控交错中，A 两次读之间 B 将 0 改为 1 并提交。核对 PostgreSQL 的 RR 读值 (0,0) 和 RC 读值 (0,1)，按 SI 分别预期接受和拒绝。交错未形成时记录未完成。自由并发预期未知，无需触发违例。

<a id="m4"></a>
### M4 · 参数扫描、续跑和分析

[扫描指南](../guides/run-si-experiment.md#preview-a-parameter-sweep)先预览成本，再试跑单点和多维组合。核验去重和续跑作业集合，防止隐式重采。按[统计口径](checking-and-analysis.md#metrics)离线重建表与图。失败点保留在分母中，全失败也要能出报告。

<a id="m5"></a>
### M5 · 验证扩展接口

- **M5.1–M5.2**　以 [PolySER](../development/how-to-implement-a-new-checker.md) 核算适配代码和核心算法各自的规模。串起 CLI、固定回归、实验和 Web 共用清单，验证旧配置兼容性及[第二组可比实现](../guides/run-si-experiment.md#compare-serializability-checkers)。检查错误、超时、不兼容、阶段和实际反例。
- **M5.3–M5.5**　[默认负载](../guides/transaction-plans.md#workload-defaults)覆盖寄存器、list-append 导入、blind-write、YCSB 点操作和 SmallBank。逐项验证默认实例及不兼容例。SmallBank 另对账业务金额与版本。

<a id="m6"></a>
### M6 · 让 SQL 谓词有可核验的判定

从范围双读扩到 Stock-Level、YCSB Scan、SmallBank Balance、RUBiS StoreBid、Twitter 时间线和[医生值班](../guides/doctor-duty.md)。每个[受控子集](workload-and-history.md#benchmark)要能说明原始语义、覆盖表和限制，区分正反例、追查行集差异、在观测不足时跳过。有第二个兼容产品后交叉验证。

仍缺完整 TPC-C、订单窗口并发变动、一般删除和任意多写者。医生值班限固定班次和两名写者。

<a id="m7"></a>
### M7 · 按实测扩展数据库

[医生值班实测](../validation.md#milestones)达到 C4 的数量与类别要求，其他负载需单独验证。逐产品记录日期、版本、部署、驱动、隔离映射、计划与历史、边界用例、故障恢复和清理结果。缺少环境时明确未验证范围。

## 复现口径与已知限制

按[交付指南](../guides/run-si-experiment.md#verify-replay-and-recapture)分别核对冻结输入重放和数据库重采。前者要求相同输入与判定，后者核对计划、约束、隔离和实际观测，自由并发可能产生不同历史。

- [覆盖实验](../guides/run-si-experiment.md#register-behaviour-coverage)只计入实测行为。最终中止的定向触发仍待解决。
- [多写者求解](../../scripts/experiments/version_order.py)限 16 笔事务。事务写入后的读取只支持读回本事务已写的键，尚不能继续读取其他事务提交的值。
- [反例比较](checking-and-analysis.md#witness)尚不能自动判定根因等价。在线检查、白盒加速和数据集发布另行评估。
