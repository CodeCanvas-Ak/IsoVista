# IsoVista 实施路线图

> 2026-12-22 · [M1 事务计划](../guides/transaction-plans.md)已接入 CLI，实测范围见[代码地图](../../ROADMAP.md#23-已记录验证状态)。M2 至 M4 已在 PostgreSQL 16 实测。M5 的两种新负载已在 H2 和 PostgreSQL 实测，M6 已验证单表范围双读、TPC-C Stock-Level、YCSB Scan、SmallBank Balance、RUBiS StoreBid、Twitter 时间线子集及一个文献用例，M7 已用医生值班复核四种关系库、CockroachDB、TiDB、YugabyteDB、OceanBase、MongoDB、Dgraph、云端 DB9 和 YDB。

**[M7](#m7) 已达到 C4 数量和类别要求。** 当前实测 12 种独立产品，包含云 NewSQL 和 NoSQL。M5 已接入第二种 SER 实现和[五种可运行默认实例](../guides/workload-defaults.md)。

| 交付节点 | 用户能完成的操作 | 顺序 |
| --- | --- | --- |
| 首个完整流程 | 保存计划，实测数据库，用三种 SI 实现检查同一份历史 | [M1](#m1) → [M2](#m2) → [M3](#m3) |
| 批量实验 | 预览规模和成本，续跑中断实验，离线重建报告 | [M4](#m4) |
| 平台扩展 | 按模板接入工具和负载，验证谓词和多库覆盖 | [M5](#m5) → [M6](#m6) → [M7](#m7)。KV 扩库可在 M5 后开始 |

<a id="m1"></a>
## M1 · 保存并重载事务计划

[使用指南](../guides/transaction-plans.md)和[双会话样例](../../examples/plans/two-sessions.json)覆盖 v1 自由并发计划。等待事件保留空字段，执行同步点与逐次采集归 M2。

1. 用双会话小样固定[计划格式](workload-and-history.md#plan)、字节和哈希。先打通生成、只读加载、构造待执行事务，给受控交错预留同步点。
2. 改造 [GeneralGenerator](../../src/main/java/generator/general/GeneralGenerator.java) 的随机来源和写值分配，对 uniform、zipf、hotspot 逐项验证。保留旧配置，缺省种子时记录实际值。
3. [CLI](../../src/main/java/Main.java) 接入保存与加载，覆盖多历史和单维扫描。重载不依赖生成器或数据库。

**通过条件**　固定版本、参数、种子和历史序号，在不同调度和扫描顺序下计划字节及 SHA-256 一致。换种子能改变有充分随机选择的样例。每键业务写值唯一且非零。重载后会话、事务、操作及顺序一致，无已提交事务或伪造的读值。非法输入在连库前失败。

<a id="m2"></a>
## M2 · 执行并逐次归档

[采集指南](../guides/capture-registers.md)给出独立运行方式和同步点样例。已在 H2 与 PostgreSQL 的 `POSTGRES-SAVE` 策略验证。

先用 H2 验证初值读、写后读和失败路径，再用 PostgreSQL 的 `POSTGRES-SAVE` 实测。沿用现有 JDBC 和 [RunRecord](../../src/main/java/util/RunRecord.java)，按[采集约定](workload-and-history.md#capture)记录每次尝试，在检查前逐份保存历史。增加只采集入口，保留原有采集后检查流程。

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
| M5.1 配置与兼容性 | [清单](../../src/main/resources/isovista-checkers.json)覆盖原 9 个配置和新增的 PolySER。CLI、固定回归及实验协议共用，混合规格不能排进同一实验。Vue 仍单独登记选项 |
| M5.2 Checker 接入 | 用 [PolySER](../../src/main/java/checker/PolySI/PolySER.java) 作为可编译适配器样例，复用已有 SERVerifier。[SER 对照](../guides/run-si-experiment.md#compare-serializability-checkers)和 CLI 状态已实测。代码量见[接入指南](../development/how-to-implement-a-new-checker.md) |
| M5.3 基础负载 | [三种默认实例](../../benchmarks/workloads/)已实跑。list-append 只导入，两个寄存器实例由 H2 执行。分别验证不兼容输入 |
| M5.4 YCSB 子集 | [固定计划](../../benchmarks/workloads/ycsb/)每笔读或更新一个预装记录。H2、PostgreSQL 采集和不兼容例已验证 |
| M5.5 SmallBank | [五类事务](../guides/workload-defaults.md#smallbank-transactions)按账户 ID 执行，余额与版本分列。H2 和 PostgreSQL 均实测 8 笔提交、1 笔回滚并核对最终余额。未覆盖 SQL 谓词 |

- **Checker**　共用能力清单，兼容旧配置别名，冲突显式失败。以可编译模板新增一个适配器，核算全部接入代码 ≤200 行，另列核心算法。用打包 CLI 验证正反例、反例输出、阶段、超时、错误及不兼容输入。逐项比对原有 6 个实现的固定回归，再验证现有 SI 三方以外的一对兼容实现能一键比较。
- **负载**　按[基准定义](workload-and-history.md#benchmark)先登记 rw-register 和独立的 list-append，再接 blind-write、YCSB 子集和 SmallBank。每项提供可运行默认例和拒绝不兼容组合的例子。

<a id="m6"></a>
## M6 · 让 SQL 谓词有可核验的判定

[范围实验](../guides/range-insert.md)已接通单表闭区间双读，B 在两次读之间插入新键并提交。PostgreSQL 16 的区间内外 × RC、RR 四格已实跑，RangeSnapshot 和 Viper 复查相同历史。Viper 原生插入编码漏判固定幻读，对已确认的新键用成功写表达。两次同漏初始行时，RangeSnapshot 拒绝，Viper 显式跳过。

[TPC-C Stock-Level 子集](../guides/stock-level.md)已在 H2 和 PostgreSQL 实测。固定地区和订单明细，读取最近 20 个订单的去重商品，按本仓库存和阈值计数。受控更新使数量同为 2、商品身份变化。StockSnapshot 核对完整行集，PolySI 在可转换时检查库存版本依赖。重复读用于 SI 对照，不据此评价 TPC-C 合规性。

[YCSB Scan 子集](../guides/ycsb-scan.md)按字符串主键从起点升序取前 N 条。H2 和 PostgreSQL 实测窗口内插入、插在起点、满窗之后、起点之前和未满窗增长。ScanSnapshot 核对完整有序行，PolySI 检查受限窗口版本投影。

[SmallBank Balance 子集](../guides/smallbank-balance.md)按姓名读储蓄和支票，中间由 Amalgamate 转走全部资金。RR 下 H2 2.2.222 返回混合版本，PostgreSQL 16.16 保留初始余额。另用双客户联合查询验证总额相等时的明细变化，按实测版本记录结果。

[RUBiS StoreBid 子集](../guides/rubis-bid.md)用同一笔出价对比分表读和重复联合读。H2 和 PostgreSQL 在 RR 下的分表结果不同。加价、同价、低价、首次出价和其他拍品对照均已实测，核对最高价、领先者、笔数和明细。

[Twitter 时间线子集](../guides/twitter-timeline.md)以 BenchBase 的先读关注列表、再查帖子为基础，对照重复联合读。用一次受控事务取消关注并发帖，能识别提交前后时间线都没有的帖子。另有新增关注、无帖作者、单独发帖、未关注作者和复用旧参数对照。

[医生值班写偏斜](../guides/doctor-duty.md)复现 Cahill 等人 SIGMOD 2008 Example 1 和图 1 的条件更新与去重计数。两个事务各改一行，同时检查在岗人数，交给 PolySI 和 PolySER 分别判定。H2 2.2.222 与 PostgreSQL 16.16 各跑 11 组，SERIALIZABLE 下前者两笔均提交，后者在第二笔提交时返回 40001。三人对照展示了业务约束满足时仍可能无法串行解释。

**剩余范围**　当前文献用例仅覆盖固定班次和两名写者。未覆盖完整 TPC-C、订单窗口并发变动、一般删除和任意多写者。

**通过条件**　至少一条真实链路能区分受控正反例、回看行集差异，观测不足时明确跳过。随后按原始语义逐项补 TPC-C、YCSB、SmallBank、RUBiS、Twitter 和文献用例。分别列明来源、覆盖表、默认实例和回归预期，具备第二个兼容产品后交叉验证。

<a id="m7"></a>
## M7 · 按实测扩展数据库

[医生值班四库对照](../guides/doctor-duty.md)已覆盖 H2、PostgreSQL、MySQL、MariaDB。每库 11 组，核对计划摘要、实际隔离、计数、事务终态和最终名单。InnoDB 的 SERIALIZABLE 用并发计数记录死锁，另验证锁等待超时、清理和同实例恢复。新增两库仅开放该 SQL 谓词，其他工作负载仍需逐一验证。

[CockroachDB 三节点](../guides/doctor-duty.md#cockroachdb)已验证五份医生值班计划的 SERIALIZABLE 采集。保留 40001 中止及重试的各次读值，排除失败尝试后复核提交历史。依靠优先级控制并发冲突，不能据此推断默认优先级下的中止比例。实际提交结果不明及节点失效恢复未验证。

[TiDB](../guides/doctor-duty.md#tidb) 已验证两种事务模式的 RR 值班采集。五组异行写入在两种模式下历史一致。同一行的独立对照分别复现乐观提交冲突与悲观锁等待超时，并核对故障后的写入和清理。

[YugabyteDB](../guides/doctor-duty.md#yugabytedb) 单节点 YSQL 已验证 RC 与 RR 的值班采集、RC 回退拒绝、40001 重读和同键写冲突后的恢复。多节点故障未验证。

[OceanBase CE](../guides/doctor-duty.md#oceanbase) 单节点 MySQL 用户租户已对照 RC、RR 和 SERIALIZABLE，区分同键写入冲突和不同医生的写偏斜。多节点故障未验证。

[MongoDB](../guides/doctor-duty.md#mongodb) 已实测同机三节点副本集的快照事务、同文档冲突重试、提交前主节点切换及恢复。原生脚本采集五组值班计划，Java 离线检查实际历史。分片和跨主机故障未验证。

[Dgraph](../guides/doctor-duty.md#dgraph) 已验证五份值班计划、同一 UID 同一谓词上的提交冲突、整笔重试和单个跟随副本停机恢复。另以同机两组三副本验证主副本失效后跨组提交，以及服务端已提交、客户端连接被切断时的未知结果和独立读回。保留 DQL 请求、响应、拓扑和事务时间戳供离线复查。

[DB9](../guides/doctor-duty.md#db9) 在隔离的云端实例上实测 RC 与 RR，按实际隔离分别运行五份计划。请求 SERIALIZABLE 时出现降级警告，回读 RR。独立控制确认旧快照上的同键更新在提交时返回 40001，重试会重新读值。已验证清理与离线复查。

[YDB](../guides/doctor-duty.md#ydb) 以原生 Query Service 实测 SerializableReadWrite。五份计划中三份在 B 首次提交时中止，重做更新和读取后均有人值班。另验证同键冲突、快照写入被拒、清理和离线复查。

KV 依赖 M2 和 M5，SQL 另需 M6。

**通过条件**　每个产品记录实测日期、版本、部署、驱动、隔离映射、模型、计划与历史、边界用例、故障恢复和清理结果。环境不足标记未验证及原因。达到 [C4](README.md#criteria) 的去重数量和类别要求后才算完成。

## 交付与后续

按[验证入口](../../ROADMAP.md#22-环境与常用命令)选择相关检查。交付时用干净环境分别验证从归档重建、从计划重新采集。前者核对相同输入和判定，后者核对计划与记录完整性。把实测结果和仍未验证的依赖写回代码地图。

具备稳定判定与可控重放后再做[反例去重和数据库复现](checking-and-analysis.md#witness)。有覆盖率基线后评估定向合成、自适应生成。在线检查、白盒加速和数据集发布另行评估。
