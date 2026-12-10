"""Image headers for OCR: format and dimensions, read without decoding any pixels.

Used twice: by the parser child before it exports an image for OCR, and by the parent on the
exported file before Tesseract runs (the child is not trusted). Only the formats the parser
exports are known: PNG, JPEG, TIFF (every page of a multi-page file) and binary PNM (PBM, PGM,
PPM, which the parser writes for raw PDF images). Anything else, or a header that cannot be
read completely, is ``None``: the caller refuses it.
"""

from __future__ import annotations

import re
import struct
from dataclasses import dataclass

PNG_MAGIC = b"\x89PNG\r\n\x1a\n"
JPEG_MAGIC = b"\xff\xd8\xff"
TIFF_MAGIC = (b"II*\x00", b"MM\x00*")
PNM_MAGIC = (b"P4", b"P5", b"P6")
_TIFF_MAX_PAGES = 64
_TIFF_MAX_TAGS = 4_096
_PNM_BITMAP = re.compile(rb"^P(4)\s(\d{1,6})\s(\d{1,6})\s()")
_PNM_GREY = re.compile(rb"^P([56])\s(\d{1,6})\s(\d{1,6})\s(\d{1,5})\s")
# JPEG start-of-frame markers (baseline, extended, progressive, lossless, arithmetic).
_SOF = frozenset({0xC0, 0xC1, 0xC2, 0xC3, 0xC5, 0xC6, 0xC7, 0xC9, 0xCA, 0xCB, 0xCD, 0xCE, 0xCF})


@dataclass(frozen=True, slots=True)
class ImageInfo:
    kind: str  # png | jpeg | tiff | pnm
    pixels: int  # summed over every page of a TIFF
    pages: int
    largest: int  # pixels of the largest page


def kind_of(data: bytes) -> str | None:
    """The image kind from the signature, or None."""
    if data.startswith(PNG_MAGIC):
        return "png"
    if data.startswith(JPEG_MAGIC):
        return "jpeg"
    if data.startswith(TIFF_MAGIC):
        return "tiff"
    if data[:2] in PNM_MAGIC:
        return "pnm"
    return None


def read(data: bytes) -> ImageInfo | None:
    """Format and pixel count from the header(s) only; None if unknown or incomplete."""
    kind = kind_of(data)
    try:
        if kind == "png":
            return _png(data)
        if kind == "jpeg":
            return _jpeg(data)
        if kind == "tiff":
            return _tiff(data)
        if kind == "pnm":
            return _pnm(data)
    except (struct.error, IndexError, ValueError):
        return None
    return None


def _png(data: bytes) -> ImageInfo | None:
    # The IHDR chunk must come first: length 13, type IHDR, width, height.
    length, chunk = struct.unpack(">I4s", data[8:16])
    if length != 13 or chunk != b"IHDR":
        return None
    width, height = struct.unpack(">II", data[16:24])
    if not width or not height or b"IEND" not in data[-12:]:
        return None
    return ImageInfo("png", width * height, 1, width * height)


def _jpeg(data: bytes) -> ImageInfo | None:
    position = 2
    while position + 4 <= len(data):
        if data[position] != 0xFF:
            return None
        marker = data[position + 1]
        if marker == 0xFF:  # fill byte
            position += 1
            continue
        if marker in (0xD8, 0x01) or 0xD0 <= marker <= 0xD7:  # no length
            position += 2
            continue
        (length,) = struct.unpack(">H", data[position + 2 : position + 4])
        if length < 2 or position + 2 + length > len(data):
            return None
        if marker in _SOF:
            height, width = struct.unpack(">HH", data[position + 5 : position + 9])
            # The scan data must be complete: the image ends with an EOI marker.
            if not width or not height or not data.rstrip(b"\x00").endswith(b"\xff\xd9"):
                return None
            return ImageInfo("jpeg", width * height, 1, width * height)
        if marker == 0xDA:  # start of scan before any frame header
            return None
        position += 2 + length
    return None


def _tiff(data: bytes) -> ImageInfo | None:
    order = "<" if data.startswith(b"II") else ">"
    (offset,) = struct.unpack(order + "I", data[4:8])
    seen: set[int] = set()
    pixels = 0
    pages = 0
    largest = 0
    while offset:
        if offset in seen or pages >= _TIFF_MAX_PAGES or offset + 2 > len(data):
            return None
        seen.add(offset)
        (count,) = struct.unpack(order + "H", data[offset : offset + 2])
        if count > _TIFF_MAX_TAGS or offset + 2 + 12 * count + 4 > len(data):
            return None
        width = height = 0
        for index in range(count):
            entry = offset + 2 + 12 * index
            tag, kind, number = struct.unpack(order + "HHI", data[entry : entry + 8])
            if tag in (256, 257) and number == 1:
                if kind == 3:  # SHORT
                    (value,) = struct.unpack(order + "H", data[entry + 8 : entry + 10])
                elif kind == 4:  # LONG
                    (value,) = struct.unpack(order + "I", data[entry + 8 : entry + 12])
                else:
                    return None
                if tag == 256:
                    width = value
                else:
                    height = value
        if not width or not height:
            return None
        pixels += width * height
        largest = max(largest, width * height)
        pages += 1
        (offset,) = struct.unpack(order + "I", data[offset + 2 + 12 * count : offset + 6 + 12 * count])
    return ImageInfo("tiff", pixels, pages, largest) if pages else None


def _pnm(data: bytes) -> ImageInfo | None:
    # Only the exact header shape the parser writes ("P5 <w> <h> 255\n"; no comments).
    match = (_PNM_BITMAP if data.startswith(b"P4") else _PNM_GREY).match(data[:64])
    if match is None:
        return None
    kind, width, height = match.group(1), int(match.group(2)), int(match.group(3))
    if not width or not height:
        return None
    if kind == b"4":
        expected = ((width + 7) // 8) * height
    else:
        if int(match.group(4)) != 255:
            return None
        expected = width * height * (3 if kind == b"6" else 1)
    if len(data) - match.end() != expected:
        return None
    return ImageInfo("pnm", width * height, 1, width * height)
