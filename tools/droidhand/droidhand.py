#!/usr/bin/env python3
"""DroidHand 命令行工具：调用手机上 127.0.0.1:18765 的本地 HTTP 桥。

核心只依赖 Python 标准库；--grid 优先用本机 Pillow，缺失时走服务端 Canvas 网格。
默认地址 http://127.0.0.1:18765。将 Android 端生成的 Token 设为
DROIDHAND_TOKEN（或传 --token），端口改变时用 DROIDHAND_URL 或 --url。

常用：
  ./droidhand.py health
  ./droidhand.py apps -q 设置
  ./droidhand.py launch 设置            # 包名或应用名都可
  ./droidhand.py tree                   # 合并所有可见应用窗口后读屏
  ./droidhand.py tree --package com.android.settings
  ./droidhand.py tree --raw             # 不过滤，排查窗口/节点
  ./droidhand.py tree --fallback-uia     # 节点 <5 时用 uiautomator 兜底
  ./droidhand.py tap --text 搜索         # 按文字点击
  ./droidhand.py tap 500 400 --norm      # 0-1000 归一化坐标
  ./droidhand.py tap 1000 800           # 按坐标点击
  ./droidhand.py longpress --text 微信
  ./droidhand.py input 你好 --x 900 --y 500
  ./droidhand.py input 蓝牙设置 --x 550 --y 600 --norm --blind
  ./droidhand.py swipe 500 800 500 300 --norm --duration 400
  ./droidhand.py key back
  ./droidhand.py shot screen.jpg --format jpg --max 1200 --grid
  ./droidhand.py selftest               # 验收用：健康 + 应用 + 读屏

后台虚拟屏（V1.2，不抢占主屏）：
  ./droidhand.py vscreen create          # 通过 priv 启动 shell 核心，默认 1080x2340 @420
  ./droidhand.py launch 设置 --display 5
  ./droidhand.py tree --display 5
  ./droidhand.py shot vs.jpg --display 5 --grid --max 1200
  ./droidhand.py tap --text 蓝牙 --display 5
  ./droidhand.py tap 500 400 --display 5 --norm       # 按该副屏自身分辨率换算
  ./droidhand.py input 蓝牙设置 --x 500 --y 400 --display 5 --norm --blind
  ./droidhand.py vscreen status
  ./droidhand.py vscreen destroy

默认过滤状态栏、输入法、DroidHand 自身和 cc.fork.v4 浮窗；多窗口时输出带 [w<id>]。
微信等 0 节点页面：shot --grid 看网格 → tap --norm X Y → input "中文" --x X --y Y --norm --blind。
"""

import argparse
import base64
import io
import json
import os
import re
import shutil
import struct
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET

DEFAULT_URL = os.environ.get("DROIDHAND_URL", "http://127.0.0.1:18765")
DEFAULT_TOKEN = os.environ.get("DROIDHAND_TOKEN", "")
VS_STATE_FILE = os.path.join(os.path.dirname(os.path.abspath(__file__)),
                             "tmp", "vscreen-state.json")
VS_TMP_DIR = os.path.dirname(VS_STATE_FILE)
DEFAULT_SHOT_FILE = os.path.join(VS_TMP_DIR, "shot.jpg")
VS_BOOTSTRAP_PREFIX = "DROIDHAND_VSCREEN_STARTED "
VS_ERROR_PREFIX = "DROIDHAND_VSCREEN_ERROR "
VS_CORE_HEADER = "X-DroidHand-Vscreen"
VS_MAX_DIMENSION = 2560
VS_MAX_PIXELS = 4_000_000
_DISPLAY_SIZE_CACHE = {}


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


_LOCAL_HTTP = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect())


class Client:
    def __init__(self, base_url: str, token: str, timeout: float = 15.0):
        try:
            parsed = urllib.parse.urlsplit(base_url)
            port = parsed.port
        except ValueError as exc:
            raise RuntimeError("无效的 DroidHand 本机地址") from exc
        if (parsed.scheme != "http" or parsed.hostname != "127.0.0.1"
                or parsed.netloc != f"127.0.0.1:{port}" or port is None or port < 1
                or parsed.path not in ("", "/") or parsed.query or parsed.fragment):
            raise RuntimeError("DroidHand 地址应为 http://127.0.0.1:<端口>，不能使用远端地址")
        self.base = f"http://127.0.0.1:{port}"
        self.token = token
        self.timeout = timeout

    def _request(self, path: str, method: str = "GET", payload=None):
        url = self.base + path
        data = None
        headers = {"X-DroidHand-Token": self.token} if self.token else {}
        if payload is not None:
            data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            headers["Content-Type"] = "application/json; charset=utf-8"
        req = urllib.request.Request(url, data=data, headers=headers, method=method)
        with _LOCAL_HTTP.open(req, timeout=self.timeout) as resp:
            body = resp.read()
            ctype = resp.headers.get("Content-Type", "")
            if ctype.startswith("image/"):
                return body, ctype
            try:
                return json.loads(body.decode("utf-8")), ctype
            except Exception:
                return body, ctype

    def json(self, path: str, method: str = "GET", payload=None) -> dict:
        result, _ = self._request(path, method, payload)
        if isinstance(result, dict):
            return result
        return {"ok": False, "error": "non_json_response"}

    def raw(self, path: str):
        return self._request(path)

    def screen_size(self):
        """从 /health 取当前真实屏幕像素，用于 --norm 换算。"""
        health = self.json("/health")
        if not health.get("ok"):
            raise RuntimeError(f"health_failed: {health.get('error', 'unknown')}")
        screen = health.get("screen") or []
        try:
            width, height = int(screen[0]), int(screen[1])
        except (IndexError, TypeError, ValueError):
            raise RuntimeError("screen_size_unavailable")
        if width <= 0 or height <= 0:
            raise RuntimeError("screen_size_unavailable")
        return width, height


def die(message: str, code: int = 2):
    print(message, file=sys.stderr)
    sys.exit(code)


def check(result: dict, client: "Client" = None, display: int = 0) -> int:
    if result.get("ok"):
        return 0
    error = result.get("error", "unknown_error")
    print(f"失败：{error}")
    for key in ("hint", "detail", "query", "package", "launchable_apps", "stage",
                "original_error", "coords"):
        if key in result:
            print(f"  {key}: {result[key]}")
    candidates = result.get("candidates")
    if candidates:
        print("  候选：")
        for item in candidates:
            print(f"    {item.get('label', '')}  {item.get('package', '')}")
    if client is not None and display > 0:
        for line in vscreen_diagnosis(client, display):
            print(f"  副屏：{line}")
    return 1


def print_json(value):
    print(json.dumps(value, ensure_ascii=False, indent=2))


def redact_secrets(value):
    """错误输出脱敏：bootstrap/日志里的 token 与 core_id 只保留占位符。"""
    if isinstance(value, dict):
        result = dict(value)
        for key in ("token", "core_id"):
            if key in result and result[key]:
                result[key] = "***"
        return result
    if isinstance(value, str):
        return re.sub(r'("(?:token|core_id)"\s*:\s*)"[^"]*"', r'\1"***"', value)
    return value


def add_wait(payload: dict, args) -> dict:
    seconds = float(getattr(args, "wait", 0) or 0)
    if seconds > 0:
        payload["wait_ms"] = int(seconds * 1000)
    return payload


def add_display_options(parser):
    # 用 None 区分“未指定”与显式 --display 0（主屏），保证显式值优先。
    parser.add_argument("--display", type=int, default=None,
                        help="目标显示，0=主屏（显式给出时优先于 --vscreen）")
    parser.add_argument("--vscreen", action="store_true",
                        help="自动使用当前虚拟屏的 display_id（显式 --display 优先）")


# ----------------------------------------------------------------------
# 虚拟屏：priv / 核心状态 / 副作用文件
# ----------------------------------------------------------------------

def priv_binary():
    return shutil.which("priv")


def run_priv(argv, timeout=60.0):
    """同步执行一条 priv 命令；不使用 shell，避免 & / 引号被 cccodroid 拦截。"""
    binary = priv_binary()
    if binary is None:
        raise RuntimeError("priv_not_available")
    try:
        return subprocess.run([binary, "--"] + list(argv), capture_output=True,
                              text=True, timeout=timeout)
    except subprocess.TimeoutExpired as exc:
        detail = (exc.stdout or "") if isinstance(exc.stdout, str) else ""
        raise RuntimeError("priv_timeout" + (f": {detail.strip()[:200]}" if detail else ""))


def priv_denied(result) -> bool:
    if result is None:
        return False
    text = (result.stdout or "") + (result.stderr or "")
    return result.returncode == 126 or "没有允许" in text or "没有执行" in text


def priv_denied_hint():
    return ("priv 命令没有获批：请在 cccodroid 的确认提示里点“允许”，"
            "或在 设置 → 设备与权限 打开“特权命令不再逐条确认”。")


def apk_path_via_priv():
    result = run_priv(["pm", "path", "com.local.droidhand"], timeout=20)
    if priv_denied(result):
        raise RuntimeError("priv_denied: " + priv_denied_hint())
    output = (result.stdout or "") + (result.stderr or "")
    for line in output.splitlines():
        line = line.strip()
        if line.startswith("package:"):
            return line[len("package:"):]
    raise RuntimeError("pm_path_failed: " + output.strip()[:200])


def core_request(port, token, path, method="GET", payload=None, timeout=5.0):
    url = f"http://127.0.0.1:{int(port)}{path}"
    data = None
    headers = {VS_CORE_HEADER: token}
    if payload is not None:
        data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        headers["Content-Type"] = "application/json; charset=utf-8"
    request = urllib.request.Request(url, data=data, headers=headers, method=method)
    try:
        with _LOCAL_HTTP.open(request, timeout=timeout) as response:
            body = response.read()
            ctype = response.headers.get("Content-Type", "")
            if ctype.startswith("image/"):
                return body, ctype
            try:
                return json.loads(body.decode("utf-8")), ctype
            except Exception:
                return body, ctype
    except Exception:
        return None


