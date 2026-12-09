"""Run the existing Gradle feedback in order, stopping at the first failed stage."""

import argparse
from pathlib import Path
import re
import subprocess
import sys


ROOT = Path(__file__).resolve().parents[1]


def module_name(value):
    if not re.fullmatch(r"[a-zA-Z0-9_-]+", value):
        raise argparse.ArgumentTypeError("Expected a repository module name")
    return value


def consumer_task(value):
    if not re.fullmatch(r"[a-zA-Z0-9_-]+:[a-zA-Z0-9_]+", value):
        raise argparse.ArgumentTypeError("Expected module:task, for example acceptance:testAndroidHostTest")
    return ":" + value


def find_module_build_file(module):
    settings = ROOT / "settings.gradle.kts"
    if settings.is_file():
        pattern = re.compile(rf'^\s*":{re.escape(module)}"\s+to\s+"([^"\n]+)"', re.MULTILINE)
        match = pattern.search(settings.read_text(encoding="utf-8"))
        if match:
            candidate = ROOT / match.group(1) / "build.gradle.kts"
            if candidate.is_file():
                return candidate
    fallback = ROOT / module / "build.gradle.kts"
    if fallback.is_file():
        return fallback
    raise ValueError(f"Unknown module: {module}")


def verify(module, consumers, offline=False):
    module_name(module)
    find_module_build_file(module)
    wrapper = ROOT / ("gradlew.bat" if sys.platform == "win32" else "gradlew")
    command = [str(wrapper), "--console=plain"]
    if offline:
        command.append("--offline")
    directory = ROOT / "build" / "verification" / module
    directory.mkdir(parents=True, exist_ok=True)
    stages = [
        ("format", [f":{module}:ktlintFormat"]),
        ("module", [f":{module}:check"]),
        ("consumers", consumers),
    ]
    for name, tasks in stages:
        (directory / f"{name}.log").write_text("Not run in this invocation.\n", encoding="utf-8")
    for name, tasks in stages:
        if not tasks:
            continue
        log = directory / f"{name}.log"
        print(f"[{name}] {' '.join(tasks)}", flush=True)
        with log.open("w", encoding="utf-8") as output:
            result = subprocess.run(command + tasks, cwd=ROOT, stdout=output, stderr=subprocess.STDOUT)
        print(f"[{name}] {'PASS' if result.returncode == 0 else 'FAIL'} — {log}", flush=True)
        if result.returncode:
            print("\n".join(log.read_text(encoding="utf-8", errors="replace").splitlines()[-35:]))
            return result.returncode
    return 0


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("module", type=module_name)
    parser.add_argument("--consumer", action="append", default=[], type=consumer_task)
    parser.add_argument("--offline", action="store_true")
    options = parser.parse_args()
    try:
        return verify(options.module, options.consumer, options.offline)
    except (ValueError, OSError) as error:
        parser.error(str(error))


if __name__ == "__main__":
    sys.exit(main())
