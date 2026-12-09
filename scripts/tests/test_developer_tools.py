import argparse
from contextlib import redirect_stdout
import io
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

from scripts import source_edit, verify


class ExactEditTest(unittest.TestCase):
    def setUp(self):
        directory = source_edit.ROOT / "build" / "developer-tool-tests"
        directory.mkdir(parents=True, exist_ok=True)
        self.temporary = tempfile.TemporaryDirectory(dir=directory)
        self.directory = Path(self.temporary.name).resolve()
        self.assertTrue(self.directory.is_relative_to(directory.resolve()))
        self.addCleanup(self.temporary.cleanup)
        self.source = self.directory / "source.kt"

    def test_missing_or_ambiguous_match_preserves_source_bytes(self):
        original = b"val a = 1\r\nval a = 1\r\n"
        self.source.write_bytes(original)
        for before in ["not present", "val a = 1"]:
            with self.assertRaises(ValueError):
                source_edit.replace_exact(self.source, before, "changed")
            self.assertEqual(original, self.source.read_bytes())

    def test_success_preserves_bom_and_line_endings(self):
        self.source.write_bytes(b"\xef\xbb\xbfval a = 1\r\nval a = 1\r\n")
        self.assertEqual(2, source_edit.replace_exact(self.source, "val a = 1", "val b = 2", expected_count=2))
        self.assertEqual(b"\xef\xbb\xbfval b = 2\r\nval b = 2\r\n", self.source.read_bytes())
        self.assertEqual([self.source], list(self.directory.iterdir()))

    def test_changed_source_before_publish_is_not_overwritten(self):
        self.source.write_text("old", encoding="utf-8")
        original_read = Path.read_bytes
        reads = 0

        def race(path):
            nonlocal reads
            if path == self.source:
                reads += 1
                if reads == 2:
                    path.write_text("concurrent edit", encoding="utf-8")
            return original_read(path)

        with patch.object(Path, "read_bytes", race):
            with self.assertRaises(RuntimeError):
                source_edit.replace_exact(self.source, "old", "new")
        self.assertEqual("concurrent edit", self.source.read_text())
        self.assertEqual([self.source], list(self.directory.iterdir()))

    def test_paths_outside_repository_are_rejected(self):
        with self.assertRaises(ValueError):
            source_edit.replace_exact(source_edit.ROOT.parent, "a", "b")


class LocalFeedbackTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.root = Path(self.temporary.name).resolve()
        self.assertTrue(self.root.is_absolute())
        self.addCleanup(self.temporary.cleanup)
        (self.root / "core" / "application").mkdir(parents=True)
        (self.root / "core" / "application" / "build.gradle.kts").touch()
        (self.root / "settings.gradle.kts").write_text('val moduleDirs = mapOf(\n    ":application" to "core/application",\n)\n', encoding="utf-8")
        self.root_patch = patch.object(verify, "ROOT", self.root)
        self.root_patch.start()
        self.addCleanup(self.root_patch.stop)

    def test_failed_stage_blocks_all_later_work_and_clears_stale_logs(self):
        for failed_stage in range(3):
            calls = []

            def run(command, **options):
                calls.append(command)
                code = 7 if len(calls) - 1 == failed_stage else 0
                options["stdout"].write("full diagnostic\n")
                return subprocess.CompletedProcess(command, code)

            with patch.object(verify.subprocess, "run", run), redirect_stdout(io.StringIO()):
                result = verify.verify("application", [":acceptance:testAndroidHostTest"], offline=True)
            self.assertEqual(7, result)
            self.assertEqual(failed_stage + 1, len(calls))
            self.assertTrue(all("--offline" in command for command in calls))
            logs = self.root / "build/verification/application"
            for name in ["format", "module", "consumers"][failed_stage + 1:]:
                self.assertIn("Not run", (logs / (name + ".log")).read_text())

    def test_module_gate_precedes_requested_consumers(self):
        with patch.object(verify.subprocess, "run", return_value=subprocess.CompletedProcess([], 0)) as run:
            with redirect_stdout(io.StringIO()):
                self.assertEqual(0, verify.verify("application", [":application:testAndroidHostTest", ":acceptance:testAndroidHostTest"]))
        commands = [item.args[0] for item in run.call_args_list]
        self.assertEqual([":application:ktlintFormat", ":application:check"], [item[-1] for item in commands[:2]])
        self.assertEqual([":application:testAndroidHostTest", ":acceptance:testAndroidHostTest"], commands[2][-2:])

    def test_invalid_modules_and_task_arguments_do_not_execute(self):
        with patch.object(verify.subprocess, "run") as run:
            with self.assertRaises(argparse.ArgumentTypeError):
                verify.verify("../outside", [])
            with self.assertRaises(ValueError):
                verify.verify("missing", [])
            with self.assertRaises(argparse.ArgumentTypeError):
                verify.consumer_task("apps:test --scan")
            run.assert_not_called()


if __name__ == "__main__":
    unittest.main()
