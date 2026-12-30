"""Run a serial, resource-limited register comparison in Docker."""

import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
import time
import uuid
from contextlib import contextmanager
from pathlib import Path

import yaml

from analyze import analyze, sha256, validate_measurement, verify_inputs, verify_limits

from protocol import CAPABILITIES, CAPTURE_INPUTS, CHECKERS, check_group, verify_checker, viper_hash_seed

JAR = "/app/DBTest-1.0-SNAPSHOT-shaded.jar"
MIB = 1024 ** 2
ROOT = Path(__file__).resolve().parents[2]
DRIVER = Path(__file__).with_name("measure.sh").read_bytes()
RUNNER_SHA256 = sha256(Path(__file__))


def write_json(path, value):
    temp = path.with_suffix(".tmp")
    temp.write_bytes((json.dumps(value, indent=2) + "\n").encode("utf-8"))
    temp.replace(path)


def fields(config, required, label):
    if not isinstance(config, dict) or config.keys() != set(required):
        raise ValueError(f"{label} must contain exactly {', '.join(required)}")


def positive(value):
    return type(value) is int and value > 0


def load_config(path, *, frozen=False):
    config = yaml.safe_load(path.read_text(encoding="utf-8"))
    version = config.get("schema_version") if isinstance(config, dict) else None
    if type(version) is not int or version not in (1, 2):
        raise ValueError("Expected schema_version 1 (import) or 2 (capture)")
    keys = ["schema_version", "image", "budget", "repeats", "checkers", "cases"]
    keys.extend(key for key in ("viper_hash_seed", "input_sha256") if key in config)
    fields(config, keys + (["capture"] if version == 2 else []), "experiment")
    if not isinstance(config["image"], str) or not config["image"]:
        raise ValueError("Expected a Docker image")
    budget = config["budget"]
    fields(budget, ("timeout_ms", "memory_mib", "cpus"), "budget")
    if not all(map(positive, budget.values())) or not positive(config["repeats"]):
        raise ValueError("All limits and repeats must be positive integers")
    check_group(config["checkers"], capture=version == 2)
    viper_hash_seed(config)
    seen = set()
    if not isinstance(config["cases"], list) or not config["cases"]:
        raise ValueError("cases must be a non-empty list")
    for case in config["cases"]:
        if not isinstance(case, dict) or "id" not in case:
            raise ValueError("Missing case id")
        name = case["id"]
        if not isinstance(name, str) or not re.fullmatch("[a-z0-9][a-z0-9-]{0,47}", name) or name in seen:
            raise ValueError(f"Invalid or duplicate case id {name!r}")
        seen.add(name)
        if version == 2:
            if frozen:
                for field in CAPTURE_INPUTS:
                    if field in case:
                        case[field] = (path.parent / "plans" / name / (field + ".json")).as_posix()
            continue
        fields(case, ("id", "history", "expected"), "case")
        if (not isinstance(case["history"], str) or not (ROOT / case["history"]).is_file()
                or case["expected"] not in ("accept", "reject", "unknown")):
            raise ValueError(f"Missing history or invalid verdict for {name}")
    verify_inputs(config, ROOT, frozen=False)
    if version == 2:
        import capture
        capture.validate(config, ROOT)
    return config


def docker_json(*args):
    return json.loads(subprocess.check_output(["docker", *args], text=True, timeout=30))


def expand(config):
    cases = []
    for entry in config["cases"]:
        source = ROOT / entry["history"]
        transactions = {
            int(line.rstrip().rsplit(",", 1)[-1].removesuffix(")"))
            for line in source.read_text(encoding="utf-8").splitlines() if line.strip()
        }
        cases.append({
            "id": entry["id"], "expected": entry["expected"],
            "history": f"inputs/{entry['id']}.txt", "sha256": sha256(source),
            "transactions": len(transactions - {-1}),
        })
    return cases, schedule(config, cases)


def schedule(config, cases):
    jobs = []
    checkers = config["checkers"]
    for repeat in range(config["repeats"]):
        offset = repeat % len(checkers)
        for case in cases:
            for checker in checkers[offset:] + checkers[:offset]:
                jobs.append({
                    "id": f"{case['id']}-{checker}-{repeat + 1:03}",
                    "case": case["id"], "checker": checker, "repeat": repeat + 1,
                })
    return jobs


@contextmanager
def archive_lock(root):
    with (root / ".lock").open("a+b") as lock:
        if os.name == "nt":
            import msvcrt
            lock.seek(0)
            msvcrt.locking(lock.fileno(), msvcrt.LK_NBLCK, 1)
        else:
            import fcntl
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        yield


