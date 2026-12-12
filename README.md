# IsoVista

IsoVista is a black-box database isolation checking system. It generates or loads transaction histories, executes workloads on supported databases, checks histories with multiple algorithms, and visualizes counterexamples and runtime profiles.

## Current capabilities

- Check read-write register and list-append histories with integrated C4, PolySI, VeriStrong, Viper, and Elle-based checkers.
- Check configured RC, RR, RA, TCC, SI, and SER specifications, subject to each checker's model and assumptions.
- Collect histories through JDBC collectors for MySQL, PostgreSQL, MariaDB, and H2.
- Upload existing histories, inspect dependency graphs, and download bug artifacts.
- Monitor runtime information and checker stage profiles through the Web UI.
- Compare SI checkers on archived histories under shared Docker resource limits and rebuild reports offline.
- Reduce supported PolySI counterexamples and independently recheck the resulting dependency cycle.

Feature support depends on the selected history model and external runtime. See [ROADMAP.md](ROADMAP.md) for exact registration names, current limitations, and verification status.

## Architecture

![IsoVista architecture](docs/images/arch.png)

## Run this checkout with Docker

```bash
docker build -t isovista:local .
docker run --name isovista-demo --rm -d -p 127.0.0.1:8080:8080 -p 127.0.0.1:8000:8000 isovista:local
```

Run these commands from the repository root. The Web UI listens at `http://127.0.0.1:8080` and the backend at `http://127.0.0.1:8000`. The demo uses packaged histories and needs no running database. [Local SI demo](docs/guides/use-cases.md#demonstrate-si-with-uploaded-histories)

Download the ZIP archives before stopping the demo with `docker stop isovista-demo`. Docker removes the demo container and its local results after it stops.

The published upstream image is available as `ghcr.io/hengxin/isovista:main`. To run the locally built image on a remote host, set `VITE_BACKEND_URL` to an address the browser can reach.

```bash
docker run --name IsoVista \
  -e VITE_BACKEND_URL=http://<server-address>:8000/ \
  -p 8080:8080 -p 8000:8000 --rm -d \
  isovista:local
```

Generated workloads require a dedicated test database. JDBC collectors create one private table per collection in the `dbtest` database or schema and remove that table when the run ends.

## Local development

Prerequisites:

- JDK 11 for Java builds and tests
- Node.js 24 and npm for the frontend
- Python 3.10 with `backend/requirements.txt` (the CI baseline)
- Additional native or external dependencies for MonoSAT, VeriStrong, Viper, Elle, and database integration tests

The verified commands, startup order, configuration keys, and current environment constraints are maintained in [ROADMAP.md](ROADMAP.md). Frontend-specific commands are in [frontend/README.md](frontend/README.md). Local MySQL and PostgreSQL Compose files are documented in [scripts/standalone/README.md](scripts/standalone/README.md).

## History input

### Read-write register

Text operations use `r/w(key, value, session id, txn id)`:

```text
w(1,0,0,0)
w(2,0,0,0)
w(1,1,1,1)
r(2,0,1,2)
```

### List-append

IsoVista can load Jepsen/Elle-style list-append histories. See the [Jepsen history format](https://github.com/jepsen-io/history) and the existing examples under `examples/histories/`.

## Usage and extension guides

- Find the guide or design document you need. [Documentation index](docs/README.md)
- [Reproduce the SI checker comparison](docs/guides/run-si-experiment.md). Run a Docker-budgeted YAML experiment and regenerate the figures from its archive.
- Shorten a PolySI counterexample while retaining a verified cycle. [Offline history reduction](docs/guides/run-history-reduction.md)
- [Contributing guide](CONTRIBUTING.md): development workflow, change expectations, and pull-request checklist.
- Walk through the SI demo, checker comparisons, and generated workloads. [Use cases](docs/guides/use-cases.md)
- [How to check a new database](docs/development/how-to-check-a-new-database.md): current collector extension steps.
- [How to implement a new checker](docs/development/how-to-implement-a-new-checker.md): current checker contract and registration.
- [Target-state designs](docs/plans/README.md): proposed designs, not implemented features.
- [Single-person implementation roadmap](docs/plans/11-roadmap.md): prioritized stages and acceptance criteria.

## Known limitations

- The backend defaults to one worker and gives each run its own input and work directory. Concurrent runs still share machine resources.
- Native libraries and external checkers require a compatible runtime. A successful frontend build does not prove that the full checking pipeline works.
- Large workloads can exhaust local resources. Start with small histories and record timeout, OOM, and execution errors separately from semantic verdicts.

## Related projects

- [PolySI](https://github.com/amnore/PolySI)
- [Viper](https://github.com/Khoury-srg/Viper)
- [Elle](https://github.com/jepsen-io/elle)
- [elle-cli](https://github.com/ligurio/elle-cli)
