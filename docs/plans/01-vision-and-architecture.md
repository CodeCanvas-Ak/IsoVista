# 01 · 愿景与总体架构

## 1. 目标与边界

IsoVista 的长期目标是成为数据库隔离级别黑盒测试平台，让负载、执行历史、checker、实验结果和异常解释能够复用。

**优先交付可复用的隔离测试工具。** 用户应能保存一份负载计划，在数据库上多次执行，取回每次真实历史，按同一规格比较检查结果，定位异常并复查原始记录。先复用 Java CLI、JDBC、实验脚本、FastAPI 与 Vue，再按实际缺口扩展。

<a id="criteria"></a>
### 平台标准 C1–C6

六项标准描述长期能力。下表按 [2026-12-12 代码基线](../../ROADMAP.md#3-当前风险)区分已有范围与尚缺证据。排期和逐步验收只看 [11](11-roadmap.md)。C4 在此表指数据库覆盖，代码中的 `checker/C4` 是检查器名称。

| 编号 | 完成标准 | 当前覆盖与缺口 | 专题与实施入口 |
| --- | --- | --- | --- |
| C1 · 工具接入 | 新 checker 通过统一接口接入，适配胶水 ≤200 行，有可编译模板并跑通验证、反例和性能记录 | 已有反射发现、`CheckerRunner` 和[接口示例](../development/how-to-implement-a-new-checker.md)。注册映射与选项仍分散，缺端到端示例及行数核验 | [06](06-history-checkers.md) · [M5](11-roadmap.md#m5) |
| C2 · 公平比较 | 任意两个规格与输入假设兼容的 checker 可在同机、同历史、同预算下一键比较，保留可比阶段和原始指标 | 已支持导入 text 的三种 SI 实现及其子集。尚缺采集后冻结输入、通用选择与跨实现阶段对齐 | [09](09-performance-analysis.md) · [M3](11-roadmap.md#m3)、[M5](11-roadmap.md#m5) |
| C3 · 基准覆盖 | KV 与 SQL 谓词双模型，覆盖 TPC 系、YCSB、SmallBank、RUBiS、Twitter 和有来源的文献用例 | 有寄存器生成、list-append 导入和固定回归。缺统一模板、真实谓词记录与对应判定。参数近似不能算完整基准 | [02](02-benchmark-suite.md) · [M1](11-roadmap.md#m1)、[M5](11-roadmap.md#m5)、[M6](11-roadmap.md#m6) |
| C4 · 数据库覆盖 | 至少 12 类数据库，包含云 NewSQL 和 NoSQL，逐项附能力与实测证据 | 4 种产品有采集实现，5 个注册名。两个 PostgreSQL 策略计一次。导入其他数据库的历史不算接入 | [04](04-executor-and-logger.md) · [M2](11-roadmap.md#m2)、[M7](11-roadmap.md#m7) |
| C5 · 自动化 | YAML 或 CLI 驱动批量生成、采集、参数扫描、检查、断点续跑和复现 | Java 有单维扫描，Python 有固定历史矩阵和续跑。两者之间缺确定性计划、逐次留档和统一扫描 | [03](03-workload-generator.md)、[10](10-experiment-automation.md) · [M1](11-roadmap.md#m1) 至 [M4](11-roadmap.md#m4) |
| C6 · 自动分析 | 运行后自动生成时序、阶段堆叠、散点、通过率表和报告，可从原始记录重建 | 已有耗时、内存、阶段图和判定表。缺跨历史散点、未知预期与全预算状态的统计，时序数据需纳入离线分析 | [09](09-performance-analysis.md)、[10](10-experiment-automation.md) · [M3](11-roadmap.md#m3)、[M4](11-roadmap.md#m4) |

### 非目标

- 不做通用 SQL 正确性测试或数据库性能跑分平台。
- 不承诺覆盖 SQL 全语义，也不在缺少观测数据时推断谓词依赖。
- 只计入有真实运行证据的覆盖项。实现规模和性能分别按对应标准核验。

## 2. 设计原则

1. **黑盒优先**：默认只使用客户端可观测历史；白盒信息必须显式标注，不能与黑盒结果混用。
2. **契约先于重构**：先固定历史、结果和 artifact schema，再逐步替换内部实现，避免推倒重写。
3. **同输入、同口径**：所有比较共享历史、预算、环境和指标定义；不兼容的语义不强行排名。
4. **失败也是结果**：`timeout`、`oom`、`error` 与 `accept/reject` 分开记录，不能转成通过或失败结论。
5. **单机可复现**：先保证串行运行和干净环境复现，再考虑并行调度与分布式执行。

## 3. 目标数据流

```text
Experiment YAML
      │
      ▼
Benchmark / Workload ──▶ Executor + Logger ──▶ History / Trace
      │                                            │
      │                                            ▼
      │                                      Checker adapters
      │                                            │
      │                                            ▼
      │                                Verdict + Counterexample + Profile
      │                                            │
      ▼                                            ▼
Run manifest + Artifact store ───────────▶ Analysis + Visualization

可选支路：History transforms / Reducer / Synthesizer
```

主线中，历史可以直接来自已有文件，不必每次经过数据库执行。synthesizer 和 reducer 是独立支路，不能成为基本检查流程的前置依赖。

## 4. 组件职责与现有落点

| 组件 | 目标职责 | 现有落点 | 详细设计 |
| --- | --- | --- | --- |
| Experiment runner | 展开参数矩阵、调用现有 CLI、记录状态与产物 | `scripts/experiments/run.py`、`Main.java`、后端运行队列 | 10 |
| Benchmark / regression | 描述历史来源、模型、参数和预期结论 | `benchmarks/regression/`、`examples/histories/`、生成参数 | 02 |
| Workload generator | 从参数与 seed 生成可复现事务计划 | `generator/general/` | 03 |
| Executor / logger | 执行计划并忠实记录观测，不解释隔离语义 | `collector/`、运行时记录器 | 04 |
| History / transforms | 加载、校验、导出及可选结构变换 | `history/` | 05 |
| Checker adapters | 统一能力、结果状态、反例与阶段数据 | `checker/`、`ConfigParser` | 06 |
| Reducer | 在保持判定语义的前提下缩小历史 | `scripts/experiments/reduce.py`（PolySI 离线归约） | 07 |
| Visualization | 展示图、异常上下文和运行指标 | `BugView.vue`、`RunView.vue` | 08 |
| Analysis | 从原始产物重建表格与图 | `scripts/experiments/analyze.py`、CSV、ECharts | 09、10 |

## 5. 契约边界

为避免每篇文档重复定义同一字段，按以下边界维护：

- **历史与负载输入**：由 02、03 定义；执行器只消费，不反向修改 benchmark 定义。
- **执行观测**：由 04 定义；trace 保存事实，checker 输入所需的历史语义由加载或转换步骤确认。
- **checker 结果**：由 06 定义；性能阶段名称由 09 约束。
- **运行产物**：由 10 定义；manifest 引用历史、结果、日志和图表，不复制其内容。
- **图数据**：由 08 定义；原始 DOT 继续作为可下载产物保留。

新增字段必须带 schema 版本，并检查 Java、FastAPI、Vue 和分析脚本的实际消费者。

## 6. 演进方式

1. 先用适配器包住现有实现，保持旧配置和已有历史可用。
2. 先迁移一个 checker、一个文本历史和一个小型实验矩阵，验证契约后再推广。
3. 外部工具统一通过进程适配器接入，记录退出状态、子进程资源消耗和原始输出。
4. SQL、在线检查和白盒能力只有在输入语义与观测来源完整时才加入，不为架构完整提前留空壳。

## 7. 总体验收

- 现有历史在新旧链路中的 checker 判定一致；差异有明确原因和回归记录。
- 任一实验可从 manifest 找回配置、代码版本、历史哈希、原始日志和结果。
- 实验表格与图可以只依据 artifact 重新生成。
- 从计划到采集、验证和异常解释无需手工改写中间文件。导入历史也可独立运行。
- 可选模块未完成时，不影响上述主线独立交付。
