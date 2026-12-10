"""Reading what a parser child left in its work directory (untrusted; review 1.5c-2a M1).

The parent opens the work directory once, before the child starts, with ``O_DIRECTORY |
O_NOFOLLOW``, and reaches everything inside it relative to that descriptor: a renamed or
replaced directory, a symlinked ``ocr`` directory or file, a FIFO or device (which would block or
have side effects on open), and a hard link to a file elsewhere are all refused. Files are opened
with ``O_NONBLOCK`` and must be regular files of this user with exactly one link, within a size
cap, read with a bounded read.
"""

from __future__ import annotations

import os
import stat

_DIRECTORY_FLAGS = os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW | os.O_CLOEXEC
_FILE_FLAGS = os.O_RDONLY | os.O_NONBLOCK | os.O_NOFOLLOW | os.O_CLOEXEC


class WorkFileError(Exception):
    """``too_large``: a regular file over the cap; ``invalid``: anything else unacceptable."""

    def __init__(self, kind: str) -> None:
        super().__init__(kind)
        self.kind = kind


def _plain(name: str) -> bool:
    return bool(name) and "/" not in name and "\x00" not in name and name not in (".", "..")


def open_directory(path: str, dir_fd: int | None = None) -> int:
    """A directory descriptor (never through a symlink); raises :class:`WorkFileError`."""
    if dir_fd is not None and not _plain(path):
        raise WorkFileError("invalid")
    try:
        fd = os.open(path, _DIRECTORY_FLAGS, dir_fd=dir_fd)
    except OSError:
        raise WorkFileError("invalid") from None
    info = os.fstat(fd)
    if not stat.S_ISDIR(info.st_mode) or info.st_uid != os.getuid():
        os.close(fd)
        raise WorkFileError("invalid")
    return fd


def read_file(dir_fd: int, name: str, cap: int) -> bytes:
    """The bytes of ``name`` in the directory ``dir_fd``; raises :class:`WorkFileError`."""
    if not _plain(name):
        raise WorkFileError("invalid")
    try:
        fd = os.open(name, _FILE_FLAGS, dir_fd=dir_fd)
    except OSError:
        raise WorkFileError("invalid") from None
    with os.fdopen(fd, "rb") as stream:
        info = os.fstat(stream.fileno())
        if not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid() or info.st_nlink != 1:
            raise WorkFileError("invalid")
        if info.st_size > cap:
            raise WorkFileError("too_large")
        data = stream.read(cap + 1)
    if len(data) > cap:
        raise WorkFileError("too_large")
    return data
