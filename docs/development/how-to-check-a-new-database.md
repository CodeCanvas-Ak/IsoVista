# Add a JDBC collector

Use [MySQLCollector](../../src/main/java/collector/mysql/MySQLCollector.java) as a working example for read-write registers. Start with a disposable database and a dedicated `dbtest` namespace. Follow the [capture guide](../guides/capture-registers.md) to inspect attempts and committed histories.

## Register the driver and collector

1. Add a JDK 11 compatible JDBC driver to [pom.xml](../../pom.xml). Load the driver explicitly only if auto-discovery fails.
2. Create a package under `src/main/java/collector/`. Extend [Collector](../../src/main/java/collector/Collector.java) with the key and value types you support. Expose a public static `NAME` and a public constructor accepting `Properties`.
3. Choose a unique [registration name](../../ROADMAP.md#21-配置键). `Main` discovers subclasses by reflection and selects the name supplied in `db.type`. Add a matching option to [Configuration.vue](../../frontend/src/features/configuration/Configuration.vue) if Web users need it.

## Reuse the register lifecycle

| Method | Responsibility |
| --- | --- |
| `collect` | Call `collectRegisters` with a factory that returns a fresh client per session and uses the run's `registerTable` |
| `createTable` | Create a private table with key and value types that cover the workload |
| `createVariables` | Establish the initial state. Use `initializeRegisterRows` for prepopulated zero values |
| `dropDatabase` | Remove only this collection's private table with `dropRegisterTable` |

The shared implementation runs sessions, closes clients, removes uncommitted transactions and adds the initial writes. A nonempty workload with no committed transaction fails. Keep this behavior when adding a dialect.

## Adapt SQL only where required

[DBClient](../../src/main/java/collector/DBClient.java) handles JDBC isolation, commit, rollback and retry. It reads with `SELECT val FROM <table> WHERE var=?` and writes with `UPDATE <table> SET val=? WHERE var=?`. The default client raises an error on a missing register.

Override `writeSql` and `bindWrite` together when parameter order or types differ. Define missing-row behavior explicitly. For example, the [PostgreSQL reproduction client](../../src/main/java/collector/postgresql_reproduce/PostgreSQLClient.java) uses an upsert and interprets a missing row as the initial zero. Its random delay is specific to that strategy.

## Verify the adapter

- Follow the [build instructions](../../ROADMAP.md#22-环境与常用命令) and [register isolation tests](../../src/test/java/collector/RegisterCollectorTest.java). Keep credentials in local configuration.
- Check the actual database isolation, initial reads, read-after-write values, transaction order and cleanup on a small generated workload. Exercise rollback and retry with a controlled failure.
- For a Web option, repeat the case through FastAPI and inspect the submitted configuration and archive. Record the database and driver versions and mark unverified combinations explicitly.
