# Contributing to IsoVista

Start a focused branch from `main`. Use the [code map](ROADMAP.md#12-按任务定位) to find an existing component and its tests before writing new code. Reproduce problems with a sanitized fixture or a disposable database. When changing a writer, check downstream readers and older archives.

## Reuse, module boundaries and single sources

- **Explicit registries over runtime scanning**: `db.type` is registered by [CollectorRegistry](src/main/java/collector/CollectorRegistry.java) and checker classes by [CheckerCatalog](src/main/java/checker/CheckerCatalog.java). Add a new collector/checker to those lists; `test` scope Reflections tests cross-check them against a full classpath scan, so production code and the shaded JAR never pay runtime scan costs and never depend on `reflections`/`javassist` (both are `test` scope).
- **Shared process monitoring**: JVM/native memory sampling reuses [ProcessMemoryMonitor](src/main/java/util/ProcessMemoryMonitor.java) and [utils](src/main/java/util/utils.java) (`/proc` fast path with bounded `ps` fallback). Do not add ad-hoc polling threads per checker; close monitors and child streams in `finally`/try-with-resources.
- **Compiler and test boundaries**: Java bytecode target is `maven.compiler.release` (`25`) in `pom.xml` with Maven's default `maven-compiler-plugin` version and explicit Lombok (`1.18.42`) `annotationProcessorPaths`; test tag selection (`native,slow` default exclusion, `slow-tests` and `native-tests` profiles) lives in `pom.xml` only. JUnit discovery and Maven test selection must share `package == directory` (enforced in L0).
- **JDK 25 native access**: Surefire `argLine`, isolated checker workers (`IsolatedCheckerRunner`), `RegressionSuite` forked JVMs and native benchmark `-cp` launches pass `--enable-native-access=ALL-UNNAMED` explicitly (before `-cp`, never copying all parent JVM args). The executable shaded JAR manifest sets `Enable-Native-Access: ALL-UNNAMED` for `java -jar` (CLI and Web child processes), which does not cover `-cp` children. Pure JDBC source-mode checks do not need it. Native gates also set `--illegal-native-access=deny` via `JAVA_TOOL_OPTIONS` and assert `skipped == 0` so unconfigured JVMs fail loudly instead of silently skipping. Runtime and test images keep the full Temurin 25 JDK (`ScanConflict.java` runs in source-file mode).
- **Frontend single sources**: `npm run test:unit` wraps `node --test` and is used by both `scripts/dev.py` and CI. Browser configs share [playwright.config.js](frontend/playwright.config.js) via spread in `playwright.dev.config.js` (Vite dev server, no build) versus `playwright.config.js` (built `dist/` preview).

## Error codes, logging and diagnostic bundles

- **Error codes**: `backend/diagnostics.py` is the single source for `error_code_for(status, detail)` and redaction (`without_database_password`, `sanitize_database_url`, `redact_config_text`, `redact_log_text`). HTTP exceptions return `{"detail": ..., "code": ...}` (with legacy `message` preserved on `/stop` conflicts); keep `detail` human-readable and do not change route return shapes covered by tests without updating tests.
- **Frontend error text**: Vue components extract failure messages via [extractErrorMessage](frontend/src/utils/errorMessage.js) instead of repeating `response.data.detail || ...` branches; backend non-2xx bodies with `detail` or `message` both work.
- **Diagnostics**: `GET /diagnostics/bundle` (optional `run` query parameter for one archived/active run, or no parameter for environment-wide context) reuses the existing streaming download helper and returns a zip of redacted config, metadata, bounded log tails (`tail_file`) and environment facts. Locally `python scripts/dev.py diag` produces the same redaction rules for `config.properties` and `.local/dev-logs/` logs. Never include raw passwords, tokens or unredacted JDBC URLs.
- **Logging**: backend Python uses `logging.getLogger("isovista.backend")` (no bare `print`); modified Java classes use SLF4J (`@Slf4j` / `LoggerFactory`) rather than ad-hoc console prints, and clean up temporary directories in `finally` even when checks throw.

## Layered checks (L0–L3) and local debug loops

[scripts/dev.py](scripts/dev.py) is the single developer CLI for layered gates. Global flags (`--backend`, `--container`, `--image`) go **before** the subcommand; subcommand flags go after. By default `auto` runs Maven natively on Linux with JDK 25 and `mvn` on `PATH`, and otherwise reuses a running container passed via `--container` (or creates persistent `isovista-dev-runner` with `isovista-m2` volume and `isovista-test-env:local`). Reused containers are validated to run Temurin 25 for `java`, `javac` and Maven; old JDK 11 containers fail fast with rebuild instructions.

| Layer | Budget and timing | What runs | What is intentionally kept out |
| --- | --- | --- | --- |
| L0 | <5s; every edit | `check_docs.py` in-process, Java package/dir check, Python AST, `git diff --check` | Maven compile, packaging, browsers |
| L1 | <1min; focused local edit | Changed-file mapped JUnit classes (Surefire XML checked for `tests > 0`), backend/scripts/experiment unittests, docs check, frontend unit and Vite dev-mode browser tests; Java/Python/frontend streams run in parallel, Java stream serialized by a cross-process lock | Shade JAR build, `npm run build`, production preview, native-only tests unless a native test changed, full regression matrix |
| L2 | Pre-merge full gate | `-Pslow-tests package`, `CheckJdbcDrivers`, `-Pnative-tests test`, all Python suites, frontend unit/build/Chromium | Docker image build, real-database chain IT, 109-case strict matrix |
| L3 | Pre-release real environment | Builds current checkout into a runtime image (unless `--image` given), runs strict regression (109 cases), real-chain backend IT (`ISOVISTA_REAL_CHAIN_IT=1`) and Docker Web Chromium smoke | Publishing (`:main` tag is only published by `docker-image.yml` on `main` after gates pass) |

Common invocations (run from repository root):

```sh
python scripts/dev.py l0
python scripts/dev.py l1
python scripts/dev.py l1 --files src/test/java/util/TransactionPlanTest.java
python scripts/dev.py --container isovista-dev-runner l1 --tests TransactionPlanTest
python scripts/dev.py l2
python scripts/dev.py l3
python scripts/dev.py reg --only si-dgraph-reject --jobs 4
python scripts/dev.py build
python scripts/dev.py diag
```

Debugging notes:

- `l1 --tests` runs only those Java tests unless `--files` is also given.
- For Python suites, `dev.py` lazily probes interpreters (inside the Python stream, by real `import`, cached per process) for the modules each suite actually needs. Backend modules are parsed from `backend/requirements.txt` (mapping `python-multipart` to `multipart`) plus `pyparsing` from `graph_view.py`; experiments probes `yaml` and `matplotlib`. `ISOVISTA_PYTHON` only adds a preferred candidate path for suites whose imports all succeed (for example, pointing `ISOVISTA_PYTHON` at an experiments interpreter that lacks `pydot` does not steal the backend run, which falls back to the repo `.venv`). Machine-specific Python paths are never hardcoded in the repo.
- `reg` runs `mvn -B test-compile` and executes `regression.RegressionSuite` from `target/test-classes` plus `target/classes` (thin classpath, no shade packaging). It forwards `--only`, `--probe`, `--strict`, `--jobs` and anything after `--`.
- `build` runs `mvn -B -Dmaven.test.skip=true package` to build the shaded JAR without compiling tests. Full production artifact confidence belongs to `l2`/`l3` and CI.
- Regression forks set `PYTHONHASHSEED=1` by default (override by exporting a non-empty `PYTHONHASHSEED`) so Viper's Python `set` iteration order does not cause multi-second random drift across runs; regression tasks are interleaved across checker families to avoid tail-heavy serialization under `--jobs`.

## Where to document a change

| Reader needs | Update |
| --- | --- |
| A reusable implementation or integration boundary | [Code map](ROADMAP.md) or [extension guides](docs/development/) |
| A runnable example and its limits | [Task guides](docs/README.md) (link new pages from README or an existing guide so they are reachable) |
| A UI decision shared across screens | [Interaction conventions](frontend/DESIGN.md) |
| An acceptance criterion or observed measurement | [Plans](docs/plans/README.md) or dated [validation records](docs/validation.md) |

Turn recurring agent or developer mistakes into tests, Linters or `scripts/check_docs.py` checks instead of appending prose rules. Keep private instructions (`AGENTS.md`, `NEXT_SESSION_HANDOFF.md`, `OPTIMIZATION_ISSUES.md`, `.local/`) local and untracked; they are ignored by Git and excluded from Docker context.

Before pushing, run:

```sh
python -B -m unittest discover -s scripts -p test_check_docs.py
python -B -m unittest discover -s scripts -p test_dev.py
python scripts/check_docs.py
```

`check_docs.py` checks worktree files directly (staging is not required). It enforces links/anchors, reachability from `README.md`, documented script paths, Python/Java CLI options, `.properties` keys/checkers/`db.type` values, third-party isolation from project changes, the `ROADMAP.md` size budget and CI doc-gate presence.

In the pull request describe the behavior change, [checks](ROADMAP.md#22-环境与常用命令) and results, and any unverified dependencies. Inspect the staged diff for credentials and personal material.
