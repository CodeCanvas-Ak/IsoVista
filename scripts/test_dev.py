#!/usr/bin/env python3
"""Fast pure unit tests for dev.py helpers and shared redaction (no Maven/Docker execution)."""

import io
import json
from pathlib import Path
import sys
import tarfile
import tempfile
import types
import unittest
from unittest import mock
import zipfile

sys.path.insert(0, str(Path(__file__).resolve().parent))
import dev  # noqa: E402

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))
from backend import diagnostics  # noqa: E402


class SyncAndPackageTests(unittest.TestCase):
    def test_should_sync_keeps_java_result_package_and_excludes_root_outputs(self):
        self.assertTrue(dev.should_sync_file("src/main/java/checker/result/CheckerResult.java"))
        self.assertTrue(dev.should_sync_file("src/main/java/util/Result.java"))
        self.assertTrue(dev.should_sync_file("pom.xml"))
        self.assertTrue(dev.should_sync_file("benchmarks/regression/si-dgraph-reject/case.yaml"))
        self.assertTrue(dev.should_sync_file("benchmarks/workloads/ycsb/default.properties"))
        self.assertTrue(dev.should_sync_file("benchmarks/doctor-duty/h2.properties"))
        self.assertTrue(dev.should_sync_file("scripts/dev.py"))
        self.assertFalse(dev.should_sync_file("result/frontend-browser/a.png"))
        self.assertFalse(dev.should_sync_file("frontend/node_modules/vue/index.js"))
        self.assertFalse(dev.should_sync_file("src/main/java/target/classes/A.class"))
        self.assertFalse(dev.should_sync_file("scripts/__pycache__/dev.cpython-311.pyc"))
        self.assertFalse(dev.should_sync_file(".local/sync.tar"))
        self.assertFalse(dev.should_sync_file("../outside.py"))

    def test_pack_sync_bytes_uses_whitelist_only_and_does_not_walk_node_modules(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "src/main/java/checker/result").mkdir(parents=True)
            (root / "src/main/java/checker/result/CheckerResult.java").write_text("package checker.result;", encoding="utf-8")
            (root / "frontend/node_modules/pkg").mkdir(parents=True)
            (root / "frontend/node_modules/pkg/index.js").write_text("junk", encoding="utf-8")
            (root / ".git").mkdir()
            (root / ".git/config").write_text("private", encoding="utf-8")
            (root / "result").mkdir()
            (root / "result/out.txt").write_text("out", encoding="utf-8")
            (root / "benchmarks/workloads/ycsb").mkdir(parents=True)
            (root / "benchmarks/workloads/ycsb/default.properties").write_text("workload=test", encoding="utf-8")
            names = set()
            with tarfile.open(fileobj=io.BytesIO(dev.pack_sync_bytes(root))) as tar:
                names = {m.name for m in tar.getmembers()}
            self.assertIn("src/main/java/checker/result/CheckerResult.java", names)
            self.assertIn("benchmarks/workloads/ycsb/default.properties", names)
            self.assertFalse(any(n.startswith(("frontend/", ".git/", "result/")) for n in names))

    def test_package_path_consistency_detects_misplaced_elletest(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "src/main/java").mkdir(parents=True)
            (root / "src/main/java/Main.java").write_text("public class Main {}", encoding="utf-8")
            (root / "src/test/java/checker/elle").mkdir(parents=True)
            (root / "src/test/java/checker/elle/ElleTest.java").write_text("package checker.elle;", encoding="utf-8")
            (root / "src/test/java/WrongTest.java").write_text("package checker.elle;", encoding="utf-8")
            self.assertEqual("", dev.expected_java_package("src/main/java/Main.java"))
            self.assertEqual("checker.elle", dev.expected_java_package("src/test/java/checker/elle/ElleTest.java"))
            bad = dev.find_package_mismatches(root)
            self.assertEqual(1, len(bad))
            self.assertEqual("src/test/java/WrongTest.java", bad[0][0])

    def test_python_syntax_errors(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "backend").mkdir()
            (root / "scripts").mkdir()
            (root / "backend/good.py").write_text("x = 1\n", encoding="utf-8")
            (root / "backend/bad.py").write_text("def broken(:\n", encoding="utf-8")
            errs = dev.python_syntax_errors(root)
            self.assertEqual(1, len(errs))
            self.assertIn("bad.py", errs[0])


