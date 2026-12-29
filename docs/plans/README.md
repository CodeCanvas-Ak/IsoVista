# IsoVista 平台目标

**[M7 数据库实测](11-roadmap.md#m7) 已达到 C4 数量和类别要求。** 已能保存[事务计划](../guides/transaction-plans.md)、[逐次归档](../guides/capture-registers.md)并用[一份配置完成 PostgreSQL 采集与 SI 对照](../guides/run-si-experiment.md)，支持[多维扫描与离线分析](../guides/run-si-experiment.md#preview-a-parameter-sweep)。

| 想解决的问题 | 唯一维护位置 |
| --- | --- |
| 现在有哪些功能、如何运行、验证到哪一步 | [代码地图](../../ROADMAP.md)、[使用指南](../README.md)和[验证记录](../validation.md) |
| 先做哪项、何时能进入下一步 | [实施路线图](11-roadmap.md) |
| 如何生成计划、记录真实执行、导出历史、接入负载 | [负载与历史](workload-and-history.md) |
| 如何选 checker、处理分歧、复查反例、做可比实验 | [检查与分析](checking-and-analysis.md) |

本目录保存设计。示例中的拟议字段要等实现后才能使用。功能落地后将实际命令与限制写回代码地图或指南，只在这里维护剩余设计和验收条件。

<a id="criteria"></a>
## 平台目标与缺口

| 目标 | 达标条件 | 已有基础与主要缺口 |
| --- | --- | --- |
| C1 工具接入 | 可编译模板，新增适配代码 ≤200 行，贯通判定、反例和性能记录 | 已有共用清单、`CheckerRunner`、PolySER 适配器样例，以及后端 `/checkers` 驱动的前端选项和格式校验。仍需统一更多运行时假设。[M5](11-roadmap.md#m5) |
| C2 公平比较 | 任意两个规格和输入假设兼容的实现可同机、同历史、同预算一键比较，保留可比阶段和原始指标 | 三种 SI 实现和两种 SER 实现均可比较导入历史、PostgreSQL v2 采集（含受控 repeat-read 与 write-skew）及多维参数扫描。[M3](11-roadmap.md#m3) · [M5](11-roadmap.md#m5) |
| C3 基准覆盖 | 支持 KV 和 SQL 谓词，逐项标明 TPC 系、YCSB、SmallBank、RUBiS、Twitter 和文献用例的覆盖范围 | 已有寄存器、blind-write、list-append 导入、YCSB 点读写和 SmallBank 五类业务的 KV 投影，已验证单表范围双读和 Stock-Level、YCSB Scan、SmallBank Balance、RUBiS StoreBid、[Twitter 时间线](../guides/twitter-timeline.md)子集及[医生值班写偏斜](../guides/doctor-duty.md)文献用例。[M5](11-roadmap.md#m5) · [M6](11-roadmap.md#m6) |
| C4 数据库覆盖 | 实测至少 12 种独立产品，包含云 NewSQL 和 NoSQL | 通用采集器的 5 个注册名对应 4 种产品，加上仅限[医生值班](../guides/doctor-duty.md#cockroachdb)的 CockroachDB、TiDB、YugabyteDB、OceanBase、[MongoDB](../guides/doctor-duty.md#mongodb)、[Dgraph](../guides/doctor-duty.md#dgraph)、[DB9 云端](../guides/doctor-duty.md#db9) 和 [YDB](../guides/doctor-duty.md#ydb)，共实测 12 种。DB9 有独立 SQL 引擎，使用 PostgreSQL 协议和 TiKV 存储。TiDB 两种事务模式只计一次。PostgreSQL 两种策略只计一次，导入样本不计。[M2](11-roadmap.md#m2) · [M7](11-roadmap.md#m7) |
| C5 自动化 | 一份配置驱动生成、采集、扫描、检查、续跑和复现 | Python 可展开寄存器多维矩阵并调用 Java 生成，已接固定计划采集与检查。总清单生成前中断时可[按检查点拆分重放和重采](../guides/run-si-experiment.md#recover-an-interrupted-capture)，两者各建归档。[M1](11-roadmap.md#m1) 至 [M4](11-roadmap.md#m4) |
| C6 自动分析 | 从原始记录重建时序、阶段堆叠、散点、完成率和预期符合率 | 扫描报告含时序、阶段图、散点和完成率，按判定汇总各历史中位数。跨实现阶段含义仍需核对。[M3](11-roadmap.md#m3) · [M4](11-roadmap.md#m4) |

表中的 C4 表示数据库覆盖。代码中的 `checker/C4` 是检查器名称。

## 设计来源

最初的 12 份设计见 [上游 ai/plan](https://github.com/hengxin/IsoVista/tree/0f571958ffc174aea967af3e298aec4ad803a8dd/ai/plan)。`36e8e08` 将它们迁到本目录。用 `git show 001b10c:docs/plans/03-workload-generator.md` 可查合并前的单篇设计，其他主题同理。
