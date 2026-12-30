# IsoVista documentation

[Start IsoVista with Docker](../README.md#run-this-checkout-with-docker) from the repository root. Use the Web walkthrough to check a history without a running database.

## Run and investigate

| Task | Guide |
| --- | --- |
| Upload a history, inspect a conflict or download the evidence | [Web walkthrough](guides/use-cases.md) |
| Start disposable MySQL or PostgreSQL services | [Standalone databases](../scripts/standalone/README.md) |
| Try register, list-append, blind-write, YCSB or SmallBank examples | [Run a workload default](guides/transaction-plans.md#workload-defaults) |
| Save, validate or execute a register workload | [Transaction plans](guides/transaction-plans.md) |
| Record actual reads, transaction attempts and controlled interleavings | [Capture a register workload](guides/capture-registers.md) |
| Preview and run a register parameter sweep | [Plan a sweep and run a pilot](guides/run-si-experiment.md#preview-a-parameter-sweep) |
| Compare PolySI, SMT_SI and Viper on imported or PostgreSQL histories with fixed limits | [Run and resume a comparison](guides/run-si-experiment.md) |
| Compare SMT_SER and PolySER on imported or captured histories | [Serializability comparison](guides/run-si-experiment.md#compare-serializability-checkers) |
| Resume a run, recover partial evidence or check a new capture | [Resume](guides/run-si-experiment.md#resume-and-regenerate) · [Recover](guides/run-si-experiment.md#recover-an-interrupted-capture) · [Verify](guides/run-si-experiment.md#verify-replay-and-recapture) |
| Locate missing behaviors and generate targeted schedules | [Coverage](guides/run-si-experiment.md#register-behaviour-coverage) · [Adaptive sampling](guides/run-si-experiment.md#run-an-adaptive-coverage-campaign) |
| Synthesize dependencies and explain differences between schedules | [Single writer](guides/run-si-experiment.md#compile-a-dependency-graph) · [Version and session order](guides/run-si-experiment.md#solve-version-and-session-orders) |
| Minimize a rejected history and verify the remaining cycle | [Offline reduction](guides/run-history-reduction.md) |
| Reproduce a phantom and check complete result sets | [SQL range reads](guides/predicates.md#range-insert) |
| Compare Stock-Level items and stock versions across a commit | [TPC-C Stock-Level subset](guides/predicates.md#stock-level) |
| Inspect a bounded scan after a concurrent insert | [YCSB Scan](guides/ycsb-scan.md) |
| Check cross-table balances before and after a transfer | [SmallBank Balance](guides/predicates.md#smallbank-balance) |
| Compare an auction leader, count and public bids | [RUBiS StoreBid](guides/predicates.md#rubis-bid) |
| Check followed authors and timeline posts across a commit | [Twitter timeline](guides/predicates.md#twitter-timeline) |
| Compare write skew across relational and distributed databases | [Doctor duty and InnoDB](guides/doctor-duty.md) · [CockroachDB](guides/doctor-duty.md#cockroachdb) · [TiDB](guides/doctor-duty.md#tidb) · [YugabyteDB](guides/doctor-duty.md#yugabytedb) · [OceanBase](guides/doctor-duty.md#oceanbase) |
| Trace native transactions, retries and failover | [MongoDB](guides/doctor-duty.md#mongodb) · [Dgraph](guides/doctor-duty.md#dgraph) · [YDB](guides/doctor-duty.md#ydb) · [DB9 cloud](guides/doctor-duty.md#db9) |

## Develop and extend

| Task | Start here |
| --- | --- |
| Find code, configuration, test commands or known limitations | [Code map](../ROADMAP.md) · [Contributing](../CONTRIBUTING.md) |
| Extend the Java pipeline | [Add a checker](development/how-to-implement-a-new-checker.md) · [Add a database](development/how-to-check-a-new-database.md) |
| Change a control, status or chart | [Interaction conventions](../frontend/DESIGN.md) · [Components and browser tests](../frontend/README.md) |
| Check past measurements, database versions and limitations | [Validation records](validation.md) |
| Review milestone acceptance criteria, remaining items, and platform design | [Milestones](plans/11-roadmap.md) · [Platform goals and design](plans/README.md) |
