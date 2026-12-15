"""OCR of images the parser child exported (ADR-0010 stage 3; gate #28).

Runs in the PARENT parse stage, after the parser child has exited: the child cannot start
processes (its audit hook is unchanged). For each exported file:

* the file is opened without following links, must be a regular file of this user within the
  size limit, and its header alone (PNG IHDR, JPEG SOF, every TIFF IFD, PNM) gives the pixel
  count, checked per image and per document (``image_too_large``);
* Tesseract reads exactly those checked bytes on stdin (``tesseract stdin stdout -l eng --psm 3``)
  in a new session, with a minimal environment, ``OMP_THREAD_LIMIT=1``, RLIMIT_CPU, RLIMIT_AS
  (required off macOS), RLIMIT_FSIZE, RLIMIT_NPROC and RLIMIT_CORE set in ``preexec_fn``, and a
  wall-clock timeout bounded by the per-document OCR budget.

Any failure, timeout or exhausted budget refuses the whole document (``ocr_failed``), except for
supplementary images (1.5d: PDF images on pages with a text layer, inline and annotation
appearance images, listed with their ``coverage`` unit): one over the pixel, size or time budget
is listed there as not read instead. A Tesseract error on any image still refuses. A missing
or unusable Tesseract refuses it as ``ocr_unavailable``. OCR output is never passed silently.
The binary path is pinned in :class:`OcrConfig` and its version (Tesseract 5) is checked once.
Like the parser runner, this is a development sandbox, not an isolation boundary (1.5c-2 task).
"""

from __future__ import annotations

import contextlib
import os
import re
import resource
import shutil
import signal
import subprocess  # noqa: S404 - Tesseract is started with a fixed argument list, no shell
import sys
import threading
import time
from collections.abc import Callable
from dataclasses import dataclass, field
from typing import Any

from psc_evidence.pipeline import images, workfiles
from psc_evidence.pipeline import limits as codes
from psc_evidence.pipeline.limits import MIB, ParserLimits

OCR_TOOL = "tesseract"
_VERSION = re.compile(r"^tesseract v?(5\.\d{1,3}\.\d{1,3})\b")
_CONTROL = re.compile(r"[\x00-\x08\x0b\x0e-\x1f\x7f]")
# Leptonica and Tesseract report read failures on stderr ("Error in pixReadMemTiff: ...",
# "Error during processing.") and may still exit 0; normal runs print only notes such as
# "Estimating resolution as 300". Any "error" word refuses the document.
_ERROR = re.compile(rb"(?i)\berror\b")
_STDERR_BYTES = 1 * MIB
_READ_CHUNK = 64 * 1024
EXPORT_DIR = "ocr"
EXPORT_NAME = re.compile(r"^img-\d{4}\.(?:png|jpg|tif|pnm)$")


def default_binary() -> str | None:
    """``PSC_TESSERACT`` if set (an absolute path), else ``tesseract`` on PATH."""
    configured = os.environ.get("PSC_TESSERACT")
    if configured:
        return configured if os.path.isabs(configured) else None
    return shutil.which("tesseract")


@dataclass(frozen=True, slots=True)
class OcrConfig:
    binary: str | None = field(default_factory=default_binary)
    language: str = "eng"
    tessdata_dir: str | None = None  # TESSDATA_PREFIX; None keeps the binary's compiled default
    timeout_seconds: float = 120.0  # one image
    total_seconds: float = 600.0  # one document
    cpu_seconds: int = 120
    memory_bytes: int = 2 * 1024 * MIB
    output_bytes: int = 16 * MIB  # stdout per image, and RLIMIT_FSIZE


class OcrRejectedError(Exception):
    def __init__(self, reason: str) -> None:
        super().__init__(reason)
        self.reason = reason


class OcrTimeoutError(OcrRejectedError):
    """Tesseract ran out of time (its own limit or the document's remaining budget)."""

    def __init__(self) -> None:
        super().__init__(codes.OCR_FAILED)


@dataclass(frozen=True, slots=True)
class OcrImage:
    unit: str  # the text unit to produce, e.g. "ocr:page-3"
    file: str  # a file name in the export directory (EXPORT_NAME)
    # Supplementary images only: the coverage:unread unit that lists it if a budget runs out.
    coverage: str | None = None


def _rlimits(config: OcrConfig) -> Callable[[], None]:
    require_address_limit = sys.platform != "darwin"

    def apply() -> None:
        # Runs in the forked child before exec: no imports or allocation-heavy work here
        # (``resource`` is imported at module level).
        resource.setrlimit(resource.RLIMIT_CPU, (config.cpu_seconds, config.cpu_seconds + 1))
        resource.setrlimit(resource.RLIMIT_FSIZE, (config.output_bytes, config.output_bytes))
        resource.setrlimit(resource.RLIMIT_CORE, (0, 0))
        # RLIMIT_NPROC 0 stops Tesseract forking or starting threads (OMP_THREAD_LIMIT=1 keeps
        # OpenMP single-threaded). It counts per user and is not enforced for root or a process
        # with CAP_SYS_RESOURCE/CAP_SYS_ADMIN: the 1.5c-2 task must not run OCR as root.
        resource.setrlimit(resource.RLIMIT_NPROC, (0, 0))
        try:
            resource.setrlimit(resource.RLIMIT_AS, (config.memory_bytes, config.memory_bytes))
        except (ValueError, OSError):
            # macOS refuses RLIMIT_AS: there Tesseract's memory is bounded only by the pixel
            # pre-checks (development only). Linux (the parser task) must enforce it.
            if require_address_limit:
                raise

    return apply


