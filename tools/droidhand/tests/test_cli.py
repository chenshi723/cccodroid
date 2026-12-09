# SPDX-License-Identifier: Apache-2.0
import contextlib
import importlib.util
import io
import os
from pathlib import Path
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
