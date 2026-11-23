from contextlib import redirect_stderr, redirect_stdout
import hashlib
import io
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch
from types import SimpleNamespace
import zipfile

from scripts import desktop_smoke


class SmokeRunnerTest(unittest.TestCase):
    def setUp(self):
        parent = desktop_smoke.ROOT / "build/developer-tool-tests"
        parent.mkdir(parents=True, exist_ok=True)
        self.temporary = tempfile.TemporaryDirectory(dir=parent)
        self.directory = Path(self.temporary.name).resolve()
        self.assertTrue(self.directory.is_relative_to(parent.resolve()))
        self.addCleanup(self.temporary.cleanup)

    def test_failed_self_test_never_launches_a_window(self):
        manifest = {"session_id": self.directory.name}
        jar = self.directory / "TVLink.jar"
        jar.write_bytes(b"test artifact")
        with patch.object(desktop_smoke, "jdk", return_value=(Path("java"), Path("javac"))):
            with patch.object(desktop_smoke, "new_session", return_value=(self.directory, jar, manifest)):
                with patch.object(desktop_smoke, "self_test", side_effect=RuntimeError("probe failed")):
                    with patch.object(desktop_smoke, "run_gui") as gui:
                        with patch("sys.argv", ["smoke", "run"]), redirect_stderr(io.StringIO()):
                            self.assertEqual(1, desktop_smoke.main())
                        gui.assert_not_called()
        self.assertEqual("failed", json.loads((self.directory / "run.json").read_text())["status"])
        self.assertFalse(jar.exists())

    def test_stop_is_scoped_to_one_recorded_run(self):
        session = self.directory / "session"
        session.mkdir()
        (session / "run.json").write_text(json.dumps({"session_id": "session"}))
        with patch.object(desktop_smoke, "RUNS", self.directory):
            with redirect_stdout(io.StringIO()):
                desktop_smoke.stop_session(session)
            with self.assertRaises(ValueError):
                desktop_smoke.stop_session(self.directory)
        self.assertTrue((session / "stop.request").is_file())
        self.assertFalse((self.directory / "stop.request").exists())

    def test_artifact_copy_and_hash_are_fixed_before_execution(self):
        jar = self.directory / "source.jar"
        jar.write_bytes(b"original artifact")
        runs = self.directory / "runs"
        with patch.object(desktop_smoke, "RUNS", runs), redirect_stdout(io.StringIO()):
            session, copied, manifest = desktop_smoke.new_session(jar)
        jar.write_bytes(b"rebuilt artifact")
        self.assertEqual(b"original artifact", copied.read_bytes())
        self.assertEqual(hashlib.sha256(copied.read_bytes()).hexdigest(), manifest["artifact_sha256"])
        self.assertEqual(session.name, manifest["session_id"])

    def test_failed_allocation_rolls_back_its_own_directory_and_partial_copy(self):
        jar = self.directory / "original.jar"
        jar.write_bytes(b"original artifact")
        for failure in ["copy", "home", "manifest"]:
            with self.subTest(failure=failure):
                runs = self.directory / ("runs-" + failure)
                real_mkdir = Path.mkdir

                def partial_copy(source, destination):
                    Path(destination).write_bytes(b"partial")
                    raise OSError("interrupted copy")

                def mkdir(path, *arguments, **options):
                    if failure == "home" and path.name == "home":
                        raise OSError("cannot create home")
                    return real_mkdir(path, *arguments, **options)

                def fail_manifest(*ignored):
                    raise OSError("manifest failed")

                with patch.object(desktop_smoke, "RUNS", runs):
                    with patch.object(Path, "mkdir", mkdir):
                        operation = "shutil.copyfile" if failure == "copy" else "save_manifest"
                        if failure == "home":
                            with self.assertRaises(OSError):
                                desktop_smoke.new_session(jar)
                        else:
                            replacement = partial_copy if failure == "copy" else fail_manifest
                            with patch("scripts.desktop_smoke." + operation, replacement):
                                with self.assertRaises(OSError):
                                    desktop_smoke.new_session(jar)
                self.assertEqual([], list(runs.iterdir()))
                self.assertEqual(b"original artifact", jar.read_bytes())

    def test_closed_output_pipe_does_not_abandon_an_unreturned_session(self):
        jar = self.directory / "original.jar"
        jar.write_bytes(b"original artifact")
        runs = self.directory / "runs"
        with patch.object(desktop_smoke, "RUNS", runs):
            with patch("builtins.print", side_effect=BrokenPipeError("output pipe closed")):
                with self.assertRaises(BrokenPipeError):
                    desktop_smoke.new_session(jar)
        self.assertEqual([], list(runs.iterdir()))
        self.assertEqual(b"original artifact", jar.read_bytes())

    def test_stop_during_self_test_prevents_gui_handoff(self):
        jar = self.directory / "TVLink.jar"
        jar.write_bytes(b"artifact")
        manifest = {"session_id": self.directory.name}

        def stopped_probe(*ignored):
            (self.directory / "stop.request").touch()
            return {"syn": 1}

        with patch.object(desktop_smoke, "jdk", return_value=(Path("java"), Path("javac"))):
            with patch.object(desktop_smoke, "new_session", return_value=(self.directory, jar, manifest)):
                with patch.object(desktop_smoke, "self_test", stopped_probe):
                    with patch.object(desktop_smoke, "run_gui", return_value=0) as gui:
                        with patch("sys.argv", ["smoke", "run"]):
                            self.assertEqual(0, desktop_smoke.main())
                        gui.assert_not_called()
        self.assertEqual("stopped", json.loads((self.directory / "run.json").read_text())["status"])
        self.assertFalse(jar.exists())

    def test_stop_during_launcher_compilation_prevents_process_creation(self):
        jar = self.directory / "TVLink.jar"
        jar.write_bytes(b"artifact")

        def compile_and_stop(command, **options):
            (self.directory / "stop.request").touch()
            return subprocess.CompletedProcess(command, 0)

        with patch.object(desktop_smoke.subprocess, "run", compile_and_stop):
            with patch.object(desktop_smoke, "SmokeTv") as peer:
                with patch.object(desktop_smoke.subprocess, "Popen") as launch:
                    with self.assertRaises(desktop_smoke.StopRequested):
                        desktop_smoke.run_gui(self.directory, jar, {}, Path("java"), Path("javac"), 1)
                    peer.assert_not_called()
                    launch.assert_not_called()


class IsolatedLauncherTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.java, compiler = desktop_smoke.jdk()
        parent = desktop_smoke.ROOT / "build/developer-tool-tests"
        parent.mkdir(parents=True, exist_ok=True)
        cls.temporary = tempfile.TemporaryDirectory(dir=parent)
        cls.directory = Path(cls.temporary.name).resolve()
        if not cls.directory.is_relative_to(parent.resolve()):
            raise AssertionError("Unexpected launcher test directory")
        cls.addClassCleanup(cls.temporary.cleanup)
        source = cls.directory / "MainKt.java"
        source.write_text(
            'package app.tvlink.desktop;\n'
            'public final class MainKt { public static void main() throws Exception {\n'
            'System.out.println("READY:" + java.util.prefs.Preferences.userRoot()'
            '.node("app/tvlink/device-history").get("last.ip", "missing"));\n'
            'Thread.sleep(60000); } }\n', encoding="utf-8",
        )
        cls.classes = cls.directory / "classes"
        result = subprocess.run(
            [str(compiler), "-encoding", "UTF-8", "-d", str(cls.classes), str(source),
             str(desktop_smoke.ROOT / "scripts/smoke/DesktopSmoke.java")],
            capture_output=True, text=True, timeout=30,
        )
        if result.returncode:
            raise AssertionError(result.stdout + result.stderr)

    def run_launcher(self, name, seconds, request_stop=False):
        session = self.directory / name
        session.mkdir()
        options = {"creationflags": subprocess.CREATE_NO_WINDOW} if os.name == "nt" else {}
        child = subprocess.Popen(
            [str(self.java), "-cp", str(self.classes), "DesktopSmoke", str(session), str(seconds)],
            cwd=desktop_smoke.ROOT, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, **options,
        )
        try:
            if request_stop:
                (session / "stop.request").touch()
            output, _ = child.communicate(timeout=6)
            return child.returncode, output, (session / "exit.reason").read_text()
        finally:
            if child.poll() is None:
                child.kill()
                child.wait(timeout=3)
            child.stdout.close()

    def test_expiry_stops_the_child_without_a_python_runner(self):
        code, output, reason = self.run_launcher("expired", 1)
        self.assertEqual(124, code)
        self.assertIn("READY:127.0.0.1", output)
        self.assertEqual("lifetime expired", reason)

    def test_stop_file_ends_only_the_isolated_launcher(self):
        code, _, reason = self.run_launcher("requested", 60, request_stop=True)
        self.assertEqual(0, code)
        self.assertEqual("stop requested", reason)

    def test_runner_reports_expiry_instead_of_a_successful_gui_check(self):
        session = self.directory / "runner"
        session.mkdir()
        jar = session / "fake-main.jar"
        class_name = "app/tvlink/desktop/MainKt.class"
        with zipfile.ZipFile(jar, "w") as archive:
            archive.write(self.classes / class_name, class_name)
        manifest = {"session_id": "runner"}
        _, compiler = desktop_smoke.jdk()
        with patch.object(desktop_smoke, "IDC", SimpleNamespace(TCP_PORT=0)):
            with patch.object(desktop_smoke, "IB", SimpleNamespace(PORT=0)), redirect_stdout(io.StringIO()):
                code = desktop_smoke.run_gui(session, jar, manifest, self.java, compiler, 1)
        self.assertEqual(124, code)
        self.assertEqual("expired", manifest["status"])
        self.assertEqual(124, manifest["app_exit_code"])
        self.assertEqual("lifetime expired", manifest["stop_reason"])


if __name__ == "__main__":
    unittest.main()
