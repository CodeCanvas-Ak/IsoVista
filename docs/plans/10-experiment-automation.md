# 10 · Experiment Automation

## 1. 目标

已实现的导入历史 SI 矩阵、Docker 限额与离线报告入口见 [运行指南](../guides/run-si-experiment.md)。下文保留含生成负载与多维参数扩展的目标设计。

用一个声明式文件驱动小型实验矩阵，保存足够信息以重跑和重建图表。近期实现优先做**独立实验脚本调用现有 Java CLI**，不先重写 FastAPI 队列或建设通用 SDK。

## 2. 实验配置

下面是拟议的 v2 示例，现有运行器不能直接执行。v1 的 `cases` 导入模式及已有归档保持可读。v2 的生成模式与导入模式二选一。

```yaml
schema_version: 2
name: si-captured
image: isovista:matrix
benchmark:
  id: rw-register
  seed: 42
  params:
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

- `benchmark.params` 和 `sweep` 使用 [03](03-workload-generator.md) 的参数名，扫描值覆盖默认值。实验层只展开一次，每个已解析点调用单配置 CLI。没有 `sweep` 时运行一个点。可对根种子列表逐项展开。
- `capture` 指定数据库执行隔离与采集次数。`connection_ref` 只引用本地连接配置。`checkers` 按统一能力清单解析为各自的 `checker.isolation`，每次测量只启动一个 checker。`repeats` 仅重复检查，不生成新历史。
- `expected: unknown` 是输入的预期标签，沿用现有六种 checker 状态。已知对照仍要求预期匹配。未知项在取得有效判定后视为已完成，单独列出分歧。执行不完整、限额未核实或已知对照不符时输出报告并返回非零。不能把未知项计入预期符合率。
- 校验未知键、重复组合、空矩阵、互斥输入、兼容性与预计作业数。示例为 3 个计划、3 次采集、27 项检查。先预览，再执行。归档保留脱敏配置和引用名。

## 3. 运行模型

```text
生成模式   参数展开 → 固定计划 → 独立联网采集 → 校验并冻结历史
导入模式   已有文件 ───────────────────────→ 校验并冻结历史
                                                   ↓
                                    隔离检查 → 作业归档 → 离线分析
```

近期采用串行运行。并行只在资源隔离和输出目录独立后加入，不能共享同一个 `config.properties` 或 `current/`。

- 基础设施错误可按明确次数重试；checker 的 `timeout/oom/error` 是实验结果，不盲目重跑。
- 每个 run 使用独立目录，完成前写临时状态，完成后原子标记 `complete`。
- 续跑校验计划、配置、运行器、采集身份、镜像、环境、预算和输入哈希。完整的终态直接复用。未完成检查可隔离旧目录后重试，禁止用新采集覆盖原输入。若采集被中断，保留诊断，明确以新采集编号重新执行。已冻结文件损坏或条件不同则拒绝原地续跑。
- 对比 checker 时复用已保存历史，避免每个 checker 重新生成或重新采集。

## 4. Artifact 布局

### 生成模式新增的归档内容

```text
result/<experiment-id>/
├── experiment.yaml              # 解析后的脱敏配置
├── manifest.json                # 协议、环境、镜像、输入和检查作业索引
├── plans/<plan-id>/             # 解析参数、派生种子、原始计划和版本
├── captures/<capture-id>/       # 计划引用、执行配置、结局、trace 与历史
├── inputs/                      # 已冻结的 checker 输入快照
├── runs/<job-id>/               # 沿用每次检查的独立目录
│   ├── measurement.json
│   └── run_check/               # 有 Java 归档时含 run.json 和 results.yaml
└── analysis/                    # 报告、明细、汇总表与图
```

`manifest.json` 按计划、采集、作业逐层关联。索引可以先记录已排程的身份，再原子发布已冻结的输入引用。采集结果独立于 checker 结果，两个内容相同的历史可共享字节，保留各自的采集 ID。采集失败应记录原因及未调度项，不能生成空历史继续比较。

`run.json` 保存运行 ID、代码修订、配置指纹、起止时间、状态和环境。多历史 Java 运行需按采集逐项记录配置快照、计划与历史的相对路径和 SHA-256。独立检查作业通过实验索引找回对应计划与采集。导入历史无需虚构计划和 trace。

对计划原字节、历史快照原字节分别计算 SHA-256。Java 导入时用 `history_source_sha256` 验证后者，`history_sha256` 单独校验解析后的历史指纹。原生压紧、会话重编号和其他适配需可回溯。文件哈希与解析指纹不要求相等。大文件可以按内容寻址，但复现包必须能取回实际字节。

## 5. 分析与图表

沿用已有脚本。

```text
scripts/experiments/run.py       # 校验、展开、执行、续跑
scripts/experiments/analyze.py   # 只读取 artifact，生成表格和图
```

报告同时展示判定、覆盖范围和资源开销，计算规则见 [09](09-performance-analysis.md)。

| 输出 | 内容 |
| --- | --- |
| verdict 表 | 各历史与 checker 的结论、分歧和非结论状态 |
| time curve | 随单一规模维度变化的总耗时，含重复统计 |
| memory curve | 同一实验点上的内存指标，注明测量口径 |
| stage chart | 共同阶段与 `Untracked` 的时间分解 |
| 时序与散点 | 客户端事件时间线，逐历史实际规模与耗时，标明缺失或超预算 |
| 完成率与符合率 | 全部作业的完成率、已知预期符合率、分歧与各状态分母 |

分析脚本不得重新执行 checker 来“补数据”，也不得从手工复制的表格绘图。每个图对应一份可检查的聚合 CSV/JSON。

## 6. 与现有 Web 的关系

CLI 实验脚本先独立验证。稳定后，FastAPI 只需复用同一配置解析和 manifest 读取逻辑，把实验及 run 暴露给前端；不要在 Python 后端和脚本中各维护一套结果 schema。

现有 `workload.variable` 保留为单维兼容入口，多维 sweep 由实验展开器拆成多次单配置运行。

## 7. 验收

- 一个 YAML 可完成“小型参数矩阵 → 多 checker → 原始结果 → 汇总表和图”，中途无需手改文件。
- 中断后续跑不会重复已完成 run，也不会把不完整产物误判为完成。
- 同一 artifact 重复分析得到一致的聚合数据，图中数字可回链到具体 run。
- artifact 不包含密码、个人绝对路径或无关本地文件。
- 旧单配置 CLI 和现有 Web 单次运行仍可使用。
