# SPDX-License-Identifier: Apache-2.0
import contextlib
import importlib.util
import io
import json
import os
from pathlib import Path
import re
import socket
import tempfile
import threading
import types
import unittest
from http.server import BaseHTTPRequestHandler, HTTPServer
from unittest.mock import patch
import urllib.error

ROOT = Path(__file__).resolve().parents[1]
JAVA_DIR = ROOT / "app" / "src" / "main" / "java" / "com" / "local" / "droidhand"
RES_DIR = ROOT / "app" / "src" / "main" / "res"

SPEC = importlib.util.spec_from_file_location("droidhand", ROOT / "droidhand.py")
cli = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(cli)


class _KeepAliveHttpServer(HTTPServer):
    allow_reuse_address = True


class Wave1ProtocolTests(unittest.TestCase):
    @contextlib.contextmanager
    def _http_server(self, handler_cls):
        with _KeepAliveHttpServer(("127.0.0.1", 0), handler_cls) as server:
            worker = threading.Thread(target=server.serve_forever, daemon=True)
            worker.start()
            try:
                yield server
            finally:
                server.shutdown()
                worker.join()

    # ------------------------------------------------------------------
    # R1.1: Keep-Alive, TCP_NODELAY, stale-socket retry, 304 framing
    # ------------------------------------------------------------------

    def test_client_keepalive_reuses_socket_and_sets_tcp_nodelay(self):
        client_ports = []
        nodelay_seen = []

        class KeepAliveHandler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, *args):
                pass

            def do_GET(self):
                client_ports.append(self.client_address[1])
                if self.path == "/not-modified":
                    self.send_response(304)
                    self.send_header("ETag", '"seq-10"')
                    self.send_header("Connection", "keep-alive")
                    self.end_headers()
                    return
                body = json.dumps({"ok": True, "path": self.path}).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json; charset=utf-8")
                self.send_header("Content-Length", str(len(body)))
                self.send_header("Connection", "keep-alive")
                self.end_headers()
                self.wfile.write(body)

        with self._http_server(KeepAliveHandler) as srv:
            client = cli.Client(f"http://127.0.0.1:{srv.server_port}", "tok-r1")
            try:
                r1 = client.json("/health")
                nodelay_seen.append(
                    client._conn.sock.getsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY)
                )
                r2 = client.json("/screen/current")
                # 304 must not read body bytes and must keep connection reusable
                with self.assertRaises(urllib.error.HTTPError) as exc304:
                    client.raw("/not-modified", extra_headers={"If-None-Match": '"seq-10"'})
                exc304.exception.close()
                self.assertEqual(exc304.exception.code, 304)
                r3 = client.json("/apps")
            finally:
                client.close()

        self.assertTrue(r1["ok"] and r2["ok"] and r3["ok"])
        self.assertEqual(len(set(client_ports)), 1)
        self.assertEqual(len(client_ports), 4)
        self.assertTrue(all(v != 0 for v in nodelay_seen))

    def test_client_retries_once_on_stale_keepalive_eof_and_resets_on_error(self):
        srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        srv.bind(("127.0.0.1", 0))
        srv.listen(5)
        port = srv.getsockname()[1]
        accept_count = 0

        def server_loop():
            nonlocal accept_count
            while accept_count < 3:
                try:
                    conn, _ = srv.accept()
                except OSError:
                    break
                accept_count += 1
                with conn:
                    conn.settimeout(2.0)
                    # Connection 1: handle first request, then silently close on second read (idle EOF)
                    req1 = conn.recv(4096)
                    if not req1:
                        continue
                    if accept_count == 1:
                        body1 = b'{"ok":true,"conn":1}'
                        conn.sendall(
                            b"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
                            + f"Content-Length: {len(body1)}\r\nConnection: keep-alive\r\n\r\n".encode()
                            + body1
                        )
                        # Wait for client's second request on same socket, then close immediately (EOF)
                        conn.recv(4096)
                    elif accept_count == 2:
                        body2 = b'{"ok":true,"conn":2}'
                        conn.sendall(
                            b"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
                            + f"Content-Length: {len(body2)}\r\nConnection: keep-alive\r\n\r\n".encode()
                            + body2
                        )
                        req3 = conn.recv(4096)
                        if req3:
                            err_body = b'{"ok":false,"error":"bad_request"}'
                            conn.sendall(
                                b"HTTP/1.1 400 Bad Request\r\nContent-Type: application/json\r\n"
                                + f"Content-Length: {len(err_body)}\r\nConnection: close\r\n\r\n".encode()
                                + err_body
                            )
                    else:
                        body3 = b'{"ok":true,"conn":3}'
                        conn.sendall(
                            b"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
                            + f"Content-Length: {len(body3)}\r\nConnection: close\r\n\r\n".encode()
                            + body3
                        )

        t = threading.Thread(target=server_loop, daemon=True)
        t.start()
        try:
            client = cli.Client(f"http://127.0.0.1:{port}", "tok-stale")
            try:
                self.assertEqual(client.json("/first")["conn"], 1)
                # Second request hits stale EOF on conn 1, automatically retries on conn 2
                self.assertEqual(client.json("/second")["conn"], 2)
                # HTTP 400 closes pooled connection so next request opens conn 3
                err = client.json("/bad")
                self.assertFalse(err["ok"])
                self.assertEqual(err["http"], 400)
                self.assertIsNone(client._conn)
                self.assertEqual(client.json("/third")["conn"], 3)
            finally:
                client.close()
        finally:
            srv.close()
            t.join(timeout=2.0)

    def test_java_transport_keepalive_nodelay_merged_write_and_streaming_contracts(self):
        http_src = (JAVA_DIR / "HttpServer.java").read_text(encoding="utf-8")
        vs_src = (JAVA_DIR / "VsCore.java").read_text(encoding="utf-8")
        vsm_src = (JAVA_DIR / "VscreenManager.java").read_text(encoding="utf-8")

        for name, src in (("HttpServer", http_src), ("VsCore", vs_src)):
            self.assertIn("setTcpNoDelay(true)", src, name)
            self.assertIn("MERGED_WRITE_LIMIT = 512 * 1024", src, name)
            self.assertIn("KEEPALIVE_IDLE_MS = 2500L", src, name)
            self.assertIn("MAX_KEEPALIVE_REQUESTS = 100", src, name)
            self.assertIn("executor.getQueue().isEmpty()", src.replace("pool.getQueue()", "executor.getQueue()"), name)
            self.assertIn("getActiveCount() < 12", src, name)
            self.assertIn("Keep-Alive: timeout=2, max=100", src, name)
            self.assertIn("sendNotModified(", src, name)
            self.assertIn("System.arraycopy(body, 0, combined, head.length, body.length)", src, name)

        # VscreenManager Keep-Alive connection pool, stale-socket retry, and zero-copy streaming
        self.assertIn("POOL_LOCK", vsm_src)
        self.assertIn("setTcpNoDelay(true)", vsm_src)
        self.assertIn("streamRequest(", vsm_src)
        self.assertIn("streamExact(", vsm_src)
        self.assertIn("if (code == 304 || code == 204)", vsm_src)
        self.assertIn("if (reused[0] && attempt == 0)", vsm_src)

    # ------------------------------------------------------------------
    # R1.2: ScreenGrid vector digit fallback & server grid default
    # ------------------------------------------------------------------

    def test_shot_defaults_grid_to_server_canvas_unless_client_grid(self):
        seen_paths = []
        png_bytes = (
            b"\x89PNG\r\n\x1a\n"
            b"\x00\x00\x00\rIHDR\x00\x00\x00\x02\x00\x00\x00\x02\x08\x02\x00\x00\x00\xfd\xd4\x9as"
            b"\x00\x00\x00\x0eIDATx\x9cc`\x00\x00\x00\x02\x00\x01\xe2!\xbc3\x00\x00\x00\x00IEND\xaeB`\x82"
        )

        class FakeShotClient:
            base = "http://127.0.0.1:18765"

            def __init__(self):
                self.last_headers = {
                    "content-type": "image/jpeg",
                    "x-droidhand-width": "354",
                    "x-droidhand-height": "768",
                    "x-droidhand-screen-width": "1080",
                    "x-droidhand-screen-height": "2340",
                    "x-droidhand-dhash": "0123456789abcdef",
                    "x-frame-seq": "19",
                }

            def raw(self, path, extra_headers=None):
                seen_paths.append(path)
                return (b"\xff\xd8\xff\xe0" + b"\x00" * 16, "image/jpeg")

            def screen_size(self):
                return (1080, 2340)

        with tempfile.TemporaryDirectory() as directory:
            out_file = Path(directory) / "out.jpg"
            fake = FakeShotClient()
            with patch.object(cli, "Client", return_value=fake), \
                 patch.object(cli, "has_pillow", return_value=True), \
                 patch.object(cli, "apply_grid") as mock_apply_grid:
                buf = io.StringIO()
                with contextlib.redirect_stdout(buf):
                    rc = cli.main([
                        "--url", "http://127.0.0.1:18765", "--token", "tok",
                        "--json", "shot", str(out_file), "--grid",
                    ])
                self.assertEqual(rc, 0)
                mock_apply_grid.assert_not_called()
                self.assertIn("max=768", seen_paths[0])
                self.assertIn("quality=65", seen_paths[0])
                self.assertIn("grid=1", seen_paths[0])
                parsed = json.loads(buf.getvalue())
                self.assertEqual((parsed["width"], parsed["height"]), (354, 768))
                self.assertEqual(parsed["screen"], [1080, 2340])
                self.assertEqual(parsed["dhash"], "0123456789abcdef")
                self.assertEqual(parsed["frame_seq"], 19)

            # --client-grid uses local Pillow apply_grid and omits grid=1 from server URL
            seen_paths.clear()
            fake.last_headers["content-type"] = "image/png"
            fake.raw = lambda path, extra_headers=None: (seen_paths.append(path) or (png_bytes, "image/png"))
            with patch.object(cli, "Client", return_value=fake), \
                 patch.object(cli, "has_pillow", return_value=True), \
                 patch.object(cli, "apply_grid", return_value=png_bytes) as mock_apply_grid:
                buf2 = io.StringIO()
                with contextlib.redirect_stdout(buf2):
                    rc2 = cli.main([
                        "--url", "http://127.0.0.1:18765", "--token", "tok",
                        "--json", "shot", str(out_file), "--client-grid", "--format", "png",
                    ])
                self.assertEqual(rc2, 0)
                mock_apply_grid.assert_called_once()
                self.assertNotIn("grid=1", seen_paths[0])

        # Verify cmd_shot no longer calls os.fsync()
        cli_src = (ROOT / "droidhand.py").read_text(encoding="utf-8")
        shot_idx = cli_src.find("def cmd_shot(")
        shot_end = cli_src.find("\ndef ", shot_idx + 10)
        self.assertNotIn("fsync", cli_src[shot_idx:shot_end])

    def test_screen_grid_vector_digit_fallback_and_narrow_labels(self):
        sg_src = (JAVA_DIR / "ScreenGrid.java").read_text(encoding="utf-8")
        self.assertIn("DIGIT_SEGMENTS", sg_src)
        self.assertIn("drawVectorText(", sg_src)
        self.assertIn("measureVectorTextWidth(", sg_src)
        self.assertIn("skipOddX = width < 600", sg_src)
        self.assertIn("skipOddY = height < 600", sg_src)
        self.assertIn("textPaint.measureText(\"1000\") <= 0f", sg_src)

    # ------------------------------------------------------------------
    # R1.3: Virtual-display blind_input single-round convergence
    # ------------------------------------------------------------------

    def test_cmd_input_blind_converges_to_single_round_endpoint(self):
        calls = []

        class FakeClient:
            base = "http://127.0.0.1:18765"

            def json(self, path, method="GET", payload=None):
                calls.append((path, method, payload))
                return {"ok": True, "method": "blind_paste_core", "chars": 6, "display": 5}

        with patch.object(cli, "Client", return_value=FakeClient()):
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                rc = cli.main([
                    "--url", "http://127.0.0.1:18765", "--token", "tok", "--json",
                    "input", "你好世界!!", "--x", "500", "--y", "600",
                    "--norm", "--display", "5", "--blind", "--submit", "--restore-clipboard",
                ])
        self.assertEqual(rc, 0)
        self.assertEqual(len(calls), 1)
        path, method, payload = calls[0]
        self.assertEqual((path, method), ("/screen/blind_input", "POST"))
        self.assertEqual(payload["display"], 5)
        self.assertEqual((payload["x"], payload["y"]), (500, 600))
        self.assertTrue(payload["norm"])
        self.assertTrue(payload["submit"])
        self.assertTrue(payload["restore_clipboard"])
        self.assertTrue(payload["tap"])

        # Display 0 also tries /screen/blind_input first, falling back to blind_input() on priv_required
        calls_d0 = []

        class FakeD0Client:
            base = "http://127.0.0.1:18765"

            def json(self, path, method="GET", payload=None):
                calls_d0.append((path, method, payload))
                return {"ok": False, "error": "priv_required"}

        with patch.object(cli, "Client", return_value=FakeD0Client()), \
             patch.object(cli, "priv_binary", return_value=None):
            out0 = io.StringIO()
            with contextlib.redirect_stdout(out0):
                rc0 = cli.main([
                    "--url", "http://127.0.0.1:18765", "--token", "tok", "--json",
                    "input", "abc", "--x", "100", "--y", "200", "--blind",
                ])
        self.assertEqual(rc0, 1)
        self.assertEqual(calls_d0[0][0], "/screen/blind_input")
        self.assertEqual(json.loads(out0.getvalue())["error"], "priv_not_available")

    # ------------------------------------------------------------------
    # R1.4, R1.5, R1.6, R1.7, R1.8: Java engine & SnapshotCache contracts
    # ------------------------------------------------------------------

    def test_adaptive_screenshot_rate_limit_and_no_outer_run_on_main(self):
        svc_src = (JAVA_DIR / "DroidAccessibilityService.java").read_text(encoding="utf-8")
        self.assertIn("SCREENSHOT_MIN_INTERVAL_FAST_MS = 350L", svc_src)
        self.assertIn("SCREENSHOT_MIN_INTERVAL_SLOW_MS = 1050L", svc_src)
        self.assertIn("Build.VERSION.SDK_INT >= 31", svc_src)
        self.assertIn("if (errorCode == 3)", svc_src)
        self.assertIn("currentScreenshotIntervalMs = SCREENSHOT_MIN_INTERVAL_SLOW_MS", svc_src)
        self.assertIn("currentScreenshotIntervalMs = SCREENSHOT_MIN_INTERVAL_FAST_MS", svc_src)

        once_idx = svc_src.find("private Bitmap takeScreenshotOnce(")
        self.assertGreater(once_idx, 0)
        once_body = svc_src[once_idx:once_idx + 2500]
        self.assertNotIn("runOnMain(", once_body)
        self.assertIn("takeScreenshot(Display.DEFAULT_DISPLAY, screenshotExecutor", once_body)

    def test_window_collector_request_scope_get_root_compat_and_protected_cache(self):
        wc_src = (JAVA_DIR / "WindowCollector.java").read_text(encoding="utf-8")
        self.assertIn("ThreadLocal<RequestScope>", wc_src)
        self.assertIn("beginRequestScope()", wc_src)
        self.assertIn("endRequestScope()", wc_src)
        self.assertIn("invalidateRequestScope()", wc_src)
        self.assertIn("getRootCompat(", wc_src)
        self.assertIn("window.getRoot(0)", wc_src)
        self.assertIn("Build.VERSION.SDK_INT >= 33", wc_src)

        pp_src = (JAVA_DIR / "ProtectedPackages.java").read_text(encoding="utf-8")
        self.assertIn("cachedExtraProtected", pp_src)
        self.assertIn("cachedExtraBlocked", pp_src)
        self.assertIn("invalidateExtraCache()", pp_src)

        cfg_xml = (RES_DIR / "xml" / "accessibility_service_config.xml").read_text(encoding="utf-8")
        self.assertNotIn("flagIncludeNotImportantViews", cfg_xml)

        svc_src = (JAVA_DIR / "DroidAccessibilityService.java").read_text(encoding="utf-8")
        self.assertIn("importantRefCount", svc_src)
        self.assertIn("FLAG_INCLUDE_NOT_IMPORTANT_VIEWS", svc_src)

    def test_tree_walker_single_pass_post_order_fast_path_and_cmd_tree_flags(self):
        tw_src = (JAVA_DIR / "TreeWalker.java").read_text(encoding="utf-8")
        self.assertIn("TwoLevelSummary", tw_src)
        self.assertIn("boolean needAgg = report && !password && !hasText && actionable && !scrollable;", tw_src)
        self.assertIn("findAccessibilityNodeInfosByText(query)", tw_src)
        self.assertIn("pxToNorm(", tw_src)
        self.assertIn("filterActionable(", tw_src)

        # CLI cmd_tree passes server-native compact/brief/important/diff_from/norm/actionable
        seen = []

        class FakeTreeClient:
            base = "http://127.0.0.1:18765"

            def json(self, path, method="GET", payload=None):
                seen.append(path)
                return {
                    "ok": True,
                    "rev": 7,
                    "package": "com.example.demo",
                    "count": 1,
                    "windowCount": 1,
                    "took_ms": 5,
                    "compact_text": '@e1 btn "确定" (500,800)\n',
                    "nodes": [
                        {
                            "id": 1, "ref": "@e1", "sig": "deadbeef",
                            "text": "确定", "center": [540, 1872], "bounds": [400, 1800, 680, 1944],
                            "norm_center": [500, 800], "norm_bounds": [370, 769, 630, 831],
                            "clickable": True,
                        }
                    ],
                }

        with patch.object(cli, "Client", return_value=FakeTreeClient()):
            out = io.StringIO()
            with contextlib.redirect_stdout(out), contextlib.redirect_stderr(io.StringIO()):
                rc = cli.main([
                    "--url", "http://127.0.0.1:18765", "--token", "tok",
                    "tree", "--compact", "--norm", "--actionable", "--brief", "--important", "--diff-from", "6",
                ])
        self.assertEqual(rc, 0)
        q = seen[0]
        for expected_param in ("norm=1", "actionable=1", "brief=1", "compact=1", "important=1", "diff_from=6"):
            self.assertIn(expected_param, q)
        self.assertNotIn("text_only=1", q)
        self.assertIn('@e1 btn "确定" (500,800)', out.getvalue())
        self.assertIn("rev=7", out.getvalue())

    def test_snapshot_cache_and_arm_settle_disarm_and_observe_contracts(self):
        sc_src = (JAVA_DIR / "SnapshotCache.java").read_text(encoding="utf-8")
        self.assertIn("DISPLAYS", sc_src)
        self.assertIn("clear(displayId)", sc_src)
        self.assertIn("ProtectedPackages.isBlockedOrProtected", sc_src)
        self.assertIn("stale_element_ref", sc_src)
        self.assertIn("no_cached_snapshot", sc_src)
        self.assertIn("computeSig(", sc_src)
        self.assertIn("computeDiff(", sc_src)
        self.assertIn("if (cur.password || cur.scrollable)", sc_src)
        # Descriptor-only storage: no AccessibilityNodeInfo field/import retained across requests
        sc_code = re.sub(r"/\*.*?\*/|//[^\n]*", "", sc_src, flags=re.DOTALL)
        self.assertNotIn("AccessibilityNodeInfo", sc_code)

        svc_src = (JAVA_DIR / "DroidAccessibilityService.java").read_text(encoding="utf-8")
        self.assertIn("EVENT_NOTIFICATION_TIMEOUT_MS = 50", svc_src)
        self.assertIn("armEvents()", svc_src)
        self.assertIn("disarmEvents()", svc_src)
        self.assertIn("waitForSettle(", svc_src)
        self.assertIn("waitForFocus(", svc_src)
        self.assertIn("buildObservePayload(", svc_src)
        self.assertIn("snap.actionableCount < 3", svc_src)
        self.assertIn("snap.unlabelledActionableCount * 2 > snap.actionableCount", svc_src)
        self.assertIn('blocked.put("mode", "blocked")', svc_src)

        vs_src = (JAVA_DIR / "VsCore.java").read_text(encoding="utf-8")
        self.assertIn('case "/wait_settle":', vs_src)
        self.assertIn("after_seq", vs_src)

    def test_write_action_ref_rev_sig_observe_and_409_stale_handling(self):
        class StaleHandler(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_POST(self):
                length = int(self.headers.get("Content-Length") or 0)
                body = json.loads(self.rfile.read(length).decode("utf-8"))
                self.send_response(409)
                self.send_header("Content-Type", "application/json")
                resp = {
                    "ok": False,
                    "error": "stale_element_ref",
                    "ref": body.get("ref"),
                    "expected_sig": body.get("sig"),
                    "actual_sig": "99887766",
                    "observation": {"mode": "full", "rev": 15, "compact_text": '@e1 btn "刷新" (500,500)\n'},
                }
                raw = json.dumps(resp).encode("utf-8")
                self.send_header("Content-Length", str(len(raw)))
                self.end_headers()
                self.wfile.write(raw)

        with self._http_server(StaleHandler) as srv:
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                rc = cli.main([
                    "--url", f"http://127.0.0.1:{srv.server_port}", "--token", "tok", "--json",
                    "tap", "--ref", "@e5", "--rev", "12", "--sig", "11223344", "--observe", "auto",
                ])
        self.assertEqual(rc, 1)
        parsed = json.loads(out.getvalue())
        self.assertEqual(parsed["error"], "stale_element_ref")
        self.assertEqual(parsed["http"], 409)
        self.assertEqual(parsed["observation"]["rev"], 15)

    # ------------------------------------------------------------------
    # R1.9: --vscreen optimistic state read & single auto-refresh retry
    # ------------------------------------------------------------------

    def test_vscreen_optimistic_state_skips_preflight_and_retries_once_on_stale(self):
        with tempfile.TemporaryDirectory() as directory:
            state_file = Path(directory) / "vscreen-state.json"
            with patch.object(cli, "VS_STATE_FILE", str(state_file)):
                cli.save_vscreen_state({
                    "display_id": 7, "port": 19100, "token": "t", "width": 1080, "height": 2340,
                })

                # Case 1: optimistic hit -> zero /vscreen/status calls
                calls = []

                class FastClient:
                    base = "http://127.0.0.1:18765"

                    def json(self, path, method="GET", payload=None):
                        calls.append((path, method, payload))
                        return {"ok": True, "package": "com.example.fast", "display": 7}

                with patch.object(cli, "Client", return_value=FastClient()):
                    out = io.StringIO()
                    with contextlib.redirect_stdout(out):
                        rc = cli.main([
                            "--url", "http://127.0.0.1:18765", "--token", "tok",
                            "--json", "current", "--vscreen",
                        ])
                self.assertEqual(rc, 0)
                self.assertEqual([c[0] for c in calls], ["/screen/current?display=7"])

                # Case 2: stale display_mismatch -> refreshes /vscreen/status?brief=1 and retries on display 9
                calls2 = []

                class StaleThenFreshClient:
                    base = "http://127.0.0.1:18765"

                    def json(self, path, method="GET", payload=None):
                        calls2.append((path, method, payload))
                        if path == "/screen/current?display=7":
                            return {"ok": False, "error": "display_mismatch"}
                        if path == "/vscreen/status?brief=1":
                            return {
                                "ok": True, "active": True, "display_id": 9,
                                "width": 720, "height": 1560, "density": 280, "port": 19101, "pid": 77,
                            }
                        if path == "/screen/current?display=9":
                            return {"ok": True, "package": "com.example.recovered", "display": 9}
                        raise AssertionError(path)

                with patch.object(cli, "Client", return_value=StaleThenFreshClient()):
                    out2 = io.StringIO()
                    with contextlib.redirect_stdout(out2):
                        rc2 = cli.main([
                            "--url", "http://127.0.0.1:18765", "--token", "tok",
                            "--json", "current", "--vscreen",
                        ])
                self.assertEqual(rc2, 0)
                self.assertEqual([c[0] for c in calls2], [
                    "/screen/current?display=7",
                    "/vscreen/status?brief=1",
                    "/screen/current?display=9",
                ])
                self.assertEqual(cli.load_vscreen_state()["display_id"], 9)

    # ------------------------------------------------------------------
    # Gate 2 regressions: P1-LOGIC-7, P1-PROTO-6, P0-SEC-1, Tier3, clipSeq
    # ------------------------------------------------------------------

    def test_gate2_p1_logic_7_snapshot_cache_diff_and_ring_preservation(self):
        sc_src = (JAVA_DIR / "SnapshotCache.java").read_text(encoding="utf-8")
        self.assertIn("static boolean hasSnapshotRev(int displayId, long rev, String currentPkg)", sc_src)
        self.assertIn("static JSONArray computeDiffJson(int displayId, long diffFromRev, String currentPkg", sc_src)
        self.assertIn("static String computeDiffText(int displayId, long diffFromRev, String currentPkg", sc_src)
        self.assertIn("state.history.get(rev)", sc_src)
        self.assertIn("state.history.put(rev, snapshot)", sc_src)

        # Unchanged screen in update() must NOT increment revCounter or overwrite history ring entries
        upd_idx = sc_src.find("static SnapshotResult update(")
        self.assertGreater(upd_idx, 0)
        upd_body = sc_src[upd_idx:]
        unchanged_idx = upd_body.find("if (unchanged)")
        next_stmt_idx = upd_body.find("List<DiffEntry> diff =", unchanged_idx)
        self.assertTrue(0 < unchanged_idx < next_stmt_idx)
        unchanged_block = upd_body[unchanged_idx:next_stmt_idx]
        self.assertIn("return new SnapshotResult(prev, \"diff\", false", unchanged_block)
        self.assertNotIn("++state.revCounter", unchanged_block)
        self.assertNotIn("state.history.put", unchanged_block)

        svc_src = (JAVA_DIR / "DroidAccessibilityService.java").read_text(encoding="utf-8")
        dump_idx = svc_src.find("private JSONObject dumpTreeInWorker(")
        self.assertGreater(dump_idx, 0)
        dump_end = svc_src.find("public JSONObject find(", dump_idx)
        dump_body = svc_src[dump_idx:dump_end]
        self.assertIn("SnapshotCache.hasSnapshotRev(display, diffFromRev, topPackage)", dump_body)
        self.assertIn("SnapshotCache.computeDiffJson(display, diffFromRev, topPackage, norm)", dump_body)
        self.assertIn("SnapshotCache.computeDiffText(display, diffFromRev, topPackage, norm)", dump_body)
        self.assertIn('result.put("diff", diffArr)', dump_body)

    def test_gate2_p1_proto_6_stream_committed_retry_and_midstream_close(self):
        vsm_src = (JAVA_DIR / "VscreenManager.java").read_text(encoding="utf-8")
        sr_idx = vsm_src.find("static CoreResponse streamRequest(Context context, int displayId")
        self.assertGreater(sr_idx, 0)
        self.assertIn("requestDirectInternal(", vsm_src[sr_idx:sr_idx + 800])

        rdi_idx = vsm_src.find("private static CoreResponse requestDirectInternal(")
        self.assertGreater(rdi_idx, 0)
        rdi_end = vsm_src.find("private static int parseStatusCode(", rdi_idx)
        rdi_body = vsm_src[rdi_idx:rdi_end]
        self.assertIn("boolean streamCommitted = false;", rdi_body)
        self.assertIn("streamCommitted = true;", rdi_body)
        self.assertIn("if (reused[0] && attempt == 0 && !streamCommitted)", rdi_body)
        self.assertIn("if (streamCommitted) {\n                    throw ioe;", rdi_body)
        self.assertIn('throw new IOException("stream_failed", t);', rdi_body)

        http_src = (JAVA_DIR / "HttpServer.java").read_text(encoding="utf-8")
        ssv_idx = http_src.find("private boolean screenShotVirtual(")
        self.assertGreater(ssv_idx, 0)
        ssv_end = http_src.find("private static boolean forwardCoreJsonResponse(", ssv_idx)
        self.assertGreater(ssv_end, ssv_idx)
        ssv_body = http_src[ssv_idx:ssv_end]
        self.assertIn("streamHandled[0] = true;", ssv_body)
        self.assertIn("responseStarted[0] = true;", ssv_body)
        self.assertIn("if (streamHandled[0] || (responseStarted != null && responseStarted[0])) {\n                return false;", ssv_body)
        self.assertIn("if (streamHandled[0]) {\n            return response != null && streamKeepAlive[0];", ssv_body)

    def test_gate2_p0_sec_1_password_safety_tier3_guard_and_clip_seq(self):
        svc_src = (JAVA_DIR / "DroidAccessibilityService.java").read_text(encoding="utf-8")

        # P0-SEC-1: checkPasswordSafety must always collect with empty packageFilter ""
        cps_idx = svc_src.find("public JSONObject checkPasswordSafety(")
        self.assertGreater(cps_idx, 0)
        cps_body = svc_src[cps_idx:cps_idx + 1200]
        self.assertIn('WindowCollector.collect(this, targetDisplay, rawMode, "")', cps_body)

        # Tier 3 in inputText allocates a fresh TraversalGuard (does not reuse exhausted Tier 1 guard)
        it_idx = svc_src.find("public JSONObject inputText(")
        self.assertGreater(it_idx, 0)
        it_end = svc_src.find("private JSONObject tryImeInputOrdered(", it_idx)
        it_body = svc_src[it_idx:it_end]
        t3_idx = it_body.find("// Tier 3:")
        self.assertGreater(t3_idx, 0)
        t3_body = it_body[t3_idx:]
        self.assertIn("final TraversalGuard tier3Guard = TraversalGuard.withTimeout(", t3_body)
        self.assertIn("}, tier3Guard,", t3_body)

        # blindInput delayed clipboard restore checks VSCREEN_CLIPBOARD_SEQ against clipSeq
        bi_idx = svc_src.find("public JSONObject blindInput(")
        self.assertGreater(bi_idx, 0)
        bi_body = svc_src[bi_idx:bi_idx + 4500]
        self.assertIn("final long clipSeq = VSCREEN_CLIPBOARD_SEQ.incrementAndGet();", bi_body)
        self.assertIn("if (VSCREEN_CLIPBOARD_SEQ.get() != clipSeq) {\n                return;\n            }", bi_body)


if __name__ == "__main__":
    unittest.main()
