# IsoVista documentation

Start with the [root README](../README.md) to build and run IsoVista. Consult the [code map](../ROADMAP.md) for current behavior, configuration, and verification records.

| Directory | Contents |
| --- | --- |
| `guides/` | [Local Web demo](guides/use-cases.md), [SI checker comparison](guides/run-si-experiment.md), and [offline history reduction](guides/run-history-reduction.md) |
| `development/` | [Add a checker](development/how-to-implement-a-new-checker.md) or [add a database](development/how-to-check-a-new-database.md) |
| `plans/` | [Design documents](plans/README.md) and [implementation milestones](plans/11-roadmap.md) |
| `images/` | Diagrams and screenshots used by the documentation |

Java sources live in `src/`, the FastAPI service in `backend/`, and the Web client in `frontend/`. `benchmarks/` contains regression and measurement inputs, `examples/` contains sample histories, and `scripts/` contains experiment and local service commands. Run the commands from the repository root unless a guide specifies a different directory.

Runtime archives belong in `result/`. Use `.local/` for private working material and saved local diagnostics. Both are excluded from version control.
