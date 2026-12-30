# IsoVista 实施路线图

> [代码地图](../../ROADMAP.md)给出当前入口，[验证记录](../validation.md#milestones)列出 M1–M7 实测环境与限制。本页维护阶段依赖、验收条件和剩余工作。

| 交付节点 | 用户能完成的操作 | 顺序 |
| --- | --- | --- |
| 首个完整流程 | 保存计划，实测数据库，用三种 SI 实现检查同一份历史 | [M1](#m1) → [M2](#m2) → [M3](#m3) |
| 批量实验 | 预览规模和成本，续跑中断实验，离线重建报告 | [M4](#m4) |
| 平台扩展 | 按模板接入工具和负载，验证谓词和多库覆盖 | [M5](#m5) → [M6](#m6) → [M7](#m7)。KV 扩库可在 M5 后开始 |

<a id="m1"></a>
## M1 · 保存并重载事务计划

[使用指南](../guides/transaction-plans.md)和[双会话样例](../../examples/plans/two-sessions.json)覆盖 v1 自由并发计划。等待事件保留空字段，执行同步点与逐次采集归 M2。

**通过条件**　固定版本、参数、种子和历史序号，在不同调度和扫描顺序下计划字节及 SHA-256 一致。换种子能改变有充分随机选择的样例。每键业务写值唯一且非零。重载后会话、事务、操作及顺序一致，无已提交事务或伪造的读值。非法输入在连库前失败。

<a id="m2"></a>
## M2 · 执行并逐次归档

[采集指南](../guides/capture-registers.md)给出独立运行方式和同步点样例。已在 H2 与 PostgreSQL 的 `POSTGRES-SAVE` 策略验证。

**通过条件**　非空计划确实发出 SQL，计划事务数与终态数对账，提交读全部有返回值，重试不混入旧值。同步点覆盖正常交错和对方未提交。只采集不会产生通过判定。全通过、多历史、部分中止、全部失败和写盘中断均可追查。成功归档可还原会话内顺序、提交集合和读写内容。报告开启记录的额外开销。

<a id="m3"></a>
## M3 · 一份配置完成实测和 SI 对照

[实测配置](../../benchmarks/experiments/si-captured.yaml)和[最小能力清单](../../scripts/experiments/protocol.py)已接入[实验脚本](../../scripts/experiments/)。联网采集后冻结输入，在隔离容器内按[检查协议](checking-and-analysis.md#checker)运行 PolySI、SMT_SI、Viper。沿用单机串行、轮换顺序、独立 JVM、1 CPU、2 GiB、零 swap、240 秒和 3 次测量。

| 对照 | 验收证据 |
| --- | --- |
| 已知正反例 | [原有配置](../../benchmarks/experiments/si-comparison.yaml)的 2 份历史 × 3 个实现 × 3 次，共 18 项符合预期且实际限额已核实 |
| 受控交错 | PostgreSQL 16 上 A 普通 SELECT 读 x，B 将 x 从 0 改为 1 并提交，A 在原事务再次读 x。按[隔离语义](https://www.postgresql.org/docs/16/transaction-iso.html)，RR 预期 (0,0)，RC 预期 (0,1)。核实真实交错和读值后，按 SI 分别预期 `accept`、`reject`。交错未形成时记录未完成 |
| 自由并发 | 预期未知，展示实际判定、分歧和未完成项。随机 RC 无需触发违例。RC 允许的行为违反 SI 也不足以认定数据库缺陷 |

**通过条件**　RR 和 RC 分别采集，每组复用同一历史。核验输入字节、解析指纹、实际 checker 和限额。逐项保留分歧与反例，可将符合条件的样本交给[离线归约](../guides/run-history-reduction.md)。断开数据库可复查输入，停用 Docker 可重建报告。

<a id="m4"></a>
## M4 · 参数扫描、续跑和分析

用[扫描配置](../../benchmarks/experiments/si-sweep.yaml)预览[实验矩阵](checking-and-analysis.md#experiment)，跑一个点估算开销，再做受控扩量。3 个规模 × 2 个种子 × 每计划 2 次采集得到 12 份历史，每份由 3 个实现各测 3 次，共 108 项。串行检查的超时预算合计 7 小时 12 分钟，另计采集和编排。再用两维小扫描验证组合与去重。

**通过条件**　续跑与一次完成的作业身份集合相同，无静默重采。按[统计口径](checking-and-analysis.md#metrics)给出数值横轴、耗时、内存、阶段、时序、散点和完成率。失败点仍可见，全部失败也能出报告。离线重建的表与图数据一致。

<a id="m5"></a>
## M5 · 验证扩展接口

| 子任务 | 交付和验收 |
| --- | --- |
| M5.1 配置与兼容性 | [清单](../../src/main/resources/isovista-checkers.json)登记配置名、实现、规格、输入格式和反例格式。CLI、固定回归及实验协议共用，混合规格不能排进同一实验。Vue 仍单独登记选项 |
| M5.2 Checker 接入 | 用 [PolySER](../../src/main/java/checker/PolySI/PolySER.java) 作为可编译适配器样例，复用已有 SERVerifier。[SER 对照](../guides/run-si-experiment.md#compare-serializability-checkers)和 CLI 状态已实测。共用校验流程见[接入指南](../development/how-to-implement-a-new-checker.md) |
| M5.3 基础负载 | [三种默认实例](../../benchmarks/workloads/)已实跑。list-append 只导入，两个寄存器实例由 H2 执行。分别验证不兼容输入 |
| M5.4 YCSB 子集 | [固定计划](../../benchmarks/workloads/ycsb/)每笔读或更新一个预装记录。H2、PostgreSQL 采集和不兼容例已验证 |
| M5.5 SmallBank | [五类事务](../guides/workload-defaults.md#smallbank-transactions)按账户 ID 执行，余额与版本分列。H2 和 PostgreSQL 均实测 8 笔提交、1 笔回滚并核对最终余额。SQL 余额谓词见 [M6](#m6) |

- **Checker**　共用能力清单，兼容旧配置别名，冲突显式失败。以可编译模板新增一个适配器，核算全部接入代码 ≤200 行，另列核心算法。用打包 CLI 验证正反例、反例输出、阶段、超时、错误及不兼容输入。逐项比对原有 6 个实现的固定回归，再验证现有 SI 三方以外的一对兼容实现能一键比较。
- **负载**　按[基准定义](workload-and-history.md#benchmark)先登记 rw-register 和独立的 list-append，再接 blind-write、YCSB 子集和 SmallBank。每项提供可运行默认例和拒绝不兼容组合的例子。

<a id="m6"></a>
## M6 · 让 SQL 谓词有可核验的判定

[七种谓词](../../ROADMAP.md#13-java-主流程)包括范围双读、Stock-Level、YCSB Scan、SmallBank Balance、RUBiS StoreBid、Twitter 时间线和医生值班。逐项实测结果见[验证记录](../validation.md#milestones)。

**剩余范围**　当前文献用例仅覆盖固定班次和两名写者。未覆盖完整 TPC-C、订单窗口并发变动、一般删除和任意多写者。

**通过条件**　至少一条真实链路能区分受控正反例、回看行集差异，观测不足时明确跳过。随后按原始语义逐项补 TPC-C、YCSB、SmallBank、RUBiS、Twitter 和文献用例。分别列明来源、覆盖表、默认实例和回归预期，具备第二个兼容产品后交叉验证。

<a id="m7"></a>
## M7 · 按实测扩展数据库

[医生值班](../guides/doctor-duty.md)已实测 [12 种独立产品](../validation.md#milestones)，含云 NewSQL 和 NoSQL，达到 [C4](README.md#criteria) 的数量与类别要求。每种产品的隔离映射、并发交错、故障与恢复范围独立核对。新增负载需要单独验证。

KV 依赖 M2 和 M5，SQL 另需 M6。

**通过条件**　每个产品记录实测日期、版本、部署、驱动、隔离映射、模型、计划与历史、边界用例、故障恢复和清理结果。环境不足标记未验证及原因。达到 [C4](README.md#criteria) 的去重数量和类别要求后才算完成。

## 交付与后续

按[验证入口](../../ROADMAP.md#22-环境与常用命令)选择相关检查。交付时用干净环境分别验证从归档重建、从计划重新采集。前者核对相同输入和判定，后者核对计划与记录完整性。新增的实测范围和未验证依赖写入[验证记录](../validation.md)，使用与限制同步到代码地图。

已支持[反例候选分组和重采比较](../guides/run-history-reduction.md#compare-marked-cycles)，以及[寄存器行为覆盖和读值定位](../guides/run-si-experiment.md#register-behaviour-coverage)。现阶段仅比较可解析的标记环，未自动判定根因等价。已可[从 Java 生成的候选池按缺口选计划并回验](../guides/run-si-experiment.md#select-new-plans-for-coverage-gaps)。[自适应采集](../guides/run-si-experiment.md#run-an-adaptive-coverage-campaign)按实测缺口选择受控调度或切换 Java 生成参数，支持有上限的多轮回验。跨会话交错、重试与中止仍需实测。[定向合成与串行对照](../guides/run-si-experiment.md#synthesize-register-plans-and-compare-schedules)支持 2 至 64 个会话的寄存器目标组合、自适应补缺、写偏斜逐边对照和冻结历史的跨规格复核。[依赖图合成](../guides/run-si-experiment.md#compile-a-dependency-graph)已支持每会话一笔事务、每键一个写者的 RW/WR 图，能求解 RC、RR 调度和最少读值变化的串行对照。[多写者求解](../guides/run-si-experiment.md#solve-version-and-session-orders)已联合处理会话内多事务、按键 WW 偏序和读来源，验证实际提交顺序并独立枚举历史解释。[非等长会话和重复写](../guides/run-si-experiment.md#variable-sessions-and-repeated-writes)支持事务本地读回，较大的版本空间按共同写者搜索。当前最多 16 笔事务，写入后仅允许读自己刚写过的键。写后跨事务读取和最终中止触发策略尚未实现。在线检查、白盒加速和数据集发布另行评估。
