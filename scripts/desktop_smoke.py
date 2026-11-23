"""Self-test the loopback fixture, then optionally run an isolated, time-limited desktop app."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import time
import uuid

from scripts.smoke_tv import IB, IDC, ROOT, SmokeTv


RUNS = ROOT / "build" / "desktop-smoke"


class StopRequested(Exception):
    pass


def check_stop(directory):
    if (directory / "stop.request").exists():
        raise StopRequested()


def rollback_allocation(directory):
    paths = [directory / "TVLink.jar", directory / "run.json.tmp", directory / "run.json", directory / "home", directory]
    for path in paths:
        try:
            if path.is_dir():
                path.rmdir()
            else:
                path.unlink(missing_ok=True)
        except OSError as error:
            print(f"Allocation cleanup incomplete: {path}: {error}", file=sys.stderr)


def jdk():
    suffix = ".exe" if os.name == "nt" else ""
    configured = os.environ.get("JAVA_HOME")
    java = Path(configured) / "bin" / ("java" + suffix) if configured else None
    if java is None or not java.is_file():
        found = shutil.which("java")
        if not found:
            raise ValueError("Java 17 JDK is required; set JAVA_HOME or PATH")
        java = Path(found).resolve()
    compiler = java.with_name("javac" + suffix)
    if not compiler.is_file():
        raise ValueError("A JDK with javac is required for the isolated launcher")
    return java, compiler


def save_manifest(directory, manifest):
    temporary = directory / "run.json.tmp"
    temporary.write_text(json.dumps(manifest, indent=2, ensure_ascii=False), encoding="utf-8")
    temporary.replace(directory / "run.json")


def new_session(jar):
    jar = (ROOT / jar).resolve(strict=True)
    if not jar.is_relative_to(ROOT) or not jar.is_file() or jar.suffix != ".jar":
        raise ValueError("Choose a desktop jar inside this repository")
    session_id = time.strftime("%Y%m%d-%H%M%S", time.gmtime()) + "-" + uuid.uuid4().hex[:8]
    directory = RUNS / session_id
    directory.mkdir(parents=True)
    copied = directory / "TVLink.jar"
    try:
        shutil.copyfile(jar, copied)
        (directory / "home").mkdir()
        manifest = {
            "session_id": session_id,
            "status": "preparing",
            "launcher_pid": os.getpid(),
            "artifact_source": str(jar),
            "artifact_sha256": hashlib.sha256(copied.read_bytes()).hexdigest(),
            "created_utc": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
        }
        save_manifest(directory, manifest)
        print(f"Session: {directory}", flush=True)
    except BaseException:
        rollback_allocation(directory)
        raise
    return directory, copied, manifest


def self_test(directory, jar, java, offline):
    check_stop(directory)
    wrapper = ROOT / ("gradlew.bat" if os.name == "nt" else "gradlew")
    command = [str(wrapper), ":desktopApp:prepareSmokeProbe", "--console=plain"]
    if offline:
        command.append("--offline")
    with (directory / "prepare.log").open("w", encoding="utf-8") as output:
        result = subprocess.run(command, cwd=ROOT, stdout=output, stderr=subprocess.STDOUT)
    if result.returncode:
        raise RuntimeError(f"Probe compilation failed; see {directory / 'prepare.log'}")
    check_stop(directory)
    classes = (ROOT / "clients/desktop/build/smoke/probe-classpath.txt").read_text().strip()
    if not classes or any(not Path(path).is_dir() for path in classes.split(os.pathsep)):
        raise RuntimeError("The smoke probe class directories are missing")
    with (directory / "self-test-tv.log").open("w", encoding="utf-8") as peer_log:
        with SmokeTv(log=peer_log) as peer:
            check_stop(directory)
            command = [
                str(java), "-Djava.awt.headless=true", f"-Duser.home={directory / 'home'}",
                "-cp", classes + os.pathsep + str(jar),
                "app.tvlink.desktop.smoke.SmokeProbeKt", str(peer.idc_port), str(peer.ib_port),
            ]
            with (directory / "self-test-client.log").open("w", encoding="utf-8") as output:
                result = subprocess.run(command, cwd=ROOT, stdout=output, stderr=subprocess.STDOUT, timeout=30)
            expected = ["idc_login", "ib_hello", "syn", "system_info", "list", "open"]
            deadline = time.monotonic() + 1
            while any(not peer.facts[key] for key in expected) and time.monotonic() < deadline:
                time.sleep(0.01)
            if result.returncode or peer.errors or any(not peer.facts[key] for key in expected):
                raise RuntimeError(f"Loopback self-test failed; see {directory}")
            if peer.facts["syn"] != 1:
                raise RuntimeError("The module did not use exactly one initial SYN")
            facts = dict(peer.facts)
    print("Self-test PASS: real IDC/IB clients, SYN, system info, two pages, echo and close", flush=True)
    return facts


def stop_session(directory):
    directory = (ROOT / directory).resolve(strict=True)
    if not directory.is_relative_to(RUNS.resolve()) or directory.parent != RUNS.resolve():
        raise ValueError("Choose one session directory under build/desktop-smoke")
    manifest = json.loads((directory / "run.json").read_text(encoding="utf-8"))
    if manifest.get("session_id") != directory.name:
        raise ValueError("The session manifest does not match its directory")
    (directory / "stop.request").touch()
    print(f"Stop requested: {directory}")


def run_gui(directory, jar, manifest, java, compiler, seconds):
    check_stop(directory)
    classes = directory / "launcher"
    classes.mkdir()
    with (directory / "launcher-compile.log").open("w", encoding="utf-8") as output:
        result = subprocess.run(
            [str(compiler), "-encoding", "UTF-8", "-d", str(classes), str(ROOT / "scripts/smoke/DesktopSmoke.java")],
            cwd=ROOT, stdout=output, stderr=subprocess.STDOUT,
        )
    if result.returncode:
        raise RuntimeError("Launcher compilation failed")
    check_stop(directory)
    with (directory / "tv.log").open("w", encoding="utf-8") as peer_log:
        with SmokeTv(IDC.TCP_PORT, IB.PORT, module_delay=2, log=peer_log) as peer:
            check_stop(directory)
            command = [str(java), "-cp", str(classes) + os.pathsep + str(jar), "DesktopSmoke", str(directory), str(seconds)]
            options = {"creationflags": subprocess.CREATE_NO_WINDOW} if os.name == "nt" else {}
            with (directory / "app.log").open("w", encoding="utf-8") as output:
                child = subprocess.Popen(command, cwd=ROOT, stdout=output, stderr=subprocess.STDOUT, **options)
                try:
                    manifest.update(status="running", app_pid=child.pid, idc_port=peer.idc_port, ib_port=peer.ib_port, max_seconds=seconds)
                    save_manifest(directory, manifest)
                    print(f"Stop: python -m scripts.desktop_smoke stop --session {directory.relative_to(ROOT)}", flush=True)
                    deadline = time.monotonic() + seconds + 5
                    while child.poll() is None and time.monotonic() < deadline:
                        if (directory / "stop.request").exists():
                            break
                        time.sleep(0.2)
                finally:
                    if child.poll() is None:
                        (directory / "stop.request").touch()
                        try:
                            child.wait(timeout=3)
                        except subprocess.TimeoutExpired:
                            child.terminate()
                            try:
                                child.wait(timeout=2)
                            except subprocess.TimeoutExpired:
                                child.kill()
                                child.wait(timeout=2)
                    manifest["app_exit_code"] = child.returncode
    manifest["status"] = "stopped"
    manifest["fixture_errors"] = peer.errors
    reason = directory / "exit.reason"
    if reason.exists():
        manifest["stop_reason"] = reason.read_text()
    if peer.errors:
        raise RuntimeError(f"The loopback peer reported errors: {peer.errors}")
    if child.returncode == 124:
        manifest["status"] = "expired"
        return 124
    if child.returncode:
        raise RuntimeError(f"The isolated desktop JVM exited with code {child.returncode}")
    return 0


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    for name in ["self-test", "run"]:
        child = commands.add_parser(name)
        child.add_argument("--jar", type=Path, default=Path("clients/desktop/build/libs/TVLink-no-jre.jar"))
        child.add_argument("--offline", action="store_true")
        if name == "run":
            child.add_argument("--max-seconds", type=int, default=600)
    stop = commands.add_parser("stop")
    stop.add_argument("--session", type=Path, required=True)
    options = parser.parse_args()
    directory = None
    jar = None
    manifest = None
    try:
        if options.command == "stop":
            stop_session(options.session)
            return 0
        if options.command == "run" and not 1 <= options.max_seconds <= 1800:
            raise ValueError("max-seconds must be between 1 and 1800")
        java, compiler = jdk()
        directory, jar, manifest = new_session(options.jar)
        manifest["self_test"] = self_test(directory, jar, java, options.offline)
        check_stop(directory)
        manifest["status"] = "self-test-passed"
        save_manifest(directory, manifest)
        if options.command == "run":
            return run_gui(directory, jar, manifest, java, compiler, options.max_seconds)
        return 0
    except StopRequested:
        if manifest is not None:
            manifest.update(status="stopped", stop_reason="stop requested during preparation")
        return 0
    except KeyboardInterrupt:
        if manifest is not None:
            manifest["status"] = "interrupted"
        return 130
    except (OSError, ValueError, RuntimeError, subprocess.SubprocessError) as error:
        if manifest is not None:
            manifest.update(status="failed", error=str(error))
        print(str(error), file=sys.stderr)
        return 1
    finally:
        if directory is not None:
            if jar is not None:
                try:
                    (directory / "TVLink.jar").unlink(missing_ok=True)
                except OSError as error:
                    manifest["cleanup_warning"] = f"Artifact copy retained: {error}"
            save_manifest(directory, manifest)


if __name__ == "__main__":
    sys.exit(main())
