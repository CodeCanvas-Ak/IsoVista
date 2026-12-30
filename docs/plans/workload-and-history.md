# 负载与历史

计划描述待执行操作，trace 记录每次尝试，历史只保留对应模型可检查的观测。复现实验时先决定要[重放冻结历史还是重新采集](../guides/run-si-experiment.md#verify-replay-and-recapture)。

<a id="plan"></a>
## 生成与重载

| 需要改变的行为 | 复用入口 | 设计边界 |
| --- | --- | --- |
| 计划参数、采样 | [PlanSpec](../../src/main/java/generator/general/PlanSpec.java)、[GeneralGenerator](../../src/main/java/generator/general/GeneralGenerator.java) | 默认保留旧采样字节。`split` 在会话和用途分流时额外混合种子，跨版本同种子不保证同计划 |
| 保存、加载、复制 | [TransactionPlan](../../src/main/java/generator/general/TransactionPlan.java)、[计划测试](../../src/test/java/TransactionPlanTest.java) | 每次从计划创建待执行事务。[text 加载器](../../src/main/java/history/loader/TextHistoryLoader.java)会把普通事务标记为已提交，JDBC 会跳过它们 |
| 参数矩阵 | [sweep.py](../../scripts/experiments/sweep.py)、[扫描测试](../../scripts/experiments/test_sweep.py) | 每组参数生成一份寄存器计划。区分种子数、独立采集数和检查重复数 |
| 条件与调度 | [定向计划](../guides/transaction-plans.md#directed-register-plans)、[Schedule](../../src/main/java/collector/Schedule.java) | 寄存器计划的 `waits` 保持为空，跨会话同步另存。谓词计划自带交错 |

<a id="capture"></a>
## 执行与采集

[DBClient](../../src/main/java/collector/DBClient.java) 记录操作、回滚与提交边界，[Capture](../../src/main/java/collector/Capture.java) 写入寄存器 trace 和归档。[采集测试](../../src/test/java/collector/CaptureTest.java)覆盖等待解除、重试、提交确认丢失和发布中断。

- 排查时按采集、事务、尝试及操作序号还原现场。请求时间只能界定客户端所见区间。仅有提交请求时，先查原库状态，再决定能否重采。
- 比较数据库前核对真实隔离、初态、数据类型和重试策略。即使使用同一产品，预加载与空表 upsert 也应分组。扩展见[数据库接入指南](../development/how-to-check-a-new-database.md)。

<a id="projection"></a>
## 从执行记录导出检查历史

寄存器采集只投影确认提交的事务，初态为事务 0。保留中止和失败证据。读来源缺失时，先区分采集不全、模型无法表达和真实异常，避免凭空配对。重编号或归约应能追溯原操作。

[Main](../../src/main/java/Main.java) 导入时的 `history_source_sha256` 对应原文件。`history_sha256` 在 text 导入时取[解析指纹](../../src/main/java/util/HistoryFingerprint.java)，在 Elle 和谓词导入时取文件摘要。寄存器采集记录的是导出 `history.txt` 的摘要。

<a id="benchmark"></a>
## 基准、模型与谓词

[默认负载](../../benchmarks/workloads/)描述范围和不兼容例，[固定回归](../../benchmarks/regression/)给出预期。扩展时说明原版、子集或近似的差异。例如 [SmallBank](../guides/transaction-plans.md#smallbank-transactions) 投影账户版本，金额另由 [SmallBankLedger](../../src/main/java/collector/SmallBankLedger.java) 对账。读写比例相似不足以证明业务语义等价。

[PredicateType](../../src/main/java/workload/PredicateType.java) 绑定类型、采集和检查。按[谓词验收条件](11-roadmap.md#m6)保留能重建查询的初态、参数、行集、顺序、版本和写入证据。空集合与未观测要分开，过滤掉的行不能仅靠返回值推断。
