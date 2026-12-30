# 检查与分析

<a id="checker"></a>
## 选择检查器并解读结果

从[共用清单](../../src/main/resources/isovista-checkers.json)选择配置。先核对验证规格、模型和[适配假设](../development/how-to-implement-a-new-checker.md)，再比较判定。数据库的执行隔离可以弱于检查规格，按更强规格拒绝不足以认定数据库有缺陷。

- [CheckerRunner](../../src/main/java/checker/result/CheckerRunner.java) 区分语义判定、未完成和不兼容。同一规格出现分歧时，保留全部结果，逐项比对原文件、解析指纹、读来源、初态和实现版本。多数票无法证明哪一方正确。
- [谓词投影](workload-and-history.md#benchmark)只能回答观测足以表达的问题。例如[时间线](../guides/predicates.md#twitter-timeline)中，只发帖的写者与首次关注列表读取之间可能缺依赖。[医生值班](../guides/doctor-duty.md)中，第三名医生能保住值班人数，前两笔事务仍可能无法串行化。分别报告业务约束和版本图判定。

<a id="experiment"></a>
## 实验配置与作业身份

| 任务 | 入口 | 需要区分的证据 |
| --- | --- | --- |
| 导入或采集 | [run.py](../../scripts/experiments/run.py)、[capture.py](../../scripts/experiments/capture.py) | v1 冻结已有 text，v2 冻结 PostgreSQL 采集及所用计划、调度和可选约束 |
| 比较 | [protocol.py](../../scripts/experiments/protocol.py)、[实验指南](../guides/run-si-experiment.md) | 同规格逐项使用同预算、只读输入和独立容器。轮换检查器顺序。`repeats` 重测已有历史，独立采集数由扫描的 `executions_per_plan` 控制 |
| 续跑或恢复 | [交付核验](../../scripts/experiments/verify_delivery.py)、[恢复指南](../guides/run-si-experiment.md#recover-an-interrupted-capture) | 保持原输入与环境。已写终态的超时或 OOM 也属于已测项。总清单前中断时先核对检查点，另建重放或重采归档 |

<a id="metrics"></a>
## 指标与离线分析

[analyze.py](../../scripts/experiments/analyze.py) 从归档重建报告。[分析测试](../../scripts/experiments/test_experiment.py)覆盖输入、预算与统计。解读时注意以下边界。

| 指标 | 口径 |
| --- | --- |
| 完成率 | 限额已核实、解析指纹无冲突且有判定的检查数 / 计划检查数。采集失败也占分母 |
| 已知预期符合率 | 符合预期的检查数 / 已完成且预期已知的检查数。`unknown` 只列实测，按判定分组 |
| 规模 | v2 采集取业务提交数。v1 导入按文件内去重的事务 ID 计数，只排除 -1，含显式初态 0。比较前先统一范围 |
| 时间和阶段 | 容器墙钟含启动、加载和归档。已知预期的曲线只用相符项。混合实验的阶段表另含未知预期的有效观测。阶段合计超出 checker 耗时的样本不堆叠，同名阶段仍需核对边界 |
| 资源 | `peak_cgroup_bytes` 是容器峰值，含子进程与计费缓存。它与 JVM 堆、进程 RSS 口径不同。缺失指标单独剔除，检查各列样本数 |

全为未知预期时，按实际判定先取逐历史中位数，再按规模、实现、判定、生成器和数据库隔离汇总。相同规模会合并不同种子和其他参数，不能据此归因于单个变量。

<a id="witness"></a>
## 从反例回到原始记录

[图接口](../../ROADMAP.md#14-fastapi-与-vue-契约)用于核对标记边及其推导，原始历史和日志仍是排查入口。[离线归约](../guides/run-history-reduction.md)默认允许换环，可[指定参考环](../guides/run-history-reduction.md#preserve-a-marked-cycle)。[环匹配](../guides/run-history-reduction.md#compare-marked-cycles)只能筛选候选，不能证明根因相同。估算复现率时单列独立重采，排除基线和离线重放。
