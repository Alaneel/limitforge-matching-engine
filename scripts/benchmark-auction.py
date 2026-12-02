#!/usr/bin/env python3
"""Paired, same-driver auction batch benchmark; no builds or downloads implied."""

import argparse
from datetime import datetime, timezone
from decimal import Decimal, InvalidOperation
import hashlib
import json
import os
from pathlib import Path
import platform
import shutil
import statistics
import subprocess
import sys
import tempfile
import time


ROOT = Path(__file__).resolve().parents[1]
DRIVER = ROOT / "benchmarks/auction/AuctionPriceLevels.java"
JVM_FLAGS = ["-Xms256m", "-Xmx256m", "-Dlogback.configurationFile=logback-benchmark.xml"]
IGNORED_ENV = ["JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS", "JDK_JAVAC_OPTIONS", "CLASSPATH"]
ENV_KEYS = ["javaVersion", "vmName", "osName", "osArch", "availableProcessors"]
CONFIG_KEYS = ["orders", "levels", "warmup", "iterations", "seed"]
RESULT_KEYS = set(CONFIG_KEYS + ENV_KEYS + ["samplesNs", "executions", "closingPrice"])


class BenchmarkError(Exception):
    pass


def arguments():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--baseline-jar", required=True, type=Path)
    parser.add_argument("--candidate-jar", type=Path, default=ROOT / "target/limitforge-engine-1.0.0.jar")
    parser.add_argument("--orders", type=int, default=4096)
    parser.add_argument("--levels", default="2,32,256,2048", help="unique even price-level counts, comma-separated")
    parser.add_argument("--warmup", type=int, default=5)
    parser.add_argument("--iterations", type=int, default=7)
    parser.add_argument("--forks", type=int, default=2)
    parser.add_argument("--seed", type=int, default=42)
    parser.add_argument("--output", type=Path, help="new JSON file; existing paths are never overwritten")
    args = parser.parse_args()
    try:
        levels = [int(value.strip()) for value in args.levels.split(",")]
    except ValueError:
        parser.error("--levels must be a comma-separated list of integers")
    if not 4 <= args.orders <= 32768:
        parser.error("--orders must be between 4 and 32768")
    if not 1 <= len(levels) <= 8 or len(levels) != len(set(levels)):
        parser.error("--levels must contain 1 to 8 unique counts")
    if any(value < 2 or value > 8192 or value % 2 for value in levels):
        parser.error("each level count must be even and between 2 and 8192")
    if any(args.orders % (2 * value) for value in levels):
        parser.error("--orders must be divisible by twice every level count")
    if not 0 <= args.warmup <= 20 or not 1 <= args.iterations <= 31 or not 1 <= args.forks <= 8:
        parser.error("bounds: --warmup 0..20, --iterations 1..31, --forks 1..8")
    if not -(2**63) <= args.seed < 2**63:
        parser.error("--seed must fit a signed Java long")
    work = args.orders * sum(levels) * (args.warmup + args.iterations) * args.forks * 2
    if work > 1_000_000_000:
        parser.error("requested scan-work budget exceeds 1 billion; reduce orders/levels/iterations/forks")
    args.levels = levels
    for name in ("baseline_jar", "candidate_jar"):
        path = getattr(args, name).resolve()
        if not path.is_file():
            parser.error("--" + name.replace("_", "-") + " must name an existing JAR file: " + str(path))
        setattr(args, name, path)
    if not DRIVER.is_file():
        parser.error("same-source driver is missing: " + str(DRIVER))
    if args.output is not None:
        if args.output.exists() or args.output.is_symlink():
            parser.error("--output must be a new file (will not overwrite): " + str(args.output))
        args.output = args.output.resolve()
        if not args.output.parent.is_dir():
            parser.error("--output parent directory must already exist")
    args.java = shutil.which("java")
    args.javac = shutil.which("javac")
    if not args.java or not args.javac:
        parser.error("java and javac must be available on PATH (Java 17+)")
    return args


def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1_048_576), b""):
            digest.update(block)
    return digest.hexdigest()