class Tesseract:
    """The pinned Tesseract binary. ``version()`` is checked once and cached."""

    def __init__(self, config: OcrConfig | None = None) -> None:
        self.config = config or OcrConfig()
        self._version: str | None = None
        self._checked = False
        self._lock = threading.Lock()

    def _env(self) -> dict[str, str]:
        env = {"PATH": os.defpath, "OMP_THREAD_LIMIT": "1", "LC_ALL": "C"}
        if self.config.tessdata_dir:
            env["TESSDATA_PREFIX"] = self.config.tessdata_dir
        return env

    def _run(self, args: list[str], stdin: bytes, timeout: float) -> tuple[int, bytes, bytes]:
        binary = self.config.binary
        if binary is None:
            raise OcrRejectedError(codes.OCR_UNAVAILABLE)
        try:
            process = subprocess.Popen(  # noqa: S603 - pinned binary, fixed argv, no shell
                [binary, *args],
                stdin=subprocess.PIPE,
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                cwd="/",
                env=self._env(),
                start_new_session=True,
                close_fds=True,
                preexec_fn=_rlimits(self.config),  # rlimits before exec
            )
        except (OSError, subprocess.SubprocessError):
            raise OcrRejectedError(codes.OCR_FAILED) from None
        try:
            out, err = _communicate(process, stdin, max(timeout, 0.001), self.config.output_bytes)
        except OcrRejectedError:
            # The group was killed before any wait on a timeout (in _communicate); after the
            # process has been reaped its id is never signalled again (it may be reused).
            if process.returncode is None:
                _kill_group(process)
            raise
        return process.returncode, out, err

    def version(self) -> str | None:
        """``5.x.y`` if the configured binary is Tesseract 5 with the language installed."""
        with self._lock:
            if not self._checked:
                self._checked = True
                self._version = self._probe()
            return self._version

    def _probe(self) -> str | None:
        binary = self.config.binary
        if binary is None or not os.path.isabs(binary) or not os.access(binary, os.X_OK):
            return None
        try:
            code, out, _ = self._run(["--version"], b"", 30.0)
            match = _VERSION.match(out.decode("utf-8", "replace").strip())
            if code != 0 or match is None:
                return None
            code, out, _ = self._run(["--list-langs"], b"", 30.0)
        except OcrRejectedError:
            return None
        languages = out.decode("utf-8", "replace").split()
        return match.group(1) if code == 0 and self.config.language in languages else None

    def recognise(self, data: bytes, timeout: float) -> str:
        """The text in one image (already checked); raises :class:`OcrRejectedError`."""
        code, out, err = self._run(
            ["stdin", "stdout", "-l", self.config.language, "--psm", "3"],
            data,
            min(timeout, self.config.timeout_seconds),
        )
        # Tesseract exits 0 when Leptonica cannot read an image (e.g. a TIFF page too large to
        # allocate) and returns no text: any error it reports refuses the document.
        if code != 0 or _ERROR.search(err):
            raise OcrRejectedError(codes.OCR_FAILED)
        text = out.decode("utf-8", "replace").replace("\x0c", "\n")
        return _CONTROL.sub(" ", text)


def _drain(stream: Any, cap: int, sink: list[bytes], over: list[bool]) -> None:
    """Reads ``stream`` in chunks until EOF, keeping at most ``cap`` bytes; past the cap it
    flags an overflow and discards the rest (so the process is not blocked on a full pipe)."""
    total = 0
    while chunk := stream.read(_READ_CHUNK):
        total += len(chunk)
        if total > cap:
            if not over:
                over.append(True)
            sink.clear()
            continue
        sink.append(chunk)


def _kill_group(process: subprocess.Popen[bytes]) -> None:
    """Kills the (unreaped) process and its group, then reaps it."""
    with contextlib.suppress(ProcessLookupError, PermissionError):
        os.killpg(process.pid, signal.SIGKILL)
    with contextlib.suppress(ProcessLookupError):
        process.kill()
    process.wait()


def _feed(stream: Any, data: bytes) -> None:
    with contextlib.suppress(BrokenPipeError, OSError):
        stream.write(data)
    with contextlib.suppress(BrokenPipeError, OSError):
        stream.close()


