# 06 · History Checkers

## 1. 目标

统一的是 checker 的**输入、结果和运行方式**，不是强行统一其内部算法。图算法、SMT 和外部工具均可保留原实现，通过适配器接入。

当前扩展仍使用 `Checker` 接口，具体步骤见 [How to Implement a New Checker](../development/how-to-implement-a-new-checker.md)。当前注册名与 `checker.isolation` 映射以 [ROADMAP.md](../../ROADMAP.md) 为准，本文不复制一份易过期的表。

## 2. 能力声明

每个 checker 接入时明确：

- 支持的隔离规格，而不只是配置显示名称。
- 支持的数据模型与操作类型。
- 对初始化事务、唯一写值、完整 WR 关系和 aborted 操作的假设。
- 输出反例的形式及阶段 profile 能力。
- 外部进程、JNI、原生库、求解器和其他运行时依赖。

不兼容输入应返回 `skipped` 或在启动前拒绝，不能运行后把异常当作 `reject`。

## 3. 统一结果

```yaml
schema_version: 1
checker: PolySI
isolation: SNAPSHOT_ISOLATION
history_sha256: <hash>
status: accept                 # accept | reject | timeout | oom | error | skipped
counterexample_ref: conflict.dot
stages_ms:
  Construction: 10
  Pruning: 20
  Solving: 30
assumptions: [complete-wr]
error: null
```

约束：

- `accept/reject` 只用于完成验证后的语义结论。
- `timeout/oom/error/skipped` 不参与正确率分子，也不能写成耗时 0。
- `counterexample_ref` 指向 artifact 中的文件，原始输出和解析失败信息一并保留。
- 阶段名称与 09 对齐；未知耗时写 `null`，不能伪造为零。
- `history_sha256` 标识 Java 使用的历史指纹。另核对源文件字节哈希，保留转换过程和 ID 映射。有损或无法确认等价的转换不得参与同口径比较。
- 扩展结果时按版本增加拒绝原因，区分内部一致性、约束求解与原因未知。保留 checker 原始结果，不能从 DOT 大小反推原因。若观测缺失或输入违反声明的前提，单列该限制，不据此给数据库定性。

## 4. 适配器分层

### Java checker

先保留 `verify/outputDotFile/getProfileInfo`，由外层运行器补充超时、错误状态、历史哈希和统一结果。只有现有接口确实阻碍实验时，才引入新的插件接口。

### 外部 checker

统一进程适配器负责：

1. 导出输入并记录格式与哈希；
2. 使用受控参数启动进程，注册子进程 PID 以采集资源；
3. 捕获退出码、标准输出、标准错误和超时；
4. 解析 verdict、反例和 profile，解析失败归为 `error`；
5. 保留原始输出，避免只留下平台解释后的结论。

## 5. 交叉验证协议

只对**模型、隔离规格和假设兼容**的 checker 比较同一历史：

| 结果组合 | 解释与动作 |
| --- | --- |
| 全部 `accept` | 在这些规格和假设下未发现违例，不代表已证明数据库正确 |
| 全部 `reject` | 比较反例语义和覆盖事务，可进入人工分析或 reducer |
| 部分 `accept`、部分 `reject` | 记录为分歧，先检查规格、输入转换和假设，不自动多数投票 |
| 出现 `timeout/oom/error` | 单独报告资源或运行问题，不参与 verdict 多数判断 |

反例图不同不等于结论不同；同一违例可能存在多个等价环。需要比较时先规范化事务、边和异常语义。

## 6. 插件能力与兼容性

1. 复用已有反射发现与配置映射，先导出可机读的 SI 能力清单，再让适配器声明规格、键名、别名、输入模型和运行依赖。CLI、回归、实验和 Web 读取同一来源，键名冲突显式报错。
2. 用可编译示例核验 [C1](01-vision-and-architecture.md#criteria)，在已有正反例上比对迁移前后结果，并用另一组兼容实现验证选择逻辑。
3. SQL checker 与 04 的谓词观测一起垂直实现，不提前登记“已支持 SQL”。
4. 在线、白盒或更多算法只有形成新的研究问题后再接入。

## 7. 性能与公平性

统一预算由 10 下发，指标和重复协议由 09 定义。checker 不得自行修改全局核数、内存或超时来制造优势。外部进程的子进程消耗必须包含在同一口径中。

## 8. 验收

- 现有 checker 接入统一结果后，在默认回归集上的 verdict 与迁移前一致。
- 每类状态均有测试，尤其是 timeout、外部进程非零退出和输出解析失败。
- 同一历史的对比报告能验证哈希一致，并列出全部假设差异。
- 新 checker 按模板即可完成注册、反例输出、profile 和正反回归。保留原配置别名，核验适配代码规模并同步扩展指南。