class PlanningAndParsingTests(unittest.TestCase):
    def test_plan_l1_never_silently_skips_main_changes(self):
        present = {"TransactionPlanTest", "MainTest", "PolySITest", "NativeOnlyPolyTest"}
        native = {"NativeOnlyPolyTest"}
        p1 = dev.plan_l1(["src/main/java/util/TransactionPlan.java"], present, native)
        self.assertEqual(["TransactionPlanTest"], p1["java_classes"])
        self.assertFalse(p1["java_full_nonnative"])

        unknown = dev.plan_l1(["src/main/java/collector/NewKind.java"], present, native)
        self.assertTrue(unknown["java_full_nonnative"])
        main_changed = dev.plan_l1(["src/main/java/Main.java"], present, native)
        self.assertTrue(main_changed["java_full_nonnative"])
        pom_changed = dev.plan_l1(["pom.xml"], present, native)
        self.assertTrue(pom_changed["java_full_nonnative"])

    def test_plan_l1_separates_native_and_nonnative_tests_and_other_stacks(self):
        present = {"TransactionPlanTest", "NativeOnlyPolyTest"}
        native = {"NativeOnlyPolyTest"}
        plan = dev.plan_l1([
            "src/test/java/util/TransactionPlanTest.java",
            "src/test/java/checker/NativeOnlyPolyTest.java",
            "backend/main.py",
            "scripts/dev.py",
            "scripts/check_docs.py",
            "docs/validation.md",
            "frontend/src/features/runs/RunList.vue",
            ".local/dev-logs/ignore.log",
        ], present, native)
        self.assertEqual(["TransactionPlanTest"], plan["java_classes"])
        self.assertEqual(["NativeOnlyPolyTest"], plan["java_native_classes"])
        self.assertFalse(plan["java_full_nonnative"])
        self.assertTrue(plan["python_backend"] and plan["python_dev_tests"] and plan["python_docs_tests"])
        self.assertTrue(plan["docs_check"] and plan["frontend_unit"] and plan["frontend_browser_dev"])
        only_local = dev.plan_l1([".local/tmp.txt"], present, native)
        self.assertFalse(any(only_local.values()))

    def test_plan_l1_maps_standalone_java_tools_and_flags_unmapped_own_java(self):
        present = {"MainTest"}
        native = set()
        jdbc = dev.plan_l1(["scripts/standalone/CheckJdbcDrivers.java"], present, native)
        self.assertTrue(jdbc["java_jdbc_drivers"])
        self.assertFalse(jdbc["java_scan_conflict_h2"])
        self.assertEqual([], jdbc["java_unmapped"])
        self.assertFalse(jdbc["java_full_nonnative"])
        self.assertEqual([], jdbc["java_classes"])

        scan = dev.plan_l1(["scripts/experiments/ScanConflict.java"], present, native)
        self.assertTrue(scan["java_scan_conflict_h2"])
        self.assertFalse(scan["python_experiments"])
        self.assertFalse(scan["java_jdbc_drivers"])
        self.assertEqual([], scan["java_unmapped"])

        unmapped = dev.plan_l1(
            ["scripts/tools/CustomTool.java", "scripts/standalone/Another.java"], present, native)
        self.assertEqual(["scripts/standalone/Another.java", "scripts/tools/CustomTool.java"],
                         unmapped["java_unmapped"])
        self.assertFalse(unmapped["java_full_nonnative"])
        self.assertEqual([], unmapped["java_classes"])

        excluded = dev.plan_l1([
            "third_party/smt/src/A.java", "target/generated-sources/B.java",
            "frontend/node_modules/pkg/C.java", "result/counterexample/D.java",
        ], present, native)
        self.assertEqual([], excluded["java_unmapped"])
        self.assertFalse(excluded["java_full_nonnative"])
        self.assertFalse(excluded["java_jdbc_drivers"])
        self.assertFalse(excluded["java_scan_conflict_h2"])

        main_src = dev.plan_l1(["src/main/java/util/TransactionPlan.java"],
                              {"TransactionPlanTest"}, native)
        self.assertEqual(["TransactionPlanTest"], main_src["java_classes"])
        self.assertEqual([], main_src["java_unmapped"])

    def test_plan_l1_explicitly_includes_layered_architecture_test_for_java_changes(self):
        arch = dev.ARCHITECTURE_TEST_STEM
        present = {"TransactionPlanTest", arch, "MainTest"}
        native = set()

        targeted = dev.plan_l1(["src/main/java/util/TransactionPlan.java"], present, native)
        self.assertEqual(["LayeredDependencyArchitectureTest", "TransactionPlanTest"], targeted["java_classes"])
        self.assertFalse(targeted["java_full_nonnative"])

        test_only = dev.plan_l1(["src/test/java/util/TransactionPlanTest.java"], present, native)
        self.assertIn(arch, test_only["java_classes"])

        # Full non-native fallback runs default mvn test, which includes the non-tagged architecture test.
        full = dev.plan_l1(["src/main/java/Main.java"], present, native)
        self.assertTrue(full["java_full_nonnative"])

        # Non-Java-only changes do not trigger architecture Java tests.
        for paths in (["backend/main.py"], [".local/tmp.log"],
                      ["scripts/standalone/CheckJdbcDrivers.java"]):
            non_java = dev.plan_l1(paths, present, native)
            self.assertEqual([], non_java["java_classes"], f"unexpected Java classes for {paths}")

        # Absent architecture test stem (older checkout) never invents a nonexistent test class.
        missing = dev.plan_l1(["src/main/java/util/TransactionPlan.java"], {"TransactionPlanTest"}, native)
        self.assertEqual(["TransactionPlanTest"], missing["java_classes"])

    def test_layered_architecture_test_source_has_no_slow_or_native_tags(self):
        src = Path(dev.ROOT) / "src/test/java/checker/LayeredDependencyArchitectureTest.java"
        self.assertTrue(src.is_file(), f"Missing architecture test source: {src}")
        text = src.read_text(encoding="utf-8")
        self.assertNotIn("@Tag(", text, "Architecture test must be non-slow and non-native (both L1 and L2)")
        self.assertIn("class LayeredDependencyArchitectureTest", text)

    def test_surefire_xml_and_thin_classpath(self):
        xml = ('<testsuite tests="12" failures="0" errors="0" skipped="1">'
               '<properties><property name="java.class.path" value="/a:/b/target/classes"/></properties>'
               '</testsuite>')
        totals = dev.parse_surefire_xml_text(xml)
        self.assertEqual({"tests": 12, "failures": 0, "errors": 0, "skipped": 1}, totals)
        nested = ('<testsuites><testsuite tests="3" failures="1" errors="0" skipped="0"/>'
                  '<testsuite tests="4" failures="0" errors="2" skipped="1"/></testsuites>')
        self.assertEqual({"tests": 7, "failures": 1, "errors": 2, "skipped": 1}, dev.parse_surefire_xml_text(nested))
        cp = dev.surefire_classpath_from_xml_text(xml)
        self.assertEqual("/a:/b/target/classes", cp)
        self.assertIsNone(dev.surefire_classpath_from_xml_text("<testsuite/>"))
        thin = dev.build_thin_classpath("/a:/workspace/target/classes:/a", "/workspace/target/classes",
                                        "/workspace/target/test-classes", ":")
        self.assertEqual("/workspace/target/test-classes:/workspace/target/classes:/a", thin)

    def test_parse_unittest_summary(self):
        self.assertEqual((55, 1), dev.parse_unittest_summary("Ran 55 tests in 5.8s\n\nOK (skipped=1)\n"))
        self.assertEqual((12, 0), dev.parse_unittest_summary("Ran 12 tests in 0.1s\nOK\n"))
        self.assertEqual((0, 0), dev.parse_unittest_summary("FAILED (failures=1)\n"))

    def test_backend_python_modules_from_requirements(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "backend").mkdir()
            (root / "backend/requirements.txt").write_text(
                "# comment\npython-multipart~=0.0.9\nfastapi~=0.105.0\nnumpy==1.26.4\n",
                encoding="utf-8")
            self.assertEqual(("fastapi", "multipart", "numpy", "pyparsing"), dev.backend_python_modules(root))

    def test_find_python_checks_real_import(self):
        self.assertIsNotNone(dev.find_python_with_modules(["sys", "json"], ROOT))
        self.assertIsNone(dev.find_python_with_modules(["isovista_missing_module_zz_987654"], ROOT))


