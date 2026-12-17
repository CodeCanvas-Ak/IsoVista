# 负载与历史

[实施路线图](11-roadmap.md)规定交付顺序。本文约定未来的输入、观测和转换。当前配置见[配置键](../../ROADMAP.md#21-配置键)。

| 产物 | 回答的问题 | 重用方式 |
| --- | --- | --- |
| 事务计划 | 打算执行哪些操作、有哪些同步点 | 重新加载，创建全新的待执行事务 |
| 执行记录（trace） | 这次执行实际发出了什么、数据库如何响应 | 按尝试回看交错、重试、异常与提交 |
| 检查历史 | 哪些已观测操作可用于当前规格 | 冻结字节，交给兼容的 checker 反复检查 |

<a id="plan"></a>
## 生成与重载

[事务计划 v1](../guides/transaction-plans.md)已接入 CLI，默认自由并发。执行时可附加[同步点文件](../guides/capture-registers.md)。复用 [GeneralGenerator](../../src/main/java/generator/general/GeneralGenerator.java)。实验层解析批量扫描，生成器一次只处理一组确定参数。下列参数名用于[实验配置](checking-and-analysis.md#experiment)。

| 参数 | 现有 `workload.*` 后缀 | 边界 |
| --- | --- | --- |
| `histories` | `history` | 每组参数的计划数，与同一计划的执行次数分开 |
| `sessions`、`txns_per_session`、`ops_per_txn` | `session`、`transaction`、`operation` | 正整数，检查总量和 ID 溢出 |
| `read_ratio`、`key_space` | `readproportion`、`key` | 比例在 [0, 1] 内，键空间为正 |
| `distribution` | `distribution` | uniform、zipf、hotspot，记录生效的分布参数 |
| `seed` | `seed` | 旧配置缺省时生成一次并保存实际值 |

1. **派生种子。** 用根种子、规范化的单份负载参数和历史序号派生计划种子，再按会话和采样用途分流。固定派生算法和版本。批量大小、扫描顺序、数据库、checker、采集和测量编号均不参与。所有采样都走指定随机流，包括热点内外的选择与分支内采样。
2. **固定顺序。** 会话和事务从 1 起编号，事务 ID 全局唯一且会话内递增。先生成操作序列，再按会话、事务、操作顺序为每个键分配互异正写值。零留给初态。读只记录键，执行后才有读值。定向计划可声明等待事件，普通计划不强加跨会话顺序。
3. **保存字节。** 附模板、生成器和格式版本、已解析参数、种子和操作。固定 UTF-8、LF、字段顺序与数字表示，排除本机路径、时间和线程调度。实例 ID 标识生成条件，`plan_sha256` 校验实际存下的字节。
4. **独立重载。** 即时生成与重载都产生新副本。已有 text/Elle 入口用于导入已观测历史，普通 text 加载器会把事务标为成功，[DBClient](../../src/main/java/collector/DBClient.java) 会跳过它们。未知版本、非法参数、重复 ID 和值域溢出在连接数据库前失败。

<a id="capture"></a>
## 执行与采集

每个会话使用独立连接，记录实际隔离、初始化策略、重试策略和数据库版本。`POSTGRES-SAVE` 预置零值 BIGINT 行，用 UPDATE 写入。`POSTGRES` 从空表开始，用 INT 和 upsert，额外随机等待 0–19 ms。比较时分别分组。新产品按[数据库接入指南](../development/how-to-check-a-new-database.md)验证驱动、隔离映射、类型、失败恢复和清理。

[DBClient](../../src/main/java/collector/DBClient.java) 在请求、返回、提交与回滚边界写事件。[Collector](../../src/main/java/collector/Collector.java) 在过滤未提交事务前记录各次尝试的结局。实际事件以 [Capture](../../src/main/java/collector/Capture.java) 为准。以下是早期设计的 JSON Lines 片段，纳秒值相对本次运行的单调时钟。

```jsonl
{"record_type":"run","schema_version":1,"capture_id":"c1"}
{"record_type":"operation","session_id":1,"txn_id":1,"attempt":0,"op_id":1,"type":"write","key":1,"value":2,"start_ns":1000,"end_ns":1400,"status":"ok"}
{"record_type":"transaction","session_id":1,"txn_id":1,"attempt":0,"type":"commit","start_ns":1450,"end_ns":1700,"status":"ok"}
{"record_type":"operation","session_id":2,"txn_id":2,"attempt":0,"op_id":1,"type":"read","key":1,"value":2,"start_ns":1800,"end_ns":3000,"status":"ok"}
```

- 操作以采集、会话、事务、尝试、操作序号联合定位。写记录影响行数，读记录返回值或行集，错误保留脱敏类别和原因。重试使用新尝试号和干净的读值。只保存连接引用，剔除凭据。
- 同步点由读返回或提交确认触发。超时、取消或对方失败时解除等待并记录原因。重试改变约定顺序时标记场景未完成。客户端时间仅描述请求区间，不能推出数据库内部顺序。
- 每个计划事务都要有终态，包括未执行和提交结果未知。中断时保留已写片段及不完整标记。用同一计划分别开启、关闭 trace，记录耗时、吞吐和文件大小，区分记录开销与检查耗时。

<a id="projection"></a>
## 从执行记录导出检查历史

1. 每次采集独立编号，在检查前归档计划引用、执行配置、trace 和历史。即使文件字节相同也保留各次采集身份。采集失败时保留诊断，禁止以空历史继续。
2. SI 的寄存器输入只投影最终确认提交的尝试，单独保留回滚与中止证据。初态以唯一虚拟事务 0 表示，排除在业务规模之外。保持会话顺序、操作顺序与原始 ID 映射。
3. 校验每个读的来源、初值、唯一写值和导出完整性。区分记录缺失、适配器无法表达和潜在真实异常。保留原件和原因，禁止补造来源或默默删读。格式转换、重编号、剪裁均产生带来源映射的新文件。
4. 对原始历史文件计算 SHA-256，导入时核对 `history_source_sha256`。Java 的 `history_sha256` 表示解析后的历史指纹，重编号或重序列化后可与文件哈希不同。原生紧凑 ID 也要能回溯。

<a id="benchmark"></a>
## 基准、模型与谓词

[固定回归](../../benchmarks/regression/)用 `case.yaml` 记录来源、模型、输入、适用 checker 和有依据的预期。[原始样例](../../examples/histories/)可供探索。[默认实例](../guides/workload-defaults.md)在 [workloads](../../benchmarks/workloads/) 各目录的 `benchmark.yaml` 中声明版本、模型、操作、初态、覆盖范围、来源和不兼容示例。寄存器、blind-write 和单记录 YCSB 使用固定种子计划，list-append 只导入 EDN。[SmallBank](../guides/workload-defaults.md#smallbank-transactions) 用显式业务计划，按客户 ID 访问储蓄与支票余额。检查历史只投影版本，业务金额与中止信息单独对账。后续模板还需给出参数域和覆盖表，区分原版、子集或近似。读写比例预设只能算近似。

- **寄存器与列表**分别声明初态、读写或追加语义。list-append 使用真实 EDN，不能直接复用寄存器判定。定向合成或历史变换要保存随机种子、父历史、变换步骤和约束，重新核验预期，明确区分合成与实测。
- **SQL 谓词**已接通[单表闭区间双读与新键插入](../guides/range-insert.md)。两次 SELECT 只按主键闭区间筛选，无额外过滤条件。[Stock-Level](../guides/stock-level.md)覆盖固定地区与订单窗口下的本仓库存阈值、去重计数和行版本，保留被阈值排除的库存行。[YCSB Scan](../guides/ycsb-scan.md)记录字符串起始键、升序、条数上限、初始表和两次有序结果。[SmallBank Balance](../guides/smallbank-balance.md)按姓名联合查询储蓄、支票，保留转账前后金额、写版本和提交后的对账结果。[RUBiS StoreBid](../guides/rubis-bid.md)保存拍品摘要、按出价编号倒序的公开记录、插入与更新回读。[Twitter 时间线](../guides/twitter-timeline.md)记录关注列表、分步查询实际绑定的作者、按 ID 降序的帖子和提交后的两张表。联合查询保留没有帖子的作者。[医生值班](../guides/doctor-duty.md)按论文先更新再计数，记录两笔事务各自观察到的在岗名单、回滚或提交及最终名单。MySQL 与 MariaDB 在 SERIALIZABLE 下并发发出统计，保存两段调用时间及死锁错误码，失败的查询没有返回名单。[CockroachDB 三节点](../guides/doctor-duty.md#cockroachdb)限值班 SERIALIZABLE。v2 历史逐步标记客户端尝试，40001 后重新执行完整事务，保留失败步骤和独立核对的最终名单。更一般的谓词需要保留初始行、谓词与参数、返回行集及版本、受影响行和同步点。注明观测是否完整。仅从返回行无法知道全部被过滤的行。缺少必要信息时按[兼容性规则](checking-and-analysis.md#checker)跳过。第一组对照见 [M6](11-roadmap.md#m6)。
