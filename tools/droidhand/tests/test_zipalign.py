# SPDX-License-Identifier: Apache-2.0
import contextlib
import importlib.util
import io
from pathlib import Path
import struct
import sys
import tempfile
import unittest
from unittest.mock import patch
import zipfile

ZIPALIGN_PATH = Path(__file__).resolve().parents[1] / "toolchain" / "zipalign.py"
SPEC = importlib.util.spec_from_file_location("zipalign", ZIPALIGN_PATH)
zipalign = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(zipalign)


def parse_zip_headers(blob: bytes):
    """Parse raw Local File Headers and Central Directory Headers from a ZIP archive."""
    local_entries = []
    pos = 0
    while pos + 4 <= len(blob):
        sig = struct.unpack_from("<I", blob, pos)[0]
        if sig == 0x04034B50:
            (
                _sig, _ver, flags, method, _mtime, _mdate,
                _crc, csize, usize, fname_len, extra_len
            ) = struct.unpack_from("<IHHHHHIIIHH", blob, pos)
            name_start = pos + 30
            extra_start = name_start + fname_len
            data_start = extra_start + extra_len
            name = blob[name_start:extra_start].decode("utf-8")
            extra = blob[extra_start:data_start]
            local_entries.append({
                "name": name,
                "flags": flags,
                "method": method,
                "csize": csize,
                "usize": usize,
                "extra": extra,
                "lfh_offset": pos,
                "data_offset": data_start,
            })
            pos = data_start + csize
        elif sig == 0x02014B50:
            break
        else:
            raise AssertionError(f"unexpected ZIP signature {sig:#x} at {pos}")

    central_entries = []
    while pos + 4 <= len(blob):
        sig = struct.unpack_from("<I", blob, pos)[0]
        if sig == 0x02014B50:
            (
                _sig, _vm, _vn, flags, method, _mtime, _mdate,
                _crc, csize, usize, fname_len, extra_len, comment_len,
                _disk, _iattr, _eattr, lfh_offset
            ) = struct.unpack_from("<IHHHHHHIIIHHHHHII", blob, pos)
            name_start = pos + 46
            extra_start = name_start + fname_len
            name = blob[name_start:extra_start].decode("utf-8")
            extra = blob[extra_start:extra_start + extra_len]
            central_entries.append({
                "name": name,
                "flags": flags,
                "method": method,
                "csize": csize,
                "usize": usize,
                "extra": extra,
                "lfh_offset": lfh_offset,
            })
            pos = extra_start + extra_len + comment_len
        elif sig == 0x06054B50:
            break
        else:
            raise AssertionError(f"unexpected CD signature {sig:#x} at {pos}")

    return local_entries, central_entries


def run_zipalign(argv):
    with patch.object(sys, "argv", ["zipalign.py"] + list(argv)), \
         contextlib.redirect_stdout(io.StringIO()), \
         contextlib.redirect_stderr(io.StringIO()) as err:
        rc = zipalign.main()
    return rc, err.getvalue()