def _communicate(
    process: subprocess.Popen[bytes], data: bytes, timeout: float, cap: int
) -> tuple[bytes, bytes]:
    """stdin written and stdout/stderr read incrementally, each output capped (stdout at
    ``cap``, stderr at 1 MiB); a timeout or an overflow raises (the caller kills the group)."""
    out: list[bytes] = []
    err: list[bytes] = []
    over: list[bool] = []
    threads = [
        threading.Thread(target=_feed, args=(process.stdin, data), daemon=True),
        threading.Thread(target=_drain, args=(process.stdout, cap, out, over), daemon=True),
        threading.Thread(target=_drain, args=(process.stderr, _STDERR_BYTES, err, over), daemon=True),
    ]
    for thread in threads:
        thread.start()
    deadline = time.monotonic() + timeout
    try:
        process.wait(timeout=timeout)
    except subprocess.TimeoutExpired:
        _kill_group(process)  # still unreaped: its process group id is still ours to signal
        raise OcrTimeoutError from None
    for thread in threads[1:]:
        thread.join(max(deadline - time.monotonic(), 0.5))
        if thread.is_alive() or over:  # still writing (a descendant holds the pipe) or too much
            raise OcrRejectedError(codes.OCR_FAILED)
    return b"".join(out), b"".join(err)


def _read_export(directory_fd: int, name: str, limits: ParserLimits) -> bytes:
    """An exported file, read through the export directory's descriptor (:mod:`.workfiles`):
    a regular, singly linked file of this user within the per-image size limit."""
    if not EXPORT_NAME.match(name):
        raise OcrRejectedError(codes.PARSE_OUTPUT_INVALID)
    try:
        return workfiles.read_file(directory_fd, name, limits.image_max_bytes)
    except workfiles.WorkFileError as e:
        reason = codes.IMAGE_TOO_LARGE if e.kind == "too_large" else codes.PARSE_OUTPUT_INVALID
        raise OcrRejectedError(reason) from None


def recognise_all(
    exported: list[OcrImage], workdir_fd: int, limits: ParserLimits, engine: Tesseract | None
) -> tuple[list[dict[str, str]], str, list[tuple[str, str]]]:
    """Text units for the exported images, the Tesseract version that produced them, and the
    ``(coverage unit, line)`` of supplementary images a budget left unread.

    Every image is header-checked before any OCR runs, so an oversized image refuses the
    document without starting Tesseract. Required images are read first. Raises
    :class:`OcrRejectedError`."""
    if len(exported) > limits.ocr_max_images:
        raise OcrRejectedError(codes.OCR_FAILED)
    try:
        directory_fd = workfiles.open_directory(EXPORT_DIR, dir_fd=workdir_fd)
    except workfiles.WorkFileError:
        raise OcrRejectedError(codes.PARSE_OUTPUT_INVALID) from None
    unread: list[tuple[str, str]] = []
    try:
        checked = _checked_images(exported, directory_fd, limits, unread)
    finally:
        os.close(directory_fd)
    version = engine.version() if engine is not None else None
    if engine is None or version is None:
        raise OcrRejectedError(codes.OCR_UNAVAILABLE)
    deadline = time.monotonic() + engine.config.total_seconds
    texts: dict[int, str] = {}
    order = sorted(range(len(checked)), key=lambda i: checked[i][0].coverage is not None)
    for i in order:
        image, data = checked[i]
        remaining = deadline - time.monotonic()
        try:
            if remaining <= 0:
                raise OcrTimeoutError
            texts[i] = engine.recognise(data, remaining)
        except OcrTimeoutError:
            if image.coverage is None:
                raise
            unread.append((image.coverage, f"pdf image not read: {_label(image.unit)} (ocr time budget)"))
    units = [
        {"name": image.unit, "format": "text", "content": texts[i]}
        for i, (image, _) in enumerate(checked)
        if i in texts
    ]
    return units, version, unread


def _label(unit: str) -> str:
    return unit.removeprefix("ocr:")


def _checked_images(
    exported: list[OcrImage], directory_fd: int, limits: ParserLimits, unread: list[tuple[str, str]]
) -> list[tuple[OcrImage, bytes]]:
    checked: list[tuple[OcrImage, bytes]] = []
    pixels = 0
    size = 0
    for image in exported:
        try:
            data = _read_export(directory_fd, image.file, limits)
        except OcrRejectedError as e:
            if image.coverage is None or e.reason != codes.IMAGE_TOO_LARGE:
                raise
            unread.append((image.coverage, f"pdf image not read: {_label(image.unit)} (ocr budget)"))
            continue
        info = images.read(data)
        if info is None:
            raise OcrRejectedError(codes.OCR_FAILED)
        over = (
            info.largest > limits.image_max_pixels
            or pixels + info.pixels > limits.ocr_max_total_pixels
            or size + len(data) > limits.ocr_max_total_bytes
        )
        if over:
            if image.coverage is None:
                raise OcrRejectedError(codes.IMAGE_TOO_LARGE)
            unread.append((image.coverage, f"pdf image not read: {_label(image.unit)} (ocr budget)"))
            continue
        pixels += info.pixels
        size += len(data)
        checked.append((image, data))
    return checked
