# IsoVista 平台目标

下一步先做 [R · 第二轮架构收口](11-roadmap.md#r)（R0–R2 必须在 P5.1 之前），再进入 [P5.1 · SmallBank 四库对账](11-roadmap.md#p51)。各阶段的依赖和验收条件见[实施路线图](11-roadmap.md)。

[负载与历史](workload-and-history.md)说明观测如何成为输入，[检查与分析](checking-and-analysis.md)说明哪些结果可比。查当前实现用[代码地图](../../ROADMAP.md)，查实测条件用[验证记录](../validation.md)。

<a id="criteria"></a>
## 平台目标与缺口

| 目标 | 验收标准 | 范围和限制 |
| --- | --- | --- |
| C1 工具接入 | 可编译模板，新增适配代码 ≤200 行，贯通判定、反例和性能 | [接入指南](../development/how-to-implement-a-new-checker.md)含复用现有求解器的 PolySER 和测试内的外部工具样例。新工具的格式、运行依赖和隔离方式仍需分别验证 |
| C2 公平比较 | 兼容实现可在同机、同历史、同预算下一键比较 | [寄存器对照](checking-and-analysis.md#experiment)按 SI、SER 分组，未推广到任意模型 |
| C3 基准覆盖 | KV 与 SQL 谓词逐项说明来源和覆盖面 | [默认负载](../guides/transaction-plans.md#workload-defaults)和[受控谓词](11-roadmap.md#m6)覆盖多个子集，完整 TPC-C 未验证 |
| C4 数据库覆盖 | 至少 12 种独立产品，含云 NewSQL 和 NoSQL | [医生值班](11-roadmap.md#m7)达到数量与类别要求。同产品的不同策略和事务模式只计一次，导入样本不计 |
| C5 自动化 | 一份配置驱动生成、采集、扫描、检查、续跑和复现 | [寄存器扫描](11-roadmap.md#m4)贯通主流程。采集前后中断需分情况[恢复](../guides/run-si-experiment.md#recover-an-interrupted-capture) |
| C6 自动分析 | 从原始记录重建时序、阶段、散点、完成率和预期符合率 | [统计口径](checking-and-analysis.md#metrics)随预期类型区分，跨实现阶段语义仍需人工核对 |

此处 C4 是平台目标编号，与 [C4 检查器](../../src/main/java/checker/C4/C4.java)无关。

## 设计来源

[上游 12 份设计](https://github.com/hengxin/IsoVista/tree/0f571958ffc174aea967af3e298aec4ad803a8dd/ai/plan)在 `36e8e08` 迁入本目录。合并前的单篇可用 `git show 001b10c:docs/plans/03-workload-generator.md` 等命令查阅。
