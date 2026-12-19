# SPDX-License-Identifier: Apache-2.0
import contextlib
import importlib.util
import io
import json
import os
from pathlib import Path
import re
import tempfile
import threading
import types
import unittest
from unittest.mock import patch
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
JAVA_DIR = ROOT / "app" / "src" / "main" / "java" / "com" / "local" / "droidhand"
RES_DIR = ROOT / "app" / "src" / "main" / "res"
ANDROID_NS = "{http://schemas.android.com/apk/res/android}"

CLI_SPEC = importlib.util.spec_from_file_location("droidhand", ROOT / "droidhand.py")
cli = importlib.util.module_from_spec(CLI_SPEC)
CLI_SPEC.loader.exec_module(cli)

MEM_SPEC = importlib.util.spec_from_file_location("app_memory", ROOT / "app_memory.py")
app_memory = importlib.util.module_from_spec(MEM_SPEC)
MEM_SPEC.loader.exec_module(app_memory)


class Wave3ServicesTests(unittest.TestCase):
    # ------------------------------------------------------------------
    # R3.1: DroidHandImeService + ImeLeaseManager + 3-tier pipeline
    # ------------------------------------------------------------------

    def test_droidhand_ime_service_manifest_lease_and_password_refusal_contracts(self):
        ime_src = (JAVA_DIR / "DroidHandImeService.java").read_text(encoding="utf-8")
        self.assertRegex(
            ime_src,
            r"(?s)public\s+boolean\s+onEvaluateInputViewShown\s*\(\s*\)\s*\{\s*return\s+false\s*;\s*\}",
        )
        self.assertRegex(
            ime_src,
            r"(?s)public\s+boolean\s+onEvaluateFullscreenMode\s*\(\s*\)\s*\{\s*return\s+false\s*;\s*\}",
        )
        for pwd_var in (
            "TYPE_TEXT_VARIATION_PASSWORD",
            "TYPE_TEXT_VARIATION_VISIBLE_PASSWORD",
            "TYPE_TEXT_VARIATION_WEB_PASSWORD",
            "TYPE_NUMBER_VARIATION_PASSWORD",
        ):
            self.assertIn(pwd_var, ime_src)
        self.assertIn("password_field_blocked", ime_src)
        self.assertIn("ProtectedPackages.isBlockedOrProtected", ime_src)
        self.assertIn("SafetyPolicy.isKillSwitchActive()", ime_src)
        self.assertIn("ic.commitText(", ime_src)
        self.assertIn("clearExistingText(", ime_src)
        self.assertIn("performEditorAction(", ime_src)
        self.assertIn("MIN_LEASE_MS = 5000L", ime_src)
        self.assertIn("MAX_LEASE_MS = 10000L", ime_src)
        self.assertIn("setDefaultUncaughtExceptionHandler(", ime_src)
        self.assertIn("restoreFastOnDestroy(", ime_src)

        manifest = ET.parse(ROOT / "app" / "src" / "main" / "AndroidManifest.xml").getroot()
        services = {
            s.attrib.get(f"{ANDROID_NS}name"): s
            for s in manifest.findall("application/service")
        }
        self.assertIn(".DroidHandImeService", services)
        ime_svc = services[".DroidHandImeService"]
        self.assertEqual(ime_svc.attrib.get(f"{ANDROID_NS}permission"), "android.permission.BIND_INPUT_METHOD")
        ime_meta = ime_svc.find("meta-data")
        self.assertIsNotNone(ime_meta)
        self.assertEqual(ime_meta.attrib.get(f"{ANDROID_NS}resource"), "@xml/ime_method")

        ime_xml = ET.parse(RES_DIR / "xml" / "ime_method.xml").getroot()
        self.assertEqual(ime_xml.tag, "input-method")
        self.assertIsNotNone(ime_xml.find("subtype"))

        # VsCore IME switch/restore/status + shutdown hook + only save previous_ime if != DroidHand
        vs_src = (JAVA_DIR / "VsCore.java").read_text(encoding="utf-8")
        self.assertIn('DROIDHAND_IME_ID = "com.local.droidhand/.DroidHandImeService"', vs_src)
        self.assertIn("!current.isEmpty() && !DROIDHAND_IME_ID.equals(current)", vs_src)
        self.assertIn('"/ime/switch"', vs_src)
        self.assertIn('"/ime/restore"', vs_src)
        self.assertIn('"/ime/status"', vs_src)
        self.assertIn("addShutdownHook(", vs_src)

        # DroidAccessibilityService enforces switch -> tap/focus -> commitText ordering
        a11y_src = (JAVA_DIR / "DroidAccessibilityService.java").read_text(encoding="utf-8")
        idx = a11y_src.find("private JSONObject tryImeInputOrdered(")
        self.assertGreater(idx, 0)
        next_fn = a11y_src.find("private boolean tryEnterKeyFallback(", idx)
        self.assertGreater(next_fn, idx)
        ordered_body = a11y_src[idx:next_fn]
        pos_acquire = ordered_body.find("acquireLease(")
        pos_focus = ordered_body.find("waitForFocus(")
        pos_commit = ordered_body.find("ime.commitText(")
        self.assertTrue(0 < pos_acquire < pos_focus < pos_commit)

    # ------------------------------------------------------------------
    # R3.2: DroidNotificationListener + RemoteInput + 2FA redaction
    # ------------------------------------------------------------------

    def test_notification_listener_contracts_and_cli_notifications(self):
        nl_src = (JAVA_DIR / "DroidNotificationListener.java").read_text(encoding="utf-8")
        self.assertIn("extends NotificationListenerService", nl_src)
        self.assertIn("MAX_ENTRIES = 200", nl_src)
        self.assertIn('REDACTED_2FA = "[REDACTED_2FA]"', nl_src)
        self.assertIn("NOTIF_LOCK", nl_src)
        self.assertIn("NOTIF_LOCK.notifyAll()", nl_src)
        self.assertIn("ProtectedPackages.isBlockedOrProtected(this, pkg)", nl_src)
        self.assertIn("ProtectedPackages.isBlockedOrProtected(ctx, pkgFilter)", nl_src)
        self.assertIn("OTP_KEYWORD_PATTERN", nl_src)
        self.assertIn("FINANCIAL_OTP_PATTERN", nl_src)
        self.assertIn("RemoteInput.addResultsToIntent(", nl_src)
        self.assertIn("PendingIntent.CanceledException", nl_src)
        self.assertIn("notification_expired", nl_src)
        self.assertIn("clearActionRefs()", nl_src)

        manifest = ET.parse(ROOT / "app" / "src" / "main" / "AndroidManifest.xml").getroot()
        services = {
            s.attrib.get(f"{ANDROID_NS}name"): s
            for s in manifest.findall("application/service")
        }
        self.assertIn(".DroidNotificationListener", services)
        self.assertEqual(
            services[".DroidNotificationListener"].attrib.get(f"{ANDROID_NS}permission"),
            "android.permission.BIND_NOTIFICATION_LISTENER_SERVICE",
        )

        http_src = (JAVA_DIR / "HttpServer.java").read_text(encoding="utf-8")
        self.assertIn('case "notification_expired":\n                return 410;', http_src)

        # CLI notifications list, --wait, --reply
        calls = []

        class FakeClient:
            base = "http://127.0.0.1:18765"

            def json(self, path, method="GET", payload=None):
                calls.append((path, method, payload))
                if path.startswith("/notifications/wait"):
                    return {"ok": True, "notification": {"id": 9, "package": "com.chat", "title": "Alice", "text": "hi"}}
                if path == "/notifications/reply":
                    return {"ok": True, "replied": True, "id": 9, "package": "com.chat"}
                return {"ok": True, "connected": True, "notifications": []}

        with patch.object(cli, "Client", return_value=FakeClient()):
            with contextlib.redirect_stdout(io.StringIO()):
                self.assertEqual(cli.main(["--url", "http://127.0.0.1:18765", "--token", "t", "notifications", "--package", "com.chat"]), 0)
                self.assertEqual(cli.main(["--url", "http://127.0.0.1:18765", "--token", "t", "notifications", "--wait", "--after-id", "8", "--timeout", "5"]), 0)
                self.assertEqual(cli.main(["--url", "http://127.0.0.1:18765", "--token", "t", "notifications", "--reply", "9", "on my way"]), 0)

        self.assertIn("/notifications?limit=50&since_id=0&package=com.chat", calls[0][0])
        self.assertIn("/notifications/wait?timeout_ms=5000&after_id=8", calls[1][0])
        self.assertEqual(calls[2], ("/notifications/reply", "POST", {"text": "on my way", "id": 9}))

    # ------------------------------------------------------------------
    # R3.3: VsCore paddedFrame, 304 cache, startActivityAsUser, multi-slot
    # ------------------------------------------------------------------

    def test_vscore_memory_cache_reflection_multislot_preset_and_power_gate(self):
        vs_src = (JAVA_DIR / "VsCore.java").read_text(encoding="utf-8")

        # Single reusable paddedFrame + Canvas crop/downscale + encoded cache/304
        self.assertIn("Bitmap paddedFrame;", vs_src)
        self.assertIn("updatePaddedFrame(slot, imageToConsume)", vs_src)
        self.assertIn("slot.workCanvas.drawBitmap(slot.paddedFrame, cropRect", vs_src)
        self.assertIn("slot.encodedCacheKey", vs_src)
        self.assertIn("if (etagMatches(ifNoneMatch, slot.encodedETag)", vs_src)
        self.assertIn("sinceSeq > 0L && sinceSeq == activeSeq", vs_src)

        # In-process IActivityManager.startActivityAsUser reflection + am start fallback + ProtectedPackages
        self.assertIn("invokeStartActivityAsUser(", vs_src)
        self.assertIn('"startActivityAsUserWithFeature"', vs_src)
        self.assertIn('"startActivityAsUser"', vs_src)
        self.assertIn('"/system/bin/am"', vs_src)
        self.assertIn('"--display"', vs_src)
        self.assertIn("ProtectedPackages.isBlockedOrProtected", vs_src)

        # KeyCharacterMap direct text injection
        self.assertIn("KeyCharacterMap.VIRTUAL_KEYBOARD", vs_src)
        self.assertIn("virtualKcm.getEvents(", vs_src)

        # Multi-slot pool up to 3, per-slot isolation, idle setSurface(null)
        self.assertIn("MAX_SLOTS = 3", vs_src)
        self.assertIn("Map<Integer, DisplaySlot> SLOTS", vs_src)
        self.assertIn("final Object FRAME_LOCK = new Object();", vs_src)
        self.assertIn("final Semaphore snapshotLock = new Semaphore(1);", vs_src)
        self.assertIn("slot.virtualDisplay.setSurface(idle ? null : slot.reader.getSurface())", vs_src)
        self.assertIn('"/slots"', vs_src)
        self.assertIn('"/slot/create"', vs_src)
        self.assertIn('"/slot/destroy"', vs_src)
        self.assertIn('"/slot/idle"', vs_src)

        # --preset fast, watchdog remainingMs sleep, --independent-power NEVER uses SurfaceControl.setDisplayPowerMode
        self.assertIn("FAST_WIDTH = 720", vs_src)
        self.assertIn("FAST_HEIGHT = 1560", vs_src)
        self.assertIn("FAST_DPI = 280", vs_src)
        self.assertIn("sleepMs = Math.max(50L, Math.min(2000L, remainingMs));", vs_src)
        self.assertIn("VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP", vs_src)
        self.assertIn("VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED", vs_src)
        self.assertIn("ADD_ALWAYS_UNLOCKED_DISPLAY", vs_src)
        self.assertNotIn("setDisplayPowerMode", vs_src)
        self.assertNotIn("SurfaceControl", vs_src)

    def test_cli_vscreen_fast_preset_independent_power_and_slots(self):
        bootstrap = {
            "ok": True, "service": "droidhand-vscreen", "active": True,
            "display_id": 11, "width": 720, "height": 1560, "density": 280,
            "port": 19200, "pid": 8888, "uid": 2000, "core_id": "core-fast",
            "started_at": 1700000000000, "token": "vs-tok-1234567890",
        }
        started_line = cli.VS_BOOTSTRAP_PREFIX + json.dumps(bootstrap) + "\n"
        priv_cmds = []

        def fake_run_priv(argv, timeout=60.0):
            priv_cmds.append(argv)
            return types.SimpleNamespace(returncode=0, stdout=started_line, stderr="")

        with tempfile.TemporaryDirectory() as directory:
            state_path = Path(directory) / "vscreen-state.json"
            with patch.object(cli, "VS_STATE_FILE", str(state_path)), \
                 patch.object(cli, "priv_binary", return_value="/bin/priv"), \
                 patch.object(cli, "apk_path_via_priv", return_value="/data/app/dh.apk"), \
                 patch.object(cli, "run_priv", side_effect=fake_run_priv), \
                 patch.object(cli, "Client") as mock_client:
                mock_client.return_value.base = "http://127.0.0.1:18765"
                mock_client.return_value.json.side_effect = [
                    {"ok": True, "active": False, "registered": False},
                    {"ok": True, "registered": True, "display_id": 11},
                    {"ok": True, "active": True, "core": {"has_frame": True, "frame_seq": 1, "display_state": "on", "interactive": True}},
                ]
                out = io.StringIO()
                with contextlib.redirect_stdout(out):
                    rc = cli.main([
                        "--url", "http://127.0.0.1:18765", "--token", "tok", "--json",
                        "vscreen", "create", "--preset", "fast", "--independent-power", "--max-slots", "3",
                    ])
                self.assertEqual(rc, 0)
                cmd = priv_cmds[0]
                self.assertIn("--width", cmd)
                self.assertEqual(cmd[cmd.index("--width") + 1], "720")
                self.assertEqual(cmd[cmd.index("--height") + 1], "1560")
                self.assertEqual(cmd[cmd.index("--dpi") + 1], "280")
                self.assertIn("--preset", cmd)
                self.assertIn("--independent-power", cmd)
                self.assertIn("--max-slots", cmd)

        # vscreen slots subcommands
        slot_calls = []

        class SlotClient:
            base = "http://127.0.0.1:18765"

            def json(self, path, method="GET", payload=None):
                slot_calls.append((path, method, payload))
                return {"ok": True, "slots": [], "display_id": 12}

        with patch.object(cli, "Client", return_value=SlotClient()):
            with contextlib.redirect_stdout(io.StringIO()):
                self.assertEqual(cli.main(["--url", "http://127.0.0.1:18765", "--token", "t", "vscreen", "slots"]), 0)
                self.assertEqual(cli.main(["--url", "http://127.0.0.1:18765", "--token", "t", "vscreen", "slots", "--create", "--preset", "fast"]), 0)
                self.assertEqual(cli.main(["--url", "http://127.0.0.1:18765", "--token", "t", "vscreen", "slots", "--idle", "12"]), 0)
                self.assertEqual(cli.main(["--url", "http://127.0.0.1:18765", "--token", "t", "vscreen", "slots", "--resume", "12"]), 0)
                self.assertEqual(cli.main(["--url", "http://127.0.0.1:18765", "--token", "t", "vscreen", "slots", "--destroy", "12"]), 0)

        self.assertEqual(slot_calls[0], ("/vscreen/slots", "GET", None))
        self.assertEqual(slot_calls[1], ("/vscreen/slot/create", "POST", {"width": 720, "height": 1560, "dpi": 280, "preset": "fast"}))
        self.assertEqual(slot_calls[2], ("/vscreen/slot/idle", "POST", {"display_id": 12, "idle": True}))
        self.assertEqual(slot_calls[3], ("/vscreen/slot/idle", "POST", {"display_id": 12, "idle": False}))
        self.assertEqual(slot_calls[4], ("/vscreen/slot/destroy", "POST", {"display_id": 12}))

    # ------------------------------------------------------------------
    # R3.4: app_memory.py privacy, 0o600/flock, versionCode invalidation, # app_hints
    # ------------------------------------------------------------------

    def test_app_memory_privacy_isolation_versioncode_invalidation_and_hints(self):
        with tempfile.TemporaryDirectory() as directory:
            mem_path = Path(directory) / "sub" / "app_memory.json"

            # Protected / host / self packages strictly blocked on write & read
            for blocked_pkg in (
                "com.eg.android.AlipayGphone",
                "com.icbc",
                "keepass2android.keepass2android",
                "ha.chi.neo",
                "ha.chi.codnexture",
                "ha.chi.mia",
                "cc.codroid",
                "cc.fork.v4",
                "com.local.droidhand",
                "com.android.systemui",
            ):
                with self.subTest(blocked_pkg=blocked_pkg):
                    self.assertFalse(app_memory.record_profile(blocked_pkg, "a11y_first", hints=["nope"], path=str(mem_path)))
                    self.assertFalse(app_memory.record_recipe(blocked_pkg, "pay", [{"op": "tap", "text": "x"}], path=str(mem_path)))
                    self.assertEqual(app_memory.get_hints(blocked_pkg, path=str(mem_path)), {})
                    self.assertEqual(app_memory.format_app_hints(blocked_pkg, path=str(mem_path)), "")

            # Normal app profile + recipe + secret/OTP/URI sanitization
            self.assertTrue(app_memory.record_profile(
                "com.example.shop",
                "a11y_first",
                version_code=100,
                hints=["top search bar", "验证码 123456"],
                skip_texts=["跳过", "token=abc123"],
                deeplinks=[
                    {"label": "home", "uri": "shop://home"},
                    {"label": "bad1", "uri": "file:///etc/passwd"},
                    {"label": "bad2", "uri": "content://com.local.droidhand.fileprovider/shared/a"},
                ],
                path=str(mem_path),
            ))
            self.assertEqual(mem_path.stat().st_mode & 0o777, 0o600)

            self.assertTrue(app_memory.record_recipe(
                "com.example.shop",
                "search",
                [
                    {"op": "tap", "text": "搜索"},
                    {"op": "input", "ref": "@e2", "text": "secret_user_query", "password": True, "confirm_token": "tok"},
                    {"op": "wait_for", "text": "综合排序"},
                ],
                version_code=100,
                path=str(mem_path),
            ))

            hints_v100 = app_memory.get_hints("com.example.shop", version_code=100, path=str(mem_path))
            self.assertEqual(hints_v100["profile"], "a11y_first")
            self.assertEqual(hints_v100["hints"], ["top search bar"])
            self.assertEqual(hints_v100["skip_texts"], ["跳过"])
            self.assertEqual(hints_v100["deeplinks"], [{"label": "home", "uri": "shop://home"}])
            search_steps = hints_v100["recipes"]["search"]["steps"]
            self.assertEqual(search_steps[1], {"op": "input", "ref": "@e2"})

            formatted = app_memory.format_app_hints("com.example.shop", version_code=100, path=str(mem_path))
            self.assertTrue(formatted.startswith("# app_hints com.example.shop"))
            self.assertIn("profile: a11y_first", formatted)
            self.assertNotIn("123456", formatted)
            self.assertNotIn("secret_user_query", formatted)

            # versionCode mismatch filters out stale recipe on read & invalidate_stale prunes it
            hints_v101 = app_memory.get_hints("com.example.shop", version_code=101, path=str(mem_path))
            self.assertNotIn("recipes", hints_v101)
            removed = app_memory.invalidate_stale("com.example.shop", 101, path=str(mem_path))
            self.assertEqual(removed, 1)
            loaded = app_memory.load_memory(path=str(mem_path))
            self.assertEqual(loaded["apps"]["com.example.shop"]["version_code"], 101)
            self.assertNotIn("recipes", loaded["apps"]["com.example.shop"])

            # Tampered JSON on disk containing protected packages gets stripped on load
            tampered = {
                "version": 1,
                "apps": {
                    "com.icbc": {"profile": "visual_first", "hints": ["leak"]},
                    "com.example.shop": {"profile": "a11y_first"},
                },
            }
            mem_path.write_text(json.dumps(tampered), encoding="utf-8")
            cleaned = app_memory.load_memory(path=str(mem_path))
            self.assertNotIn("com.icbc", cleaned["apps"])
            self.assertIn("com.example.shop", cleaned["apps"])

        # AppIndex includes versionCode in Entry & version_code in JSON
        ai_src = (JAVA_DIR / "AppIndex.java").read_text(encoding="utf-8")
        self.assertIn("long versionCode;", ai_src)
        self.assertIn('item.put("version_code", versionCode);', ai_src)

    def test_app_memory_concurrent_flock_atomicity(self):
        with tempfile.TemporaryDirectory() as directory:
            mem_path = Path(directory) / "app_memory.json"
            errors = []

            def worker(wid: int):
                try:
                    for seq in range(12):
                        app_memory.record_profile(
                            f"com.example.w{wid}",
                            "a11y_first",
                            version_code=seq + 1,
                            hints=[f"hint-{wid}-{seq}"],
                            path=str(mem_path),
                        )
                        app_memory.get_hints(f"com.example.w{wid}", path=str(mem_path))
                except BaseException as exc:
                    errors.append(exc)

            threads = [threading.Thread(target=worker, args=(i,)) for i in range(4)]
            for t in threads:
                t.start()
            for t in threads:
                t.join()

            self.assertEqual(errors, [])
            self.assertEqual(mem_path.stat().st_mode & 0o777, 0o600)
            self.assertEqual(Path(str(mem_path) + ".lock").stat().st_mode & 0o777, 0o600)
            leftovers = [p for p in Path(directory).iterdir() if p.name.startswith(".app_memory.")]
            self.assertEqual(leftovers, [])
            doc = app_memory.load_memory(path=str(mem_path))
            self.assertEqual(len(doc["apps"]), 4)

    # ------------------------------------------------------------------
    # Gate 2 regressions: P1-SEC-4 multiline bank OTP, VsCore slot/URI
    # ------------------------------------------------------------------

    def test_gate2_p1_sec_4_notification_listener_dotall_multiline_bank_otp(self):
        import shutil
        import subprocess

        nl_src = (JAVA_DIR / "DroidNotificationListener.java").read_text(encoding="utf-8")
        self.assertGreaterEqual(nl_src.count("Pattern.CASE_INSENSITIVE | Pattern.DOTALL"), 2)

        otp_m = re.search(
            r"private static final Pattern OTP_KEYWORD_PATTERN = Pattern\.compile\((.*?),\s*Pattern\.CASE_INSENSITIVE \| Pattern\.DOTALL\s*\);",
            nl_src,
            re.DOTALL,
        )
        fin_kw_m = re.search(
            r"private static final String FINANCIAL_KEYWORDS =\s*(.*?);",
            nl_src,
            re.DOTALL,
        )
        fin_m = re.search(
            r"private static final Pattern FINANCIAL_OTP_PATTERN = Pattern\.compile\((.*?),\s*Pattern\.CASE_INSENSITIVE \| Pattern\.DOTALL\s*\);",
            nl_src,
            re.DOTALL,
        )
        self.assertIsNotNone(otp_m)
        self.assertIsNotNone(fin_kw_m)
        self.assertIsNotNone(fin_m)

        javac = shutil.which("javac")
        java = shutil.which("java")
        if not (javac and java):
            self.skipTest("javac/java not available for live Java regex execution")

        java_harness = f"""
import java.util.regex.Pattern;

public class NotifPatternCheck {{
    private static final Pattern OTP_KEYWORD_PATTERN = Pattern.compile(
        {otp_m.group(1)},
        Pattern.CASE_INSENSITIVE | Pattern.DOTALL
    );
    private static final String FINANCIAL_KEYWORDS = {fin_kw_m.group(1)};
    private static final Pattern FINANCIAL_OTP_PATTERN = Pattern.compile(
        {fin_m.group(1)},
        Pattern.CASE_INSENSITIVE | Pattern.DOTALL
    );
    private static boolean isSensitive(String title, String text) {{
        String combined = title + "\\n" + text;
        return OTP_KEYWORD_PATTERN.matcher(combined).find()
                || FINANCIAL_OTP_PATTERN.matcher(combined).find();
    }}
    public static void main(String[] args) {{
        if (!isSensitive("招商银行", "尾号8812信用卡交易100元")) System.exit(10);
        if (!isSensitive("账号安全", "您的验证码\\n为482910，请勿泄露")) System.exit(11);
        if (!isSensitive("信用卡通知", "本期账单消费\\n金额 250.50 RMB")) System.exit(12);
        if (isSensitive("天气预报", "今天晴转多云，适合出行")) System.exit(13);
        System.out.println("REGEX_OK");
    }}
}}
"""
        with tempfile.TemporaryDirectory() as directory:
            src_file = Path(directory) / "NotifPatternCheck.java"
            src_file.write_text(java_harness, encoding="utf-8")
            comp = subprocess.run([javac, str(src_file)], capture_output=True, text=True, timeout=20, check=False)
            self.assertEqual(comp.returncode, 0, comp.stderr)
            run = subprocess.run([java, "-cp", directory, "NotifPatternCheck"], capture_output=True, text=True, timeout=20, check=False)
            self.assertEqual(run.returncode, 0, f"rc={run.returncode} stdout={run.stdout} stderr={run.stderr}")
            self.assertIn("REGEX_OK", run.stdout)

    def test_gate2_vscore_release_slot_resources_and_start_activity_endpoint(self):
        vs_src = (JAVA_DIR / "VsCore.java").read_text(encoding="utf-8")

        # DisplaySlot destroyed flag + snapshotLock guard around bitmap recycling
        rel_idx = vs_src.find("private static void releaseSlotResources(DisplaySlot slot)")
        self.assertGreater(rel_idx, 0)
        rel_end = vs_src.find("private static boolean destroySlot(", rel_idx)
        self.assertGreater(rel_end, rel_idx)
        rel_body = vs_src[rel_idx:rel_end]
        pos_destroyed = rel_body.find("slot.destroyed = true;")
        pos_acquire = rel_body.find("slot.snapshotLock.tryAcquire(")
        pos_recycle = rel_body.find("slot.paddedFrame.recycle()")
        pos_release = rel_body.find("slot.snapshotLock.release()")
        self.assertTrue(0 < pos_destroyed < pos_acquire < pos_recycle < pos_release)
        self.assertIn("slot.workBitmap.recycle()", rel_body)
        self.assertIn("slot.dhashBitmap.recycle()", rel_body)

        # startActivityEndpoint blocks file:/, intent:, android-app:, content://user@com.local.droidhand* & strips GRANT_FLAGS_MASK
        sa_idx = vs_src.find("private static JSONObject startActivityEndpoint(")
        self.assertGreater(sa_idx, 0)
        sa_end = vs_src.find("private static String trim(", sa_idx)
        sa_body = vs_src[sa_idx:sa_end if sa_end > sa_idx else sa_idx + 8000]
        self.assertIn("parsedUri = Uri.parse(uriStr);", sa_body)
        for prefix in ('lowerRaw.startsWith("file:")', 'lowerRaw.startsWith("intent:")', 'lowerRaw.startsWith("android-app:")'):
            self.assertIn(prefix, sa_body)
        self.assertIn("auth.lastIndexOf('@')", sa_body)
        self.assertIn('authLower.startsWith("com.local.droidhand")', sa_body)
        self.assertIn('hostLower.startsWith("com.local.droidhand")', sa_body)
        self.assertIn("intent.setSelector(null);", sa_body)
        self.assertIn("intent.removeFlags(GRANT_FLAGS_MASK);", sa_body)


if __name__ == "__main__":
    unittest.main()
