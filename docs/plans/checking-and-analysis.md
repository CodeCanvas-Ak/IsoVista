# 检查与分析

现在可直接运行[导入历史的 SI 对照](../guides/run-si-experiment.md)和 [PolySI 离线归约](../guides/run-history-reduction.md)。以下是接通[生成与采集](workload-and-history.md)时的设计，交付顺序见[实施路线图](11-roadmap.md)。

<a id="checker"></a>
## 选择检查器并解读结果

从[现有接口](../development/how-to-implement-a-new-checker.md)和 [ConfigParser](../../src/main/java/util/ConfigParser.java) 提取能力清单，供 CLI、回归、实验脚本和 Web 共用。声明配置名与旧别名、隔离规格、模型和操作、初始化和唯一写值要求、读来源与中止语义、反例格式、阶段与运行时依赖。同名冲突在启动前失败。

| 情形 | 处理 |
| --- | --- |
| 输入假设不满足 | 在排程前拒绝，或记录 `skipped` 和具体原因 |
| 完成判定 | `accept` 或 `reject`。能定位时区分内部一致性拒绝与求解拒绝，无法确认时保留诊断 |
| 工具未完成判定 | 分列 `timeout`、`oom`、`error`。保留日志、退出状态和资源证据 |
| 未知预期 | `expected: unknown` 是输入标签。取得判定算检查完成，单列实际结果，不计入预期符合率 |
| 同规格出现分歧 | 逐项比对文件哈希、解析指纹、来源映射、适配假设和实现版本。保存每个结果，禁止多数表决 |

沿用 `CheckerRunner` 的结果字段。每项检查关联采集或导入来源、实现、实际规格、耗时、阶段、反例引用和错误。只将规格、模型与假设兼容的实现放在同一对照组。数据库的执行隔离和 checker 的验证规格分别配置。

<a id="experiment"></a>
## 实验配置与作业身份

下面是**拟议 v2** 的小例子。现有运行器请用 [v1 配置](../../benchmarks/experiments/si-comparison.yaml)。保留 v1 归档兼容性，v2 的导入 `cases` 与生成 `benchmark` 二选一。

```yaml
schema_version: 2
name: si-captured
image: isovista:matrix
benchmark:
  id: rw-register
  seed: 42
  params:
    histories: 1
    sessions: 4
    txns_per_session: 20
    ops_per_txn: 4
    read_ratio: 0.5
    key_space: 100
    distribution: uniform
capture:
  db_type: POSTGRES-SAVE
  db_isolation: TRANSACTION_REPEATABLE_READ
  connection_ref: pg_test
  executions_per_plan: 1
expected: unknown
checkers: [PolySI, SMT_SI, Viper]
sweep:
  txns_per_session: [20, 40, 80]
repeats: 3
budget:
  cpus: 1
  memory_mib: 2048
  timeout_ms: 240000
```

`sweep` 覆盖默认参数，仅在实验层展开一次。校验未知键、互斥输入、空矩阵、重复组合和兼容性，预览作业数与预算。此例 3 个规模点、1 个种子，每份计划采集 1 次，共 3 份历史。每份历史由 3 个实现各检查 3 次，共 27 项。扩展到 [M4](11-roadmap.md#m4) 时使用两个种子，每计划采集两次。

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
- 同类反例可按规范化的依赖结构筛选候选，保留原始证据并人工确认。真实数据库复现需另用计划、同步点和多次采集记录复现率，不能由离线拒绝直接推断。
