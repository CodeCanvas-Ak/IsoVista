# 检查与分析

现在可直接运行[导入或采集历史的 SI 对照](../guides/run-si-experiment.md)和 [PolySI 离线归约](../guides/run-history-reduction.md)。本文说明[生成与采集](workload-and-history.md)后的检查假设和实验口径，交付顺序见[实施路线图](11-roadmap.md)。

<a id="checker"></a>
## 选择检查器并解读结果

CLI、固定回归、实验脚本和 Web（`GET /checkers`）共用 [Checker 清单](../../src/main/resources/isovista-checkers.json)。配置名、实现名、真实隔离规格、显示名、历史格式和反例格式分开登记。Java 检查重名与实现缺失，实验入口按真实规格分组，前端按目录格式自动校验历史兼容性。初始化、唯一写值、读来源、中止语义、阶段和运行时依赖仍需逐实现核对，见[接入指南](../development/how-to-implement-a-new-checker.md)。

| 情形 | 处理 |
| --- | --- |
| 输入假设不满足 | 在排程前拒绝，或记录 `skipped` 和具体原因 |
| 完成判定 | `accept` 或 `reject`。能定位时区分内部一致性拒绝与求解拒绝，无法确认时保留诊断 |
| 工具未完成判定 | 分列 `timeout`、`oom`、`error`。保留日志、退出状态和资源证据 |
| 未知预期 | `expected: unknown` 是输入标签。取得判定算检查完成，单列实际结果，不计入预期符合率 |
| 同规格出现分歧 | 逐项比对文件哈希、解析指纹、来源映射、适配假设和实现版本。保存每个结果，禁止多数表决 |

[范围查询](../guides/range-insert.md)走独立的 `range` 输入和 `CheckerRunner.runRange`，仅在兼容子集内对照 RangeSnapshot 和 Viper，不进入寄存器同预算矩阵。[Stock-Level](../guides/stock-level.md) 的 StockSnapshot 对照初始表，PolySI 仅在去重商品集合不变、读值和版本来源明确且聚合正确时检查版本投影。[YCSB Scan](../guides/ycsb-scan.md) 对照初始有序窗口，PolySI 仅在两次读都能映射到允许的窗口版本时核对依赖。[SmallBank Balance](../guides/smallbank-balance.md) 区分单次余额查询跨表混读和双客户重复查询，PolySI 仅接收可追溯的账户版本。[RUBiS](../guides/rubis-bid.md)按拍品分别映射摘要与记录列表的版本。同价时领先者不变，笔数和明细仍会变化。

[Twitter 时间线](../guides/twitter-timeline.md)由 TimelineSnapshot 按实际交错核对关注集合和完整帖子。PolySI 分别映射关注集合与每位作者的帖子版本。分步查询只读一次关注集合，第二条 SQL 复用参数。若写者只发帖而读者看见了新帖，版本图缺少第一次读与写者之间的依赖，PolySI 跳过。

[医生值班](../guides/doctor-duty.md)固定班次与名单，两个事务各自有条件地更新一名不同的医生。仅将已提交事务投影到医生状态版本，分别运行 PolySI 与 PolySER。脚本枚举提交事务的串行顺序，独立核对两次计数对应的完整名单。CockroachDB 的 v2 历史先核对每次尝试，再取最终提交尝试的计数名单。因死锁中止的事务不进入版本图，锁等待超时保留不完整标记。是否仍有人值班单列，第三名医生能保住值班人数，不能消除前两者互读旧版本形成的环。

沿用 `CheckerRunner` 的结果字段。每项检查关联采集或导入来源、实现、实际规格、耗时、阶段、反例引用和错误。只将规格、模型与假设兼容的实现放在同一对照组。数据库的执行隔离和 checker 的验证规格分别配置。

<a id="experiment"></a>
## 实验配置与作业身份

现有运行器支持 [v1 导入历史](../../benchmarks/experiments/si-comparison.yaml)和 [v2 固定计划采集](../../benchmarks/experiments/si-captured.yaml)（以及对应的 [SER 采集](../../benchmarks/experiments/ser-captured.yaml)与[SER 扫描](../../benchmarks/experiments/ser-sweep.yaml)）。v2 使用 `capture` 引用本地连接，`cases` 逐项指定计划、数据库隔离（RC、RR 或 SERIALIZABLE）、预期和可选调度（repeat-read 或 write-skew）。v1 和 v2 均支持三种 SI 或[两种 SER 实现](../../benchmarks/experiments/ser-comparison.yaml)，混合规格的实验在排程前拒绝。