def load_vscreen_state():
    try:
        with open(VS_STATE_FILE, "r", encoding="utf-8") as handle:
            return json.load(handle)
    except Exception:
        return None


def save_vscreen_state(state):
    try:
        os.makedirs(os.path.dirname(VS_STATE_FILE), exist_ok=True)
        fd = os.open(VS_STATE_FILE, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        with os.fdopen(fd, "w", encoding="utf-8") as handle:
            json.dump(state, handle, ensure_ascii=False, indent=2)
    except Exception:
        pass


def clear_vscreen_state():
    try:
        os.unlink(VS_STATE_FILE)
    except Exception:
        pass


def _proc_cmdline(pid) -> str:
    """读取 /proc/<pid>/cmdline；读不到（已退出/无权限）返回空串。"""
    try:
        result = run_priv(["/system/bin/cat", f"/proc/{int(pid)}/cmdline"], timeout=5)
    except (RuntimeError, ValueError):
        return ""
    if result.returncode != 0 or priv_denied(result):
        return ""
    return ((result.stdout or "") + (result.stderr or "")).replace("\x00", " ")


def pid_is_vscore(pid) -> bool:
    text = _proc_cmdline(pid)
    return bool(text and "app_process" in text and "VsCore" in text)


def pid_alive(pid):
    """True/False，无法确认时返回 None（调用方按“仍存活”保守处理）。"""
    try:
        result = run_priv(["/system/bin/kill", "-0", str(int(pid))], timeout=5)
    except (RuntimeError, ValueError):
        return None
    if priv_denied(result):
        return None
    return result.returncode == 0


def core_process_gone(pid) -> bool:
    if not pid:
        return True
    alive = pid_alive(pid)
    if alive is False:
        return True
    if alive is True:
        # PID 已被复用给其他进程时，原 VsCore 也已经退出。
        return not pid_is_vscore(pid)
    return False


def core_gone(state) -> bool:
    if not state:
        return True
    port = state.get("port")
    if port and core_request(port, state.get("token"), "/ping", timeout=0.6) is not None:
        return False
    return core_process_gone(state.get("pid"))


def resolve_display(client: "Client", args) -> int:
    """显式 --display 优先；--vscreen 时自动取当前副屏的 display_id。"""
    display = int(getattr(args, "display", 0) or 0)
    if display > 0 or not getattr(args, "vscreen", False):
        return display

    try:
        status = client.json("/vscreen/status?brief=1")
    except Exception as exc:
        state = load_vscreen_state()
        display = int((state or {}).get("display_id") or 0)
        if display > 0 and not core_gone(state):
            return display
        if display > 0:
            raise RuntimeError("App 不可达，且状态文件里的虚拟屏核心已退出；"
                               "请先 vscreen create 或 vscreen destroy 清理")
        raise RuntimeError(f"无法获取虚拟屏状态：{exc}")

    if not status.get("ok"):
        raise RuntimeError("虚拟屏状态查询失败：" +
                           str(status.get("error") or status.get("hint") or "unknown"))
    core = status.get("core") or {}
    if status.get("error") == "vscreen_token_mismatch" \
            or core.get("error") == "unauthorized":
        raise RuntimeError("虚拟屏 Token 不匹配；运行 vscreen destroy 后 create --force 重建")
    display = int(status.get("display_id") or 0)
    if status.get("active") and display > 0:
        return display
    if status.get("registered"):
        raise RuntimeError("虚拟屏核心离线（注册残留）；先运行 ./droidhand.py vscreen status，"
                           "再 vscreen create 或 vscreen destroy")
    raise RuntimeError("当前没有运行中的虚拟屏；先运行 ./droidhand.py vscreen create")


def vscreen_diagnosis(client: "Client", display: int):
    """副屏命令失败时补一条可执行的判断，区分离线/休眠/Token。"""
    if display <= 0:
        return []
    try:
        status = client.json(f"/vscreen/status?display={display}&brief=1")
    except Exception as exc:
        return [f"无法查询状态：{exc}"]
    core = status.get("core") or {}
    if status.get("error") == "vscreen_token_mismatch" \
            or core.get("error") == "unauthorized":
        return ["Token 不匹配：运行 vscreen destroy 后 vscreen create --force 重建核心"]
    if not status.get("registered") and not status.get("active"):
        return ["副屏未启动：先运行 ./droidhand.py vscreen create"]
    if status.get("active"):
        state = core.get("display_state")
        if core.get("interactive") is False or state in ("off", "doze", "dim"):
            return [f"设备休眠/副屏冻结（display_state={state}）："
                    "点亮屏幕后运行 vscreen create --force"]
        return [f"核心在线（display_state={state or '?'}）："
                "目标应用可能未打开，或副屏尚未出帧"]
    return ["核心离线：先 vscreen create；仍失败时看 vscreen status 的 last_error"]


def stop_state_core(client: "Client", state, request_app: bool = True) -> bool:
    """安全停掉状态文件记录的旧核心；只有确认退出才返回 True。"""
    if not state:
        return True
    if core_gone(state):
        return True
    if request_app:
        try:
            client.json("/vscreen/destroy", "POST", {})
        except Exception:
            pass
    if state.get("port"):
        direct = core_request(state.get("port"), state.get("token"),
                              "/destroy", "POST", {}, 3)
        if isinstance(direct, tuple):
            direct = direct[0]
    for _ in range(20):
        if core_gone(state):
            return True
        time.sleep(0.25)
    pid = state.get("pid")
    if pid and pid_is_vscore(int(pid)):
        try:
            killed = run_priv(["/system/bin/kill", str(int(pid))], timeout=10)
            if killed.returncode == 0 and not priv_denied(killed):
                for _ in range(16):
                    if core_gone(state):
                        return True
                    time.sleep(0.25)
        except (RuntimeError, ValueError):
            pass
    return core_gone(state)


def display_size(client: "Client", display: int):
    """--norm 的换算基准：主屏取 /health，副屏取 /vscreen/status 的该显示尺寸。"""
    display = int(display)
    if display <= 0:
        return client.screen_size()
    key = (client.base, display)
    if key in _DISPLAY_SIZE_CACHE:
        return _DISPLAY_SIZE_CACHE[key]
    result = client.json(f"/vscreen/status?display={display}&brief=1")
    metrics = result.get("display") or {}
    width = int(metrics.get("width") or result.get("width") or 0)
    height = int(metrics.get("height") or result.get("height") or 0)
    if width <= 0 or height <= 0:
        raise RuntimeError(f"display_{display}_not_found")
    _DISPLAY_SIZE_CACHE[key] = (width, height)
    return width, height


def norm_to_pixels(value: int, size: int, axis: str) -> int:
    """0-1000 归一化坐标换算成像素；1000 对应最后一行/列。"""
    if value < 0 or value > 1000:
        die(f"--norm {axis} 坐标必须在 0-1000 之间（收到 {value}）")
    return min(size - 1, max(0, round(value * (size - 1) / 1000)))


def resolve_norm(client: Client, values, display: int = 0) -> tuple:
    """把成对的归一化坐标 (x1,y1,x2,y2...) 换成真实像素（副屏用自身分辨率）。"""
    width, height = display_size(client, display)
    result = []
    for index, value in enumerate(values):
        if index % 2 == 0:
            result.append(norm_to_pixels(value, width, "X"))
        else:
            result.append(norm_to_pixels(value, height, "Y"))
    return tuple(result)


def cmd_health(client: Client, args) -> int:
    result = client.json("/health")
    if args.json:
        print_json(result)
        return 0 if result.get("ok") else 1
    if not result.get("ok"):
        return check(result)
    screen = result.get("screen") or [0, 0]
    print("DroidHand 本地桥")
    print(f"  设备      {result.get('device', '?')}  (SDK {result.get('sdk', '?')})")
    print(f"  监听      http://127.0.0.1:{result.get('port', '?')}/")
    print(f"  无障碍    {'已连接' if result.get('accessibility') else '未连接'}")
    print(f"  屏幕      {screen[0]} x {screen[1]}")
    print(f"  版本      {result.get('version', '?')}")
    return 0


def cmd_apps(client: Client, args) -> int:
    query = f"?q={urllib.parse.quote(args.query)}" if args.query else ""
    if not args.all:
        query += ("&" if query else "?") + "launchable=1"
    result = client.json("/apps" + query)
    if args.json:
        print_json(result)
        return 0 if result.get("ok") else 1
    if not result.get("ok"):
        return check(result)
    apps = result.get("apps") or []
    for app in apps:
        flags = []
        if app.get("system"):
            flags.append("system")
        if app.get("launchable"):
            flags.append("launchable")
        print(f"{app.get('label', ''):<24} {app.get('package', ''):<45} {'/'.join(flags)}")
    print(f"共 {result.get('count', len(apps))} 个")
    return 0


def cmd_launch(client: Client, args) -> int:
    payload = {"name": args.query}
    display = getattr(args, "display", 0)
    if display > 0:
        payload["display"] = display
    add_wait(payload, args)
    result = client.json("/app/launch", "POST", payload)
    if args.json:
        print_json(result)
        return 0 if result.get("ok") else 1
    if not result.get("ok"):
        return check(result, client, display)
    suffix = f" · display {display}" if display > 0 else ""
    print(f"已打开 {result.get('label')} ({result.get('package')}){suffix}")
    return 0


UIA_BLOCKED_PACKAGES = {"cc.fork.v4", "com.local.droidhand", "com.android.systemui"}
UIA_IME_HINTS = ("inputmethod", "inputservice", ".ime", ".input")


def parse_uia_bounds(value: str):
    """把 uiautomator 的 "[l,t][r,b]" 解析成 [l, t, r, b]。"""
    try:
        left_top, right_bottom = value.split("][")
        left, top = left_top.lstrip("[").split(",")
        right, bottom = right_bottom.rstrip("]").split(",")
        return [int(left), int(top), int(right), int(bottom)]
    except Exception:
        return [0, 0, 0, 0]


def uia_tree(package_filter: str = "", raw: bool = False, limit: int = 400) -> dict:
    """用 priv + uiautomator dump 抓一份原始 XML，作为无障碍节点过少时的兜底。

    XML 只写到 /data/local/tmp 并通过 priv cat 读回，读完立即删除；不落地到共享目录。
    """
    if shutil.which("priv") is None:
        return {"ok": False, "error": "priv_not_available",
                "hint": "当前环境没有 priv（Shizuku）；请在 cccodroid 设置里启用 Shizuku"}
    xml_path = f"/data/local/tmp/droidhand-uia-{os.getpid()}-{int(time.time())}.xml"
    started = time.monotonic()
    try:
        dump = subprocess.run(
            ["priv", "--", "uiautomator", "dump", xml_path],
            capture_output=True, text=True, timeout=30)
    except FileNotFoundError:
        return {"ok": False, "error": "priv_not_available"}
    except subprocess.TimeoutExpired:
        return {"ok": False, "error": "uiautomator_timeout",
                "hint": "uiautomator dump 超过 30 秒；可稍后重试或改用 shot + 坐标 tap"}

    try:
        cat = subprocess.run(["priv", "--", "cat", xml_path],
                             capture_output=True, timeout=20)
    except subprocess.TimeoutExpired:
        return {"ok": False, "error": "uiautomator_read_timeout",
                "hint": "读取 dump 文件超时；可重试或改用 shot + 坐标 tap"}
    finally:
        try:
            subprocess.run(["priv", "--", "rm", "-f", xml_path],
                           capture_output=True, timeout=10)
        except Exception:
            pass

    if dump.returncode != 0 or cat.returncode != 0 or not cat.stdout:
        detail = (dump.stderr or dump.stdout or "").strip()[:300]
        return {"ok": False, "error": "uiautomator_dump_failed", "detail": detail,
                "hint": "确认 Shizuku 已启动并授权；或改用 shot + 坐标 tap"}

    try:
        root = ET.fromstring(cat.stdout)
    except ET.ParseError as exc:
        return {"ok": False, "error": "uiautomator_xml_invalid", "detail": str(exc)}

    nodes = []
    lines = []
    packages = []
    all_packages = []
    for element in root.iter("node"):
        pkg = element.get("package", "")
        if pkg and pkg not in all_packages:
            all_packages.append(pkg)
        if package_filter:
            if pkg != package_filter:
                continue
        elif not raw:
            if pkg in UIA_BLOCKED_PACKAGES:
                continue
            if any(hint in pkg.lower() for hint in UIA_IME_HINTS):
                continue
        if pkg and pkg not in packages:
            packages.append(pkg)

        password = element.get("password") == "true"
        text = "" if password else element.get("text", "")
        desc = "" if password else element.get("content-desc", "")
        label = "[PASSWORD]" if password else (text or desc)
        class_name = element.get("class", "")
        short_class = class_name.rsplit(".", 1)[-1] if class_name else ""
        view = element.get("resource-id", "")
        view = view.rsplit("/", 1)[-1] if view else ""
        clickable = element.get("clickable") == "true"
        long_clickable = element.get("long-clickable") == "true"
        editable = "EditText" in class_name or "AutoCompleteTextView" in class_name
        scrollable = element.get("scrollable") == "true"
        checkable = element.get("checkable") == "true"
        enabled = element.get("enabled", "true") == "true"
        bounds = parse_uia_bounds(element.get("bounds", ""))
        width = max(0, bounds[2] - bounds[0])
        height = max(0, bounds[3] - bounds[1])
        actionable = clickable or long_clickable or editable or scrollable or checkable
        if not raw and not (label or actionable):
            continue

        center = [bounds[0] + width // 2, bounds[1] + height // 2]
        index = len(nodes) + 1
        item = {"id": index, "window": 0, "pkg": pkg}
        if text:
            item["text"] = text
        if desc:
            item["desc"] = desc
        if short_class:
            item["class"] = short_class
        if view:
            item["view"] = view
        item["bounds"] = bounds
        item["center"] = center
        if clickable:
            item["clickable"] = True
        if long_clickable:
            item["long_clickable"] = True
        if editable:
            item["editable"] = True
        if scrollable:
            item["scrollable"] = True
        if checkable:
            item["checkable"] = True
            item["checked"] = element.get("checked") == "true"
        if not enabled:
            item["enabled"] = False
        if password:
            item["password"] = True
        nodes.append(item)

        line = f'[{index}] "{label.replace(chr(10), " ").replace(chr(34), chr(39))}"'
        if clickable:
            line += " 可点击"
        if editable:
            line += " 可输入"
        if scrollable:
            line += " 可滚动"
        if not enabled:
            line += " 已禁用"
        line += f" 中心=({center[0]},{center[1]}) 区域=({bounds[0]},{bounds[1]},{bounds[2]},{bounds[3]})"
        lines.append(line)
        if len(nodes) >= limit:
            break

    took_ms = int((time.monotonic() - started) * 1000)
    if not nodes:
        only_own = all_packages and all(p in UIA_BLOCKED_PACKAGES
                                        or any(h in p.lower() for h in UIA_IME_HINTS)
                                        for p in all_packages)
        result = {"ok": False,
                  "error": "uiautomator_only_system_windows" if only_own else "uiautomator_empty",
                  "captured_packages": all_packages,
                  "detail": (dump.stdout or dump.stderr or "").strip()[:300]}
        if only_own:
            result["hint"] = ("uiautomator 只抓到自身/系统浮窗；把 cccodroid 切到后台，"
                              "或直接以无障碍 tree / shot + 坐标 tap 为准")
        else:
            result["hint"] = ("检查屏幕是否亮着、是否有应用在前台；微信当前版本可能对无障碍"
                              "隐藏节点，直接改用 shot + 坐标 tap")
        return result
    return {
        "ok": True,
        "package": packages[0] if packages else (package_filter or ""),
        "packages": packages,
        "windowCount": 0,
        "windows": [],
        "raw": raw,
        "count": len(nodes),
        "truncated": len(nodes) >= limit,
        "nodes": nodes,
        "text": "\n".join(lines) + "\n",
        "source": "uiautomator",
        "took_ms": took_ms,
    }


def low_node_hint(count: int):
    if count >= 5:
        return
    print(f"提示：仅 {count} 个节点；可试 tree --raw / --fallback-uia，"
          "微信改 shot --grid + tap。", file=sys.stderr)


def brief_tree_text(text: str) -> str:
    """精简读屏输出：去掉区域，保留编号/文字/中心与动作标记。"""
    lines = []
    for line in (text or "").splitlines():
        cut = line.find(" 区域=(")
        if cut >= 0:
            line = line[:cut]
        lines.append(line)
    return "\n".join(lines) + ("\n" if lines else "")


def cmd_tree(client: Client, args) -> int:
    display = getattr(args, "display", 0)
    params = [f"limit={args.limit}", f"depth={args.depth}"]
    if display > 0:
        params.append(f"display={display}")
    if args.package:
        params.append("package=" + urllib.parse.quote(args.package))
    if args.raw:
        params.append("raw=1")
    if not args.json:
        # 非 JSON 模式只需要 text；不再让服务端构造完整 nodes 数组。
        params.append("text_only=1")
    result = client.json("/screen/tree?" + "&".join(params))
    used_uia = False
    need_fallback = (display <= 0 and args.fallback_uia
                     and (not result.get("ok") or result.get("count", 0) < 5))
    if display > 0 and args.fallback_uia and not result.get("ok"):
        print("提示：uiautomator 不支持指定副屏；--fallback-uia 在 --display 下已跳过。",
              file=sys.stderr)
    if need_fallback:
        result = uia_tree(args.package, args.raw, args.limit)
        used_uia = True
    result.setdefault("source", "accessibility")

    if args.json:
        print_json(result)
        if not used_uia and result.get("ok"):
            low_node_hint(result.get("count", 0))
        return 0 if result.get("ok") else 1
    if not result.get("ok"):
        return check(result, client, display)
    text = result.get("text", "")
    if args.brief:
        text = brief_tree_text(text)
    if text:
        print(text, end="" if text.endswith("\n") else "\n")
    else:
        print("（没有可读节点）")
    window_count = result.get("windowCount") or 0
    window_part = f" · {window_count} 个窗口" if window_count else ""
    source_part = " · uiautomator 兜底" if used_uia else ""
    display_part = f" · display {display}" if display > 0 else ""
    print(f"-- {result.get('package', '')} · {result.get('count', 0)} 个节点"
          f"{window_part}{source_part}{display_part} · {result.get('took_ms', '?')} ms"
          + (" · 已截断" if result.get("truncated") else ""))
    if not used_uia:
        low_node_hint(result.get("count", 0))
    return 0


def build_target_payload(client: Client, args):
    payload = {"exact": bool(getattr(args, "exact", False)),
               "index": getattr(args, "index", 0)}
    display = getattr(args, "display", 0)
    if display > 0:
        payload["display"] = display
    if getattr(args, "package", None):
        payload["package"] = args.package
    if getattr(args, "raw", False):
        payload["raw"] = True
    xy = getattr(args, "xy", None)
    if xy:
        if len(xy) != 2:
            die("坐标必须成对给出：tap X Y")
        if getattr(args, "norm", False):
            x, y = resolve_norm(client, xy, display)
            payload["x"] = x
            payload["y"] = y
        else:
            payload["x"] = xy[0]
            payload["y"] = xy[1]
    elif getattr(args, "text", None):
        payload["text"] = args.text
    elif getattr(args, "desc", None):
        payload["desc"] = args.desc
    else:
        die("请给出坐标 X Y，或用 --text/--desc 指定文字")
    add_wait(payload, args)
    return payload


def cmd_tap(client: Client, args) -> int:
    endpoint = "/screen/longpress" if args.long else "/screen/tap"
    result = client.json(endpoint, "POST", build_target_payload(client, args))
    if args.json:
        print_json(result)
        return 0 if result.get("ok") else 1
    display = getattr(args, "display", 0)
    if not result.get("ok"):
        return check(result, client, display)
    method = result.get("method", result.get("action", "tap"))
    target = result.get("text") or result.get("center") or ""
    suffix = f" · display {display}" if display > 0 else ""
    print(f"OK {method} {target}{suffix}")
    return 0


def blind_input(client: Client, text: str, x: int, y: int, auto: bool = False,
                tap_first: bool = True, display: int = 0) -> dict:
    """0 节点页面的盲贴：点坐标 → 写剪贴板 → KEYCODE_PASTE(279)。

    文本走 JSON UTF-8 到 /clipboard，由 DroidHand 的 ClipboardManager 写入，
    可以完整支持中文和标点；粘贴键定向发往 --display 指定副屏。
    剪贴板只在所有粘贴路径结束后清理，避免先清空再回退导致“假成功”。
    """
    started = time.monotonic()
    result = {"method": "blind_paste", "auto": auto, "coords": [x, y],
              "display": display}
    if tap_first:
        payload = {"x": x, "y": y}
        if display > 0:
            payload["display"] = display
        tapped = client.json("/screen/tap", "POST", payload)
        if not tapped.get("ok"):
            tapped.setdefault("stage", "tap")
            tapped.setdefault("method", "blind_paste")
            tapped.setdefault("display", display)
            return tapped
        result["tapped"] = True
        time.sleep(0.6)

    clipboard = client.json("/clipboard", "POST", {"text": text})
    if not clipboard.get("ok"):
        clipboard.setdefault("stage", "clipboard")
        clipboard.setdefault("method", "blind_paste")
        clipboard.setdefault("display", display)
        return clipboard
    result["clipboard_chars"] = clipboard.get("chars", len(text))

    success = False
    paste_method = "blind_paste"
    detail = ""
    fallback = None
    if priv_binary() is None:
        if display > 0:
            fallback = client.json("/screen/key", "POST",
                                   {"key": "paste", "display": display})
            if fallback.get("ok"):
                success = True
                paste_method = "blind_paste_core"
                time.sleep(0.35)
        if not success:
            detail = "当前环境没有 priv（Shizuku）"
    else:
        paste_argv = ["/system/bin/input"]
        if display > 0:
            paste_argv += ["-d", str(display)]
        paste_argv += ["keyevent", "279"]
        pasted = None
        paste_error = ""
        try:
            pasted = run_priv(paste_argv, timeout=10)
        except RuntimeError as exc:
            paste_error = str(exc)

        if pasted is not None and pasted.returncode == 0 and not priv_denied(pasted):
            success = True
            time.sleep(0.45)
        else:
            # priv 失败时，副屏可以改走核心的 input -d（App 代理），主屏没有等价通道。
            if display > 0:
                fallback = client.json("/screen/key", "POST",
                                       {"key": "paste", "display": display})
                if fallback.get("ok"):
                    success = True
                    paste_method = "blind_paste_core"
                    time.sleep(0.35)
            if not success:
                detail = paste_error
                if pasted is not None:
                    detail = (pasted.stderr or pasted.stdout or "").strip()[:300]
                    if priv_denied(pasted):
                        detail = priv_denied_hint()

    # 所有粘贴路径结束后才清理；失败路径也清理，避免敏感文本长期留在剪贴板。
    cleared = False
    try:
        cleared = bool(client.json("/clipboard", "POST", {"text": ""}).get("ok"))
    except Exception:
        pass
    result["clipboard_cleared"] = cleared

    if success:
        result.update({
            "ok": True,
            "chars": len(text),
            "method": paste_method,
            "took_ms": int((time.monotonic() - started) * 1000),
        })
        return result

    if fallback is not None and not fallback.get("ok"):
        detail = fallback.get("error") or detail
    error = "priv_not_available" if priv_binary() is None else "paste_key_failed"
    return {"ok": False, "error": error, "stage": "paste",
            "detail": detail, "method": "blind_paste", "coords": [x, y],
            "display": display, "clipboard_cleared": cleared,
            "hint": "确认 Shizuku 已授权；或手动长按输入框选择粘贴"}


def cmd_input(client: Client, args) -> int:
    text = args.text
    x, y = args.x, args.y
    norm_used = bool(args.norm)
    display = getattr(args, "display", 0)

    if args.norm:
        if x is None or y is None:
            if args.blind:
                die("--blind 与 --norm 需要同时给出 --x 和 --y")
            if x is not None or y is not None:
                die("--norm 需要同时给出 --x 和 --y")
        else:
            x, y = resolve_norm(client, (x, y), display)

    if args.blind:
        if x is None or y is None:
            die("--blind 需要同时给出 --x 和 --y（归一化坐标请再加 --norm）")
        result = blind_input(client, text, x, y, auto=False, tap_first=not args.no_tap,
                             display=display)
        result["norm"] = norm_used
        if result.get("ok"):
            result["norm_coords"] = [args.x, args.y] if norm_used else None
            if getattr(args, "wait", 0) and args.wait > 0:
                time.sleep(args.wait)
        if args.json:
            print_json(result)
            return 0 if result.get("ok") else 1
        if not result.get("ok"):
            return check(result, client, display)
        where = f"display {display}" if display > 0 else "主屏"
        print(f"OK 已盲贴 {result.get('chars', len(text))} 个字符"
              f"（{where} 坐标 {x},{y}，剪贴板 + KEYCODE_PASTE）"
              + ("；剪贴板已清空" if result.get("clipboard_cleared") else ""))
        return 0

    payload = {"text": text}
    if display > 0:
        payload["display"] = display
    if x is not None and y is not None:
        payload["x"] = x
        payload["y"] = y
        payload["tap"] = not args.no_tap
    if args.package:
        payload["package"] = args.package
    if args.raw:
        payload["raw"] = True
    add_wait(payload, args)
    result = client.json("/screen/input", "POST", payload)
    result["norm"] = norm_used

    if (not result.get("ok") and result.get("error") == "no_editable_field"
            and x is not None and y is not None):
        print("无障碍没有找到输入框，自动改用剪贴板盲贴…", file=sys.stderr)
        # 服务端在返回 no_editable_field 前通常已经点过坐标，别重复点击。
        tap_first = (not args.no_tap) and not bool(result.get("tapped"))
        blind = blind_input(client, text, x, y, auto=True, tap_first=tap_first,
                            display=display)
        blind["norm"] = norm_used
        blind["fallback_from"] = "no_editable_field"
        if blind.get("ok"):
            result = blind
            if getattr(args, "wait", 0) and args.wait > 0:
                time.sleep(args.wait)
        else:
            blind["original_error"] = result.get("error")
            result = blind

    if args.json:
        print_json(result)
        return 0 if result.get("ok") else 1
    if not result.get("ok"):
        return check(result, client, display)
    where = f" · display {display}" if display > 0 else ""
    if result.get("method") in ("blind_paste", "blind_paste_core"):
        print(f"OK 已盲贴 {result.get('chars', len(text))} 个字符"
              f"（坐标 {x},{y}，自动兜底{where}）")
    else:
        print(f"OK 已输入 {result.get('chars', len(text))} 个字符"
              f"（{result.get('class', 'EditText')}，"
              f"method={result.get('method', 'set_text')}{where}）")
    return 0


def cmd_swipe(client: Client, args) -> int:
    display = getattr(args, "display", 0)
    coords = (args.x1, args.y1, args.x2, args.y2)
    if args.norm:
        coords = resolve_norm(client, coords, display)
    payload = {"x1": coords[0], "y1": coords[1], "x2": coords[2], "y2": coords[3],
               "duration": args.duration}
    if display > 0:
        payload["display"] = display
    add_wait(payload, args)
    result = client.json("/screen/swipe", "POST", payload)
    if args.json:
        print_json(result)
        return 0 if result.get("ok") else 1
    if not result.get("ok"):
        return check(result, client, display)
    suffix = f" · display {display}" if display > 0 else ""
    print(f"OK 滑动 {args.duration} ms{suffix}")
    return 0


def cmd_key(client: Client, args) -> int:
    display = getattr(args, "display", 0)
    payload = {"key": args.key}
    if display > 0:
        payload["display"] = display
    add_wait(payload, args)
    result = client.json("/screen/key", "POST", payload)
    if args.json:
        print_json(result)
        return 0 if result.get("ok") else 1
    if not result.get("ok"):
        return check(result, client, display)
    suffix = f" · display {display}" if display > 0 else ""
    print(f"OK 按键 {result.get('key', args.key)}{suffix}")
    return 0


def cmd_current(client: Client, args) -> int:
    display = getattr(args, "display", 0)
    path = "/screen/current" + (f"?display={display}" if display > 0 else "")
    result = client.json(path)
    if args.json:
        print_json(result)
        return 0 if result.get("ok") else 1
    if not result.get("ok"):
        return check(result, client, display)
    screen = result.get("screen") or [0, 0]
    display = result.get("display", 0)
    print(f"前台应用  {result.get('package', '?')}")
    print(f"窗口类    {result.get('activity', '')}")
    if display:
        print(f"显示      display {display} · {screen[0]} x {screen[1]}")
    else:
        print(f"屏幕      {screen[0]} x {screen[1]}")
    print(f"窗口数量  {result.get('windowCount', 0)}")
    print(f"输入焦点  {'是' if result.get('input_focused') else '否'}")
    return 0


def cmd_find(client: Client, args) -> int:
    display = getattr(args, "display", 0)
    path = (f"/screen/find?text={urllib.parse.quote(args.query)}"
            f"&exact={1 if args.exact else 0}&limit={args.limit}")
    if display > 0:
        path += f"&display={display}"
    if args.package:
        path += "&package=" + urllib.parse.quote(args.package)
    if args.raw:
        path += "&raw=1"
    result = client.json(path)
    if args.json:
        print_json(result)
        return 0 if result.get("ok") else 1
    if not result.get("ok"):
        return check(result, client, display)
    for item in result.get("matches") or []:
        center = item.get("center") or ["?", "?"]
        text = item.get("text") or item.get("desc") or ""
        print(f"[{item.get('id')}] {text}  中心=({center[0]},{center[1]})  "
              f"{item.get('class', '')}  w{item.get('window', '-')} {item.get('package', '')}")
    print(f"共 {result.get('count', 0)} 个匹配")
    return 0


def find_matches(client: Client, text: str, exact: bool = False, limit: int = 1,
                 package: str = "", raw: bool = False, display: int = 0) -> dict:
    path = (f"/screen/find?text={urllib.parse.quote(text)}"
            f"&exact={1 if exact else 0}&limit={max(1, limit)}")
    if display > 0:
        path += f"&display={display}"
    if package:
        path += "&package=" + urllib.parse.quote(package)
    if raw:
        path += "&raw=1"
    return client.json(path)


def cmd_wait(client: Client, args) -> int:
    display = getattr(args, "display", 0)
    timeout = max(0.0, float(args.timeout))
    interval = max(0.05, float(args.interval))
    started = time.monotonic()
    attempts = 0
    last = {}
    while True:
        attempts += 1
        try:
            result = find_matches(client, args.text, args.exact, 1,
                                  args.package, False, display)
            last = result
        except Exception as exc:
            result = {"ok": False, "error": "request_failed", "detail": str(exc)}
            last = result

        matches = result.get("matches") or []
        if result.get("ok") and matches:
            waited_ms = int((time.monotonic() - started) * 1000)
            payload = {"ok": True, "found": True, "text": args.text,
                       "display": display, "attempts": attempts,
                       "waited_ms": waited_ms, "match": matches[0],
                       "count": result.get("count", len(matches))}
            if args.json:
                print_json(payload)
            else:
                item = matches[0]
                center = item.get("center") or ["?", "?"]
                label = item.get("text") or item.get("desc") or args.text
                print(f"OK 等待 {waited_ms / 1000:.1f}s 后找到 {label} "
                      f"中心=({center[0]},{center[1]})（{attempts} 次）")
            return 0

        if result.get("error") == "unauthorized":
            break
        elapsed = time.monotonic() - started
        if elapsed >= timeout:
            break
        time.sleep(min(interval, max(0.0, timeout - elapsed)))

    waited_ms = int((time.monotonic() - started) * 1000)
    last_error = last.get("error") or ("no_match" if last.get("ok") else "?")
    payload = {"ok": False, "error": "wait_timeout", "text": args.text,
               "display": display, "timeout": timeout, "attempts": attempts,
               "waited_ms": waited_ms, "last_error": last_error,
               "hint": "确认文字是否出现在当前页面；必要时先 scroll-find 或 tree --brief"}
    if args.json:
        print_json(payload)
    else:
        print(f"失败：wait_timeout（{timeout:.1f}s 内未找到“{args.text}”，"
              f"{attempts} 次，last={last_error}）")
    return 1


def cmd_scroll_find(client: Client, args) -> int:
    display = getattr(args, "display", 0)
    scrolls = 0
    last = {}
    try:
        width, height = display_size(client, display)
    except Exception as exc:
        return check({"ok": False, "error": "display_size_unavailable",
                      "detail": str(exc)}, client, display)

    for attempt in range(args.max + 1):
        try:
            result = find_matches(client, args.query, args.exact, 1,
                                  args.package, False, display)
        except Exception as exc:
            result = {"ok": False, "error": "request_failed", "detail": str(exc)}
        last = result
        if result.get("ok") and result.get("matches"):
            item = result["matches"][0]
            payload = {"ok": True, "found": True, "text": args.query,
                       "display": display, "scrolls": scrolls,
                       "attempts": attempt + 1, "match": item}
            if args.json:
                print_json(payload)
            else:
                center = item.get("center") or ["?", "?"]
                label = item.get("text") or item.get("desc") or args.query
                print(f"OK 滚动 {scrolls} 次后找到 {label} "
                      f"中心=({center[0]},{center[1]})")
            return 0

        if scrolls >= args.max:
            break
        x = width // 2
        if args.direction == "down":
            y1, y2 = int(height * 0.72), int(height * 0.28)
        else:
            y1, y2 = int(height * 0.28), int(height * 0.72)
        payload = {"x1": x, "y1": y1, "x2": x, "y2": y2, "duration": 400}
        if display > 0:
            payload["display"] = display
        try:
            swiped = client.json("/screen/swipe", "POST", payload)
        except Exception as exc:
            return check({"ok": False, "error": "swipe_failed",
                          "detail": str(exc)}, client, display)
        if not swiped.get("ok"):
            swiped.setdefault("stage", "scroll")
            return check(swiped, client, display)
        scrolls += 1
        time.sleep(0.35)

    last_error = last.get("error") or ("no_match" if last.get("ok") else "?")
    payload = {"ok": False, "error": "scroll_find_timeout", "text": args.query,
               "display": display, "scrolls": scrolls, "last_error": last_error,
               "hint": "已到 --max；可增大 --max、换 --direction，或先 tree --brief 看当前页面"}
    if args.json:
        print_json(payload)
    else:
        print(f"失败：scroll_find_timeout（滚动 {scrolls} 次仍未找到“{args.query}”，"
              f"last={last_error}）")
    return 1


def has_pillow() -> bool:
    try:
        import PIL  # noqa: F401
        return True
    except Exception:
        return False


def image_dimensions(data: bytes):
    """读取 PNG/JPEG 尺寸；优先 Pillow，缺失时用文件头解析。"""
    try:
        from PIL import Image
        with Image.open(io.BytesIO(data)) as image:
            return image.size
    except Exception:
        pass
    if len(data) >= 24 and data[:8] == b"\x89PNG\r\n\x1a\n":
        return struct.unpack(">II", data[16:24])
    if len(data) >= 4 and data[:2] == b"\xff\xd8":
        index = 2
        while index + 9 < len(data):
            if data[index] != 0xFF:
                index += 1
                continue
            marker = data[index + 1]
            index += 2
            if marker in (0xD8, 0xD9):
                continue
            if marker == 0xDA:
                break
            if index + 2 > len(data):
                break
            segment = struct.unpack(">H", data[index:index + 2])[0]
            if marker in (0xC0, 0xC1, 0xC2, 0xC3, 0xC5, 0xC6, 0xC7,
                          0xC9, 0xCA, 0xCB, 0xCD, 0xCE, 0xCF) and index + 7 <= len(data):
                height, width = struct.unpack(">HH", data[index + 3:index + 7])
                return width, height
            index += segment
    return None


def apply_grid(data: bytes, fmt: str, quality: int):
    """用 Pillow 在截图上叠加 0-1000 半透明网格；Pillow 不可用返回 None。"""
    try:
        from PIL import Image, ImageDraw, ImageFont
    except Exception:
        return None
    try:
        image = Image.open(io.BytesIO(data)).convert("RGBA")
    except Exception:
        return None

    width, height = image.size
    overlay = Image.new("RGBA", (width, height), (0, 0, 0, 0))
    draw = ImageDraw.Draw(overlay)
    line_color = (0, 229, 255, 78)
    line_width = max(1, round(width / 1700))

    for step in range(11):
        x = round(step * (width - 1) / 10)
        y = round(step * (height - 1) / 10)
        draw.line([(x, 0), (x, height - 1)], fill=line_color, width=line_width)
        draw.line([(0, y), (width - 1, y)], fill=line_color, width=line_width)

    font_size = max(14, round(width / 80))
    font = None
    for path in ("/system/fonts/Roboto-Regular.ttf", "/system/fonts/Roboto-Bold.ttf",
                 "DejaVuSans.ttf"):
        try:
            font = ImageFont.truetype(path, font_size)
            break
        except Exception:
            continue
    if font is None:
        try:
            font = ImageFont.load_default(size=font_size)
        except Exception:
            font = ImageFont.load_default()

    pad = max(2, font_size // 6)
    for step in range(11):
        label = str(step * 100)
        bbox = draw.textbbox((0, 0), label, font=font)
        text_w = bbox[2] - bbox[0]
        text_h = bbox[3] - bbox[1]
        x = round(step * (width - 1) / 10)
        y = round(step * (height - 1) / 10)

        # 顶部 X 刻度
        tx = min(max(2, x - text_w // 2), max(2, width - text_w - 2))
        ty = 2
        draw.rectangle([tx - pad, ty - pad, tx + text_w + pad, ty + text_h + pad],
                       fill=(0, 0, 0, 145))
        draw.text((tx, ty), label, font=font, fill=(255, 255, 255, 240))

        # 左侧 Y 刻度（0 与顶部 0 重合，跳过）
        if step == 0:
            continue
        tx = 2
        ty = min(max(2, y - text_h // 2), max(2, height - text_h - 2))
        draw.rectangle([tx - pad, ty - pad, tx + text_w + pad, ty + text_h + pad],
                       fill=(0, 0, 0, 145))
        draw.text((tx, ty), label, font=font, fill=(255, 255, 255, 240))

    result = Image.alpha_composite(image, overlay).convert("RGB")
    buffer = io.BytesIO()
    try:
        if fmt in ("jpg", "jpeg"):
            result.save(buffer, "JPEG", quality=max(30, min(quality, 100)))
        else:
            result.save(buffer, "PNG")
    except Exception:
        return None
    return buffer.getvalue()


def shot_meta(client: Client, args, out_size, stream=None) -> None:
    display = getattr(args, "display", 0)
    try:
        screen_w, screen_h = display_size(client, display)
    except Exception:
        screen_w, screen_h = 0, 0
    out_w, out_h = out_size or (0, 0)
    grid = " · 网格 0-1000（配合 --norm）" if args.grid else ""
    prefix = f"虚拟屏 display {display}" if display > 0 else "真实屏幕"
    print(f"-- {prefix} {screen_w}x{screen_h} · 输出图片 {out_w}x{out_h}{grid}",
          file=stream or sys.stdout)


def fetch_shot(client: Client, params, b64: bool = False, attempts: int = 4):
    """截图请求；frame_not_ready 时短重试（1 次初始 + 3 次重试）。"""
    last = None
    for index in range(attempts):
        if b64:
            result = client.json("/screen/shot?" + "&".join(params) + "&b64=1")
            if result.get("ok"):
                return result, None
        else:
            result, ctype = client.raw("/screen/shot?" + "&".join(params))
            if not isinstance(result, dict):
                return result, ctype
        last = result
        if result.get("error") != "frame_not_ready" or index >= attempts - 1:
            break
        time.sleep(0.3 + 0.2 * index)
    return last, None


def cmd_shot(client: Client, args) -> int:
    display = getattr(args, "display", 0)
    server_grid = bool(args.grid and not has_pillow())
    params = [f"format={args.format}", f"quality={args.quality}"]
    if display > 0:
        params.append(f"display={display}")
    if args.max > 0:
        params.append(f"max={args.max}")
    if server_grid:
        params.append("grid=1")

    if args.b64:
        result, _ = fetch_shot(client, params, b64=True)
        if not result.get("ok"):
            return check(result, client, display)
        data = base64.b64decode(result.get("base64", ""))
        if args.grid and not server_grid:
            gridded = apply_grid(data, args.format, args.quality)
            if gridded is None:
                print("Pillow 网格失败，改用服务端网格…", file=sys.stderr)
                params2 = [p for p in params if p != "grid=1"] + ["grid=1"]
                result, _ = fetch_shot(client, params2, b64=True)
                if not result.get("ok"):
                    return check(result, client, display)
                data = base64.b64decode(result.get("base64", ""))
            else:
                data = gridded
                result["base64"] = base64.b64encode(data).decode("ascii")
        print(result.get("base64", ""))
        shot_meta(client, args, image_dimensions(data), stream=sys.stderr)
        return 0

    result, ctype = fetch_shot(client, params, b64=False)
    if isinstance(result, dict):
        return check(result, client, display)
    data = result
    if args.grid and not server_grid:
        gridded = apply_grid(data, args.format, args.quality)
        if gridded is None:
            print("Pillow 网格失败，改用服务端网格…", file=sys.stderr)
            params2 = [p for p in params if p != "grid=1"] + ["grid=1"]
            result2, ctype2 = fetch_shot(client, params2, b64=False)
            if isinstance(result2, dict):
                return check(result2, client, display)
            data = result2
            ctype = ctype2
        else:
            data = gridded

    filename = args.file
    if not filename:
        ext = "jpg" if args.format in ("jpg", "jpeg") else "png"
        filename = os.path.join(VS_TMP_DIR, f"shot.{ext}")
    directory = os.path.dirname(os.path.abspath(filename))
    if directory:
        try:
            os.makedirs(directory, exist_ok=True)
        except OSError as exc:
            print(f"失败：无法创建目录 {directory}（{exc}）", file=sys.stderr)
            return 2
    try:
        with open(filename, "wb") as f:
            f.write(data)
    except OSError as exc:
        print(f"失败：无法写入 {filename}（{exc}）", file=sys.stderr)
        return 2
    print(f"已保存 {filename}（{len(data)} 字节，{ctype}）")
    shot_meta(client, args, image_dimensions(data))
    return 0


# ----------------------------------------------------------------------
# vscreen 子命令
# ----------------------------------------------------------------------

def parse_bootstrap(output: str):
    for line in (output or "").splitlines():
        line = line.strip()
        if line.startswith(VS_BOOTSTRAP_PREFIX):
            try:
                return json.loads(line[len(VS_BOOTSTRAP_PREFIX):])
            except Exception:
                return None
    return None


def parse_core_error(output: str):
    for line in (output or "").splitlines():
        line = line.strip()
        if line.startswith(VS_ERROR_PREFIX):
            return line[len(VS_ERROR_PREFIX):]
    return None


def print_vscreen_status(status: dict) -> None:
    active = bool(status.get("active"))
    registered = bool(status.get("registered"))
    core = status.get("core") or {}
    if active:
        print("  状态      运行中")
        print(f"  display   {status.get('display_id')}")
        print(f"  分辨率    {status.get('width')} x {status.get('height')}"
              f" @ {status.get('density')}")
        pkg = status.get("package") or ""
        if pkg:
            print(f"  前台      {pkg}")
        if status.get("window_count") is not None:
            print(f"  窗口      {status.get('window_count')}")
        print(f"  核心      pid {core.get('pid', status.get('pid'))}"
              f" · 127.0.0.1:{status.get('port')}")
        print(f"  帧        {core.get('frame_seq', status.get('frame_seq', '?'))}"
              f"{'（已有画面）' if core.get('has_frame') else '（尚未出帧）'}")
        state = core.get("display_state")
        if state:
            paused = state != "on" or core.get("interactive") is False
            print(f"  显示状态  {state}"
                  + ("（设备熄屏/休眠，副屏里的应用会被 Android 暂停）" if paused else ""))
        remaining = core.get("idle_remaining_s", status.get("idle_remaining_s"))
        if isinstance(remaining, (int, float)) and remaining >= 0:
            print(f"  闲置剩余  {int(remaining)} 秒后自动销毁（status 不续命）")
        if core.get("last_error"):
            print(f"  最近错误  {str(core.get('last_error'))[:400]}")
    elif registered:
        if status.get("error") == "vscreen_token_mismatch" \
                or core.get("error") == "unauthorized":
            print("  状态      Token 不匹配")
            print(f"  display   {status.get('display_id')}")
            print("  提示      运行 ./droidhand.py vscreen destroy 后 "
                  "vscreen create --force 重建")
        else:
            print("  状态      核心离线（注册残留）")
            print(f"  display   {status.get('display_id')}")
            print("  提示      运行 ./droidhand.py vscreen create 重建，"
                  "或 ./droidhand.py vscreen destroy 清理")
    else:
        print("  状态      未启动")
        print("  提示      运行 ./droidhand.py vscreen create")


def cmd_vscreen_create(client: Client, args) -> int:
    width, height, dpi = args.width, args.height, args.dpi
    if not (320 <= width <= VS_MAX_DIMENSION and 320 <= height <= VS_MAX_DIMENSION):
        die(f"--width/--height 必须在 320-{VS_MAX_DIMENSION} 之间")
    if width * height > VS_MAX_PIXELS:
        die(f"虚拟屏总像素不能超过 {VS_MAX_PIXELS}（当前 {width * height}）")
    if not (120 <= dpi <= 640):
        die("--dpi 必须在 120-640 之间")

    status = {}
    app_error = ""
    try:
        status = client.json("/vscreen/status")
    except Exception as exc:
        app_error = str(exc)
    if status.get("active") and not args.force:
        if args.json:
            print_json({"ok": True, "reused": True, "status": status})
        else:
            print("虚拟屏已在运行（复用现有核心）：")
            print_vscreen_status(status)
        return 0

    # App 不可达或注册丢失时，用状态文件找回仍存活的旧核心，避免创建第二个核心。
    state = load_vscreen_state()
    state_display = int((state or {}).get("display_id") or 0)
    state_alive = bool(state_display and state and not core_gone(state))
    if state_alive:
        if not args.force:
            try:
                registered = client.json("/vscreen/register", "POST", {
                    "port": state.get("port"),
                    "token": state.get("token"),
                    "display_id": state_display,
                    "width": state.get("width"),
                    "height": state.get("height"),
                    "density": state.get("density"),
                    "pid": state.get("pid"),
                    "core_id": state.get("core_id", ""),
                    "started_at": state.get("started_at",
                                            state.get("created_at",
                                                      int(time.time() * 1000))),
                })
            except Exception as exc:
                registered = {"ok": False, "error": "app_unreachable",
                              "detail": str(exc)}
            if registered.get("ok"):
                if args.json:
                    print_json({"ok": True, "reused": True, "recovered": True,
                                "display_id": state_display,
                                "port": state.get("port"), "pid": state.get("pid")})
                else:
                    print("检测到旧虚拟屏核心仍存活，已重新注册并复用：")
                    print(f"  display_id  {state_display}")
                    print(f"  分辨率      {state.get('width')} x {state.get('height')}"
                          f" @ {state.get('density')}")
                    print(f"  核心        pid {state.get('pid')} · "
                          f"127.0.0.1:{state.get('port')}")
                return 0
            die(f"检测到旧虚拟屏核心仍存活（display {state_display}），但无法重新注册："
                f"{registered.get('error') or registered.get('detail') or 'unknown'}；"
                "请先运行 ./droidhand.py vscreen destroy，或加 --force 重建。")
        if not stop_state_core(client, state):
            die("旧虚拟屏核心仍存活且无法安全退出；"
                "请先运行 ./droidhand.py vscreen destroy。")
        clear_vscreen_state()
        state_alive = False

    if app_error and not status:
        die(f"DroidHand App 不可达，且没有可复用的旧核心：{app_error}")

    if status.get("registered") or args.force:
        try:
            cleared = client.json("/vscreen/destroy", "POST", {})
        except Exception:
            cleared = {}
        if cleared.get("kept_registered"):
            die("旧虚拟屏核心可能仍存活，注册线索尚未清除；"
                "请先运行 ./droidhand.py vscreen destroy 确认清理后再 create。")

    if priv_binary() is None:
        die("当前环境没有 priv（Shizuku）；虚拟屏核心必须以 shell 身份启动。")
    try:
        apk = apk_path_via_priv()
    except RuntimeError as exc:
        die(f"读取 DroidHand APK 路径失败：{exc}")

    command = ["/system/bin/app_process", f"-Djava.class.path={apk}",
               "/system/bin", "com.local.droidhand.VsCore", "--launch",
               "--width", str(width), "--height", str(height), "--dpi", str(dpi)]
    if args.idle_exit and args.idle_exit > 0:
        command += ["--idle-exit", str(args.idle_exit)]
    try:
        result = run_priv(command, timeout=90)
    except RuntimeError as exc:
        die(f"启动虚拟屏核心失败：{exc}")
    output = (result.stdout or "") + "\n" + (result.stderr or "")
    if priv_denied(result):
        die(priv_denied_hint() + "\n原始输出：" + redact_secrets(output.strip()[:500]))

    bootstrap = parse_bootstrap(output)
    if bootstrap is None:
        error = parse_core_error(output)
        die("虚拟屏核心启动失败：" + redact_secrets(error or output.strip()[:800]))

    port = int(bootstrap.get("port") or 0)
    token = bootstrap.get("token") or ""
    display_id = int(bootstrap.get("display_id") or 0)
    actual_width = int(bootstrap.get("width") or width)
    actual_height = int(bootstrap.get("height") or height)
    actual_density = int(bootstrap.get("density") or dpi)
    pid = int(bootstrap.get("pid") or 0)
    core_id = bootstrap.get("core_id") or ""
    if port <= 0 or display_id <= 0 or not token:
        core_request(port, token, "/destroy", "POST", {}, 3)
        die("虚拟屏核心返回的 bootstrap 不完整：" + json.dumps(
            redact_secrets(bootstrap), ensure_ascii=False)[:400])

    registered = client.json("/vscreen/register", "POST", {
        "port": port,
        "token": token,
        "display_id": display_id,
        "width": actual_width,
        "height": actual_height,
        "density": actual_density,
        "pid": pid,
        "core_id": core_id,
        "started_at": bootstrap.get("started_at", int(time.time() * 1000)),
    })
    if not registered.get("ok"):
        core_request(port, token, "/destroy", "POST", {}, 3)
        die("核心已启动，但注册到 DroidHand App 失败：" + json.dumps(
            redact_secrets(registered), ensure_ascii=False)[:500])

    save_vscreen_state({
        "port": port,
        "token": token,
        "display_id": display_id,
        "width": actual_width,
        "height": actual_height,
        "density": actual_density,
        "pid": pid,
        "core_id": core_id,
        "apk": apk,
        "created_at": int(time.time() * 1000),
    })

    # 首帧通常几百毫秒内就绪；最多等 2 秒，不阻塞创建结果。
    after = {}
    frame_ready = False
    frame_seq = -1
    deadline = time.monotonic() + 2.0
    while True:
        try:
            after = client.json("/vscreen/status?brief=1")
            core = after.get("core") or {}
            try:
                frame_seq = int(core.get("frame_seq", after.get("frame_seq", -1)))
            except (TypeError, ValueError):
                frame_seq = -1
            if core.get("has_frame"):
                frame_ready = True
        except Exception:
            pass
        if frame_ready or time.monotonic() >= deadline:
            break
        time.sleep(0.2)

    core = after.get("core") or {}
    if core.get("interactive") is False or core.get("display_state") not in (None, "on"):
        print("注意：设备当前熄屏/休眠，Android 会暂停副屏里的应用。"
              "请先点亮屏幕，再运行 ./droidhand.py vscreen create --force。",
              file=sys.stderr)

    if args.json:
        print_json({"ok": True, "created": True, "display_id": display_id,
                    "width": actual_width, "height": actual_height,
                    "density": actual_density, "port": port, "pid": pid,
                    "core_id": core_id, "has_frame": frame_ready,
                    "frame_seq": frame_seq})
    else:
        print("虚拟屏已创建")
        print(f"  display_id  {display_id}")
        print(f"  分辨率      {actual_width} x {actual_height} @ {actual_density}")
        print(f"  核心        pid {pid} · 127.0.0.1:{port}")
        print(f"  首帧        {'已就绪' if frame_ready else '2 秒内未就绪（shot 会自动重试）'}")
        if args.idle_exit and args.idle_exit > 0:
            print(f"  闲置销毁    {args.idle_exit} 秒无操作后自动退出（status 不续命）")
        else:
            print("  闲置销毁    已关闭")
        print("  自动沿用    ./droidhand.py launch 设置 --vscreen")
        print(f"  显式指定    ./droidhand.py tree --display {display_id} / "
              f"shot --display {display_id} --grid")
    return 0


def cmd_vscreen_status(client: Client, args) -> int:
    display = getattr(args, "display", 0)
    path = "/vscreen/status" + (f"?display={display}" if display > 0 else "")
    status = client.json(path)
    if args.json:
        print_json(status)
        return 0 if status.get("ok") else 1
    if not status.get("ok"):
        return check(status)
    print("DroidHand 虚拟屏")
    print_vscreen_status(status)
    metrics = status.get("display") or {}
    if metrics:
        print(f"  显示信息  display {metrics.get('id')} · "
              f"{metrics.get('width')} x {metrics.get('height')}"
              f" @ {metrics.get('density')}")
    return 0


def cmd_vscreen_destroy(client: Client, args) -> int:
    state = load_vscreen_state()
    display_id = (state or {}).get("display_id")
    result = None
    app_error = ""
    try:
        result = client.json("/vscreen/destroy", "POST", {})
    except Exception as exc:
        app_error = str(exc)
        result = {"ok": False, "error": "app_unreachable"}
    if result.get("display_id"):
        display_id = result.get("display_id")
    destroy_requested = bool(result.get("destroyed"))

    if not destroy_requested and state and state.get("port"):
        direct = core_request(state.get("port"), state.get("token"),
                              "/destroy", "POST", {}, 3)
        if isinstance(direct, tuple):
            direct = direct[0]
        if isinstance(direct, dict) and direct.get("ok"):
            destroy_requested = True

    # 先等核心自己退出；只有 /ping 失败且进程确认退出（或 PID 已复用给别的进程）才算清理完成。
    gone = False
    noop = False
    if state:
        for _ in range(16):
            if core_gone(state):
                gone = True
                break
            time.sleep(0.25)
    elif destroy_requested or (
            not result.get("registered")
            and result.get("core_unreachable")
            and not result.get("core_alive")
            and not result.get("pid_alive")):
        # App 已确认核心进程退出并清掉注册（例如状态文件已被 --force 清理）。
        gone = True
    elif (not state and result.get("ok") and not result.get("registered")
          and not result.get("core_unreachable")):
        # 既没有本地状态，也没有注册记录：已经是干净状态。
        gone = True
        noop = True

    # 仍未退出且 PID 确实是 VsCore 时，才允许 kill；否则保留状态可重试。
    if not gone and state and state.get("pid"):
        pid = int(state["pid"])
        if pid_is_vscore(pid):
            try:
                killed = run_priv(["/system/bin/kill", str(pid)], timeout=10)
                if killed.returncode == 0 and not priv_denied(killed):
                    for _ in range(16):
                        if core_gone(state):
                            gone = True
                            break
                        time.sleep(0.25)
            except RuntimeError:
                pass

    destroyed = gone
    state_cleared = False
    if gone:
        clear_vscreen_state()
        state_cleared = True
        # 核心已确认退出，顺手清掉 App 可能保留的注册线索。
        try:
            client.json("/vscreen/destroy", "POST", {})
        except Exception:
            pass

    if args.json:
        payload = dict(result)
        payload["destroyed"] = destroyed
        payload["display_id"] = display_id
        payload["state_cleared"] = state_cleared
        if noop:
            payload["noop"] = True
        if app_error:
            payload["app_error"] = app_error
        print_json(payload)
        return 0 if destroyed else 1
    if destroyed:
        print("虚拟屏未运行（无需销毁）" if noop else "虚拟屏已销毁")
        if display_id:
            print(f"  display_id  {display_id}")
        if state_cleared and not noop:
            print("  核心与状态文件已确认清理")
        return 0
    print("失败：无法确认虚拟屏核心已退出（状态文件已保留，可重试）")
    if app_error:
        print(f"  App 错误：{app_error}")
    if result.get("hint"):
        print(f"  提示：{result.get('hint')}")
    print("  可手动检查：priv dumpsys display | grep 'Display Id='")
    return 1


def cmd_selftest(client: Client, args) -> int:
    failures = 0
    try:
        health = client.json("/health")
    except Exception as exc:
        print(f"FAIL  连接本地桥：{exc}")
        print("      请先打开 DroidHand App，确认“本地 HTTP 服务”开关为开。")
        return 2

    ok = health.get("ok") and health.get("service") == "droidhand"
    print(("PASS" if ok else "FAIL") + "  /health")
    failures += 0 if ok else 1

    accessible = bool(health.get("accessibility"))
    print(("PASS" if accessible else "FAIL") + "  无障碍服务已连接")
    failures += 0 if accessible else 1

    apps = client.json("/apps?launchable=1")
    app_count = apps.get("count", 0)
    print(("PASS" if apps.get("ok") and app_count > 0 else "FAIL")
          + f"  应用列表（{app_count} 个可启动应用）")
    failures += 0 if apps.get("ok") and app_count > 0 else 1

    tree = client.json("/screen/tree?limit=120")
    tree_count = tree.get("count", 0)
    skipped = 0
    if not tree.get("ok") and tree.get("error") == "no_active_window":
        # 从 cccodroid 里跑时，前台往往只有 cccodroid/系统窗口；这不算失败。
        print("SKIP  读屏（当前只有 DroidHand/系统窗口；打开任意应用后再跑）")
        skipped += 1
    else:
        print(("PASS" if tree.get("ok") and tree_count > 0 else "FAIL")
              + f"  读屏（{tree_count} 个节点，{tree.get('windowCount', 0)} 个窗口，"
                f"{tree.get('took_ms', '?')} ms，当前 {tree.get('package', '?')}）")
        failures += 0 if tree.get("ok") and tree_count > 0 else 1

    current = client.json("/screen/current")
    print(("PASS" if current.get("ok") else "FAIL")
          + f"  /screen/current（{current.get('package', '?')}）")
    failures += 0 if current.get("ok") else 1

    if failures == 0:
        if skipped:
            print(f"\n无失败（{skipped} 项跳过）。")
        else:
            print("\n全部通过。")
        return 0
    print(f"\n{failures} 项未通过。")
    return 1


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(
        description="DroidHand 本地控制命令行（127.0.0.1:18765）",
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog=__doc__.split("常用：", 1)[-1])
    parser.add_argument("--url", default=DEFAULT_URL, help="服务地址，默认 %(default)s")
    parser.add_argument("--token", default=DEFAULT_TOKEN, help="访问 Token（推荐用 DROIDHAND_TOKEN 环境变量）")
    parser.add_argument("--timeout", type=float, default=15.0, help="请求超时秒数")
    parser.add_argument("--json", action="store_true", help="输出原始 JSON")

    sub = parser.add_subparsers(dest="command", required=True)

    sub.add_parser("health", help="查看服务与无障碍状态").set_defaults(func=cmd_health)

    p = sub.add_parser("apps", help="列出应用")
    p.add_argument("-q", "--query", default="", help="按名称或包名过滤")
    p.add_argument("--all", action="store_true", help="包含不可启动的应用")
    p.set_defaults(func=cmd_apps)

    p = sub.add_parser("launch", help="按包名或应用名打开应用（可指定虚拟屏）")
    p.add_argument("query")
    add_display_options(p)
    p.add_argument("--wait", type=float, default=0,
                   help="动作后额外等待秒数（透传 wait_ms，服务端最多 3s）")
    p.set_defaults(func=cmd_launch)

    p = sub.add_parser("tree", help="读取当前屏幕结构（默认合并所有应用窗口）")
    p.add_argument("--limit", type=int, default=400)
    p.add_argument("--depth", type=int, default=60)
    p.add_argument("--package", default="", help="只读指定包名的窗口")
    p.add_argument("--raw", action="store_true", help="不过滤，返回原始节点（排查用）")
    p.add_argument("--fallback-uia", action="store_true",
                   help="节点少于 5 个时用 uiautomator dump 兜底（仅主屏）")
    p.add_argument("--brief", action="store_true",
                   help="精简输出：去掉区域等字段，只留文字/中心/动作标记")
    add_display_options(p)
    p.set_defaults(func=cmd_tree)

    p = sub.add_parser("find", help="按文字查找节点")
    p.add_argument("query")
    p.add_argument("--exact", action="store_true")
    p.add_argument("--limit", type=int, default=20)
    p.add_argument("--package", default="", help="只在指定包名的窗口里找")
    p.add_argument("--raw", action="store_true", help="不过滤窗口（排查用）")
    add_display_options(p)
    p.set_defaults(func=cmd_find)

    p = sub.add_parser("wait", help="轮询等待文字出现，命中后返回坐标")
    p.add_argument("--text", required=True, help="要等待的文字")
    p.add_argument("--timeout", type=float, default=10.0, help="超时秒数，默认 10")
    p.add_argument("--interval", type=float, default=0.3, help="轮询间隔秒数，默认 0.3")
    p.add_argument("--exact", action="store_true", help="精确匹配")
    p.add_argument("--package", default="", help="只在指定包名的窗口里找")
    add_display_options(p)
    p.set_defaults(func=cmd_wait)

    p = sub.add_parser("scroll-find", help="滚动查找：查找 → 滑动 → 再查找")
    p.add_argument("query", help="要查找的文字")
    p.add_argument("--max", type=int, default=5, help="最多滑动次数，默认 5")
    p.add_argument("--direction", choices=["down", "up"], default="down",
                   help="down=向下浏览（手指上滑），up=向上浏览")
    p.add_argument("--exact", action="store_true", help="精确匹配")
    p.add_argument("--package", default="", help="只在指定包名的窗口里找")
    add_display_options(p)
    p.set_defaults(func=cmd_scroll_find)

    for name, help_text in (("tap", "点击（坐标或文字）"),
                            ("longpress", "长按（坐标或文字）")):
        p = sub.add_parser(name, help=help_text)
        p.add_argument("xy", nargs="*", type=int, help="坐标 X Y")
        p.add_argument("--text", help="要匹配的文字")
        p.add_argument("--desc", help="要匹配的内容描述")
        p.add_argument("--exact", action="store_true", help="精确匹配")
        p.add_argument("--index", type=int, default=0, help="多个匹配时选第几个")
        p.add_argument("--long", action="store_true", help="长按（tap 的别名）")
        p.add_argument("--package", default="", help="只在指定包名的窗口里找")
        p.add_argument("--raw", action="store_true", help="不过滤窗口（排查用）")
        p.add_argument("--norm", action="store_true",
                       help="坐标按 0-1000 归一化，自动换算成目标显示的真实像素")
        add_display_options(p)
        p.add_argument("--wait", type=float, default=0,
                       help="动作后额外等待秒数（透传 wait_ms，服务端最多 3s）")
        p.set_defaults(func=cmd_tap,
                       long=(name == "longpress"))

    p = sub.add_parser("input", help="向输入框注入文字")
    p.add_argument("text")
    p.add_argument("--x", type=int)
    p.add_argument("--y", type=int)
    p.add_argument("--no-tap", action="store_true", help="给坐标时不先点击")
    p.add_argument("--package", default="", help="只在指定包名的窗口里找输入框")
    p.add_argument("--raw", action="store_true", help="不过滤窗口（排查用）")
    p.add_argument("--norm", action="store_true",
                   help="--x/--y 按 0-1000 归一化，自动换算成目标显示的真实像素")
    p.add_argument("--blind", action="store_true",
                   help="0 节点页面盲贴：点坐标 → 剪贴板 → KEYCODE_PASTE")
    add_display_options(p)
    p.add_argument("--wait", type=float, default=0,
                   help="输入后额外等待秒数（服务端 wait_ms，服务端最多 3s）")
    p.set_defaults(func=cmd_input)

    p = sub.add_parser("swipe", help="滑动")
    p.add_argument("x1", type=int)
    p.add_argument("y1", type=int)
    p.add_argument("x2", type=int)
    p.add_argument("y2", type=int)
    p.add_argument("--duration", type=int, default=300, help="毫秒")
    p.add_argument("--norm", action="store_true",
                   help="四个坐标都按 0-1000 归一化")
    add_display_options(p)
    p.add_argument("--wait", type=float, default=0,
                   help="滑动后额外等待秒数（透传 wait_ms，服务端最多 3s）")
    p.set_defaults(func=cmd_swipe)

    p = sub.add_parser("key", help="全局按键：back/home/recents/notifications/"
                                  "quick_settings/power/lock")
    p.add_argument("key")
    add_display_options(p)
    p.add_argument("--wait", type=float, default=0,
                   help="按键后额外等待秒数（透传 wait_ms，服务端最多 3s）")
    p.set_defaults(func=cmd_key)

    p = sub.add_parser("shot", help="截屏并保存（默认 tmp/shot.jpg）")
    p.add_argument("file", nargs="?", help="保存路径，默认为脚本目录下的 tmp/shot.jpg")
    p.add_argument("--format", choices=["png", "jpg", "jpeg"], default="jpg")
    p.add_argument("--max", type=int, default=0, help="最长边缩放到该像素")
    p.add_argument("--quality", type=int, default=85, help="JPEG 质量 30-100")
    p.add_argument("--b64", action="store_true", help="输出 base64 到标准输出")
    p.add_argument("--grid", action="store_true",
                   help="叠加 0-1000 半透明坐标网格（优先 Pillow，缺失时服务端绘制）")
    add_display_options(p)
    p.set_defaults(func=cmd_shot)

    p = sub.add_parser("current", help="当前前台应用")
    add_display_options(p)
    p.set_defaults(func=cmd_current)

    p = sub.add_parser("vscreen", help="后台虚拟屏：create / status / destroy")
    vs = p.add_subparsers(dest="vscreen_command", required=True)
    vc = vs.add_parser("create", help="通过 priv 启动 shell 虚拟屏核心")
    vc.add_argument("--width", type=int, default=1080)
    vc.add_argument("--height", type=int, default=2340)
    vc.add_argument("--dpi", type=int, default=420)
    vc.add_argument("--idle-exit", type=int, default=600,
                    help="闲置多少秒自动销毁（默认 600），0=不自动退出")
    vc.add_argument("--force", action="store_true", help="先销毁现有的虚拟屏")
    vc.add_argument("--json", action="store_true", default=argparse.SUPPRESS,
                    help=argparse.SUPPRESS)
    vc.set_defaults(func=cmd_vscreen_create)
    vst = vs.add_parser("status", help="查看虚拟屏状态")
    vst.add_argument("--display", type=int, default=0)
    vst.add_argument("--json", action="store_true", default=argparse.SUPPRESS,
                     help=argparse.SUPPRESS)
    vst.set_defaults(func=cmd_vscreen_status)
    vd = vs.add_parser("destroy", help="销毁虚拟屏并清理注册")
    vd.add_argument("--json", action="store_true", default=argparse.SUPPRESS,
                    help=argparse.SUPPRESS)
    vd.set_defaults(func=cmd_vscreen_destroy)

    p = sub.add_parser("selftest", help="一键验收：健康/无障碍/应用/读屏")
    p.set_defaults(func=cmd_selftest)

    # 让 --json 放在子命令后面也生效（例如 tree --json）。
    # default=SUPPRESS 很关键：子命令未显式传 --json 时不能覆盖顶层的 True。
    for subparser in sub.choices.values():
        subparser.add_argument("--json", action="store_true", default=argparse.SUPPRESS,
                               help=argparse.SUPPRESS)

    args = parser.parse_args(argv)
    raw_display = getattr(args, "display", None)
    if raw_display is None:
        args.display = 0
    try:
        client = Client(args.url, args.token, args.timeout)
        if args.command != "health" and not args.token:
            raise RuntimeError("请在 DroidHand 首页复制本机 Token 并设置 DROIDHAND_TOKEN")
        if getattr(args, "vscreen", False) and raw_display is None:
            args.display = resolve_display(client, args)
        return args.func(client, args)
    except urllib.error.HTTPError as exc:
        body = ""
        try:
            body = exc.read().decode("utf-8", "replace")
        except Exception:
            pass
        if exc.code == 401:
            print("失败：Token 不对（HTTP 401）。用 --token 或 DROIDHAND_TOKEN 指定。")
        else:
            print(f"失败：HTTP {exc.code} {body[:300]}")
        return 1
    except urllib.error.URLError as exc:
        print(f"失败：连不上 {client.base}（{exc.reason}）")
        print("      请先打开 DroidHand App，确认“本地 HTTP 服务”开关为开。")
        return 2
    except RuntimeError as exc:
        print(f"失败：{exc}", file=sys.stderr)
        return 2
    except KeyboardInterrupt:
        return 130


if __name__ == "__main__":
    sys.exit(main())
