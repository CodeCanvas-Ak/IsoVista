# Contributing to IsoVista

Start a focused branch from `main`. Use the [code map](ROADMAP.md#12-按任务定位) to find an existing component and its tests before writing new code. Reproduce problems with a sanitized fixture or a disposable database. When changing a writer, check downstream readers and older archives.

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
python scripts/check_docs.py
```

The script checks worktree files directly (staging is not required). It enforces links/anchors, reachability from `README.md`, documented script paths, Python/Java CLI options, `.properties` keys/checkers/`db.type` values, third-party isolation from project changes, the `ROADMAP.md` size budget and CI doc-gate presence.

In the pull request describe the behavior change, [checks](ROADMAP.md#22-环境与常用命令) and results, and any unverified dependencies. Inspect the staged diff for credentials and personal material.
