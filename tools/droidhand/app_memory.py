#!/usr/bin/env python3
"""DroidHand 本地隐私隔离的应用记忆存储（app_memory.json）。

特性：
- 仅持久化非受保护、非宿主应用的结构化导航提示（profile、whitelisted deeplinks、
  versionCode 绑定的自愈配方 recipes、skip_texts、hints）。
- 受保护包（支付/银行/2FA/密码/系统授权，含 keepass2android.*）与宿主包
  （ha.chi.neo / ha.chi.codnexture / ha.chi.mia / cc.codroid / cc.fork.v4 / com.local.droidhand / com.android.systemui）
  严格静默跳过并返回空结果。
- 严禁存储任何用户输入文本、密码、OTP/验证码、Token 或确认令牌。
- 使用 fcntl.flock + 0o600 临时文件 + os.replace 保证并发安全与私有权限。
"""

import contextlib
import fcntl
import json
import os
import re
import tempfile
import threading
import time

SCHEMA_VERSION = 1

_INITIAL_DEFAULT_PATH = os.path.join(
    os.path.expanduser("~"), ".config", "droidhand", "app_memory.json"
)
APP_MEMORY_PATH = os.environ.get("DROIDHAND_APP_MEMORY") or _INITIAL_DEFAULT_PATH

COMPANION_HOST_PACKAGES = frozenset({"ha.chi.neo", "ha.chi.codnexture"})
HOST_PACKAGES = frozenset({
    "ha.chi.neo",
    "ha.chi.codnexture",
    "ha.chi.mia",
    "cc.codroid",
    "cc.fork.v4",
})
SYSTEM_BLOCKED_PACKAGES = frozenset({"com.local.droidhand", "com.android.systemui"})
PROTECTED_PACKAGES = frozenset({
    # 系统权限、安装包确认、凭据与 VPN 授权框
    "com.android.permissioncontroller", "com.google.android.permissioncontroller",
    "com.android.packageinstaller", "com.google.android.packageinstaller", "com.miui.packageinstaller",
    "com.miui.securitycenter", "com.oplus.appdetail", "com.vivo.permissionmanager", "com.huawei.systemmanager",
    "com.android.vpndialogs", "com.android.credentialmanager", "com.android.keychain",
    # 支付与数字钱包
    "com.eg.android.AlipayGphone", "com.unionpay", "com.paypal.android.p2pmobile",
    "com.google.android.apps.walletnfcrel", "com.mipay.wallet", "com.huawei.wallet",
    "com.finshell.wallet", "com.nearme.atlas", "com.vivo.wallet",
    # 手机银行与金融客户端
    "com.icbc", "com.chinamworld.main", "com.chinamworld.bocmbci", "com.android.bankabc",
    "com.bankcomm.Bankcomm", "cmb.pb", "com.yitong.mbank.psbc", "com.ecitic.bank.mobile",
    "cn.com.spdb.mobilebank.per", "cn.com.cmbc.newmbank", "com.cebbank.mobile.cemb",
    "com.pingan.paces.ccms", "com.cib.cibmb", "com.hxb.mobile.client",
    "com.webank.wemoney", "com.mybank.android.phone", "hk.com.hsbc.hsbchkmobilebanking", "com.chase.sig.android",
    # 2FA 动态口令与密码管理器
    "com.google.android.apps.authenticator2", "com.azure.authenticator", "com.duosecurity.duomobile",
    "com.authy.authy", "com.beemdevelopment.aegis", "org.fedorahosted.freeotp", "org.fedorahosted.freeotpplus",
    "me.jmh.authenticatorpro", "com.twofasapp",
    "com.x8bit.bitwarden", "com.agilebits.onepassword", "com.dashlane", "com.lastpass.lpandroid",
    "proton.android.pass", "com.kunzisoft.keepass.free", "com.kunzisoft.keepass.libre",
})

_SECRET_FIELD_NAMES = frozenset({
    "text", "password", "passcode", "pin", "otp", "secret", "token",
    "confirm_token", "lease_token", "core_id", "bearer",
    "x-droidhand-token", "x-droidhand-vscreen", "x-droidhand-lease",
})
_SENSITIVE_TEXT_RE = re.compile(
    r"(?i)(?:\b(?:token|confirm_token|core_id|password|passcode|otp|2fa|secret)\s*[:=]\s*\S+"
    r"|\bBearer\s+\S+"
    r"|(?:验证码|校验码|动态码|安全码|动态口令|一次性密码|支付密码).{0,16}\d{4,8})"
)
_BLOCKED_URI_PREFIXES = ("file://", "content://com.local.droidhand")

