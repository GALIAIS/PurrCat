"""Behavior tests for project maintenance. All destructive fixtures live in a new repository."""
import contextlib
import io
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

import regressions as guard
import acceptance


class RepositoryTest(unittest.TestCase):
    def setUp(self):
        # Do not inherit an outer Git hook's work tree, index or signing configuration.
        environment = patch.dict(os.environ, {k: v for k, v in os.environ.items() if not k.startswith("GIT_")}, clear=True)
        environment.start()
        self.addCleanup(environment.stop)
        os.environ.update(GIT_CONFIG_GLOBAL=os.devnull, GIT_CONFIG_NOSYSTEM="1")
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        previous = Path.cwd()
        self.addCleanup(os.chdir, previous)
        os.chdir(temp.name)
        self.addCleanup(setattr, guard, "ROOT", guard.ROOT)
        guard.ROOT = Path.cwd()
        self.git("init", "-q")
        Path("runtime").mkdir()
        self.path = Path("runtime/super-maintenance.mjs")
        self.path.write_text("original")
        Path("docs").mkdir()
        (Path("docs") / "subsystems.md").write_text((previous / "docs/subsystems.md").read_text())
        self.commit()

    @staticmethod
    def git(*args):
        subprocess.run(["git", "-c", "user.name=test", "-c", "user.email=test@example.invalid", *args],
                       check=True, stdout=subprocess.PIPE)

    def commit(self):
        self.git("add", ".")
        self.git("commit", "-qm", "fixture")

    def plan(self, *args):
        output = io.StringIO()
        with patch.object(sys, "argv", ["regressions.py", "plan", *args]), contextlib.redirect_stdout(output):
            guard.main()
        return output.getvalue()

    def test_staged_only(self):
        self.path.write_text("staged")
        self.git("add", str(self.path))
        self.assertIn("持续维护", self.plan())

    def test_shared_theme(self):
        self.assertIn("主题与导航", self.plan("app/src/main/java/com/galiais/agent/ui/Theme.kt"))

    def test_staged_rename_and_unicode(self):
        dest = "runtime/新 名称.mjs"
        self.git("mv", str(self.path), dest)
        result = json.loads(self.plan("--json"))
        self.assertEqual(set(result["paths"]), {str(self.path), dest})

    def test_committed_range_and_untracked(self):
        self.path.unlink()
        self.commit()
        Path("未跟踪.kt").write_text("sample")
        result = json.loads(self.plan("--base", "HEAD~1", "--json"))
        self.assertEqual(set(result["paths"]), {str(self.path), "未跟踪.kt"})

    def test_unrelated_engine_file(self):
        result = self.plan("app/src/main/java/com/galiais/agent/engine/MaintenancePolicy.kt")
        self.assertIn("持续维护", result)
        self.assertNotIn("对话与委派", result)

    def test_incomplete_suite_cannot_pass(self):
        self.write_xml(tests=3)
        with self.assertRaises(SystemExit):
            guard.report("Debug", {"pkg.ExampleTest.case"})

    def write_xml(self, tests=1, skipped=0, extra=""):
        directory = Path("app/build/test-results/testDebugUnitTest")
        directory.mkdir(parents=True, exist_ok=True)
        (directory / "TEST-Example.xml").write_text(
            f'<testsuite name="pkg.ExampleTest" tests="{tests}" skipped="{skipped}" errors="0" failures="0">'
            f'<testcase classname="pkg.ExampleTest" name="case"/>{extra}</testsuite>')

    def test_skipped_counter_cannot_pass(self):
        self.write_xml(skipped=1)
        with self.assertRaises(SystemExit):
            guard.report("Debug", {"pkg.ExampleTest.case"})

    def test_duplicate_result_cannot_pass(self):
        self.write_xml(tests=2, extra='<testcase classname="pkg.ExampleTest" name="case"/>')
        with self.assertRaises(SystemExit):
            guard.report("Debug", {"pkg.ExampleTest.case"})

    def test_unreported_test_cannot_pass(self):
        self.write_xml()
        with self.assertRaises(SystemExit):
            guard.report("Debug", {"pkg.ExampleTest.case"}, {"pkg.ExampleTest.case", "pkg.ExampleTest.new"})

    def test_valid_result(self):
        self.write_xml()
        with contextlib.redirect_stdout(io.StringIO()):
            guard.report("Debug", {"pkg.ExampleTest.case"})

    def test_registry_does_not_accept_a_helper_or_comment(self):
        src = Path("app/src/androidTest/java/pkg")
        src.mkdir(parents=True)
        (src / "ExampleTest.kt").write_text(
            "package pkg\nclass ExampleTest {\n// @Test fun comment() {}\n"
            "fun helper() {}\n@Test fun real() {}\n}\n")
        self.assertEqual(guard.test_inventory("androidTest"), {"pkg.ExampleTest.real"})

    def test_baseline_detects_deleted_registration(self):
        before = "- JVM `ExampleTest.named`\n- 设备 `ScreenTest.tap`\n- Python `RuleTest.example`\n- Node `tools/self-test.mjs`"
        Path("LESSONS.md").write_text(before)
        self.commit()
        Path("LESSONS.md").write_text(before.replace("named", "other"))
        with patch.object(guard, "verify_rules"), self.assertRaisesRegex(SystemExit, "ExampleTest.named"):
            guard.verify("HEAD")

    def test_changed_source_invalidates_evidence(self):
        original = guard.source_id()
        self.path.write_text("updated")
        self.assertNotEqual(guard.source_id(), original)

    def test_node_needs_completion_and_each_registered_call(self):
        with self.assertRaises(SystemExit):
            guard.node_receipts("tools/self-test.mjs", "ALL_SELF_TESTS_PASSED")
        with self.assertRaises(SystemExit):
            guard.node_receipts("tools/test-native-ctl.mjs", "")
        with self.assertRaises(SystemExit):
            guard.node_receipts("tools/test-catalog-frames.mjs", "# tests 1\n# skipped 1\n# pass 0")