def invoke(command, env, timeout, label):
    # Spool unexpected logging to temporary files rather than unbounded Python RAM.
    with tempfile.TemporaryFile() as output, tempfile.TemporaryFile() as errors:
        try:
            result = subprocess.run(command, cwd=ROOT, env=env, stdout=output, stderr=errors,
                                    timeout=timeout, check=False)
        except subprocess.TimeoutExpired as error:
            raise BenchmarkError(label + " timed out") from error
        output.seek(0)
        errors.seek(0)
        stdout = output.read(65_537)
        stderr = errors.read(65_537)
    if len(stdout) > 65_536 or len(stderr) > 65_536:
        raise BenchmarkError(label + " emitted more than 64 KiB on an output stream")
    if result.returncode:
        detail = stderr.decode("utf-8", errors="replace").strip()[:2000]
        raise BenchmarkError(label + " exited " + str(result.returncode) + (": " + detail if detail else ""))
    if stderr.strip():
        raise BenchmarkError(label + " emitted unexpected stderr: " + stderr.decode("utf-8", errors="replace")[:2000])
    return stdout.decode("utf-8")


def unique_object(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError("duplicate JSON key: " + key)
        result[key] = value
    return result


def validate(text, config, expected_environment):
    try:
        result = json.loads(text, object_pairs_hook=unique_object)
    except (ValueError, TypeError) as error:
        raise BenchmarkError("driver stdout must be one JSON object: " + str(error)) from error
    if not isinstance(result, dict) or set(result) != RESULT_KEYS:
        raise BenchmarkError("driver JSON fields do not match the expected contract")
    for key, value in config.items():
        if type(result[key]) is not int or result[key] != value:
            raise BenchmarkError("driver config mismatch: " + key)
    samples = result["samplesNs"]
    if not isinstance(samples, list) or len(samples) != config["iterations"] or any(
            type(value) is not int or not 0 < value <= 120_000_000_000 for value in samples):
        raise BenchmarkError("driver samplesNs must contain exactly iterations positive integer samples <=120s")
    if type(result["executions"]) is not int or result["executions"] != config["orders"] // 4:
        raise BenchmarkError("driver execution count differs from orders/4")
    expected_price = Decimal(10000 + config["levels"] // 2) / 100
    try:
        price = Decimal(result["closingPrice"]) if isinstance(result["closingPrice"], str) else None
    except InvalidOperation as error:
        raise BenchmarkError("driver closingPrice is not an exact decimal string") from error
    if price is None or not price.is_finite() or price != expected_price:
        raise BenchmarkError("driver closingPrice differs from " + format(expected_price, ".2f"))
    environment = {key: result[key] for key in ENV_KEYS}
    if any(not isinstance(environment[key], str) or not environment[key].strip() for key in ENV_KEYS[:-1]):
        raise BenchmarkError("driver environment strings must be nonempty")
    if type(environment["availableProcessors"]) is not int or environment["availableProcessors"] < 1:
        raise BenchmarkError("driver availableProcessors must be a positive integer")
    if expected_environment is not None and environment != expected_environment:
        raise BenchmarkError("JVM/OS/processor environment changed between paired runs")
    return result, environment


def benchmark(args):
    started = datetime.now(timezone.utc).isoformat(timespec="seconds").replace("+00:00", "Z")
    start_clock = time.monotonic()
    deadline = start_clock + 600
    jar_paths = {"baseline": args.baseline_jar, "candidate": args.candidate_jar}
    artifacts = {name: {"path": path.name, "sha256": sha256(path)} for name, path in jar_paths.items()}
    driver_hash = sha256(DRIVER)
    env = os.environ.copy()
    for name in IGNORED_ENV:
        env.pop(name, None)
    env["LC_ALL"] = "C"
    environment = None
    run_order, results = [], []
    with tempfile.TemporaryDirectory(prefix="limitforge-auction-") as classes:
        invoke([args.javac, "--release", "17", "-cp", str(args.baseline_jar), "-d", classes, str(DRIVER)],
               env, 60, "driver compilation")
        pair = 0
        for levels in args.levels:
            builds = {name: {"forks": []} for name in artifacts}
            config = {"orders": args.orders, "levels": levels, "warmup": args.warmup,
                      "iterations": args.iterations, "seed": args.seed}
            for fork in range(1, args.forks + 1):
                order = ("baseline", "candidate") if pair % 2 == 0 else ("candidate", "baseline")
                pair += 1
                for build in order:
                    remaining = deadline - time.monotonic()
                    if remaining <= 0:
                        raise BenchmarkError("total orchestration time exceeded 600 seconds")
                    run_order.append({"sequence": len(run_order) + 1, "levels": levels, "fork": fork, "build": build})
                    command = [args.java, *JVM_FLAGS, "-cp", classes + os.pathsep + str(jar_paths[build]),
                               "AuctionPriceLevels", *(str(config[key]) for key in CONFIG_KEYS)]
                    text = invoke(command, env, min(120, remaining),
                                  build + " levels=" + str(levels) + " fork=" + str(fork))
                    receipt, environment = validate(text, config, environment)
                    builds[build]["forks"].append({"fork": fork, "samplesNs": receipt["samplesNs"],
                        "medianNs": statistics.median(receipt["samplesNs"]),
                        "executions": receipt["executions"], "closingPrice": receipt["closingPrice"]})
            for build in builds.values():
                build["medianOfForkMediansMs"] = statistics.median(
                    fork["medianNs"] for fork in build["forks"]) / 1_000_000
            results.append({"levels": levels, **builds, "speedupBaselineOverCandidate":
                builds["baseline"]["medianOfForkMediansMs"] / builds["candidate"]["medianOfForkMediansMs"]})
    if sha256(DRIVER) != driver_hash or any(sha256(jar_paths[name]) != info["sha256"] for name, info in artifacts.items()):
        raise BenchmarkError("driver or JAR changed during measurement; results discarded")
    return {
        "schemaVersion": 1, "measuredAtUtc": started,
        "metric": {
            "name": "median-of-fork-medians", "unit": "ms",
            "timedRegion": "one full OrderMatchingEngine.processOrders(batch) call",
            "aggregation": "median of per-JVM fork sample medians; not pooled samples",
            "speedup": "baseline median-of-fork-medians / candidate median-of-fork-medians; >1 favors candidate",
            "excludes": ["JVM startup", "input generation", "result validation", "engine shutdown", "network", "persistence"],
            "notMeasured": ["p99", "per-order latency", "production capacity"],
        },
        "driver": {"path": DRIVER.relative_to(ROOT).as_posix(), "sha256": driver_hash, "compiledAgainst": "baseline", "release": 17},
        "artifacts": artifacts, "jvmFlags": JVM_FLAGS,
        "orchestrator": {"pythonVersion": platform.python_version(), "java": Path(args.java).name, "javac": Path(args.javac).name,
                         "ignoredEnvironmentVariables": IGNORED_ENV, "LC_ALL": "C",
                         "elapsedSeconds": round(time.monotonic() - start_clock, 3)},
        "workload": {"orders": args.orders, "levels": args.levels, "warmup": args.warmup,
                     "iterations": args.iterations, "forks": args.forks, "seed": args.seed},
        "environment": environment, "runOrder": run_order, "results": results,
    }


def main():
    args = arguments()
    try:
        report = benchmark(args)
        text = json.dumps(report, indent=2, allow_nan=False) + "\n"
        if args.output is None:
            sys.stdout.write(text)
        else:
            # Exclusive creation also protects against a file appearing during the run.
            with args.output.open("x", encoding="utf-8") as output:
                output.write(text)
        return 0
    except (BenchmarkError, OSError, UnicodeError, ValueError) as error:
        print("benchmark-auction: " + str(error), file=sys.stderr)
        return 1
    except KeyboardInterrupt:
        print("benchmark-auction: interrupted", file=sys.stderr)
        return 130


if __name__ == "__main__":
    sys.exit(main())