_MEM_THREAD_LOCK = threading.RLock()
_MEM_LOCK_LOCAL = threading.local()


def _resolve_path(path=None) -> str:
    if path:
        return os.path.expanduser(str(path))
    env = os.environ.get("DROIDHAND_APP_MEMORY")
    if env:
        return os.path.expanduser(env)
    return os.path.expanduser(APP_MEMORY_PATH)


def _allow_companion_hosts() -> bool:
    return os.environ.get("DROIDHAND_ALLOW_COMPANION_HOSTS", "").strip() == "1"


def is_protected_or_host(pkg: str) -> bool:
    if not isinstance(pkg, str):
        return False
    cleaned = pkg.strip()
    if not cleaned:
        return False
    is_host = cleaned in HOST_PACKAGES and not (
        _allow_companion_hosts() and cleaned in COMPANION_HOST_PACKAGES
    )
    return (
        cleaned in PROTECTED_PACKAGES
        or cleaned.startswith("keepass2android.")
        or is_host
        or cleaned in SYSTEM_BLOCKED_PACKAGES
    )


def _is_blocked_pkg_or_empty(pkg: str) -> bool:
    return not isinstance(pkg, str) or not pkg.strip() or is_protected_or_host(pkg)


def _contains_sensitive_text(value: str) -> bool:
    return bool(isinstance(value, str) and _SENSITIVE_TEXT_RE.search(value))


def _sanitize_steps(steps) -> list:
    if not isinstance(steps, list):
        return []
    cleaned = []
    for raw in steps:
        if not isinstance(raw, dict):
            continue
        op = str(raw.get("op") or "").strip().lower()
        item = {}
        for k, v in raw.items():
            kl = str(k).lower()
            if kl in _SECRET_FIELD_NAMES:
                # 严禁保留用户输入文本、密码、OTP、token 等敏感字段
                if kl == "text" and op not in ("input", "blind_input", "notifications_reply"):
                    if not raw.get("password") and not _contains_sensitive_text(str(v)):
                        item[k] = v
                continue
            if kl == "password" and v:
                continue
            if isinstance(v, str) and _contains_sensitive_text(v):
                continue
            item[k] = v
        if item:
            cleaned.append(item)
    return cleaned


def _sanitize_deeplinks(deeplinks) -> list:
    if not isinstance(deeplinks, list):
        return []
    result = []
    seen = set()
    for entry in deeplinks:
        if not isinstance(entry, dict):
            continue
        uri = str(entry.get("uri") or "").strip()
        label = str(entry.get("label") or "").strip()
        if not uri:
            continue
        low = uri.lower()
        if any(low.startswith(prefix) for prefix in _BLOCKED_URI_PREFIXES):
            continue
        if _contains_sensitive_text(uri) or _contains_sensitive_text(label):
            continue
        if uri in seen:
            continue
        seen.add(uri)
        result.append({"label": label[:80], "uri": uri[:512]})
    return result


def _sanitize_str_list(items, max_items: int = 32, max_len: int = 160) -> list:
    if not isinstance(items, list):
        return []
    result = []
    seen = set()
    for item in items:
        if not isinstance(item, str):
            continue
        val = item.strip()
        if not val or len(val) > max_len or _contains_sensitive_text(val):
            continue
        if val not in seen:
            seen.add(val)
            result.append(val)
        if len(result) >= max_items:
            break
    return result


def _sanitize_app_entry(entry) -> dict:
    if not isinstance(entry, dict):
        return {}
    out = {}
    if isinstance(entry.get("profile"), str) and entry["profile"].strip():
        out["profile"] = entry["profile"].strip()[:64]
    try:
        vc = int(entry.get("version_code") or 0)
    except (TypeError, ValueError):
        vc = 0
    if vc > 0:
        out["version_code"] = vc
    deeplinks = _sanitize_deeplinks(entry.get("deeplinks"))
    if deeplinks:
        out["deeplinks"] = deeplinks
    recipes_in = entry.get("recipes")
    if isinstance(recipes_in, dict):
        recipes_out = {}
        for task, rec in recipes_in.items():
            if not isinstance(task, str) or not task.strip() or not isinstance(rec, dict):
                continue
            steps = _sanitize_steps(rec.get("steps"))
            if not steps:
                continue
            try:
                rvc = int(rec.get("version_code") or 0)
            except (TypeError, ValueError):
                rvc = 0
            try:
                updated_at = int(rec.get("updated_at") or 0)
            except (TypeError, ValueError):
                updated_at = 0
            recipes_out[task.strip()[:120]] = {
                "version_code": rvc,
                "steps": steps,
                "updated_at": updated_at,
            }
        if recipes_out:
            out["recipes"] = recipes_out
    skip_texts = _sanitize_str_list(entry.get("skip_texts"))
    if skip_texts:
        out["skip_texts"] = skip_texts
    hints = _sanitize_str_list(entry.get("hints"))
    if hints:
        out["hints"] = hints
    return out


