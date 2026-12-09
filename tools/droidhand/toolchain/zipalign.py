#!/usr/bin/env python3
"""Minimal zip-align/repack for APKs (Android targetSdk 30+ needs a stored,
4-byte aligned resources.arsc).

Usage:
  zipalign.py in.apk out.apk [extra_file ...]

Extra files are stored at the APK root under their basename (e.g. classes.dex).
Stored entries (resources.arsc, classes.dex) are padded with the standard
0xD935 alignment extra field so their data starts on a 4-byte boundary.
"""
import os
import struct
import sys
import zipfile
import zlib

ALIGN = 4
DOS_TIME = 0
DOS_DATE = 0x21  # 1980-01-01
STORED = {"resources.arsc", "classes.dex"}


def read_entries(path):
    out = []
    with zipfile.ZipFile(path) as z:
        for zi in z.infolist():
            if zi.is_dir():
                continue
            out.append((zi.filename, z.read(zi.filename)))
    return out


def make_extra(extra_len):
    """Standard zipalign padding: ID 0xD935, payload starts with alignment."""
    payload_len = extra_len - 4
    payload = struct.pack("<H", ALIGN) + b"\x00" * (payload_len - 2)
    return struct.pack("<HH", 0xD935, payload_len) + payload


def main():
    if len(sys.argv) < 3:
        print(__doc__)
        return 2
    src, dst = sys.argv[1], sys.argv[2]
    entries = read_entries(src)
    for extra in sys.argv[3:]:
        name = os.path.basename(extra)
        with open(extra, "rb") as f:
            data = f.read()
        entries = [(n, d) for (n, d) in entries if n != name]
        entries.append((name, data))

    central = []
    with open(dst, "wb") as out:
        for name, data in entries:
            name_b = name.encode("utf-8")
            store = name in STORED
            if store:
                method = 0
                comp = data
                crc = zlib.crc32(data) & 0xFFFFFFFF
                usize = len(data)
                # Choose a valid extra length so the data offset is 4-aligned.
                base = out.tell() + 30 + len(name_b)
                need = (-base) % ALIGN
                if need == 0:
                    extra = b""
                else:
                    extra_len = need if need >= 6 else need + ALIGN
                    while extra_len % ALIGN != need or extra_len < 6:
                        extra_len += ALIGN
                    extra = make_extra(extra_len)
                csize = usize
            else:
                method = 8
                co = zlib.compressobj(9, zlib.DEFLATED, -15)
                comp = co.compress(data) + co.flush()
                crc = zlib.crc32(data) & 0xFFFFFFFF
                usize = len(data)
                csize = len(comp)
                extra = b""

            offset = out.tell()
            out.write(struct.pack(
                "<IHHHHHIIIHH",
                0x04034B50, 20, 0, method, DOS_TIME, DOS_DATE,
                crc, csize, usize, len(name_b), len(extra)))
            out.write(name_b)
            out.write(extra)
            out.write(comp)
            central.append((name_b, method, crc, csize, usize, extra, offset))

        cd_start = out.tell()
        for name_b, method, crc, csize, usize, extra, offset in central:
            out.write(struct.pack(
                "<IHHHHHHIIIHHHHHII",
                0x02014B50, 20, 20, 0, method, DOS_TIME, DOS_DATE,
                crc, csize, usize, len(name_b), len(extra), 0, 0, 0, 0, offset))
            out.write(name_b)
            out.write(extra)
        cd_size = out.tell() - cd_start
        out.write(struct.pack(
            "<IHHHHIIH", 0x06054B50, 0, 0, len(central), len(central),
            cd_size, cd_start, 0))
    print("wrote", dst, os.path.getsize(dst), "bytes,", len(central), "entries")
    return 0


if __name__ == "__main__":
    sys.exit(main())
