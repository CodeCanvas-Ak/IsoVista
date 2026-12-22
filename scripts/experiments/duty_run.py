"""Common command line and provenance for single-product duty experiments."""
import argparse
from pathlib import Path

from predicate import docker_json, read, sha256, write_json


def provenance(script, image):
    script = Path(script)
    files = {script, *(Path(__file__).with_name(name + ".py") for name in
                       ("duty_run", "doctor_duty", "duty_journal", "predicate", "protocol", "run", "analyze"))}
    if script.name == "dgraph_duty.py":
        files.update(script.parent.glob("dgraph_*.py"))
    return {"format": "duty-environment/v1", "entry": script.name, "image": image,
            "scripts": {p.name: sha256(p) for p in sorted(files)}}


def compare(source, current):
    saved = source / "environment.json"
    if saved.is_file():
        original = read(saved)
        if original.get("format") != current["format"] or original.get("mode") != "live":
            raise ValueError("Expected a live duty-environment/v1 capture")
        return [key for key in ("entry", "scripts", "image") if original[key] != current[key]]
    images = recorded_images(source, current["entry"])
    # Missing image metadata cannot prove a difference; only flag image when a record differs.
    image_changed = bool(images) and any(image != current["image"] for image in images)
    return ["scripts_unknown"] + (["image"] if image_changed else [])


def recorded_images(source, entry):
    """Extract checker image IDs from legacy images.json files (never source_cli or capture.json)."""
    if entry == "tidb_duty.py":
        paths = [source / mode / "images.json" for mode in ("optimistic", "pessimistic")]
    else:
        paths = [source / "images.json"]
    images = []
    for path in paths:
        if path.is_file():
            data = read(path)
            value = data.get("cli") or data.get("checker_cli")
            if isinstance(value, str) and value:
                images.append(value)
    return images


def prepare(script, description, default_image, *, journal=False, multi=False):
    parser = argparse.ArgumentParser(description=description)
    parser.add_argument("--image", default=default_image)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--allow-version-change", action="store_true",
                        help="Record a comparison using a different checker image or runner")
    mode = parser.add_mutually_exclusive_group(required=journal)
    if journal:
        mode.add_argument("--live", action="store_true", help="Collect on a disposable database")
    if multi:
        mode.add_argument("--multi-group", action="store_true", help="Exercise two groups and failover")
    mode.add_argument("--recheck", type=Path, help="Recheck archived histories without the database")
    mode.add_argument("--report-only", type=Path, help="Audit archived results without Docker")
    args = parser.parse_args()
    if args.allow_version_change and not args.recheck:
        parser.error("--allow-version-change requires --recheck")
    archive = args.recheck or args.report_only
    output = args.output.resolve()
    source = archive.resolve(strict=True) if archive else output
    if archive and output.is_relative_to(source):
        parser.error("Output must be outside the source archive")
    image = None if args.report_only else docker_json("image", "inspect", args.image)[0]["Id"]
    environment = provenance(script, image)
    changes = compare(source, environment) if args.recheck else []
    if set(changes) - {"scripts_unknown"} and not args.allow_version_change:
        parser.error(f"Different environment {changes}. Use --allow-version-change for a comparison.")
    environment.update(mode="report-only" if args.report_only else ("recheck" if args.recheck else "live"),
                       changes=changes, override=args.allow_version_change)
    output.mkdir(parents=True)
    write_json(output / "environment.json", environment)
    return args, output, source, image