def _sanitize_memory_doc(data) -> dict:
    apps_out = {}
    if isinstance(data, dict) and isinstance(data.get("apps"), dict):
        for pkg, entry in data["apps"].items():
            if _is_blocked_pkg_or_empty(pkg):
                continue
            cleaned = _sanitize_app_entry(entry)
            if cleaned:
                apps_out[pkg.strip()] = cleaned
    return {"version": SCHEMA_VERSION, "apps": apps_out}


@contextlib.contextmanager
def _memory_lock(path=None):
    target = os.path.abspath(_resolve_path(path))
    directory = os.path.dirname(target) or "."
    os.makedirs(directory, mode=0o700, exist_ok=True)
    lock_path = target + ".lock"
    with _MEM_THREAD_LOCK:
        depths = getattr(_MEM_LOCK_LOCAL, "depths", None)
        if depths is None:
            depths = {}
            _MEM_LOCK_LOCAL.depths = depths
        depth = depths.get(lock_path, 0)
        fd = None
        if depth == 0:
            fd = os.open(lock_path, os.O_CREAT | os.O_RDWR, 0o600)
            try:
                os.chmod(lock_path, 0o600)
            except OSError:
                pass
            try:
                fcntl.flock(fd, fcntl.LOCK_EX)
            except Exception:
                os.close(fd)
                raise
        depths[lock_path] = depth + 1
        try:
            yield target
        finally:
            depths[lock_path] = depth
            if depth == 0:
                depths.pop(lock_path, None)
                try:
                    fcntl.flock(fd, fcntl.LOCK_UN)
                finally:
                    os.close(fd)


def _read_memory_unlocked(target: str) -> dict:
    try:
        with open(target, "r", encoding="utf-8") as handle:
            raw = json.load(handle)
        return _sanitize_memory_doc(raw)
    except Exception:
        return {"version": SCHEMA_VERSION, "apps": {}}


def _write_memory_unlocked(target: str, data: dict) -> str:
    sanitized = _sanitize_memory_doc(data)
    directory = os.path.dirname(os.path.abspath(target)) or "."
    os.makedirs(directory, mode=0o700, exist_ok=True)
    tmp_path = None
    try:
        with tempfile.NamedTemporaryFile(
            mode="w", encoding="utf-8", dir=directory,
            prefix=".app_memory.", suffix=".tmp", delete=False,
        ) as handle:
            tmp_path = handle.name
            os.chmod(tmp_path, 0o600)
            json.dump(sanitized, handle, ensure_ascii=False, indent=2)
            handle.flush()
        os.chmod(tmp_path, 0o600)
        os.replace(tmp_path, target)
        tmp_path = None
        return target
    finally:
        if tmp_path:
            try:
                os.unlink(tmp_path)
            except OSError:
                pass


def load_memory(path=None) -> dict:
    with _memory_lock(path) as target:
        return _read_memory_unlocked(target)


def save_memory(data: dict, path=None) -> str:
    with _memory_lock(path) as target:
        return _write_memory_unlocked(target, data)


def get_hints(pkg: str, version_code: int = 0, path=None) -> dict:
    if _is_blocked_pkg_or_empty(pkg):
        return {}
    pkg_key = pkg.strip()
    try:
        vc = int(version_code or 0)
    except (TypeError, ValueError):
        vc = 0
    doc = load_memory(path)
    entry = doc.get("apps", {}).get(pkg_key)
    if not isinstance(entry, dict) or not entry:
        return {}

    out = {"package": pkg_key}
    if entry.get("profile"):
        out["profile"] = entry["profile"]
    stored_vc = int(entry.get("version_code") or 0)
    if stored_vc > 0:
        out["version_code"] = stored_vc
    if entry.get("deeplinks"):
        out["deeplinks"] = list(entry["deeplinks"])
    if entry.get("skip_texts"):
        out["skip_texts"] = list(entry["skip_texts"])
    if entry.get("hints"):
        out["hints"] = list(entry["hints"])

    recipes = entry.get("recipes") or {}
    valid_recipes = {}
    for task, rec in recipes.items():
        if not isinstance(rec, dict):
            continue
        rvc = int(rec.get("version_code") or 0)
        if vc > 0 and rvc > 0 and rvc != vc:
            continue
        valid_recipes[task] = rec
    if valid_recipes:
        out["recipes"] = valid_recipes
    return out


