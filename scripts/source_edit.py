"""Exact UTF-8 replacements for scripted edits; single edits normally use apply_patch."""

import os
from pathlib import Path
import stat
import tempfile


ROOT = Path(__file__).resolve().parents[1]


def replace_exact(path, before, after, *, expected_count=1):
    """Fail without writing when a replacement does not match the expected source."""
    target = (ROOT / path).resolve(strict=True)
    if not target.is_relative_to(ROOT) or not target.is_file():
        raise ValueError("The source must be an existing file inside the repository")
    if not before or before == after or expected_count < 1:
        raise ValueError("Provide different text and a positive expected_count")
    original = target.read_bytes()
    original.decode("utf-8")
    old = before.encode("utf-8")
    matches = original.count(old)
    if matches != expected_count:
        raise ValueError(f"{target}: expected {expected_count} matches, found {matches}")
    updated = original.replace(old, after.encode("utf-8"))
    temporary = None
    try:
        with tempfile.NamedTemporaryFile(dir=target.parent, delete=False) as output:
            temporary = Path(output.name)
            output.write(updated)
        temporary.chmod(stat.S_IMODE(target.stat().st_mode))
        if target.read_bytes() != original:
            raise RuntimeError(f"{target}: source changed during the edit")
        os.replace(temporary, target)
    finally:
        if temporary is not None:
            temporary.unlink(missing_ok=True)
    return matches