def prepare(config_path, config, archive, resume):
    image = docker_json("image", "inspect", config["image"])[0]
    engine = docker_json("info", "--format", "{{json .}}")
    environment = {key: engine.get(key) for key in
                   ("ServerVersion", "OperatingSystem", "Architecture", "NCPU", "MemTotal", "CgroupVersion", "ID")}
    environment["cpu_model"] = subprocess.check_output(
        ["docker", "run", "--rm", "--network", "none", "--entrypoint", "sh", image["Id"],
         "-c", "grep -m1 'model name' /proc/cpuinfo || uname -m"], text=True, timeout=30).strip()
    plan = {
        "schema_version": config["schema_version"], "budget": config["budget"], "image_id": image["Id"],
        "image_revision": next((value.split("=", 1)[1] for value in image["Config"]["Env"]
                                if value.startswith("ISOVISTA_COMMIT=")), None),
        "environment": environment, "capabilities": {name: CAPABILITIES[name] for name in config["checkers"]},
        "config_sha256": sha256(config_path), "protocol_sha256": sha256(Path(__file__).with_name("protocol.py")),
        "runner_sha256": RUNNER_SHA256, "driver_sha256": hashlib.sha256(DRIVER).hexdigest(),
    }
    manifest = archive / "manifest.json"
    if "viper_hash_seed" in config:
        plan["viper_hash_seed"] = config["viper_hash_seed"]
    by_capture = config["schema_version"] == 2
    if by_capture:
        import capture
        plan["capture_sha256"] = sha256(Path(capture.__file__))
    if resume and manifest.exists():
        previous = json.loads(manifest.read_text(encoding="utf-8"))
        if sha256(archive / "experiment.yaml") != plan["config_sha256"]:
            raise ValueError("Experiment configuration changed")
        cases = previous["cases"] if by_capture else expand(config)[0]
        plan.update(cases=cases, jobs=schedule(config, cases))
        if plan != previous:
            raise ValueError("Resume requires the same runner, Docker environment, limits and histories")
        if by_capture:
            capture.verify_sources(config, archive, ROOT, cases)
    else:
        if resume and set(item.name for item in archive.iterdir()) - {".lock"}:
            raise ValueError("Incomplete preparation. Preserve this archive. For checkpointed captures use verify_delivery.py --recover")
        (archive / "inputs").mkdir()
        (archive / "runs").mkdir()
        shutil.copyfile(config_path, archive / "experiment.yaml")
        if by_capture:
            cases = capture.freeze(config, ROOT, archive, image["Id"], JAR, checkpoint=write_json)
        else:
            cases, _ = expand(config)
            for case, entry in zip(cases, config["cases"]):
                shutil.copyfile(ROOT / entry["history"], archive / case["history"])
            verify_inputs(config, archive, frozen=True)
        plan.update(cases=cases, jobs=schedule(config, cases))
        write_json(manifest, plan)
    for case in cases:
        if not case.get("capture_error") and sha256(archive / case["history"]) != case["sha256"]:
            raise ValueError(f"Snapshot changed for {case['id']}")
    return plan


def mount(source, target, readonly=False):
    return f"type=bind,source={source},target={target}" + (",readonly" if readonly else "")


def read_metrics(path):
    if not path.is_file():
        return {}
    return {key: int(value) if value != "max" else None
            for key, value in (line.split("=", 1) for line in path.read_text().splitlines())}


def container_name(folder):
    return "isovista-experiment-" + hashlib.sha256(os.fsencode(folder)).hexdigest()[:32]


def remove_container(name):
    removed = subprocess.run(["docker", "rm", "-f", name], capture_output=True, text=True, timeout=30)
    if removed.returncode and f"No such container: {name}" not in removed.stderr:
        raise RuntimeError(f"Could not remove experiment container {name}: {removed.stderr.strip()}")


