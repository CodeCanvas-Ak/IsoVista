# IsoVista 实施路线图

按依赖推进。M1 → M2 → M3 打通单次实验，M4 扩到批量，M5 验证可扩展性，M6 验证谓词。M7 的 KV 路径依赖 M2 和 M5，SQL 谓词还依赖 M6。以下是验收条件，已验证范围见[实测记录](../validation.md#milestones)，平台目标见 [C1–C6](README.md#criteria)。

<a id="m1"></a>
## M1 · 保存并重载事务计划

以[寄存器样例](../../examples/plans/two-sessions.json)和[计划测试](../../src/test/java/TransactionPlanTest.java)核验确定性。固定生成器版本、参数、种子和历史序号，改变调度或扫描顺序仍应得到相同字节。重载后只有待执行操作，非法输入在连库前失败。

<a id="m2"></a>
## M2 · 执行并逐次归档

按[采集指南](../guides/capture-registers.md)在 H2 与 PostgreSQL 上核对 SQL、交错、重试和提交集合。只采集不产生判定。全失败、部分中止和写盘中断都要能追查。另测启用 trace 的开销。

<a id="m3"></a>
## M3 · 一份配置完成实测和 SI 对照

先用[已知正反例](../../benchmarks/experiments/si-comparison.yaml)核验三种 SI 实现及实际限额，再按[实测配置](../../benchmarks/experiments/si-captured.yaml)采集并冻结 PostgreSQL 历史。检查同一份输入，保留分歧和反例。

受控交错中，A 两次读之间 B 将 0 改为 1 并提交。核对 PostgreSQL 的 RR 读值 (0,0) 和 RC 读值 (0,1)，按 SI 分别预期接受和拒绝。交错未形成时记录未完成。自由并发预期未知，无需触发违例。

<a id="m4"></a>
## M4 · 参数扫描、续跑和分析

[扫描指南](../guides/run-si-experiment.md#preview-a-parameter-sweep)先预览成本，再试跑单点和多维组合。核验去重和续跑作业集合，防止隐式重采。按[统计口径](checking-and-analysis.md#metrics)离线重建表与图。失败点保留在分母中，全失败也要能出报告。

<a id="m5"></a>
## M5 · 验证扩展接口

- **M5.1–M5.2**　以 [PolySER](../development/how-to-implement-a-new-checker.md) 核算适配代码和核心算法各自的规模。串起 CLI、固定回归、实验和 Web 共用清单，验证旧配置兼容性及[第二组可比实现](../guides/run-si-experiment.md#compare-serializability-checkers)。检查错误、超时、不兼容、阶段和实际反例。
- **M5.3–M5.5**　[默认负载](../guides/transaction-plans.md#workload-defaults)覆盖寄存器、list-append 导入、blind-write、YCSB 点操作和 SmallBank。逐项验证默认实例及不兼容例。SmallBank 另对账业务金额与版本。

<a id="m6"></a>
## M6 · 让 SQL 谓词有可核验的判定

从范围双读扩到 Stock-Level、YCSB Scan、SmallBank Balance、RUBiS StoreBid、Twitter 时间线和[医生值班](../guides/doctor-duty.md)。每个[受控子集](workload-and-history.md#benchmark)要能说明原始语义、覆盖表和限制，区分正反例、追查行集差异、在观测不足时跳过。有第二个兼容产品后交叉验证。

仍缺完整 TPC-C、订单窗口并发变动、一般删除和任意多写者。医生值班限固定班次和两名写者。

<a id="m7"></a>
## M7 · 按实测扩展数据库

[医生值班实测](../validation.md#milestones)达到 C4 的数量与类别要求，其他负载需单独验证。逐产品记录日期、版本、部署、驱动、隔离映射、计划与历史、边界用例、故障恢复和清理结果。缺少环境时明确未验证范围。

## 交付与后续

按[交付指南](../guides/run-si-experiment.md#verify-replay-and-recapture)分别核对冻结输入重放和数据库重采。前者要求相同输入与判定，后者核对计划、约束、隔离和实际观测，自由并发可能产生不同历史。

- [覆盖实验](../guides/run-si-experiment.md#register-behaviour-coverage)只计入实测行为。最终中止的定向触发仍待解决。
- [多写者求解](../../scripts/experiments/version_order.py)限 16 笔事务。事务写入后的读取只支持读回本事务已写的键，尚不能继续读取其他事务提交的值。
- [反例比较](checking-and-analysis.md#witness)尚不能自动判定根因等价。在线检查、白盒加速和数据集发布另行评估。
