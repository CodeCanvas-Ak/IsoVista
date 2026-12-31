# IsoVista 历史验证记录

以下是指定部署、版本和输入下的观测。当前入口见[代码地图](../ROADMAP.md)，验收条件见[实施路线图](plans/11-roadmap.md)。早期逐次记录可查 `git show 3fdbd84:docs/validation.md`。

[数据库与负载](#milestones) · [覆盖与调度](#schedules) · [重放、重采与 Web](#delivery) · [检查器与性能](#checkers)

2026-12-30 合并测试分层提交 `652dad8` 后的门禁实测：Linux `isovista-test-env:local`（JDK 11，离线 `isovista-m2` 卷）默认 fast 层 194 项、`-Pslow-tests` 非原生 207 项、`-Pnative-tests` 原生 50 项全部通过且 0 跳过（207 与 50 按 `native` 标签互斥，合计覆盖全部 257 项 JUnit）；严格回归 `total=109 ok=109 skipped=0 mismatch=0 error=0`，`CheckJdbcDrivers` 通过。Windows 后端 unittest 52 项通过、1 项跳过（`ISOVISTA_REAL_CHAIN_IT` 门控的真实链路测试，由 Docker CI 在镜像内开启执行）；实验 unittest 172 项通过；前端单测 13 项、构建、Chromium 浏览器 6 项通过。

2026-12-31 日常开发链路与工程治理实测：统一入口 `scripts/dev.py` 提供 `l0`/`l1`/`l2`/`l3`/`reg`/`build`/`diag`（基于 `ec0d391` 改造）。L0 中位 2.202s；L1 单类 Java 定向 7.33s、跨栈定向 18.17s、47 文件全脏工作区无参 L1 外层 26.23s（预算 <60s）；L2 最终候选树外层 88.80s 全过。JUnit 默认 fast 207 项、`-Pslow-tests` 非原生 220 项（均 0 跳过）、`-Pnative-tests` 原生 50 项（与非原生互斥，非原生加原生合计 270 项、0 跳过）；Python `test_dev` 14 项、`test_check_docs` 14 项、后端 55 项通过 1 项门控跳过、实验 172 项通过；前端单测 16 项、生产构建与 Chromium 6 项通过；`check_docs.py` 22 份文档 675 个链接 0 错误。最终提交树本地 L3 全过：镜像内严格回归 `total=109 ok=109 skipped=0 mismatch=0 error=0`、`ISOVISTA_REAL_CHAIN_IT=1` 真实链路验收通过、Docker 运行镜像 Chromium 冒烟 5 项通过。详细对照与适用边界见下节。

2026-12-31 IsoVista 2.0 **P1 Java 25 单独迁移**实测（P0 已在 `origin/main` 的 `a953f33`；本轮不做 P2 架构重构与 P4 JAR 瘦身/JavaFX 移除）：全链路切换到 Temurin `25.0.5.1+2-LTS`、Maven `3.9.11`、Lombok `1.18.42`，保持 Maven 默认 `maven-compiler-plugin` `3.13.0` 与 `maven.compiler.release=25`；`-cp` 入口显式 `--enable-native-access=ALL-UNNAMED`，`java -jar` 由 shaded manifest `Enable-Native-Access: ALL-UNNAMED` 覆盖，门禁统一用 `JAVA_TOOL_OPTIONS` 加 `--illegal-native-access=deny` 并强制 `skipped=0`。运行镜像保留完整 JDK 25 以支持 `ycsb_scan_conflict.py` 源码模式执行 `ScanConflict.java`。最终候选树 L0、L1（关键路径 49.02s < 60s）、L2 三流、L3（strict `total=109 ok=109 skipped=0 mismatch=0 error=0`、真实链路 IT、Docker Web Chromium 5 项）、全局 deny 下 strict 109/109、H2 与 PostgreSQL 双库 `ScanConflict` 源码模式全部通过；JAR 保持未瘦身 `40.685 MiB`。详细数据、本轮顺带修复的 3 个工程问题及未验证边界见下节。

2026-12-31 IsoVista 2.0 **P2 检查器架构重构**实测（前序 P0 `8ad4315`/`59fc4ac`/`a953f33` 与 P1 `8a592ba` 均已在 `origin/main`）：检查器改为「统一清单（`isovista-checkers.json` 16 项）+ 显式模块工厂（`CheckerFactory`）+ 无状态格式适配器（`HistoryAdapter`）+ 显式内置模块表（`BuiltinCheckerModules`，13 个模块）+ 进程外 `CheckerExtension` SPI」，按「检查器选择键 + 历史格式」经 `CheckerRunner.runSelected` 分派；`runtime`（`jvm`/`native`/`external`）与 `processIsolation`（`never`/`on_timeout`/`always`）独立建模；`Checker` 公共接口收敛为 5 个方法，`IsolatedCheckerConfig` 去除 `instanceof` 改为按键值脱敏。最终候选树 L0（2.545s）、L1 自动路由（20.00s，228 项非原生默认测试 0 跳过）、L2 三流（非原生 255 项 + 原生 50 项 = 305 项 JUnit 全 0 跳过）、`reg --strict` 与本地 L3 全过。详细数据与未验证边界见下节。

2026-12-31 IsoVista 2.0 **P3 分层与运行证据治理**实测（P2 `d2429db` 已在 `origin/main`；本轮不改 JAR 瘦身/JavaFX 移除等 P4 内容）：`Main.runPrepared` 按「计划/导入准备 → 采集与冻结 → 检查编排 → 归档发布」拆分为 [RunPreparer.java](../src/main/java/run/RunPreparer.java)、[RunCollector.java](../src/main/java/run/RunCollector.java)、[CheckOrchestrator.java](../src/main/java/run/CheckOrchestrator.java)、[RunArchiver.java](../src/main/java/run/RunArchiver.java) 四阶段并由 [RunOrchestrator.java](../src/main/java/run/RunOrchestrator.java) 串接，`Main` 收敛为保留 picocli 与全部兼容入口的薄壳；入口生成不可变类型化 [RunConfig.java](../src/main/java/run/RunConfig.java)，旧实现通过 `copyProperties()` 获取独立 `Properties` 副本。因容器离线 m2 无 ArchUnit，依赖架构规则用纯 Java class 常量池类型引用契约测试 [LayeredDependencyArchitectureTest.java](../src/test/java/checker/LayeredDependencyArchitectureTest.java) 实现（非 slow、非 native，显式进入 L1 与 L2）。OOM/超时/失败统一按「可归因证据优先级 1 `oom` → 优先级 2 `timeout` → 优先级 3 `error`」归因并覆盖 Java 隔离 worker、实验脚本与 Web 三侧，同时补齐进程树杀净竞态加固与暂存反例句柄非 GC 清理。最终源码树 L0（2.194s）、L1（关键路径 36.93s，244 项默认非原生 0 跳过）、L2 三流（非原生 275 + 原生 50 = 325 项 JUnit 全 0 跳过）、`reg --strict`（109/109）、本地 L3 与全局 `--illegal-native-access=deny` strict（109/109）全部通过。详细数据、基线测试 PID 1 僵尸根因对照与未验证边界见下节。

2026-12-31 IsoVista 2.0 **P4 工程与性能优化**实测（P0–P3 已在 `origin/main` 的 `5abd7de`；本轮只做 P4，不改变检查器判定算法语义）：在 [pom.xml](../pom.xml) `<resources>` 精确排除六个根目录业务 `.so`（跟踪的 `Dockerfile` 仍将其部署到 `/lib/x86_64-linux-gnu/`），移除 `org.openjfx:javafx-base:11` 并将六处生产引用与测试 `PolySIProbeChecker` 统一迁移至不可变 [Pair.java](../src/main/java/util/Pair.java)；胖包从干净 `5abd7de` 基线的 **42,719,735 B（40.739 MiB）** 降至 **24,344,067 B（23.216 MiB，减少 43.03%）**。新增原子写进度 [RunProgress.java](../src/main/java/util/RunProgress.java) 与游标式有界日志尾读 [run_progress.py](../backend/run_progress.py)，接口暴露 `progress`/`log_tail` 并保持 `metadata.json` 最后发布的终态语义不变；抽出零绘图依赖的 [evidence.py](../scripts/experiments/evidence.py) 并把 `evidence_sha256` 纳入实验续跑指纹（跨版本或旧格式 manifest 拒绝静默 `--resume`，旧档离线分析不受影响）。性能 A/B 全部采用 `isovista:p3-local` 下 `--cpus 2 --memory 3g --memory-swap 3g` 全新 `--rm` 容器、同冻结历史、同资源预算与对称交错 `ABBAABABBAAB`（12 样本、每臂 6 个）：AppCDS 启动 `--list-checkers` 墙钟 **-22.14%**、`Main` 墙钟 **-23.91%**（均 IQR 不重叠，但 `Main` 的 GC 次数/暂停总时长/cgroup 内存峰值也显著偏高、绝对增量小，作为可选 JVM 参数记录、不改默认启动参数）；COH 紧凑对象头在 `si_accept_8k` 大堆负载上使 GC 后堆均值 **-11.72%**、GC 次数 **-15.52%**、GC 暂停总时长 **-18.78%**（均 IQR 不重叠），墙钟 -7.05% IQR 重叠（同样只记为可选参数，默认保持关闭）；减少重复序列化候选 `WorkerInputSnapshot` 虽使 GC 次数 -33.33%，但 `work_wall_ms` 中位仅降 **2.49%**（IQR 不重叠），未达预声明的 **≥3%** 门槛，**已撤回、不并入生产**；正式交错 A/B 未证明 JAR 瘦身有启动墙钟收益（`--list-checkers` +4.99%，IQR 重叠，确定收益在包体积本身）。JDBC 调度线程未经交错对照**未**替换为虚拟线程。最终候选树 L0（首轮 2.758s，文档终态复跑记录见下表）、L1（36.48s）、`reg --strict`（109/109）、L2 三流（非原生 283 + 原生 50 = 333 项 JUnit 全 0 跳过）、本地 L3（strict 109/109、真实链路 IT、Docker Web 5 项含新增进度断言）与全局 deny strict（109/109 零警告）全部通过。详细数据、本轮顺带修复的 2 个 `response_model` 真实 bug 与未验证边界见下节。

## R0 · 证据链止血（2026-12-31）

范围：只修代码身份、脱敏统一、配置冲突可达与结果契约/模型假设；不开 P5.1，不改 `third_party/`，不动 `isovista-dev-audit`、`isovista-perf-bench` 与既有基线镜像 tag（`isovista:p4-local` 实测仍为镜像 ID `sha256:d68b4360abc4cf17a97a85db7604fc9baab80db905f3fd340f4d3e11dfa3553e`，`ENV ISOVISTA_COMMIT=5abd7de...` 原样保留）。重打的运行镜像使用新 tag `isovista:r0-local`。

### 1. 根因与实测证据（修复前复现 → 修复后）

1. **代码身份**：修复前 `BuildInfo` 运行时优先读 `ISOVISTA_COMMIT`/`GIT_COMMIT`/`SOURCE_COMMIT`，其次在进程 CWD 执行 `git rev-parse HEAD`，JAR 内无构建期提交。在 `isovista:p4-local` 实测：默认 `ENV ISOVISTA_COMMIT=5abd7de...` 时 `BuildInfo.revision()` 返回 `5abd7de8bf8440125f4b75c79c32cd66dce8bf6f`（该镜像字节码实为 P4，生产 JAR SHA-256 `6dd996166adbbb01f4c118cc0af1beb586ef574ad5a44bba4acb003341e657ec`），改环境变量为 `1111...1111` 即返回 `1111...1111`；该镜像不含 `git` 二进制，CWD 回退在镜像内恒失败，仅靠 ENV 定代码身份。
   - 修复后构建期写入：Maven 资源过滤把 `${isovista.commit}` 写入 JAR 内 `build-info.properties`（`pom.xml:15,138`、`src/main/build-info/build-info.properties:1`）；`Dockerfile:3-6` 在 `build_jar` 阶段接收 `ARG ISOVISTA_COMMIT` 并传 `-Disovista.commit=${ISOVISTA_COMMIT}`；`scripts/dev.py:655-672` 的容器 Maven 调用自动注入宿主机 `git rev-parse HEAD`。非 Docker 构建（本地/CI checkout 有 `.git`）由 profile `git-build-metadata`（`pom.xml:219` 起）把 `.git/HEAD`、松散 ref 与 `packed-refs` 仅作只读指针打进 `git-build/`，当 `commit=unknown` 时作为构建期快照回退解析。
   - `BuildInfo.revision()`（`src/main/java/util/BuildInfo.java:31,44-110`）只读 JAR/classpath 内 `build-info.properties`（非 `unknown` 且 7–40 位十六进制）或 `git-build/`，删除全部运行时环境变量与运行时 `git rev-parse` 逻辑。新增运行时实测 JAR 哈希 `BuildInfo.jarSha256()`（同文件 `:40,115-144`）及 `run.json` 字段 `jar_sha256`（`RunRecord.java:30`、`RunArchiver.java:54`、`RuntimeDataSerializer.java:156-158`；从解压目录而非 JAR 启动时 `jar_sha256` 为 `null`，不伪造）。
   - 实测（镜像内 `/app/DBTest-1.0-SNAPSHOT-shaded.jar`，SHA-256 **`22a0bf4f12b987329c8919e3d90fbc6fc6cec4ab3cd6d5ab9835dd7125e1b512`**）：JAR 内 `build-info.properties` 为 `commit=eb726614700186133877843c416036d5d93dab6c`（先验收后提交，构建期取当时 HEAD；最终 R0 提交在其后创建，远端 CI 构建经 `github.sha` 传入精确提交）。容器以 `-e ISOVISTA_COMMIT=ffffffffffffffffffffffffffffffffffffffff` 且工作目录 `/tmp` 启动，运行 `BuildInfo.revision()` 仍返回 `eb726614700186133877843c416036d5d93dab6c`，`jarSha256()` 返回 `22a0bf4f...b512`（与 `sha256sum` 完全一致）。无 `-D` 且带 `.git` 的离线 `resources:resources` 用例另测两种回退：分支 ref `feature/r0` 解析为 `a1b2c3d4...c3d4`，detached HEAD 解析为 `b2c3d4e5...d4e5`。JUnit 子进程测试（`R0EvidenceContractTest.java:193`）亦验证伪造 `ISOVISTA_COMMIT`/`GIT_COMMIT` 和指向其他 `.git` 的 CWD 均不改变 `revision()`。
2. **脱敏统一**：修复前 `ConfigSanitizer.withoutSecrets` 只删 `db.password`、只清洗 `db.url`，导致自定义密钥进入归档 `config.properties`（而 worker 端会丢弃）。基线实测 `service.token=SimTokenP0_tok556677` 在 `withoutSecrets` 归档中原样保留，而 `forChecker` worker 配置为 `null`；带用户口令的 `extra.credentialed_url` 同样明文归档。修复后共用 `ConfigSanitizer`（`src/main/java/config/ConfigSanitizer.java:27,41,51,60`）：统一 `SECRET_KEY_MARKERS`（`password/passwd/pwd/secret/token/credential` 不区分大小写子串）与 URL/凭据参数正则；`withoutSecrets` 对归档丢弃所有密钥键名并用同一 `redactCredentials` 清洗所有值的 URL 口令与凭据参数；`IsolatedCheckerConfig.isAllowedProperty`（`IsolatedCheckerConfig.java:198` 起）复用同一 `isSecretKey` 与 `hasUrlCredentials`（worker 传输仍丢弃全部 `db.*`、`jdbc:` 值与含 URL 凭据的值）；`CheckerRunner` 错误归档与日志输出（`CheckerRunner.java:388-392,470,694-706`）经 `redactCredentials` 清洗异常信息中的 URL 口令/凭据参数。标准配置下 `withoutSecrets` 输出与旧规则逐字节一致（实测 `STANDARD_FILTER_IDENTICAL=true hashEq=true`），标准归档的 `config_sha256` 不变。
   - 实测：镜像内真实 `RuntimeDataSerializer` 归档与 `forWorker` 输出 `worker-config.properties`（容器全程设 `ISOVISTA_COMMIT=ffffffff...`）共 7 个文件（`config.properties`、`run.json`、`metadata.json`、`results.yaml`、`output.log` 及 worker 配置文件）扫描 6 个密钥标记（`SimSecretP0_Pass_99182736`、`UrlPass_4455`、`UrlTok_7788`、`SvcToken_55667788`、`CustomPwd_99aa`、`UrlUserInfo_2233`），泄露命中 **0**；归档保留 `db.type`/`db.isolation`/`custom.alpha`，`db.url` 变为 `jdbc:mysql://svc:<redacted>@127.0.0.1:3306/db?token=<redacted>&useSSL=false`（`.properties` 转义冒号/等号为 Properties 原生格式），非密钥键名下的 `service.endpoint` 保留端点且口令变为 `<redacted>`。注意键名本身含 `credential` 子串的 `extra.credentialed_url` 按统一密钥键规则在归档与 worker 两端均被丢弃（两侧一致、无明文）。
3. **配置冲突可达与上下文 fail-closed**：修复前 `forChecker` 先覆盖 `checker.isolation`/`history.type`，`runSelected` 只在之后调 `forWorker`，冲突检查永远看不到原值；`contextOf` 在 `isolation==null` 或异常时直接克隆未过滤原 `config`（基线实测 `forChecker(SERIALIZABLE, history.type=elle)` 静默改为 `SNAPSHOT_ISOLATION`/`text` 后 `forWorker` 接受；`contextOf` 在 `isolation=null` 时返回的 `CheckContext.getConfig()` 含明文 `db.password`）。基线主入口实测：`selectionKey=READ_COMMITTED` 配 `checker.isolation=SNAPSHOT_ISOLATION` 调 `runSelected` 返回 **`status=ACCEPT`**（矛盾配置被吞掉并跑出判定）。
   - 修复后 `forChecker` 先执行 `validateConsistency`（`IsolatedCheckerConfig.java:32-42,141-180`）：原始 `history.type` 非空且不等于目标格式抛 `IllegalArgumentException("Conflicting history.type ...")`；原始 `checker.isolation` 为单值枚举名或目录选择键且解析出的隔离级别与 `resolvedIsolation` 不同抛 `IllegalArgumentException("Conflicting checker.isolation ...")`（`[A, B]`/逗号分隔的多选规格不算单值矛盾，仍逐 entry pin；一致的目录选择键如 `POLYSI+_SNAPSHOT_ISOLATION` 允许并 pin 为枚举名）。`runSelected` 在创建 checker 实例前捕获为配置错误结果（`CheckerRunner.java:115-120`）。`contextOf`（`CheckerRunner.java:229-234`）删除 try/catch 回退克隆原配置的放行分支，统一走只过滤+pin 的 `pinFiltered`（不重复抛冲突，绝不返回含原始密钥的配置）。接入指南 `docs/development/how-to-implement-a-new-checker.md` 与既有测试 `CheckerDispatchContractTest.java:281`（原测试故意传冲突 `SERIALIZABLE` 并期望 pin，现改为一致目录选择键 `POLYSI+_SNAPSHOT_ISOLATION` 继续测 pin，冲突负例由新增测试覆盖）已同步更新。
   - 实测（镜像与单测一致）：主入口 `runSelected` 收到矛盾 `checker.isolation` 返回 `status=ERROR`、`error=checker configuration failed: java.lang.IllegalArgumentException: Conflicting checker.isolation SERIALIZABLE and resolved isolation READ_COMMITTED`，`status` 非判定且 checker 未运行；`history.type=elle` 配 `format=text` 同样返回 `status=ERROR` 且错误含 `Conflicting history.type`。`contextOf` 在 `isolation=null` 和传入冲突键时均返回脱敏配置，`db.password`/`service.token` 为 `null`。
4. **结果契约与模型假设**：`CheckerResult` 类说明与代码对齐（`CheckerResult.java:15-17`）：`durationMs` 为返回前实测墙钟毫秒，跳过路径记录格式/限制检查评估耗时（亚毫秒可四舍五入为 `0 ms`），不再伪造判定耗时；`CheckerResult.skipped` 新增显式时长重载（`:40-58`），`runSelected` 格式不支持跳过（`CheckerRunner.java:79,93-96`）、调用方限制跳过（`:148-154`）和 `execute` 限制跳过（`:388-392`）均写实测耗时。新增 `ModelAssumptions`（`src/main/java/checker/result/ModelAssumptions.java:12-25,29-47`），格式统一为 `<短码>: <文案>`：
   - `text_session_id_renumbered`（所有 `text` 格式结果）：说明 text 导入按首次出现把原 session id 映射为 `0..n-1`（事务 id 不变）；
   - `elle_nonterminal_events_dropped`（所有 `elle` 格式结果）：说明 elle 导入只保留 `:ok`/`:fail`，丢弃在途 `:invoke` 与 `:info` 等非终态事件、忽略 `:time`/`:index` 元数据、`:fail` 记为 aborted 写并分配稠密顺序事务号；
   - `native_text_txn_id_renumbered`（`text` 且检查器为 `NativeSMTChecker` 子类，即走 `TextHistorySerializer.serializeForNative` 的原生 SMT 检查器）：说明原生 SMT text 序列化把非空事务按原事务号升序重编为稠密 `0` 基索引（在途/空操作事务不占号），求解器内事务号可与原始事务号不同。谓词类格式保持原单一假设文案不变（兼容既有精确列表断言）。
   - 实测：`runSelected` 隔离 worker 运行（`SNAPSHOT_ISOLATION`、`timeoutMs=15000`）返回 `status=ACCEPT`、`durationMs=111 ms`、`assumptions` 含 `text_session_id_renumbered: ...`（该运行非原生 SMT 检查器，故无原生重编号短码）；`R0EvidenceContractTest.java:152` 单测分别验证 `SMTCheckerSI`（含 `text_session_id_renumbered` 与 `native_text_txn_id_renumbered`）、`elle`（含 `elle_nonterminal_events_dropped` 文案及 `:invoke`/`:time`）和普通 `text` 的短码与文案，且格式跳过结果 `durationMs` 非负实测。

### 2. 验收数据（按 ROADMAP 影响范围：核心调度/配置/归档 + pom/Dockerfile）

- **L0**：`dev.py l0` 通过，2.042s（docs/links/config 1.593s、java-package-path 0.079s、python-ast 0.060s、git-diff-check 0.309s）；新增/修改文档后复跑通过（见本次提交前记录）。
- **L1**（自建 `--init` 容器 `isovista-r0-dev-init`，离线 Maven）：`dev.py l1 --no-browser` PASS，关键路径 25.52s（预算 <60s）；Java 默认 `mvn test`（不含 `slow`/`native` 标签）257 项 / 47 个测试类，`0` 失败 / `0` 错误 / `0` 跳过；`test_dev`、docs 检查通过。定向 8 类（含 `IsolatedCheckerConfigTest`、`CheckerDispatchContractTest`、`CheckerRunnerIsolationTest`、`LayeredDependencyArchitectureTest` 等）先前单跑 28 项全过。新测试 `R0EvidenceContractTest` 无 `@Tag`，默认 L1 与 L2 均执行（5 项）。
- **L2**（`dev.py l2` 三流并行）：PASS，Java 流 113.17s、关键路径 113.43s。`mvn -Pslow-tests package` 当前 checkout 日志汇总实测 **`Tests run: 288, Failures: 0, Errors: 0, Skipped: 0`**（51 个测试类；该数字与历史交接里 P4 记录的 1423 不同，未手工凑数）；`CheckJdbcDrivers` 通过；`mvn -Pnative-tests test` 实测 **50** 项，0 失败/错误/跳过（日志 `Tests run: 50`）；Python 侧 `test_dev` 25、`test_check_docs` 15、backend 64（跳过 1，与既有基线一致口径记录实测值）、experiments 178、docs 检查全过；前端 unit 9.13s、Vite build 28.08s、Playwright 生产构建浏览器测试 15.15s 全过。
- **`reg --strict`**：`total=109 ok=109 skipped=0 mismatch=0 error=0`（墙钟 75.38s，含 `mvn test-compile`）。
- **本地 L3**（`.local/p1-dl/make_local_dockerfile.py` 基于改后跟踪 `Dockerfile` 生成 USTC 镜像源临时 Dockerfile，构建新 tag `isovista:r0-local`；跟踪的 `Dockerfile` 未改 apt/pip 源）：`dev.py --image isovista:r0-local l3` PASS，总耗时 **103.85s**：镜像内 strict regression `total=109 ok=109 skipped=0 mismatch=0 error=0`（68.81s）、real-chain backend IT（2.92s）、Docker Web Chromium smoke（32.12s）。镜像内 shaded JAR SHA-256 = **`22a0bf4f12b987329c8919e3d90fbc6fc6cec4ab3cd6d5ab9835dd7125e1b512`**。
- **官方源构建与平台边界（R0 后续固化轮已解决重复标注问题，2026-12-31 实测）**：
  - **本机 apt/pypi 网络实测根因**：`apt-get update`（不加镜像源、默认 IPv4/IPv6 栈）连接 `archive.ubuntu.com` 能建立但大索引（如 `jammy/universe` 17.5 MB）下载被限流，50s `timeout` 实测返回 `124` 未完成；而 **pip 官方源可用**（`pip download packaging` 从 `pypi.org` / `files.pythonhosted.org` 实测 **4.63s** 下载成功 140 kB wheel）。因此本地构建慢是 apt 大包/大索引带宽受限，而非 pip 或镜像本身不可用。
  - **本地跟踪 `Dockerfile` 直接构建已实测通过**：跟踪 `Dockerfile` 新增可选 `ARG APT_MIRROR=`（默认空值＝官方源不变，`Docker Image CI` 海外 runner 按默认参数直连官方 apt/pypi 构建验证）；`scripts/dev.py l3` 不带 `--image` 时直接对跟踪 `Dockerfile` 执行 `docker build --build-arg ISOVISTA_COMMIT=... --build-arg APT_MIRROR=mirrors.ustc.edu.cn`（默认 USTC apt，`ISOVISTA_APT_MIRROR=""` 切回官方 apt；pip 保持官方源）。实测镜像 `isovista:l3-20261231-212148`（ID `sha256:50c0f38213167a6cf0735871640d73cb8489803c50aa14e78be89324ae9da849`）`L3 PASS`（总 **427.47s**：镜像内 strict regression **90.88s**、real-chain backend IT **3.99s**、Docker Web Chromium smoke **38.33s**），日志中 apt 源为 `mirrors.ustc.edu.cn`、pip 下载走官方 `files.pythonhosted.org`。不再需要 `.local/p1-dl/Dockerfile.local` 副本。
  - **运行平台边界（替代原每轮重复抄写的「非 Linux/amd64 未验证」）**：项目受支持运行平台明确为 **Linux/amd64 Docker 容器**。实测内置原生库 `libmonosat.so`、`libsmtchecker-si.so`、`libsmtchecker-ser.so`、`libz3.so`、`libminisat_lib_shared_*.so` 全部为 ELF `machine=62`（x86-64），仓库无 Windows `.dll` / macOS `.dylib` 或 ARM64 原生构建产物。非 Linux/amd64（Windows/macOS 裸跑、ARM64 原生加载）属于**支持范围外**，跨平台支持需另行交叉编译原生求解器并扩展 CI 平台矩阵，后续轮次不再将其作为「未验证项」逐轮复述。

### 3. 受影响的已归档产物与结论边界标注

- 受旧 `BuildInfo` 机制影响的历史归档：`run.json` 与 `metadata.json` 的 `code_revision`、Web 运行清单 `git_commit` 可能等于镜像烘焙的 `ENV ISOVISTA_COMMIT` 或运行机进程 CWD 的 HEAD，而非实际执行 JAR 的真实代码提交。已确认的典型条目：
  - `isovista:p2-local` 运行归档（`ISOVISTA_COMMIT=8a592ba`，本文 P2 节「本地 L3 镜像内嵌代码修订号说明」已注明为父提交，字节码为 P2 工作区构建）；
  - `isovista:p3-local` 运行归档（`ISOVISTA_COMMIT=d2429db`，本文 P3 性能节与 P3 复现记录 已注明 A/B 与判定以挂载 JAR 或字节码为准）；
  - `isovista:p4-local` 运行归档（镜像 `ENV ISOVISTA_COMMIT=5abd7de...` 实为 P3 提交，镜像内 JAR SHA-256 `6dd996...`，与 L2 JAR `73382ace...` CRC 全同；历史归档若写 `code_revision=5abd7de...` 即属此类误标，见 P4 分步体积与 L3 镜像构建表记录）；
  - 以及任何在启动 JVM 前外部设置 `ISOVISTA_COMMIT`/`GIT_COMMIT`/`SOURCE_COMMIT` 或从其他 git 目录启动 Java 的旧运行产物。
- **对已有归档结论的影响**：**判定（accept/reject）、反例正确性、求解器约束与性能测量结论均不受影响**——`BuildInfo.revision()` 只写入 `RunRecord.codeRevision`（`run.json`）、`metadata.json` 的 `code_revision` 与 Web 清单 `git_commit` 元数据字段，不参与检查器准入、求解或判定逻辑；`config_sha256` 对标准配置不变，`reg --strict` 109/109 与 strict 镜像内 109/109 均复核通过。**受影响的仅是上述旧产物的代码来源标签**，引用这些旧归档做代码溯源时，应以对应 JAR 字节/SHA-256 与归档内容交叉核对，不能直接采信 `code_revision` 字符串；R0 之后新生成的 `run.json` 同时给出构建期提交与实测 `jar_sha256` 可双重校验。

## 工程与性能优化及验收边界（IsoVista 2.0 P4）

### 五块范围取舍与保护边界核对

| P4 计划项 | 落地实现与验收证据 | 取舍结论 |
| --- | --- | --- |
| 1. JAR 瘦身 | [pom.xml](../pom.xml) `<build><resources>` 仅对 `src/main/resources` 精确 `<exclude>` 六个根目录业务库：`libminisat_lib_shared_ser.so`、`libminisat_lib_shared_si.so`、`libmonosat.so`、`libsmtchecker-ser.so`、`libsmtchecker-si.so`、`libz3.so`。保留六个库的源码位置与运行镜像系统部署路径（跟踪的 `Dockerfile` 第 24 行 `COPY src/main/resources/lib* /lib/x86_64-linux-gnu/` 不变）及 JNA 全部平台 `jnidispatch` 库（包内 26 个齐全）。新增非 slow 契约测试 [PackagedResourcesContractTest.java](../src/test/java/util/PackagedResourcesContractTest.java)（2 项，L1/L2 通过） | **并入生产**（确定收益为包体积 -43.03%，启动墙钟收益未证明） |
| 2. 移除 JavaFX | 六处生产引用（`C4.java`、`C4List.java`、`C4/graph/Graph.java`、`History.java`、`TextHistorySerializer.java`、`ElleMemoryTransport.java`）与测试 `PolySIProbeChecker.java` 全部由 `javafx.util.Pair` 改为 [Pair.java](../src/main/java/util/Pair.java)（`util.Pair`），删除 `pom.xml` 的 `org.openjfx:javafx-base:11`。`Pair` 为 `final` 不可变值对象、`Serializable`（`serialVersionUID=1L`）、允许 null 键值、提供 `of`/`getKey`/`getValue`、`hashCode` 种子 7 两次 `31*r+...`（`(null,null)` 哈希为 6727）、`equals` null 安全、`toString` 为 `key=value`；保留采集期可变模型不动。`PairTest` 与既有 `HistoryLoaderSerializerTest`、`ElleValueSemanticsTest`、C4 回归在 L1/L2 全过 | **并入生产**（源码与 `pom.xml` 中 `javafx` 检索 0 命中；包内 `javafx` 条目 0） |
| 3. Web 进度与前端类型 | Java 侧 [RunProgress.java](../src/main/java/util/RunProgress.java)、[RuntimeStageRecorder.java](../src/main/java/util/RuntimeStageRecorder.java)、[RunOrchestrator.java](../src/main/java/run/RunOrchestrator.java)、[CheckOrchestrator.java](../src/main/java/run/CheckOrchestrator.java)、[RunArchiver.java](../src/main/java/run/RunArchiver.java)：每个任务在 `current/progress.json` 原子更新（写 `.tmp` 后 `ATOMIC_MOVE`、回退 `REPLACE_EXISTING`、`finally` 清 tmp、写方法 `synchronized`、percentage 0–100 两位小数单调不减、总量未知时为 `null`、`stages` 截断保留最近 32 条；`createCSV` 仅在 `progress == null` 时初始化，避免覆盖显式配置的进度路径）。`RunOrchestrator` 在计划准备后设置总工作量 `nBatch*historyNum*(1+checkerUnits)+1`（末尾预留 1 使运行中不提前到 100%），采集与每 checker 循环末推进计数，归档前更新 `Archive` 阶段并 `completeProgress()`，使归档根目录 `progress.json` 为 `{finished:true, stage:"Archive", percentage:100.0}` 并纳入 manifest artifacts；`stdin` 配置与 **`metadata.json` 最后原子发布且 `status` 终态语义均不变**（`RunProgress` 从不写 `metadata.json`）。Python 侧 [run_progress.py](../backend/run_progress.py)、[main.py](../backend/main.py)、[result_store.py](../backend/result_store.py)：`LogTailReader` 按游标增量读（LRU 缓存上限 256 文件，inode/dev 变化或文件缩小识别轮转/截断，单次最多增量读 64 KiB，缓存尾 32 Ki 字符幂等返回字符串，UTF-8 不完整尾字节留到下次完整后再读，`\r\n` 归一），`get_run` 在 `run_lock` 内只取记录引用、**锁外**读 `progress.json`（限 64 KiB 并做结构/数值净化）与日志尾部；`current_log` 签名与行为兼容（改走游标尾读），`percentage` 优先取 `progress.json`（缺失回退旧日志正则并加 `total>0` 防除零）。前端加 devDependency `typescript: 5.9.3`（`build` 仍为 `vite build`），新增 [generate_openapi_types.py](../scripts/generate_openapi_types.py)（支持 `--check`）、`frontend/src/api/openapi-types.d.ts`（已提交且由 backend 测试校验与 FastAPI schema 同步）与 [runProgress.ts](../frontend/src/api/runProgress.ts)（纯 `import type` 可擦除 TS 消费 `RunStatusResponse`/`RunProgressModel`）；[RunList.vue](../frontend/src/features/runs/RunList.vue) 对 Running 且有百分比画 `el-progress`、未知百分比只显示阶段标签，[RunView.vue](../frontend/src/features/runs/RunView.vue) 显示阶段、进度条与限高滚动 `logTail`。C1 工具适配代码 [C1SampleAdapter.java](../src/test/java/c1sample/C1SampleAdapter.java)（168 行）+ [C1SampleExtension.java](../src/test/java/c1sample/C1SampleExtension.java)（18 行）= **186 行 ≤ 200 行**预算 | **并入生产**（顺带修复下述 2 个 `response_model` 真实 bug 并固化回归测试） |
| 4. 实验脚本整理 | 新增 [evidence.py](../scripts/experiments/evidence.py)（不 import `matplotlib`/`analyze`，含 `VERDICTS`/`METRICS`/`STATUSES` 及 `load`/`write_json`/`sha256`/`verify_limits`/`validate_measurement`/`save_csv`/`verify_inputs`/`verify_evidence`/`verify_experiment`/`collect`/`completed`）；重写 [analyze.py](../scripts/experiments/analyze.py) 从 `evidence` 导入并重导出全部原有纯函数/常量（老导入 100% 兼容），`matplotlib` 用 `try/except ImportError` 容错为 `None`：无 matplotlib 时离线分析跳过 SVG 且 `report.md` 不写未生成的 `.svg` 链接，其余 CSV/`report.md` 照常产出，有 matplotlib 时绘图与 CLI 完全不变。[run.py](../scripts/experiments/run.py) 顶层改从 `evidence` 导入（不再 import `analyze`），`plan` 新增 `evidence_sha256`（`evidence.py` 内容哈希），续跑时 `plan != previous` 拒绝一切跨执行版本及缺 `evidence_sha256` 旧格式 manifest 的 `--resume`；运行结束在函数内惰性 `from analyze import analyze`（离线 `analyze(archive)` 不校验 runner 指纹，旧档仍可离线分析）。7 个非绘图模块顶层改为 `from evidence import ...`，`write_json` 语义与原实现逐字节一致，未增删任何 CLI `--flag` | **并入生产**（experiments 178/178 通过，新增 [test_evidence.py](../scripts/experiments/test_evidence.py) 4 项） |
| 5. 性能试验 | 三组计划内 A/B（紧凑对象头、AppCDS、减少重复序列化）全部按同冻结历史、同资源预算、对称交错协议完成，报告墙钟、堆、RSS、GC 与判定；另补充 JAR 瘦身 `--list-checkers` 交错 A/B 与 AppCDS strict 109 一致性验证（详见下节）。**减少重复序列化候选 `WorkerInputSnapshot` 未达预声明门槛，已从生产源码完整撤回**：`CheckRequest.java`、`CheckerRunner.java`、`IsolatedCheckerRunner.java` 恢复至 HEAD 字节，删除 `WorkerInputSnapshot.java` 与其测试，`CheckOrchestrator.java` 相对 HEAD 仅保留一行 `RuntimeStageRecorder.advanceProgress(1);`，候选源码仅归档在本地 gitignored 的 `.local/p4-perf/rejected-snapshot/`。COH 与 AppCDS 均为 JVM 运行时参数，**不改** `run.sh`/`Dockerfile` 默认启动参数；未经交错分布对照，JDBC 调度线程**未**替换为虚拟线程 | **部分采纳**：COH/AppCDS 仅作可选 JVM 参数记录；序列化快照撤回；JDBC 虚拟线程不做 |

保护边界：跟踪的 `Dockerfile`、`scripts/standalone/test-env.Dockerfile`、`third_party/`、`ROADMAP.md`、`Config.java`、`AGENTS.md` **0 改动**（`pom.xml` 仅上述计划内 `<resources>` 排除与删 `javafx-base:11` 改动；未往 `Config.java` 增加任何配置键）。

### Web `response_model` 两个真实 bug 的发现与修复（固化自动回归）

本轮给 `/run/{run_id}` 加 `response_model` 后，用路由自身的 `secure_cloned_response_field or response_field` 调真实 `fastapi.routing.serialize_response` 做端到端序列化实测，发现并修复了两个一旦上线就会造成线上故障的真实 bug（均已写入 [test_run_progress.py](../backend/test_run_progress.py) 的 `test_fastapi_route_response_model_serializes_run_objects_and_none` 等回归测试）：

1. **缺 `from_attributes=True` 导致对 `Run` 实例返回 500**：最初 `RunStatusResponse.model_config` 只有 `ConfigDict(extra="allow")`，实测 `TypeAdapter(Optional[RunStatusResponse]).validate_python(Run实例)` 抛 `ValidationError`（`Input should be a valid dictionary or instance of RunStatusResponse`）——接上 `response_model` 后 `/run/{run_id}` 对 `Run` 对象会 500。改为 `ConfigDict(extra="allow", from_attributes=True)` 后 `Run` 对象与 `None` 均可正常序列化。
2. **Pydantic v2 `extra="allow"` 在 `from_attributes` 下不透传对象额外属性，静默裁剪 11 个详情字段**：只声明 8 个字段（`run_id`/`run_uid`/`status`/`percentage`/`progress`/`log_tail`/`error`/`dir_path`）时，实测 `serialize_response` 输出的键**只剩这 8 个**——`checker_results`、`bugs`、`db_type`、`db_isolation`、`checker_isolation`、`timestamp`、`hist_count`、`bug_count`、`profile_path_list`、`runtime_info_path`、`runtime_stage_path` 全部消失（Pydantic v2 从属性构造模型时不会把对象 `__dict__` 的多余属性放进 `model_extra`），会让前端详情页的 checker 结果表和反例关联变空。修复为在 `RunStatusResponse` 中**显式声明全部 17 个 `Run` 原有属性 + `progress`/`log_tail` 共 19 个字段**（`checker_results`/`bugs` 用 `List[Dict[str, Any]]` 保留嵌套结构），回归测试断言 19 个键全部为输入 `vars(archived)` 的超集且 `checker_results`/`bugs`/`db_type`/`hist_count` 值逐一相等；同时把 `checker_results`、`bugs` 等纳入 OpenAPI schema `properties` 断言。另核实 `/run_list` 未挂 `response_model`，从未发生字段裁剪。修复后 `python scripts/generate_openapi_types.py` 重新生成 `frontend/src/api/openapi-types.d.ts`，`--check` 返回 0，`test_committed_openapi_types_match_fastapi_schemas` 通过。

### 包体积、原生库加载与 JDBC 驱动实测（最终交付 JAR）

- **分步体积与 SHA-256**（干净源码树 `mvn clean package` fat shaded JAR）：
  - 基线提交 `5abd7de` 干净胖包：**42,719,735 B（40.739 MiB）**，SHA-256 `2a0d13f400b873c198bcceee55037f5c6c9ffbf62b83de5f763ffa4bc783d1e1`（A/B 中挂 `/opt/app.jar` 使用）。
  - 仅加 `<resources>` 排除六个 `.so` 的中间阶段包：25,098,920 B（23.936 MiB），较基线 -41.25%（仅作分步记录）。
  - **P4 最终生产胖包**（含进度、最终 `Pair`、瘦身后全部源码，不含序列化快照候选）：**24,344,067 B（23.216 MiB）**，较基线减少 **43.03%**（绝对减少 18,375,668 B）。容器 L2 `mvn -Pslow-tests package` 产物 SHA-256 为 `73382ace75fa22d2155fb5ff6831dd0a971ff2ee9eb9bda454d64bc4be67b19c`；`isovista:p4-local` 镜像内独立 `mvn package` 构建出的 `/app/DBTest-1.0-SNAPSHOT-shaded.jar` 同为 **24,344,067 B**，SHA-256 为 `6dd996166adbbb01f4c118cc0af1beb586ef574ad5a44bba4acb003341e657ec`。将两份 JAR 做 zip 全条目比对：条目集合完全相同、**CRC 不同条目数 = 0**（所有条目字节逐一一致，文件 SHA 差异仅来自独立构建的 zip 时间戳）。瘦身 A/B 的 B 臂即使用 L2 构建的这份 `24,344,067 B` 最终 JAR。 **R0 勘误补充**：上述 `isovista:p4-local` 镜像烘焙的 `ENV ISOVISTA_COMMIT` 为 P3 旧值 `5abd7de...`，由其直接产生且未挂载外部 JAR 的旧 `run.json.code_revision` 同样误记为 `5abd7de...`（不影响判定/反例结论，详见前文 R0 节）。
- **包内容清单与类加载验证**（在 `isovista:p4-local` 镜像内直接对 `/app/DBTest-1.0-SNAPSHOT-shaded.jar` 实测）：根目录 `.so` 条目 **0** 个、含 `javafx` 条目 **0** 个、JNA `jnidispatch` 平台二进制 **26** 个、`WorkerInputSnapshot` 类 **0** 个、`util/Pair.class` 与 `util/RunProgress.class` 均在；`Class.forName("javafx.util.Pair")` 按预期抛 `ClassNotFoundException`。
- **原生库实际加载位置（非 JNA 从 JAR 解压回退）**：在同一 JVM 中执行 `System.loadLibrary("monosat")` 与 JNA `Native.load("smtchecker-si", Library.class)` 均成功（`Native.load` 返回非空句柄），读取 `/proc/self/maps` 确认两个库映射自系统目录 **`/usr/lib/x86_64-linux-gnu/libmonosat.so`** 与 **`/usr/lib/x86_64-linux-gnu/libsmtchecker-si.so`**（`/lib/x86_64-linux-gnu` 为指向 `/usr/lib/x86_64-linux-gnu` 的系统路径），没有出现 `/tmp/jna-...` 的 JAR 内嵌 `.so` 解压映射。Linux 下 `-Pnative-tests`（MonoSAT 等）50 项在 `--illegal-native-access=deny` 下全过，L3 镜像内 strict 109 全过亦覆盖 MonoSAT、SMT（`libsmtchecker-si`）、Viper、Elle 外部工具真实执行。
- **JDBC 驱动发现**：`DriverManager.getDrivers()` 实测返回四个驱动：`com.mysql.cj.jdbc.Driver`、`org.postgresql.Driver`、`org.mariadb.jdbc.Driver`、`org.h2.Driver`，四个 `Driver` 类 `Class.forName` 全部成功（与 L2 `CheckJdbcDrivers` 1.22s 通过一致）。**边界：这里只验证了驱动类加载与 `DriverManager` 可发现性，不等于真实数据库实例连接。**
- **非 Docker Linux 部署边界**：六个 `.so` 为 Linux ELF 文件。在 Docker 运行镜像中它们由 `Dockerfile` 固定放进 `/lib/x86_64-linux-gnu/`（已实测加载）；但若脱离 Docker 在普通 Linux 主机上直接运行瘦身后 JAR，且系统库搜索路径（`LD_LIBRARY_PATH`/`java.library.path`）中未部署这六个 `.so`，以前 JNA 可从 classpath JAR 解压回退的途径已不再存在，必须显式部署这六个库或配置库路径。非本机 Linux/amd64 平台的原生库构建与加载产物**未验证**。

### 性能 A/B 统一协议与五组正式结果

**公共预声明与执行协议**：
- 运行环境：同一镜像 `isovista:p3-local`（Temurin `25.0.5.1`、自带 JDK 25 完整编译能力、`LD_LIBRARY_PATH=/lib/x86_64-linux-gnu`、Python 3.10、cgroup v1、`libmonosat.so`/`libsmtchecker-*.so` 在系统库目录）。注意 `isovista:p3-local` 的 `ISOVISTA_COMMIT` 元数据是旧构建值 `d2429db`，A/B 一律通过只读挂载外部 JAR 到固定路径 `/opt/app.jar` 运行，代码身份以挂载 JAR 的字节/SHA-256 为准（两臂使用完全相同的 classpath 字符串 `/opt/app.jar`）。
- 资源预算：全部样本统一 `docker run --rm --init --network none --cpus 2 --memory 3g --memory-swap 3g`（关 swap），每样本全新容器。实测 cgroup 限额：`memory.limit_in_bytes=3221225472`、`memory.memsw.limit_in_bytes=3221225472`、`cpu.cfs_quota_us=200000`、`cpu.cfs_period_us=100000`；每样本驱动均记录并核对 `limits` 完全一致（`budgets_identical=True`）。
- 交错设计：固定序列 `PATTERN = A,B,B,A,A,B,A,B,B,A,A,B`（12 样本，每臂 6 个），实测 `actual_order` 与 `pattern` 逐字符一致（`ABBAABABBAAB`）。
- 采集方法：容器内 Python 驱动以 `fork`+`execvpe`+`setsid` 启动 Java，stdout/stderr 重定向到文件（不占驱动 stdout），父进程每 4 ms 轮询子进程 `VmHWM` 并用 `os.wait4(..., WNOHANG)` 收取精确内核峰值 RSS（`ru_maxrss`）及退出码，超时整组 `killpg(SIGKILL)`；同时采集 cgroup `memory.max_usage_in_bytes` 峰值、GC 日志（`-Xlog:gc,gc+heap=info`）暂停次数/暂停总时长/GC 后堆占用，以及业务侧 `BENCH_JSON`（`work_wall_ms`、`heap_pool_peak_sum_bytes` 等）与判定序列。IQR（25%–75%，inclusive quantiles）关系同时判定 `B.q3 < A.q1`（B 显著更低）和 `B.q1 > A.q3`（B 显著更高），下表「IQR 关系」列标出方向。

五组 A/B 全部 `budgets_identical=True`、两臂 `exit_codes={A:[0], B:[0]}`、样本超时数均为 **0**。以下各表数值为中位数（方括号内为 `[Q1, Q3]`，括号内为 `min..max`；每格 `A → B`）。

#### （a）AppCDS A/B：`--list-checkers` 纯启动与 `Main` 检查负载

- **A 臂口径**：未指定 `-XX:SharedArchiveFile`，使用镜像自带 JDK **默认 CDS 归档**（`-Xlog:class+load=info` 实测 A 臂仍有 1,196 行类从 `shared objects file` 加载，其中非 JDK 应用/依赖类 **0** 行）——因此是「JDK 默认 CDS（无应用类归档） vs 自建动态 AppCDS」，不是「完全无 CDS」。
- **B 臂口径**：指定 `-XX:SharedArchiveFile` 指向预先离线生成的动态归档（`--list-checkers` 用 `app-list.jsa`；`Main` 用 `app-main.jsa`）。B 臂 `shared objects file` 加载行数从 1,196 提升到约 2,020（`--list-checkers`）并覆盖应用类。生成阶段两归档均由对应目标程序以 `-XX:ArchiveClassesAtExit` 正常退出（`exit_code=0`）产出，挂载启动未见归档加载错误。B 臂 JAR 使用 `DBTest-serial-B.jar`（24,347,698 B，SHA `ccbbf7e3...`，与最终包唯一差异是多一个未激活的 `WorkerInputSnapshot.class`——1a 只列检查器、1b `checker.timeout_ms=0` 使快照逻辑完全不触发；终版包在同样的归档映射机制下类加载计数一致）。

- **AppCDS 1a（`Main --list-checkers` 纯启动）**：

| 指标 | A（JDK 默认 CDS）→ B（动态 AppCDS）中位 [Q1, Q3]（min..max） | Δ 中位 | IQR 关系 |
| --- | --- | --- | --- |
| 端到端墙钟 `wall_ms` | 922.93 [888.145, 1011.07]（865.07..1131.25） → **718.57** [686.827, 726.725]（645.07..804.26） | **-22.14%** | B 显著更低（不重叠） |
| 峰值 RSS `ru_maxrss` (KiB) | 84562 [84234, 84752]（84080..84788） → **77968** [77798, 78174]（77772..78300） | **-7.80%** | B 显著更低（不重叠） |
| 4ms 轮询 VmHWM (KiB) | 83064 [82929, 83148] → **76506** [76347, 76623] | **-7.90%** | B 显著更低（不重叠） |
| cgroup 内存峰值 (MB) | 65.91 [65.67, 66.07] → 66.41 [66.29, 66.52] | +0.75%（绝对 +0.50 MB） | B 略高（不重叠，亚 MB 量级） |
| GC 次数 / GC 暂停总时长 (ms) | 1 [1,1] / 3.252 [3.156, 3.604] → **0** [0,0] / **0** [0,0] | -100% | B 显著更低（不重叠） |
| 判定 / 输出一致性 | `--list-checkers` 输出尾部（2,000 字符）在两臂各自 6 个样本内集合大小均为 1，且跨臂集合相等（3,796 B 完整清单在终版挂载探针中亦核实一致） | — | 完全一致，退出码全 0 |

- **AppCDS 1b（`Main` 进程内 `PolySI` 检查冻结 `si-dgraph-reject.txt`）**：负载 155,782 B，SHA-256 `c8f7d05c60dc606a8da0fafe34d5b54991afb5a969f604f4c3f05a43e5b59e53`，`checker.timeout_ms=0`、`profiler.enable=true`，预期判定为 `reject`。

| 指标 | A（JDK 默认 CDS）→ B（动态 AppCDS）中位 [Q1, Q3]（min..max） | Δ 中位 | IQR 关系 |
| --- | --- | --- | --- |
| 端到端墙钟 `wall_ms` | 2540.49 [2516.41, 2602.655]（2423.33..2617.77） → **1933.0** [1894.035, 1973.99]（1840.19..2070.45） | **-23.91%** | B 显著更低（不重叠） |
| 峰值 RSS `ru_maxrss` (KiB) | 151540 [150601, 152554]（149884..152728） → 150702 [150139, 151097]（149444..151352） | -0.55% | 重叠（不显著） |
| cgroup 内存峰值 (MB) | 131.56 [130.50, 132.66] → 146.16 [145.75, 146.75] | **+11.10%**（绝对 +14.60 MB） | B 显著更高（不重叠） |
| GC 后堆占用均值 (MB) | 12.14 [12.14, 12.14]（12.00..12.29） → 19.22 [19.22, 19.52]（18.89..19.62） | **+58.32%**（绝对 +7.08 MB） | B 显著更高（不重叠） |
| GC 后堆占用最大值 (MB) | 26.0 [26.0, 26.0] → 31.5 [31.0, 32.0] | +21.15%（绝对 +5.5 MB） | B 显著更高（不重叠） |
| GC 次数 | 7 [7.0, 7.0]（7..7） → 9 [8.25, 9.0]（8..9） | **+28.57%** | B 显著更高（不重叠） |
| GC 暂停总时长 (ms) | 72.308 [67.465, 80.644]（66.457..97.445） → 104.855 [101.434, 124.504]（78.958..142.335） | **+45.01%**（绝对 +32.55 ms） | B 显著更高（不重叠） |
| 判定与状态一致性 | 两臂 stdout 判定序列均为 `['reject', 'Finished']`（所有样本集合一致，`verdict_all_identical=True`） | — | 完全一致，退出码全 0 |

> 数据方向注记：早期过程记录曾把 `iqr_nonoverlap_b_below_a=false` 误述为「IQR 重叠」，本次直接核对 Q1/Q3 复核出 1b 中 GC 次数、GC 暂停和、GC 后堆占用与 cgroup 内存峰值实为 **B 显著更高（IQR 不重叠）**，在此如实更正并同时报告正反两个方向的数据。就机理而言，AppCDS 预归档使更多类提前就绪，减少了类加载等待，但小堆负载下活对象/类元数据驻留略高、GC 频次轻微增加；1b 中净墙钟节省约 607 ms，远大于多出的约 32.5 ms GC 暂停。

#### （b）紧凑对象头（COH）A/B：大堆 `ACCEPT` 负载 `si_accept_8k`

- 参数核实：Temurin `25.0.5.1` 的 `UseCompactObjectHeaders` **默认为 `false`**（`-XX:+PrintFlagsFinal` 实测 `Default UseCompactObjectHeaders = false`）；用 `-Xlog:arguments` 确认 A 臂 `-XX:-UseCompactObjectHeaders` 与 B 臂 `-XX:+UseCompactObjectHeaders` 均被 JVM 原样接受生效（记录于 `coh-flag-check.json`）。两臂使用同一个 JAR（`timeout_ms=0`），仅 COH 开关不同。
- 冻结负载：`si_accept_8k.txt`，902,090 B（**8,008 txns / 48,480 ops**），SHA-256 `fe23dba9c58655d80bfb6208b422c55673da6a592bc165f1236e884168e7c939`；进程内 `PolySI` 对 `SNAPSHOT_ISOLATION` 判定为 `ACCEPT`（`timeout_ms=0`）。这是校准后确认既有活跃 GC 又能稳定 `ACCEPT` 的大对象堆点（`ru_maxrss` 约 1.1 GiB；更早尝试的 `large_reg` 等小堆点峰值只有几十 MB，COH 无可测效应已弃用）。

| 指标 | A（`-XX:-UseCompactObjectHeaders`）→ B（`-XX:+UseCompactObjectHeaders`）中位 [Q1, Q3]（min..max） | Δ 中位 | IQR 关系 |
| --- | --- | --- | --- |
| 端到端墙钟 `wall_ms` | 15717.72 [13906.3, 16942.91]（13147.43..17400.57） → 14609.65 [13786.562, 14837.005]（13559.5..16618.4） | -7.05% | **重叠**（方向偏快但未达不重叠） |
| Java 堆 GC 后均值 (MB) | 422.915 [416.907, 428.99]（405.6..431.34） → **373.33** [373.002, 383.377]（365.88..392.39） | **-11.72%** | B 显著更低（不重叠） |
| 最大堆池峰值 (MB) | 768.0 [768.0, 768.0] → 768.0 [768.0, 768.0] | 0.0% | 相同（G1 最大堆受 3g 预算约束不变） |
| 峰值 RSS `ru_maxrss` (KiB) | 1133174 [1129619, 1138181]（1129032..1141900） → 1135420 [1132306, 1138999]（1127892..1142048） | +0.20% | 重叠 |
| cgroup 内存峰值 (MB) | 1140.59 [1136.99, 1145.75] → 1143.35 [1140.64, 1146.59] | +0.24% | 重叠（MonoSAT 原生内存占大头） |
| GC 次数 | 58.0 [57.25, 58.75]（55..60） → **49.0** [49.0, 49.75]（47..51） | **-15.52%** | B 显著更低（不重叠） |
| GC 暂停总时长 (ms) | 3278.364 [3136.429, 3550.327]（3098.831..4041.309） → **2662.723** [2632.741, 2930.483]（2554.112..3042.666） | **-18.78%** | B 显著更低（不重叠） |
| 判定与状态一致性 | 两臂 12/12 样本判定均为 `accept`（`verdict_all_identical=True`），无超时 | — | 完全一致，退出码全 0 |

**COH 结论**：COH 对大对象 Java 堆的收缩效果符合对象头缩小的机理预期——GC 后平均存活堆 -11.7%、GC 次数 -15.5%、GC 暂停总时长 -18.8% 均 IQR 不重叠下降，是确定的堆与 GC 收益；但端到端墙钟中位 -7.05% 因求解/调度波动导致 IQR 重叠，不能宣称统计上确定的墙钟收益；进程 RSS 与 cgroup 峰值基本不变（原生求解器内存占主导）。由于 Temurin 25 默认关闭且本轮不改跟踪的启动脚本，**只记录为可选 JVM 参数 `-XX:+UseCompactObjectHeaders` 及其实测适用范围，不改默认配置**。

#### （c）减少重复序列化候选 `WorkerInputSnapshot` A/B —— **未达预声明门槛，撤回不并入生产**

- **预声明采纳准则**：在查看正式 A/B 结果前已定：判定全一致且预算全一致，且 `work_wall_ms` 中位下降 **≥3%**、IQR 不重叠（`B.q3 < A.q1`），且 `wall_ms` 也改善，才并入生产；否则撤回候选生产代码、仅作实验记录。
- **双臂包隔离构造**：为避免把 `RunProgress` 等无关改动混入 A/B，专门用干净源码构建 A、B 两个 fat JAR 并核对 zip CRC：A 包 `DBTest-serial-A.jar`（24,344,061 B，SHA `11f0475f718a193fa21fef59c27a7265591815919cc112995fd9be6c3a5f877a`）仅撤回快照相关代码而保留进度与 `Pair`；B 包 `DBTest-serial-B.jar`（24,347,698 B，SHA `ccbbf7e37889b82e21a0364769abf3178b39a5fadf199c5816386b016f6c5193`）包含 `WorkerInputSnapshot` 候选（每次检查运行预先把规范化输入写一次临时快照供同轮隔离 worker 复用，跑完 `try-with-resources` 清理）。两包 `only_in_A=[]`，B 仅多 `WorkerInputSnapshot.class`，CRC 不同的类仅 `CheckRequest`（含 Builder）、`CheckerRunner`、`IsolatedCheckerRunner`、`CheckOrchestrator`（含匿名内部类），`RunProgress.class` 与 `Pair.class` CRC 完全相同。
- **冻结负载**：`reg_120k.txt`，2,245,298 B（**30,000 txns / 120,000 ops**），SHA-256 `32591b71920ab55e4df8adc11d40f8dcefd8dec2b055ca63ca47ffcc164fdc0a`。配方与 `large_reg` 同构（8 session、400 key、每 txn 4 ops、写值全局唯一，部分读命中未写过的初值触发 `Utils.verifyInternalConsistency` 第 65–67 行快速 `intConflict` 返回 `REJECT`）。配置 `on_timeout` 隔离的四个检查器 `PolySI`、`SMT_SI`、`SMT_SER`、`PolySER`，`checker.timeout_ms=180000`，每次容器内驱动 `BenchSerialDriver` 连跑 `passes=2` 轮 `CheckOrchestrator.verifyHistory`（父 JVM `-Xms256m -Xmx1536m`）。说明：选这个拓扑是因为校准中测过更大 40k 事务走完整 `KnownGraph`/SMT 编码的负载在默认 ~768 MiB 堆下会 `PolySI` OOM、或耗时完全被编码/求解支配而淹没序列化项，快速确定性 `REJECT` 才能把重复序列化占比如实放大到可测区间；因此结论仅外推到「检查计算很快、序列化占比相对可见」的场景。

| 指标 | A（每 checker 各自序列化输入）→ B（快照预序列化共享）中位 [Q1, Q3]（min..max） | Δ 中位 | IQR 关系 |
| --- | --- | --- | --- |
| 核心工作墙钟 `work_wall_ms` | 16707.0 [16586.25, 16836.0]（16523..17768） → 16290.5 [16098.75, 16372.0]（15745..16754） | **-2.49%**（未达 ≥3% 门槛） | B 显著更低（不重叠） |
| 端到端墙钟 `wall_ms` | 18228.31 [18051.238, 18374.415]（17998.93..19355.54） → 17762.3 [17702.298, 17836.245]（17220.59..18265.11） | **-2.56%** | B 显著更低（不重叠） |
| GC 次数 / JMX `gc_count` | 15.0 [15.0, 15.0] → **10.0** [10.0, 10.0] | **-33.33%** | B 显著更低（不重叠） |
| GC 暂停总时长 / JMX `gc_time_ms` | 62.436 ms [58.034, 69.501] / 61.5 ms → **48.275 ms** [45.68, 49.881] / **47.5 ms** | -22.68% / -22.76% | B 显著更低（不重叠） |
| 堆池峰值和 `heap_pool_peak_sum_bytes` | 193084720 [193084720, 193084720] → 193084720 [193084720, 193084720] | 0.0% | 完全相同 |
| GC 后堆均值 (MB) / 最大 (MB) | 19.8 → 19.25 / 21.0 → 21.5 | -2.78% / +2.38% | 均值 B 略低（差 0.55 MB）/ 最大值重叠 |
| 峰值 RSS `ru_maxrss` (KiB) / cgroup 峰值 | 267984 [267519, 268833] → 268992 [268251, 269250] / 430.23 MB → 433.58 MB | +0.38% / +0.78% | 重叠（不显著） |
| 判定、规范化字节与预算一致性 | 两臂 12 样本全部规范化序列化字节均为 **2,125,298 B**（完全一致）；每样本 2 轮 × 4 checker = 8 个结果全部为 `PolySI:REJECT, SMT_SI:REJECT, SMT_SER:REJECT, PolySER:REJECT`（无 ERROR/OOM/timeout），`verdict_all_identical=True` | — | 完全一致，退出码全 0 |

**序列化候选结论（按预声明规则严格执行）**：`work_wall_ms` 中位降幅 **2.49% < 3%**（虽然 IQR 不重叠、GC 次数 -33.3%，但绝对时间只省约 416.5 ms / 2 轮），**不达标，不并入生产，已从源码完整撤回**。物理原因清晰：单次规范化序列化 2.12 MB 历史只需约 70 ms，而单轮 4 个隔离 worker 执行耗时约 8.2 s（两轮共 ~16.3 s），省掉两轮共 6 次重复序列化的理论上限本就只在约 2.5% 量级；为这 0.42 s 在 `CheckOrchestrator`/`IsolatedCheckerRunner`/`CheckRequest` 核心链路增加临时快照文件写入、生命周期清理与重载参数，复杂度与潜在失败面不成比例。撤回后已重新 clean 构建并通过全部 L0/L1/L2/`reg --strict`/L3/deny 验收，终版 JAR 中 `WorkerInputSnapshot` 类为 0 个。

#### （d）补充 A/B：JAR 瘦身对 `--list-checkers` 启动的影响

- A 臂挂载干净基线未瘦身包（42,719,735 B，SHA `2a0d13f4...`），B 臂挂载**终版生产 JAR**（24,344,067 B，SHA `73382ace75fa22d2155fb5ff6831dd0a971ff2ee9eb9bda454d64bc4be67b19c`），两者除 JAR 挂载源外 JVM 参数（无 COH、无自定义 AppCDS，同用 JDK 默认 CDS）与 classpath 完全相同。

| 指标 | A（未瘦身基线包）→ B（终版瘦身包）中位 [Q1, Q3]（min..max） | Δ 中位 | IQR 关系 |
| --- | --- | --- | --- |
| 端到端墙钟 `wall_ms` | 1020.86 [990.025, 1039.043]（944.39..1050.08） → 1071.775 [1024.678, 1135.47]（997.01..1193.52） | +4.99% | **重叠**（不显著） |
| 峰值 RSS `ru_maxrss` (KiB) | 84834 [84711, 85005] → 84374 [84333, 84580] | -0.54%（绝对约 450 KiB） | B 略低（亚 MB 噪声量级） |
| cgroup 内存峰值 (MB) | 66.47 [66.11, 66.73] → 65.93 [65.75, 65.94] | -0.81% | 微小差异 |
| GC 次数 / GC 暂停和 (ms) / GC 后堆均值 | 1 / 3.431 [3.132, 3.969] / 5.0 MB → 1 / 3.436 [3.32, 3.767] / 5.0 MB | ~0% | 重叠（基本不变） |
| 输出与判定一致性 | 两臂共 12 个样本 `--list-checkers` 完整 stdout（3,796 B 检查器列表）**全部逐字节一致**（跨臂集合大小 = 1） | — | 完全一致，退出码全 0 |

**瘦身启动结论**：在严格对称交错协议下，瘦身对 `--list-checkers` 启动墙钟中位 +4.99% 且 IQR 重叠（两臂分布高度重叠），不显著；早期非交错 10 样本小探针看到的 774.5→495.7 ms「变快」属于未交错运行顺序偏差，在正式交错对照下**不复现、不作结论**。JAR 瘦身的确定价值是**包体积与镜像传输/缓存体积减少 43.03%**（40.739 → 23.216 MiB），正符合计划预判「体积下降不能推导启动或 RSS 收益」。

#### （e）AppCDS 下的严格回归一致性（109 例固定历史）与虚拟线程取舍

- **AppCDS strict 109 一致性**：针对终版生产 JAR（通过 `/opt/app.jar` 挂载，放在 `isovista:p3-local` 的 `/app` 工作目录下，环境 `ISOVISTA_ROOT=/app`、`PYTHONHASHSEED=1`，命令为 `java --enable-native-access=ALL-UNNAMED ... regression.RegressionSuite --strict`）依次执行三次：① 训练生成动态归档 `-XX:ArchiveClassesAtExit=/cds/strict.jsa`（产出归档 **12,369,920 B**，SHA-256 `ea19f281e941adfcfcabd7d342b6f32005a85e3e4b4a43b623fbee5561982898`）；② 无自定义归档基线；③ `-XX:SharedArchiveFile=/cds/strict.jsa`。三次运行 **均 `exit_code=0`** 且汇总行完全一致：**`total=109 ok=109 skipped=0 mismatch=0 error=0`**；`with_cds` 完整 stdout 解析出的 **109 行**结果 outcome 全为 `ok` 且每行 `expected == actual`，无自定义归档与 `with_cds` 汇总字典相等。
  - 顺带非交错单次观测（仅作背景记录、非性能结论）：无自定义归档墙钟 128,783.3 ms / RSS 484,396 KiB，挂载 `strict.jsa` 墙钟 128,914.84 ms / RSS 488,600 KiB（strict 大头在求解与外部工具，类加载收益占比小）。机制核验（`Main --list-checkers` 加 `-Xlog:class+load=info`）确认挂载 `strict.jsa` 时有 **531** 个非 JDK 类从 `shared objects file` 加载（不挂载自定义归档时为 **0** 个，总共享归档加载行 1,196 → 1,910），归档类映射确实生效。
  - 如实记录的 JDK 25 CDS 提示：命令行携带 `--enable-native-access=ALL-UNNAMED` 运行上述 strict 归档时，JVM 启动打印非致命 `[cds]` 提示 `Mismatched values for property jdk.module.enable.native.access: ALL-UNNAMED specified during runtime but not during dump time` 与 `Disabling optimized module handling`（试加 `-Djdk.module.enable.native.access=ALL-UNNAMED` 亦同样出现，属 Temurin 25 对该参数在 CDS 存盘属性上的处理行为）。该提示只关闭归档的模块路径优化，而 IsoVista 使用 `-cp` classpath（531 个非 JDK 类实测仍从归档加载），不影响判定正确性（strict 109/109 全过）。1a/1b 正式 A/B 使用的 `app-list.jsa`/`app-main.jsa` 挂载 `--list-checkers` 输出跨臂一致（1a 两臂 `stdout_tail` 逐字节相等）。
- **JDBC 调度线程不改虚拟线程**：计划要求「未经交错分布对照不替换 JDBC 调度线程」。本轮没有针对 JDBC 采集/调度链路的冻结负载交错 A/B 证据，**明确不做** JDBC 虚拟线程替换，保持现有 JDBC 采集线程模型不变。

### L0–L3、严格回归与全局 deny 最终实测

测试环境：宿主 Windows PowerShell 7 + 仓库 `.venv`（Python 3.12，含 `fastapi`/`pydantic`/`yaml`/`matplotlib`，未装 `pytest`）；宿主离线 `~/.m2` 缺 `surefire-junit-platform:3.5.4` provider，故**所有 JUnit 均在 Linux `--init` 容器 `isovista-p4-dev-init`**（镜像 `isovista-test-env:local`、Temurin `25.0.5.1`、卷 `isovista-m2:/root/.m2`、`JAVA_TOOL_OPTIONS=-Djava.library.path=/lib/x86_64-linux-gnu -Dfile.encoding=UTF-8`、PID 1 `docker-init`）执行。所有 `dev.py` 调用均在 `--backend container --container isovista-p4-dev-init`（L0 为宿主静态检查、L3 指定 `--image isovista:p4-local`）下运行，全局参数在子命令前。进 L1 前已先执行容器 `mvn -o -B clean` 并通过 `dev.py` 全量同步确认无残留候选源码（`WorkerInputSnapshot.java` 在容器内确认不存在）。

| 层级 / 检查项 | 命令或入口 | 实测墙钟 | 实测结果（发现数 / 跳过数 / 失败数） |
| --- | --- | --- | --- |
| L0 静态门禁（终态源码暂存后） | `python scripts/dev.py l0`（新增文件与 P4 文档均已 `git add`） | 首轮 **2.758s**，含 P4 文档终态复跑观测 **2.025s / 2.124s**（全部一次 `<5s` PASS） | 各轮 `rc=0`；首轮 `docs-links-config` 2.189s、`java-package-path` 0.087s、`python-ast` 0.082s、`git-diff-check` 0.399s，含文档终态轮 `docs-links-config` 1.559s / 1.653s（`java-package-path` 0.074s / 0.079s、`python-ast` 0.061s / 0.062s、`git-diff-check` 0.330s / 0.330s），全部 `ok`；终态 `check_docs.py` 检查 **22 份文档、734 个链接、0 错误**；跟踪的 `Dockerfile`、`test-env.Dockerfile`、`third_party/`、`ROADMAP.md`、`Config.java` 均 **0 改动** |
| 宿主定向补充测试 | `python -B -m unittest discover -s backend`；`python -B scripts/generate_openapi_types.py --check`；`npm run test:unit`；`npm run build` | backend 6.452s；前端单测 2.596s；Vite 20.16s | backend **`Ran 64 tests ... OK (skipped=1)`**（63 通过 + 1 项 `ISOVISTA_REAL_CHAIN_IT` 门控跳过，该测试在下方 L3 镜像内开启并通过）；OpenAPI `--check` 返回 0；前端单测 **20/20 通过**（含新增 `runProgress.test.js` 4 项：OpenAPI `.d.ts` 与 `runProgress.ts` 经 `typescript.createProgram` `strict`/`noEmit` 类型检查，以及内存错误代码触发 TS2322 的负面对照）；生产构建 `✓ built` |
| L1 自动路由（`--no-browser`） | `dev.py --backend container --container isovista-p4-dev-init l1 --no-browser` | **并行关键路径 36.48s**（预算 `<60s`，外层墙钟 37.31s；Java 流 36.48s、Python 流 32.23s、前端流 6.14s） | Java 默认非原生 `mvn test` **252 项、0 失败、0 错误、0 跳过**（32.35s，46 个报告文件；较 P3 的 244 项净增 8 项 = `PackagedResourcesContractTest` 2 + `PairTest` 2 + `RunProgressTest` 3 + `RunOrchestratorProgressTest` 1）；Python backend、experiments 与前端单测流全部 `PASS` |
| `reg --strict`（容器薄 classpath） | `dev.py --backend container --container isovista-p4-dev-init reg --strict` | 单次 **79.94s**（`rc=0`） | **`total=109 ok=109 skipped=0 mismatch=0 error=0`**（109 行逐例 `ok`） |
| L2 合并前全量门禁（3 流并行） | `dev.py --backend container --container isovista-p4-dev-init l2` | Java 流 **120.13s**、Python 流 **37.56s**、前端流 **51.64s**，外层总墙钟 **120.47s**（三流全 `PASS`，`rc=0`） | Java：`-Pslow-tests package` **283 项、0 失败、0 错误、0 跳过**（67.05s，50 个报告文件；P3 275 项 + 8 项新增非 slow = 283，本轮新增代码无新增 slow 测试），`CheckJdbcDrivers`（瘦身后 shaded JAR）**1.22s 通过**（4 驱动），`-Pnative-tests test`（`JAVA_TOOL_OPTIONS` 含 `--illegal-native-access=deny` 且强制 `skipped=0`）**50 项、0 失败、0 错误、0 跳过**（47.91s，8 个报告文件）。非原生 283 与原生 50 按 `native` 标签互斥，合计 **333 项 JUnit、0 跳过**（P3 为 275+50=325）。Python：`test_dev` **25/25**（0 跳过）、`test_check_docs` **15/15**（0 跳过）、docs & links & examples 0 错误、backend `Ran 64 tests ... OK (skipped=1)`、experiments **`Ran 178 tests OK`**（0 跳过，P3 为 174 + `test_evidence.py` 4 项）。前端：单测 **20/20**、Vite 构建（25.62s）通过、生产预览 Playwright **`6 passed (15.1s)`**（步骤 17.28s；`npm ci` 判定复用依赖 `reused=True`） |
| 本地 L3 运行镜像验收 | 先 `python .local/p1-dl/make_local_dockerfile.py`（逐行比对唯一差异为 apt 换 USTC 源并 `Acquire::ForceIPv4 "true"`、pip 加 `-i https://mirrors.ustc.edu.cn/pypi/simple`）构建 `docker build -f .local/p1-dl/Dockerfile.local --build-arg ISOVISTA_COMMIT=<父SHA> -t isovista:p4-local .`，再 `python scripts/dev.py --image isovista:p4-local l3` | 镜像构建热缓存完成（`mvn package` 16.20s、前端 `vite build` 10.45s、`npm ci` 20s）；L3 内层总墙钟 **108.35s**（外层 108.68s，`rc=0`） | 镜像内 strict 回归 **72.24s** `ok`（日志核实 `total=109 ok=109 skipped=0 mismatch=0 error=0`）；`ISOVISTA_REAL_CHAIN_IT=1` 真实链路 `backend.test_real_chain` **3.05s** `ok`（`Ran 1 test in 2.111s OK`，真实 Dgraph SI 反例采集与校验，确认镜像内 H2/PostgreSQL/Dgraph 链路及隔离原生库加载不受瘦身影响）；Docker 运行镜像 Web Chromium 冒烟 **33.06s**：**`5 passed (29.4s)`**（含 `history-upload.spec.js` 新增的 Finished 归档 `run.progress` match `{finished:true, stage:'Archive', percentage:100}` 与 `run.log_tail` 为非空字符串断言，端到端验证 `/run/{run_id}` 带 `response_model` 返回 200 且完整字段不丢；临时 Web 容器已自清理）。镜像 ID `sha256:d68b4360abc4cf17a97a85db7604fc9baab80db905f3fd340f4d3e11dfa3553e` |
| 全局 `--illegal-native-access=deny` strict | `docker run --rm --init -e PYTHONHASHSEED=1 -e JAVA_TOOL_OPTIONS=--illegal-native-access=deny isovista:p4-local java --enable-native-access=ALL-UNNAMED -cp DBTest-1.0-SNAPSHOT-shaded.jar regression.RegressionSuite --strict` | `rc=0` | **`total=109 ok=109 skipped=0 mismatch=0 error=0`**；完整输出检索 `WARNING`/`restricted`/`IllegalCaller`/`unavailable` **0 命中** |

### 未验证项与环境边界（如实声明）

- **MySQL、MariaDB、Oracle 真实服务实例连接：未验证。** Java 25 下仅验证了 4 个 JDBC 驱动类可加载、`DriverManager` 可发现（L2 `CheckJdbcDrivers` 同口径）；真实数据库连接实测只覆盖 H2 与 PostgreSQL（回归/L2/测试覆盖），L3 真实链路另覆盖 Dgraph SI。
- **非本机 Linux/amd64 的原生库构建产物与运行加载：未验证。** 且瘦身后 JAR 不再内嵌六个业务 `.so`：非 Docker 的 Linux 主机若未把六个库部署到系统搜索路径（或显式设置 `LD_LIBRARY_PATH`/`java.library.path`），将不再享有 JNA 从 classpath JAR 解压回退这六个库的能力（JNA 自身的 `jnidispatch` 平台库仍完整保留在 JAR 内）。
- **本机直连官方源从零构建未改源 `Dockerfile`：未在本机做（官方源直连超时）。** 本地 L3 使用 `.local/p1-dl/Dockerfile.local` 构建（已逐行核对唯一差异是 apt/pip 换 USTC 镜像源及强制 IPv4）；跟踪的 `Dockerfile`、`scripts/standalone/test-env.Dockerfile`、`third_party/` 在 P4 **零改动**（`pom.xml` 因瘦身与移除 JavaFX 有计划内改动）。本地 `isovista:p4-local` 的 `ISOVISTA_COMMIT` 元数据为父提交 `5abd7de8bf8440125f4b75c79c32cd66dce8bf6f`（镜像构建于 P4 提交前），被测字节码为 P4 最终源码全新 clean 构建产物（zip 条目 CRC 与 L2 产物 100% 一致）；最终提交在**未改源** `Dockerfile` 下的从零构建与 strict 由远端干净 runner 的 `Docker Image CI` 与 `CI` 覆盖（以推送后实际远端运行结果为准）。
- **内核强杀在 Java 单进程层的归因边界（P3 设计边界，P4 未改动）：** 若内核 cgroup OOM killer 直接 SIGKILL worker 且 worker 来不及写私有 OOM 标记，Java `IsolatedCheckerRunner` 单独观察会保守落 `error`（不猜 OOM）；在实验脚本 `run.py` 层可凭独占作业容器的 `OOMKilled`/`oom_kill` 增量归回 `oom`。
- **性能结论适用范围与未做事项：** 五组 A/B 均为 `n=6`/臂、`--cpus=2 --memory=3g` 单容器顺序执行的冻结负载观测，不外推到其它规模/预算；COH 仅在 Java 堆占用与 GC 上观察到 IQR 不重叠改善（墙钟 IQR 重叠），AppCDS 在 `Main` 负载上存在 GC 次数/暂停和与峰值内存的小幅确定上升，因此二者**只作为可选 JVM 参数记录、不改默认运行参数**；序列化快照候选未达门槛已撤回；未经交错对照未替换 JDBC 调度线程为虚拟线程；未引入 JNI 常驻进程池或全局 JAR 重排（只排除六个指定 `.so`）。
- **本机测试执行边界：** 宿主离线 `~/.m2` 缺 `surefire-junit-platform:3.5.4` provider，宿主离线 `mvn test` 跑不了，所有 JUnit 均在 Linux `--init` 容器 `isovista-p4-dev-init` 执行；宿主 `.venv` 无 `pytest`，Python 测试全部走 `python -m unittest`。L0 首轮 2.758s 及含 P4 文档终态复跑 2.025s / 2.124s 均远低于 5s 预算（若后续因宿主瞬时磁盘 I/O 抖动出现单项全 `ok` 但总墙钟超 5s，按项目惯例如实记录并间隔复跑，不改弱 `dev.py` 预算）。

## 分层与运行证据治理（IsoVista 2.0 P3）

### 四块范围落地与保护边界核对

| P3 计划项 | 落地实现与验收证据 | 结论 |
| --- | --- | --- |
| 1. 拆分 `Main.runPrepared` 为四阶段职责 | 薄 [Main.java](../src/main/java/Main.java) 保留全部 picocli 选项、`run(...)` 兼容签名及包私有静态辅助委托（委托至 `RunArtifacts`）；四阶段为计划/导入准备（`RunPreparer.prepare`：解析 `checker.isolation` 选择键、`validateStartupBindings`、批量 `PlanBatch` 与 `--skip-generation` 快照及 `historySourceSha256`）、采集与冻结（`RunCollector.captureOrImport`：每批每份生成/导入采集后立即冻结输入并记录 `history_sha256`）、检查编排（`CheckOrchestrator.verifyHistory`：`--collect-only` 首行直接返回原 `bugCount`，**只采集无判定**；正常路径经 `CheckerRunner.runSelected(CheckRequest)` 分派）、归档发布（`RunArchiver.publish` → [RuntimeDataSerializer.java](../src/main/java/run/RuntimeDataSerializer.java) `outputToPath` 先移动 `current/` 文件并写 `config.properties`、`results.yaml`、`run.json`，**最后**在 `publishMetadata` 写同目录 `metadata-*.tmp` 后 `ATOMIC_MOVE`（回退 `REPLACE_EXISTING`）原子替换 `metadata.json` 并 `finally` 删除残留临时文件）。`MainTest` **9/9** 原样通过，L3 真实链路 IT 与 Docker Web 冒烟端到端验证归档读取 | 通过 |
| 2. 入口类型化不可变 `RunConfig` 与兼容副本 | [RunConfig.java](../src/main/java/run/RunConfig.java) 仅在 `from(Properties, collectOnly, schedule, noTrace)` 入口做一次快照（内部深拷贝键值表），所有字段 `private final`、不暴露内部 `Properties` 引用，`getCheckerSelections()` 返回 `List.copyOf`；`copyProperties()` 每次返回独立可变 `Properties` 供旧采集器、批量 `spec.applyTo` 与检查器使用，`withOverrides` 返回新不可变快照；`--collect-only` 下 `checkerSelections` 为空、`checkerTimeoutMs=0` 且不要求 `checker.isolation` 存在，非 `collectOnly` 缺失 `checker.isolation` 立即抛含 `checker.isolation` 的 `IllegalArgumentException`（[RunConfigTest.java](../src/test/java/run/RunConfigTest.java) 4/4 通过） | 通过 |
| 3. 定向依赖架构规则，显式进入 L1 与 L2 | 离线 `isovista-m2` 不含 ArchUnit 依赖且不可联网拉取，按计划在 [LayeredDependencyArchitectureTest.java](../src/test/java/checker/LayeredDependencyArchitectureTest.java) 用纯 Java `DataInputStream`/字节缓冲解析 `.class` 常量池 `CONSTANT_Class` 与方法/字段/泛型描述符中的 `Lpkg/...;` 引用（不派生外部子进程，单轮全类实测 **0.122–0.138s**），不依赖反射加载不触发算法类初始化。四条规则：① `history` 根包（非递归，39 个类，排除 `history/loader/`）常量池不引用 `generator/`、`history/loader/`、`workload/`、`collector/`、`checker/`；② `util`（递归）不引用具体算法子包（`checker/C4/`、`PolySI/`、`VeriStrong_SER/`、`VeriStrong_SI/`、`Viper/`、`elle/`，动态列出 `checker/` 下除 `result` 外的子目录，至少校验 ≥5 个防止空集假绿）且不引用 `run/` 归档包（**允许** `ConfigParser` 引用组装 API `checker.CheckerCatalog`/`IsolationLevel` 与 `HistoryLoaderFactory` 引用加载器，不误伤组装关系），并锁定 `AnomalyInterpreter` 已迁至 [AnomalyInterpreter.java](../src/main/java/checker/PolySI/verifier/AnomalyInterpreter.java)、`RunRecord`/`RuntimeDataSerializer` 已迁至 `run` 包；③ `Main`、`run/*.class`、`CheckerRunner`、`IsolatedCheckerRunner`、`CheckRequest` 与通用场景分派 `workload.PredicateType` 均不引用任何具体算法子包类型（允许引用通用 `CheckerCatalog`/`CheckerResult`/`checker` 接口、`generator` 与 `collector` 组装类）；④ 测试类与所有测试方法均**无任何 `@Tag`**（默认 surefire `excludedGroups=native,slow` 跑它，L2 `-Pslow-tests` `excludedGroups=native` 也跑它）。`scripts/dev.py` 的 `plan_l1` 在存在该测试类且变更触及 `src/main/java/`、`src/test/java/`、`pom.xml` 或 `src/main/resources/` 的**定向 Java L1** 时显式追加 `LayeredDependencyArchitectureTest`（全量非慢速回退本身已包含它），`scripts/test_dev.py` 新增 2 项映射与无标签断言（实测 `test_dev` 25/25 通过）；同时保留 `CheckerArchitectureContractTest` 既有 3 项词法契约。未加全局包无环规则、未改 `isovista.*` 包名、未拆 Maven 模块 | 通过 |
| 4. OOM/超时/失败统一归因与句柄治理 | 见下方三侧优先级矩阵。worker 命令行在 `-cp` 前带 `-Xmx<N>m`（默认 `max(min(parentHeap/2, budget/4, 2048), min(64, max(16, budget/16)))`，`budget` 优先取 cgroup v2 `memory.max`/v1 `limit_in_bytes` 并忽略 `max`/`1L<<60` 哨兵，回退物理内存；系统属性 `isovista.checker.workerMaxHeapMb` 正整数可覆盖）与 `-XX:ErrorFile=<workDir>/hs_err_pid%p.log`，**不加 `ExitOnOutOfMemoryError`**，给父 JVM、原生内存与并发 worker 留空间；`result.json` 改为写 `.tmp` 后原子 move 发布，`readValidWorkerResult` 严格要求非空常规文件、非空 `checker`、且 `status` 属于已知 `CheckerStatus` 枚举（截断/未知/缺失 status 一律视为无效）。`RETAINED_ISOLATED` 暂存反例句柄不再依赖 GC：容量上限 64（超出逐出最旧并 `close`）+ 默认 60s TTL（`isovista.checker.retainedTtlMs` 可调）+ 守护单线程 `RetainedSweeper`（1s 周期清扫，出锁后统一 `close` 删 `workDir`）+ 显式 `CheckerRunner.releaseIsolatedResources(CheckerResult)`；反例归档失败清理残缺 `conflict.dot`、`bugDirectory == null` 不抛 NPE；`InterruptedException`/`OutOfMemoryError`/`Exception` 路径均杀进程树并删除 `workDir`（已发布合法 `REJECT` 保留到关闭或 TTL/显式释放）。计划明确否决的裸 137 判 OOM、`ExitOnOutOfMemoryError`、JNI 常驻池、JDBC 全面虚拟线程、Spring/微服务重写**均未引入** | 通过 |

### 三侧 OOM / 超时 / 失败统一归因矩阵与边界

计划优先级规则：**优先级 1 `oom`**（检查器报告 OOM、worker 专属 OOM 标记/私有 OOM 证据、独占作业容器可归因 OOM kill）→ **优先级 2 `timeout`**（无 OOM 证据但明确触及期限并执行超时处理）→ **优先级 3 `error`**（裸 137、无可靠归因异常退出、缺有效结果，保留退出码诊断）。正常完成已发布的合法 `accept`/`reject` 保留；**共享 cgroup 的 `oom_kill` 增量只记线索、绝不改判**。

| 执行侧 | 归因顺序与已落地证据 | 测试/门禁实测 |
| --- | --- | --- |
| Java 隔离 worker（[IsolatedCheckerRunner.java](../src/main/java/checker/result/IsolatedCheckerRunner.java)、[CheckerRunner.java](../src/main/java/checker/result/CheckerRunner.java)） | 超时杀树后：① 已完整原子发布且 `status` 合法的 `result.json`（截止竞态保留；非 `REJECT` 立即清 `workDir`，`REJECT` 保留到句柄关闭/TTL 释放）→ ② `workerOomEvidence`（`oom.marker`；私有 `hs_err_pid*.log` 头部含 `OutOfMemoryError`/`insufficient memory`——**SIGSEGV 等崩溃头不算 OOM**；`worker.log` 尾部含 `java.lang.OutOfMemoryError`，只记录固定无密标签）→ `OOM` 并立即清 `workDir` → ③ `TIMEOUT`（`error="verification exceeded <ms> ms"`，`stagesMs` 为空，立即清目录）。正常/非零退出后：① 合法 `result.json` 且（`exitValue==0` 或 `status==OOM`）→ 恢复该结果（非零退出写出 OOM 结果也保留 `OOM` 并清目录）→ ② 有私有 worker OOM 证据 → `OOM`（立即清目录）→ ③ `ERROR`，`error` 含退出码（裸 137 含 `"137"`，立即清目录）。worker 内未捕获 `OutOfMemoryError`（含 cause 链搜索）写 `oom.marker` 并尽力原子写出无密 `status=oom` `result.json`（错误文案固定 `"out of memory: isolated worker heap exhausted"` 不回显异常 message）；构造器反射包裹 OOM 与进程内 `CheckerRunner.fail` cause 链 OOM 统一映射 `CheckerStatus.OOM` | `WorkerFailureEvidenceUnitTest` **8/8**（非 slow）、`IsolatedFailureEvidenceTest` **4/4**（`@Tag("slow")`，真实 `-Xmx64m` 堆耗尽与并发子进程）在 L1 与 L2 分别通过且 `skipped=0` |
| 实验脚本（[run.py](../scripts/experiments/run.py)、[measure.sh](../scripts/experiments/measure.sh)） | C2 保留每作业 `docker create ... --init --network none --memory ...` 独立容器与 `start` 在 `docker start -a` 前的冷启动 `wall_ms` 计时。`measure.sh` 在 Java 前后读 cgroup `oom_kill` 差值，遥测写 `/job/usage.next` 各步容错 `|| true` 后原子 `mv` 并 `exit "$status"`（保留 Java 真实退出码，可选计数器缺失写 `oom_counter_available=0` 不触发 `set -e` 覆盖），写整数 `cgroup_exclusive=1`。`classify` 纯函数 4 参签名不变、不修改传入 `usage`：checker `oom` → 独占容器 `state.OOMKilled` → 非共享（`cgroup_exclusive` 非 `0`/`False` 且 `cgroup_shared` 非 `True`）`oom_kill>0` 均归 `oom`；共享 cgroup `oom_kill` 只写 `shared_cgroup_oom_kill_clue` 不改判；随后 `timed_out`/`ExitCode==124`/`checker timeout` → `timeout`（位于 `limits_verified` 之前）；缺计数器记 `oom_counter_missing=True`。`attach_checker_result` **无条件**调用：`read_published_checker` 要求 `metadata.json` 存在且 `status=="Finished"`（Java 最后发布证明归档完整）+ `run.json` 过 `protocol.verify_checker` + `history_source_sha256` 与 `history_source.txt` 摘要均等于冻结输入 sha256，内部捕获异常返回 `(None, reason)` 不外抛；读到合法归档时若当前或 checker 任一方为 `oom` 保持/升为 `oom`，已验证 `accept`/`reject` 在 `completed`/`timeout`/`error`（含 `host_deadline_expired` 截止竞态，记 `deadline_race_verdict_preserved=True`）下保留原判定；读不到合法归档记 `archive_diagnostic` 并仅把原 `completed` 降为 `error`（缺 `run.json` 仍含 `"Java did not publish a run manifest"`），不改判已有 `oom`/`timeout`/`error`。注意 `RUNNER_SHA256` 随脚本改变，跨 runner 哈希 `--resume` 被拒属既有机制，离线 `analyze` 不受影响 | `test_experiment.py` 原 7 项未改 + 新增 2 项（多组 `classify` 矩阵与 `attach_checker_result` + `analyze.validate_measurement` 联测）共 **9/9 OK**；L2 实验套件全量 **174/174**（0 跳过） |
| Web 后端（[backend/main.py](../backend/main.py)） | `_web_oom_evidence` 只认**本 run 私有**证据：`checker_results` 中 `oom`、私有 `work_dir` 非递归 `hs_err_pid*.log` 头部 OOM 字样、私有 `work_dir/current_path/output.log`（默认 `current`）尾部 OOM 栈；不读共享 cgroup、不读 `result_dir` 旧日志、不把 SIGSEGV 算 OOM。`classify_web_failure`：`stop_requested` → `(None, None)`；OOM 证据优先于超时 → `("oom", label)`；`web_timed_out` 属性或 checker `timeout` → `("timeout", ...)`；其余 → `("error", None)`。`record_failed_run` 在 `status=="Failed"` 且未显式传入 `failure_kind` 时自动归因，写入 `metadata` 与 `manifest`（`Stopped` 或无归因时移除 `failure_kind`）；从 `run.json`/`metadata.json` 补齐缺失的 `checker_results` 以保留已完成检查的合法 `accept` 等 verdict；Web `status` 仍严格为 `Finished`/`Failed`/`Stopped`，`metadata["error"] == manifest["error"] == "Java process exited with code N"` 原样保留，`finally` 清理私有 `work_dir` | `backend.test_main` **51/51 OK**（原 48 个测试方法全过，新增 3 个测试方法覆盖裸 137、SIGSEGV `hs_err`+137、OOM `hs_err`+137、私有 `output.log` OOM、timeout+oom 并存归 `oom` 且保留两条结果、`[accept, timeout]`+退出码 9 归 `Failed`/`timeout` 且保留 `accept` 及 `"code 9"` 诊断） |

### 基线隔离测试失败根因复核：容器 PID 1 僵尸误报 vs 真实杀树竞态

- **背景**：此前在默认持久开发容器内跑 `IsolatedCheckerRunnerTest` / `CheckerRunnerIsolationTest` 出现孙进程 5s 内未退出与残留孤儿进程失败。按项目规则**不删除、不改弱任何保护测试**（`IsolatedCheckerRunnerTest` 3 项与 `IsolatedCheckerConfigTest` 5 项相对 HEAD **0 改动**；`CheckerRunnerIsolationTest` 13 项仅因 P3 提取 `history.ElleValue` 与把 `PredicateHistory.load` 移至 `PredicateType.load` 做机械类型名替换，**所有断言一字未改**）。
- **环境根因（容器未加 `--init`）**：无 `--init` 容器 `/proc/1/cmdline` 为 `tail -f /dev/null`，PID 1 不回收孤儿进程。实测失败断言涉及的两个孙进程 PID `27676`、`27904` 在 `ps` 中均为 `PPID=1`、`STAT=Z` 的 `<defunct>` 僵尸（`/proc/3279/status` 显示 `State: Z (zombie)`）；JDK 25 的 `ProcessHandle.isAlive()` 对僵尸进程仍返回 `true`，导致 `assertProcessDies` 轮询 5s 后 `assertFalse(pidAlive(pid))` 误报「孙进程未死」。
- **干净基线对照（未改一行源码）**：自建本次专有 `--init` 容器 `isovista-p3-dev-init`（镜像 `isovista-test-env:local`，挂载 `isovista-m2:/root/.m2`，PID 1 为 `docker-init` 负责回收僵尸）运行**未改源码**基线 `IsolatedCheckerRunnerTest`（3）+ `IsolatedCheckerConfigTest`（5）+ `CheckerRunnerIsolationTest`（13）共 **21/21 通过**；在 `--init` 容器中叠加生产代码改动后同样全部通过。
- **同时确认并修复的真实代码竞态**：原 `RuntimeInfoRecorder.destroyProcessTree` 对流式 `process.descendants()` 直接 `forEach(ProcessHandle::destroyForcibly)` 再杀根进程，流未物化导致先对父 `sh` 发 `SIGKILL` 后枚举子节点，子进程被重托管到 PID 1 而逃逸（容器中实测残留活着的孤儿 `sleep 120` PID `27849`，`PPID=1`）。现 [RuntimeInfoRecorder.java](../src/main/java/util/RuntimeInfoRecorder.java) 先 `descendants().toList()` 物化快照，再杀全部子进程与根进程（并发退出 `RuntimeException` 捕获容错），最后 `onExit().get(5, SECONDS)` 有界等待；`--init` 容器下 L2 全量 325 项 JUnit 0 跳过且无孙进程误报通过。

### 定向依赖架构规则现状边界（为何按包/子包精确限定而非一刀切禁包）

摸底 `target/classes` 常量池确认：`history` 根包 39 个类跨包类型引用仅为 `history` 自身（`javafx.util` 除外）；`util` 仅引用通用目录 `checker/CheckerCatalog`、`checker/IsolationLevel`（在 `ConfigParser`）与 `history/loader`（在 `HistoryLoaderFactory`）；`Main`、`run/*`、`CheckerRunner`、`IsolatedCheckerRunner` 引用的 `checker/` 类型全部为通用接口/模型/`CheckerCatalog`/`checker.result.*`，`PredicateType` 引用 `collector` 与 `generator` 组装类型，对具体算法子包引用均为 0。因此规则 ③ 只禁 6 个具体检查器算法子包类型引用，明确保留组装 API、生成器与采集器引用，既不误伤现有组装关系，又能阻断通用层直接耦合具体检查器实现（未来新增具体检查器子包自动纳入 `concreteCheckerPackages` 禁表，动态防漏）。

### L0–L3 与严格回归最终实测（均在本轮最终 Java 源码树上取得）

测试环境：宿主 Windows PowerShell 7 + Temurin JDK 25 + Maven 3.9.11（宿主 `mvn -o test-compile -DskipTests` 编译通过；宿主离线 `~/.m2` 缺 `surefire-junit-platform:3.5.4` provider，故所有 JUnit 测试在 Linux 容器内执行）；Linux 测试容器为本次自建的 **`--init` 容器 `isovista-p3-dev-init`**（Temurin `25.0.5.1+2-LTS`、镜像 `isovista-test-env:local`、热 `isovista-m2` 卷），`dev.py` 通过 `--backend container --container isovista-p3-dev-init`（全局参数在子命令前）运行。Python 单测统一走 `python -m unittest`（本机 `.venv` Python 3.12.5 未安装 `pytest`）。

| 层级 / 检查项 | 命令或入口 | 实测墙钟 | 实测结果（发现数 / 跳过数 / 失败数） |
| --- | --- | --- | --- |
| L0 静态门禁 | `python scripts/dev.py l0`（暂存新文件后） | **2.194s / 2.816s / 2.741s / 3.990s**（本轮四次 PASS 均 <5s，其中 3.990s 为全部源码、backend 与文档暂存后的终态复跑；曾因宿主磁盘瞬时抖动出现单项检查全 `ok` 但总墙钟 5.17–7.04s 超预算，间隔复跑恢复 <5s） | `rc=0`；`check_docs.py` 在新增源码/测试暂存后检查 **22 份文档、707 个链接、0 错误**；`ROADMAP.md` 移动链接已同步，跟踪的 `Dockerfile`、`scripts/standalone/test-env.Dockerfile`、`third_party/`、`pom.xml`、`Config.java` 均 **0 改动**（新增配置开关全部走系统属性 `isovista.checker.*`，未往 `Config.java` 加键） |
| 定向 L1 显式包含架构测试（专项证明） | `dev.py --backend container --container isovista-p3-dev-init l1 --files src/main/java/run/RunConfig.java --no-browser` | 关键路径 **15.09s**（预算 <60s），`mvn targeted non-native (2)` **11.93s** | 定向只跑 `RunConfigTest` + 自动注入的 `LayeredDependencyArchitectureTest` 共 **2 个测试类 8 项，0 失败、0 错误、0 跳过**（`l1-java-20261231-152323.log` 明确打印两个类的 `Running` 与 `Tests run`），证明架构测试非 slow 非 native 且显式进入定向 L1 |
| L1 全量自动路由（最终源码树，67 个变更文件，无 `--files`） | `dev.py --backend container --container isovista-p3-dev-init l1 --no-browser` | 并行关键路径 **36.93s**（预算 <60s；Java 流 36.93s、Python 流 34.73s） | Java 默认非原生 `mvn test` **244 项、0 失败、0 错误、0 跳过**（21.06s，42 个报告文件；较 P2 的 228 项净增 **16 项** = `LayeredDependencyArchitectureTest` 4 + `RunConfigTest` 4 + `WorkerFailureEvidenceUnitTest` 8）；`java/mvn targeted native (1)` **2 项、0 跳过**（12.03s）；Python `test_dev`、docs check、backend、experiments 全部 PASS |
| `reg --strict`（薄 classpath） | `dev.py --backend container --container isovista-p3-dev-init reg --strict`（`PYTHONHASHSEED=1`） | 单次运行 `rc=0` | **`total=109 ok=109 skipped=0 mismatch=0 error=0`** |
| L2 合并前全量门禁（最终源码树复跑） | `dev.py --backend container --container isovista-p3-dev-init l2` | Java 流 **126.87s**、Python 流 **36.30s**、前端流 **50.03s**，三流全 `PASS`（`rc=0`） | Java：`-Pslow-tests package` **275 项、0 失败、0 错误、0 跳过**（72.37s，46 个报告文件；含非慢速新增 16 项与慢速新增 `IsolatedFailureEvidenceTest` 4 项，共较 P2 的 255 项 +20），`CheckJdbcDrivers` **1.39s**（4 个驱动），`-Pnative-tests test`（`JAVA_TOOL_OPTIONS` 含 `--illegal-native-access=deny`）**50 项、0 失败、0 错误、0 跳过**（49.47s，8 个报告文件）；非原生慢速合集 275 与原生集 50 按 `native` 标签互斥，合计 **325 项 JUnit、0 跳过**（P2 为 255+50=305）。Python：`test_dev` **25/25**（0 跳过）、`test_check_docs` **15/15**（0 跳过）、docs & links 0 错误、backend `Ran 58 tests ... OK (skipped=1)`（即 **57 通过 + 1 项 `ISOVISTA_REAL_CHAIN_IT` 门控跳过**，该门控测试在下方 L3 镜像内开启并通过）、experiments **174/174**（0 跳过）。前端：单测 **16 通过**（1.24s）、Vite 生产构建 `✓ built in 32.68s`、生产预览 Playwright **`6 passed (10.9s)`**（步骤 13.00s） |
| 本地 L3 运行镜像验收（最终源码树重新构建镜像后复跑） | 先用 `.local/p1-dl/Dockerfile.local` 构建 `isovista:p3-local`（热层缓存 build 墙钟 **20.73s**），再 `python scripts/dev.py --image isovista:p3-local l3` | L3 内层总耗时 **111.04s**（`rc=0`） | 镜像内 strict **74.78s**：`total=109 ok=109 skipped=0 mismatch=0 error=0`；`ISOVISTA_REAL_CHAIN_IT=1` 真实链路 `backend.test_real_chain` **3.09s**（`Ran 1 test in 1.961s OK`，真实 Dgraph SI 反例采集与校验）；Docker 运行镜像 Web Chromium 冒烟 **33.17s**（`5 passed (29.5s)`），临时容器自清理。镜像 ID `sha256:363d79dc473db16f152c7e9485595fa4fb099587f1d31501d92c7d516bdb2f55` |
| 全局 deny 严格回归（镜像内全部子进程） | `docker run --rm -e PYTHONHASHSEED=1 -e JAVA_TOOL_OPTIONS=--illegal-native-access=deny isovista:p3-local java --enable-native-access=ALL-UNNAMED -cp DBTest-1.0-SNAPSHOT-shaded.jar regression.RegressionSuite --strict` | 外层墙钟 **75.061s**（`rc=0`） | **`total=109 ok=109 skipped=0 mismatch=0 error=0`**；全日志匹配 `WARNING`/`restricted`/`IllegalCaller`/`unavailable` 行数为 **0**（覆盖 worker `-XX:ErrorFile`/`-Xmx` 新命令行在 deny 下的隔离执行） |

`isovista:p3-local` 内 shaded JAR 为 **42,719,735 字节（40.740 MiB）**，SHA-256 `80c57a2a6e5d411252803046a3c8ff76bbbfcae95b17c47fb75c50e35adcb4c6`，仍含完整 JavaFX 与六个业务 `.so`（JAR 瘦身属于 P4 范围，P3 **未实施、不宣称提速**）。

### 新增测试覆盖与保护断言核对汇总

- 新增 Java 测试类与数量（合计 **24 项新 Java 测试**，全部 `skipped=0` 通过）：
  - 非慢速 20 项：`LayeredDependencyArchitectureTest`（4）、`RunConfigTest`（4）、`WorkerFailureEvidenceUnitTest`（8），位于 L1 默认非原生层（228→244）并同时计入 `-Pslow-tests`；`plan_l1` 定向映射与无 `@Tag` 守护由 `scripts/test_dev.py` 两项新测试覆盖。
  - 慢速 4 项：`IsolatedFailureEvidenceTest`（4，`@Tag("slow")`），仅计入 L2 `-Pslow-tests`（非原生集合因此共净增 16+4=20，255→275）：
    - `bare137IsErrorWhileOomEvidence137IsOomAndHeapExhaustionIsOom`：同一退出码 **137 多证据**对照（裸 137 无证据判 `ERROR` 且诊断含 `137`；`oom_log_then_halt137` 私有 OOM 日志+137 判 `OOM`；真实 `-Xmx64m` `heap_exhaustion` 堆耗尽归 `OOM` 且内存释放后可序列化结果）。
    - `constructorOomInsideWorkerMapsToOomNotGenericError`：worker 内构造器抛 OOM（父进程构造安全，探针 [OomProbeChecker.java](../src/test/java/probetest/OomProbeChecker.java) 不在内置目录且仅 `dedicatedJvm` 下抛错）经反射包裹归 `OOM`。
    - `concurrentOomTimeoutCrashAcceptRejectDoNotMisattributeOrHarmBystander`：并发 **5 个 worker** 同时执行（OOM、超时、crash 137、`accept`、`reject` DOT 拷贝），各自归因互不串扰、caller 的 `bystander` 旁路进程存活不误伤、结束后 `workDir` 零残留（`LIVE_WORK_DIRS` 核对）且 `reject` 反例成功拷出。
    - `retainedRejectHandleExpiresByTtlAndExplicitReleaseWithoutGc`：在**强引用仍存活（未发生 GC）**条件下验证 `RETAINED_ISOLATED` 的 TTL 清扫直接调用包级清扫方法核验与 `releaseIsolatedResources` 显式释放均删除暂存 `workDir`。
- 保护测试状态：`IsolatedCheckerRunnerTest.java` 与 `IsolatedCheckerConfigTest.java` 相对 `HEAD` diff 为空；`CheckerRunnerIsolationTest.java`（13 项）、`MainTest.java`（9 项）、`RuntimeDataSerializerTest.java`（7 项，移至 `run` 包）、`test_experiment.py` 原 7 项、`backend/test_main.py` 原 48 项测试方法断言均未删改弱化，全部实测通过。

### 未验证项与环境边界（如实说明）

1. **真实数据库实例连接范围**：Java 25 下 **MySQL、MariaDB、Oracle 真实服务实例连接：未验证**；本轮 L2 `CheckJdbcDrivers` 仅验证 `org.h2.Driver`、`org.postgresql.Driver`、`com.mysql.cj.jdbc.Driver`、`org.mariadb.jdbc.Driver` 4 个 JDBC 驱动类在 shaded JAR 上可加载。真实数据库连接实测覆盖 **H2、PostgreSQL**（以及 `ScanConflict` 两库路径在既有测试中运行），L3 真实链路 IT 另覆盖 **Dgraph SI**。
2. **原生库跨平台边界**：本轮原生 50 项（JNI MonoSAT、JNA SMT_SI/SMT_SER 在 deny 下 `skipped=0`）与 strict 109 项均在本机 Linux/amd64 容器/镜像的 Java 25 环境实测通过；**非本机 Linux/amd64 的原生库构建产物（如 macOS、Windows 本地原生编译或其他 CPU 架构）未验证**。
3. **本机直连官方源从零构建未改源 `Dockerfile` 未在本机做**：本机直连官方 `archive.ubuntu.com`/`security.ubuntu.com` 与 `pypi.org` 超时；本地 L3 镜像 `isovista:p3-local` 用 `.local/p1-dl/Dockerfile.local` 构建，经 `git diff --no-index Dockerfile .local/p1-dl/Dockerfile.local` 核对唯一差异为：apt 源替换为 `mirrors.ustc.edu.cn` 并强制 IPv4、pip 索引换为 `https://mirrors.ustc.edu.cn/pypi/simple`（包列表、MonoSAT `cmake` 编译、层顺序完全一致）。跟踪的 `Dockerfile` 与 `scripts/standalone/test-env.Dockerfile` 在 P3 **零改动**，未改源 `Dockerfile` 在干净网络上的从零构建由远端 GitHub Actions `Docker Image CI` 干净 runner 直连官方源覆盖。
4. **本地 L3 镜像内嵌 `ISOVISTA_COMMIT` 说明**：按「先验收、后提交」顺序，`isovista:p3-local` 在 P3 提交前构建，`ISOVISTA_COMMIT` build-arg 为父提交 **`d2429db89787b3a78d2112b818d9c48bbe826eb8`**；被测字节码与资源为 P3 最终工作区源码全量 COPY 后重新 `mvn package` 的产物（import 清理定稿后重新构建并完整复跑 L3 与全局 deny strict）。最终 P3 提交 SHA 对应的未改源镜像从零构建、strict 与发布链路由远端 `CI` 与 `Docker Image CI` 覆盖。
5. **JVM OOM 归因的执行边界**：JVM 层私有证据（`oom.marker`、私有 `hs_err_pid` OOM 头、私有日志 OOM 栈、`result.json` 的 `oom`）覆盖 JVM 堆 OOM 与大部分进程内 OOM，但**内核 cgroup OOM killer 直接 SIGKILL worker JVM** 时 worker 来不及写任何私有标记，Java `IsolatedCheckerRunner` 单独观察到一个无有效结果的被强杀退出（非共享信号不可见）时，按诚实归因原则落为 `ERROR` 而非猜测 OOM；而在实验脚本 `run.py` 层，因为作业有**独占 Docker 容器/cgroup**，可通过 `state.OOMKilled` 或该独占 cgroup `oom_kill>0` 增量把同一内核强杀归因回 `oom`（共享 cgroup 下只记线索不改判）。这与计划「JVM 标记也不能覆盖所有内核强杀」的边界一致。
6. **保护与隔离环境核对**：
   - `isovista-dev-audit`（旧 JDK 11 审计容器）全程未执行任何写/重启操作（容器 PID `419`，`StartedAt=2026-12-31T03:19:29Z` 保持不变）；`isovista-perf-bench` 保持 `exited`（`StartedAt=2026-12-30T12:32:23Z`，`Pid=0`）未动。
   - `isovista-dev-runner` 容器配置与 PID 1 未改（`StartedAt` 未变），仍为 Java `25.0.5.1` 可用（此前 `dev.py` 正常工作目录同步过源码，非配置改动）。
   - 对照镜像 tag ID 经 `docker image inspect` 核对全部未变：`isovista:java25-p1-unshrunk-baseline`（与 `isovista:local` 同指向）=`sha256:ede1325cd75be84cb9a1a40dd8da0bebd13a2015269bac8df0ea576d13990e68`，`isovista:java11-p0-baseline`=`sha256:75061ef7fdb03d81dbaec6f9da3c97bbad37d2a3aa583a38f7b3667ca79239f3`，`isovista:p2-local`=`sha256:b6925135038f3051109b48a76f5fae9893eaf7ef8fbca4eec777c7329d055f43`。
   - P3 自建 `--init` 测试容器 `isovista-p3-dev-init` 仅用于本轮容器编译测试与 `dev.py` 容器门禁；验证闭环完成后清理仅针对该自建容器，绝不触碰上述既有容器、保护 tag 与 `~/.docker/config.json`。

## 检查器架构重构（IsoVista 2.0 P2）

### 验收硬指标逐项实测核对

| 计划验收指标 | 验证方式与实测证据 | 结论 |
| --- | --- | --- |
| Java 25 全链路通过 | 全程在 Temurin `25.0.5.1+2-LTS`、Maven `3.9.11` 的 `isovista-dev-runner` 与 `isovista:p2-local` 镜像执行；L0、L1、L2（含原生 50 项与全局 native access 约束）、本地 L3、全局 `--illegal-native-access=deny` strict 全部 `rc=0` | 通过 |
| 新增检查器无需修改通用执行流程 | `CheckerArchitectureContractTest.genericOrchestrationSourcesReferenceNoConcreteCheckerTypesOrHooks` 对 11 份通用源码（`Main`、`CheckerRunner`、`IsolatedCheckerRunner`、`IsolatedCheckerConfig`、`CheckRequest`、`CheckOutcome`、`RegressionSuite`、`PredicateType`、`CheckerCatalog`、`CheckerModule`、`HistoryAdapter`）断言不出现 18 个内置具体检查器类名/模块名标识、不出现 `supportsHistoryType`/`verifyDuty(` 等多态钩子、不出现 `Class.forName("checker.` 反射。`Main` 与 `RegressionSuite` 统一改走 `CheckerRunner.runSelected(CheckRequest)`。外部样例 `C1Sample` 不在 `BuiltinCheckerModules` 与 `isovista-checkers.json` 中，仅靠测试 `META-INF/services/checker.CheckerExtension`（`ServiceLoader`）注入后：未改一行的 `Main` CLI 子进程成功执行 C1 并报 `REJECT`、归档 `conflict.dot` 与 `bug.json`（`C1SampleIntegrationTest.c1SelectionKeyWorksThroughUnmodifiedMainCliSubprocess`） | 通过 |
| 新增工作负载无需扩充公共 Checker 接口 | `Checker` 接口仅 5 个方法（`verify(History)`、`outputDotFile(String)`、`getProfileInfo()`、`counterexampleFormat()`、`outputCounterexample(String)`），由 `publicCheckerInterfaceStaysMinimalAndWorkloadAgnostic` 反射断言方法集合与方法参数不依赖 `PredicateHistory`；`PredicateType` 源码与方法/字段签名断言不引用任何 `checker.` 类型。自定义非 `History` DTO 输入 `WorkerPayload` + 自定义格式 `worker-custom`（选择键 `WORKER_LOADER_PROBE_TEST`）用 `HistoryAdapter.withWorkerLoader` 在 `ALWAYS` 策略隔离的 worker JVM 内完成重建和执行（`customWorkerLoaderRehydratesDtoInsideIsolatedWorker`），`Checker` 接口零改动 | 通过 |
| 检查器配置在进程内外保持一致 | `CheckerDispatchContractTest.checkerConfigIsIdenticalInProcessAndWorkerWithoutSecrets` 在同一选择键 `SANITIZE_PROBE_TEST` 下分别用 `timeoutMs=0`（`ON_TIMEOUT` 进程内，断言 `captured_pid` 等于当前 JVM PID）和 `timeoutMs=60_000`（`ON_TIMEOUT` 隔离 worker，断言 `captured_pid` 不同于当前 JVM PID）执行，断言检查器实际收到的 `Properties` 在剔除 `captured_pid`、各自本地 `history.path` 与各自 `probe.capture_path` 后**键集合与每个值完全相等**；冲突的 `checker.isolation=SERIALIZABLE` 在两侧都被 pin 为清单解析的 `SNAPSHOT_ISOLATION`，`history.type=text` 一致，自定义参数 `probe.custom=custom-kept-123` 保留。既有 `IsolatedCheckerConfigTest` **一行未改 5/5 通过** | 通过 |
| 数据库凭据不进入 worker 临时文件 | `IsolatedCheckerConfig` 去除 `instanceof` 后对所有检查器统一过滤 `db.*`、含 `password`/`passwd`/`pwd`/`secret`/`token`/`credential` 的键、`jdbc:` 值、`://user:pass@` 与含密钥参数的 URL。既有 `IsolatedCheckerConfigTest`（未改一行）对保留的 worker 临时目录整棵树（`config.properties` 等全部文件按 ISO-8859-1 逐字节读入）断言模拟密码、URL 凭据、token、`password=`、`secret=` 片段 0 出现，并断言正常关闭后临时目录 0 残留；`CheckerDispatchContractTest` 额外断言模拟密码值不进入进程内外任何检查器配置键。本轮 L2 结束后容器 `/tmp/isovista-checker-jvm-*` 残留目录实测为 **0** | 通过 |
| Elle 历史往返保留必要观测证据 | Elle 空格/值语义与无损 worker 传输修复由前序 **P0** 完成（提交 `a953f33`，`src/main/java` 中 `writeElleInput` 已 **0 引用**）；P2 **未改动** `ElleMemoryTransport` 与 Elle 序列化代码，仅将 `Elle` 以 `runtime=external`、`processIsolation=never` 模块接入清单（格式 `elle`）。P2 接入后 `ElleTest`（5 项）、`ElleValueSemanticsTest`（3 项）、`IsolatedCheckerConfigTest` 中 Elle/doctor-duty 传输断言全部在 L2 通过（0 跳过），严格回归 `elle-internal-read-reject`（reject→reject）与 `elle-list-append-accept`（accept→accept）全部 `ok` | 通过（继承 P0 修复，P2 未回归） |
| C1 工具适配代码控制在 200 行以内 | 实测 `src/test/java/c1sample/C1SampleAdapter.java` **168 行**，扩展入口 `C1SampleExtension.java` **18 行**，合计 **186 行 ≤ 200**（单文件亦 ≤200）；由 `c1AdapterCodeIsWithin200LineBudgetAndSeparatedFromToolAlgorithm` 持续断言，工具算法独立在 `C1SampleTool.java` 中 | 通过 |
| 109 项固定历史严格回归全部通过 | 三轮独立运行全部 `total=109 ok=109 skipped=0 mismatch=0 error=0` 且 `rc=0`：① `dev.py reg --strict` 在 `isovista-dev-runner` 薄 classpath 运行；② L3 在运行镜像 `isovista:p2-local` 内 `java --enable-native-access=ALL-UNNAMED -cp … RegressionSuite --strict`（76.537s）；③ 运行镜像在 `JAVA_TOOL_OPTIONS=--illegal-native-access=deny` 全局禁隐式原生访问下显式 `--enable-native-access=ALL-UNNAMED` 运行（日志匹配 `WARNING:.*restricted`/`IllegalCaller`/`unavailable` 为 **0**） | 通过 |
| 所有性能优化都有同条件对照数据 | P2 定位为架构解耦与契约收敛，**不做性能优化、不宣称提速**；仅给出同条件单轮观测对照（见下方对照表），JAR 保持未瘦身（40.717 MiB）留待 P4 对照基线 | 如实记录 |

### L0–L3 与补充门禁实测结果

| 层级 / 检查项 | 命令或入口 | 实测墙钟 | 实测结果（发现数 / 跳过数 / 失败数） |
| --- | --- | --- | --- |
| L0 静态门禁 | `python scripts/dev.py l0`（全部文件暂存后） | 三次实测 **2.545s / 2.133s / 2.171s**（预算均 <5s；其中 2.171s 为定稿复跑，分项 docs-links-config 1.701s、package-path 0.069s、python-ast 0.052s、git-diff-check 0.348s） | 均 `rc=0`；`check_docs.py` 实测 **22 份文档、687 个链接、0 错误**（`ROADMAP.md` 未改、14 KiB 上限内，`third_party/` 未改） |
| L1 自动路由（46 个变更文件，无参） | `dev.py --backend container --container isovista-dev-runner l1 --no-browser` | 并行关键路径 **20.00s**（预算 <60s；Java 流 20.00s / Python 流 2.71s） | Java 默认非原生 `mvn test` **228 项、0 失败、0 错误、0 跳过**（Maven 16.94s，39 个报告文件）；Python 文档检查 `check_docs.py` 通过（0 错误） |
| 定向慢速+非慢速架构/隔离套件（门禁外补充） | 容器内 `mvn -B -Pslow-tests test -Dtest=...`（12 个测试类混合验证 + 修正后 3 类复跑） | 首轮 35.5s；3 个断言修正后 3 类复跑 17.347s（L1 非慢速层 14.45s） | 首轮 75 项中 72 项通过（含 `IsolatedCheckerRunnerTest` 3/3、`IsolatedCheckerConfigTest` 5/5、`MainTest` 9/9、`CheckerRunnerTest` 13/13 等既有目标），3 处新增/迁移测试断言路径与 `PolySI` 不支持 `range` 边界修正后，3 类 26 项全部通过；所有修正均为测试定位/预期修正，**未为通过测试改动或弱化任何既有生产判定与既有断言** |
| L2 合并前全量门禁（三流并行） | `dev.py --backend container --container isovista-dev-runner l2` | Java 流 **120.91s**、Python 流 **40.17s**、前端流 **52.29s**，三流全 `PASS`（`rc=0`） | Java：`-Pslow-tests package` **255 项、0 失败、0 错误、0 跳过**（63.78s，42 个报告文件），`CheckJdbcDrivers` **1.30s**，`-Pnative-tests test` **50 项、0 失败、0 错误、0 跳过**（51.67s，8 个文件）；非原生 255 与原生 50 按 `native` 标签互斥，合计 **305 项 JUnit、0 跳过**（较 P1 非原生 237 + 原生 50 = 287 净增 **18 项**，非原生报告 42 个类）。CI `java-native` 内联 Python 断言在容器真实 L2 原生报告上实测执行 `rc=0`，输出 `native JUnit: tests=50 skipped=0 failures+errors=0`。Python：`test_dev` **23/23**、`test_check_docs` **15/15**（均 0 跳过）、docs & links 0 错误、backend **55 通过 / 1 门控跳过**（`ISOVISTA_REAL_CHAIN_IT` 由 L3 开启执行并通过）、experiments **172/172**。前端：单测 **16 项通过**（1.632s）、Vite 生产构建 `✓ built in 32.84s`（步骤 36.79s）、生产预览 Playwright **`6 passed (11.7s)`**（步骤 13.86s） |
| L3 本地运行镜像验收 | `python scripts/dev.py --image isovista:p2-local l3`（镜像用 `.local/p1-dl/Dockerfile.local` 构建，仅替换 apt/pip 镜像源） | 总耗时 **115.10s**（`rc=0`） | 镜像内 strict **76.537s**：`total=109 ok=109 skipped=0 mismatch=0 error=0`；`ISOVISTA_REAL_CHAIN_IT=1` 真实链路 `backend.test_real_chain` **4.081s**（`Ran 1 test in 2.842s OK`，真实 Dgraph SI 反例 `si-dgraph-reject` 输入 sha256 校验后经 `java -jar` PolySI + MonoSAT 完成上传→检查→DOT→归档）；Docker 运行镜像 Web Chromium 冒烟 **34.485s**（`5 passed (30.6s)`），临时 web 容器 `finally` 自动删除（事后 `docker ps -a` 无残留） |
| 全局 deny 严格回归 | `docker run --rm -e PYTHONHASHSEED=1 -e JAVA_TOOL_OPTIONS=--illegal-native-access=deny isovista:p2-local java --enable-native-access=ALL-UNNAMED -cp DBTest-1.0-SNAPSHOT-shaded.jar regression.RegressionSuite --strict` | 单轮运行 `rc=0`（表内 `total_ms` 合计 **213.185s**，`verify_ms` 合计 **81.209s**） | `total=109 ok=109 skipped=0 mismatch=0 error=0`；全日志匹配 `WARNING:.*restricted` / `IllegalCaller` / `unavailable` 计数为 **0** |
| `--list-checkers` 惰性加载 | 子进程 `java -Xlog:class+load:file=... Main --list-checkers`（`CheckerArchitectureContractTest` 内） | — | 输出恰为 16 项内置清单键（不含测试扩展注入的选择键），class-load 日志中**无任何内置具体检查器实现类，也不含 `BuiltinCheckerModules`** |
| 清单 JSON 与冻结输入边界 | `git diff HEAD -- benchmarks examples third_party Dockerfile scripts/standalone/test-env.Dockerfile` | — | 输出为空（**0 改动**）：冻结历史、`examples`、`third_party/`、跟踪的 `Dockerfile` 与 `test-env.Dockerfile` 完全未改。`src/main/resources/isovista-checkers.json` 刻意扩展：16 项全部补齐 `runtime` 与 `processIsolation` 字段并增加 Jackson 严格反序列化校验（`registerComparison` 约束与格式双向校验） |

### 同条件单轮耗时对照（非性能优化承诺）

P2 瘦 classpath strict 与 P1 基线在同一容器 `isovista-dev-runner`（Temurin 25.0.5.1、`dev.py reg --strict`、`jobs` 默认、同一批冻结历史）先后单轮运行：

| 版本（薄 classpath，JDK 25，`isovista-dev-runner`） | 109 行 `total_ms` 合计 | 109 行 `verify_ms` 合计 | 严格结果 |
| --- | --- | --- | --- |
| P2 前基线（P1 提交 `8a592ba` 代码，`--strict`） | 237.154s | 89.021s | `109 ok=109 skipped=0 mismatch=0 error=0` |
| P2 候选树（`reg --strict`） | 226.572s | 83.788s | `109 ok=109 skipped=0 mismatch=0 error=0` |

两轮合计值差约 4.5%，其中 Viper 外部工具单用例耗时（如 `si-dgraph-reject` Viper `verify_ms` 在 50–55s 区间波动）是 `verify_ms` 合计波动的主因；两轮均为单轮观测，说明 P2 的分派与工厂层未引入超出既有波动量级的可复现回退，但**不构成提速结论**。计划中的 JAR 瘦身（P4）本轮未实施：`isovista:p2-local` 内 shaded JAR 为 **42,695,056 字节 = 40.717 MiB**（SHA-256 `619941b2ec6e44beeb131258a9cbdaac4cef933f996c7fa1102184624c1f956f`），仍含完整 JavaFX 与依赖；运行镜像保留完整 Temurin 25 JDK 以支持 `ycsb_scan_conflict.py` 源码模式执行 `ScanConflict.java`。

### 本轮测试迁移与接口收敛说明（未删测、未改弱基线断言）

- 保留的 legacy 兼容面：`CheckerRunner.run`（`Checker` 与 `Class` 两个系列重载）、`runRange`、`runPredicate` 全部保留原签名并复用统一 `execute` 核心与模块适配器，继续支撑 `IsolatedCheckerRunner` 的 legacy worker 分支与 `IsolatedCheckerConfigTest`（5 项）、`IsolatedCheckerRunnerTest`（3 项，含进程树 kill、exit 137、hang 超时、弱引用反例句柄回收）原样通过；新增 catalog worker 分支（`binding_mode=catalog`）由模块工厂与适配器构造执行，不通过 `Class.forName(checker_class)` 反射具体检查器。
- 测试数量只增不减：非原生+原生 JUnit 合计由 P1 的 **287 项**增至 **305 项**（+18，0 跳过）。`CheckerRunnerTest` 原先用 `supportsHistoryType` 验证的「不支持格式」与「limitation」用例迁移到临时注册模块走 `runSelected` 验证 `SKIPPED` 与 `checker does not support history type ...` 原因；`PredicateType` 去掉 checker 依赖后，`predicateJsonTransportRoundTripsAllSevenRegisteredTypesLosslessly` 继续对全部 7 种谓词类型断言 JSON 无损往返、`type.id`/`assumption` 一致及 limitation 一致（`PolySI` 不支持 `range` 时两侧都按不支持处理，保持原断言强度）。
- 内置 13 个模块名与各自 `public static final String NAME` 完全一致（如 `C4`、`PolySI`、`PolySER`、`SMT_SI`、`SMT_SER`、`Viper`、`ELLE_TCC`、6 个 `*Snapshot`），因此 `runSelected` 进程内与 worker 内生成的 `CheckerResult.checker` / `tag` 同名同值，CSV 第 3 列继续使用选择键 `entry.getConfig()`（与旧版 `Triple.right` 一致）。

### 适用边界与未验证项（承前如实标注）

- **真实数据库服务实例连接**：Java 25 下 **MySQL、MariaDB、Oracle 真实服务实例连接未验证**；本轮与 P1 仅验证 `org.h2.Driver`、`org.postgresql.Driver`、`com.mysql.cj.jdbc.Driver`、`org.mariadb.jdbc.Driver` 4 个 JDBC 驱动类在 Java 25 shaded JAR 上可加载，真实数据库连接实测覆盖 **H2 和 PostgreSQL**（含 L3 内 Dgraph 真实服务链路）。
- **本机直连从零构建未改源 `Dockerfile`**：本机直连官方 Ubuntu/PyPI 源超时，本地 L3 用的 `isovista:p2-local` 是用 `.local/p1-dl/Dockerfile.local`（P1 留下的生成脚本从当前仓库 `Dockerfile` 自动派生，唯一差别为 apt 源换 `mirrors.ustc.edu.cn` 并强制 IPv4、pip 索引换 `https://mirrors.ustc.edu.cn/pypi/simple`）构建的。提交给仓库的 `Dockerfile` 与 `test-env.Dockerfile` 在 P2 **零改动**（`git diff HEAD -- Dockerfile scripts/standalone/test-env.Dockerfile` 为空）；未改源 `Dockerfile` 在干净网络上的从零直连构建仍由推送后 GitHub Actions `build-image`（海外干净 runner 直连官方源）覆盖。
- **本地 L3 镜像内嵌代码修订号说明**：按仓库「先验收、后提交」顺序，本地 `docker build` 时 P2 尚未提交，`ISOVISTA_COMMIT` build-arg 取的是父提交 `8a592ba`（`dev.py l3` 自行 build 时亦如此）；被测字节码与资源来自 P2 工作区源码全量 COPY 后重新 `mvn package` 的产物。最终提交 SHA 对应的未改源 `Dockerfile` 从零构建与镜像内 strict 109/109 由远端 `Docker Image CI` 核验。
- **原生库与外部工具链**：本轮 L2 原生 50 项（JNI MonoSAT、JNA SMT_SI/SMT_SER，deny 环境 `skipped=0`）、strict 109 项（含 JNA `SMT_SI` 9 例、`SMT_SER` 4 例，外部工具 Viper 11 例、Elle 2 例，`skipped=0`）与 L3 真实链路 IT 均在本机 Linux 容器/镜像的 Java 25 环境实测通过，已覆盖 P1 时「Java 25 下完整 Linux 原生库未验证」的盲区；但不同 OS/发行版或 macOS/Windows 原生库构建产物未在本轮测试（**未验证**）。
- **范围纪律与环境保护**：P2 未拆 Maven 子模块、未改包名为 `isovista.*`、未引入 JNI 常驻进程池、未做 ArchUnit 规则或 OOM/超时治理改动（属 P3）、未移除 JavaFX 或做 JAR 瘦身（属 P4）。保护容器 `isovista-dev-audit`（旧 JDK 11 镜像）与 `isovista-perf-bench` 全程未执行任何写操作；P4 对照 tag `isovista:java25-p1-unshrunk-baseline`（与 `isovista:local` 同指向，`ede1325c…`）和 `isovista:java11-p0-baseline`（`75061ef7…`）经 `docker image inspect` 核对保持原 ID 未变；P2 镜像只使用新 tag `isovista:p2-local`。

## Java 25 迁移（IsoVista 2.0 P1）

### 工具链与原生访问边界（实测核实）

- **版本与编译配置**：`java -version` 为 `Temurin-25.0.5.1+2 (build 25.0.5.1+2-LTS)`，`javac -version` 为 `25.0.5.1`；容器内 `mvn -version` 为 Maven `3.9.11` 运行在 Java `25.0.5.1`（`runtime: /opt/java/openjdk`），`java`、`javac`、Maven 三者一致，`dev.py` `container_toolchain_errors` 实测返回 `[]`。在容器内用 `maven-help-plugin:3.5.1:evaluate` 核实有效模型：`maven.compiler.release=25`、`lombok.version=1.18.42`，`maven-compiler-plugin` 有效版本 `3.13.0`（`pom.xml` 未写 `<version>`，沿用 Maven 3.9.11 默认生命周期映射），Surefire `3.5.4`、Shade `3.5.2` 未改版本。仅新增依赖变更 Lombok `1.18.26 → 1.18.42` 并配显式 `<annotationProcessorPaths>`。
- **基础镜像（按官方 linux/amd64 digest 核对）**：`eclipse-temurin:25-jdk-jammy`（`sha256:ac257baf…`，Java `25.0.5.1`）与 `maven:3.9.11-eclipse-temurin-25`（`sha256:fd065aab…`）。运行镜像 [Dockerfile](../Dockerfile) 仍以 `ubuntu:22.04` 为底座（保留 Boost 1.74 与 MonoSAT 部署），去掉 `openjdk-11-jdk-headless`，从 `temurin_jdk` 阶段 `COPY` 完整 JDK 到 `/opt/java/openjdk`，`JAVA_HOME=/opt/java/openjdk` 并配置 `/etc/ld.so.conf.d/temurin-25.conf` 与 `LD_LIBRARY_PATH=/lib/x86_64-linux-gnu`；[test-env.Dockerfile](../scripts/standalone/test-env.Dockerfile) 以 `maven:3.9.11-eclipse-temurin-25` 提供 Maven、`isovista:local` 提供 JDK 25 与原生库。
- **原生访问启动点（JNI/JNA 全覆盖）**：`-cp` 类路径加载原生库的 JVM 均在 `-cp` 前显式带 `--enable-native-access=ALL-UNNAMED`——Surefire `<argLine>${native.access.arg}</argLine>`、隔离 worker（[IsolatedCheckerRunner.java](../src/main/java/checker/result/IsolatedCheckerRunner.java) 的 `workerJavaCommand`，只附加原生访问参数与既有 `-D` 系统属性，不照搬父进程任意 JVM 参数）、[RegressionSuite.java](../src/main/java/regression/RegressionSuite.java) `forkCheck` 子进程、`IsolatedJniNativeIntegrationTest`/`CounterexampleNativeIntegrationTest` 子 JVM、`dev.py` 的 `run_reg`/`run_l3`/L2 `j_native`、[ci.yaml](../.github/workflows/ci.yaml) 原生门禁全局 `JAVA_TOOL_OPTIONS`、[docker-image.yml](../.github/workflows/docker-image.yml) strict 命令与 [bench_polysi_matrix.py](../scripts/experiments/bench_polysi_matrix.py) 3 处 `PolySIBench`。`java -jar`（Web `backend/main.py`、实验脚本调用与 Elle）由 shaded JAR manifest `Enable-Native-Access: ALL-UNNAMED` 覆盖；`CheckJdbcDrivers.java` 与 `ScanConflict.java` 纯 JDBC 不加原生参数。实测确认命令行 `--enable-native-access` 优先于环境变量 `JAVA_TOOL_OPTIONS=--illegal-native-access=deny`，故 worker 只加这一条参数不会被全局 deny 误伤，且不会放开未授权 native。
- **CI 原生 0 跳过断言**：[ci.yaml](../.github/workflows/ci.yaml) `java-native` job 设 `JAVA_TOOL_OPTIONS` 含 `--illegal-native-access=deny` 跑 `mvn -B -Pnative-tests test`，随后内联 `python3 -c` 解析全部 Surefire XML 断言 `tests>0 and skipped==0 and failures+errors==0`。该内联 Python 已通过 `compile()` 语法检查、YAML `safe_load` 解析，并在 Linux 容器内对本轮真实 L2 原生报告执行通过（输出 `native JUnit: tests=50 skipped=0 failures+errors=0`，rc=0）。

### L0–L3 与专项实测结果

| 层级 / 专项 | 命令或入口 | 实测墙钟 | 实测结果（发现数 / 跳过数 / 失败数） |
| --- | --- | --- | --- |
| L0 静态门禁（含本节写入后最终复跑） | `python scripts/dev.py l0` | **2.129s**（预算 <5s；分项 docs-links 1.671s、package-path 0.070s、python-ast 0.054s、git-diff-check 0.332s） | `rc=0`；`check_docs.py` **22 份文档、692 个链接、0 错误**，`ROADMAP.md` 13993 字节（上限 14336）；写入本节终稿后单独复跑 `test_dev` **23/23 OK**、`test_check_docs` **15/15 OK** |
| L1 最终候选树自动路由（24 个变更文件） | `dev.py --backend container --container isovista-dev-runner --image isovista-test-env:local l1` | 并行关键路径 **49.02s**（预算 <60s，Java 流 49.02s / Python 流 16.84s） | Java 默认非原生 `mvn test` **216 项、0 失败、0 跳过**（18.63s）+ 定向原生 2 类 **7 项、0 失败、0 跳过**（27.55s，deny 环境）；Python `test_dev` 23 项、`test_check_docs` 15 项、实验 172 项均通过 0 跳过，docs check 通过 |
| L2 最终候选树全量门禁（三流并行） | 同上，`l2` | Java **99.87s**、Python **30.00s**、Frontend **41.01s**，三流全 `PASS`（`rc=0`） | Java：`-Pslow-tests package` **237 项、0 失败、0 错误、0 跳过**（50.82s，39 个报告文件），`CheckJdbcDrivers` **1.45s**（deny 下发现 `org.h2.Driver`、`org.postgresql.Driver`、`com.mysql.cj.jdbc.Driver`、`org.mariadb.jdbc.Driver` 4 个驱动），`-Pnative-tests test`（deny 下）**50 项、0 失败、0 错误、0 跳过**（44.28s，8 个文件）；非原生 237 与原生 50 按 `native` 标签互斥，合计 **287 项 JUnit、0 跳过**（较 P0 非原生 236 多 1 项，即本轮新增的 worker 命令行断言 `workerCommandOptsIntoNativeAccessWithoutCopyingArbitraryJvmArgs`）。Python：`test_dev` **23/23**（0 跳过）、`test_check_docs` **15/15**（0 跳过）、docs & links 0 错误、backend **55 通过 / 1 门控跳过**（`ISOVISTA_REAL_CHAIN_IT` 由 L3 开启执行）、experiments **172/172**（0 跳过）。前端：单测 **16 通过 / 0 失败 / 0 跳过**、Vite 生产构建 `✓ built in 24.01s`（步骤 26.62s）、生产预览 Playwright **`6 passed (11.1s)`**（步骤 13.34s） |
| L3 运行镜像验收（`--image isovista:local`） | `dev.py --image isovista:local l3` | 内层总耗时 **104.08s**（`rc=0`） | 镜像内 strict **69.31s**：`total=109 ok=109 skipped=0 mismatch=0 error=0`，日志无 `WARNING:.*restricted`/`unavailable`；`ISOVISTA_REAL_CHAIN_IT=1` 真实链路 `backend.test_real_chain` **3.02s**（`Ran 1 test in 2.085s OK`，真实采集的 Dgraph SI 反例 `si-dgraph-reject` >100KB 校验输入 sha256 后经 `java -jar` PolySI + MonoSAT 完成上传→检查→DOT→归档）；Docker 运行镜像 Web Chromium 冒烟 **31.74s**（`5 passed (28.3s)`，含 SI 接受、SI 异常拒绝+原 DOT、PostgreSQL SER 样例 PolySER+DOT、非法历史失败与目录样例跳转），临时容器自清理 |
| 全局 deny 严格回归（含全部子进程） | `docker run --rm -e PYTHONHASHSEED=1 -e JAVA_TOOL_OPTIONS=--illegal-native-access=deny isovista:local java --enable-native-access=ALL-UNNAMED -cp DBTest-1.0-SNAPSHOT-shaded.jar regression.RegressionSuite --strict` | **70.007s**（`rc=0`） | `total=109 ok=109 skipped=0 mismatch=0 error=0`；全日志匹配 `WARNING` / `restricted` / `IllegalCaller` / `unavailable` 为 **0**。覆盖分布：PolySI 41、PolySER 12、Viper 外部工具 11、ScanSnapshot 10、SMT_SI（JNA 原生）9、AuctionSnapshot 5、RangeSnapshot 4、SMT_SER（JNA 原生）4、TimelineSnapshot 4、BalanceSnapshot 3、Elle 外部工具 2、StockSnapshot 2、C4 2（合计 109）。反例/图语义由 `CounterexampleNativeIntegrationTest`、`IsolatedJniNativeIntegrationTest`、`IsolatedCheckerRunnerTest` 等所在的原生 50 项与非原生 237 项（均 0 跳过）及 strict 期望判定逐项一致（`mismatch=0`）共同验证 |
| 双库 `ScanConflict.java` 源码模式 | `python scripts/experiments/ycsb_scan_conflict.py --image isovista:local --output <.local 目录>`（[ycsb_scan_conflict.py](../scripts/experiments/ycsb_scan_conflict.py) 原脚本未改） | **6.784s**（`rc=0`） | 在 Temurin 25 完整 JDK 运行镜像内直接源码启动 `/ScanConflict.java`（验证 `jdk.compiler` 与源码执行可用）；H2 两行 `jdbc_isolation=2,4`、PostgreSQL 两行 `jdbc_isolation=2,4`，4 行全部 `final_absent=True, stale_delete_rows=0`；PostgreSQL 用独立隔离网络 + tmpfs 临时容器自起自清，未触碰其他容器 |
| 外部工具与绑定 | 运行镜像内实测 | — | `dot -V` = Graphviz `2.43.0`；MonoSAT Python 绑定将 `monosat-1.6-py3.10.egg` 加入 `sys.path` 后 `import monosat; monosat.Monosat()` 实例化成功；Viper（11 例）与 Elle（2 例）在 strict 中全部 `ok` |
| 冻结输入、清单与第三方代码 | `git diff HEAD -- benchmarks examples src/main/resources third_party` | — | 输出为空（**0 改动**）：冻结历史、`src/main/resources` 检查器清单、`third_party/` 完全未改；`src/main/java` 下仅 [IsolatedCheckerRunner.java](../src/main/java/checker/result/IsolatedCheckerRunner.java) 与 [RegressionSuite.java](../src/main/java/regression/RegressionSuite.java) 因子进程启动参数变化，检查器判定算法零改动 |
| 未瘦身 shaded JAR（留作 P4 同版对照） | 运行镜像 `/app/DBTest-1.0-SNAPSHOT-shaded.jar` 实测 | — | **42,661,807 字节 = 40.685 MiB**，SHA-256 `2c96a06ed1f8e9269a6850a30f15445e1c2a84a0a0833dd118c85f119b8042df`；manifest 含 `Build-Jdk-Spec: 25`、`Main-Class: Main`、`Enable-Native-Access: ALL-UNNAMED`。本地已留 tag `isovista:java25-p1-unshrunk-baseline` 供 P4 对比；计划的 40.67 MiB → 23.87 MiB JAR 瘦身属 P4 范围，本轮刻意未做 |

### JDK 11（P0）与 JDK 25（P1）同机对照（单轮观测，非性能优化承诺）

| 场景 | 运行时与镜像 | strict 墙钟 | 表内 `total_ms` 合计 | 纯求解 `verify_ms` 合计 | 严格结果 |
| --- | --- | --- | --- | --- | --- |
| JDK 11 基线（P0 提交 `a953f33`） | OpenJDK `11.0.33.1`（Ubuntu 源），`isovista:l3-20261231-120553`（本地对照 tag `isovista:java11-p0-baseline`），命令 `java -cp … RegressionSuite --strict` | **66.433s** | 178.797s | 71.745s | `109 ok=109 skipped=0 mismatch=0 error=0` |
| JDK 25 P1（L3 内测） | Temurin `25.0.5.1+2-LTS`，`isovista:local`，命令 `java --enable-native-access=ALL-UNNAMED -cp … RegressionSuite --strict` | **69.31s** | 193.319s | 74.048s | `109 ok=109 skipped=0 mismatch=0 error=0` |
| JDK 25 P1（全局 deny 额外单跑） | 同上，额外设 `JAVA_TOOL_OPTIONS=--illegal-native-access=deny` | **70.007s** | 197.726s | 75.363s | `109 ok=109 skipped=0 mismatch=0 error=0` |

L2 非原生+原生 Java 流对照：P0 在 JDK 11 容器备份（同工作负载，`isovista-m2` 热缓存）为 Java 流 `102.281s`（`-Pslow-tests` 236 项 `47.814s`、JDBC `1.571s`、`-Pnative-tests` 50 项 `49.67s`），本轮 JDK 25 最终 L2 为 Java 流 `99.87s`（`-Pslow-tests` 237 项 `50.82s`、JDBC `1.45s`、`-Pnative-tests` 50 项 `44.28s`）。strict 墙钟与纯求解耗时在单轮观测中相差约 3%–4%，属既有跨轮运行波动同量级；P1 定位为工具链迁移，未做性能优化，也未跑多轮交替 A/B 基准（留待 P4 性能实测按同条件对照评价）。

### 本轮验收中发现并修复的 3 个真实问题（均已固化回归测试）

1. **Docker 29 移除 `docker image inspect -q` 导致新建开发容器失败**：本机 Docker `29.6.2` 执行 `docker image inspect -q` 报 `unknown shorthand flag: 'q'`（rc=125），`dev.py` `_pick_image()` 因此无法为全新 `isovista-dev-runner` 解析镜像 ID；旧容器一直存在、走复用分支，长期掩盖了该问题。已将 `_pick_image` 改为 `docker image inspect --format "{{.Id}}"`，并在 [test_dev.py](../scripts/test_dev.py) 新增 `test_pick_image_avoids_removed_docker29_q_shorthand`。
2. **全新容器增量同步漏掉非 regression 的 `benchmarks/` 文件**：`SYNC_DIRS` 原先只同步 `benchmarks/regression`，全新创建的容器 `/workspace/benchmarks` 下缺少 `workloads`、`doctor-duty`、`rubis-bid` 等负载文件，导致全新容器 L1 `mvn test` 有 30 个测试因 `NoSuchFileException` / `Cannot hash file` 失败；旧 `isovista-dev-audit` 因历史残留文件未暴露。整个 `benchmarks` 仅约 0.35 MiB（185 个跟踪文件），已将 `SYNC_DIRS` 改为同步整个 `benchmarks`，并在 `test_dev.py` 补齐 `should_sync_file` 与 `pack_sync_bytes` 断言；修复后全新容器 L1 216 项、L2 237 项非原生全部 0 跳过通过。（另：早期临时容器用 Windows bind-mount 源码目录跑 `-Pslow-tests` 时有 2 个 3s 阈值用例因挂载 IO 超时，在容器原生 ext4 `/workspace` 重测全过，非代码竞态回归。）
3. **上游 Temurin 25 默认 `java.library.path` 不含 Debian/Ubuntu 多架构目录**：Ubuntu 源 OpenJDK 11 默认 `java.library.path` 含 `/lib/x86_64-linux-gnu` 等目录，上游 Temurin 25 默认只有 `/usr/java/packages/lib:/usr/lib64:/lib64:/lib:/usr/lib`，导致第一版 Java 25 运行镜像里 `java -cp … RegressionSuite` 父进程的 `native-monosat` 探测失败（`System.loadLibrary("monosat")` 找不到库）以及 `java -jar` Web worker 找不到原生库：首轮 L3 的 strict 在 `69.44s` 因跳过而失败（若非 strict 门禁会假绿）。已在运行镜像最终 stage 设 `LD_LIBRARY_PATH=/lib/x86_64-linux-gnu`（与 `test-env` 一致，JNI `loadLibrary`、JNA 与 worker 继承环境全部覆盖）并写 `ldconfig` 配置，`test_check_docs.py` 新增 `LD_LIBRARY_PATH` 断言；修复后 L3 与全局 deny strict 均 `skipped=0` 通过。此外验证了 `RegressionSuite.checkRequirement("native-monosat")` 会捕获 `RuntimeException`（漏配原生参数时 `IllegalCallerException` 会被吞成 skip），因此全部门禁把「deny 下强制 `skipped=0`」作为硬约束而非只看退出码。

### 适用边界与未验证项

- **本机网络与镜像源边界**：本机直连 `archive.ubuntu.com`/`security.ubuntu.com`/`pypi.org` 超时，故本地用于 L2/L3 的 `isovista:local` 是用 `.local`（已 gitignore）下的 `Dockerfile.local` 副本构建的——与仓库 [Dockerfile](../Dockerfile) 唯一差别是把 apt 源替换为 `mirrors.ustc.edu.cn`（强制 IPv4）并把 pip 索引指向 `https://mirrors.ustc.edu.cn/pypi/simple`，包列表、MonoSAT 编译与层命令完全一致；提交给仓库的 `Dockerfile` 与 `test-env.Dockerfile` **未改任何 apt/pip 源 URL**。因此**未改源 `Dockerfile` 在干净网络上的从零构建与推送后发布链路未在本机验证**，由本次推送自动触发的 GitHub Actions `ci.yaml` 与 `docker-image.yml`（GitHub 海外 runner 直连官方源构建 `Dockerfile`，并执行 `fixed-regression` strict、`web-smoke` 与 main 分支 `publish-image`）最终核验；推送后的远端核对结论见本轮交付说明。
- **真实数据库服务覆盖边界**：H2 与 PostgreSQL 已由 `ScanConflict` 双库实验与测试覆盖；**MySQL、MariaDB、Oracle 真实服务实例连接未验证**（本轮只验证了 `com.mysql.cj.jdbc.Driver`、`org.mariadb.jdbc.Driver` 等 4 个 JDBC 驱动类在 Java 25 shaded JAR 上可加载）。Javassist `3.28.0-GA` 与 Reflections `0.10.2` 未升级，已实测在 Java 25 class（major 69）与接口子类型扫描下正常（主代码 P0 已改显式注册表，Reflections 仅 test scope）。
- **P1 范围纪律**：未实施 P2 的检查器工厂/能力清单重构，未拆 Maven 模块、未改包名、未引入虚拟线程池或 JNI 常驻池，未做 P4 的 JAR 瘦身或移除 JavaFX；检查器判定结果与反例语义未改。原有容器 `isovista-dev-audit` 与 `isovista-perf-bench` 全程未改动或清理；自建测试临时容器均已清理。

## 日常开发门禁与工程优化

以下为本轮在 Windows 宿主（i5-1340P，15.65 GiB）与本地 Docker Linux 容器（JDK 11，`isovista-test-env:local`）上的实测记录。宿主默认 `java` 为 JDK 25，与 `lombok 1.18.26` 不兼容，因此 Java/Maven 均在 JDK 11 Linux 容器执行；前端浏览器测试在宿主 Chromium 执行。基线 `ec0d391` 与本改动的对比均记录测试发现数、跳过数与失败数，不以减少测试数量换取时间。

### L0–L3 分层命令实测

| 层级 / 场景 | 命令或入口 | 墙钟（实测） | 结果与边界 |
| --- | --- | --- | --- |
| 文档检查单跑 | `python scripts/check_docs.py` | 基线中位 26.495s → 改后中位 **1.643s**（**16.13x**） | 基线 3 次 26.495/26.702/26.157s（664 链接）；改后 5 次 1.615/1.643/1.650/1.682/1.628s（675 链接），0 错误 |
| L0 静态门禁 | `python scripts/dev.py l0` | 中位 **2.202s**（范围 2.158–2.227s） | 5 次全 `rc=0`；进程内文档链接检查 + Java 包目录一致 + Python AST + `git diff --check HEAD`，不启动 Maven/JVM |
| L1 单类 Java 定向 | `python scripts/dev.py l1 --tests TransactionPlanTest` | 外层 **7.331s**（Maven 内 4.21s） | Surefire XML `tests=18 failures=0 errors=0 skipped=0`；零主源码改动热态 `Nothing to compile` |
| L1 后端定向 | `python scripts/dev.py l1 --files backend/main.py` | 外层 **7.412s** | 后端 unittest 55 项通过、1 项 `ISOVISTA_REAL_CHAIN_IT` 门控跳过 |
| L1 前端定向 | `python scripts/dev.py l1 --files frontend/src/utils/errorMessage.js` | 外层 **13.631s** | 单测 + Vite dev server 浏览器测试（6 项通过），不写 `frontend/dist` |
| L1 跨栈混合 | `python scripts/dev.py l1 --files src/test/java/util/TransactionPlanTest.java,backend/main.py,frontend/src/utils/errorMessage.js,ROADMAP.md` | 外层 **18.166s**（并行关键路径 17.69s） | Java 9.56s、Python 12.08s、Frontend 17.69s 三流并行；三流串行总和 39.33s，并行省 54.9%，全过 |
| L1 实验脚本定向 | `python scripts/dev.py l1 --files scripts/experiments/workloads.py` | 外层 **6.931s** | 只触发 experiments 套件（172 项通过，0 跳过）；需 `ISOVISTA_PYTHON` 指向具备 PyYAML/matplotlib 的解释器 |
| L1 多类 Java 定向（改主源码后） | `python scripts/dev.py l1 --tests`（7 个受影响测试类） | 外层 **19.829s** | 25 项测试 0 失败 0 跳过；Maven compiler 3.13.0 在主源码变更时仍整模块重编 main，不宣称单文件增量 |
| L1 全脏工作区自动路由（无参） | `python scripts/dev.py l1`（47 个变更文件） | 外层 **26.23s**（内层关键路径 25.39s） | Java 默认 fast 207 项、Python 14+14+文档+后端 55 项、前端单测 16 项与 dev 浏览器 6 项全部通过，远低于 60s 预算 |
| 前端日常浏览器验证 | `npm run test:browser:dev` | 两次 **12.892s / 13.139s**（6 项通过） | 对比传统 `npm run build`（20.360s）+ `npm run test:browser`（9.817s）合计 30.177s，**快 2.34x（省 57.3%）**；若直接拿旧 `dist/` 跑 preview（9.76s）虽略快但测的是陈旧产物。生产构建+preview 保留在 L2/CI |
| L2 合并前全量门禁 | `python scripts/dev.py l2`（本机指定 `--container isovista-dev-audit`） | 首轮 **86.401s**；最终候选树复跑外层 **88.798s**（均 `rc=0`） | Java 流 88.46s（`-Pslow-tests package` 220 项 0 跳过 43.66s、`CheckJdbcDrivers` 0.77s、`-Pnative-tests test` 50 项 0 跳过 41.41s）；Python 流 34.92s（14+14 项、后端 55 项/1 跳过、实验 172 项）；前端流 42.58s（复用 `node_modules` 未跑 `npm ci`，单测 16 项、构建 28.06s 并行态、生产预览 Chromium 6 项 13.49s）。三流串行总和 165.96s，并行省约 46.7% |
| L3 真实环境验收（冷层缓存） | `python scripts/dev.py l3`（首轮） | 内层 **347.91s**（外层 348.20s，`rc=0`） | `docker build` **241.30s**（BuildKit 本地层缓存冷启动，含 MonoSAT `cmake` 132s 与 pip 下载）+ 镜像内 strict 109/109 **71.00s** + 镜像内真实链路 IT **2.67s** + Docker Web Chromium **32.94s（5 项通过）**；该轮镜像快照早于审查收尾的小清理 |
| L3 真实环境验收（最终树、热层缓存） | `python scripts/dev.py l3`（全部审查修复后复跑） | 内层 **122.94s**（外层 **123.27s**，`rc=0`） | 热层缓存 `docker build` 实测 **18.81s**（仅 `build_jar` 层重跑 `mvn -B -Dmaven.test.skip=true package` 16.0s，其余 MonoSAT/apt/pip/npm 全 `CACHED`）→ 较冷层缓存 **快 12.8x（省 222.5s / 92.2%）**。镜像内 strict 109/109 **69.49s**（69.494s）、真实链路 IT **2.66s**（日志内 `Ran 1 test ... OK`）、Docker Web Chromium **31.98s（`5 passed (28.4s)`）** |

### 局部热点与严格回归性能证据

- **“百倍”与“删一半”的诚实口径**：本轮没有删除全库一半代码（全库改动为数十个文件的局部增删，净增主要来自新建的 `scripts/dev.py`、单测、显式注册表与诊断模块），也不存在全链路快 100 倍。实测到的百倍级收益来自消除**局部重复解析热点**：[check_docs.py](../scripts/check_docs.py) 原先用 `pools.setdefault(directory, python_flags(directory))` 导致每次遇到 Python 代码块都立即求值重算整个目录 AST flag 池；改为 `dict.get` 懒计算加 `lru_cache` 后，cProfile 子树中 `python_flags` 由 **151 次 / cumtime 71.188s** 降为 **4 次 / 0.6343s（112.2x）**，`ast.parse` 调用由 **12,040 次降至 97 次（减少 124.1x）**；端到端文档检查中位快 **16.13x**。删除的是重复运行时扫描与重复固定开销，而不是功能或断言。
- **运行时反射扫描与依赖瘦身**：`Main` 扫描 `collector`、`CheckerCatalog` 扫描 `checker` 改为显式类列表（[CollectorRegistry.java](../src/main/java/collector/CollectorRegistry.java)、[CheckerCatalog.java](../src/main/java/checker/CheckerCatalog.java)），`reflections` 降为 test scope（测试中用扫描结果与显式列表做一致性断言，保证不漂移），生产 shaded JAR 不再打入 `reflections`/`javassist`，也不再在启动/子 JVM 初始化时做 classpath 反射扫描。
- **包目录错位导致每次全量重编测试**：`ElleTest.java` 声明 `package checker.elle;` 却放在 `src/test/java/` 根目录，导致 Maven Compiler 每次判定源码变化并重编全部 43 个测试文件。移至 `src/test/java/checker/elle/ElleTest.java` 后全仓主/测试包目录错位为 0。基线零改动热态 `mvn test` 20.341s（重编测试）、定向 `TransactionPlanTest` 14.996s；改后容器内零改动 `mvn -B test-compile` 1.693s（`Nothing to compile`），定向单测热态 `mvn -B test -Dtest=TransactionPlanTest` 实测 4.070s / 4.719s（`Nothing to compile`）。
- **打包边界 `-DskipTests` vs `-Dmaven.test.skip=true`**：前者只跳过执行测试但仍编译全部测试类，后者连测试编译一起跳过。独立微基准（touch 测试文件后打包）分别为 **11.279s** 与 **6.312s（-44.0%，省 4.97s）**；基线审计另测得 11.658s 与 6.818s（-41.5%），两组方向一致。已应用到 `Dockerfile` 与 `dev.py build`，测试编译和执行仍保留在 L1/L2/CI。
- **严格回归 6 轮对称交替 A/B（`regression.RegressionSuite --strict`，`jobs=4`，`PYTHONHASHSEED=1`）**：基线 jar 与新代码 shaded jar 在 JDK 11 容器按 `A,B,B,A,A,B` 交替，6 轮全部 `total=109 ok=109 skipped=0 mismatch=0 error=0`。

| 轮次 | 版本 | 墙钟（s） | 非求解耗时合计（s） | 纯求解 `verify_ms` 合计（s） |
| --- | --- | --- | --- | --- |
| 1 | base | 85.785 | 169.07 | 79.213 |
| 2 | new | 68.821 | 116.66 | 75.638 |
| 3 | new | 70.083 | 118.54 | 77.091 |
| 4 | base | 84.444 | 171.09 | 76.172 |
| 5 | base | 85.646 | 167.28 | 78.110 |
| 6 | new | 72.400 | 124.94 | 79.384 |
| **中位** | base → new | **85.646 → 70.083s（-15.56s，-18.2%）** | **169.07 → 118.54s（-29.9%）** | **78.11 → 77.09s（-1.3%，噪声内）** |

均值墙钟基线 85.292s、新代码 70.435s（-17.4%）。收益全部来自消除 109 次子 JVM 固定开销（预写 case JSON 快照替代每子 JVM 解析 YAML、`logback-child.xml` 避免滚动日志初始化、父进程按选中 `requires` 并集预探测环境并编码下发、`interleaveByGroup` 按 checker 族交错避免字母序把 Viper 全堆队尾），纯求解耗时基本不变，证明未通过跳过求解或缩短超时换速度。另：Viper 的 Python `set` 顺序受随机 hash seed 影响会放大 `verify_ms` 波动，子 JVM 默认固定 `PYTHONHASHSEED=1`（尊重显式环境变量覆盖，镜像内 CI 早已显式传 1）。

- **进程内存采样快路径**：基线每 100ms 起 `ps -p <pid> -o rss=` 子进程并派生监控逻辑分散在 `Elle`/`Viper` 两处，现统一为 [utils.java](../src/main/java/util/utils.java) Linux `/proc/<pid>/status` `VmRSS` 直读加安全 `ps` 回退（5s 超时强杀）与共享 `ProcessMemoryMonitor`。同机交替 A,B,B,A,A,B 微基准（每 JVM 40 预热 + 200 样本，三次中位的中位）基线 **1111.7µs**（1088.2/1111.7/1127.9µs）→ 新实现 **73.4µs**（72.7/73.4/73.9µs），**快 15.15x**；P95 由约 1.4ms 降至 0.16–0.21ms。
- **`reg` 薄 classpath 直跑的真实收益边界**：`dev.py reg` 用 `test-compile` 加从 Surefire XML 提取 `java.class.path` 拼薄 classpath（缺 XML 才回退 `dependency:build-classpath`），跳过 shade 打包。实测 `reg --only scan-stable --strict`（2 例）两次外层 6.784s / 6.669s，对照 `mvn -B -DskipTests package`（5.84/5.98s）加 shaded jar 运行（1.11/1.04s）合计 6.952s / 7.018s——热态极小用例只快约 0.3s。其价值在于去掉固定 shade 打包环节并直接透传 `--only`/`--probe` 等参数，长求解用例仍由求解器耗时主导。

### GitHub Actions 基线 step 耗时与本轮缓存配置（远端命中收益待二次运行实测）

基线 commit `ec0d391` 的 GitHub Actions 元数据（`CI` run `52788488045`、`Docker Image CI` run `52788487875`，按各 step `started_at`/`completed_at` 差值）：

| 工作流 / Job | 基线 Job 墙钟 | 主要慢 step（基线实测） | 本轮针对性优化 |
| --- | --- | --- | --- |
| `CI` / `frontend` | 76s（整条 `CI` 100s） | 安装 Chromium **32s**、`npm ci` 7s、构建 10s、生产预览测试 9s | `actions/cache`（固定 commit SHA）缓存 `~/.cache/ms-playwright`，命中时只跑 `npx playwright install --only-shell chromium` 不带 `--with-deps`；`npm ci --no-audit --no-fund` |
| `CI` / `backend` | 61s | 边界与文档检查 **30s**（其中 `check_docs.py` 本身基线 26.5s） | `python_flags` 懒缓存使 `check_docs.py` 降到约 1.6s，预期该 step 大头被消除（远端实测以 Actions 为准） |
| `CI` / `java` | 49s | `mvn -B -Pslow-tests package` 等 Java 回归与打包 **39s** | 保留全量非原生 220 项与 JDBC 驱动检查，不通过减测试换时间；`ElleTest` 包路径修正后不再因错位重编 |
| `CI` / `java-native` | 85s | 原生 JUnit **59s**、原生依赖安装 16s | 保留原生 50 项全跑，属于合并前必要门禁 |
| `Docker Image CI` / `build-image` | 266s | `Build Docker image` **253s**（每次从零编译 MonoSAT、apt、pip、Maven、npm） | 根 `Dockerfile` 改 `-Dmaven.test.skip=true package`、npm 加 BuildKit 缓存挂载与 `--no-audit --no-fund`；`docker-image.yml` 启用 `setup-buildx-action` + `cache-from: type=gha`、`cache-to: type=gha,mode=max,ignore-error=true`（`mode=max` 保留中间 `runtime_dependencies` 阶段缓存） |
| `Docker Image CI` / `web-smoke` | 279s | 安装 `npm ci` 与 Chromium **217s**、Chromium 冒烟 50s | 同加 Playwright 浏览器缓存与 `npm ci --no-audit --no-fund`；基线中该 job 比 `build-image` 还慢，缓存命中后可显著移出关键路径 |
| `Docker Image CI` / `fixed-regression` | 103s | 镜像内 strict 回归 **97s** | 保留镜像内 `regression.RegressionSuite --strict` 全量 109 例判定不削减 |

**未验证边界**：远端 GHA 的 `type=gha` 与 Playwright 缓存此前未配置，本轮推送 `main` 后的首轮远端构建属于冷写缓存，`build-image` 首轮不会体现 GHA 层缓存命中收益；远端缓存命中后的 step 与 Job 耗时未在二次远端运行实测（**未验证**），不以本地 BuildKit 热缓存 18.81s 外推为 GitHub 远端实测值。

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
