# Standalone Test Databases

Docker Compose configurations for local MySQL and PostgreSQL testing. Use these services only as disposable development databases.

## Prerequisites

Install Docker with the Compose v2 plugin. Commands below use `docker compose`, not the legacy `docker-compose` binary.

## Start a database

From this directory:

```bash
# MySQL
docker compose -f mysql/docker-compose.yml up -d

# PostgreSQL
docker compose -f postgres/docker-compose.yml up -d
```

Default development connection settings:

| Service | JDBC URL | Database | User | Password |
| --- | --- | --- | --- | --- |
| MySQL | `jdbc:mysql://127.0.0.1:3306/` | `dbtest` | `dbtest` | `dbtest_pwd` |
| PostgreSQL | `jdbc:postgresql://127.0.0.1:5432/` | `dbtest` | `dbtest` | `dbtest_pwd` |

Select the collector from the registration table in [ROADMAP.md](../../ROADMAP.md). IsoVista creates and removes a private table per collection in the dedicated `dbtest` namespace.

## Inspect and stop

```bash
# Follow logs
docker compose -f mysql/docker-compose.yml logs -f
docker compose -f postgres/docker-compose.yml logs -f

# Stop and remove containers; named volumes remain
docker compose -f mysql/docker-compose.yml down
docker compose -f postgres/docker-compose.yml down
```

The Compose files currently use `latest` images and named volumes. Pin database versions for reproducible experiments, and reset persistent data explicitly when a clean initial state is required.

## Stop a running JDBC workload

From the repository root, use Python 3.11 or newer with the backend dependencies, Docker, and Java on PATH. Build the shaded JAR with JDK 11. Run this on Windows to exercise the Web worker's private stop pipe and Job Object.

```sh
mvn -B -DskipTests package
python scripts/standalone/stop_jdbc.py target/DBTest-1.0-SNAPSHOT-shaded.jar --engine all
```

Choose `postgres` (default), `mysql`, `mariadb`, or `all`. The probe starts Uvicorn in a temporary workspace and creates disposable PostgreSQL 16, MySQL 9.3 or MariaDB 11.4 containers on loopback ports. It needs no existing database or credentials. MySQL and MariaDB use a dedicated JDBC user. The probe enables metadata lock instrumentation only in its disposable containers.

Windows also supports two fault-injection modes. Run each against a newly packaged JAR.

```sh
python scripts/standalone/stop_jdbc.py target/DBTest-1.0-SNAPSHOT-shaded.jar --engine all --mode no-job
python scripts/standalone/stop_jdbc.py target/DBTest-1.0-SNAPSHOT-shaded.jar --engine all --mode hard
```

With `no-job`, the probe denies Job Object attachment. Java runs the JDBC shutdown hooks and keeps the root PID alive for tree termination. With `hard`, the probe closes the private control pipe before the stop request reaches the process. The worker must report the exact locked table in both archives. The probe checks the leftover table is still identifiable after the next run and disposes of the entire temporary database.

In a real Web run, `JDBC cleanup unconfirmed` means the worker saw a pending register-table operation. A marker precedes CREATE and is removed after DROP. Check the named table in the original database and verify ownership before any manual cleanup. Do not infer presence or absence from the marker alone. This diagnostic covers register collectors and requires the updated worker and JAR.

PostgreSQL must show a granted RowExclusiveLock with an UPDATE. For InnoDB the probe joins the JDBC session to a granted table write lock and a transaction with modified rows. It then checks both archive files, repeat cancellation, workspace removal, session closure and preservation of an unrelated table. A second run must finish on the same database. Each container is removed after its check.
