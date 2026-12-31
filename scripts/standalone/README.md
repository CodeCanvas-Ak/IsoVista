# Standalone Test Databases

Use Docker Compose v2 from the repository root. These disposable development databases publish host ports using fixed sample credentials. Use them only on an isolated test host.

## Start a database

Choose one service.

```bash
# MySQL
docker compose -f scripts/standalone/mysql/docker-compose.yml up -d

# PostgreSQL
docker compose -f scripts/standalone/postgres/docker-compose.yml up -d
```

Use these JDBC settings for a local CLI or Web worker.

| Service | JDBC URL | Database | User | Password |
| --- | --- | --- | --- | --- |
| MySQL | `jdbc:mysql://127.0.0.1:3306/dbtest` | `dbtest` | `dbtest` | `dbtest_pwd` |
| PostgreSQL | `jdbc:postgresql://127.0.0.1:5432/dbtest` | `dbtest` | `dbtest` | `dbtest_pwd` |

For preloaded registers use [MYSQL](../../src/main/java/collector/mysql/MySQLCollector.java) or [POSTGRES-SAVE](../../src/main/java/collector/postgresql/PostgreSQLCollector.java). `POSTGRES` uses the empty-table reproduction strategy. Each register collection creates and drops a private table in `dbtest`.

## Inspect and stop

```bash
# Follow logs
docker compose -f scripts/standalone/mysql/docker-compose.yml logs -f
docker compose -f scripts/standalone/postgres/docker-compose.yml logs -f

# Stop and remove containers; named volumes remain
docker compose -f scripts/standalone/mysql/docker-compose.yml down
docker compose -f scripts/standalone/postgres/docker-compose.yml down
```

The Compose files specify `latest` and named volumes. For reproducible runs pin a version and check that the volume mounts the data directory used by that image.

## Stop a running JDBC workload

From the repository root, use Python 3.11 or newer with the backend dependencies, Docker, and Java on PATH. Build the shaded JAR with JDK 25. To rebuild the local runtime and test images for Java 25 development from the repository root:

```sh
docker build -t isovista:local .
docker build -f scripts/standalone/test-env.Dockerfile -t isovista-test-env:local .
``` Run this on Windows to exercise the Web worker's private stop pipe and Job Object.

```sh
mvn -B -DskipTests package
python scripts/standalone/stop_jdbc.py target/DBTest-1.0-SNAPSHOT-shaded.jar --engine all
```

Choose `postgres` (default), `mysql`, `mariadb`, or `all`. The probe starts Uvicorn in a temporary workspace and creates disposable PostgreSQL 16, MySQL 9.3 or MariaDB 11.4 containers on loopback ports. It needs no existing database or credentials. MySQL and MariaDB use a dedicated JDBC user. The probe enables metadata lock instrumentation only in its disposable containers.

Windows also supports three fault-injection modes. Run each against a newly packaged JAR.

```sh
python scripts/standalone/stop_jdbc.py target/DBTest-1.0-SNAPSHOT-shaded.jar --engine all --mode no-job
python scripts/standalone/stop_jdbc.py target/DBTest-1.0-SNAPSHOT-shaded.jar --engine all --mode hard
python scripts/standalone/stop_jdbc.py target/DBTest-1.0-SNAPSHOT-shaded.jar --engine all --mode worker-crash
```

With `no-job`, the probe denies Job Object attachment. Java runs the JDBC shutdown hooks and keeps the root PID alive for tree termination. With `hard`, the probe closes the private control pipe before the stop request reaches the process. The worker must report the exact locked table in both archives. With `worker-crash`, the probe starts a separate backend in its temporary workspace and terminates that backend while Java holds a database lock. It checks the pending workspace marker against the database inventory before and after a recovery run. In both interruption modes the probe checks the leftover table is still identifiable after the next run and disposes of the entire temporary database.

In a real Web run, `JDBC cleanup unconfirmed` means the worker saw a pending register-table operation. A marker precedes CREATE and is removed after DROP. Check the named table in the original database and verify ownership before any manual cleanup. Do not infer presence or absence from the marker alone. This diagnostic covers register collectors and requires the updated worker and JAR.

PostgreSQL must show a granted RowExclusiveLock with an UPDATE. For InnoDB the probe joins the JDBC session to a granted table write lock and a transaction with modified rows. It then checks both archive files, repeat cancellation, workspace removal, session closure and preservation of an unrelated table. A second run must finish on the same database. Each container is removed after its check.

## Inspect possible JDBC leftovers without modifying the database

Stop or account for active runs first. An active register collector normally has a pending marker. Inspect local evidence from the project root.

```sh
python backend/jdbc_cleanup.py
python backend/jdbc_cleanup.py --root . --run run_0123456789abcdef0123456789abcdef --inventory tables.txt
```

Replace the example UID with the Web run ID. For an optional inventory, export this read-only query from the original database as UTF-8, one table name per line without a header:

```sql
SELECT table_name FROM information_schema.tables WHERE table_schema = 'dbtest';
```

The tool never connects to a database. It matches only Web UUIDs and register table names, merges evidence from workspace markers and failed or stopped archives, and does not read credentials. Compare one database at a time. `visible` confirms a matching name in the supplied snapshot. `not_visible` may reflect permissions, a stale snapshot or the wrong database. `unchecked` means there was no snapshot. None of these establishes ownership.

Exit codes are 0 for no matching evidence, 1 for candidates to review and 2 for incomplete inspection or invalid arguments. Missing markers cannot rule out leftovers from earlier versions, lost workspaces or other workloads. Keep workspaces private. They may contain histories, logs and configuration files from older workers. The current Web worker sends the runtime configuration over a private pipe and requires a matching JAR. Use `ISOVISTA_JAR` to select that build. Regular CLI invocations still read the specified properties file.