class RedactionAndDiagnosticBundleTests(unittest.TestCase):
    def test_error_codes_single_source(self):
        self.assertEqual("UPLOAD_TOO_LARGE", diagnostics.error_code_for(413, "too big"))
        self.assertEqual("NO_ACTIVE_RUN", diagnostics.error_code_for(409, "No active run"))
        self.assertEqual("RUN_CONFLICT", diagnostics.error_code_for(409, "busy"))
        self.assertEqual("RUN_NOT_FOUND", diagnostics.error_code_for(404, "Run not found"))
        self.assertEqual("HTTP_422", diagnostics.error_code_for(422, "unprocessable"))

    def test_redaction_strips_password_and_urls_and_logs(self):
        text = ("db.type=H2\n"
                "db.password=supersecret\n"
                "db.url=jdbc:mysql://u:userpass@localhost/db?password=qsecret&pwd=psecret&passwordPolicy=keep\n"
                "token=tok-secret\n")
        redacted = diagnostics.redact_config_text(text)
        self.assertIn("db.type=H2", redacted)
        for secret in ("supersecret", "userpass", "qsecret", "psecret", "tok-secret"):
            self.assertNotIn(secret, redacted)
        self.assertIn("passwordPolicy=keep", redacted)
        log_line = 'jdbc:postgresql://u:logpass@h/db?token=lsecret {"password": "jsonsecret"}'
        red_log = diagnostics.redact_log_text(log_line)
        for secret in ("logpass", "lsecret", "jsonsecret"):
            self.assertNotIn(secret, red_log)

    def test_build_local_diag_zip_reuses_shared_redaction(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "config.properties").write_text("db.type=H2\ndb.password=never-export\n", encoding="utf-8")
            log_dir = root / ".local/dev-logs"
            log_dir.mkdir(parents=True)
            (log_dir / "l1.log").write_text("password=linepass\ndb.url=jdbc:h2://x?token=tokx\n", encoding="utf-8")
            out = root / "diag.zip"
            dev.build_local_diag_zip(root, out)
            with zipfile.ZipFile(out) as archive:
                for name in archive.namelist():
                    content = archive.read(name).decode("utf-8", errors="replace")
                    self.assertNotIn("never-export", content)
                    self.assertNotIn("linepass", content)
                    self.assertNotIn("tokx", content)
                self.assertIn("config.properties", archive.namelist())