def format_app_hints(pkg: str, version_code: int = 0, path=None) -> str:
    hints = get_hints(pkg, version_code=version_code, path=path)
    if not hints:
        return ""
    lines = [f"# app_hints {hints['package']}"]
    if hints.get("profile"):
        lines.append(f"profile: {hints['profile']}")
    if hints.get("skip_texts"):
        lines.append("skip_texts: " + ", ".join(hints["skip_texts"][:10]))
    if hints.get("deeplinks"):
        links = [f"{d.get('label') or d['uri']} -> {d['uri']}" for d in hints["deeplinks"][:6]]
        lines.append("deeplinks: " + "; ".join(links))
    if hints.get("recipes"):
        lines.append("recipes: " + ", ".join(sorted(hints["recipes"].keys())[:8]))
    if hints.get("hints"):
        for item in hints["hints"][:6]:
            lines.append(f"- {item}")
    return "\n".join(lines)


def record_profile(pkg: str, profile: str, version_code: int = 0,
                   hints=None, skip_texts=None, deeplinks=None, path=None) -> bool:
    if _is_blocked_pkg_or_empty(pkg):
        return False
    pkg_key = pkg.strip()
    try:
        vc = int(version_code or 0)
    except (TypeError, ValueError):
        vc = 0
    with _memory_lock(path) as target:
        doc = _read_memory_unlocked(target)
        apps = doc.setdefault("apps", {})
        entry = dict(apps.get(pkg_key) or {})
        if isinstance(profile, str) and profile.strip():
            entry["profile"] = profile.strip()[:64]
        if vc > 0:
            entry["version_code"] = vc
        if hints is not None:
            merged_hints = _sanitize_str_list((entry.get("hints") or []) + list(hints))
            if merged_hints:
                entry["hints"] = merged_hints
        if skip_texts is not None:
            merged_skips = _sanitize_str_list((entry.get("skip_texts") or []) + list(skip_texts))
            if merged_skips:
                entry["skip_texts"] = merged_skips
        if deeplinks is not None:
            merged_links = _sanitize_deeplinks((entry.get("deeplinks") or []) + list(deeplinks))
            if merged_links:
                entry["deeplinks"] = merged_links
        cleaned = _sanitize_app_entry(entry)
        if not cleaned:
            return False
        apps[pkg_key] = cleaned
        _write_memory_unlocked(target, doc)
        return True


def record_recipe(pkg: str, task: str, steps, version_code: int = 0, path=None) -> bool:
    if _is_blocked_pkg_or_empty(pkg) or not isinstance(task, str) or not task.strip():
        return False
    sanitized_steps = _sanitize_steps(steps)
    if not sanitized_steps:
        return False
    pkg_key = pkg.strip()
    task_key = task.strip()[:120]
    try:
        vc = int(version_code or 0)
    except (TypeError, ValueError):
        vc = 0
    with _memory_lock(path) as target:
        doc = _read_memory_unlocked(target)
        apps = doc.setdefault("apps", {})
        entry = dict(apps.get(pkg_key) or {})
        recipes = dict(entry.get("recipes") or {})
        recipes[task_key] = {
            "version_code": vc,
            "steps": sanitized_steps,
            "updated_at": int(time.time()),
        }
        entry["recipes"] = recipes
        if vc > 0:
            entry["version_code"] = vc
        apps[pkg_key] = _sanitize_app_entry(entry)
        _write_memory_unlocked(target, doc)
        return True


def invalidate_stale(pkg: str, version_code: int, path=None) -> int:
    if _is_blocked_pkg_or_empty(pkg):
        return 0
    try:
        vc = int(version_code or 0)
    except (TypeError, ValueError):
        return 0
    if vc <= 0:
        return 0
    pkg_key = pkg.strip()
    with _memory_lock(path) as target:
        doc = _read_memory_unlocked(target)
        apps = doc.get("apps") or {}
        entry = apps.get(pkg_key)
        if not isinstance(entry, dict):
            return 0
        recipes = dict(entry.get("recipes") or {})
        removed = 0
        kept = {}
        for task, rec in recipes.items():
            if not isinstance(rec, dict):
                removed += 1
                continue
            rvc = int(rec.get("version_code") or 0)
            if rvc > 0 and rvc != vc:
                removed += 1
            else:
                kept[task] = rec
        changed = removed > 0 or int(entry.get("version_code") or 0) != vc
        if not changed:
            return 0
        if kept:
            entry["recipes"] = kept
        else:
            entry.pop("recipes", None)
        entry["version_code"] = vc
        apps[pkg_key] = entry
        _write_memory_unlocked(target, doc)
        return removed
