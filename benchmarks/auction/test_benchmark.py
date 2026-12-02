"""Black-box checks; validation cases do not compile or time an engine."""

from decimal import Decimal
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
import zipfile

ROOT = Path(__file__).resolve().parents[2]
CLI = ROOT / "scripts" / "benchmark-auction.py"
SMOKE_JAR = Path(os.environ.get("AUCTION_BENCHMARK_TEST_JAR", ROOT / "target/limitforge-engine-1.0.0.jar")).resolve()


class BenchmarkCliTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.directory = Path(self.temp.name)
        self.report = self.directory / "report.json"
        # A valid archive satisfying file preflight; it intentionally has no engine classes.
        self.jar = self.directory / "placeholder.jar"
        with zipfile.ZipFile(self.jar, "w") as archive:
            archive.writestr("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\n\n")
        # Prevent a regression in preflight from accidentally running an expensive benchmark.
        self.tool_dir = self.directory / "stub-bin"
        self.tool_dir.mkdir()
        for name in ("java", "javac"):
            executable = self.tool_dir / name
            executable.write_text("#!/bin/sh\necho unexpected-tool-start >&2\nexit 97\n", encoding="utf-8")
            executable.chmod(0o700)

    def invoke(self, *extra, smoke_jar=None):
        jar = smoke_jar or self.jar
        env = os.environ.copy()
        if smoke_jar is None:
            env["PATH"] = str(self.tool_dir)
        return subprocess.run(
            [sys.executable, str(CLI), "--baseline-jar", str(jar), "--candidate-jar", str(jar),
             "--orders", "32", "--levels", "2,8", "--warmup", "0", "--iterations", "1", "--forks", "1",
             "--output", str(self.report), *extra],
            cwd=self.directory, env=env, capture_output=True, text=True, timeout=60,
        )

    def assert_preflight_rejects(self, *args):
        result = self.invoke(*args)
        self.assertEqual(result.returncode, 2, (result.stdout, result.stderr))
        self.assertEqual(result.stdout, "")
        self.assertTrue(result.stderr.strip())
        self.assertNotIn("Traceback", result.stderr)
        self.assertNotIn("unexpected-tool-start", result.stderr)
        self.assertFalse(self.report.exists(), "Invalid runs must not publish a report")

    def test_rejects_infeasible_or_ambiguous_level_sweeps(self):
        for levels in ["0", "3", "2,8,8", "2,,8", "2,hello", "6", "32"]:
            with self.subTest(levels=levels):
                self.assert_preflight_rejects("--levels", levels)

    def test_rejects_invalid_process_counts_seed_or_aggregate_work(self):
        cases = [
            ("--orders", "0"), ("--forks", "0"), ("--iterations", "0"),
            ("--warmup", "-1"), ("--seed", str(2**63)),
            ("--orders", "32768", "--levels", "8192", "--warmup", "20", "--iterations", "31", "--forks", "8"),
        ]
        for args in cases:
            with self.subTest(args=args):
                self.assert_preflight_rejects(*args)

    def test_missing_baseline_or_candidate_fails_before_starting_jvm(self):
        missing = str(self.directory / "missing.jar")
        for side in ["--baseline-jar", "--candidate-jar"]:
            with self.subTest(side=side):
                self.assert_preflight_rejects(side, missing)

    def test_previous_result_is_never_overwritten(self):
        original = b"previous result, unchanged\n"
        self.report.write_bytes(original)
        result = self.invoke()
        self.assertEqual(result.returncode, 2, result.stderr)
        self.assertEqual(result.stdout, "")
        self.assertNotIn("unexpected-tool-start", result.stderr)
        self.assertEqual(self.report.read_bytes(), original)

    def test_aggregation_uses_median_of_fork_medians_not_pooled_samples(self):
        # Scripted receipts exercise orchestration and three skewed forks without a JVM or a timer.
        (self.tool_dir / "javac").write_text("#!/bin/sh\nexit 0\n", encoding="utf-8")
        stub = (
            f"#!{sys.executable}\n"
            "import json, sys\nfrom pathlib import Path\n"
            f"counter = Path({str(self.directory / 'stub-count')!r})\n"
            "i = int(counter.read_text()) if counter.exists() else 0\ncounter.write_text(str(i+1))\n"
            "samples = [[1,2,200],[2,4,400],[6,8,10],[3,4,5],[6,50,51],[12,100,102]][i]\n"
            "n,p,w,it,seed = map(int, sys.argv[-5:])\n"
            "print(json.dumps(dict(orders=n, levels=p, warmup=w, iterations=it, seed=seed, "
            "samplesNs=samples, executions=8, closingPrice='100.01', javaVersion='stub', "
            "vmName='stub', osName='stub', osArch='stub', availableProcessors=1)))\n"
        )
        (self.tool_dir / "java").write_text(stub, encoding="utf-8")
        result = self.invoke("--levels", "2", "--forks", "3", "--iterations", "3")
        self.assertEqual(result.returncode, 0, result.stderr)
        report = json.loads(self.report.read_text())
        self.assertEqual([r["build"] for r in report["runOrder"]],
                         ["baseline", "candidate", "candidate", "baseline", "baseline", "candidate"])
        level, = report["results"]
        for name, medians, expected_ns in [("baseline", [2, 4, 50], 4), ("candidate", [4, 8, 100], 8)]:
            self.assertEqual([f["medianNs"] for f in level[name]["forks"]], medians)
            self.assertAlmostEqual(level[name]["medianOfForkMediansMs"], expected_ns / 1_000_000)
        self.assertAlmostEqual(level["speedupBaselineOverCandidate"], 0.5)

    @unittest.skipUnless(SMOKE_JAR.is_file(), "build the engine JAR or set AUCTION_BENCHMARK_TEST_JAR to run the smoke")
    def test_real_same_jar_smoke(self):
        # Functional receipt check only; one cold sample must never assert a speedup or a time threshold.
        result = self.invoke(smoke_jar=SMOKE_JAR)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout, "")
        self.assertEqual(result.stderr, "")
        report = json.loads(self.report.read_text())
        self.assertEqual(report["schemaVersion"], 1)
        self.assertEqual(report["metric"]["unit"], "ms")
        self.assertEqual(report["driver"]["compiledAgainst"], "baseline")
        self.assertEqual(report["workload"], dict(orders=32, levels=[2, 8], warmup=0, iterations=1, forks=1, seed=42))
        digest = hashlib.sha256(SMOKE_JAR.read_bytes()).hexdigest()
        for name in ["baseline", "candidate"]:
            self.assertEqual(report["artifacts"][name]["sha256"], digest)
        self.assertEqual([(r["levels"], r["fork"], r["build"]) for r in report["runOrder"]],
                         [(2, 1, "baseline"), (2, 1, "candidate"), (8, 1, "candidate"), (8, 1, "baseline")])
        self.assertEqual([r["levels"] for r in report["results"]], [2, 8])
        for level, expected_price in zip(report["results"], [Decimal("100.01"), Decimal("100.04")]):
            for name in ["baseline", "candidate"]:
                fork, = level[name]["forks"]
                sample, = fork["samplesNs"]
                self.assertGreater(sample, 0)
                self.assertEqual(fork["medianNs"], sample)
                self.assertEqual(fork["executions"], 8)
                self.assertEqual(Decimal(fork["closingPrice"]), expected_price)
                self.assertAlmostEqual(level[name]["medianOfForkMediansMs"], sample / 1_000_000)
            self.assertAlmostEqual(level["speedupBaselineOverCandidate"],
                                   level["baseline"]["medianOfForkMediansMs"] / level["candidate"]["medianOfForkMediansMs"])


if __name__ == "__main__":
    unittest.main()