class StreamRunnerTests(unittest.TestCase):
    def test_run_stream_keeps_log_open_during_actions_and_stops_on_failure(self):
        with tempfile.TemporaryDirectory() as tmp:
            log_path = Path(tmp) / "stream.log"
            seen = []

            def ok_action(log):
                log.write("inside ok action\n")
                seen.append("ok")
                return 0, {"n": 1}

            def fail_action(log):
                log.write("inside fail action\n")
                seen.append("fail")
                return 1, None

            never = []

            def should_not_run(log):
                never.append(True)
                return 0, None

            res = dev.run_stream("unit", [("ok", ok_action), ("bad", fail_action), ("skip", should_not_run)], log_path, False)
            self.assertFalse(res["ok"])
            self.assertEqual(["ok", "fail"], seen)
            self.assertEqual([], never)
            self.assertEqual(2, len(res["steps"]))
            text = log_path.read_text(encoding="utf-8")
            self.assertIn("inside fail action", text)
            self.assertIn("[FAIL] bad", text)

            res2 = dev.run_stream("unit2", [("ok", ok_action)], Path(tmp) / "s2.log", False)
            self.assertTrue(res2["ok"])


class L1JavaMappingRunTests(unittest.TestCase):
    def _run_l1(self, files, fake_jbr, extra_plan_patch=None, l0_return=0):
        def sync_streams(streams):
            return [dev.run_stream(name, actions, log, False) for name, actions, log, _lock in streams]

        real_plan_l1 = dev.plan_l1

        def wrapped_plan_l1(changed, stems, native):
            plan = real_plan_l1(changed, stems, native)
            if extra_plan_patch:
                extra_plan_patch(plan)
            return plan

        with tempfile.TemporaryDirectory() as tmp:
            log_dir = Path(tmp) / "dev-logs"
            args = types.SimpleNamespace(
                files=files, tests=None, backend="native", container="unused-container",
                image=None, no_browser=True,
            )
            with mock.patch.object(dev, "LOG_DIR", log_dir), \
                 mock.patch.object(dev, "JavaBackendRunner", return_value=fake_jbr), \
                 mock.patch.object(dev, "plan_l1", side_effect=wrapped_plan_l1), \
                 mock.patch.object(dev, "run_streams_parallel", side_effect=sync_streams), \
                 mock.patch.object(dev, "run_l0", return_value=l0_return) as l0_mock:
                rc = dev.run_l1(args)
            last_run = None
            last_file = log_dir / "last-run.json"
            if last_file.exists():
                last_run = json.loads(last_file.read_text(encoding="utf-8"))
            java_logs = ""
            if log_dir.exists():
                for p in log_dir.glob("l1-java-*.log"):
                    java_logs += p.read_text(encoding="utf-8")
            return rc, l0_mock, last_run, java_logs

    def test_unmapped_own_java_fails_l1_without_l0_fallback_or_java_tests(self):
        fake_jbr = mock.MagicMock()
        fake_jbr.backend = "native"
        fake_jbr.ensure_ready.return_value = 0
        fake_jbr.mvn.return_value = 0
        rc, l0_mock, last_run, java_logs = self._run_l1(
            "scripts/tools/CustomTool.java,scripts/standalone/CheckJdbcDrivers.java", fake_jbr)
        self.assertEqual(1, rc)
        l0_mock.assert_not_called()
        fake_jbr.mvn.assert_not_called()
        fake_jbr.run.assert_not_called()
        fake_jbr.ensure_ready.assert_not_called()
        self.assertIsNotNone(last_run)
        self.assertFalse(last_run["ok"])
        self.assertIn("scripts/tools/CustomTool.java", java_logs)
        self.assertIn("L1 mapping error", java_logs)

    def test_mapped_java_tools_run_shaded_jar_source_mode_checks(self):
        fake_jbr = mock.MagicMock()
        fake_jbr.backend = "native"
        fake_jbr.ensure_ready.return_value = 0
        fake_jbr.mvn.return_value = 0
        calls = []

        def fake_run(cmd, log=None, extra_env=None, timeout=None):
            calls.append(list(cmd))
            log.write(f"\n$ {' '.join(cmd)}\n")
            if "scripts/standalone/CheckJdbcDrivers.java" in cmd:
                log.write("PostgreSQL driver OK\nH2 driver OK\n")
            elif "scripts/experiments/ScanConflict.java" in cmd:
                log.write('{"database":"jdbc:h2:mem:control","jdbc_isolation":2,"stale_delete_rows":0,"final_absent":true}\n')
                log.write('{"database":"jdbc:h2:mem:control","jdbc_isolation":4,"stale_delete_rows":0,"final_absent":true}\n')
            return 0

        fake_jbr.run.side_effect = fake_run
        rc, l0_mock, last_run, _ = self._run_l1(
            "scripts/standalone/CheckJdbcDrivers.java,scripts/experiments/ScanConflict.java",
            fake_jbr, extra_plan_patch=lambda p: p.update({"python_experiments": False}))
        self.assertEqual(0, rc)
        l0_mock.assert_not_called()
        self.assertTrue(last_run["ok"])
        self.assertIn(["java", "-cp", dev.SHADED_JAR, "scripts/standalone/CheckJdbcDrivers.java"], calls)
        self.assertIn(["java", "-cp", dev.SHADED_JAR, "scripts/experiments/ScanConflict.java", "h2"], calls)

        # If ScanConflict exits 0 but produces wrong/incomplete control evidence, L1 must fail.
        calls.clear()

        def bad_scan_run(cmd, log=None, extra_env=None, timeout=None):
            calls.append(list(cmd))
            if "scripts/experiments/ScanConflict.java" in cmd:
                log.write('{"database":"jdbc:h2:mem:control","jdbc_isolation":2,"stale_delete_rows":1,"final_absent":false}\n')
            return 0

        fake_jbr.run.side_effect = bad_scan_run
        rc_bad, l0_bad, last_bad, _ = self._run_l1(
            "scripts/experiments/ScanConflict.java",
            fake_jbr, extra_plan_patch=lambda p: p.update({"python_experiments": False}))
        self.assertEqual(1, rc_bad)
        l0_bad.assert_not_called()
        self.assertFalse(last_bad["ok"])


