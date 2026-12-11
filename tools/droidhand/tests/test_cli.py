# SPDX-License-Identifier: Apache-2.0
import contextlib
import importlib.util
import io
import json
import os
from pathlib import Path
import socket
import subprocess
import sys
import tempfile
import threading
import unittest
from http.server import BaseHTTPRequestHandler, HTTPServer
from unittest.mock import patch
import urllib.error

SOURCE = Path(__file__).resolve().parents[1] / "droidhand.py"
SPEC = importlib.util.spec_from_file_location("droidhand", SOURCE)
cli = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(cli)


class CliTests(unittest.TestCase):
    def test_only_explicit_loopback_http_accepted(self):
        self.assertEqual(cli.Client("http://127.0.0.1:18765/", "").base,
                         "http://127.0.0.1:18765")
        for url in ("https://127.0.0.1:18765", "http://192.0.2.1:18765",
                    "http://localhost:18765", "http://127.0.0.1:0",
                    "http://127.0.0.1:99999", "http://127.0.0.1",
                    "http://u@127.0.0.1:18765", "http://127.0.0.1:18765/other",
                    "http://127.0.0.1:18765/?q=1", "http://127.0.0.1:18765#fragment"):
            with self.subTest(url=url), self.assertRaises(RuntimeError):
                cli.Client(url, "test-only")

    def test_health_without_token_and_protected_command_fails_locally(self):
        with patch.object(cli, "DEFAULT_TOKEN", ""), patch.object(cli, "Client") as client:
            client.return_value.json.return_value = {"ok": True, "screen": [100, 200]}
            with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
                self.assertEqual(cli.main(["health"]), 0)
                self.assertEqual(cli.main(["tap", "10", "20"]), 2)
            client.return_value.json.assert_called_once_with("/health")

    def test_coordinates_follow_each_display(self):
        class Fixture:
            base = "fixture"

            def screen_size(self):
                return (3001, 2001)

            def json(self, path):
                assert path == "/vscreen/status?display=12&brief=1"
                return {"ok": True, "display": {"width": 1001, "height": 1501}}

        with patch.object(cli, "_DISPLAY_SIZE_CACHE", {}):
            self.assertEqual(cli.resolve_norm(Fixture(), (0, 0, 1000, 1000)), (0, 0, 3000, 2000))
            self.assertEqual(cli.resolve_norm(Fixture(), (500, 500, 1000, 1000), 12),
                             (500, 750, 1000, 1500))

    def test_display_zero_takes_precedence_over_saved_virtual_screen(self):
        with patch.object(cli, "cmd_current", return_value=0) as current, \
             patch.object(cli, "resolve_display", return_value=12) as resolve:
            self.assertEqual(cli.main(["--token", "test-only", "current", "--vscreen", "--display", "0"]), 0)
            self.assertEqual(current.call_args.args[1].display, 0)
            resolve.assert_not_called()
            self.assertEqual(cli.main(["--token", "test-only", "current", "--vscreen"]), 0)
            self.assertEqual(current.call_args.args[1].display, 12)
            resolve.assert_called_once()

    def test_private_state_and_cleanup(self):
        with tempfile.TemporaryDirectory() as directory:
            state = Path(directory) / "tmp" / "vscreen-state.json"
            with patch.object(cli, "VS_STATE_FILE", str(state)):
                cli.save_vscreen_state({"display_id": 12, "token": "test-only"})
                self.assertEqual(state.stat().st_mode & 0o777, 0o600)
                self.assertEqual(cli.load_vscreen_state()["display_id"], 12)
                cli.clear_vscreen_state()
                self.assertIsNone(cli.load_vscreen_state())

    def test_loopback_replies_do_not_redirect_the_credential(self):
        seen = []

        class Server(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_GET(self):
                seen.append((self.path, self.headers.get("X-DroidHand-Token")))
                if self.path == "/redirect":
                    self.send_response(302)
                    self.send_header("Location", "/not-called")
                    self.end_headers()
                    return
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.end_headers()
                self.wfile.write(b'{"ok":true}')

        with HTTPServer(("127.0.0.1", 0), Server) as server:
            worker = threading.Thread(target=server.serve_forever, daemon=True)
            worker.start()
            try:
                with patch.dict(os.environ, {"http_proxy": "http://127.0.0.1:1"}):
                    client = cli.Client(f"http://127.0.0.1:{server.server_port}", "fixture-only")
                    self.assertTrue(client.json("/test")["ok"])
                    with self.assertRaises(urllib.error.HTTPError) as error:
                        client.json("/redirect")
                    error.exception.close()
                    self.assertEqual(error.exception.code, 302)
            finally:
                server.shutdown()
                worker.join()
        self.assertEqual(seen, [("/test", "fixture-only"), ("/redirect", "fixture-only")])


class CliExtendedTests(unittest.TestCase):
    @contextlib.contextmanager
    def _http_server(self, handler_cls):
        with HTTPServer(("127.0.0.1", 0), handler_cls) as server:
            worker = threading.Thread(target=server.serve_forever, daemon=True)
            worker.start()
            try:
                yield server
            finally:
                server.shutdown()
                worker.join()

    def test_json_error_handling_for_http_statuses(self):
        cases = [
            (401, b'{"ok":false,"error":"unauthorized"}', "unauthorized"),
            (403, b'{"ok":false,"error":"protected_package_blocked"}', "protected_package_blocked"),
            (408, b'{"ok":false,"error":"request_timeout"}', "request_timeout"),
            (503, b'{"ok":false,"error":"server_busy"}', "server_busy"),
            (503, b"Service Unavailable", "http_503"),
        ]

        for status_code, body, expected_error in cases:
            with self.subTest(status_code=status_code, body=body):
                class Handler(BaseHTTPRequestHandler):
                    def log_message(self, *args):
                        pass

                    def do_POST(self):
                        self.send_response(status_code)
                        if body.startswith(b"{"):
                            self.send_header("Content-Type", "application/json")
                        else:
                            self.send_header("Content-Type", "text/plain")
                        self.end_headers()
                        self.wfile.write(body)

                with self._http_server(Handler) as server:
                    out = io.StringIO()
                    err = io.StringIO()
                    with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
                        rc = cli.main([
                            "--url", f"http://127.0.0.1:{server.server_port}",
                            "--token", "fixture-token",
                            "--json",
                            "tap", "10", "20",
                        ])
                    self.assertEqual(rc, 1)
                    payload = json.loads(out.getvalue())
                    self.assertFalse(payload["ok"])
                    self.assertEqual(payload["error"], expected_error)
                    self.assertEqual(payload["http"], status_code)

    def test_json_error_handling_for_transport_and_runtime_exceptions(self):
        scenarios = [
            (TimeoutError("timed out"), "request_timeout", 1),
            (urllib.error.URLError(TimeoutError("read timed out")), "request_timeout", 1),
            (urllib.error.URLError(ConnectionRefusedError("refused")), "connection_failed", 2),
            (RuntimeError("boom token=secret123"), "runtime_error", 2),
            (cli.CliError("bad arg", error="invalid_arguments", code=2), "invalid_arguments", 2),
        ]
        for exc, expected_error, expected_rc in scenarios:
            with self.subTest(exc=type(exc).__name__, error=expected_error):
                with patch.object(cli, "Client") as mock_client, \
                     patch.object(cli, "discover_bridge_url", return_value=None):
                    mock_client.return_value.base = "http://127.0.0.1:18765"
                    mock_client.return_value.json.side_effect = exc
                    out = io.StringIO()
                    err = io.StringIO()
                    with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
                        rc = cli.main(["--url", "http://127.0.0.1:18765",
                                       "--token", "tok", "--json", "current"])
                    self.assertEqual(rc, expected_rc)
                    payload = json.loads(out.getvalue())
                    self.assertFalse(payload["ok"])
                    self.assertEqual(payload["error"], expected_error)
                    self.assertNotIn("secret123", out.getvalue())

    def test_selftest_json_on_unreachable_and_mixed_results(self):
        with patch.object(cli, "Client") as mock_client, \
             patch.object(cli, "discover_bridge_url", return_value=None):
            mock_client.return_value.base = "http://127.0.0.1:18765"
            mock_client.return_value.json.side_effect = urllib.error.URLError(ConnectionRefusedError("down"))
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                rc = cli.main(["--url", "http://127.0.0.1:18765", "--token", "tok", "--json", "selftest"])
            self.assertEqual(rc, 2)
            payload = json.loads(out.getvalue())
            self.assertFalse(payload["ok"])
            self.assertEqual(payload["error"], "bridge_unreachable")

        with patch.object(cli, "Client") as mock_client:
            mock_client.return_value.base = "http://127.0.0.1:18765"
            mock_client.return_value.json.side_effect = [
                {"ok": True, "service": "droidhand", "accessibility": True},
                {"ok": True, "count": 5},
                {"ok": False, "error": "no_active_window"},
                {"ok": True, "package": "com.example.app"},
            ]
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                rc = cli.main(["--url", "http://127.0.0.1:18765", "--token", "tok", "--json", "selftest"])
            self.assertEqual(rc, 0)
            payload = json.loads(out.getvalue())
            self.assertTrue(payload["ok"])
            self.assertEqual(payload["skipped"], 1)
            self.assertTrue(payload["checks"]["tree"]["skipped"])

    def test_cmd_wait_early_break_on_unauthorized_and_protected_package(self):
        for status_code, err_code in ((401, "unauthorized"), (403, "protected_package_blocked")):
            with self.subTest(err_code=err_code):
                calls = []

                class Handler(BaseHTTPRequestHandler):
                    def log_message(self, *args):
                        pass

                    def do_GET(self):
                        calls.append(self.path)
                        self.send_response(status_code)
                        self.send_header("Content-Type", "application/json")
                        self.end_headers()
                        self.wfile.write(json.dumps({"ok": False, "error": err_code}).encode("utf-8"))

                with self._http_server(Handler) as server:
                    out = io.StringIO()
                    with contextlib.redirect_stdout(out):
                        rc = cli.main([
                            "--url", f"http://127.0.0.1:{server.server_port}",
                            "--token", "tok",
                            "--json",
                            "wait", "--text", "Next", "--timeout", "5.0", "--interval", "0.05",
                        ])
                    self.assertEqual(rc, 1)
                    self.assertEqual(len(calls), 1)
                    payload = json.loads(out.getvalue())
                    self.assertFalse(payload["ok"])
                    self.assertEqual(payload["error"], "wait_timeout")
                    self.assertEqual(payload["attempts"], 1)
                    self.assertEqual(payload["last_error"], err_code)

    def test_cmd_vscreen_destroy_ok_and_exit_code_alignment(self):
        with tempfile.TemporaryDirectory() as directory:
            state_path = Path(directory) / "vscreen-state.json"
            with patch.object(cli, "VS_STATE_FILE", str(state_path)), \
                 patch.object(cli, "time") as mock_time:
                mock_time.sleep.return_value = None

                # Case 1: core refuses to die -> destroyed=False, ok=False, exit 1, state kept
                cli.save_vscreen_state({"display_id": 9, "port": 19001, "token": "t", "pid": 4321})
                with patch.object(cli, "core_request", return_value={"ok": False}), \
                     patch.object(cli, "core_gone", return_value=False), \
                     patch.object(cli, "pid_is_vscore", return_value=False), \
                     patch.object(cli, "Client") as mock_client:
                    mock_client.return_value.base = "http://127.0.0.1:18765"
                    mock_client.return_value.json.return_value = {"ok": False, "destroyed": False}
                    out = io.StringIO()
                    with contextlib.redirect_stdout(out):
                        rc = cli.main(["--url", "http://127.0.0.1:18765", "--token", "tok",
                                       "--json", "vscreen", "destroy"])
                    self.assertEqual(rc, 1)
                    payload = json.loads(out.getvalue())
                    self.assertFalse(payload["ok"])
                    self.assertFalse(payload["destroyed"])
                    self.assertTrue(state_path.exists())

                # Case 2: core dies cleanly -> destroyed=True, ok=True, exit 0, state cleared
                with patch.object(cli, "core_request", return_value={"ok": True}), \
                     patch.object(cli, "core_gone", return_value=True), \
                     patch.object(cli, "Client") as mock_client:
                    mock_client.return_value.base = "http://127.0.0.1:18765"
                    mock_client.return_value.json.return_value = {"ok": True, "destroyed": True, "display_id": 9}
                    out = io.StringIO()
                    with contextlib.redirect_stdout(out):
                        rc = cli.main(["--url", "http://127.0.0.1:18765", "--token", "tok",
                                       "--json", "vscreen", "destroy"])
                    self.assertEqual(rc, 0)
                    payload = json.loads(out.getvalue())
                    self.assertTrue(payload["ok"])
                    self.assertTrue(payload["destroyed"])
                    self.assertTrue(payload["state_cleared"])
                    self.assertFalse(state_path.exists())

    def test_redact_secrets_before_truncation_unclosed_quotes_headers_nested(self):
        # Unclosed JSON quote (as if truncated mid-token)
        raw_unclosed = '{"ok":true,"token":"abc123def456'
        self.assertEqual(cli.redact_secrets(raw_unclosed), '{"ok":true,"token":"***"')

        # Header formats and kv pairs
        raw_headers = 'X-DroidHand-Token: secretTok1; X-DroidHand-Vscreen=vsTok2, core_id="cid-99'
        redacted_headers = cli.redact_secrets(raw_headers)
        self.assertNotIn("secretTok1", redacted_headers)
        self.assertNotIn("vsTok2", redacted_headers)
        self.assertNotIn("cid-99", redacted_headers)
        self.assertIn("X-DroidHand-Token: ***", redacted_headers)
        self.assertIn("X-DroidHand-Vscreen=***", redacted_headers)

        # Nested dicts, lists, and tuples
        nested = {
            "token": "top-secret",
            "nested": [{"core_id": "core-secret", "x-droidhand-vscreen": "vs-secret"}],
            "pair": ("X-DroidHand-Token: hdr-secret", "safe-value"),
        }
        cleaned = cli.redact_secrets(nested)
        self.assertEqual(cleaned["token"], "***")
        self.assertEqual(cleaned["nested"][0]["core_id"], "***")
        self.assertEqual(cleaned["nested"][0]["x-droidhand-vscreen"], "***")
        self.assertEqual(cleaned["pair"][0], "X-DroidHand-Token: ***")
        self.assertEqual(cleaned["pair"][1], "safe-value")

        # Truncation in main() CliError happens AFTER redact_secrets
        long_msg = '{"token":"super-secret-token-value"} ' + ("x" * 500)
        with patch.object(cli, "Client") as mock_client:
            mock_client.return_value.base = "http://127.0.0.1:18765"
            mock_client.return_value.json.side_effect = cli.CliError(long_msg, error="err", code=2)
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                cli.main(["--url", "http://127.0.0.1:18765", "--token", "tok", "--json", "health"])
            self.assertNotIn("super-secret-token-value", out.getvalue())
            self.assertIn("***", out.getvalue())

    def test_config_0600_load_save_and_precedence(self):
        with tempfile.TemporaryDirectory() as directory:
            cfg_path = Path(directory) / "sub" / "config.json"
            saved = cli.save_config(
                {"url": "http://127.0.0.1:18770", "token": "cfg-token"},
                path=str(cfg_path),
            )
            self.assertEqual(saved, str(cfg_path))
            self.assertEqual(cfg_path.stat().st_mode & 0o777, 0o600)
            self.assertEqual(cli.load_config(str(cfg_path))["token"], "cfg-token")
            self.assertEqual(cli.load_config(str(Path(directory) / "missing.json")), {})

            # Verify startup precedence via fresh module execution:
            # 1) config file only -> uses config values
            code = (
                "import importlib.util, json; "
                f"s=importlib.util.spec_from_file_location('dh', {str(SOURCE)!r}); "
                "m=importlib.util.module_from_spec(s); s.loader.exec_module(m); "
                "print(json.dumps({'url': m.DEFAULT_URL, 'token': m.DEFAULT_TOKEN, 'exp': m._URL_EXPLICIT}))"
            )
            base_env = {k: v for k, v in os.environ.items()
                        if k not in ("DROIDHAND_URL", "DROIDHAND_TOKEN", "DROIDHAND_CONFIG")}
            env_cfg = dict(base_env, DROIDHAND_CONFIG=str(cfg_path))
            res_cfg = subprocess.run([sys.executable, "-B", "-c", code],
                                     env=env_cfg, capture_output=True, text=True, check=True)
            parsed_cfg = json.loads(res_cfg.stdout)
            self.assertEqual(parsed_cfg, {
                "url": "http://127.0.0.1:18770",
                "token": "cfg-token",
                "exp": True,
            })

            # 2) env overrides config
            env_override = dict(env_cfg,
                                DROIDHAND_URL="http://127.0.0.1:18771",
                                DROIDHAND_TOKEN="env-token")
            res_env = subprocess.run([sys.executable, "-B", "-c", code],
                                     env=env_override, capture_output=True, text=True, check=True)
            parsed_env = json.loads(res_env.stdout)
            self.assertEqual(parsed_env, {
                "url": "http://127.0.0.1:18771",
                "token": "env-token",
                "exp": True,
            })

            # 3) CLI --url/--token overrides DEFAULT_URL / DEFAULT_TOKEN
            with patch.object(cli, "DEFAULT_URL", "http://127.0.0.1:18771"), \
                 patch.object(cli, "DEFAULT_TOKEN", "env-token"), \
                 patch.object(cli, "Client") as mock_client:
                mock_client.return_value.base = "http://127.0.0.1:18772"
                mock_client.return_value.json.return_value = {"ok": True, "screen": [100, 200]}
                with contextlib.redirect_stdout(io.StringIO()):
                    rc = cli.main(["--url", "http://127.0.0.1:18772", "--token", "cli-token", "health"])
                self.assertEqual(rc, 0)
                mock_client.assert_called_once_with("http://127.0.0.1:18772", "cli-token", 30.0)

    def test_port_autodiscovery_picks_first_healthy_droidhand_service(self):
        class WrongServiceHandler(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_GET(self):
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.end_headers()
                self.wfile.write(b'{"ok":true,"service":"other-service"}')

        class HealthyHandler(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_GET(self):
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.end_headers()
                self.wfile.write(b'{"ok":true,"service":"droidhand","port":18768}')

        with self._http_server(WrongServiceHandler) as srv_wrong, \
             self._http_server(HealthyHandler) as srv_ok:
            with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
                s.bind(("127.0.0.1", 0))
                closed_port = s.getsockname()[1]

            found = cli.discover_bridge_url(
                ports=[closed_port, srv_wrong.server_port, srv_ok.server_port],
                timeout=0.5,
            )
            self.assertEqual(found, f"http://127.0.0.1:{srv_ok.server_port}")

            # Verify main() triggers autodiscovery when default 18765 fails with URLError
            with patch.object(cli, "DEFAULT_URL", "http://127.0.0.1:18765"), \
                 patch.object(cli, "_URL_EXPLICIT", False), \
                 patch.object(cli, "discover_bridge_url", return_value=f"http://127.0.0.1:{srv_ok.server_port}") as disc:
                orig_client = cli.Client

                def client_side_effect(url, token, timeout=30.0):
                    c = orig_client(url, token, timeout)
                    if url == "http://127.0.0.1:18765":
                        c.json = lambda *a, **kw: (_ for _ in ()).throw(
                            urllib.error.URLError(ConnectionRefusedError("refused"))
                        )
                    return c

                with patch.object(cli, "Client", side_effect=client_side_effect):
                    out = io.StringIO()
                    with contextlib.redirect_stdout(out):
                        rc = cli.main(["--json", "health"])
                    self.assertEqual(rc, 0)
                    disc.assert_called_once()
                    self.assertEqual(json.loads(out.getvalue())["port"], 18768)

    def test_cmd_shot_unique_filename_atomic_write_and_non_image_rejection(self):
        png_bytes = (
            b"\x89PNG\r\n\x1a\n"
            b"\x00\x00\x00\rIHDR\x00\x00\x00\x01\x00\x00\x00\x01\x08\x02\x00\x00\x00\x90wS\xde"
            b"\x00\x00\x00\x0cIDATx\x9cc\xf8\xcf\xc0\x00\x00\x03\x01\x01\x00\x18\xdd\x8d\xb0"
            b"\x00\x00\x00\x00IEND\xaeB`\x82"
        )
        with tempfile.TemporaryDirectory() as directory:
            with patch.object(cli, "VS_TMP_DIR", directory), \
                 patch.object(cli, "Client") as mock_client:
                mock_client.return_value.base = "http://127.0.0.1:18765"
                mock_client.return_value.raw.return_value = (png_bytes, "image/png")

                out1, out2 = io.StringIO(), io.StringIO()
                with contextlib.redirect_stdout(out1):
                    rc1 = cli.main(["--url", "http://127.0.0.1:18765", "--token", "tok",
                                    "--json", "shot", "--format", "png"])
                with contextlib.redirect_stdout(out2):
                    rc2 = cli.main(["--url", "http://127.0.0.1:18765", "--token", "tok",
                                    "--json", "shot", "--format", "png"])
                self.assertEqual(rc1, 0)
                self.assertEqual(rc2, 0)
                p1 = json.loads(out1.getvalue())
                p2 = json.loads(out2.getvalue())
                self.assertNotEqual(p1["file"], p2["file"])
                self.assertTrue(Path(p1["file"]).name.startswith("shot-"))
                self.assertTrue(p1["file"].endswith(".png"))
                self.assertEqual(Path(p1["file"]).read_bytes(), png_bytes)
                self.assertEqual((p1["width"], p1["height"]), (1, 1))
                self.assertEqual([f for f in Path(directory).iterdir() if f.name.startswith(".shot.")], [])

                # Non-image Content-Type rejection writes no file
                target = Path(directory) / "should_not_exist.jpg"
                mock_client.return_value.raw.return_value = (b"<html>oops</html>", "text/html")
                out3 = io.StringIO()
                with contextlib.redirect_stdout(out3):
                    rc3 = cli.main(["--url", "http://127.0.0.1:18765", "--token", "tok",
                                    "--json", "shot", str(target)])
                self.assertEqual(rc3, 1)
                payload3 = json.loads(out3.getvalue())
                self.assertFalse(payload3["ok"])
                self.assertEqual(payload3["error"], "invalid_content_type")
                self.assertFalse(target.exists())

    def test_cmd_tree_norm_and_actionable_filtering_and_formatting(self):
        tree_response = {
            "ok": True,
            "package": "com.example.app",
            "screen": [1001, 2001],
            "count": 3,
            "windowCount": 1,
            "took_ms": 12,
            "nodes": [
                {
                    "id": 1, "window": 0, "pkg": "com.example.app",
                    "text": "Header Label", "bounds": [0, 0, 1000, 200], "center": [500, 100],
                },
                {
                    "id": 2, "window": 0, "pkg": "com.example.app",
                    "text": "Submit", "bounds": [200, 1000, 800, 1200], "center": [500, 1100],
                    "clickable": True,
                },
                {
                    "id": 3, "window": 0, "pkg": "com.example.app",
                    "text": "Hold Me", "bounds": [100, 1400, 500, 1600], "center": [300, 1500],
                    "long_clickable": True, "selected": True,
                },
            ],
        }

        with patch.object(cli, "Client") as mock_client:
            mock_client.return_value.base = "http://127.0.0.1:18765"
            mock_client.return_value.json.return_value = tree_response

            # --norm --actionable --json
            out_json = io.StringIO()
            with contextlib.redirect_stdout(out_json), contextlib.redirect_stderr(io.StringIO()):
                rc = cli.main(["--url", "http://127.0.0.1:18765", "--token", "tok",
                               "--json", "tree", "--norm", "--actionable"])
            self.assertEqual(rc, 0)
            called_path = mock_client.return_value.json.call_args.args[0]
            self.assertNotIn("text_only=1", called_path)

            parsed = json.loads(out_json.getvalue())
            self.assertTrue(parsed["norm"])
            self.assertTrue(parsed["actionable_only"])
            self.assertEqual(parsed["count"], 2)
            self.assertEqual([n["id"] for n in parsed["nodes"]], [2, 3])
            self.assertEqual(parsed["nodes"][0]["norm_center"], [500, 550])
            self.assertEqual(parsed["nodes"][0]["norm_bounds"], [200, 500, 800, 600])
            self.assertIn("中心=(500,550)", parsed["text"])
            self.assertIn("可长按", parsed["text"])
            self.assertIn("已选中", parsed["text"])

            # Text mode with --norm --actionable also omits text_only=1 and formats lines
            mock_client.return_value.json.reset_mock()
            out_txt = io.StringIO()
            with contextlib.redirect_stdout(out_txt), contextlib.redirect_stderr(io.StringIO()):
                rc2 = cli.main(["--url", "http://127.0.0.1:18765", "--token", "tok",
                                "tree", "--norm", "--actionable"])
            self.assertEqual(rc2, 0)
            self.assertNotIn("text_only=1", mock_client.return_value.json.call_args.args[0])
            txt = out_txt.getvalue()
            self.assertNotIn("Header Label", txt)
            self.assertIn("Submit", txt)
            self.assertIn("中心=(500,550)", txt)

    def test_image_dimensions_malformed_jpeg_segment_zero_fast_exit(self):
        malformed = b"\xff\xd8\xff\xe0\x00\x00" + (b"\x00" * 32)
        self.assertIsNone(cli.image_dimensions(malformed))

        malformed_one = b"\xff\xd8\xff\xe0\x00\x01" + (b"\x00" * 32)
        self.assertIsNone(cli.image_dimensions(malformed_one))

        png_header = (
            b"\x89PNG\r\n\x1a\n"
            b"\x00\x00\x00\rIHDR\x00\x00\x00\x07\x00\x00\x00\x09\x08\x02\x00\x00\x00"
        )
        with patch.dict(sys.modules, {"PIL": None}):
            self.assertEqual(cli.image_dimensions(png_header), (7, 9))

    def test_vscreen_diagnosis_handles_doze_suspend(self):
        for state in ("off", "doze", "doze_suspend", "dim"):
            with self.subTest(state=state):
                class FakeClient:
                    def json(self, path):
                        return {
                            "ok": True,
                            "registered": True,
                            "active": True,
                            "core": {"display_state": state, "interactive": True},
                        }

                lines = cli.vscreen_diagnosis(FakeClient(), 5)
                self.assertTrue(lines)
                self.assertIn(f"display_state={state}", lines[0])
                self.assertIn("休眠/副屏冻结", lines[0])

    def test_scroll_find_json_error_and_client_default_timeout(self):
        self.assertEqual(cli.Client("http://127.0.0.1:18765", "tok").timeout, 30.0)
        with patch.object(cli, "Client") as mock_client:
            mock_client.return_value.base = "http://127.0.0.1:18765"
            mock_client.return_value.screen_size.side_effect = RuntimeError("health_failed")
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                rc = cli.main(["--url", "http://127.0.0.1:18765", "--token", "tok",
                               "--json", "scroll-find", "Target"])
            self.assertEqual(rc, 1)
            payload = json.loads(out.getvalue())
            self.assertFalse(payload["ok"])
            self.assertEqual(payload["error"], "display_size_unavailable")

    def test_norm_out_of_range_emits_json_error(self):
        with patch.object(cli, "Client") as mock_client:
            mock_client.return_value.base = "http://127.0.0.1:18765"
            mock_client.return_value.screen_size.return_value = (1080, 2340)
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                rc = cli.main(["--url", "http://127.0.0.1:18765", "--token", "tok",
                               "--json", "tap", "1001", "500", "--norm"])
            self.assertEqual(rc, 2)
            payload = json.loads(out.getvalue())
            self.assertFalse(payload["ok"])
            self.assertEqual(payload["error"], "invalid_arguments")
