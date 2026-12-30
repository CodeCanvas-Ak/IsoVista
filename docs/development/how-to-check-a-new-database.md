# Add a JDBC collector

Start with a disposable database and a dedicated `dbtest` namespace. For a scheduled SQL predicate, use [ScheduledCollector](../../src/main/java/collector/ScheduledCollector.java) and [PredicateType](../../src/main/java/workload/PredicateType.java). The register path below assumes long keys and values.

## Register the driver and collector

Add the driver to [pom.xml](../../pom.xml) and the packaged [driver probe](../../scripts/standalone/CheckJdbcDrivers.java). Follow [MySQLCollector](../../src/main/java/collector/mysql/MySQLCollector.java) for discovery. [RegisterCollectorTest](../../src/test/java/collector/RegisterCollectorTest.java) checks CLI registration, including the two PostgreSQL strategies. Web database choices live in [Configuration.vue](../../frontend/src/features/configuration/Configuration.vue).

## Reuse the register lifecycle

Extend [RegisterCollector](../../src/main/java/collector/RegisterCollector.java). Call `Collector.createRegisterTable(schemaType, columns)` with `"SCHEMA"` (PostgreSQL/H2) or `"DATABASE"` (MySQL/MariaDB) and the dialect's column definitions. Pass the run's `registerTable` (`dbtest.variables_<uuid>` field in `Collector`) to each fresh client from `newClient`. The three-argument [DBClient](../../src/main/java/collector/DBClient.java) constructor defaults to the shared legacy table `dbtest.variables` — do not use it for concurrent runs.

[Collector.collectRegisters](../../src/main/java/collector/Collector.java) owns session execution, cleanup and committed-history projection. Reuse it to keep shutdown handling and [capture evidence](../guides/capture-registers.md) intact.

## Adapt SQL only where required

For preloaded registers, keep zero initialization and fail on missing rows. If the dialect changes placeholder order, adapt `writeSql` and `bindWrite` together. [POSTGRES](../../src/main/java/collector/postgresql_reproduce/PostgreSQLClient.java) deliberately uses an empty table, missing-as-zero reads, upserts and a random delay. Use [POSTGRES-SAVE](../../src/main/java/collector/postgresql/PostgreSQLCollector.java) for preloaded PostgreSQL comparisons.

## Verify the adapter

Check the [packaged JAR](../../ROADMAP.md#22-环境与常用命令) against the target database. Inspect actual isolation, boundary values, rollback and retry, concurrent runs, and [cleanup after stopping](../../scripts/standalone/README.md#stop-a-running-jdbc-workload). A detected driver only proves discovery. Record the versions and combinations actually exercised, including Web if exposed.