[扫描入口](../../scripts/experiments/sweep.py)先预览参数组合、作业数和串行超时预算。指定输出后调用 Java 保存每个参数组合的计划，再展开成 v2 固定计划配置。[小规模样例](../../benchmarks/experiments/si-sweep.yaml)使用 3 个规模、2 个种子、每份计划 2 次采集，每份历史由 3 个实现各检查 3 次，共 108 项。当前仅支持每个参数组合生成一份寄存器计划，自由并发预期为 `unknown`。参数和命令见[扫描指南](../guides/run-si-experiment.md#preview-a-parameter-sweep)。

- **生成与采集。** 新种子生成新计划。`executions_per_plan` 指独立数据库执行次数。联网采集只解析本地连接引用，归档脱敏配置。导入模式直接冻结已有文件。
- **检查。** `repeats` 仅重复检查。每个作业绑定输入身份、实现、规格与重复编号。检查容器禁网，按只读快照逐项执行，单机串行，轮换实现顺序，每项使用独立 JVM 和工作目录。
- **归档。** 在 `result/<experiment-id>/` 下由 `manifest.json` 关联 `plans/`、`captures/`、`inputs/` 与 `runs/<job-id>/`。每项保留 `measurement.json`、日志、限额证据和已有的 Java 归档。分步原子发布完成标记。保留采集失败、未调度及缺失项，防止遗漏整组失败。
- **续跑。** 核验配置、运行器、镜像 ID、环境、预算、计划、采集身份和输入哈希。复用已完成项，包括有终态的超时或 OOM。隔离中断目录后从冻结输入继续。采集中断需另建采集 ID。字节损坏或条件变化时停止原地续跑。
- **退出。** 即使执行不完整、实际限额未核实或已知对照不符，也要产出报告并返回非零。区分工具故障和有判定的未知预期。

<a id="metrics"></a>
## 指标与离线分析

[运行器](../../scripts/experiments/run.py)记录环境、输入和原始测量。[分析器](../../scripts/experiments/analyze.py)只读归档，在 `analysis/` 重建明细、汇总 CSV、SVG 和 Markdown，记录统计口径及排除原因。

| 指标 | 计算和呈现 |
| --- | --- |
| 完成率 | 有有效判定的项数 / 计划检查数。并列未完成、缺失、跳过及预算未核实项 |
| 已知预期符合率 | 与预期一致的项数 / 有有效判定的已知预期项数。另列已知项总数、未完成数和分歧，分母为零时留空 |
| 输入规模 | 以实际提交的业务事务数为数值横轴，另列请求规模、操作、键及可得的图规模。无实测规模的失败点留在计划矩阵中 |
| 时间 | 分开报告含启动、加载和归档的 wall time、checker 耗时及各阶段毫秒数。超时只给耗时下界，OOM 和错误单列 |
| 阶段 | 保存原名和映射，构建、编码、剪枝、求解等只有定义相同才可比较。重叠阶段不直接堆叠 |
| 资源 | 记录实际 cgroup CPU、内存和 swap 限额，区分容器峰值、进程 RSS 和 JVM 上限。标注采样频率及缺失值，未知写 `null` |

只汇总预算已核实、输入一致、有效且符合已知预期的测量。未知预期的有效测量单列并按判定分组。先汇总同一历史的重复测量，再比较不同采集和种子的分布。报告样本数、中位数和离散程度。输出运行时序、阶段堆叠、逐历史散点与结果表，避免跨规格或不同预算排名。

<a id="witness"></a>
## 从反例回到原始记录

- 复用[图接口与原始下载](../../ROADMAP.md#14-fastapi-与-vue-契约)。由后端解析图，前端按稳定的节点与边 ID 展示环、推导和相关事务。缺少标记、仅 SVG 或解析失败时展示可用证据与原因。时间线和谓词差异只引用实际观测。
- [离线归约](../guides/run-history-reduction.md)保留初态与读来源，使用受限次数的确定性删减。候选必须满足目标判定，最终独立复核 checker 标记的有向环。允许具体边和事务变化。保留原始样本、映射、调用记录和最终证据。
- [候选比较](../guides/run-history-reduction.md#compare-marked-cycles)按规范化的标记环分组，保留原始证据供人工确认。重采比较单列拒绝率和同一候选的匹配次数，排除基线及离线重放。
