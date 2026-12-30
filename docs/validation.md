# IsoVista 历史验证记录

以下是指定部署、版本和输入下的观测。当前入口见[代码地图](../ROADMAP.md)，验收条件见[实施路线图](plans/11-roadmap.md)。早期逐次记录可查 `git show 3fdbd84:docs/validation.md`。

[数据库与负载](#milestones) · [覆盖与调度](#schedules) · [重放、重采与 Web](#delivery) · [检查器与性能](#checkers)

2026-12-30 合并测试分层提交 `652dad8` 后的门禁实测：Linux `isovista-test-env:local`（JDK 11，离线 `isovista-m2` 卷）默认 fast 层 194 项、`-Pslow-tests` 非原生 207 项、`-Pnative-tests` 原生 50 项全部通过且 0 跳过（207 与 50 按 `native` 标签互斥，合计覆盖全部 257 项 JUnit）；严格回归 `total=109 ok=109 skipped=0 mismatch=0 error=0`，`CheckJdbcDrivers` 通过。Windows 后端 unittest 52 项通过、1 项跳过（`ISOVISTA_REAL_CHAIN_IT` 门控的真实链路测试，由 Docker CI 在镜像内开启执行）；实验 unittest 172 项通过；前端单测 13 项、构建、Chromium 浏览器 6 项通过。

<a id="checkers"></a>
## 检查器与性能

| 日期 | 样本与结论 | 适用边界 |
| --- | --- | --- |
| 2026-12-30 | [MatrixGraph](../src/main/java/checker/PolySI/graph/MatrixGraph.java) 改用强连通分量和位集闭包。5,000 组矩阵差分、三批历史（8,000、1,500、15 份）的 SI/SER 判定及受测 DOT 摘要与基线一致。[交替基准](../scripts/experiments/bench_polysi_matrix.py)的 12 种图中，闭包加速比中位数为 278.60 倍，组合为 6.79 倍。四个合成负载的热态验证中位数分别为 SI 1.30 倍、SER 1.69 倍，冷态均约 1.37 倍 | Linux Docker JDK 11 单核。热态预热 2 次、交替测 12 对，冷态每例仅 3 轮。闭包收益取决于拓扑和规模，端到端仍含构图和求解。冷态 SI 单例最低 0.93 倍 |
| 2026-12-29 | [大分量单次排序](../src/test/java/checker/VeriStrong_SI/RegisterUpdateTest.java)直接确认 10,000 个独立会话写同一热键的可行顺序，加入必需依赖环后拒绝。8,200 个读屏障的可行历史通过。20,000 组随机小历史中，单次排序给出的明确判定均与穷举一致。16,390 事务正反例经投影复核符合预期。 | 测试范围为 Java 寄存器复核层。单次排序最多处理 16,384 事务和 65,536 事件，候选失败仍需投影。未验证原生求解器处理万会话输入的性能。 |
| 2026-12-29 | [热键复核](../src/test/java/checker/VeriStrong_SI/RegisterUpdateTest.java)验证 300 到 1,000 个独立会话、会话内连续覆盖和跨会话热键。20,000 组小历史与穷举无分歧，原生 300 会话正反例均判对 | 早期的 2,048 事务、8,192 事件上限仅适用于有界搜索。更大分量后续增加了单次排序 |
| 2026-12-29 | [PolySI 组合图](guides/run-si-experiment.md#measure-polysi-composition-memory)的 210 笔合法例，1 核、6 GiB、零交换时，边数从 3,281,982 降至 538,962，cgroup v1 峰值从 5,111.5 降至 891.9 MiB。2 GiB 下旧版堆不足，改动后正反例均判对 | 同一 Linux 运行时替换 JAR，每种条件单次观测，不能外推总体性能 |
| 2026-12-28 至 29 | [长链正例](../benchmarks/regression/si-long-accept/history.txt)、[反例](../benchmarks/regression/si-long-reject/history.txt)及各自扩至 210 笔的连续和分段更新，推动 SMT_SI 从小组枚举扩展到[有预算的事件顺序检查](guides/run-si-experiment.md#how-smt_si-confirms-a-register-acceptance) | 超出预算后检查投影，未发现矛盾仍可能漏判 |
| 2026-12-28 | [合成历史枚举](guides/run-si-experiment.md#enumerate-small-si-histories)中，`2979a13` 的 SMT_SI 误接受 192 份三写者历史。修复后，28,529 份三写者和 441 份双写者样本分别接受 4,712 和 271 份，逐项与独立模型一致 | 合成输入。含[盲写的反例](../benchmarks/regression/si-write-chain-blind/history.txt)另行验证 |
| 2026-12-28 | [同源写冲突](guides/run-si-experiment.md#exercise-conflicting-register-writes)的 144 个组合中，修复后 SMT_SI 与 PolySI 均为 103 接受、41 拒绝。PostgreSQL RC 另有 6 份新采集、18 项检查无分歧 | 适配层补充必要条件，原生库未改。真实交错可能改变判定 |
| 2026-12-26 | [Viper 哈希顺序](guides/run-si-experiment.md#compare-viper-input-order)对照，固定种子 1 后 10/10 判定一致。Dgraph 五次墙钟中位数由 25.281 升至 41.250 秒，样本 P95 从 87.985 降至 44.656 秒 | 五次样本的最近秩 P95 即最大值，不能推断普遍加速 |

<a id="delivery"></a>
## 重放、重采与 Web

PostgreSQL 16.16，2026-12-27 至 30。重放固定输入，重采允许出现新的事务交错。

| 实验 | 观测与限制 |
| --- | --- |
| [SER 对照](guides/run-si-experiment.md#compare-serializability-checkers) | `ser-captured.yaml` 五例分别采集、重放、新实例重采。PolySER 和 SMT_SER 各 3 轮，1 核、2 GiB、零交换、240 秒。共 90 项无分歧，RR 写偏斜双拒绝，SER 双读双接受 |
| [SI 交付](guides/run-si-experiment.md#verify-replay-and-recapture) | `a9b355f` 的四组计划各经采集、重放与重采，36 项判定一致。RR 双读 (0,0)，RC 双读 (0,1)。共享读与串行更新另做三组各 18 项。五次改动生成的输入均在运行前被拒绝。旧配置缺少 `input_sha256` 时不提供这项额外校验 |
| [中断恢复](guides/run-si-experiment.md#recover-an-interrupted-capture) | 在首个检查点后退出，shared-read 离线重放 9 次均拒绝，serial-update 重采 9 次均接受。另一实例中 waiting 有两笔提交记录但缺检查点，标为 `unsealed` 和 `possibly_executed`。单独重采的 9 次接受属于未知预期。验收拒绝缺组、重复、混入其他实验及缺测量记录 |
| [反例候选](guides/run-history-reduction.md#compare-marked-cycles) | 7 份 PolySI DOT 归为 3 组。三个新实例中每组计划重采三次，36 项判定与基线一致，RC 双读的 WR/RW 环匹配 3/3。重复轨迹、离线重放和改写的历史不能充当独立重采 |

**Web 与停止**

- 2026-12-29，Chromium 固定响应 3 项、真实 Docker Web 5 项通过，包括[内置历史和反例跳转](guides/use-cases.md)。这是当时的测试集。
- 2026-12-30，[Windows 停止探针](../scripts/standalone/README.md#stop-a-running-jdbc-workload)在 PostgreSQL 16、MySQL 9.3、MariaDB 11.4 各验证三种模式。正常停止和 Job Object 挂接失败均清除私有表。关闭控制管道后强杀均留下被锁表，两份清单记录了准确表名。9 组均关闭会话、保留无关表、拒绝重复停止并可复跑。残留随临时容器销毁。
- Windows Python 3.12，1,000 份有效归档和一份损坏记录。相对 `3bbbdf3`，20 次刷新中位数从 263.05 降到 204.21 ms，最近秩 P95 从 289.06 降到 225.98 ms。刷新期间可读取旧快照。

<a id="milestones"></a>
## M1–M7 采集与检查

12 种产品的覆盖仅适用于[医生值班](guides/doctor-duty.md)。产品按独立实现去重，PostgreSQL 两种策略、TiDB 两种模式分别只计一次。

### M7 数据库与故障

| 范围 | 证据与限制 |
| --- | --- |
| M7 YDB，2026-12-22 | 本地 Docker 26.2.1.14，Python SDK 3.39.1。SerializableReadWrite 五份历史，PolySI、PolySER 全接受。三次提交中止后整笔重试，两份串行对照一次成功。实测快照写入被拒、同键更新冲突、独立读回、删表与容器回收。两次采集、停库复查与离线重建结果一致。多节点故障转移未验证 |
| M7 DB9，2026-12-20 | 云端 db9-server 0.1.0（ed96ba8，TiKV），psycopg 3.3.10，TLS 1.3。RC、RR 共 10 份历史，PolySI 接受 10 条，PolySER 拒绝 5 条，3 次空班。实测 SERIALIZABLE 降级警告及 RR 回读，同键更新提交时报 40001，整笔重试及清理成功。两轮采集、离线复查与重建结果一致。云基础设施故障未验证 |
| M7 Dgraph 双组，2026-12-20 | v24.1.4 同机一个 Zero、两组三副本。实测主副本被强停后重新选主，旧主停机时跨组提交，恢复后六个端点均读到 77。代理收到提交确认后关闭客户端 TCP 连接，客户端记为 unknown，独立读取 88 后再写 99 并清理。两次采集、离线复查、重建、单组旧档的五条历史及判定一致。未验证跨主机分区、Zero 失效和请求送达前断连 |
| M7 Dgraph，2026-12-17 | Docker v24.1.4，同机一个 Zero、三个 Alpha，Python DQL HTTP 客户端。五条值班历史，PolySI 全接受，PolySER 拒绝三条，两次空班。同键冲突后整笔重读并提交。跟随副本停机时写入，重启后三个端点均读到新值。重采、复查及离线重建结果一致 |
| M7 MongoDB，2026-12-17 | Docker 8.0.12 同机三节点，mongosh 2.5.6。五条 snapshot 值班历史，PolySI 全接受，PolySER 拒绝三条，其中两次无人值班。实测主节点退位后未提交事务报 251，同文档冲突 112 后重读、提交并清理。重采、停库复查及离线重建结果一致，分片、跨主机故障和真实提交断连未验证 |
| M7 OceanBase，2026-12-17 | Docker CE 4.4.2.1 单节点 MySQL 用户租户，Connector/J 8.0.33。五组 RC 和 RR 加 skew-ser，PolySI 接受 11 条，PolySER 拒绝 6 条。skew-ser 双提交、无人值班。同键写入在 RC 覆盖，在 RR 和 SERIALIZABLE 报 6235 / 25000，随后均能写入。重采、停库复查和报告重建结果一致。多节点、Oracle 模式未验证 |
| M7 YugabyteDB，2026-12-17 | 单节点 Docker 2025.1.0.0-b168、pgJDBC 42.7.2。五组各跑 RC 和 RR。PolySI 接受 10 条，PolySER 拒绝 4 条。staggered-rr 中 B 计数失败，整笔重试后回滚。实测 RC 回退拒绝、同键 40001 和恢复，重采、复查与报告重建结果一致。多节点及 SERIALIZABLE 未验证 |
| M7 TiDB，2026-12-17 | v8.5.3，单机 Docker 1 PD、3 TiKV、1 TiDB，Connector/J 8.0.33。乐观和悲观模式各 5 组 RR 历史，逐组相同。PolySI 接受 10 条，PolySER 拒绝 6 条。独立同键写入分别验证 9007 提交冲突和 1205 更新超时，核对最终值和恢复。其他隔离与多机部署未验证 |
| M7 CockroachDB，2026-12-17 | v25.4.2、pgJDBC 42.7.2，单机 Docker 三节点。5 组 SERIALIZABLE，PolySI、PolySER 共 10 次接受。两组并发均在 A 提交时返回 40001，重试后双人组回滚、三人组提交。三轮历史哈希一致，断库复查及报告重建一致。注入 40001 实测耗尽、清理和恢复。40003、提交断连仅模拟，真实故障未验证 |
| M7 医生值班四库，2026-12-13 | H2 2.2.222、PostgreSQL 16.16、MySQL 9.3.0、MariaDB 11.4.14 各 11 组。PolySI 接受 44 条，PolySER 拒绝 19 条。仅 staggered-rr 和 skew-ser 出现跨库差异。本次重采历史逐字节一致，复查与报告重建一致。两个 InnoDB 实例均实测 1205 不完整采集、清理和恢复 |

### M6 受控谓词

| 范围 | 证据与限制 |
| --- | --- |
| M6 医生值班，2026-12-13 | H2 2.2.222 和 PostgreSQL 16.16 共 22 条历史，重采、离线复查与重建报告一致。PolySI 接受 22 条，PolySER 接受 11 条、拒绝 11 条。仅 skew-ser 两库历史不同 |
| M6 Twitter 时间线，2026-12-13 | H2 2.2.222 和 PostgreSQL 16.16 各跑 8 个计划 × RC、RR。32 条历史重采一致，离线复查与重建报告一致。两种 SI 检查共 61 次判定、3 次按预期跳过。仅 mixed-rr 和 split-post-rr 两库历史不同 |
| M6 RUBiS StoreBid，2026-12-13 | H2 2.2.222 和 PostgreSQL 16.16 各跑 6 个计划 × RC、RR。只有加价和同价的分表读在 RR 下两库结果不同。两种 SI 检查共 48 次判定符合预期 |
| M6 SmallBank Balance，2026-12-13 | H2 2.2.222 和 PostgreSQL 16.16 各跑 4 个计划 × RC、RR，32 次 SI 判定符合实测基线。仅 split-rr 历史不同，H2 混读 1000 分，PostgreSQL 读到 1200 分。两库各自重采历史一致，离线复查与重新生成的报告及 JSON 一致 |
| [三写者与多轮回滚](guides/ycsb-scan.md#three-writers-and-repeated-rollbacks)，2026-12-29 | PostgreSQL 16.16 和 H2 2.2.222 各跑 3 个计划 × RC、RR。12 条历史共确认 32 次回滚，24 次判定均符合预期。RC 的早提交和晚提交分别从第 1、3 轮看到新行，RR 保持原窗口。各库重采历史、离线复查及报告重建一致。另在两库 RC 下实测 8 次回滚、第 5 轮插入提交、第 9 次删除成功，各 44 个事件，两种 SI 检查均拒绝变化窗口。仅覆盖按回滚次数触发的 D、B、C 提交顺序。 |
| [同键回滚和重试历史](guides/ycsb-scan.md#same-key-retry-history)，2026-12-29 | PostgreSQL 16.16 与 H2 2.2.222 各跑 4 个计划 × RC、RR。16 次删除超时均确认回滚，重试均读到 B 的新值，旧谓词影响 0 行，新谓词删除 1 行。两种检查器的 32 次判定符合预期。RC 下仅中间窗口发生变化的历史也被拒绝。各库重采历史字节一致，离线复查与纯 Python 报告重建一致。两库历史仅超时 SQLSTATE 与厂商码不同。仅覆盖一次已确认回滚及成功重试。 |
| [更新与删除之间的扫描](guides/ycsb-scan.md#update-and-delete)，2026-12-29 | PostgreSQL 16.16 和 H2 2.2.222 各跑 4 个计划 × RC、RR。先更新与先删除的 RC 中间窗口分别为 3 行和 2 行，最终窗口相同。RR 三读稳定。两库 16 条历史、32 次判定均符合预期，对应历史字节一致。各自重采、离线复查及纯 Python 报告重建结果一致。 |
| [同键更新与删除](guides/ycsb-scan.md#same-key-lock-control)，2026-12-29 | 独立 JDBC 对照，锁等待上限 300 ms。RC、RR 均观察到 PostgreSQL 16.16 的 55P03 和 H2 2.2.222 的 HYT00 / 50200。删除方回滚，更新方提交，重试读到 25。旧谓词影响 0 行，新谓词影响 1 行，提交后第三连接确认行已删除。未将超时尝试纳入 SI 判定。 |
| [双写者过滤扫描](guides/ycsb-scan.md#two-overlapping-writers)，2026-12-29 | PostgreSQL 16.16 与 H2 2.2.222 各跑 3 个计划 × RC、RR。两笔插入在提交前重叠，RC 下分别挤出 2、1、0 行，RR 下均保留原窗口。ScanSnapshot 和 PolySI 的 24 次判定均符合预期。两库对应历史字节相同，各自重采、离线复查和纯 Python 重建的报告及 JSON 一致。仅覆盖不同新键、固定提交顺序。 |
| M6 YCSB Scan，2026-12-13 | H2 2.2.222 和 PostgreSQL 16.16 各跑 5 个计划 × RC、RR，逐组历史字节一致。窗口内插入、起点插入和未满窗增长仅在 RC 下被两种 SI 检查拒绝。重新采集、停库复查和纯 Python 重建的报告及 JSON 一致 |
| M6 Stock-Level，2026-12-12 | H2 2.2.222 和 PostgreSQL 16.16 的库存替换与窗口外更新各跑 RC、RR，四组历史逐字节相同，两个实现仅对 RC 下的替换拒绝。重新采集、停库复查与纯 Python 重建的 Markdown 和 JSON 一致。旧范围实验复跑与旧归档重建一致 |
| M6 范围双读，2026-12-12 | H2 2.2.222 和 PostgreSQL 16.16 均实测区间内外 × RC、RR 四格，两个实现只在区间内 RC 拒绝。PostgreSQL 停库复查、禁用 Docker 后重建的报告和 JSON 与原件一致 |

### M1 至 M5 计划、采集与扩展

| 范围 | 证据与限制 |
| --- | --- |
| M5.5，2026-12-12 | 五种默认例均运行，分别拒绝不兼容选择。SmallBank 在 H2 2.2.222、PostgreSQL 16.16 各 8 笔提交、1 笔余额不足回滚，最终 3700 分。PolySER 与离线 SMT_SER 均返回 accept，预期未知。YCSB 两份历史由 SMT_SI 离线复核，均与 PolySI 一致。两种新负载在其他数据库未验证 |
| M5.4，2026-12-12 | YCSB 子集固定计划在 H2 和 PostgreSQL 16.16 各实测 24 笔提交，PolySI 返回 accept。预期未知 |
| M5，2026-12-12 | SER 同预算 12 项符合预期。打包 CLI 验证 PolySER 的反例、阶段、错误、超时和跳过。三个负载默认例和不兼容例已验证。Docker 浏览器实测 4 项通过，含选择 PolySER、上传、归档与原始 DOT 下载 |
| M4，2026-12-12 | PostgreSQL 16.16 小规模矩阵 6 份计划、12 次独立采集、108 次检查全部完成，均为未知预期。续跑保留原始证据，10 个分析文件离线重建一致。试跑副本模拟缺一项，断库只补该项。另做读比例 × 键空间 4 点扫描 |
| M3，2026-12-12 | 原有 SI 矩阵 18 项符合预期。PostgreSQL 16.16 采集 4 份历史，受控双读 18 项符合预期，自由并发 18 项有判定。核对原始限额、输入和解析指纹，断库续跑不改归档，禁用 Docker 访问后离线重建两份报告共 15 个文件一致。RC 双读经独立 PolySI 复查保留标记环 |
| M2，2026-12-12 | H2 2.2.222 和 PostgreSQL 16.16 的受控双读均在 RC 得到 (0,1)，RR 得到 (0,0)。PostgreSQL 两份归档由三个 SI 实现分别离线重查。其他外部数据库未验证 |
| M1，2026-12-12 | Linux 打包 CLI 验证离线重载、哈希不符拒绝、H2 采集与归档、三种分布各两份计划及旧 text 导入。外部数据库未验证 |

<a id="schedules"></a>
## 寄存器覆盖与调度

2026-12-30，PostgreSQL 16.16、pgJDBC 42.7.2。SI 组包含 PolySI、SMT_SI、Viper，SER 组包含 PolySER、SMT_SER。跨规格对照复用冻结历史。

### 采样与覆盖

- 固定种子 43、两会话各一个事务、每事务两操作、单键、读比例 0.5。前 64 份样本中 general/v1 出现 4 种读写排列，没有两边都先读后写的计划。可选的 general/v2 出现 15 种，21、35、41 号均为先读后写。第 21 号与仓库示例字节一致。该样本只说明短序列的差异，不能证明统计独立性。
- [共享前驱](guides/run-si-experiment.md#compare-updates-with-a-shared-predecessor)实验使用第 21 号计划。RC 下同读 0 时 SI 组 9 次拒绝，先提交再读到 1 时 9 次接受。重放、重采摘要一致。另有 20 份受控采集按调度核对通过。
- [行为覆盖](guides/run-si-experiment.md#register-behaviour-coverage)在 24 份采集中观察到 RR 7/9、RC 5/9。种子 43 的 8 号计划将 RC 补到 7/9，反向写入的 2 号计划未触发重试，改选 5 号后出现 40P01 重试，达到 8/9。三个计划预期均未知。另核对 82 份既有采集的尝试链。未降低 1,000 次尝试上限，提前最终中止仅用构造样本验证。
- [自适应实验](guides/run-si-experiment.md#run-an-adaptive-coverage-campaign)从共享读与串行更新基线 3/9 开始。重复读、稳定重读、两轮反向写入依次达 5、7、7、8 项。最后一轮种子 46 的 5 号计划发生死锁重试。离线复核通过。以丢失更新为基线的定向两轮则从 2/9 到 7/9、8/9，仍缺最终中止。重试不保证重现。

### 定向合成和归约

**[定向合成和串行对照](guides/run-si-experiment.md#synthesize-register-plans-and-compare-schedules)**　PostgreSQL 16.16、pgJDBC 42.7.2。以下 SI 组为 PolySI、SMT_SI 和 Viper，SER 组为 PolySER 和 SMT_SER，每种实现各检查三次。单独运行的七目标计划在 READ COMMITTED 下提交 6 笔事务，7 项读写行为均命中，SI 组 9 次拒绝。REPEATABLE READ 下排除重读变化，6 项均命中，SI 组 9 次接受。独立写偏斜两次采集的历史字节相同，SI 组 9 次接受，SER 组 6 次拒绝。

成对实验的两次执行使用相同计划字节。以下读值方向为串行对照到目标交错，T 和 op 均从 1 编号。

| 目标 | 数据库隔离和检查规格 | 读值变化 | 串行对照 | 目标交错 |
| --- | --- | --- | --- | --- |
| 丢失更新 | RC，SI | T2 op1 从 1 到 0 | 9 次接受 | 9 次拒绝 |
| 写偏斜 | RR，SER | T2 op1 从 1 到 0 | 6 次接受 | 6 次拒绝 |
| 重读变化、丢失更新、写偏斜、同会话读 | RC，SI | T1 op2 从 0 到 1，T7 和 T8 的 op1 从 1 到 0 | 9 次接受 | 9 次拒绝 |

组合实验的原归档、重放和新实例重采分别核对 18 项，目标交错与串行对照的历史字节在各自的三份归档间一致。

**[保留标记环归约](guides/run-history-reduction.md#preserve-a-marked-cycle)**　上述组合实验的目标历史含初始化共 11 笔事务、26 条操作。默认归约保留 5 条操作，最终环转到事务 2 和 7 的键 2。用原始 PolySI 图指定 `--preserve-cycle`，第 6 条尝试记录虽然拒绝但因换环未采纳。24 个候选后保留 3 笔事务、4 条操作。独立复查仍为事务 0 到 1 的 WR 1 和事务 1 到 0 的 RW 1。两种模式都使用 40 个候选的上限，结果仅代表本样本的删除路径。

[多会话逐边对照](guides/run-si-experiment.md#break-a-write-skew-ring)的目标与串行对照共用计划。

| 会话与目标 | 数据库隔离 | 目标交错 | 同计划对照 |
| --- | --- | --- | --- |
| 3，写偏斜逐边对照 | RR | SER 拒绝 6 次 | 串行接受 6 次。逐个写者改为先提交再读，每组恰好改变一个读值，三组共接受 18 次 |
| 5，环形写偏斜 | RR | SER 拒绝 6 次，同一历史 `39f66f247fb1…` 经 SI 重放接受 9 次 | 串行 SER 接受 6 次、SI 接受 9 次 |
| 8，丢失更新 | RC | SI 拒绝 9 次 | 串行接受 9 次，7 处读值变化 |
| 4，重读变化、丢失更新、写偏斜和同会话读 | RC | SI 拒绝 9 次 | 串行接受 9 次，7 处读值变化 |

六会话 RC 自适应定向轮从 2/9 到 7/9，离线复核通过。该轮未探索重试或最终中止。2、3、8 个会话各 511 种非空目标组合做了离线调度和读来源检查。64 会话仅验证写偏斜合成和逐边对照解码，未在数据库实测。判定差异不代表数据库违反声明的隔离级别。

### 单写者依赖图

[依赖图合成](guides/run-si-experiment.md#compile-a-dependency-graph)的两组样例共 15 份采集、75 次检查符合预测，每种实现每份历史检查一次。

| 样例 | 目标交错 | 逐边翻转 | 最优串行对照 |
| --- | --- | --- | --- |
| 四事务菱形图，RR，先检查 SER | SER 拒绝、SI 接受 | 仅 K1 翻转后 SER 接受，其余四次仍拒绝。SI 均接受 | 改变 1 处读值，顺序 2、3、4、1，两组接受 |
| 五事务双环，RC，先检查 SI | 两组拒绝 | 六个单独翻转在两组下均拒绝 | 改变 2 处读值，顺序 1、2、3、4、5，两组接受 |

另从上轮五会话历史 `39f66f247fb1…` 提取并重新合成，RR 新历史 `d49243adc91d…` 的五条依赖全部对应。SER 组两次拒绝，最优串行对照两次接受。离线枚举三事务的 4,095 种非空有类型边集合，按全部串行顺序和可见提交前缀独立核对最少变化数、SER 和 SI 判定。桌面 Chrome 验证两份 HTML 的 15 个调度切换。后续 RR 实测 16 会话、128 条 RW，每笔事务指向环上随后 8 笔事务。目标历史 SER 拒绝 2 次、SI 接受 3 次，串行对照改变 36 处读值，两组均接受。该上限样例每键仅有一个写者。

### 多写者版本与会话顺序

[版本顺序](guides/run-si-experiment.md#solve-version-and-session-orders)五组样例共 11 份采集、55 次检查符合预测，包含五份固定 WW 的串行对照。每份历史先由 SER 组各检查一次，再冻结重放给 SI 组各一次。

| 样例 | 目标观察 | 串行对照最少改变的读值数 |
| --- | --- | --- |
| version-skew，RR | 三会话六事务，K1 的提交顺序分别为 1→2→4、1→4→2。历史摘要均为 `4d0c1e04b3c9…`，SI 接受，SER 拒绝 | 1 |
| version-lost，RC | 两个写者均读初始版本，SI 和 SER 均拒绝 | 1 |
| version-alternate，RC | 实测 K1 为 3→1，固定该顺序有环。历史允许 1→3，SI 和 SER 均接受 | 1 |
| version-session，RC | 两会话各两笔事务。会话顺序 1→2、读来源 2→3 和反依赖 3→1 构成环，两组均拒绝 | 1 |
| version-independent，RC | 保持上例操作、读写值、事务号和实测 WW 顺序，拆成四个会话，两组均接受 | 0 |

写偏斜原归档、重放、重采各 3 例 6 次 SER 检查，重采历史未变化。由原文本提取不含指定 WW 的约束后重新合成、采集和来源核验通过。独立提交排列和可见前缀枚举复核了 360 组四事务读来源组合。12 个双写者键的 4,096 种组合在离线边界例中仅 2 种满足 RC，所有 SI 和 SER 解释均被排除。未在数据库穷举上限。

**[非等长会话、事务内重复写和共同写者](guides/run-si-experiment.md#variable-sessions-and-repeated-writes)**　2026-12-30，PostgreSQL 16.16、pgJDBC 42.7.2。容器 `isovista:variable-63c8dce` 在先前实测环境中替换为本轮 JDK 11 打包的 JAR。每份采集由 PolySER、SMT_SER 各检查一次，冻结历史交给 PolySI、SMT_SI、Viper 各重放一次。两组共 10 份采集、50 次检查符合预测。

- [3、2、1 笔事务](../examples/plans/version-ragged.json)的三个会话在 RR 下执行。T1 两次写 K1，分别读回 1 和 2，T6 读到最终值 2。两个目标顺序产生同一历史 `557f947fffbc…`，每份 SER 拒绝、SI 接受。固定 WW 的串行对照改变 1 处读值，两组接受。由文本提取再合成，重新采集的目标历史摘要相同，两个 SER 检查器复核通过。
- [三个写者共享 16 个键](../examples/plans/version-shared.json)的逐键排列乘积为 2,821,109,907,456。联合求解得到 6 种可行提交顺序，RC 下全部实测，目标历史摘要均为 `4685b33b5c92…`，SER 和 SI 均拒绝。固定 WW 的串行对照改变 2 处读值，两组均接受。乘积是未考虑共同提交约束时的候选数，未逐个枚举。
- 360 组小型读来源组合的共同写者搜索与独立提交前缀枚举结果一致。Ego 桌面验证两份报告的 10 个调度。未验证任意写后外部读取。
