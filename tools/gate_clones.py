"""One untouched base copy per self-test run, and a cheap clone of it for every case.

The gate self-tests (tools/test-parity-gate, tools/test-release-channel) used to copy the same
folders again for every case. A run now builds one base copy inside one temporary root, gives each
case its own clone of that base next to it on the same volume (APFS clone on macOS, reflink on
Linux, an ordinary copy when cloning fails), and proves at the end that no case wrote into the base.
"""

from __future__ import annotations

import atexit
import contextlib
import hashlib
import os
from pathlib import Path
import re
import shutil
import signal
import stat
import subprocess
import sys
import tempfile
from typing import Callable, Iterator


def clone_tree(source: Path, target: Path) -> None:
    """Copy `source` to the new path `target`, sharing blocks with it where the volume allows."""
    if os.path.lexists(target):
        raise FileExistsError(target)
    if sys.platform == "darwin":
        clone = ["cp", "-c", "-p", "-R", str(source), str(target)]
    else:
        clone = ["cp", "--reflink=auto", "-p", "-R", str(source), str(target)]
    if subprocess.run(clone, capture_output=True, text=True).returncode == 0:
        return
    # Cloning is unavailable here (for example a volume without APFS clones): an ordinary copy.
    shutil.rmtree(target, ignore_errors=True)
    subprocess.run(["cp", "-p", "-R", str(source), str(target)], check=True)


def tree_digest(root: Path) -> str:
    """Hash every path under `root` with its type, mode and content (or link target)."""
    digest = hashlib.sha256()
    for directory, dirnames, filenames in os.walk(root):
        dirnames.sort()
        for name in sorted(dirnames + filenames):
            path = Path(directory, name)
            relative = path.relative_to(root).as_posix()
            info = os.lstat(path)
            if stat.S_ISLNK(info.st_mode):
                digest.update(f"L {relative} {os.readlink(path)}\0".encode())
            elif stat.S_ISDIR(info.st_mode):
                digest.update(f"D {relative} {stat.S_IMODE(info.st_mode):o}\0".encode())
            else:
                digest.update(f"F {relative} {stat.S_IMODE(info.st_mode):o} {info.st_size}\0".encode())
                with open(path, "rb") as handle:
                    for chunk in iter(lambda: handle.read(1 << 20), b""):
                        digest.update(chunk)
                digest.update(b"\0")
    return digest.hexdigest()


def _terminate(signum: int, frame: object) -> None:
    raise SystemExit(128 + signum)


class CloneRoot:
    """One run's temporary root: `base/` is the untouched copy, `cases/` holds each case's clone.

    The root is removed at interpreter exit, which covers a failing case and Ctrl-C. SIGTERM is
    turned into a normal exit so it takes the same path. Only SIGKILL leaves the root behind.
    """

    def __init__(self, prefix: str) -> None:
        self.root = Path(tempfile.mkdtemp(prefix=prefix))
        atexit.register(self.close)
        signal.signal(signal.SIGTERM, _terminate)
        self.base = self.root / "base"
        self.cases = self.root / "cases"
        self.cases.mkdir()
        self.base_digest: str | None = None
        self.serial = 0

    def build_base(self, populate: Callable[[Path], None]) -> None:
        """Fill `base/` once, then check that one clone of it hashes the same as the base."""
        populate(self.base)
        self.base_digest = tree_digest(self.base)
        probe = self.cases / "probe"
        clone_tree(self.base, probe)
        if tree_digest(probe) != self.base_digest:
            raise AssertionError("a clone of the base copy does not match the base copy")
        shutil.rmtree(probe)

    @contextlib.contextmanager
    def case(self, label: str) -> Iterator[Path]:
        """A path for one case's folder, which the case clones into and which is removed after it."""
        self.serial += 1
        name = re.sub(r"[^A-Za-z0-9._-]+", "-", label).strip("-")[:48]
        path = self.cases / f"{self.serial:04d}-{name}"
        try:
            yield path
        finally:
            shutil.rmtree(path, ignore_errors=True)

    def clone_base(self, target: Path) -> None:
        clone_tree(self.base, target)

    def assert_base_untouched(self) -> None:
        if self.base_digest is None:
            raise AssertionError("the base copy was never built")
        if tree_digest(self.base) != self.base_digest:
            raise AssertionError(
                "a case wrote into the base copy; every case may change only its own clone"
            )

    def close(self) -> None:
        shutil.rmtree(self.root, ignore_errors=True)
