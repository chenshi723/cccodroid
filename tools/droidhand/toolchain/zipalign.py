#!/usr/bin/env python3
"""Minimal zip-align/repack for APKs (Android targetSdk 30+ needs a stored,
4-byte aligned resources.arsc & classes*.dex, and 16KB page-aligned stored .so).

Usage:
  zipalign.py in.apk out.apk [extra_file ...]

Extra files are stored at the APK root under their basename (e.g. classes.dex).
Stored entries are padded with the standard 0xD935 alignment extra field so
their data starts on the target boundary (4 bytes for resources.arsc / classes*.dex
/ generic stored entries; 16384 bytes for *.so native libraries).
"""
import os
import re
import struct
import sys
import tempfile
import zipfile
import zlib

ALIGN = 4
ALIGN_16K = 16384
DOS_TIME = 0
DOS_DATE = 0x21  # 1980-01-01
UTF8_FLAG = 0x0800
DEX_RE = re.compile(r"^classes\d*\.dex$")


def read_entries(path):
    out = []
    with zipfile.ZipFile(path) as z:
        for zi in z.infolist():
            if zi.is_dir():
                continue
            out.append((zi.filename, z.read(zi.filename), zi.compress_type))
    return out


def make_extra(extra_len, align=ALIGN):
    """Standard zipalign padding: ID 0xD935, payload starts with alignment."""
    if extra_len < 6:
        raise ValueError(f"extra_len must be >= 6, got {extra_len}")
    payload_len = extra_len - 4
    payload = struct.pack("<H", align) + b"\x00" * (payload_len - 2)
    return struct.pack("<HH", 0xD935, payload_len) + payload


def is_same_path(src, dst):
    if os.path.realpath(src) == os.path.realpath(dst):
        return True
    try:
        return os.path.exists(dst) and os.path.samefile(src, dst)
    except OSError:
        return False


def entry_layout(name, compress_type):
    if name == "resources.arsc" or DEX_RE.match(name):
        return zipfile.ZIP_STORED, ALIGN
    if name.endswith(".so") and compress_type == zipfile.ZIP_STORED:
        return zipfile.ZIP_STORED, ALIGN_16K
    if compress_type == zipfile.ZIP_STORED:
        return zipfile.ZIP_STORED, ALIGN
    return zipfile.ZIP_DEFLATED, 0


def default_extra_compress_type(name):
    if name == "resources.arsc" or DEX_RE.match(name) or name.endswith(".so"):
        return zipfile.ZIP_STORED
    return zipfile.ZIP_DEFLATED


def main():
    if len(sys.argv) < 3:
        print(__doc__)
        return 2
    src, dst = sys.argv[1], sys.argv[2]
    if is_same_path(src, dst):
        print(f"error: source and destination must not be the same file: {dst}",
              file=sys.stderr)
        return 2

    entries = read_entries(src)
    for extra in sys.argv[3:]:
        name = os.path.basename(extra)
        with open(extra, "rb") as f:
            data = f.read()
        entries = [(n, d, ct) for (n, d, ct) in entries if n != name]
        entries.append((name, data, default_extra_compress_type(name)))

    dst_abs = os.path.abspath(dst)
    dst_dir = os.path.dirname(dst_abs) or "."
    os.makedirs(dst_dir, exist_ok=True)

    central = []
    tmp_path = None
    try:
        with tempfile.NamedTemporaryFile(
                dir=dst_dir, prefix=".zipalign-", suffix=".tmp", delete=False) as out:
            tmp_path = out.name
            for name, data, orig_compress_type in entries:
                name_b = name.encode("utf-8")
                method, align = entry_layout(name, orig_compress_type)
                crc = zlib.crc32(data) & 0xFFFFFFFF
                usize = len(data)
                if method == zipfile.ZIP_STORED:
                    comp = data
                    csize = usize
                    base = out.tell() + 30 + len(name_b)
                    need = (-base) % align
                    if need == 0:
                        extra = b""
                    else:
                        extra_len = need
                        while extra_len < 6:
                            extra_len += align
                        extra = make_extra(extra_len, align)
                else:
                    method = zipfile.ZIP_DEFLATED
                    co = zlib.compressobj(9, zlib.DEFLATED, -15)
                    comp = co.compress(data) + co.flush()
                    csize = len(comp)
                    extra = b""

                offset = out.tell()
                out.write(struct.pack(
                    "<IHHHHHIIIHH",
                    0x04034B50, 20, UTF8_FLAG, method, DOS_TIME, DOS_DATE,
                    crc, csize, usize, len(name_b), len(extra)))
                out.write(name_b)
                out.write(extra)
                out.write(comp)
                central.append((name_b, method, crc, csize, usize, extra, offset))

            cd_start = out.tell()
            for name_b, method, crc, csize, usize, extra, offset in central:
                out.write(struct.pack(
                    "<IHHHHHHIIIHHHHHII",
                    0x02014B50, 20, 20, UTF8_FLAG, method, DOS_TIME, DOS_DATE,
                    crc, csize, usize, len(name_b), len(extra), 0, 0, 0, 0, offset))
                out.write(name_b)
                out.write(extra)
            cd_size = out.tell() - cd_start
            out.write(struct.pack(
                "<IHHHHIIH", 0x06054B50, 0, 0, len(central), len(central),
                cd_size, cd_start, 0))
            out.flush()
            os.fsync(out.fileno())
        os.replace(tmp_path, dst_abs)
        tmp_path = None
    finally:
        if tmp_path is not None and os.path.exists(tmp_path):
            try:
                os.unlink(tmp_path)
            except OSError:
                pass

    print("wrote", dst, os.path.getsize(dst), "bytes,", len(central), "entries")
    return 0


if __name__ == "__main__":
    sys.exit(main())
