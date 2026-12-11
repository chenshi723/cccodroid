# SPDX-License-Identifier: Apache-2.0
import importlib.util
import os
from pathlib import Path
import re
import subprocess
import unittest
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
JAVA_DIR = ROOT / "app" / "src" / "main" / "java" / "com" / "local" / "droidhand"
RES_DIR = ROOT / "app" / "src" / "main" / "res"
A11Y_REF = Path("/data/user/0/ha.chi.mia/files/home/workspace/hachimia/android/java/ha/chi/mia/A11y.java")
ANDROID_NS = "{http://schemas.android.com/apk/res/android}"

SPEC = importlib.util.spec_from_file_location("droidhand", ROOT / "droidhand.py")
cli = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(cli)


def _extract_java_string_set(java_source: str, field_name: str) -> set[str]:
    pattern = re.compile(
        rf"\b{re.escape(field_name)}\b\s*=.*?Arrays\.asList\((.*?)\)\s*\)",
        re.DOTALL,
    )
    match = pattern.search(java_source)
    if not match:
        raise AssertionError(f"could not locate {field_name} Arrays.asList(...) block")
    block = re.sub(r"//[^\n]*", "", match.group(1))
    return set(re.findall(r'"([^"]+)"', block))


class ProtocolAndSafetyTests(unittest.TestCase):
    def test_protected_packages_parity_with_a11y_and_host_packages(self):
        pp_src = (JAVA_DIR / "ProtectedPackages.java").read_text(encoding="utf-8")
        java_protected = _extract_java_string_set(pp_src, "PROTECTED_PACKAGES")
        java_host = _extract_java_string_set(pp_src, "HOST_PACKAGES")

        expected_hosts = {"ha.chi.mia", "cc.codroid", "cc.fork.v4"}
        self.assertEqual(java_host, expected_hosts)
        self.assertEqual(set(cli.UIA_HOST_PACKAGES), expected_hosts)
        self.assertEqual(set(cli.UIA_PROTECTED_PACKAGES), java_protected)
        self.assertEqual(len(java_protected), 55)
        self.assertIn('KEEPASS2ANDROID_PREFIX = "keepass2android."', pp_src)
        self.assertTrue(cli.is_protected_package("keepass2android.keepass2android"))

        if A11Y_REF.exists():
            a11y_src = A11Y_REF.read_text(encoding="utf-8")
            ref_protected = _extract_java_string_set(a11y_src, "PROTECTED_PACKAGES")
            self.assertEqual(java_protected, ref_protected)
            self.assertEqual(set(cli.UIA_PROTECTED_PACKAGES), ref_protected)

        # Both Context-free and Context-aware overloads + key allowlist must exist
        for sig in (
            "static boolean isProtectedPackage(String pkg)",
            "static boolean isHostPackage(String pkg)",
            "static boolean isBlockedOrProtected(String pkg)",
            "static boolean isProtectedPackage(Context ctx, String pkg)",
            "static boolean isBlockedWindowPackage(Context ctx, String pkg)",
            "static boolean isBlockedOrProtected(Context ctx, String pkg)",
            "static boolean isKeyAllowedOnProtected(String key)",
        ):
            self.assertIn(sig, pp_src)

    def test_accessibility_service_config_omits_window_content_changed(self):
        cfg_path = RES_DIR / "xml" / "accessibility_service_config.xml"
        root = ET.parse(cfg_path).getroot()
        event_types = root.attrib.get(f"{ANDROID_NS}accessibilityEventTypes", "")
        timeout = root.attrib.get(f"{ANDROID_NS}notificationTimeout", "")
        self.assertNotIn("typeWindowContentChanged", event_types)
        self.assertEqual(event_types, "typeWindowStateChanged")
        self.assertEqual(timeout, "1000")

    def test_manifest_and_network_security_config_restrict_cleartext_to_loopback(self):
        manifest_path = ROOT / "app" / "src" / "main" / "AndroidManifest.xml"
        manifest = ET.parse(manifest_path).getroot()
        app = manifest.find("application")
        self.assertIsNotNone(app)
        self.assertIsNone(app.attrib.get(f"{ANDROID_NS}usesCleartextTraffic"))
        self.assertEqual(
            app.attrib.get(f"{ANDROID_NS}networkSecurityConfig"),
            "@xml/network_security_config",
        )

        nsc_path = RES_DIR / "xml" / "network_security_config.xml"
        nsc = ET.parse(nsc_path).getroot()
        base_cfg = nsc.find("base-config")
        self.assertIsNotNone(base_cfg)
        self.assertEqual(base_cfg.attrib.get("cleartextTrafficPermitted"), "false")
        domain_cfgs = nsc.findall("domain-config")
        self.assertEqual(len(domain_cfgs), 1)
        self.assertEqual(domain_cfgs[0].attrib.get("cleartextTrafficPermitted"), "true")
        domains = domain_cfgs[0].findall("domain")
        self.assertEqual(len(domains), 1)
        self.assertEqual(domains[0].text.strip(), "127.0.0.1")
        self.assertEqual(domains[0].attrib.get("includeSubdomains"), "false")

    def test_build_apk_dry_run_env_detection_and_multidex_support(self):
        script_path = ROOT / "build-apk.sh"
        script_src = script_path.read_text(encoding="utf-8")
        self.assertIn("classes*.dex", script_src)
        self.assertIn("jmods/java.base.jmod", script_src)
        self.assertIn(".bldtools/android.jar", script_src)
        self.assertIn("toolchain/zipalign.py", script_src)

        res = subprocess.run(
            ["bash", str(script_path), "--dry-run"],
            cwd=str(ROOT),
            capture_output=True,
            text=True,
            check=False,
        )
        self.assertEqual(res.returncode, 0, res.stderr)
        kv = {}
        for line in res.stdout.splitlines():
            if "=" in line:
                k, v = line.split("=", 1)
                kv[k.strip()] = v.strip()
        self.assertTrue(Path(kv["ANDROID_JAR"]).is_file(), kv.get("ANDROID_JAR"))
        self.assertTrue(Path(kv["JAVA_HOME_DIR"]).is_dir(), kv.get("JAVA_HOME_DIR"))
        self.assertTrue(Path(kv["JDK_JMOD"]).is_file(), kv.get("JDK_JMOD"))
        self.assertEqual(kv["DEX_PATTERN"], "build/dex/classes*.dex")

    def test_http_server_main_activity_and_vscreen_manager_contracts(self):
        http_src = (JAVA_DIR / "HttpServer.java").read_text(encoding="utf-8")
        self.assertNotIn("withGrid(", http_src)
        self.assertIn("ScreenGrid.draw", http_src)
        self.assertIn("MessageDigest.isEqual", http_src)
        self.assertIn("mainScreenshotLock", http_src)
        self.assertIn("vscreenScreenshotLock", http_src)
        self.assertIn("127.0.0.1", http_src)
        self.assertIn("transfer-encoding", http_src.lower())
        self.assertIn("sec-fetch-", http_src.lower())
        self.assertIn("statusForResponse", http_src)
        self.assertIn("clipboard_too_large", http_src)
        self.assertIn("checkActionSafety", http_src)
        self.assertIn("checkScreenshotSafety", http_src)

        main_src = (JAVA_DIR / "MainActivity.java").read_text(encoding="utf-8")
        self.assertIn("EXTRA_IS_SENSITIVE", main_src)
        self.assertIn("BridgeToken.reset", main_src)

        vsm_src = (JAVA_DIR / "VscreenManager.java").read_text(encoding="utf-8")
        self.assertIn("BOOT_COUNT", vsm_src)
        self.assertIn("core_id", vsm_src)
        self.assertIn("self_port_forbidden", vsm_src)
        self.assertIn("/status", vsm_src)

    def test_vscore_security_display_and_frame_contracts(self):
        vs_src = (JAVA_DIR / "VsCore.java").read_text(encoding="utf-8")
        self.assertIn("MessageDigest.isEqual", vs_src)
        self.assertIn("transfer-encoding", vs_src.lower())
        self.assertIn("sec-fetch-", vs_src.lower())
        self.assertIn("ProtectedPackages.isBlockedOrProtected", vs_src)
        self.assertIn("FRAME_LOCK", vs_src)
        self.assertIn("inFlight", vs_src)
        self.assertIn("LocalServerSocket", vs_src)
        self.assertIn("Os.dup2", vs_src)

        # OWN_FOCUS must be guarded by trusted && SDK_INT >= 34, and fallback clears both
        self.assertRegex(
            vs_src,
            r"(?s)if\s*\(\s*trusted\s*\)\s*\{.*?Build\.VERSION\.SDK_INT\s*>=\s*34.*?VIRTUAL_DISPLAY_FLAG_OWN_FOCUS",
        )
        self.assertIn("flags &= ~(trustedFlag | ownFocusFlag)", vs_src)
        # mSystemThread must be set on the thread instance, not statically on activityThread
        self.assertNotIn('setStaticBoolean(activityThread, "mSystemThread"', vs_src)
        self.assertIn('"mSystemThread"', vs_src)
        # intArg / longArg must inspect the final arg (i < args.length)
        self.assertRegex(vs_src, r"for\s*\(\s*int\s+i\s*=\s*0\s*;\s*i\s*<\s*args\.length")

    def test_m0_m1_a11y_clipboard_and_app_index_contracts(self):
        clip_src = (JAVA_DIR / "ClipboardHelper.java").read_text(encoding="utf-8")
        self.assertIn("EXTRA_IS_SENSITIVE", clip_src)
        self.assertIn("MAX_CLIPBOARD_CHARS = 65536", clip_src)
        self.assertIn("isTooLarge(", clip_src)
        self.assertIn("CLIPBOARD_SEQ", clip_src)

        app_index_src = (JAVA_DIR / "AppIndex.java").read_text(encoding="utf-8")
        self.assertIn("RECEIVER_NOT_EXPORTED", app_index_src)
        for method in ("getCached(", "refresh(", "invalidate(", "registerReceiver(", "unregisterReceiver("):
            self.assertIn(method, app_index_src)

        input_src = (JAVA_DIR / "InputController.java").read_text(encoding="utf-8")
        self.assertIn("GESTURE_LOCK", input_src)

        svc_src = (JAVA_DIR / "DroidAccessibilityService.java").read_text(encoding="utf-8")
        for method in ("checkActionSafety(", "checkScreenshotSafety(", "isPasswordAt("):
            self.assertIn(method, svc_src)
        self.assertIn("ProtectedPackages", svc_src)
        self.assertIn("abandoned", svc_src)
        self.assertIn("active", svc_src)

        wc_src = (JAVA_DIR / "WindowCollector.java").read_text(encoding="utf-8")
        self.assertIn("ProtectedPackages.isProtectedPackage", wc_src)
        self.assertIn("ProtectedPackages.isHostPackage", wc_src)

        tw_src = (JAVA_DIR / "TreeWalker.java").read_text(encoding="utf-8")
        self.assertIn("TraversalGuard", tw_src)
        self.assertIn("long_clickable", tw_src)
        self.assertIn("selected", tw_src)

    def test_fail_closed_safety_and_line_too_long_regressions(self):
        svc_src = (JAVA_DIR / "DroidAccessibilityService.java").read_text(encoding="utf-8")
        self.assertIn("private static JSONObject safetyFailure(Throwable t)", svc_src)
        for err in ('"a11y_busy"', '"a11y_timeout"', '"safety_check_failed"'):
            self.assertIn(err, svc_src)

        # checkActionSafety, checkScreenshotSafety, checkPasswordSafety must fail closed via safetyFailure(t)
        for method in ("checkActionSafety(", "checkScreenshotSafety(", "checkPasswordSafety("):
            idx = svc_src.find(method)
            self.assertGreater(idx, 0, method)
            snippet = svc_src[idx:idx + 1400]
            self.assertIn("return safetyFailure(t);", snippet, method)

        # checkPasswordSafety returns safety_check_failed on null Boolean, and isPasswordAt delegates to it
        pw_idx = svc_src.find("public JSONObject checkPasswordSafety(")
        self.assertGreater(pw_idx, 0)
        pw_snippet = svc_src[pw_idx:pw_idx + 1400]
        self.assertIn('if (isPassword == null)', pw_snippet)
        self.assertIn('Json.error("safety_check_failed")', pw_snippet)

        is_pw_idx = svc_src.find("public boolean isPasswordAt(")
        self.assertGreater(is_pw_idx, 0)
        is_pw_snippet = svc_src[is_pw_idx:is_pw_idx + 300]
        self.assertIn("return checkPasswordSafety(display, x, y, packageFilter, raw) != null;", is_pw_snippet)

        # takeScreenshotBitmap propagates safety.optString("error", ...)
        shot_idx = svc_src.find("public Bitmap takeScreenshotBitmap()")
        self.assertGreater(shot_idx, 0)
        shot_snippet = svc_src[shot_idx:shot_idx + 400]
        self.assertIn('safety.optString("error"', shot_snippet)

        # HttpServer maps a11y_timeout -> 408 and a11y_busy / safety_check_failed -> 503, and calls checkPasswordSafety
        http_src = (JAVA_DIR / "HttpServer.java").read_text(encoding="utf-8")
        self.assertRegex(
            http_src,
            r'(?s)case\s+"a11y_timeout"\s*:\s*return\s+408\s*;',
        )
        self.assertRegex(
            http_src,
            r'(?s)case\s+"a11y_busy"\s*:\s*case\s+"safety_check_failed"\s*:\s*return\s+503\s*;',
        )
        si_idx = http_src.find("private JSONObject screenInput(")
        self.assertGreater(si_idx, 0)
        si_snippet = http_src[si_idx:si_idx + 2200]
        self.assertIn("service.checkPasswordSafety(", si_snippet)

        # VsCore maps LineTooLongException on request line -> 400 and header line -> 431
        vs_src = (JAVA_DIR / "VsCore.java").read_text(encoding="utf-8")
        self.assertIn("class LineTooLongException", vs_src)
        self.assertRegex(
            vs_src,
            r'(?s)requestLine\s*=\s*readLine\(in\);\s*\}\s*catch\s*\(LineTooLongException\s+e\)\s*\{\s*sendJson\(out,\s*400,\s*error\("bad_request"\)\);',
        )
        self.assertRegex(
            vs_src,
            r'(?s)line\s*=\s*readLine\(in\);\s*\}\s*catch\s*\(LineTooLongException\s+e\)\s*\{\s*sendJson\(out,\s*431,\s*error\("headers_too_large"\)\);',
        )
