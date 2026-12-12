# Contributing to IsoVista

Start from `main` on a focused branch. Use the [code map](ROADMAP.md) for current behavior and [task guides](docs/README.md) for setup and extension steps. Coding agents should also read [AGENTS.md](AGENTS.md).

## Before opening a pull request

- Test the behavior that changed using the [relevant checks](ROADMAP.md#22-环境与常用命令). Use disposable databases and sanitized histories.
- For configuration, API, result or graph changes, check all affected consumers across Java, FastAPI, Vue and the experiment scripts. Check older archives when changing a reader.
- Document current behavior in the code map, usage in the corresponding guide, and proposed behavior in [plans](docs/plans/README.md). Link to the owning document instead of copying its instructions.
- Keep generated output, credentials, personal material and local overrides out of Git. Review any dependency upgrade separately from feature changes.

In the pull request, describe the problem, the user-visible change, the exact checks and results, and any unverified dependencies or limitations.
