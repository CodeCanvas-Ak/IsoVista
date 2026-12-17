# AGENTS.md

## 先读这里

- 若根目录存在本地 `NEXT_SESSION_HANDOFF.md`，先读它补充最近会话上下文。该文件已由 `.gitignore` 和 `.dockerignore` 排除，长期事实以代码和验证记录为准。
- 开始任务前先读 [ROADMAP.md](ROADMAP.md) 的「代码地图」「配置与运行」「当前风险」「执行路线」。它是当前代码事实的唯一常驻入口，代码核对基线记录在该文件顶部。
- [平台设计](docs/plans/README.md)记录目标与缺口。实施顺序只看[路线图](docs/plans/11-roadmap.md)。
- 实现状态以源码和测试为准。外部 checker、数据库、原生库或 Docker 未实际验证时，明确写「未验证」。

## 按任务定位

Java 路径相对 `src/main/java/`，其他路径相对仓库根目录。具体用法看[指南索引](docs/README.md)。

| 任务 | 先读 | 修改入口 |
| --- | --- | --- |
| 主流程、配置 | [配置键](ROADMAP.md#21-配置键) | `Main.java`、`config/Config.java`、`util/ConfigParser.java` |
| Checker | [接入步骤](docs/development/how-to-implement-a-new-checker.md) · [兼容性设计](docs/plans/checking-and-analysis.md#checker) | `checker/`、`src/test/java/`、`benchmarks/regression/` |
| 数据库 | [接入步骤](docs/development/how-to-check-a-new-database.md) · [采集设计](docs/plans/workload-and-history.md#capture) | `collector/`、`pom.xml`、`scripts/standalone/` |
| 生成与历史 | [计划设计](docs/plans/workload-and-history.md#plan) | `generator/`、`history/`、`examples/histories/` |
| 队列与 API | [FastAPI 与 Vue 契约](ROADMAP.md#14-fastapi-与-vue-契约) | `backend/`、`frontend/src/api/` |
| 前端展示 | [前端指南](frontend/README.md) | `frontend/src/features/` |
| 实验、分析与归约 | [SI 实验](docs/guides/run-si-experiment.md) · [离线归约](docs/guides/run-history-reduction.md) · [实验设计](docs/plans/checking-and-analysis.md#experiment) | `benchmarks/experiments/`、`scripts/experiments/` |

## 全仓约束

1. 从仓库根目录运行程序。Java、后端和脚本均使用相对路径，包括 `config.properties`、`current/`、`result/`、`third_party/` 和根目录 shaded JAR。
2. 不手改 `third_party/` 内的 Viper、MonoSAT 或 vendored 文件；升级依赖单独评审，不与业务改动混合。
3. 修改配置键、运行结果字段或 API 时，同步核对 Java、FastAPI、Vue 三方消费者，并更新 ROADMAP。
4. 不提交 `target/`、`node_modules/`、`dist/`、`current/`、`result/`、缓存或本地环境覆盖文件。
5. 不删除或弱化失败测试来换取通过，不用未运行的检查声称验证完成。
6. 用户已授权每轮开发完成后合并本轮改动、提交并推送到 `origin/main`。先等审查结束并完成核查和验收，检查暂存范围，排除私有资料和无关改动。推送后核对远端提交及 CI。只读任务不改仓库。未经另行授权不手动发布、不改写历史、不强推。

## 验证入口

[分层命令和测试环境](ROADMAP.md#22-环境与常用命令)按改动选择。局部快测目标 30 秒内，优先跑相关类或模块。涉及原生 checker、外部进程或完整历史矩阵时单独跑全量验证，核对实际发现数和跳过项。JDK 25 与项目 Lombok 不兼容，先用 JDK 11 复核。

## 开发约定（oil-dev）

- 快测：`mvn -B -Dtest={target} test`（JDK 11）。前端改完后在 `frontend/` 跑 `npm run build`。
- 重测：`mvn -B clean test`。涉及 Web 流程时补后端启动与 API 冒烟。
- 门禁：`mvn -B -DskipTests package`、`python -m compileall -q backend`、`cd frontend && npm ci && npm run build`。发布前再跑 `docker build --no-cache -t isovista .`。
- 高风险：`src/main/java/checker/**`、`src/main/java/Main.java`、`backend/main.py`、`Dockerfile`、`config.properties`。
- 禁改：`third_party/**`。

## 多智能体协作（豆包 CLI）

- 本项目优先使用豆包 CLI 派发可独立完成的探索、实现和审查。主 Agent 负责拆分任务、跟踪进度、核对实际 diff、处理冲突和运行验收。
- 豆包 CLI 的所有任务使用 DeepSeek V4.1 Flash（`person-deepseek-v4-1-flash-261017`）。派发、续接和重试时都要显式指定 `--model`，禁止自动选模或回退到其他系列。该模型不可用时由主 Agent 自行完成任务。
- 在 Windows 先用 `doubao.cmd model list --json` 核对当前账号可用的模型 ID 和 `efforts`。常规审查用 `high`，涉及并发语义等复杂问题时用 `xhigh`。重要实现优先选该模型支持的最高档。
- 在命令开头用 `-C` 指定项目根目录。审查可以在同一工作区读取当前改动。多个 Agent 并行写入时，按任务隔离 worktree，并在提示中写清可改文件、验证命令和交付标准。用 `--resume <会话ID>` 续接原任务。
- 只读审查提示中限制文件写入，使用 `--permission-mode ask_always`。非交互调用若卡在工具确认，主 Agent 可用 `-p -` 传入选定代码和 diff，请审查器直接分析输入，并核实工作区变化。派发时沿用本仓库的禁止修改目录及提交、推送约定。

### 等待与验收

- 派发后记录任务、进程和会话 ID。长时间思考、暂时无输出或单次等待超时，均不能作为终止进程的理由。继续等待并跟踪状态，期间可以推进其他独立工作。
- 若本地输出中断或进程异常退出，先用 `doubao.cmd -C (Get-Location).Path --export <会话ID>` 只读核对原会话。仍在运行就继续等待，已返回就读取完整答复。确认失败后再续接或重试，避免重复派发。
- 只要本轮仍有任务在运行、结果未取回或审查意见未核查，就只能汇报进度，不能宣布任务完成。收到全部结果后，主 Agent 逐条对照当前源码、实际 diff 和验证证据，说明采纳或不采纳的依据。实施任务中修复确认的问题并复验，再汇报最终结果。若确有阻塞，明确说明未完成事项。

```powershell
doubao.cmd -C (Get-Location).Path -p "只读审查当前图接口改动，按文件和行号汇报缺陷。" --model person-deepseek-v4-1-flash-261017 --effort high --permission-mode ask_always --json
```