class DeviceReportTest(unittest.TestCase):
    def setUp(self):
        self.name = acceptance.TARGET + ".ChatTopEdgeTest.lightChatKeepsFirstLineClear"
        keys = dict(run="abc", appSha256="app", testSha256="tests", liveRuntime=False)
        self.request = dict(keys, methods=[self.name])
        self.data = dict(keys, ok=True, target=acceptance.TARGET, runner=acceptance.TARGET + ".test",
                         events=[dict(method=self.name, code=code, count=1) for code in (1, 0)])
        self.result = {"resultCode": -1, "maintenance": self.data}

    def test_success_requires_the_requested_method(self):
        self.assertEqual(acceptance.validate(self.request, self.result), [self.name])
        self.data["events"][-1]["method"] = self.name + "Other"
        with self.assertRaises(SystemExit):
            acceptance.validate(self.request, self.result)

    def test_stale_packages_mode_and_wrong_target(self):
        for key in ("run", "appSha256", "testSha256", "target", "runner", "liveRuntime"):
            with self.subTest(key=key), self.assertRaises(SystemExit):
                acceptance.validate(self.request, {**self.result, "maintenance": {**self.data, key: "other"}})

    def test_ignored_failed_truncated_and_duplicate_events(self):
        for codes in ((1, -2), (1, -3), (1, -4), (1,), (0, 0), (1, 1), (1, 0, 1, 0)):
            self.data["events"] = [dict(method=self.name, code=code, count=1) for code in codes]
            with self.subTest(codes=codes), self.assertRaises(SystemExit):
                acceptance.validate(self.request, self.result)

    def test_reject_empty_and_overlapping_selectors(self):
        for selectors in ([], ["MissingTest"], ["ChatTopEdgeTest", "ChatTopEdgeTest#lightChatKeepsFirstLineClear"]):
            with self.subTest(selectors=selectors), self.assertRaises(SystemExit):
                acceptance.select(selectors, {self.name})


if __name__ == "__main__":
    unittest.main()
