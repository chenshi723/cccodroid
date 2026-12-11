# SPDX-License-Identifier: Apache-2.0
import contextlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import io
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import threading
import unittest

ROOT = Path(__file__).resolve().parents[1]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))
JAVA_DIR = ROOT / "app" / "src" / "main" / "java" / "com" / "local" / "droidhand"
MCP_SCRIPT = ROOT / "droidhand-mcp.mjs"


class LiveBugfixesTests(unittest.TestCase):
    @contextlib.contextmanager
    def _http_server(self, handler_cls):
        server = ThreadingHTTPServer(("127.0.0.1", 0), handler_cls)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            yield server
        finally:
            server.shutdown()
            server.server_close()
            thread.join(timeout=2)

    # ------------------------------------------------------------------
    # Bug #1: Invisible IME post-input settle & observation timing
    # ------------------------------------------------------------------

    def test_bug1_ime_post_commit_settle_contracts_and_ordering(self):
        vs_mgr = (JAVA_DIR / "VscreenManager.java").read_text(encoding="utf-8")
        self.assertIn("static long currentFrameSeq(Context context, int displayId)", vs_mgr)
        self.assertIn('"/status?display_id=" + displayId', vs_mgr)
        self.assertIn('body.optLong("frame_seq", 0L)', vs_mgr)

        a11y = (JAVA_DIR / "DroidAccessibilityService.java").read_text(encoding="utf-8")
        idx = a11y.find("private JSONObject tryImeInputOrdered(")
        self.assertGreater(idx, 0)
        next_fn = a11y.find("private boolean tryEnterKeyFallback(", idx)
        self.assertGreater(next_fn, idx)
        ordered = a11y[idx:next_fn]

        pos_acquire = ordered.find("acquireLease(")
        pos_focus = ordered.find("waitForFocus(")
        pos_preseq = ordered.find("VscreenManager.currentFrameSeq(this, display)")
        pos_commit = ordered.find("ime.commitText(")
        pos_wait = ordered.find("waitAfterImeCommit(")
        pos_flag = ordered.find('"post_commit_settled"')
        self.assertTrue(
            0 < pos_acquire < pos_focus < pos_preseq < pos_commit < pos_wait < pos_flag,
            f"Unexpected ordering: acquire={pos_acquire}, focus={pos_focus}, "
            f"preseq={pos_preseq}, commit={pos_commit}, wait={pos_wait}, flag={pos_flag}",
        )

        # waitAfterImeCommit must pass preFrameSeq as afterSeq to waitForSettle on virtual displays
        w_idx = a11y.find("private boolean waitAfterImeCommit(")
        self.assertGreater(w_idx, 0)
        w_body = a11y[w_idx:w_idx + 1800]
        self.assertIn("long quietMs = 220L;", w_body)
        self.assertIn("long budget = submit ? 1500L : 1100L;", w_body)
        self.assertIn("waitForSettle(targetDisplay, quietMs, budget, preFrameSeq)", w_body)

        # HttpServer passes post_commit_settled into attachObserve for both input & blind_input
        http = (JAVA_DIR / "HttpServer.java").read_text(encoding="utf-8")
        for method_sig in (
            "private JSONObject screenInput(Uri uri, JSONObject body)",
            "private JSONObject screenBlindInput(Uri uri, JSONObject body)",
        ):
            m_idx = http.find(method_sig)
            self.assertGreater(m_idx, 0, method_sig)
            next_m = http.find("\n    private ", m_idx + len(method_sig))
            m_body = http[m_idx:next_m if next_m > m_idx else m_idx + 6000]
            self.assertIn('boolean imeSettled = result.optBoolean("post_commit_settled", false);', m_body)
            self.assertIn("attachObserve(service, display, observeMode, norm, result,\n                false, preRev, prePkg, imeSettled);", m_body)

    # ------------------------------------------------------------------
    # Bug #2: MCP dh_manage(op="vscreen_create") delegation, reuse, kill switch & redaction
    # ------------------------------------------------------------------

    def test_bug2_mcp_vscreen_create_delegation_reuse_kill_switch_and_redaction(self):
        if shutil.which("node") is None:
            self.skipTest("node not available")

        state = {
            "mode": "privileged_required",
            "kill_switch": False,
            "bridge_calls": [],
        }

        class MockBridgeHandler(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def _send(self, code, obj):
                raw = json.dumps(obj).encode("utf-8")
                self.send_response(code)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(raw)))
                self.end_headers()
                self.wfile.write(raw)

            def do_GET(self):
                state["bridge_calls"].append(("GET", self.path))
                if self.path == "/kill_switch":
                    self._send(200, {"ok": True, "active": state["kill_switch"]})
                    return
                self._send(404, {"ok": False, "error": "not_found"})

            def do_POST(self):
                length = int(self.headers.get("Content-Length") or 0)
                if length:
                    self.rfile.read(length)
                state["bridge_calls"].append(("POST", self.path))
                if self.path == "/vscreen/create":
                    if state["kill_switch"]:
                        self._send(423, {"ok": False, "error": "kill_switch_active"})
                        return
                    if state["mode"] == "reused":
                        self._send(200, {"ok": True, "reused": True, "display_id": 11, "width": 720, "height": 1560})
                        return
                    self._send(400, {"ok": False, "error": "privileged_create_required"})
                    return
                self._send(404, {"ok": False, "error": "not_found"})

        secret_token = "mcp-vscreen-secret-token-xyz987"

        with tempfile.TemporaryDirectory() as directory, self._http_server(MockBridgeHandler) as srv:
            dir_path = Path(directory)
            cfg_path = dir_path / "config.json"
            mem_path = dir_path / "app_memory.json"
            cli_log = dir_path / "cli_invocations.jsonl"
            mock_cli = dir_path / "mock_droidhand.py"

            cfg_path.write_text(json.dumps({
                "url": f"http://127.0.0.1:{srv.server_port}",
                "token": secret_token,
            }), encoding="utf-8")

            mock_cli.write_text(
                f"""import json, os, sys
entry = {{
    "argv": sys.argv[1:],
    "url": os.environ.get("DROIDHAND_URL", ""),
    "token": os.environ.get("DROIDHAND_TOKEN", ""),
}}
with open({str(cli_log)!r}, "a", encoding="utf-8") as f:
    f.write(json.dumps(entry) + "\\n")
if "--width" in sys.argv and "999" in sys.argv:
    sys.stderr.write("failed with secret " + os.environ.get("DROIDHAND_TOKEN", "") + "\\n")
    sys.exit(2)
print(json.dumps({{
    "ok": True,
    "created": True,
    "display_id": 15,
    "forced": "--force" in sys.argv,
    "token": "should-never-leak-to-agent",
}}))
""",
                encoding="utf-8",
            )

            env = dict(
                os.environ,
                DROIDHAND_CONFIG=str(cfg_path),
                DROIDHAND_APP_MEMORY=str(mem_path),
                DROIDHAND_CLI=str(mock_cli),
            )
            env.pop("DROIDHAND_URL", None)
            env.pop("DROIDHAND_TOKEN", None)

            def call_mcp(requests):
                stdin_data = "\n".join(json.dumps(r) for r in requests) + "\n"
                proc = subprocess.run(
                    ["node", str(MCP_SCRIPT)],
                    input=stdin_data,
                    env=env,
                    capture_output=True,
                    text=True,
                    timeout=15,
                    check=False,
                )
                self.assertEqual(proc.returncode, 0, proc.stderr)
                return {
                    obj["id"]: obj
                    for obj in (json.loads(line) for line in proc.stdout.splitlines() if line.strip())
                    if "id" in obj
                }

            # Case A: privileged_create_required -> delegates to python3 CLI with token in env only
            state["mode"] = "privileged_required"
            state["kill_switch"] = False
            res_a = call_mcp([
                {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": "2024-11-05"}},
                {"jsonrpc": "2.0", "id": 2, "method": "tools/call", "params": {
                    "name": "dh_manage",
                    "arguments": {
                        "op": "vscreen_create",
                        "preset": "fast",
                        "independent_power": True,
                        "width": 720,
                        "height": 1560,
                        "dpi": 280,
                        "max_slots": 2,
                        "idle_exit": 600,
                    },
                }},
            ])
            r2 = res_a[2]["result"]
            self.assertFalse(r2["isError"], r2)
            payload_a = json.loads(r2["content"][0]["text"])
            self.assertTrue(payload_a["ok"])
            self.assertTrue(payload_a["created"])
            self.assertEqual(payload_a["display_id"], 15)
            self.assertNotIn("token", payload_a)

            invocations = [json.loads(l) for l in cli_log.read_text(encoding="utf-8").splitlines() if l.strip()]
            self.assertEqual(len(invocations), 1)
            inv = invocations[0]
            self.assertEqual(inv["token"], secret_token)
            self.assertEqual(inv["url"], f"http://127.0.0.1:{srv.server_port}")
            self.assertNotIn(secret_token, " ".join(inv["argv"]))
            self.assertNotIn("--token", inv["argv"])
            self.assertEqual(
                inv["argv"],
                [
                    "--json", "vscreen", "create",
                    "--preset", "fast",
                    "--independent-power",
                    "--width", "720",
                    "--height", "1560",
                    "--dpi", "280",
                    "--max-slots", "2",
                    "--idle-exit", "600",
                ],
            )

            # Case B: fast reuse -> does NOT spawn CLI
            state["mode"] = "reused"
            state["kill_switch"] = False
            res_b = call_mcp([
                {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": "2024-11-05"}},
                {"jsonrpc": "2.0", "id": 2, "method": "tools/call", "params": {
                    "name": "dh_manage",
                    "arguments": {"op": "vscreen_create", "preset": "fast"},
                }},
            ])
            rb = res_b[2]["result"]
            self.assertFalse(rb["isError"], rb)
            payload_b = json.loads(rb["content"][0]["text"])
            self.assertTrue(payload_b["reused"])
            self.assertEqual(payload_b["display_id"], 11)
            invocations_after_b = [l for l in cli_log.read_text(encoding="utf-8").splitlines() if l.strip()]
            self.assertEqual(len(invocations_after_b), 1)

            # Case C: kill_switch_active -> blocked on both normal and force:true without spawning CLI
            state["mode"] = "privileged_required"
            state["kill_switch"] = True
            res_c = call_mcp([
                {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": "2024-11-05"}},
                {"jsonrpc": "2.0", "id": 2, "method": "tools/call", "params": {
                    "name": "dh_manage",
                    "arguments": {"op": "vscreen_create"},
                }},
                {"jsonrpc": "2.0", "id": 3, "method": "tools/call", "params": {
                    "name": "dh_manage",
                    "arguments": {"op": "vscreen_create", "force": True},
                }},
            ])
            self.assertTrue(res_c[2]["result"]["isError"])
            self.assertIn("kill_switch_active", res_c[2]["result"]["content"][0]["text"])
            self.assertTrue(res_c[3]["result"]["isError"])
            self.assertIn("kill_switch_active", res_c[3]["result"]["content"][0]["text"])
            invocations_after_c = [l for l in cli_log.read_text(encoding="utf-8").splitlines() if l.strip()]
            self.assertEqual(len(invocations_after_c), 1)

            # Case D: force:true with kill_switch inactive -> passes --force to CLI
            state["kill_switch"] = False
            res_d = call_mcp([
                {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": "2024-11-05"}},
                {"jsonrpc": "2.0", "id": 2, "method": "tools/call", "params": {
                    "name": "dh_manage",
                    "arguments": {"op": "vscreen_create", "force": True},
                }},
            ])
            rd = res_d[2]["result"]
            self.assertFalse(rd["isError"], rd)
            self.assertTrue(json.loads(rd["content"][0]["text"])["forced"])

            # Case E: CLI failure redacts token from error output
            res_e = call_mcp([
                {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": "2024-11-05"}},
                {"jsonrpc": "2.0", "id": 2, "method": "tools/call", "params": {
                    "name": "dh_manage",
                    "arguments": {"op": "vscreen_create", "width": 999},
                }},
            ])
            re_res = res_e[2]["result"]
            self.assertTrue(re_res["isError"])
            err_text = re_res["content"][0]["text"]
            self.assertNotIn(secret_token, err_text)
            self.assertIn("***", err_text)

    # ------------------------------------------------------------------
    # Bug #3: SafetyPolicy L2/dry_run red-box coordinate scaling
    # ------------------------------------------------------------------

    def test_bug3_safety_policy_red_box_scaling_contracts_and_math(self):
        sp = (JAVA_DIR / "SafetyPolicy.java").read_text(encoding="utf-8")
        self.assertIn("int screenW, int screenH,", sp)
        self.assertIn("int baseW = screenW > 0 ? screenW : srcW;", sp)
        self.assertIn("int baseH = screenH > 0 ? screenH : srcH;", sp)
        self.assertIn("float scaleX = outW / (float) Math.max(1, baseW);", sp)
        self.assertIn("float scaleY = outH / (float) Math.max(1, baseH);", sp)

        for fname in ("HttpServer.java", "BatchExecutor.java"):
            src = (JAVA_DIR / fname).read_text(encoding="utf-8")
            idx = src.find("JSONObject checkL2Gate(")
            self.assertGreater(idx, 0, fname)
            body = src[idx:idx + 2200]
            self.assertIn("WindowCollector.screenSize(", body, fname)
            self.assertIn('"x-droidhand-screen-width"', body, fname)
            self.assertIn('"x-droidhand-screen-height"', body, fname)
            self.assertIn("screenW, screenH, display, action, targetDesc,", body, fname)

        javac = shutil.which("javac")
        java = shutil.which("java")
        if not (javac and java):
            self.skipTest("javac/java not available for live Java math check")

        # Verify exact projection math used in SafetyPolicy.previewWithRedBoxBase64
        harness = """
public class RedBoxScaleCheck {
    static final int PREVIEW_MAX_DIM = 768;

    static float[] project(int srcW, int srcH, int screenW, int screenH,
                           int left, int top, int right, int bottom) {
        int maxDim = Math.max(srcW, srcH);
        float imgScale = maxDim > PREVIEW_MAX_DIM ? (PREVIEW_MAX_DIM / (float) maxDim) : 1.0f;
        int outW = Math.max(1, Math.round(srcW * imgScale));
        int outH = Math.max(1, Math.round(srcH * imgScale));
        int baseW = screenW > 0 ? screenW : srcW;
        int baseH = screenH > 0 ? screenH : srcH;
        float scaleX = outW / (float) Math.max(1, baseW);
        float scaleY = outH / (float) Math.max(1, baseH);
        float l = Math.max(0f, Math.min(outW, left * scaleX));
        float t = Math.max(0f, Math.min(outH, top * scaleY));
        float r = Math.max(0f, Math.min(outW, right * scaleX));
        float b = Math.max(0f, Math.min(outH, bottom * scaleY));
        return new float[] { outW, outH, l, t, r, b };
    }

    static void checkClose(float actual, float expected, String label) {
        if (Math.abs(actual - expected) > 1.5f) {
            System.err.println(label + ": expected=" + expected + " actual=" + actual);
            System.exit(1);
        }
    }

    public static void main(String[] args) {
        // Case 1: Pre-scaled vscreen JPEG (354x768) for a 720x1560 virtual display
        float[] p1 = project(354, 768, 720, 1560, 580, 1400, 700, 1500);
        checkClose(p1[0], 354f, "vscreen outW");
        checkClose(p1[1], 768f, "vscreen outH");
        checkClose(p1[2], 285.17f, "vscreen left");
        checkClose(p1[3], 689.23f, "vscreen top");
        checkClose(p1[4], 344.17f, "vscreen right");
        checkClose(p1[5], 738.46f, "vscreen bottom");
        if (!(p1[4] > p1[2] && p1[5] > p1[3] && p1[4] <= p1[0] && p1[5] <= p1[1])) {
            System.exit(2);
        }

        // Case 2: Full-res main display bitmap (1080x2400) downscaled inside previewWithRedBoxBase64
        float[] p2 = project(1080, 2400, 1080, 2400, 540, 1200, 1080, 2400);
        checkClose(p2[0], 346f, "main outW");
        checkClose(p2[1], 768f, "main outH");
        checkClose(p2[2], 173f, "main left");
        checkClose(p2[3], 384f, "main top");
        checkClose(p2[4], 346f, "main right");
        checkClose(p2[5], 768f, "main bottom");

        // Case 3: Legacy screenW=0, screenH=0 fallback matches srcW/srcH
        float[] p3 = project(1080, 2400, 0, 0, 540, 1200, 1080, 2400);
        checkClose(p3[2], p2[2], "legacy left");
        checkClose(p3[3], p2[3], "legacy top");

        System.out.println("REDBOX_SCALE_OK");
    }
}
"""
        with tempfile.TemporaryDirectory() as directory:
            src_file = Path(directory) / "RedBoxScaleCheck.java"
            src_file.write_text(harness, encoding="utf-8")
            comp = subprocess.run([javac, str(src_file)], capture_output=True, text=True, timeout=20, check=False)
            self.assertEqual(comp.returncode, 0, comp.stderr)
            run = subprocess.run([java, "-cp", directory, "RedBoxScaleCheck"], capture_output=True, text=True, timeout=20, check=False)
            self.assertEqual(run.returncode, 0, f"rc={run.returncode} stdout={run.stdout} stderr={run.stderr}")
            self.assertIn("REDBOX_SCALE_OK", run.stdout)

    # ------------------------------------------------------------------
    # Bug #4: open / launch / shortcut / share transition settle & no_active_window retry
    # ------------------------------------------------------------------

    def test_bug4_activity_transition_settle_and_no_active_window_retry(self):
        http = (JAVA_DIR / "HttpServer.java").read_text(encoding="utf-8")
        for method_sig in (
            "private JSONObject appLaunch(Uri uri, JSONObject body)",
            "private JSONObject appShortcutLaunch(Uri uri, JSONObject body)",
            "private JSONObject intentStart(Uri uri, JSONObject body)",
            "private JSONObject intentShare(Uri uri, JSONObject body)",
        ):
            m_idx = http.find(method_sig)
            self.assertGreater(m_idx, 0, method_sig)
            next_m = http.find("\n    private ", m_idx + len(method_sig))
            m_body = http[m_idx:next_m if next_m > m_idx else m_idx + 5000]
            self.assertIn("VscreenManager.currentFrameSeq(context, display)", m_body, method_sig)
            self.assertIn("service.waitForActivityTransition(", m_body, method_sig)
            self.assertIn("transitionSettled);", m_body, method_sig)

        a11y = (JAVA_DIR / "DroidAccessibilityService.java").read_text(encoding="utf-8")
        wt_idx = a11y.find("public boolean waitForActivityTransition(")
        self.assertGreater(wt_idx, 0)
        wt_body = a11y[wt_idx:wt_idx + 3000]
        self.assertIn("waitForSettle(targetDisplay, 180L, settleBudget, preFrameSeq);", wt_body)
        self.assertIn("probeWindowReadiness(targetDisplay, expPkg)", wt_body)
        self.assertIn("if (readiness.stopImmediately)", wt_body)

        bo_match = re.search(
            r"public JSONObject buildObservePayload\([^)]*boolean alreadySettled\)",
            a11y,
            re.DOTALL,
        )
        self.assertIsNotNone(bo_match)
        bo_idx = bo_match.start()
        bo_body = a11y[bo_idx:bo_idx + 4200]
        self.assertIn("if (actionOk && !alreadySettled)", bo_body)
        self.assertIn('"no_active_window".equals(transientErr)', bo_body)
        self.assertIn('"protected_package_blocked".equals(errCode)', bo_body)
        self.assertIn("WindowCollector.invalidateRequestScope();", bo_body)

    # ------------------------------------------------------------------
    # Round 2 real-world feedback fixes (Chrome/WebView, anchor, batch schema, vscreen_clear)
    # ------------------------------------------------------------------

    def test_r2_webview_post_tap_settle_and_pre_frame_seq_propagation(self):
        http = (JAVA_DIR / "HttpServer.java").read_text(encoding="utf-8")
        for method_sig in (
            "private JSONObject screenTap(Uri uri, JSONObject body, boolean longPress)",
            "private JSONObject screenSwipe(Uri uri, JSONObject body)",
            "private JSONObject screenKey(Uri uri, JSONObject body)",
        ):
            m_idx = http.find(method_sig)
            self.assertGreater(m_idx, 0, method_sig)
            next_m = http.find("\n    private ", m_idx + len(method_sig))
            m_body = http[m_idx:next_m if next_m > m_idx else m_idx + 8000]
            self.assertIn("VscreenManager.currentFrameSeq(context, display)", m_body, method_sig)
            self.assertIn("false, preFrameSeq);", m_body, method_sig)

        a11y = (JAVA_DIR / "DroidAccessibilityService.java").read_text(encoding="utf-8")
        self.assertIn("static boolean isWebViewLikePackage(String pkg)", a11y)
        bo_match = re.search(
            r"public JSONObject buildObservePayload\([^)]*long preFrameSeq\)",
            a11y,
            re.DOTALL,
        )
        self.assertIsNotNone(bo_match)
        bo_body = a11y[bo_match.start():bo_match.start() + 3200]
        self.assertIn("boolean preWebLike = isWebViewLikePackage(preActionPkg);", bo_body)
        self.assertIn("long quietMs = preWebLike ? 240L : 180L;", bo_body)
        self.assertIn("long budgetMs = preWebLike ? 1100L : 800L;", bo_body)
        self.assertIn("waitForSettle(targetDisplay, quietMs, budgetMs, preFrameSeq > 0L ? preFrameSeq : 0L);", bo_body)
        self.assertIn("outcome.snapshot.diff.isEmpty()", bo_body)
        self.assertIn("Thread.sleep(140L);", bo_body)

        batch = (JAVA_DIR / "BatchExecutor.java").read_text(encoding="utf-8")
        self.assertIn("VscreenManager.currentFrameSeq(context, stepDisplay)", batch)
        self.assertIn("lastWasTapOrSwipe, 0L, lastPrePkg, false, lastPreFrameSeq);", batch)

    def test_r2_wide_row_hint_anchor_math_and_a11y_ref_click(self):
        snap = (JAVA_DIR / "SnapshotCache.java").read_text(encoding="utf-8")
        self.assertIn('[wide:', snap)
        self.assertIn("bounds.width() * 100 >= screenW * 65", snap)

        a11y = (JAVA_DIR / "DroidAccessibilityService.java").read_text(encoding="utf-8")
        self.assertIn("static boolean isValidAnchor(String anchor)", a11y)
        self.assertIn("static int[] resolveAnchorPoint(Rect bounds, String anchor, int screenW, int screenH)", a11y)
        self.assertIn("public JSONObject clickElementByRefA11y(int display, SnapshotCache.SnapshotEntry entry,", a11y)
        ac_idx = a11y.find("public JSONObject clickElementByRefA11y(")
        ac_body = a11y[ac_idx:ac_idx + 3500]
        self.assertIn("best.isPassword()", ac_body)
        self.assertIn("anc.isPassword()", ac_body)
        self.assertIn("snapshot.checkActionSafety(", ac_body)
        self.assertIn("AccessibilityNodeInfo.ACTION_CLICK", ac_body)

        for fname in ("HttpServer.java", "BatchExecutor.java"):
            src = (JAVA_DIR / fname).read_text(encoding="utf-8")
            self.assertIn("DroidAccessibilityService.isValidAnchor(anchor)", src, fname)
            self.assertIn("DroidAccessibilityService.resolveAnchorPoint(", src, fname)
            self.assertIn("service.clickElementByRefA11y(display, resolvedEntry, longPress)", src, fname)

        javac = shutil.which("javac")
        java = shutil.which("java")
        if not (javac and java):
            self.skipTest("javac/java not available for live Java anchor math check")

        harness = """
public class AnchorPointCheck {
    static int[] resolve(int left, int top, int right, int bottom, String anchor, int screenW, int screenH) {
        int w = Math.max(1, right - left);
        int h = Math.max(1, bottom - top);
        int x = (left + right) / 2;
        int y = (top + bottom) / 2;
        if ("left".equals(anchor)) {
            int inset = Math.min(Math.max(16, w / 6), Math.max(1, w / 2));
            x = left + inset;
        } else if ("right".equals(anchor)) {
            int inset = Math.min(Math.max(16, w / 6), Math.max(1, w / 2));
            x = right - inset;
        } else if ("top".equals(anchor)) {
            int inset = Math.min(Math.max(12, h / 5), Math.max(1, h / 2));
            y = top + inset;
        } else if ("bottom".equals(anchor)) {
            int inset = Math.min(Math.max(12, h / 5), Math.max(1, h / 2));
            y = bottom - inset;
        }
        int maxX = Math.max(left, right - 1);
        int maxY = Math.max(top, bottom - 1);
        x = Math.max(left, Math.min(x, maxX));
        y = Math.max(top, Math.min(y, maxY));
        x = Math.max(0, Math.min(x, screenW - 1));
        y = Math.max(0, Math.min(y, screenH - 1));
        return new int[] { x, y };
    }

    public static void main(String[] args) {
        int[] c = resolve(24, 600, 696, 668, "center", 720, 1560);
        int[] l = resolve(24, 600, 696, 668, "left", 720, 1560);
        int[] r = resolve(24, 600, 696, 668, "right", 720, 1560);
        int[] t = resolve(24, 600, 696, 668, "top", 720, 1560);
        int[] b = resolve(24, 600, 696, 668, "bottom", 720, 1560);
        if (c[0] != 360 || c[1] != 634) System.exit(1);
        if (!(l[0] > 24 && l[0] < 200 && l[1] == 634)) System.exit(2);
        if (!(r[0] > 520 && r[0] < 696 && r[1] == 634)) System.exit(3);
        if (!(t[1] > 600 && t[1] < 634 && t[0] == 360)) System.exit(4);
        if (!(b[1] > 634 && b[1] < 668 && b[0] == 360)) System.exit(5);
        System.out.println("ANCHOR_OK");
    }
}
"""
        with tempfile.TemporaryDirectory() as directory:
            src_file = Path(directory) / "AnchorPointCheck.java"
            src_file.write_text(harness, encoding="utf-8")
            comp = subprocess.run([javac, str(src_file)], capture_output=True, text=True, timeout=20, check=False)
            self.assertEqual(comp.returncode, 0, comp.stderr)
            run = subprocess.run([java, "-cp", directory, "AnchorPointCheck"], capture_output=True, text=True, timeout=20, check=False)
            self.assertEqual(run.returncode, 0, f"rc={run.returncode} stdout={run.stdout} stderr={run.stderr}")
            self.assertIn("ANCHOR_OK", run.stdout)

    def test_r2_mcp_batch_schema_action_alias_anchor_and_vscreen_clear(self):
        if shutil.which("node") is None:
            self.skipTest("node not available")

        batch_java = (JAVA_DIR / "BatchExecutor.java").read_text(encoding="utf-8")
        self.assertIn('op = step.optString("action", "").trim().toLowerCase(Locale.ROOT);', batch_java)

        http_java = (JAVA_DIR / "HttpServer.java").read_text(encoding="utf-8")
        self.assertIn('case "/vscreen/clear":', http_java)
        vc_idx = http_java.find("private JSONObject vscreenClear(Uri uri, JSONObject body)")
        self.assertGreater(vc_idx, 0)
        vc_body = http_java[vc_idx:vc_idx + 2400]
        self.assertIn("SafetyPolicy.isKillSwitchActive()", http_java[vc_idx:vc_idx + 350])
        self.assertIn("if (display <= 0)", vc_body)
        self.assertIn('"back"', vc_body)
        self.assertIn('"home"', vc_body)
        self.assertIn("SnapshotCache.clear(display);", vc_body)

        recorded = []

        class MockBridgeHandler(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_POST(self):
                length = int(self.headers.get("Content-Length") or 0)
                raw = self.rfile.read(length).decode("utf-8") if length else "{}"
                body = json.loads(raw) if raw else {}
                recorded.append((self.path, body))
                out = json.dumps({"ok": True, "path": self.path, "echo": body}).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(out)))
                self.end_headers()
                self.wfile.write(out)

        with tempfile.TemporaryDirectory() as directory, self._http_server(MockBridgeHandler) as srv:
            cfg_path = Path(directory) / "config.json"
            mem_path = Path(directory) / "app_memory.json"
            cfg_path.write_text(json.dumps({
                "url": f"http://127.0.0.1:{srv.server_port}",
                "token": "mcp-r2-token",
            }), encoding="utf-8")

            env = dict(os.environ, DROIDHAND_CONFIG=str(cfg_path), DROIDHAND_APP_MEMORY=str(mem_path))
            env.pop("DROIDHAND_URL", None)
            env.pop("DROIDHAND_TOKEN", None)

            reqs = [
                {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": "2024-11-05"}},
                {"jsonrpc": "2.0", "id": 2, "method": "tools/list"},
                {"jsonrpc": "2.0", "id": 3, "method": "tools/call", "params": {
                    "name": "dh_batch",
                    "arguments": {
                        "display": 11,
                        "norm": True,
                        "steps": [
                            {"action": "tap", "ref": "@e3", "anchor": "left"},
                            {"op": "wait_for", "text": "Saved"},
                        ],
                    },
                }},
                {"jsonrpc": "2.0", "id": 4, "method": "tools/call", "params": {
                    "name": "dh_act",
                    "arguments": {"action": "tap", "ref": "@e5", "anchor": "a11y", "display": 11},
                }},
                {"jsonrpc": "2.0", "id": 5, "method": "tools/call", "params": {
                    "name": "dh_manage",
                    "arguments": {"op": "vscreen_clear", "display": 11},
                }},
            ]
            proc = subprocess.run(
                ["node", str(MCP_SCRIPT)],
                input="\n".join(json.dumps(r) for r in reqs) + "\n",
                env=env,
                capture_output=True,
                text=True,
                timeout=15,
                check=False,
            )
            self.assertEqual(proc.returncode, 0, proc.stderr)
            responses = {
                obj["id"]: obj
                for obj in (json.loads(line) for line in proc.stdout.splitlines() if line.strip())
                if "id" in obj
            }

            tools_by_name = {t["name"]: t for t in responses[2]["result"]["tools"]}
            self.assertEqual(list(tools_by_name.keys()), ["dh_observe", "dh_act", "dh_batch", "dh_manage"])

            # dh_batch detailed step schema + anchor + vscreen_clear
            step_props = tools_by_name["dh_batch"]["inputSchema"]["properties"]["steps"]["items"]["properties"]
            for expected_op in ("tap", "longpress", "input", "blind_input", "swipe", "pinch", "drag",
                                "key", "wait_for", "wait_gone", "scroll_to", "dismiss_if", "assert"):
                self.assertIn(expected_op, step_props["op"]["enum"])
            self.assertIn("anchor", step_props)
            self.assertIn("anchor", tools_by_name["dh_act"]["inputSchema"]["properties"])
            self.assertIn("vscreen_clear", tools_by_name["dh_manage"]["inputSchema"]["properties"]["op"]["enum"])

            # Runtime forwarding checks
            self.assertFalse(responses[3]["result"]["isError"], responses[3]["result"])
            self.assertFalse(responses[4]["result"]["isError"], responses[4]["result"])
            self.assertFalse(responses[5]["result"]["isError"], responses[5]["result"])

            by_path = {p: b for p, b in recorded}
            self.assertEqual(by_path["/screen/batch"]["steps"][0]["op"], "tap")
            self.assertEqual(by_path["/screen/batch"]["steps"][0]["anchor"], "left")
            self.assertTrue(by_path["/screen/batch"]["norm"])
            self.assertEqual(by_path["/screen/tap"]["anchor"], "a11y")
            self.assertEqual(by_path["/vscreen/clear"]["display"], 11)

    def test_cli_anchor_batch_and_vscreen_clear(self):
        recorded = []

        class MockCliBridge(BaseHTTPRequestHandler):
            def log_message(self, fmt, *args):
                pass

            def do_GET(self):
                if self.path.startswith("/vscreen/status"):
                    body = json.dumps({"ok": True, "active": True, "display_id": 15}).encode("utf-8")
                    self.send_response(200)
                    self.send_header("Content-Type", "application/json")
                    self.send_header("Content-Length", str(len(body)))
                    self.end_headers()
                    self.wfile.write(body)
                    return
                self.send_response(404)
                self.end_headers()

            def do_POST(self):
                length = int(self.headers.get("Content-Length", "0"))
                payload = json.loads(self.rfile.read(length).decode("utf-8") or "{}")
                recorded.append((self.path, payload))
                resp = {"ok": True, "path": self.path, "display": payload.get("display", 0)}
                body = json.dumps(resp).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

        with tempfile.TemporaryDirectory() as directory, self._http_server(MockCliBridge) as srv:
            cfg_path = Path(directory) / "config.json"
            cfg_path.write_text(json.dumps({
                "url": f"http://127.0.0.1:{srv.server_port}",
                "token": "cli-sync-token",
            }), encoding="utf-8")
            env = dict(os.environ, DROIDHAND_CONFIG=str(cfg_path))
            env.pop("DROIDHAND_URL", None)
            env.pop("DROIDHAND_TOKEN", None)

            cli = str(ROOT / "droidhand.py")

            r1 = subprocess.run(
                ["python3", cli, "--json", "tap", "--ref", "@e7", "--anchor", "left", "--display", "15"],
                env=env, capture_output=True, text=True, timeout=15, check=False,
            )
            self.assertEqual(r1.returncode, 0, r1.stderr)

            r2 = subprocess.run(
                ["python3", cli, "--json", "batch",
                 '[{"action":"tap","ref":"@e2","anchor":"a11y"}]',
                 "--norm", "--dry-run", "--confirm-token", "tok123", "--display", "15"],
                env=env, capture_output=True, text=True, timeout=15, check=False,
            )
            self.assertEqual(r2.returncode, 0, r2.stderr)

            r3 = subprocess.run(
                ["python3", cli, "--json", "vscreen", "clear", "--display", "15"],
                env=env, capture_output=True, text=True, timeout=15, check=False,
            )
            self.assertEqual(r3.returncode, 0, r3.stderr)

            # Also verify auto-resolution of active display with isolated state file (never touches real tmp/vscreen-state.json)
            import droidhand as dh_mod
            from unittest import mock
            iso_state = Path(directory) / "vscreen-state.json"
            with mock.patch.object(dh_mod, "VS_STATE_FILE", str(iso_state)), \
                 mock.patch.object(dh_mod, "VS_TMP_DIR", str(directory)):
                client = dh_mod.Client(f"http://127.0.0.1:{srv.server_port}", "cli-sync-token", 5)
                try:
                    buf = io.StringIO()
                    with mock.patch("sys.stdout", buf):
                        rc = dh_mod.main(["--json", "vscreen", "clear"], _shared_client=client)
                    self.assertEqual(rc, 0, buf.getvalue())
                finally:
                    client.close()

            by_path = {p: b for p, b in recorded}
            self.assertEqual(by_path["/screen/tap"]["ref"], "@e7")
            self.assertEqual(by_path["/screen/tap"]["anchor"], "left")
            self.assertEqual(by_path["/screen/tap"]["display"], 15)
            self.assertEqual(by_path["/screen/batch"]["steps"][0]["op"], "tap")
            self.assertEqual(by_path["/screen/batch"]["steps"][0]["anchor"], "a11y")
            self.assertTrue(by_path["/screen/batch"]["norm"])
            self.assertTrue(by_path["/screen/batch"]["dry_run"])
            self.assertEqual(by_path["/screen/batch"]["confirm_token"], "tok123")
            clear_calls = [b for p, b in recorded if p == "/vscreen/clear"]
            self.assertEqual(len(clear_calls), 2)
            self.assertTrue(all(c["display"] == 15 for c in clear_calls))


if __name__ == "__main__":
    unittest.main()