def run_job(plan, case, job, archive, folder):
    limits = plan["budget"]
    memory = str(limits["memory_mib"] * MIB)
    name = container_name(folder)
    deadline = f"{limits['timeout_ms'] / 1000:.3f}s"
    (folder / "check.properties").write_text(
        "db.type=NONE\nworkload.skipgeneration=true\nhistory.type=text\nhistory.path=/input.txt\n"
        f"checker.isolation={CHECKERS[job['checker']]}\noutput.path=/job\n"
        "output.run_id=run_check\nprofiler.enable=true\n", encoding="ascii")
    seed = plan.get("viper_hash_seed") if job["checker"] == "Viper" else None
    seed_env = ["--env", f"PYTHONHASHSEED={seed}"] if seed is not None else []
    command = ["docker", "create", "--name", name, "--network", "none", "--init", *seed_env,
               "--memory", memory, "--memory-swap", memory, "--cpus", str(limits["cpus"]),
               "--env", "ISOVISTA_ROOT=/app", "--workdir", "/tmp", "--entrypoint", "timeout",
               "--mount", mount(folder, "/job"), "--mount", mount(archive / case["history"], "/input.txt", True),
               plan["image_id"], "-k", "1s", deadline, "bash", "-c",
               DRIVER.decode("utf-8").replace("\r\n", "\n"), "measure",
               str(limits["cpus"]), JAR, memory, str(seed) if seed is not None else ""]
    wall_ms = None
    timed_out = False
    attach_exit = None
    try:
        with (folder / "console.log").open("wb") as log:
            subprocess.run(command, stdout=log, stderr=subprocess.STDOUT, check=True, timeout=30)
            start = time.monotonic()
            try:
                attach_exit = subprocess.run(["docker", "start", "-a", name], stdout=log, stderr=subprocess.STDOUT,
                                             timeout=limits["timeout_ms"] / 1000).returncode
            except subprocess.TimeoutExpired:
                timed_out = True
                wall_ms = round((time.monotonic() - start) * 1000)
                subprocess.run(["docker", "kill", name], stdout=log, stderr=subprocess.STDOUT, timeout=30)
            finally:
                if wall_ms is None:
                    wall_ms = round((time.monotonic() - start) * 1000)
        state = docker_json("inspect", "--format", "{{json .State}}", name)
        metrics = read_metrics(folder / "limits.txt")
        usage = read_metrics(folder / "usage.txt")
        result = {
            **job, "wall_ms": wall_ms, "limits": metrics, "limits_verified": verify_limits(metrics, limits),
            "peak_cgroup_bytes": usage.get("peak_bytes"), "cpu_ms": usage.get("cpu_ms"),
            "container_exit": state["ExitCode"],
            "attach_exit": attach_exit, "host_deadline_expired": timed_out,
            "docker_oom_killed": state["OOMKilled"], "cgroup_oom_kills": usage.get("oom_kill"),
            "history_sha256": case["sha256"], "result_path": None, "checker_ms": None, "stages_ms": {},
        }
        status, detail = classify(result, timed_out, state, usage)
        result.update(status=status, detail=detail)
        if status == "completed":
            attach_checker_result(folder, case, job, result)
        return result
    finally:
        remove_container(name)


def classify(result, timed_out, state, usage):
    if state["OOMKilled"] or usage.get("oom_kill", 0):
        return "oom", "Docker or the memory cgroup recorded an OOM kill"
    if timed_out or state["ExitCode"] == 124:
        return "timeout", "Container exceeded the wall-time limit"
    if not result["limits_verified"]:
        return "error", "Container limits could not be verified"
    if state["Running"] or state["ExitCode"] != 0 or result["attach_exit"] != 0:
        return "error", f"Container did not complete successfully (exit {state['ExitCode']})"
    return "completed", None


def attach_checker_result(folder, case, job, measurement):
    record_path = folder / "run_check" / "run.json"
    if not record_path.is_file():
        measurement.update(status="error", detail="Java did not publish a run manifest")
        return
    record = json.loads(record_path.read_text(encoding="utf-8"))
    check = verify_checker(record, job)
    if (record["history_source_sha256"] != case["sha256"]
            or sha256(record_path.with_name("history_source.txt")) != case["sha256"]):
        measurement.update(status="error", detail="Java archive does not match the scheduled input or checker")
        return
    measurement["parsed_sha256"] = check["history_sha256"]
    measurement.update(status=check["status"], detail=check.get("error") or check.get("skipped_reason"),
                       result_path="run_check/run.json", checker_ms=check["duration_ms"], stages_ms=check["stages_ms"])


def run(config_path, archive, resume):
    config = load_config(config_path)
    archive.mkdir(parents=True, exist_ok=resume)
    with archive_lock(archive):
        plan = prepare(config_path, config, archive, resume)
        cases = {case["id"]: case for case in plan["cases"]}
        for job in plan["jobs"]:
            if cases[job["case"]].get("capture_error"):
                continue
            folder = archive / "runs" / job["id"]
            result = folder / "measurement.json"
            if result.is_file():
                validate_measurement(folder, cases[job["case"]], job, plan["budget"], json.loads(result.read_text()))
                continue
            if folder.exists():
                remove_container(container_name(folder))
                folder.rename(folder.with_name(folder.name + ".interrupted-" + uuid.uuid4().hex))
            folder.mkdir()
            try:
                measurement = run_job(plan, cases[job["case"]], job, archive, folder)
            except (OSError, subprocess.SubprocessError, ValueError, KeyError, TypeError) as error:
                measurement = {**job, "status": "error", "detail": str(error), "limits": {},
                               "limits_verified": False, "history_sha256": cases[job["case"]]["sha256"],
                               "wall_ms": None, "checker_ms": None, "peak_cgroup_bytes": None, "stages_ms": {}}
            write_json(result, measurement)
            print(f"{job['id']} {measurement['status']}", flush=True)
        return analyze(archive)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("config", type=Path)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--resume", action="store_true")
    args = parser.parse_args()
    raise SystemExit(run(args.config.resolve(), args.output.resolve(), args.resume))
