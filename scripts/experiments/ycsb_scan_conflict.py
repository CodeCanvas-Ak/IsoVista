"""Run isolated same-key update/delete lock controls on H2 and PostgreSQL."""

import argparse
import json
import subprocess
from pathlib import Path

from predicate import postgres
from run import JAR, docker_json, sha256, write_json


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--image", default="isovista:scan3")
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    args.output.mkdir(parents=True)
    source = Path(__file__).resolve().with_name("ScanConflict.java")
    cli = docker_json("image", "inspect", args.image)[0]["Id"]
    pg = docker_json("image", "inspect", "postgres:16-alpine")[0]["Id"]
    write_json(args.output / "images.json", dict(cli=cli, postgres=pg, source_sha256=sha256(source)))
    with postgres(pg) as container:
        for engine, network in (("h2", "none"), ("postgres", "container:" + container)):
            cmd = ["docker", "run", "--rm", "--init", "--network", network,
                   "-v", f"{source}:/ScanConflict.java:ro", cli, "timeout", "-k", "5s", "90s",
                   "java", "-cp", JAR, "/ScanConflict.java", engine]
            log = args.output / f"{engine}.jsonl"
            with log.open("wb") as stream:
                subprocess.run(cmd, stdout=stream, check=True)
            evidence = [json.loads(line) for line in log.read_bytes().splitlines()]
            if [row["jdbc_isolation"] for row in evidence] != [2, 4]:
                raise ValueError("Missing isolation controls")
            for row in evidence:
                print(engine, row)


if __name__ == "__main__":
    main()
