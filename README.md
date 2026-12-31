# IsoVista

IsoVista is a black-box database isolation checking system. It generates or loads transaction histories, executes workloads on supported databases, checks histories with multiple algorithms, and visualizes counterexamples and runtime profiles.

Start with the [upload walkthrough](docs/guides/use-cases.md#demonstrate-si-with-uploaded-histories) or browse the [documentation index](docs/README.md). The [code map](ROADMAP.md) lists current features and limitations. The [milestones](docs/plans/11-roadmap.md) define acceptance criteria. [Validation records](docs/validation.md) describe the tested versions, workloads and limits.

## Run this checkout with Docker

```bash
git submodule update --init --recursive
docker build -t isovista:local .
docker run --name isovista-demo --rm -d -p 127.0.0.1:8080:8080 -p 127.0.0.1:8000:8000 isovista:local
```

Run these commands from the repository root. The Web UI listens at `http://127.0.0.1:8080` and the backend at `http://127.0.0.1:8000`. For a first run, turn on **Skip Generator**, choose **Read-Write Register(Text)**, upload the [valid SI example](benchmarks/regression/si-valid-accept/history.txt), select **Snapshot Isolation(PolySI)** and click **Start**. The expected result is `accept`. Uploads require no running database.

Download the ZIP archives before stopping the demo with `docker stop isovista-demo`. Docker removes the demo container and its local results after it stops.

The [Docker workflow](.github/workflows/docker-image.yml) updates `ghcr.io/codecanvas-ak/isovista:main` after fixed regressions and browser tests pass. Build locally to include changes from this checkout. The demo has no authentication. Keep both ports bound to loopback. For a shared deployment, put an authenticated reverse proxy in front of both services and limit request size and storage. Set `VITE_BACKEND_URL` to the browser-facing API URL and `ISOVISTA_WEB_ORIGINS` to a comma-separated list of allowed UI origins. The default allows loopback origins. The application checks a 64 MiB file limit after multipart parsing. Use `ISOVISTA_MAX_UPLOAD_BYTES` to adjust it.

Generated register workloads use a private table per collection in the `dbtest` namespace. Predicate workloads can use several tables. Use a [disposable database](scripts/standalone/README.md) and check cleanup after a forced stop.

## What you can check

- Load register or list-append histories. For generated register workloads, use a dedicated MySQL, PostgreSQL, MariaDB or H2 database.
- Reproduce a [concurrent insert between two SQL range reads](docs/guides/predicates.md#range-insert) and check the complete row sets with RangeSnapshot and Viper.
- See which row a concurrent insert displaces in an [ordered YCSB scan](docs/guides/ycsb-scan.md).
- Compare [SmallBank balance reads across a transfer](docs/guides/predicates.md#smallbank-balance) on H2 and PostgreSQL.
- Check whether the [RUBiS auction summary and bid history](docs/guides/predicates.md#rubis-bid) agree across a new bid.
- Find a [timeline post invisible in both committed states](docs/guides/predicates.md#twitter-timeline) after a concurrent unfollow and post.
- Compare [hospital shift write skew](docs/guides/doctor-duty.md) across H2, PostgreSQL, MySQL and MariaDB. Trace [transaction retries on CockroachDB](docs/guides/doctor-duty.md#cockroachdb) and compare [TiDB transaction modes](docs/guides/doctor-duty.md#tidb). The duty experiments also cover YugabyteDB, OceanBase, MongoDB, Dgraph, DB9 and YDB through product-specific scripts.
- Choose from C4, PolySI, PolySER, VeriStrong, Viper, Elle and workload-specific checkers. See the [supported formats and isolation levels](src/main/resources/isovista-checkers.json).
- Inspect counterexamples and performance profiles, download original artifacts, compare SI checkers under Docker limits, or reduce PolySI counterexamples offline.

## How a run works

```mermaid
flowchart LR
    UI[Vue] --> API[FastAPI queue] --> CLI[Java CLI]
    EXP[Python experiments] --> CLI
    CLI --> Plan[Transaction plan] --> DB[JDBC capture] --> H[Frozen history]
    CLI --> Import[Import] --> H
    H --> Check[Compatible checkers] --> Archive[Results and evidence]
    Archive --> API
    Archive --> Reports[Offline analysis]
```

## History input

### Read-write register

Each text operation is `r(key,value,session,txn)` or `w(key,value,session,txn)` with non-negative key/value/session integers and no spaces inside parentheses. `txn=-1` records an aborted write (`w` only) and commits nothing.

```text
w(1,0,0,0)
w(2,0,0,0)
w(1,1,1,1)
r(2,0,1,2)
```

### List-append

For a [Jepsen-style](https://github.com/jepsen-io/history) list-append history, use the [accepted EDN example](benchmarks/regression/elle-list-append-accept/history.edn) with the Elle checker. The register and list formats carry different semantics.

## Development

See [setup and test commands](ROADMAP.md#22-环境与常用命令), [task guides](docs/README.md) and [contributing](CONTRIBUTING.md). Local Java builds and the Docker images use Temurin JDK 25 and Maven 3.9. Native libraries and external checkers require a compatible runtime. Use small inputs first and record timeouts, out-of-memory events and errors separately from semantic verdicts.

## Related projects

- [PolySI](https://github.com/amnore/PolySI)
- [Viper](https://github.com/Khoury-srg/Viper)
- [Elle](https://github.com/jepsen-io/elle)
- [elle-cli](https://github.com/ligurio/elle-cli)