class Java25ToolchainTest(unittest.TestCase):
    @staticmethod
    def _probe(java_out, javac_out, mvn_out, java_home="/opt/java/openjdk", java_rc=0, javac_rc=0, mvn_rc=0):
        return (
            f"===JAVA===\n{java_out}\nrc={java_rc}\n"
            f"===JAVAC===\n{javac_out}\nrc={javac_rc}\n"
            f"===MVN===\n{mvn_out}\nrc={mvn_rc}\n"
            f"===ENV===\nJAVA_HOME={java_home}\n"
        )

    def test_container_toolchain_accepts_temurin25_and_rejects_jdk11(self):
        java25 = 'openjdk version "25.0.5.1" 2026-11-17 LTS\nOpenJDK Runtime Environment Temurin-25.0.5.1+2'
        javac25 = "javac 25.0.5.1"
        mvn25 = "Apache Maven 3.9.11\nJava version: 25.0.5.1, vendor: Eclipse Adoptium"
        self.assertEqual([], dev.container_toolchain_errors(self._probe(java25, javac25, mvn25)))

        java11 = 'openjdk version "11.0.28" 2025-04-15\nOpenJDK Runtime Environment (build 11.0.28+6)'
        javac11 = "javac 11.0.28"
        mvn11 = "Apache Maven 3.9.11\nJava version: 11.0.28, vendor: Ubuntu"
        errors = dev.container_toolchain_errors(self._probe(java11, javac11, mvn11))
        self.assertTrue(any("java major must be 25" in e for e in errors), errors)
        self.assertTrue(any("javac major must be 25" in e for e in errors), errors)
        self.assertTrue(any("Maven must run on Java 25" in e for e in errors), errors)

        # JAVA_HOME pointing to a JDK 25 installation does not help if Maven itself still runs on 11.
        mismatched = dev.container_toolchain_errors(self._probe(java25, javac25, mvn11))
        self.assertEqual(["Maven must run on Java 25, got Java 11"], mismatched)

        # Same major from another vendor is rejected when Temurin is required.
        ubuntu25 = 'openjdk version "25" 2025-09-16 LTS\nOpenJDK Runtime Environment (build 25+36-Ubuntu)'
        self.assertIn("java runtime is not Eclipse Temurin",
                      dev.container_toolchain_errors(self._probe(ubuntu25, javac25, mvn25)))

        # Broken java/javac/mvn exit codes and missing JAVA_HOME fail closed.
        broken = dev.container_toolchain_errors(
            self._probe(java25, javac25, mvn25, java_home="", java_rc=127, mvn_rc=1))
        self.assertTrue(any("java command exited 127" in e for e in broken), broken)
        self.assertTrue(any("mvn command exited 1" in e for e in broken), broken)
        self.assertTrue(any("JAVA_HOME is unset" in e for e in broken), broken)
        self.assertTrue(dev.container_toolchain_errors("garbage"))

    def test_auto_backend_only_uses_native_on_linux_with_jdk25(self):
        with mock.patch.object(dev.os, "name", "posix"), \
                mock.patch.object(dev.sys, "platform", "linux"), \
                mock.patch.object(dev.shutil, "which", return_value="/usr/bin/mvn"):
            with mock.patch.object(dev, "java_major_version", return_value=25):
                self.assertEqual("native", dev.JavaBackendRunner("auto").backend)
            for major in (11, 17, 21, None):
                with mock.patch.object(dev, "java_major_version", return_value=major):
                    self.assertEqual("container", dev.JavaBackendRunner("auto").backend)

    def test_native_test_java_tool_options_enforces_deny(self):
        opts = dev.native_test_java_tool_options("container")
        self.assertIn("-Djava.library.path=/lib/x86_64-linux-gnu", opts)
        self.assertIn("--illegal-native-access=deny", opts)
        with mock.patch.dict(dev.os.environ, {"JAVA_TOOL_OPTIONS": "-Xmx2g"}, clear=False):
            native_opts = dev.native_test_java_tool_options("native")
            self.assertIn("-Xmx2g", native_opts)
            self.assertIn("--illegal-native-access=deny", native_opts)

    def test_native_targeted_step_passes_deny_env(self):
        fake_jbr = mock.MagicMock()
        fake_jbr.backend = "container"
        fake_jbr.mvn.return_value = 0
        fake_jbr.surefire_totals.return_value = {"tests": 1, "failures": 0, "errors": 0, "skipped": 0}
        with tempfile.TemporaryDirectory() as tmp:
            log_path = Path(tmp) / "native.log"
            with open(log_path, "w", encoding="utf-8") as log:
                rc, _ = dev._maven_targeted_step(fake_jbr, ["ExampleNativeTest"], True)(log)
            self.assertEqual(0, rc)
            self.assertIn("--illegal-native-access=deny",
                          fake_jbr.mvn.call_args.kwargs["extra_env"]["JAVA_TOOL_OPTIONS"])

            fake_jbr.mvn.reset_mock()
            log_path2 = Path(tmp) / "nonnative.log"
            with open(log_path2, "w", encoding="utf-8") as log:
                rc2, _ = dev._maven_targeted_step(fake_jbr, ["ExampleTest"], False)(log)
            self.assertEqual(0, rc2)
            self.assertIsNone(fake_jbr.mvn.call_args.kwargs["extra_env"])

    def test_run_reg_passes_native_access_flag_before_classpath(self):
        fake_jbr = mock.MagicMock()
        fake_jbr.backend = "container"
        fake_jbr.root = "/workspace"
        fake_jbr.workdir = "/workspace"
        fake_jbr.mvn.return_value = 0
        fake_jbr.resolve_test_classpath.return_value = "target/classes:target/test-classes"
        seen = []

        def capture(cmd, log=None, extra_env=None, timeout=None):
            seen.append(list(cmd))
            return 0

        fake_jbr.run.side_effect = capture
        import contextlib
        args = types.SimpleNamespace(
            backend="container", container="fake", image="fake",
            only=None, probe=False, strict=True, jobs=None, passthrough=[],
        )
        with tempfile.TemporaryDirectory() as tmp, \
                mock.patch.object(dev, "JavaBackendRunner", return_value=fake_jbr), \
                mock.patch.object(dev, "LOG_DIR", Path(tmp)), \
                mock.patch.object(dev, "exclusive_java_lock", return_value=contextlib.nullcontext()):
            rc = dev.run_reg(args)
        self.assertEqual(0, rc)
        reg_cmds = [c for c in seen if "regression.RegressionSuite" in c]
        self.assertEqual(1, len(reg_cmds))
        self.assertEqual(["java", dev.ENABLE_NATIVE_ACCESS_ARG, "-cp"], reg_cmds[0][:3])
        self.assertEqual("--strict", reg_cmds[0][-1])

    def test_pick_image_avoids_removed_docker29_q_shorthand(self):
        calls = []

        def ok_capture(cmd, timeout=None):
            calls.append(list(cmd))
            return types.SimpleNamespace(returncode=0, stdout="sha256:abc\n")

        with mock.patch.object(dev, "run_capture", side_effect=ok_capture):
            jbr = dev.JavaBackendRunner("container")
            self.assertEqual("isovista-test-env:local", jbr._pick_image())
            self.assertEqual("custom:tag", dev.JavaBackendRunner("container", image="custom:tag")._pick_image())
        for cmd in calls:
            self.assertEqual(["docker", "image", "inspect", "--format", "{{.Id}}"], cmd[:5])
            self.assertNotIn("-q", cmd)

        with mock.patch.object(dev, "run_capture",
                               return_value=types.SimpleNamespace(returncode=1, stdout="")):
            with self.assertRaises(RuntimeError):
                dev.JavaBackendRunner("container", image="missing:image")._pick_image()


if __name__ == "__main__":
    unittest.main()
