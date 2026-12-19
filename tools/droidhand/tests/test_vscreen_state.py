# SPDX-License-Identifier: Apache-2.0
import contextlib
import importlib.util
import io
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
import threading
import types
import unittest
from unittest.mock import patch

SOURCE = Path(__file__).resolve().parents[1] / "droidhand.py"
SPEC = importlib.util.spec_from_file_location("droidhand", SOURCE)
cli = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(cli)


class VscreenStateTests(unittest.TestCase):
    def test_flock_concurrent_save_and_load_atomic_0600(self):
        with tempfile.TemporaryDirectory() as directory:
            state_path = Path(directory) / "vscreen-state.json"
            lock_path = Path(directory) / "vscreen-state.lock"
            errors = []
            read_snapshots = []
            stop_event = threading.Event()

            with patch.object(cli, "VS_STATE_FILE", str(state_path)):
                cli.save_vscreen_state({"display_id": 1, "writer": 0, "seq": 0})

                def writer(worker_id: int):
                    try:
                        for seq in range(15):
                            cli.save_vscreen_state({
                                "display_id": 10 + worker_id,
                                "writer": worker_id,
                                "seq": seq,
                                "token": f"tok-{worker_id}-{seq}",
                            })
                    except BaseException as exc:
                        errors.append(exc)

                def reader():
                    try:
                        while not stop_event.is_set():
                            loaded = cli.load_vscreen_state()
                            if loaded is not None:
                                read_snapshots.append(loaded)
                    except BaseException as exc:
                        errors.append(exc)

                readers = [threading.Thread(target=reader) for _ in range(2)]
                writers = [threading.Thread(target=writer, args=(i,)) for i in range(4)]
                for t in readers + writers:
                    t.start()
                for t in writers:
                    t.join()
                stop_event.set()
                for t in readers:
                    t.join()

                self.assertEqual(errors, [])
                self.assertGreater(len(read_snapshots), 0)
                for snap in read_snapshots:
                    self.assertIsInstance(snap, dict)
                    self.assertIn("display_id", snap)
                    self.assertIn("writer", snap)

                self.assertEqual(state_path.stat().st_mode & 0o777, 0o600)
                self.assertEqual(lock_path.stat().st_mode & 0o777, 0o600)
                tmp_leftovers = [p for p in Path(directory).iterdir()
                                 if p.name.startswith(".vscreen-state.")]
                self.assertEqual(tmp_leftovers, [])

    def test_cmd_vscreen_create_rollback_on_register_failure_and_timeout(self):
        bootstrap = {
            "ok": True,
            "service": "droidhand-vscreen",
            "active": True,
            "display_id": 15,
            "width": 1080,
            "height": 2340,
            "density": 420,
            "port": 19123,
            "pid": 5678,
            "uid": 2000,
            "core_id": "core-abc",
            "started_at": 1700000000000,
            "token": "vs-secret-token",
        }
        started_line = cli.VS_BOOTSTRAP_PREFIX + json.dumps(bootstrap) + "\n"

        # Case 1: /vscreen/register returns ok=False -> rolls back via /destroy
        with tempfile.TemporaryDirectory() as directory:
            state_path = Path(directory) / "vscreen-state.json"

            class FakeClient:
                base = "http://127.0.0.1:18765"

                def json(self, path, method="GET", payload=None):
                    if path == "/vscreen/status":
                        return {"ok": True, "active": False, "registered": False}
                    if path == "/vscreen/register":
                        return {"ok": False, "error": "self_port_forbidden"}
                    raise AssertionError(f"unexpected path {path}")

            def fake_run_priv(argv, timeout=60.0):
                return types.SimpleNamespace(returncode=0, stdout=started_line, stderr="")

            args = types.SimpleNamespace(
                width=1080, height=2340, dpi=420, idle_exit=600,
                force=False, json=True,
            )
            with patch.object(cli, "VS_STATE_FILE", str(state_path)), \
                 patch.object(cli, "priv_binary", return_value="/bin/priv"), \
                 patch.object(cli, "apk_path_via_priv", return_value="/data/app/dh.apk"), \
                 patch.object(cli, "run_priv", side_effect=fake_run_priv), \
                 patch.object(cli, "core_gone", side_effect=[False, True]), \
                 patch.object(cli, "core_request", return_value=({"ok": True}, "application/json")) as mock_core_req, \
                 patch.object(cli, "time") as mock_time:
                mock_time.time.return_value = 1700000000
                mock_time.monotonic.return_value = 0.0
                mock_time.sleep.return_value = None
                with self.assertRaises(cli.CliError) as ctx:
                    cli.cmd_vscreen_create(FakeClient(), args)
                self.assertEqual(ctx.exception.error, "vscreen_register_failed")
                mock_core_req.assert_called_once_with(19123, "vs-secret-token", "/destroy", "POST", {}, 3)
                self.assertFalse(state_path.exists())

        # Case 2: /vscreen/register times out -> /destroy fails -> falls back to priv kill
        with tempfile.TemporaryDirectory() as directory:
            state_path = Path(directory) / "vscreen-state.json"
            kill_calls = []

            def fake_run_priv(argv, timeout=60.0):
                if argv[0] == "/system/bin/kill":
                    kill_calls.append(argv)
                    return types.SimpleNamespace(returncode=0, stdout="", stderr="")
                return types.SimpleNamespace(returncode=0, stdout=started_line, stderr="")

            with patch.object(cli, "VS_STATE_FILE", str(state_path)), \
                 patch.object(cli, "priv_binary", return_value="/bin/priv"), \
                 patch.object(cli, "apk_path_via_priv", return_value="/data/app/dh.apk"), \
                 patch.object(cli, "run_priv", side_effect=fake_run_priv), \
                 patch.object(cli, "core_request", return_value=None), \
                 patch.object(cli, "pid_is_vscore", return_value=True), \
                 patch.object(cli, "core_gone", side_effect=[False, False, True]), \
                 patch.object(cli, "time") as mock_time, \
                 patch.object(cli, "Client") as mock_client:
                mock_time.time.return_value = 1700000000
                mock_time.monotonic.return_value = 0.0
                mock_time.sleep.return_value = None
                mock_client.return_value.base = "http://127.0.0.1:18765"

                def client_json(path, method="GET", payload=None):
                    if path == "/vscreen/status":
                        return {"ok": True, "active": False, "registered": False}
                    if path == "/vscreen/register":
                        raise TimeoutError("register timed out")
                    raise AssertionError(path)

                mock_client.return_value.json.side_effect = client_json
                out = io.StringIO()
                with contextlib.redirect_stdout(out):
                    rc = cli.main(["--url", "http://127.0.0.1:18765", "--token", "tok",
                                   "--json", "vscreen", "create"])
                self.assertEqual(rc, 1)
                self.assertEqual(json.loads(out.getvalue())["error"], "request_timeout")
                self.assertEqual(kill_calls, [["/system/bin/kill", "5678"]])
                self.assertFalse(state_path.exists())

    def test_pid_alive_distinguishes_esrch_from_priv_denied_and_runtime_error(self):
        with patch.object(cli, "run_priv", return_value=types.SimpleNamespace(returncode=0, stdout="", stderr="")):
            self.assertIs(cli.pid_alive(1234), True)

        with patch.object(cli, "run_priv", return_value=types.SimpleNamespace(
            returncode=1, stdout="", stderr="kill: 1234: No such process"
        )):
            self.assertIs(cli.pid_alive(1234), False)

        with patch.object(cli, "run_priv", return_value=types.SimpleNamespace(
            returncode=1, stdout="", stderr="ESRCH"
        )):
            self.assertIs(cli.pid_alive(1234), False)

        with patch.object(cli, "run_priv", return_value=types.SimpleNamespace(
            returncode=126, stdout="", stderr=""
        )):
            self.assertIsNone(cli.pid_alive(1234))

        with patch.object(cli, "run_priv", return_value=types.SimpleNamespace(
            returncode=1, stdout="没有允许执行特权命令", stderr=""
        )):
            self.assertIsNone(cli.pid_alive(1234))

        with patch.object(cli, "run_priv", side_effect=RuntimeError("priv_timeout")):
            self.assertIsNone(cli.pid_alive(1234))

        with patch.object(cli, "run_priv", return_value=types.SimpleNamespace(
            returncode=1, stdout="", stderr="Operation not permitted"
        )):
            self.assertIsNone(cli.pid_alive(1234))

    def test_core_gone_verifies_service_and_display_id_on_ping(self):
        state = {"port": 19100, "token": "t", "display_id": 7, "pid": 4444}

        with patch.object(cli, "core_request", return_value=({"ok": True, "service": "droidhand-vscreen", "display_id": 7}, "application/json")), \
             patch.object(cli, "core_process_gone") as fallback:
            self.assertFalse(cli.core_gone(state))
            fallback.assert_not_called()

        # Wrong service falls back to core_process_gone
        with patch.object(cli, "core_request", return_value=({"ok": True, "service": "something-else", "display_id": 7}, "application/json")), \
             patch.object(cli, "core_process_gone", return_value=True) as fallback:
            self.assertTrue(cli.core_gone(state))
            fallback.assert_called_once_with(4444)

        # Mismatched display_id falls back to core_process_gone
        with patch.object(cli, "core_request", return_value=({"ok": True, "service": "droidhand-vscreen", "display_id": 8}, "application/json")), \
             patch.object(cli, "core_process_gone", return_value=True) as fallback:
            self.assertTrue(cli.core_gone(state))
            fallback.assert_called_once_with(4444)

        # Unreachable /ping falls back to core_process_gone
        with patch.object(cli, "core_request", return_value=None), \
             patch.object(cli, "core_process_gone", return_value=False) as fallback:
            self.assertFalse(cli.core_gone(state))
            fallback.assert_called_once_with(4444)

    def test_uia_tree_randomized_tmp_path_and_cleanup_on_timeout(self):
        seen_paths = []

        def run_timeout_on_dump(argv, **kwargs):
            if argv[2:4] == ["uiautomator", "dump"]:
                seen_paths.append(argv[4])
                raise subprocess.TimeoutExpired(argv, 30)
            if argv[2:4] == ["rm", "-f"]:
                seen_paths.append(("rm", argv[4]))
                return types.SimpleNamespace(returncode=0, stdout=b"", stderr=b"")
            raise AssertionError(f"unexpected argv {argv}")

        with patch.object(cli.shutil, "which", return_value="/bin/priv"), \
             patch.object(cli.subprocess, "run", side_effect=run_timeout_on_dump):
            res1 = cli.uia_tree()
            res2 = cli.uia_tree()

        self.assertEqual(res1["error"], "uiautomator_timeout")
        self.assertEqual(res2["error"], "uiautomator_timeout")
        dump_p1, rm_p1, dump_p2, rm_p2 = seen_paths[0], seen_paths[1][1], seen_paths[2], seen_paths[3][1]
        self.assertRegex(dump_p1, rf"^/data/local/tmp/droidhand-uia-{os.getpid()}-[0-9a-f]{{12}}\.xml$")
        self.assertEqual(dump_p1, rm_p1)
        self.assertEqual(dump_p2, rm_p2)
        self.assertNotEqual(dump_p1, dump_p2)

        # Timeout during cat also runs rm -f in finally
        cat_rm_paths = []

        def run_timeout_on_cat(argv, **kwargs):
            if argv[2:4] == ["uiautomator", "dump"]:
                return types.SimpleNamespace(returncode=0, stdout="UI hierchary dumped", stderr="")
            if argv[2] == "cat":
                raise subprocess.TimeoutExpired(argv, 20)
            if argv[2:4] == ["rm", "-f"]:
                cat_rm_paths.append(argv[4])
                return types.SimpleNamespace(returncode=0, stdout=b"", stderr=b"")
            raise AssertionError(f"unexpected argv {argv}")

        with patch.object(cli.shutil, "which", return_value="/bin/priv"), \
             patch.object(cli.subprocess, "run", side_effect=run_timeout_on_cat):
            res3 = cli.uia_tree()
        self.assertEqual(res3["error"], "uiautomator_read_timeout")
        self.assertEqual(len(cat_rm_paths), 1)

    def test_uia_tree_refuses_protected_and_filters_host_even_with_raw_or_package(self):
        # Package filter in protected set or keepass2android prefix refuses immediately before priv
        for pkg in ("com.eg.android.AlipayGphone", "keepass2android.keepass2android"):
            with self.subTest(pkg=pkg):
                with patch.object(cli.subprocess, "run") as mock_run:
                    res = cli.uia_tree(package_filter=pkg, raw=True)
                self.assertFalse(res["ok"])
                self.assertEqual(res["error"], "protected_package_blocked")
                mock_run.assert_not_called()

        # XML containing a protected package is blocked even under raw=True
        protected_xml = (
            b"<hierarchy rotation='0'>"
            b"<node package='com.twofasapp' text='123456' bounds='[0,0][100,100]' clickable='true'/>"
            b"</hierarchy>"
        )

        def run_with_xml(xml_bytes):
            def _runner(argv, **kwargs):
                if argv[2:4] == ["uiautomator", "dump"]:
                    return types.SimpleNamespace(returncode=0, stdout="ok", stderr="")
                if argv[2] == "cat":
                    return types.SimpleNamespace(returncode=0, stdout=xml_bytes, stderr=b"")
                if argv[2:4] == ["rm", "-f"]:
                    return types.SimpleNamespace(returncode=0, stdout=b"", stderr=b"")
                raise AssertionError(argv)
            return _runner

        with patch.object(cli.shutil, "which", return_value="/bin/priv"), \
             patch.object(cli.subprocess, "run", side_effect=run_with_xml(protected_xml)):
            res_prot = cli.uia_tree(raw=True)
        self.assertFalse(res_prot["ok"])
        self.assertEqual(res_prot["error"], "protected_package_blocked")

        # Host packages (ha.chi.neo, ha.chi.codnexture, ha.chi.mia, cc.codroid, cc.fork.v4)
        # are excluded by default even with raw=True or --package
        host_and_app_xml = (
            b"<hierarchy rotation='0'>"
            b"<node package='ha.chi.neo' text='Neo Secret' bounds='[0,0][100,60]' clickable='true'/>"
            b"<node package='ha.chi.codnexture' text='Codnexture Secret' bounds='[0,60][100,120]' clickable='true'/>"
            b"<node package='ha.chi.mia' text='Host Secret' bounds='[0,120][100,180]' clickable='true'/>"
            b"<node package='cc.codroid' text='Codroid' bounds='[0,180][100,240]' clickable='true'/>"
            b"<node package='cc.fork.v4' text='Fork' bounds='[0,240][100,300]' clickable='true'/>"
            b"<node package='com.example.app' text='Visible Button' bounds='[0,300][200,400]' clickable='true'/>"
            b"</hierarchy>"
        )
        clean_env = dict(os.environ)
        clean_env.pop("DROIDHAND_ALLOW_COMPANION_HOSTS", None)
        with patch.dict(os.environ, clean_env, clear=True), \
             patch.object(cli.shutil, "which", return_value="/bin/priv"), \
             patch.object(cli.subprocess, "run", side_effect=run_with_xml(host_and_app_xml)):
            res_raw = cli.uia_tree(raw=True)
        self.assertTrue(res_raw["ok"])
        self.assertEqual([n["pkg"] for n in res_raw["nodes"]], ["com.example.app"])
        self.assertEqual(res_raw["packages"], ["com.example.app"])

        for blocked_host in ("ha.chi.neo", "ha.chi.codnexture", "ha.chi.mia"):
            with patch.dict(os.environ, clean_env, clear=True), \
                 patch.object(cli.shutil, "which", return_value="/bin/priv"), \
                 patch.object(cli.subprocess, "run", side_effect=run_with_xml(host_and_app_xml)):
                res_host_pkg = cli.uia_tree(package_filter=blocked_host, raw=True)
            self.assertFalse(res_host_pkg["ok"], f"{blocked_host} should be blocked by default")

        # Explicit opt-in allows companion hosts while non-companion hosts remain excluded
        with patch.dict(os.environ, {"DROIDHAND_ALLOW_COMPANION_HOSTS": "1"}), \
             patch.object(cli.shutil, "which", return_value="/bin/priv"), \
             patch.object(cli.subprocess, "run", side_effect=run_with_xml(host_and_app_xml)):
            res_opt_in = cli.uia_tree(raw=False)
        self.assertTrue(res_opt_in["ok"])
        self.assertEqual(
            [n["pkg"] for n in res_opt_in["nodes"]],
            ["ha.chi.neo", "ha.chi.codnexture", "com.example.app"],
        )

    def test_cmd_tree_fallback_uia_preserves_valid_primary_nodes_on_uia_failure(self):
        primary_tree = {
            "ok": True,
            "package": "com.example.app",
            "count": 2,
            "windowCount": 1,
            "took_ms": 10,
            "nodes": [
                {"id": 1, "window": 0, "text": "A", "center": [10, 20], "bounds": [0, 0, 20, 40]},
                {"id": 2, "window": 0, "text": "B", "center": [30, 40], "bounds": [20, 0, 40, 80]},
            ],
            "text": '[1] "A" 中心=(10,20)\n[2] "B" 中心=(30,40)\n',
        }
        with patch.object(cli, "Client") as mock_client, \
             patch.object(cli, "uia_tree", return_value={
                 "ok": False, "error": "priv_denied", "detail": "denied by user"
             }):
            mock_client.return_value.base = "http://127.0.0.1:18765"
            mock_client.return_value.json.return_value = primary_tree
            out = io.StringIO()
            with contextlib.redirect_stdout(out), contextlib.redirect_stderr(io.StringIO()):
                rc = cli.main(["--url", "http://127.0.0.1:18765", "--token", "tok",
                               "--json", "tree", "--fallback-uia"])
            self.assertEqual(rc, 0)
            payload = json.loads(out.getvalue())
            self.assertTrue(payload["ok"])
            self.assertEqual(payload["source"], "accessibility")
            self.assertEqual(payload["count"], 2)
            self.assertEqual(payload["uia_fallback_error"], "priv_denied")
            self.assertEqual(payload["uia_fallback_detail"], "denied by user")

        # However, if UIA reports protected_package_blocked, primary nodes must NOT be returned
        with patch.object(cli, "Client") as mock_client, \
             patch.object(cli, "uia_tree", return_value={
                 "ok": False, "error": "protected_package_blocked", "package": "com.icbc"
             }):
            mock_client.return_value.base = "http://127.0.0.1:18765"
            mock_client.return_value.json.return_value = primary_tree
            out2 = io.StringIO()
            with contextlib.redirect_stdout(out2), contextlib.redirect_stderr(io.StringIO()):
                rc2 = cli.main(["--url", "http://127.0.0.1:18765", "--token", "tok",
                                "--json", "tree", "--fallback-uia"])
            self.assertEqual(rc2, 1)
            payload2 = json.loads(out2.getvalue())
            self.assertFalse(payload2["ok"])
            self.assertEqual(payload2["error"], "protected_package_blocked")

    def test_blind_input_precheck_fails_early_on_display_zero_without_priv(self):
        called = []

        class RecordingClient:
            def json(self, path, method="GET", payload=None):
                called.append((path, method, payload))
                return {"ok": True}

        with patch.object(cli, "priv_binary", return_value=None):
            res = cli.blind_input(RecordingClient(), "secret text", 100, 200, display=0)
        self.assertFalse(res["ok"])
        self.assertEqual(res["error"], "priv_not_available")
        self.assertEqual(res["stage"], "precheck")
        self.assertEqual(called, [])

        # On virtual display > 0, blind_input can still paste via /screen/key
        with patch.object(cli, "priv_binary", return_value=None), \
             patch.object(cli, "time") as mock_time:
            mock_time.monotonic.side_effect = [1.0, 1.1]
            mock_time.sleep.return_value = None
            res_vs = cli.blind_input(RecordingClient(), "hello", 100, 200, display=5)
        self.assertTrue(res_vs["ok"])
        self.assertEqual(res_vs["method"], "blind_paste_core")
        self.assertEqual([c[0] for c in called],
                         ["/screen/tap", "/clipboard", "/screen/key", "/clipboard"])

    def test_core_process_gone_detects_pid_reuse(self):
        with patch.object(cli, "pid_alive", return_value=True), \
             patch.object(cli, "run_priv", return_value=types.SimpleNamespace(
                 returncode=0, stdout="/system/bin/sh\x00", stderr=""
             )):
            self.assertFalse(cli.pid_is_vscore(999))
            self.assertTrue(cli.core_process_gone(999))

        with patch.object(cli, "pid_alive", return_value=True), \
             patch.object(cli, "run_priv", return_value=types.SimpleNamespace(
                 returncode=0,
                 stdout="/system/bin/app_process\x00com.local.droidhand.VsCore\x00--server\x00",
                 stderr="",
             )):
            self.assertTrue(cli.pid_is_vscore(1000))
            self.assertFalse(cli.core_process_gone(1000))