class ZipalignTests(unittest.TestCase):
    def test_refuses_same_path_src_and_dst(self):
        with tempfile.TemporaryDirectory() as directory:
            apk = Path(directory) / "app.apk"
            with zipfile.ZipFile(apk, "w") as z:
                z.writestr("AndroidManifest.xml", b"manifest")
            original = apk.read_bytes()

            rc, err = run_zipalign([str(apk), str(apk)])
            self.assertEqual(rc, 2)
            self.assertIn("same file", err)
            self.assertEqual(apk.read_bytes(), original)

            # Relative / symlink path pointing to the same file is also refused
            alias = Path(directory) / "alias.apk"
            alias.symlink_to(apk)
            rc2, _ = run_zipalign([str(apk), str(alias)])
            self.assertEqual(rc2, 2)
            self.assertEqual(apk.read_bytes(), original)

    def test_preserves_existing_zip_stored_entries(self):
        with tempfile.TemporaryDirectory() as directory:
            src = Path(directory) / "in.apk"
            dst = Path(directory) / "out.apk"
            with zipfile.ZipFile(src, "w") as z:
                z.writestr("assets/raw.bin", b"\x01\x02\x03\x04" * 8, compress_type=zipfile.ZIP_STORED)
                z.writestr("res/layout/main.xml", b"<LinearLayout/>" * 10, compress_type=zipfile.ZIP_DEFLATED)

            rc, _ = run_zipalign([str(src), str(dst)])
            self.assertEqual(rc, 0)

            with zipfile.ZipFile(dst) as z:
                infos = {zi.filename: zi for zi in z.infolist()}
                self.assertEqual(infos["assets/raw.bin"].compress_type, zipfile.ZIP_STORED)
                self.assertEqual(infos["res/layout/main.xml"].compress_type, zipfile.ZIP_DEFLATED)
                self.assertEqual(z.read("assets/raw.bin"), b"\x01\x02\x03\x04" * 8)

            local_entries, _ = parse_zip_headers(dst.read_bytes())
            raw_entry = next(e for e in local_entries if e["name"] == "assets/raw.bin")
            self.assertEqual(raw_entry["data_offset"] % 4, 0)

    def test_multi_dex_4_byte_data_offset_alignment(self):
        with tempfile.TemporaryDirectory() as directory:
            src = Path(directory) / "base.apk"
            dst = Path(directory) / "aligned.apk"
            dex1 = Path(directory) / "classes.dex"
            dex2 = Path(directory) / "classes2.dex"
            dex3 = Path(directory) / "classes10.dex"
            dex1.write_bytes(b"dex\n035\x00" + b"A" * 101)
            dex2.write_bytes(b"dex\n035\x00" + b"B" * 203)
            dex3.write_bytes(b"dex\n035\x00" + b"C" * 55)

            with zipfile.ZipFile(src, "w") as z:
                z.writestr("AndroidManifest.xml", b"manifest", compress_type=zipfile.ZIP_DEFLATED)

            rc, _ = run_zipalign([str(src), str(dst), str(dex1), str(dex2), str(dex3)])
            self.assertEqual(rc, 0)

            local_entries, _ = parse_zip_headers(dst.read_bytes())
            by_name = {e["name"]: e for e in local_entries}
            for name, path in (("classes.dex", dex1), ("classes2.dex", dex2), ("classes10.dex", dex3)):
                entry = by_name[name]
                self.assertEqual(entry["method"], zipfile.ZIP_STORED)
                self.assertEqual(entry["data_offset"] % 4, 0, f"{name} offset {entry['data_offset']}")
            with zipfile.ZipFile(dst) as z:
                self.assertEqual(z.read("classes.dex"), dex1.read_bytes())
                self.assertEqual(z.read("classes2.dex"), dex2.read_bytes())
                self.assertEqual(z.read("classes10.dex"), dex3.read_bytes())

    def test_native_so_16kb_page_alignment(self):
        with tempfile.TemporaryDirectory() as directory:
            src = Path(directory) / "in.apk"
            dst = Path(directory) / "out.apk"
            so_bytes = b"\x7fELF" + b"\x99" * 4096
            with zipfile.ZipFile(src, "w") as z:
                z.writestr("AndroidManifest.xml", b"abc", compress_type=zipfile.ZIP_DEFLATED)
                z.writestr("lib/arm64-v8a/libfoo.so", so_bytes, compress_type=zipfile.ZIP_STORED)

            rc, _ = run_zipalign([str(src), str(dst)])
            self.assertEqual(rc, 0)

            local_entries, _ = parse_zip_headers(dst.read_bytes())
            so_entry = next(e for e in local_entries if e["name"] == "lib/arm64-v8a/libfoo.so")
            self.assertEqual(so_entry["method"], zipfile.ZIP_STORED)
            self.assertEqual(so_entry["data_offset"] % 16384, 0)
            if so_entry["extra"]:
                tag, payload_len, align = struct.unpack_from("<HHH", so_entry["extra"], 0)
                self.assertEqual(tag, 0xD935)
                self.assertEqual(payload_len, len(so_entry["extra"]) - 4)
                self.assertEqual(align, 16384)

    def test_utf8_flag_bit_11_in_local_and_central_headers(self):
        with tempfile.TemporaryDirectory() as directory:
            src = Path(directory) / "utf8.apk"
            dst = Path(directory) / "utf8-aligned.apk"
            non_ascii = "assets/中文路径-αβ.txt"
            with zipfile.ZipFile(src, "w") as z:
                z.writestr(non_ascii, "你好世界".encode("utf-8"), compress_type=zipfile.ZIP_DEFLATED)

            rc, _ = run_zipalign([str(src), str(dst)])
            self.assertEqual(rc, 0)

            local_entries, central_entries = parse_zip_headers(dst.read_bytes())
            self.assertEqual(local_entries[0]["name"], non_ascii)
            self.assertEqual(central_entries[0]["name"], non_ascii)
            self.assertTrue(local_entries[0]["flags"] & 0x0800)
            self.assertTrue(central_entries[0]["flags"] & 0x0800)
            with zipfile.ZipFile(dst) as z:
                self.assertEqual(z.read(non_ascii).decode("utf-8"), "你好世界")

    def test_resources_arsc_4_byte_alignment_and_0xd935_extra_validity(self):
        with self.assertRaises(ValueError):
            zipalign.make_extra(5, 4)

        extra_6 = zipalign.make_extra(6, 4)
        self.assertEqual(len(extra_6), 6)
        self.assertEqual(struct.unpack("<HHH", extra_6), (0xD935, 2, 4))

        extra_16k = zipalign.make_extra(10, 16384)
        self.assertEqual(len(extra_16k), 10)
        tag, plen, align = struct.unpack_from("<HHH", extra_16k, 0)
        self.assertEqual((tag, plen, align), (0xD935, 6, 16384))
        self.assertEqual(extra_16k[6:], b"\x00" * 4)

        with tempfile.TemporaryDirectory() as directory:
            src = Path(directory) / "base.apk"
            dst = Path(directory) / "aligned.apk"
            # Pick a filename length that forces non-zero padding before resources.arsc
            with zipfile.ZipFile(src, "w") as z:
                z.writestr("a", b"1", compress_type=zipfile.ZIP_DEFLATED)
                z.writestr("resources.arsc", b"ARSC" + b"\x11" * 100, compress_type=zipfile.ZIP_DEFLATED)

            rc, _ = run_zipalign([str(src), str(dst)])
            self.assertEqual(rc, 0)

            local_entries, _ = parse_zip_headers(dst.read_bytes())
            res_entry = next(e for e in local_entries if e["name"] == "resources.arsc")
            self.assertEqual(res_entry["method"], zipfile.ZIP_STORED)
            self.assertEqual(res_entry["data_offset"] % 4, 0)
            if res_entry["extra"]:
                self.assertGreaterEqual(len(res_entry["extra"]), 6)
                tag, plen, align = struct.unpack_from("<HHH", res_entry["extra"], 0)
                self.assertEqual(tag, 0xD935)
                self.assertEqual(plen, len(res_entry["extra"]) - 4)
                self.assertEqual(align, 4)

    def test_atomic_write_creates_parent_dir_and_leaves_no_temp_files(self):
        with tempfile.TemporaryDirectory() as directory:
            src = Path(directory) / "in.apk"
            out_dir = Path(directory) / "nested" / "dir"
            dst = out_dir / "out.apk"
            with zipfile.ZipFile(src, "w") as z:
                z.writestr("resources.arsc", b"ARSC", compress_type=zipfile.ZIP_STORED)

            rc, _ = run_zipalign([str(src), str(dst)])
            self.assertEqual(rc, 0)
            self.assertTrue(dst.exists())
            leftovers = [p for p in out_dir.iterdir() if p.name.startswith(".zipalign-")]
            self.assertEqual(leftovers, [])
