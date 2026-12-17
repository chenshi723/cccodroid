package com.local.droidhand;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Rect;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * 声明式本地宏批处理执行器（POST /screen/batch）：
 * - 支持 tap / longpress / input / blind_input / swipe / pinch / drag / key /
 *   wait_for / wait_gone / scroll_to / dismiss_if / assert；
 * - 每步强制校验 SafetyPolicy.isKillSwitchActive()、ProtectedPackages、checkPasswordSafety 与 L2 safe 策略；
 * - dismiss_if 严格限制在非承诺性白名单内；
 * - scroll_to 支持树指纹与 dHash 触底早停；
 * - stop_on_error 默认开启，失败时附带安全脱敏后的现场 observation（受保护屏绝不泄露）。
 */
final class BatchExecutor {

    private static final int MAX_BATCH_STEPS = 50;
    private static final Set<String> DISMISS_WHITELIST = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList(
                    "跳过", "关闭", "以后再说", "暂不", "取消", "我知道了",
                    "skip", "close", "not now", "later", "dismiss", "cancel"
            )));

    private BatchExecutor() {
    }

    static JSONObject executeBatch(Context context, DroidAccessibilityService service,
                                   JSONObject body) throws JSONException {
        if (SafetyPolicy.isKillSwitchActive()) {
            return Json.error("kill_switch_active");
        }
        if (context == null) {
            return Json.error("missing_context");
        }
        if (service == null || !DroidAccessibilityService.isConnected()) {
            return Json.error("accessibility_service_not_connected");
        }
        if (body == null) {
            return Json.error("invalid_json");
        }
        JSONArray steps = body.optJSONArray("steps");
        if (steps == null || steps.length() == 0) {
            return Json.error("missing_steps");
        }
        if (steps.length() > MAX_BATCH_STEPS) {
            JSONObject err = Json.error("too_many_steps");
            err.put("max_steps", MAX_BATCH_STEPS);
            err.put("count", steps.length());
            return err;
        }

        int defaultDisplay = Math.max(0, body.optInt("display", 0));
        String defaultPolicy = body.optString("policy", "normal").trim().toLowerCase(Locale.ROOT);
        String observeMode = body.optString("observe", "none").trim().toLowerCase(Locale.ROOT);
        if ("tree".equals(observeMode)) {
            observeMode = "full";
        }
        boolean stopOnError = body.optBoolean("stop_on_error", true);
        boolean defaultNorm = body.optBoolean("norm", false);
        String batchConfirmToken = body.optString("confirm_token", "").trim();
        boolean batchDryRun = body.optBoolean("dry_run", false);

        if (defaultDisplay > 0 && VscreenManager.meta(context) != null
                && !VscreenManager.isRegisteredDisplay(context, defaultDisplay)) {
            JSONObject mismatch = Json.error("display_mismatch");
            mismatch.put("display", defaultDisplay);
            return mismatch;
        }

        long startedMs = SystemClock.elapsedRealtime();
        JSONArray results = new JSONArray();
        boolean allOk = true;
        String firstError = "";
        int failedIndex = -1;
        int lastDisplay = defaultDisplay;
        long lastPreFrameSeq = 0L;
        boolean lastWasTapOrSwipe = false;
        String lastPrePkg = "";

        DroidAccessibilityService.beginRequestScope();
        try {
            for (int i = 0; i < steps.length(); i++) {
                if (SafetyPolicy.isKillSwitchActive()) {
                    allOk = false;
                    firstError = "kill_switch_active";
                    failedIndex = i;
                    JSONObject ksErr = Json.error("kill_switch_active");
                    ksErr.put("index", i);
                    results.put(ksErr);
                    break;
                }

                JSONObject step = steps.optJSONObject(i);
                if (step == null) {
                    allOk = false;
                    firstError = "invalid_step";
                    failedIndex = i;
                    JSONObject stepErr = Json.error("invalid_step");
                    stepErr.put("index", i);
                    results.put(stepErr);
                    if (stopOnError) {
                        break;
                    }
                    continue;
                }

                int stepDisplay = Math.max(0, step.optInt("display", defaultDisplay));
                lastDisplay = stepDisplay;
                String op = step.optString("op", "").trim().toLowerCase(Locale.ROOT);
                if (op.isEmpty()) {
                    op = step.optString("action", "").trim().toLowerCase(Locale.ROOT);
                }
                String stepPolicy = step.optString("policy", defaultPolicy)
                        .trim().toLowerCase(Locale.ROOT);
                boolean stepNorm = step.optBoolean("norm", defaultNorm);
                boolean stepDryRun = step.optBoolean("dry_run", batchDryRun);
                String confirmToken = step.optString("confirm_token", batchConfirmToken).trim();

                boolean isLastStep = (i == steps.length() - 1);
                if (isLastStep && !"none".equals(observeMode)) {
                    SnapshotCache.DisplaySnapshot snap = SnapshotCache.getSnapshot(stepDisplay);
                    lastPrePkg = snap != null ? snap.packageName : "";
                    lastWasTapOrSwipe = "tap".equals(op) || "longpress".equals(op)
                            || "swipe".equals(op) || "scroll".equals(op)
                            || "drag".equals(op) || "pinch".equals(op);
                    int stepWait = Math.max(0, Math.min(step.optInt("wait_ms", 0), 3000));
                    boolean trackFrame = stepDisplay > 0 && stepWait <= 0
                            && (lastWasTapOrSwipe || "key".equals(op));
                    lastPreFrameSeq = trackFrame
                            ? VscreenManager.currentFrameSeq(context, stepDisplay) : 0L;
                }

                JSONObject stepResult;
                try {
                    stepResult = executeSingleStep(
                            context, service, step, op, stepDisplay, stepPolicy,
                            stepNorm, stepDryRun, confirmToken);
                } catch (Throwable t) {
                    stepResult = Json.error("step_execution_failed");
                    stepResult.put("detail", t.getClass().getSimpleName() + ": " + t.getMessage());
                }

                stepResult.put("index", i);
                stepResult.put("op", op);
                results.put(stepResult);

                if (!stepResult.optBoolean("ok", false)) {
                    allOk = false;
                    if (firstError.isEmpty()) {
                        firstError = stepResult.optString("error", "step_failed");
                        failedIndex = i;
                    }
                    if (stopOnError
                            || "protected_package_blocked".equals(stepResult.optString("error"))
                            || "kill_switch_active".equals(stepResult.optString("error"))
                            || "foreground_package_changed".equals(stepResult.optString("error"))) {
                        break;
                    }
                }

                int postWait = Math.max(0, Math.min(step.optInt("wait_ms", 0), 3000));
                if (postWait > 0) {
                    try {
                        Thread.sleep(postWait);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        allOk = false;
                        firstError = "batch_interrupted";
                        failedIndex = i;
                        break;
                    }
                }
            }
        } finally {
            DroidAccessibilityService.endRequestScope();
        }

        JSONObject out = allOk ? Json.ok() : Json.error(firstError.isEmpty() ? "batch_failed" : firstError);
        out.put("steps_total", steps.length());
        out.put("steps_executed", results.length());
        out.put("failed_index", failedIndex);
        out.put("display", lastDisplay);
        out.put("took_ms", SystemClock.elapsedRealtime() - startedMs);
        out.put("results", results);

        boolean blockedOrKilled = "protected_package_blocked".equals(firstError)
                || "kill_switch_active".equals(firstError)
                || "foreground_package_changed".equals(firstError);
        if (blockedOrKilled) {
            SnapshotCache.clear(lastDisplay);
            if (!"none".equals(observeMode)
                    && !"kill_switch_active".equals(firstError)
                    && !"foreground_package_changed".equals(firstError)) {
                JSONObject blockedObs = Json.error("protected_package_blocked");
                blockedObs.put("mode", "blocked");
                out.put("observation", blockedObs);
            }
            return out;
        }

        if (!allOk) {
            JSONObject failureObs = service.buildObservePayload(
                    lastDisplay, "auto", defaultNorm, false, firstError, false, 0L, "");
            if (failureObs != null) {
                out.put("observation", failureObs);
            }
        } else if (!"none".equals(observeMode)) {
            JSONObject obs = service.buildObservePayload(
                    lastDisplay, observeMode, defaultNorm, true, "",
                    lastWasTapOrSwipe, 0L, lastPrePkg, false, lastPreFrameSeq);
            if (obs != null) {
                out.put("observation", obs);
            }
        }
        return out;
    }

    private static JSONObject executeSingleStep(Context context, DroidAccessibilityService service,
                                                JSONObject step, String op, int display,
                                                String policy, boolean norm, boolean dryRun,
                                                String confirmToken) throws Exception {
        if (op.isEmpty()) {
            return Json.error("missing_op");
        }
        if (SafetyPolicy.isKillSwitchActive()) {
            return Json.error("kill_switch_active");
        }
        if (display > 0 && VscreenManager.meta(context) != null
                && !VscreenManager.isRegisteredDisplay(context, display)) {
            return Json.error("display_mismatch");
        }

        // 每步均执行全局窗口受保护应用与宿主包安全校验
        JSONObject baseSafety = service.checkActionSafety(display, -1, -1);
        if (baseSafety != null) {
            SnapshotCache.clear(display);
            return baseSafety;
        }
        if (display > 0) {
            VscreenManager.touch(context);
        }

        int[] screenSize = WindowCollector.screenSize(context, display);
        int screenW = screenSize[0];
        int screenH = screenSize[1];

        switch (op) {
            case "tap":
            case "longpress":
                return executeTapStep(context, service, step, "longpress".equals(op),
                        display, policy, norm, dryRun, confirmToken, screenW, screenH);
            case "input":
                return executeInputStep(context, service, step, display, policy, norm,
                        dryRun, confirmToken, screenW, screenH);
            case "blind_input":
                return executeBlindInputStep(context, service, step, display, policy, norm,
                        dryRun, confirmToken, screenW, screenH);
            case "swipe":
                return executeSwipeStep(context, service, step, display, policy, norm,
                        dryRun, confirmToken, screenW, screenH);
            case "scroll":
                return executeScrollStep(context, service, step, display, policy,
                        dryRun, confirmToken, screenW, screenH);
            case "pinch":
                return executePinchStep(context, service, step, display, policy, norm,
                        dryRun, confirmToken, screenW, screenH);
            case "drag":
                return executeDragStep(context, service, step, display, policy, norm,
                        dryRun, confirmToken, screenW, screenH);
            case "key":
                return executeKeyStep(context, service, step, display, policy,
                        dryRun, confirmToken);
            case "wait_for":
            case "wait_gone":
                return executeWaitStep(service, step, "wait_gone".equals(op), display);
            case "scroll_to":
                return executeScrollToStep(context, service, step, display, screenW, screenH);
            case "dismiss_if":
                return executeDismissIfStep(context, service, step, display);
            case "assert":
                return executeAssertStep(service, step, display);
            default:
                JSONObject err = Json.error("unknown_batch_op");
                err.put("op", op);
                return err;
        }
    }

    private static JSONObject executeTapStep(Context context, DroidAccessibilityService service,
                                             JSONObject step, boolean longPress, int display,
                                             String policy, boolean norm, boolean dryRun,
                                             String confirmToken, int screenW, int screenH)
            throws Exception {
        String opName = longPress ? "longpress" : "tap";
        String ref = step.optString("ref", "").trim();
        String expectedPkg = step.optString("expected_package", "").trim();
        long expectedRev = step.optLong("rev", 0L);
        String anchor = step.optString("anchor", "").trim().toLowerCase(Locale.ROOT);
        if (!DroidAccessibilityService.isValidAnchor(anchor)) {
            JSONObject err = Json.error("invalid_parameter");
            err.put("parameter", "anchor");
            return err;
        }
        int x = -1;
        int y = -1;
        Rect targetBounds = null;
        String targetDesc = "";
        SnapshotCache.SnapshotEntry resolvedEntry = null;

        if (!ref.isEmpty()) {
            String expectedSig = step.optString("sig", "").trim();
            SnapshotCache.ResolvedRef resolved =
                    service.resolveElementRef(display, ref, expectedRev, expectedSig);
            if (!resolved.ok) {
                return resolved.toErrorJson();
            }
            if (resolved.entry.password) {
                return Json.error("password_field_refused");
            }
            resolvedEntry = resolved.entry;
            if (expectedPkg.isEmpty()) {
                expectedPkg = resolved.targetPackage();
            }
            int[] pt = DroidAccessibilityService.resolveAnchorPoint(
                    resolved.entry.bounds, anchor, screenW, screenH);
            x = pt[0];
            y = pt[1];
            targetBounds = resolved.entry.bounds;
            targetDesc = resolved.entry.label;
        } else if (step.has("x") && step.has("y")) {
            x = resolveCoord(step.optInt("x", -1), norm, screenW);
            y = resolveCoord(step.optInt("y", -1), norm, screenH);
            if (x < 0 || y < 0) {
                return Json.error("invalid_coordinates");
            }
            if (expectedPkg.isEmpty() && expectedRev > 0L) {
                expectedPkg = SnapshotCache.packageForRev(display, expectedRev);
            }
            DroidAccessibilityService.TargetInfo info =
                    service.resolveTargetAt(display, x, y, null);
            if (info != null) {
                targetDesc = info.label;
                targetBounds = info.bounds;
            }
            if (targetBounds == null) {
                targetBounds = new Rect(Math.max(0, x - 24), Math.max(0, y - 24),
                        x + 24, y + 24);
            }
        } else {
            if (expectedPkg.isEmpty() && expectedRev > 0L) {
                expectedPkg = SnapshotCache.packageForRev(display, expectedRev);
            }
            if (!expectedPkg.isEmpty()) {
                JSONObject fgGuard = service.checkForegroundPackage(display, expectedPkg, -1, -1);
                if (fgGuard != null) {
                    return fgGuard;
                }
            }
            String textQ = step.optString("text", "").trim();
            String descQ = step.optString("desc", "").trim();
            String query = !textQ.isEmpty() ? textQ : descQ;
            if (query.isEmpty()) {
                return Json.error("missing_target");
            }
            boolean exact = step.optBoolean("exact", false);
            int index = Math.max(0, step.optInt("index", 0));

            // P0-SEC-2: 先解析匹配节点完整 label 与 bounds 再过 L2 安全策略，防止子串（如 "确认" 匹配 "确认支付"）绕过
            DroidAccessibilityService.TargetInfo resolvedInfo = service.resolveTargetByText(
                    display, textQ, descQ, exact, index, "", false);
            if (resolvedInfo != null && resolvedInfo.errorJson != null) {
                return resolvedInfo.errorJson;
            }
            if (resolvedInfo != null && resolvedInfo.found) {
                if (resolvedInfo.password) {
                    return Json.error("password_field_refused");
                }
                if (resolvedInfo.x >= 0 && resolvedInfo.y >= 0) {
                    JSONObject coordSafety = service.checkActionSafety(
                            display, resolvedInfo.x, resolvedInfo.y);
                    if (coordSafety != null) {
                        return coordSafety;
                    }
                    JSONObject pwdSafety = service.checkPasswordSafety(
                            display, resolvedInfo.x, resolvedInfo.y, "", false);
                    if (pwdSafety != null) {
                        return pwdSafety;
                    }
                }
                targetDesc = resolvedInfo.label.isEmpty() ? query : resolvedInfo.label;
                targetBounds = resolvedInfo.bounds;
            } else {
                targetDesc = query;
            }

            JSONObject l2Gate = checkL2Gate(
                    service, display, opName, targetDesc, targetBounds,
                    policy, dryRun, confirmToken);
            if (l2Gate != null) {
                return l2Gate;
            }

            JSONObject res = service.tapByText(query, exact, index, longPress, "", false, display);
            if (!res.optBoolean("ok") && display > 0
                    && "gesture_requires_core".equals(res.optString("error"))) {
                JSONArray center = res.optJSONArray("center");
                if (center != null && center.length() >= 2) {
                    int cx = center.optInt(0);
                    int cy = center.optInt(1);
                    JSONObject coordSafety = service.checkActionSafety(display, cx, cy);
                    if (coordSafety != null) {
                        return coordSafety;
                    }
                    JSONObject pwdSafety = service.checkPasswordSafety(display, cx, cy, "", false);
                    if (pwdSafety != null) {
                        return pwdSafety;
                    }
                    JSONObject payload = new JSONObject();
                    payload.put("action", longPress ? "longpress" : "tap");
                    payload.put("x", cx);
                    payload.put("y", cy);
                    JSONObject core = VscreenManager.input(context, display, payload);
                    DroidAccessibilityService.invalidateRequestScope();
                    return core != null ? core : Json.error("core_unreachable");
                }
            }
            return res;
        }

        if (!expectedPkg.isEmpty()) {
            JSONObject fgGuard = service.checkForegroundPackage(display, expectedPkg, x, y);
            if (fgGuard != null) {
                return fgGuard;
            }
        }
        JSONObject coordSafety = service.checkActionSafety(display, x, y);
        if (coordSafety != null) {
            return coordSafety;
        }
        JSONObject pwdSafety = service.checkPasswordSafety(display, x, y, "", false);
        if (pwdSafety != null) {
            return pwdSafety;
        }

        JSONObject l2Gate = checkL2Gate(
                service, display, opName, targetDesc, targetBounds,
                policy, dryRun, confirmToken);
        if (l2Gate != null) {
            return l2Gate;
        }

        if ("a11y".equals(anchor) && resolvedEntry != null) {
            JSONObject a11yRes = service.clickElementByRefA11y(display, resolvedEntry, longPress);
            if (a11yRes != null) {
                return a11yRes;
            }
        }

        if (display > 0) {
            JSONObject payload = new JSONObject();
            payload.put("action", longPress ? "longpress" : "tap");
            payload.put("x", x);
            payload.put("y", y);
            JSONObject core = VscreenManager.input(context, display, payload);
            DroidAccessibilityService.invalidateRequestScope();
            return core != null ? core : Json.error("core_unreachable");
        }
        return service.tap(x, y, longPress);
    }

    private static JSONObject executeInputStep(Context context, DroidAccessibilityService service,
                                               JSONObject step, int display, String policy,
                                               boolean norm, boolean dryRun, String confirmToken,
                                               int screenW, int screenH) throws Exception {
        if (!step.has("text")) {
            return Json.error("missing_text");
        }
        String text = step.optString("text", "");
        String ref = step.optString("ref", "").trim();
        String expectedPkg = step.optString("expected_package", "").trim();
        long expectedRev = step.optLong("rev", 0L);
        int x = -1;
        int y = -1;
        Rect targetBounds = null;
        String targetDesc = "";

        if (!ref.isEmpty()) {
            SnapshotCache.ResolvedRef resolved = service.resolveElementRef(
                    display, ref, expectedRev, step.optString("sig", "").trim());
            if (!resolved.ok) {
                return resolved.toErrorJson();
            }
            if (resolved.entry.password) {
                return Json.error("password_field_refused");
            }
            if (expectedPkg.isEmpty()) {
                expectedPkg = resolved.targetPackage();
            }
            x = resolved.entry.centerX;
            y = resolved.entry.centerY;
            targetBounds = resolved.entry.bounds;
            targetDesc = resolved.entry.label;
        } else {
            if (expectedPkg.isEmpty() && expectedRev > 0L) {
                expectedPkg = SnapshotCache.packageForRev(display, expectedRev);
            }
            if (step.has("x") && step.has("y")) {
                x = resolveCoord(step.optInt("x", -1), norm, screenW);
                y = resolveCoord(step.optInt("y", -1), norm, screenH);
                if (x < 0 || y < 0) {
                    return Json.error("invalid_coordinates");
                }
                DroidAccessibilityService.TargetInfo info =
                        service.resolveTargetAt(display, x, y, null);
                if (info != null) {
                    targetDesc = info.label;
                    targetBounds = info.bounds;
                }
            }
        }

        if (!expectedPkg.isEmpty()) {
            JSONObject fgGuard = service.checkForegroundPackage(
                    display, expectedPkg, (x >= 0 && y >= 0) ? x : -1, (x >= 0 && y >= 0) ? y : -1);
            if (fgGuard != null) {
                return fgGuard;
            }
        }

        if (x >= 0 && y >= 0) {
            JSONObject coordSafety = service.checkActionSafety(display, x, y);
            if (coordSafety != null) {
                return coordSafety;
            }
            JSONObject pwdSafety = service.checkPasswordSafety(display, x, y, "", false);
            if (pwdSafety != null) {
                return pwdSafety;
            }
        }

        boolean tapWanted = (x >= 0 && y >= 0) && step.optBoolean("tap", true);
        boolean clear = step.optBoolean("clear", false);
        boolean submit = step.optBoolean("submit", false);
        boolean imeLease = step.optBoolean("ime_lease", display == 0);
        boolean restoreClipboard = step.optBoolean("restore_clipboard", true);

        String l2Desc = targetDesc.isEmpty() ? text : (targetDesc + " " + text);
        JSONObject l2Gate = checkL2Gate(
                service, display, "input", l2Desc, targetBounds,
                policy, dryRun, confirmToken);
        if (l2Gate != null) {
            return l2Gate;
        }

        if (display > 0 && tapWanted) {
            JSONObject payload = new JSONObject();
            payload.put("action", "tap");
            payload.put("x", x);
            payload.put("y", y);
            JSONObject tapped = VscreenManager.input(context, display, payload);
            if (tapped == null || !tapped.optBoolean("ok", false)) {
                return tapped != null ? tapped : Json.error("core_unreachable");
            }
            service.waitForFocus(350L);
            return service.inputText(text, x, y, false, "", false, display,
                    clear, submit, imeLease, restoreClipboard);
        }
        return service.inputText(text, x, y, tapWanted, "", false, display,
                clear, submit, imeLease, restoreClipboard);
    }

    private static JSONObject executeBlindInputStep(Context context,
                                                    DroidAccessibilityService service,
                                                    JSONObject step, int display, String policy,
                                                    boolean norm, boolean dryRun,
                                                    String confirmToken, int screenW, int screenH)
            throws Exception {
        if (!step.has("text")) {
            return Json.error("missing_text");
        }
        String text = step.optString("text", "");
        String ref = step.optString("ref", "").trim();
        String expectedPkg = step.optString("expected_package", "").trim();
        long expectedRev = step.optLong("rev", 0L);
        int x = -1;
        int y = -1;
        Rect targetBounds = null;
        String targetDesc = "";
        if (!ref.isEmpty()) {
            SnapshotCache.ResolvedRef resolved = service.resolveElementRef(
                    display, ref, expectedRev, step.optString("sig", "").trim());
            if (!resolved.ok) {
                return resolved.toErrorJson();
            }
            if (resolved.entry.password) {
                return Json.error("password_field_refused");
            }
            if (expectedPkg.isEmpty()) {
                expectedPkg = resolved.targetPackage();
            }
            x = resolved.entry.centerX;
            y = resolved.entry.centerY;
            targetBounds = resolved.entry.bounds;
            targetDesc = resolved.entry.label;
        } else {
            if (expectedPkg.isEmpty() && expectedRev > 0L) {
                expectedPkg = SnapshotCache.packageForRev(display, expectedRev);
            }
            if (step.has("x") && step.has("y")) {
                x = resolveCoord(step.optInt("x", -1), norm, screenW);
                y = resolveCoord(step.optInt("y", -1), norm, screenH);
                if (x < 0 || y < 0) {
                    return Json.error("invalid_coordinates");
                }
            }
        }

        if (!expectedPkg.isEmpty()) {
            JSONObject fgGuard = service.checkForegroundPackage(
                    display, expectedPkg, (x >= 0 && y >= 0) ? x : -1, (x >= 0 && y >= 0) ? y : -1);
            if (fgGuard != null) {
                return fgGuard;
            }
        }

        if (x >= 0 && y >= 0) {
            JSONObject coordSafety = service.checkActionSafety(display, x, y);
            if (coordSafety != null) {
                return coordSafety;
            }
            JSONObject pwdSafety = service.checkPasswordSafety(display, x, y, "", false);
            if (pwdSafety != null) {
                return pwdSafety;
            }
            if (targetDesc.isEmpty() || targetBounds == null) {
                DroidAccessibilityService.TargetInfo info =
                        service.resolveTargetAt(display, x, y, null);
                if (info != null) {
                    if (info.password) {
                        return Json.error("password_field_refused");
                    }
                    if (targetDesc.isEmpty()) {
                        targetDesc = info.label;
                    }
                    if (targetBounds == null) {
                        targetBounds = info.bounds;
                    }
                }
            }
        }
        boolean tapWanted = (x >= 0 && y >= 0) && step.optBoolean("tap", true);
        boolean submit = step.optBoolean("submit", false);
        boolean restoreClipboard = step.optBoolean("restore_clipboard", true);

        JSONObject l2Gate = checkL2Gate(
                service, display, "blind_input",
                targetDesc.isEmpty() ? text : (targetDesc + " " + text),
                targetBounds, policy, dryRun, confirmToken);
        if (l2Gate != null) {
            return l2Gate;
        }

        return service.blindInput(text, x, y, tapWanted, submit, restoreClipboard, display);
    }

    private static JSONObject executeSwipeStep(Context context, DroidAccessibilityService service,
                                               JSONObject step, int display, String policy,
                                               boolean norm, boolean dryRun, String confirmToken,
                                               int screenW, int screenH) throws Exception {
        int x1 = resolveCoord(step.optInt("x1", -1), norm, screenW);
        int y1 = resolveCoord(step.optInt("y1", -1), norm, screenH);
        int x2 = resolveCoord(step.optInt("x2", -1), norm, screenW);
        int y2 = resolveCoord(step.optInt("y2", -1), norm, screenH);
        if (x1 < 0 || y1 < 0 || x2 < 0 || y2 < 0) {
            return Json.error("invalid_coordinates");
        }
        int duration = Math.max(50, Math.min(step.optInt("duration", 300), 3000));
        float curve = (float) step.optDouble("curve", 0.0);

        String expectedPkg = step.optString("expected_package", "").trim();
        long expectedRev = step.optLong("rev", 0L);
        if (expectedPkg.isEmpty() && expectedRev > 0L) {
            expectedPkg = SnapshotCache.packageForRev(display, expectedRev);
        }
        if (!expectedPkg.isEmpty()) {
            JSONObject fgGuard = service.checkForegroundPackage(display, expectedPkg, x1, y1);
            if (fgGuard != null) {
                return fgGuard;
            }
        }
        JSONObject s1 = service.checkActionSafety(display, x1, y1);
        if (s1 != null) {
            return s1;
        }
        JSONObject s2 = service.checkActionSafety(display, x2, y2);
        if (s2 != null) {
            return s2;
        }

        JSONObject l2Gate = checkL2Gate(
                service, display, "swipe", "",
                new Rect(Math.min(x1, x2), Math.min(y1, y2), Math.max(x1, x2), Math.max(y1, y2)),
                policy, dryRun, confirmToken);
        if (l2Gate != null) {
            return l2Gate;
        }

        if (display > 0) {
            JSONObject payload = new JSONObject();
            payload.put("action", "swipe");
            payload.put("x1", x1);
            payload.put("y1", y1);
            payload.put("x2", x2);
            payload.put("y2", y2);
            payload.put("duration", duration);
            if (Math.abs(curve) > 0.5f) {
                payload.put("curve", curve);
            }
            JSONObject core = VscreenManager.input(context, display, payload);
            DroidAccessibilityService.invalidateRequestScope();
            return core != null ? core : Json.error("core_unreachable");
        }
        return service.swipe(x1, y1, x2, y2, duration, curve, false, 0f, 0f);
    }

    private static JSONObject executeScrollStep(Context context, DroidAccessibilityService service,
                                                JSONObject step, int display, String policy,
                                                boolean dryRun, String confirmToken,
                                                int screenW, int screenH) throws Exception {
        String direction = step.optString("direction", "down").trim().toLowerCase(Locale.ROOT);
        if (direction.isEmpty()) {
            direction = "down";
        }
        if (!DroidAccessibilityService.isValidScrollDirection(direction)) {
            JSONObject err = Json.error("invalid_parameter");
            err.put("parameter", "direction");
            return err;
        }
        float distance = (float) step.optDouble("distance", 0.65);
        distance = Math.max(0.15f, Math.min(distance, 0.90f));
        int duration = Math.max(80, Math.min(step.optInt("duration", 280), 2000));
        String ref = step.optString("ref", "").trim();
        long expectedRev = step.optLong("rev", 0L);
        String expectedSig = step.optString("sig", "").trim();
        String expectedPkg = step.optString("expected_package", "").trim();
        boolean vertical = "down".equals(direction) || "up".equals(direction);

        SnapshotCache.SnapshotEntry refEntry = null;
        if (!ref.isEmpty()) {
            SnapshotCache.ResolvedRef resolved =
                    service.resolveElementRef(display, ref, expectedRev, expectedSig);
            if (!resolved.ok) {
                return resolved.toErrorJson();
            }
            refEntry = resolved.entry;
            if (expectedPkg.isEmpty()) {
                expectedPkg = resolved.targetPackage();
            }
        } else if (expectedPkg.isEmpty() && expectedRev > 0L) {
            expectedPkg = SnapshotCache.packageForRev(display, expectedRev);
        }

        SnapshotCache.SnapshotEntry containerEntry = SnapshotCache.findScrollContainer(
                display, refEntry, vertical, screenW, screenH);
        Rect containerBounds = containerEntry != null ? containerEntry.bounds : null;
        int[] swipePts = DroidAccessibilityService.computeScrollSwipe(
                containerBounds, direction, distance, screenW, screenH);
        int x1 = swipePts[0];
        int y1 = swipePts[1];
        int x2 = swipePts[2];
        int y2 = swipePts[3];
        Rect effectiveRect = new Rect(swipePts[4], swipePts[5], swipePts[6], swipePts[7]);

        if (!expectedPkg.isEmpty()) {
            JSONObject fgGuard = service.checkForegroundPackage(display, expectedPkg, x1, y1);
            if (fgGuard != null) {
                return fgGuard;
            }
        }
        JSONObject s1 = service.checkActionSafety(display, x1, y1);
        if (s1 != null) {
            return s1;
        }
        JSONObject s2 = service.checkActionSafety(display, x2, y2);
        if (s2 != null) {
            return s2;
        }
        JSONObject l2Gate = checkL2Gate(
                service, display, "scroll", containerEntry != null ? containerEntry.label : "",
                effectiveRect, policy, dryRun, confirmToken);
        if (l2Gate != null) {
            return l2Gate;
        }

        JSONObject result;
        if (display > 0) {
            JSONObject payload = new JSONObject();
            payload.put("action", "swipe");
            payload.put("x1", x1);
            payload.put("y1", y1);
            payload.put("x2", x2);
            payload.put("y2", y2);
            payload.put("duration", duration);
            result = VscreenManager.input(context, display, payload);
            DroidAccessibilityService.invalidateRequestScope();
            if (result == null) {
                return Json.error("core_unreachable");
            }
        } else {
            result = service.swipe(x1, y1, x2, y2, duration, 0f, false, 0f, 0f);
        }
        if (result.optBoolean("ok", false)) {
            result.put("direction", direction);
            result.put("distance", distance);
            result.put("from", new JSONArray().put(x1).put(y1));
            result.put("to", new JSONArray().put(x2).put(y2));
            if (containerEntry != null && !containerEntry.ref.isEmpty()) {
                result.put("container_ref", containerEntry.ref);
            }
        }
        return result;
    }

    private static JSONObject executePinchStep(Context context, DroidAccessibilityService service,
                                               JSONObject step, int display, String policy,
                                               boolean norm, boolean dryRun, String confirmToken,
                                               int screenW, int screenH) throws Exception {
        int cx = resolveCoord(step.optInt("cx", screenW / 2), norm, screenW);
        int cy = resolveCoord(step.optInt("cy", screenH / 2), norm, screenH);
        if (cx < 0 || cy < 0) {
            return Json.error("invalid_coordinates");
        }
        float scale = (float) step.optDouble("scale", 0.0);
        int startDist = step.optInt("start_dist", -1);
        int endDist = step.optInt("end_dist", -1);
        if (startDist <= 0 || endDist <= 0) {
            if (scale > 0f) {
                if (scale >= 1.0f) {
                    startDist = 100;
                    endDist = Math.min(800, Math.round(100f * scale));
                } else {
                    startDist = 300;
                    endDist = Math.max(20, Math.round(300f * scale));
                }
            } else {
                startDist = 120;
                endDist = 260;
            }
        }
        float angle = (float) step.optDouble("angle", 0.0);
        long duration = Math.max(80L, Math.min(step.optLong("duration", 300L), 3000L));

        String expectedPkg = step.optString("expected_package", "").trim();
        long expectedRev = step.optLong("rev", 0L);
        if (expectedPkg.isEmpty() && expectedRev > 0L) {
            expectedPkg = SnapshotCache.packageForRev(display, expectedRev);
        }
        if (!expectedPkg.isEmpty()) {
            JSONObject fgGuard = service.checkForegroundPackage(display, expectedPkg, cx, cy);
            if (fgGuard != null) {
                return fgGuard;
            }
        }
        JSONObject safety = service.checkActionSafety(display, cx, cy);
        if (safety != null) {
            return safety;
        }
        JSONObject l2Gate = checkL2Gate(
                service, display, "pinch", "",
                new Rect(Math.max(0, cx - 40), Math.max(0, cy - 40), cx + 40, cy + 40),
                policy, dryRun, confirmToken);
        if (l2Gate != null) {
            return l2Gate;
        }

        if (display > 0) {
            JSONObject payload = new JSONObject();
            payload.put("action", "pinch");
            payload.put("cx", cx);
            payload.put("cy", cy);
            payload.put("start_dist", startDist);
            payload.put("end_dist", endDist);
            payload.put("angle", angle);
            payload.put("duration", duration);
            JSONObject core = VscreenManager.input(context, display, payload);
            DroidAccessibilityService.invalidateRequestScope();
            return core != null ? core : Json.error("core_unreachable");
        }
        return service.pinch(cx, cy, startDist, endDist, angle, duration);
    }

    private static JSONObject executeDragStep(Context context, DroidAccessibilityService service,
                                              JSONObject step, int display, String policy,
                                              boolean norm, boolean dryRun, String confirmToken,
                                              int screenW, int screenH) throws Exception {
        int x1 = resolveCoord(step.optInt("x1", -1), norm, screenW);
        int y1 = resolveCoord(step.optInt("y1", -1), norm, screenH);
        int x2 = resolveCoord(step.optInt("x2", -1), norm, screenW);
        int y2 = resolveCoord(step.optInt("y2", -1), norm, screenH);
        if (x1 < 0 || y1 < 0 || x2 < 0 || y2 < 0) {
            return Json.error("invalid_coordinates");
        }
        long holdStart = step.optLong("hold_start", 300L);
        long dwellEnd = step.optLong("dwell_end", 150L);
        long duration = step.optLong("duration", 500L);

        String expectedPkg = step.optString("expected_package", "").trim();
        long expectedRev = step.optLong("rev", 0L);
        if (expectedPkg.isEmpty() && expectedRev > 0L) {
            expectedPkg = SnapshotCache.packageForRev(display, expectedRev);
        }
        if (!expectedPkg.isEmpty()) {
            JSONObject fgGuard = service.checkForegroundPackage(display, expectedPkg, x1, y1);
            if (fgGuard != null) {
                return fgGuard;
            }
        }
        JSONObject s1 = service.checkActionSafety(display, x1, y1);
        if (s1 != null) {
            return s1;
        }
        JSONObject s2 = service.checkActionSafety(display, x2, y2);
        if (s2 != null) {
            return s2;
        }
        JSONObject l2Gate = checkL2Gate(
                service, display, "drag", "",
                new Rect(Math.min(x1, x2), Math.min(y1, y2), Math.max(x1, x2), Math.max(y1, y2)),
                policy, dryRun, confirmToken);
        if (l2Gate != null) {
            return l2Gate;
        }

        if (display > 0) {
            JSONObject payload = new JSONObject();
            payload.put("action", "drag");
            payload.put("x1", x1);
            payload.put("y1", y1);
            payload.put("x2", x2);
            payload.put("y2", y2);
            payload.put("hold_start", holdStart);
            payload.put("dwell_end", dwellEnd);
            payload.put("duration", duration);
            JSONObject core = VscreenManager.input(context, display, payload);
            DroidAccessibilityService.invalidateRequestScope();
            return core != null ? core : Json.error("core_unreachable");
        }
        return service.drag(x1, y1, x2, y2, holdStart, dwellEnd, duration);
    }

    private static JSONObject executeKeyStep(Context context, DroidAccessibilityService service,
                                             JSONObject step, int display, String policy,
                                             boolean dryRun, String confirmToken)
            throws Exception {
        String key = step.optString("key", "").trim();
        if (key.isEmpty()) {
            key = step.optString("name", "").trim();
        }
        if (key.isEmpty()) {
            return Json.error("missing_key");
        }
        if (!ProtectedPackages.isKeyAllowedOnProtected(key)) {
            JSONObject safety = service.checkActionSafety(display, -1, -1);
            if (safety != null) {
                return safety;
            }
        }
        JSONObject l2Gate = checkL2Gate(
                service, display, "key", key, null, policy, dryRun, confirmToken);
        if (l2Gate != null) {
            return l2Gate;
        }
        int meta = step.optInt("meta_state", step.optInt("meta", 0));
        if (display > 0) {
            JSONObject payload = new JSONObject();
            payload.put("action", "key");
            payload.put("key", key);
            if (meta != 0) {
                payload.put("meta_state", meta);
            }
            JSONObject core = VscreenManager.input(context, display, payload);
            DroidAccessibilityService.invalidateRequestScope();
            return core != null ? core : Json.error("core_unreachable");
        }
        if (isGlobalAccessibilityKey(key) && meta == 0) {
            return service.globalKey(key);
        }
        JSONObject payload = new JSONObject();
        payload.put("action", "key");
        payload.put("key", key);
        if (meta != 0) {
            payload.put("meta_state", meta);
        }
        JSONObject core = VscreenManager.input(context, 0, payload);
        DroidAccessibilityService.invalidateRequestScope();
        if (core == null) {
            return Json.error("vscreen_core_required");
        }
        return core;
    }

    private static JSONObject executeWaitStep(DroidAccessibilityService service, JSONObject step,
                                              boolean gone, int display) throws JSONException {
        String text = step.optString("text", "").trim();
        String desc = step.optString("desc", "").trim();
        String pkg = step.optString("package", "").trim();
        boolean stable = step.optBoolean("stable", false);
        long stableMs = step.optLong("stable_ms", 400L);
        String any = step.optString("any", "").trim();
        boolean exact = step.optBoolean("exact", false);
        long timeoutMs = step.optLong("timeout_ms", 10000L);
        boolean effectiveGone = gone || step.optBoolean("gone", false);
        return service.waitForCondition(
                text, desc, effectiveGone, pkg, stable, stableMs, any, exact, display, timeoutMs);
    }

    private static JSONObject executeScrollToStep(Context context, DroidAccessibilityService service,
                                                  JSONObject step, int display,
                                                  int screenW, int screenH) throws Exception {
        String text = step.optString("text", "").trim();
        String desc = step.optString("desc", "").trim();
        String query = !text.isEmpty() ? text : desc;
        if (query.isEmpty()) {
            return Json.error("missing_text");
        }
        boolean exact = step.optBoolean("exact", false);
        String direction = step.optString("direction", "down").trim().toLowerCase(Locale.ROOT);
        if (direction.isEmpty()) {
            direction = "down";
        }
        if (!DroidAccessibilityService.isValidScrollDirection(direction)) {
            JSONObject err = Json.error("invalid_parameter");
            err.put("parameter", "direction");
            return err;
        }
        int rawMax = step.has("max_scrolls")
                ? step.optInt("max_scrolls", 5)
                : step.optInt("max_swipes", 5);
        int maxScrolls = Math.max(1, Math.min(rawMax, 15));
        int duration = Math.max(80, Math.min(step.optInt("duration", 350), 1500));
        float distance = (float) step.optDouble("distance", 0.65);
        boolean vertical = "down".equals(direction) || "up".equals(direction);

        String ref = step.optString("ref", "").trim();
        long expectedRev = step.optLong("rev", 0L);
        String expectedPkg = step.optString("expected_package", "").trim();
        SnapshotCache.SnapshotEntry refEntry = null;
        if (!ref.isEmpty()) {
            SnapshotCache.ResolvedRef resolved = service.resolveElementRef(
                    display, ref, expectedRev, step.optString("sig", "").trim());
            if (!resolved.ok) {
                return resolved.toErrorJson();
            }
            refEntry = resolved.entry;
            if (expectedPkg.isEmpty()) {
                expectedPkg = resolved.targetPackage();
            }
        } else if (expectedPkg.isEmpty() && expectedRev > 0L) {
            expectedPkg = SnapshotCache.packageForRev(display, expectedRev);
        }
        SnapshotCache.SnapshotEntry containerEntry = SnapshotCache.findScrollContainer(
                display, refEntry, vertical, screenW, screenH);
        int[] swipePts = DroidAccessibilityService.computeScrollSwipe(
                containerEntry != null ? containerEntry.bounds : null,
                direction, distance, screenW, screenH);
        int x1 = swipePts[0];
        int y1 = swipePts[1];
        int x2 = swipePts[2];
        int y2 = swipePts[3];

        String prevFingerprint = "";
        for (int s = 0; s <= maxScrolls; s++) {
            if (SafetyPolicy.isKillSwitchActive()) {
                return Json.error("kill_switch_active");
            }
            if (!expectedPkg.isEmpty()) {
                JSONObject fgGuard = service.checkForegroundPackage(display, expectedPkg, x1, y1);
                if (fgGuard != null) {
                    return fgGuard;
                }
            }
            JSONObject safety = service.checkActionSafety(display, x1, y1);
            if (safety != null) {
                SnapshotCache.clear(display);
                return safety;
            }
            JSONObject safety2 = service.checkActionSafety(display, x2, y2);
            if (safety2 != null) {
                SnapshotCache.clear(display);
                return safety2;
            }
            DroidAccessibilityService.invalidateRequestScope();
            JSONObject found = service.find(query, exact, 5, "", false, display);
            if (found.optBoolean("ok", false) && found.optInt("count", 0) > 0) {
                JSONObject ok = Json.ok();
                ok.put("scrolls", s);
                ok.put("query", query);
                ok.put("matches", found.optJSONArray("matches"));
                return ok;
            }
            String err = found.optString("error", "");
            if ("protected_package_blocked".equals(err)) {
                return found;
            }

            if (s == maxScrolls) {
                break;
            }

            String curFingerprint = computeScreenFingerprint(context, service, display);
            if (s > 0 && !curFingerprint.isEmpty() && curFingerprint.equals(prevFingerprint)) {
                JSONObject bottom = Json.error("bottom_reached");
                bottom.put("bottom_reached", true);
                bottom.put("scrolls", s);
                bottom.put("query", query);
                return bottom;
            }
            prevFingerprint = curFingerprint;

            if (display > 0) {
                JSONObject payload = new JSONObject();
                payload.put("action", "swipe");
                payload.put("x1", x1);
                payload.put("y1", y1);
                payload.put("x2", x2);
                payload.put("y2", y2);
                payload.put("duration", duration);
                JSONObject core = VscreenManager.input(context, display, payload);
                if (core == null || !core.optBoolean("ok", false)) {
                    return core != null ? core : Json.error("core_unreachable");
                }
            } else {
                JSONObject swiped = service.swipe(x1, y1, x2, y2, duration);
                if (!swiped.optBoolean("ok", false)) {
                    return swiped;
                }
            }
            service.waitForSettle(display, 180L, 600L);
            DroidAccessibilityService.invalidateRequestScope();
        }

        JSONObject notFound = Json.error("scroll_target_not_found");
        notFound.put("query", query);
        notFound.put("scrolls", maxScrolls);
        return notFound;
    }

    private static String computeScreenFingerprint(Context context,
                                                   DroidAccessibilityService service,
                                                   int display) {
        DroidAccessibilityService.CompactSnapshotOutcome outcome =
                service.collectCompactSnapshot(display, "", false, false, 200, 32);
        String treePart = "";
        int actionableCount = 0;
        if (outcome.ok() && outcome.snapshot != null) {
            actionableCount = outcome.snapshot.actionableCount;
            String text = outcome.snapshot.compactText == null ? "" : outcome.snapshot.compactText;
            treePart = outcome.snapshot.packageName + "|" + outcome.snapshot.nodes.size()
                    + "|" + Integer.toHexString(text.hashCode());
        }
        if (actionableCount >= 3 && !treePart.isEmpty()) {
            return "T:" + treePart;
        }
        // 树过稀疏时补充 64-bit dHash 做真触底检测
        String dhash = "";
        Bitmap bmp = null;
        try {
            if (service.checkScreenshotSafety(display) == null) {
                if (display == 0) {
                    bmp = service.takeScreenshotBitmap();
                } else {
                    VscreenManager.CoreResponse resp = VscreenManager.request(
                            context, display, "GET", "/snapshot?format=png", null, 5000);
                    if (resp != null && resp.code == 200 && resp.body.length > 0) {
                        bmp = BitmapFactory.decodeByteArray(resp.body, 0, resp.body.length);
                    }
                }
                if (bmp != null) {
                    dhash = ScreenAnnotator.computeDHash(bmp);
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (bmp != null && !bmp.isRecycled()) {
                bmp.recycle();
            }
        }
        return "T:" + treePart + "|H:" + dhash;
    }

    private static JSONObject executeDismissIfStep(Context context, DroidAccessibilityService service,
                                                   JSONObject step, int display) throws Exception {
        JSONArray textsArr = step.optJSONArray("texts");
        if (textsArr == null || textsArr.length() == 0) {
            String single = step.optString("text", "").trim();
            if (single.isEmpty()) {
                return Json.error("missing_texts");
            }
            textsArr = new JSONArray().put(single);
        }
        boolean exact = step.optBoolean("exact", false);

        // 严格非承诺性白名单校验（拒绝任何确认/购买/授权/同意等危险文本）
        for (int i = 0; i < textsArr.length(); i++) {
            String candidate = textsArr.optString(i, "").trim();
            if (candidate.isEmpty()) {
                continue;
            }
            if (!DISMISS_WHITELIST.contains(candidate.toLowerCase(Locale.ROOT))) {
                JSONObject err = Json.error("dismiss_text_not_allowed");
                err.put("disallowed_text", candidate);
                return err;
            }
        }

        for (int i = 0; i < textsArr.length(); i++) {
            String candidate = textsArr.optString(i, "").trim();
            if (candidate.isEmpty()) {
                continue;
            }
            JSONObject found = service.find(candidate, exact, 3, "", false, display);
            if ("protected_package_blocked".equals(found.optString("error"))) {
                return found;
            }
            if (!found.optBoolean("ok", false) || found.optInt("count", 0) <= 0) {
                continue;
            }
            JSONObject tapRes = service.tapByText(candidate, exact, 0, false, "", false, display);
            if (!tapRes.optBoolean("ok", false) && display > 0
                    && "gesture_requires_core".equals(tapRes.optString("error"))) {
                JSONArray center = tapRes.optJSONArray("center");
                if (center != null && center.length() >= 2) {
                    int cx = center.optInt(0);
                    int cy = center.optInt(1);
                    JSONObject pwdSafety = service.checkPasswordSafety(display, cx, cy, "", false);
                    if (pwdSafety != null) {
                        return pwdSafety;
                    }
                    JSONObject payload = new JSONObject();
                    payload.put("action", "tap");
                    payload.put("x", cx);
                    payload.put("y", cy);
                    tapRes = VscreenManager.input(context, display, payload);
                    DroidAccessibilityService.invalidateRequestScope();
                }
            }
            if (tapRes != null && tapRes.optBoolean("ok", false)) {
                JSONObject ok = Json.ok();
                ok.put("dismissed", true);
                ok.put("text", candidate);
                return ok;
            }
            return tapRes != null ? tapRes : Json.error("dismiss_failed");
        }

        JSONObject ok = Json.ok();
        ok.put("dismissed", false);
        return ok;
    }

    private static JSONObject executeAssertStep(DroidAccessibilityService service,
                                                JSONObject step, int display) throws Exception {
        String expectedPkg = step.optString("package", "").trim();
        String expectedText = step.optString("text", "").trim();
        if (expectedText.isEmpty()) {
            expectedText = step.optString("desc", "").trim();
        }
        boolean gone = step.optBoolean("gone", false);
        boolean exact = step.optBoolean("exact", false);
        if (expectedPkg.isEmpty() && expectedText.isEmpty()) {
            return Json.error("missing_assert_condition");
        }

        if (!expectedPkg.isEmpty()) {
            JSONObject cur = service.currentWindow(display);
            if ("protected_package_blocked".equals(cur.optString("error"))) {
                return cur;
            }
            String actualPkg = cur.optString("package", "");
            boolean pkgMatches = cur.optBoolean("ok", false) && expectedPkg.equals(actualPkg);
            if (gone ? pkgMatches : !pkgMatches) {
                JSONObject err = Json.error("assertion_failed");
                err.put("condition", "package");
                err.put("expected_package", expectedPkg);
                err.put("actual_package", actualPkg);
                err.put("gone", gone);
                return err;
            }
        }

        if (!expectedText.isEmpty()) {
            JSONObject found = service.find(expectedText, exact, 3, "", false, display);
            if ("protected_package_blocked".equals(found.optString("error"))) {
                return found;
            }
            boolean exists = found.optBoolean("ok", false) && found.optInt("count", 0) > 0;
            if (gone ? exists : !exists) {
                JSONObject err = Json.error("assertion_failed");
                err.put("condition", gone ? "gone" : "text");
                err.put("query", expectedText);
                err.put("gone", gone);
                return err;
            }
        }

        JSONObject ok = Json.ok();
        ok.put("asserted", true);
        return ok;
    }

    private static JSONObject checkL2Gate(DroidAccessibilityService service, int display,
                                          String action, String targetDesc, Rect targetBounds,
                                          String policy, boolean dryRun, String confirmToken) {
        boolean needPreview = dryRun
                || ("safe".equals(policy)
                        && (SafetyPolicy.isL2HighRiskText(targetDesc)
                                || SafetyPolicy.isL2HighRiskText(action)));
        if (!needPreview) {
            return null;
        }
        int[] screenDims = WindowCollector.screenSize(service, display);
        int screenW = screenDims[0];
        int screenH = screenDims[1];
        Bitmap previewBmp = null;
        try {
            if (service.checkScreenshotSafety(display) == null) {
                if (display == 0) {
                    previewBmp = service.takeScreenshotBitmap();
                } else {
                    VscreenManager.CoreResponse resp = VscreenManager.request(
                            service, display, "GET",
                            "/snapshot?format=jpg&quality=65&max=768", null, 5000);
                    if (resp != null && resp.code == 200 && resp.body.length > 0) {
                        screenW = parsePositiveInt(resp.header("x-droidhand-screen-width"), screenW);
                        screenH = parsePositiveInt(resp.header("x-droidhand-screen-height"), screenH);
                        previewBmp = BitmapFactory.decodeByteArray(
                                resp.body, 0, resp.body.length);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            return SafetyPolicy.checkOrCreateConfirmation(
                    previewBmp, targetBounds, screenW, screenH, display, action, targetDesc,
                    policy, dryRun, confirmToken);
        } finally {
            if (previewBmp != null && !previewBmp.isRecycled()) {
                previewBmp.recycle();
            }
        }
    }

    private static int parsePositiveInt(String val, int fallback) {
        if (val == null || val.isEmpty()) {
            return fallback;
        }
        try {
            int parsed = Integer.parseInt(val.trim());
            return parsed > 0 ? parsed : fallback;
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static int resolveCoord(int raw, boolean norm, int screenDim) {
        if (raw < 0) {
            return -1;
        }
        if (!norm) {
            return raw;
        }
        if (raw > 1000) {
            return -1;
        }
        if (screenDim <= 1) {
            return 0;
        }
        return Math.round((raw * (screenDim - 1)) / 1000.0f);
    }

    private static boolean isGlobalAccessibilityKey(String key) {
        String k = key.toLowerCase(Locale.ROOT);
        return "back".equals(k) || "home".equals(k) || "recents".equals(k)
                || "recent".equals(k) || "notifications".equals(k)
                || "notification".equals(k) || "quick_settings".equals(k)
                || "quicksettings".equals(k) || "power".equals(k)
                || "power_dialog".equals(k) || "lock".equals(k)
                || "lock_screen".equals(k);
    }
}
