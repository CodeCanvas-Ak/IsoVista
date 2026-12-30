"""Read-only inventory of Web register tables that may need operator review."""
import argparse
import json
import re
import sys
from pathlib import Path

RUN = re.compile(r"run_[0-9a-f]{32}")
TABLE = re.compile(r"dbtest\.variables_[0-9a-f]{32}")
WARNING = "JDBC cleanup unconfirmed. Check table(s) "


def pending_tables(workspace):
    return sorted(item.stem for item in workspace.iterdir()
                  if item.suffix == ".pending" and TABLE.fullmatch(item.stem)
                  and not item.is_symlink() and item.is_file())


def inspect_root(root, run=None):
    candidates = {}
    issues = []
    found = False
    for folder in ("workspaces", "result"):
        parent = root / folder
        if not parent.is_dir():
            continue
        for path in parent.iterdir():
            if not RUN.fullmatch(path.name) or (run and path.name != run):
                continue
            if path.is_symlink() or not path.is_dir():
                continue
            found = True
            if folder == "workspaces":
                for table in pending_tables(path):
                    candidates.setdefault((path.name, table), []).append("workspace")
                continue
            for name in ("metadata.json", "run.json"):
                file = path / name
                if file.is_symlink():
                    issues.append(f"{path.name}/{name}: symbolic link")
                    continue
                try:
                    entry = json.loads(file.read_text(encoding="utf-8"))
                    if not isinstance(entry, dict) or entry.get("run_id") != path.name:
                        raise ValueError()
                    if entry.get("status") not in ("Stopped", "Failed", "stopped", "failed"):
                        continue
                    error = entry.get("error") or ""
                    if not isinstance(error, str):
                        raise ValueError()
                    if WARNING not in error:
                        continue
                    tables = error.rsplit(WARNING, 1)[1].split(", ")
                    if not all(TABLE.fullmatch(table) for table in tables):
                        raise ValueError()
                    for table in set(tables):
                        candidates.setdefault((path.name, table), []).append(name)
                except FileNotFoundError:
                    continue  # an interrupted worker may never have published either file
                except (OSError, ValueError):
                    issues.append(f"{path.name}/{name}: unreadable or invalid record")
    if run and not found:
        issues.append("Requested Web run not found")
    elif not any((root / name).is_dir() for name in ("workspaces", "result")):
        issues.append("Expected workspaces or result under the selected root")
    return candidates, issues


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=Path.cwd())
    parser.add_argument("--run", help="restrict inspection to one Web run UID")
    parser.add_argument("--inventory", type=Path, help="one visible dbtest table name per line, without schema")
    try:
        args = parser.parse_args(argv)
        if args.run is not None and not RUN.fullmatch(args.run):
            parser.error("expected run_ followed by 32 lowercase hexadecimal digits")
        candidates, issues = inspect_root(args.root, args.run)
        visible = None
        if args.inventory:
            visible = {"dbtest." + line.strip() for line in args.inventory.read_text(encoding="utf-8-sig").splitlines()}
        rows = []
        for (uid, table), sources in sorted(candidates.items()):
            state = "unchecked" if visible is None else "visible" if table in visible else "not_visible"
            rows.append(dict(run_uid=uid, table=table, evidence=sources, inventory=state))
        print(json.dumps(dict(candidates=rows, issues=issues), indent=2))
        return 2 if issues else 1 if rows else 0
    except SystemExit as error:
        return int(error.code or 0)
    except (OSError, UnicodeError) as error:
        print(f"Cannot read inspection inputs: {type(error).__name__}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())
