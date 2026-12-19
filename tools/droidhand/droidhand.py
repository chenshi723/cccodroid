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
import contextlib
import fcntl
import html
import http.client
import io
import json
import mimetypes
import os
import re
import secrets
import shutil
import socket
import struct
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET

try:
    import app_memory as _app_memory
except ImportError:
    _dir = os.path.dirname(os.path.abspath(__file__))
    if _dir not in sys.path:
        sys.path.insert(0, _dir)
    try:
        import app_memory as _app_memory
    except ImportError:
        _app_memory = None

CONFIG_PATH = (
    os.environ.get("DROIDHAND_CONFIG")
    or os.path.join(os.path.expanduser("~"), ".config", "droidhand", "config.json")
)


def load_config(path=None) -> dict:
    target = path or CONFIG_PATH
    try:
        with open(target, "r", encoding="utf-8") as handle:
            data = json.load(handle)
        return data if isinstance(data, dict) else {}
    except Exception:
        return {}


def save_config(data: dict, path=None) -> str:
    target = path or CONFIG_PATH
    directory = os.path.dirname(os.path.abspath(target))
    if directory:
        os.makedirs(directory, mode=0o700, exist_ok=True)
    tmp_path = None
    try:
        with tempfile.NamedTemporaryFile(
            mode="w", encoding="utf-8", dir=directory or ".",
            prefix=".config.", suffix=".tmp", delete=False
        ) as handle:
            tmp_path = handle.name
            os.chmod(tmp_path, 0o600)
            json.dump(data, handle, ensure_ascii=False, indent=2)
            handle.flush()
            os.fsync(handle.fileno())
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


_CONFIG = load_config()
DEFAULT_URL = os.environ.get("DROIDHAND_URL") or _CONFIG.get("url") or "http://127.0.0.1:18765"
DEFAULT_TOKEN = os.environ.get("DROIDHAND_TOKEN") or _CONFIG.get("token") or ""
_URL_EXPLICIT = bool(os.environ.get("DROIDHAND_URL") or _CONFIG.get("url"))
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
_SHOT_SEQ_LOCK = threading.Lock()
_SHOT_SEQ = 0


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


_LOCAL_HTTP = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect())


class CliError(RuntimeError):
    def __init__(self, message: str, error: str = "invalid_arguments",
                 code: int = 2, extra: dict = None):
        super().__init__(message)
        self.error = error
        self.code = code
        self.extra = dict(extra) if extra else {}


def discover_bridge_url(ports=range(18765, 18775), timeout: float = 0.5):
    for port in ports:
        url = f"http://127.0.0.1:{int(port)}"
        req = urllib.request.Request(url + "/health", method="GET")
        try:
            with _LOCAL_HTTP.open(req, timeout=timeout) as resp:
                data = json.loads(resp.read().decode("utf-8"))
            if isinstance(data, dict) and data.get("ok") and data.get("service") == "droidhand":
                return url
        except Exception:
            continue
    return None


class Client:
    def __init__(self, base_url: str, token: str, timeout: float = 30.0):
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
        self._port = port
        self._conn = None
        self._conn_lock = threading.RLock()
        self.last_headers = {}

    def close(self):
        with self._conn_lock:
            self._close_connection()

    def _close_connection(self):
        conn = self._conn
        self._conn = None
        if conn is not None:
            try:
                conn.close()
            except Exception:
                pass

    def _get_connection(self):
        if self._conn is None:
            conn = http.client.HTTPConnection("127.0.0.1", self._port, timeout=self.timeout)
            conn.connect()
            if conn.sock is not None:
                try:
                    conn.sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                except OSError:
                    pass
            self._conn = conn
        else:
            self._conn.timeout = self.timeout
            if self._conn.sock is not None:
                try:
                    self._conn.sock.settimeout(self.timeout)
                except OSError:
                    pass
        return self._conn

    def _request(self, path: str, method: str = "GET", payload=None, extra_headers=None):
        url = self.base + path
        data = None
        headers = {
            "Host": f"127.0.0.1:{self._port}",
            "Connection": "keep-alive",
        }
        if self.token:
            headers["X-DroidHand-Token"] = self.token
        if payload is not None:
            data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            headers["Content-Type"] = "application/json; charset=utf-8"
            headers["Content-Length"] = str(len(data))
        if extra_headers:
            headers.update(extra_headers)

        with self._conn_lock:
            for attempt in range(2):
                reused = self._conn is not None
                try:
                    conn = self._get_connection()
                    conn.request(method, path, body=data, headers=headers)
                    resp = conn.getresponse()
                except (http.client.RemoteDisconnected, http.client.BadStatusLine,
                        ConnectionResetError, BrokenPipeError, EOFError) as exc:
                    self._close_connection()
                    if reused and attempt == 0:
                        continue
                    raise urllib.error.URLError(exc) from exc
                except (TimeoutError, socket.timeout) as exc:
                    self._close_connection()
                    raise urllib.error.URLError(exc) from exc
                except (OSError, http.client.HTTPException) as exc:
                    self._close_connection()
                    raise urllib.error.URLError(exc) from exc

                raw_headers = resp.getheaders()
                hdrs_dict = {k.lower(): v for k, v in raw_headers}
                self.last_headers = hdrs_dict
                ctype = hdrs_dict.get("content-type", "")
                conn_hdr = hdrs_dict.get("connection", "").lower()

                try:
                    if resp.status in (204, 304) or method.upper() == "HEAD":
                        body = b""
                        resp.close()
                    else:
                        body = resp.read()
                except (TimeoutError, socket.timeout) as exc:
                    self._close_connection()
                    raise urllib.error.URLError(exc) from exc
                except (OSError, http.client.HTTPException) as exc:
                    self._close_connection()
                    raise urllib.error.URLError(exc) from exc

                if resp.will_close or conn_hdr == "close" or resp.status >= 400:
                    self._close_connection()

                if resp.status >= 300:
                    raise urllib.error.HTTPError(
                        url, resp.status, resp.reason, resp.headers, io.BytesIO(body)
                    )

                if ctype.startswith("image/"):
                    return body, ctype
                try:
                    return json.loads(body.decode("utf-8")), ctype
                except Exception:
                    return body, ctype

    @staticmethod
    def _http_error_json(exc: urllib.error.HTTPError):
        if exc.code < 400:
            return None, ""
        raw_body = b""
        try:
            raw_body = exc.read()
        except Exception:
            pass
        exc._cached_body = raw_body
        ctype = exc.headers.get("Content-Type", "") if exc.headers else ""
        try:
            parsed = json.loads(raw_body.decode("utf-8"))
        except Exception:
            return None, ctype
        if isinstance(parsed, dict):
            parsed["ok"] = False
            parsed["http"] = exc.code
            try:
                exc.close()
            except Exception:
                pass
            return parsed, ctype
        return None, ctype

    def json(self, path: str, method: str = "GET", payload=None) -> dict:
        try:
            result, _ = self._request(path, method, payload)
        except urllib.error.HTTPError as exc:
            parsed, _ = self._http_error_json(exc)
            if parsed is not None:
                return parsed
            raise
        if isinstance(result, dict):
            return result
        return {"ok": False, "error": "non_json_response"}

    def raw(self, path: str, extra_headers=None):
        try:
            if extra_headers is not None:
                return self._request(path, extra_headers=extra_headers)
            return self._request(path)
        except urllib.error.HTTPError as exc:
            parsed, ctype = self._http_error_json(exc)
            if parsed is not None:
                return parsed, ctype
            raise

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


def die(message: str, code: int = 2, error: str = "invalid_arguments", **extra):
    raise CliError(message, error=error, code=code, extra=extra)


def check(result: dict, client: "Client" = None, display: int = 0,
          json_mode: bool = False) -> int:
    if result.get("ok"):
        return 0
    if json_mode:
        print_json(result)
        return 1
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


_SECRET_KEYS = frozenset({
    "token", "confirm_token", "core_id", "x-droidhand-token", "x-droidhand-vscreen",
    "password", "passcode", "secret", "bearer",
})
_SECRET_JSON_RE = re.compile(
    r'("(?:token|confirm_token|core_id|x-droidhand-token|x-droidhand-vscreen|password|passcode|secret|bearer)"\s*:\s*)"[^"\r\n]*(?:"|$)',
    re.IGNORECASE,
)
_SECRET_HEADER_RE = re.compile(
    r'((?:X-DroidHand-Token|X-DroidHand-Vscreen)\s*[:=]\s*)'
    r'(?:"[^"\r\n]*(?:"|$)|\'[^\'\r\n]*(?:\'|$)|[^\s"\'\r\n,;]+)',
    re.IGNORECASE,
)
_SECRET_KV_RE = re.compile(
    r'(\b(?:token|confirm_token|core_id|password|passcode|secret)\s*[:=]\s*)'
    r'(?:"[^"\r\n]*(?:"|$)|\'[^\'\r\n]*(?:\'|$)|[^\s"\'\r\n,;&]+)',
    re.IGNORECASE,
)
_BEARER_RE = re.compile(r'(\bBearer\s+)[^\s"\'\r\n,;]+', re.IGNORECASE)


def redact_secrets(value):
    """错误输出脱敏：bootstrap/日志/响应头/口令里的敏感值只保留占位符。"""
    if isinstance(value, dict):
        result = {}
        for key, item in value.items():
            if (isinstance(key, str) and key.lower() in _SECRET_KEYS
                    and item and not isinstance(item, bool)):
                result[key] = "***"
            else:
                result[key] = redact_secrets(item)
        return result
    if isinstance(value, list):
        return [redact_secrets(item) for item in value]
    if isinstance(value, tuple):
        return tuple(redact_secrets(item) for item in value)
    if isinstance(value, str):
        text = _SECRET_JSON_RE.sub(r'\1"***"', value)
        text = _SECRET_HEADER_RE.sub(r'\1***', text)
        text = _SECRET_KV_RE.sub(r'\1***', text)
        text = _BEARER_RE.sub(r'\1***', text)
        return text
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
        raise RuntimeError("priv_timeout" + (f": {redact_secrets(detail).strip()[:200]}" if detail else ""))


def _coerce_text(value) -> str:
    if value is None:
        return ""
    if isinstance(value, (bytes, bytearray)):
        return bytes(value).decode("utf-8", "replace")
    return str(value)


def priv_denied(result) -> bool:
    if result is None:
        return False
    text = _coerce_text(result.stdout) + _coerce_text(result.stderr)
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
    raise RuntimeError("pm_path_failed: " + redact_secrets(output).strip()[:200])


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


_VS_THREAD_LOCK = threading.RLock()
_VS_LOCK_LOCAL = threading.local()


@contextlib.contextmanager
def _vscreen_state_lock():
    state_dir = os.path.dirname(os.path.abspath(VS_STATE_FILE))
    os.makedirs(state_dir, exist_ok=True)
    lock_path = os.path.join(state_dir, "vscreen-state.lock")
    with _VS_THREAD_LOCK:
        depths = getattr(_VS_LOCK_LOCAL, "depths", None)
        if depths is None:
            depths = {}
            _VS_LOCK_LOCAL.depths = depths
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
            yield
        finally:
            depths[lock_path] = depth
            if depth == 0:
                depths.pop(lock_path, None)
                try:
                    fcntl.flock(fd, fcntl.LOCK_UN)
                finally:
                    os.close(fd)


def load_vscreen_state():
    with _vscreen_state_lock():
        try:
            with open(VS_STATE_FILE, "r", encoding="utf-8") as handle:
                return json.load(handle)
        except Exception:
            return None


def save_vscreen_state(state):
    with _vscreen_state_lock():
        state_dir = os.path.dirname(os.path.abspath(VS_STATE_FILE))
        os.makedirs(state_dir, exist_ok=True)
        tmp_path = None
        try:
            with tempfile.NamedTemporaryFile(
                mode="w", encoding="utf-8", dir=state_dir,
                prefix=".vscreen-state.", suffix=".tmp", delete=False
            ) as handle:
                tmp_path = handle.name
                os.chmod(tmp_path, 0o600)
                json.dump(state, handle, ensure_ascii=False, indent=2)
                handle.flush()
                os.fsync(handle.fileno())
            os.chmod(tmp_path, 0o600)
            os.replace(tmp_path, VS_STATE_FILE)
            tmp_path = None
        finally:
            if tmp_path:
                try:
                    os.unlink(tmp_path)
                except OSError:
                    pass


def clear_vscreen_state():
    with _vscreen_state_lock():
        try:
            os.unlink(VS_STATE_FILE)
        except FileNotFoundError:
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
    if result.returncode == 0:
        return True
    output = ((result.stderr or "") + (result.stdout or "")).lower()
    if "no such process" in output or "esrch" in output:
        return False
    return None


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
    if port:
        ping = core_request(port, state.get("token"), "/ping", timeout=0.6)
        if isinstance(ping, tuple):
            ping = ping[0]
        if (isinstance(ping, dict) and ping.get("ok")
                and ping.get("service") == "droidhand-vscreen"):
            expected_display = state.get("display_id")
            ping_display = ping.get("display_id")
            if expected_display is None or ping_display is None:
                return False
            try:
                if int(ping_display) == int(expected_display):
                    return False
            except (TypeError, ValueError):
                pass
    return core_process_gone(state.get("pid"))


class _StaleVscreenError(Exception):
    def __init__(self, result: dict):
        super().__init__(str(result.get("error") or "stale_vscreen"))
        self.result = result


class _OptimisticVscreenClient:
    """拦截首次因乐观读状态过期引起的 core_unreachable/display_mismatch，便于自动刷新重试一次。"""
    def __init__(self, client: Client):
        self._client = client
        self._armed = True

    def __getattr__(self, name):
        return getattr(self._client, name)

    def json(self, path: str, method: str = "GET", payload=None) -> dict:
        res = self._client.json(path, method, payload)
        if (self._armed and isinstance(res, dict) and not res.get("ok")
                and res.get("error") in ("core_unreachable", "display_mismatch")):
            self._armed = False
            raise _StaleVscreenError(res)
        return res

    def raw(self, path: str, extra_headers=None):
        res, ctype = (self._client.raw(path, extra_headers)
                      if extra_headers is not None else self._client.raw(path))
        if (self._armed and isinstance(res, dict) and not res.get("ok")
                and res.get("error") in ("core_unreachable", "display_mismatch")):
            self._armed = False
            raise _StaleVscreenError(res)
        return res, ctype


def resolve_display(client: "Client", args, force_refresh: bool = False) -> int:
    """显式 --display 优先；--vscreen 默认乐观读取本地状态文件，失败时再向 /vscreen/status 刷新。"""
    display = int(getattr(args, "display", 0) or 0)
    if not getattr(args, "vscreen", False):
        return display
    if not force_refresh and display > 0:
        return display

    state = load_vscreen_state()
    if not force_refresh and isinstance(state, dict):
        saved_display = int(state.get("display_id") or 0)
        if saved_display > 0:
            args._vscreen_optimistic = True
            return saved_display

    try:
        status = client.json("/vscreen/status?brief=1")
    except Exception as exc:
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
        if isinstance(state, dict):
            updated = dict(state)
        else:
            updated = {}
        changed = (updated.get("display_id") != display)
        for key in ("display_id", "width", "height", "density", "port", "pid"):
            if status.get(key) is not None:
                if updated.get(key) != status.get(key):
                    changed = True
                updated[key] = status.get(key)
        if changed and updated.get("display_id"):
            try:
                save_vscreen_state(updated)
            except Exception:
                pass
        return display
    if status.get("registered"):
        raise RuntimeError("虚拟屏核心离线（注册残留）；先运行 ./droidhand.py vscreen status，"
                           "再 vscreen create 或 vscreen destroy")
    if isinstance(state, dict):
        try:
            clear_vscreen_state()
        except Exception:
            pass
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
        if core.get("interactive") is False or state in ("off", "doze", "doze_suspend", "dim"):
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
    direct = None
    if state.get("port"):
        direct = core_request(state.get("port"), state.get("token"),
                              "/destroy", "POST", {}, 3)
        if isinstance(direct, tuple):
            direct = direct[0]
    if direct is not None:
        for _ in range(20):
            if core_gone(state):
                return True
            time.sleep(0.25)
    elif core_gone(state):
        return True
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


def validate_norm_coords(values, axis_names=None) -> tuple:
    """在发起任何 HTTP 请求前校验 0-1000 归一化坐标范围。"""
    out = []
    for index, raw in enumerate(values):
        try:
            val = int(raw)
        except (TypeError, ValueError):
            die(f"--norm 坐标必须为整数（收到 {raw}）", code=2, error="invalid_arguments")
        axis = (axis_names[index] if axis_names and index < len(axis_names)
                else ("X" if index % 2 == 0 else "Y"))
        if val < 0 or val > 1000:
            die(f"--norm {axis} 坐标必须在 0-1000 之间（收到 {val}）",
                code=2, error="invalid_arguments")
        out.append(val)
    return tuple(out)


def add_write_action_options(parser, include_ref: bool = False):
    parser.add_argument("--observe", choices=["auto", "diff", "full", "visual", "none"],
                        default=None, help="动作后单轮闭环观察模式")
    parser.add_argument("--policy", choices=["normal", "safe"], default=None,
                        help="安全策略（safe 对高危动作要求确认令牌）")
    parser.add_argument("--dry-run", action="store_true",
                        help="仅预览目标区域并截图，不执行真实动作")
    parser.add_argument("--confirm-token", default="",
                        help="30s 单次有效的 L2 高危确认令牌")
    if include_ref:
        parser.add_argument("--ref", default="", help="紧凑节点句柄（如 @e5）")
        parser.add_argument("--rev", type=int, default=None, help="期望快照版本号")
        parser.add_argument("--sig", default="", help="期望元素指纹 sig（防误触）")


def apply_write_options(payload: dict, args, include_ref: bool = False) -> dict:
    observe = getattr(args, "observe", None)
    if observe:
        payload["observe"] = observe
    policy = getattr(args, "policy", None)
    if policy:
        payload["policy"] = policy
    if getattr(args, "dry_run", False):
        payload["dry_run"] = True
    confirm_token = getattr(args, "confirm_token", "") or ""
    if confirm_token:
        payload["confirm_token"] = confirm_token
    if include_ref:
        ref = getattr(args, "ref", "") or ""
        if ref:
            payload["ref"] = ref
        rev = getattr(args, "rev", None)
        if rev is not None:
            payload["rev"] = int(rev)
        sig = getattr(args, "sig", "") or ""
        if sig:
            payload["sig"] = sig
    add_wait(payload, args)
    return payload


def norm_to_pixels(value: int, size: int, axis: str) -> int:
    """0-1000 归一化坐标换算成像素；1000 对应最后一行/列。"""
    if value < 0 or value > 1000:
        die(f"--norm {axis} 坐标必须在 0-1000 之间（收到 {value}）")
    return min(size - 1, max(0, round(value * (size - 1) / 1000)))


def resolve_norm(client: Client, values, display: int = 0) -> tuple:
    """把成对的归一化坐标 (x1,y1,x2,y2...) 换成真实像素（副屏用自身分辨率）。"""
    validate_norm_coords(values)
    width, height = display_size(client, display)
    result = []
    for index, value in enumerate(values):
        if index % 2 == 0:
            result.append(norm_to_pixels(value, width, "X"))
        else:
            result.append(norm_to_pixels(value, height, "Y"))
    return tuple(result)


def cmd_health(client: Client, args) -> int:
    result = _capture_last_result(args, client.json("/health"))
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
    result = _capture_last_result(args, client.json("/apps" + query))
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


def _print_observation(obs: dict):
    if not isinstance(obs, dict):
        return
    mode = obs.get("mode", "")
    rev = obs.get("rev", "?")
    pkg = obs.get("package", "")
    tier = obs.get("tier", 0)
    print(f"  [observe={mode} rev={rev} tier={tier} pkg={pkg}]")
    if obs.get("compact_text"):
        for line in str(obs["compact_text"]).splitlines()[:20]:
            print(f"    {line}")
    elif obs.get("diff"):
        for item in (obs.get("diff") or [])[:15]:
            print(f"    {item}")


def _capture_last_result(args, result):
    if isinstance(result, dict):
        args._last_result = result
    return result


def cmd_launch(client: Client, args) -> int:
    payload = {"name": args.query}
    display = getattr(args, "display", 0)
    if display > 0:
        payload["display"] = display
    apply_write_options(payload, args)
    result = _capture_last_result(args, client.json("/app/launch", "POST", payload))
    if args.json:
        print_json(result)
        return 0 if result.get("ok") else 1
    if not result.get("ok"):
        return check(result, client, display)
    suffix = f" · display {display}" if display > 0 else ""
    print(f"已打开 {result.get('label')} ({result.get('package')}){suffix}")
    if result.get("observation"):
        _print_observation(result["observation"])
    return 0


COMPANION_HOST_PACKAGES = frozenset({"ha.chi.neo", "ha.chi.codnexture"})
UIA_HOST_PACKAGES = frozenset({
    "ha.chi.neo",
    "ha.chi.codnexture",
    "ha.chi.mia",
    "cc.codroid",
    "cc.fork.v4",
})
UIA_SYSTEM_BLOCKED_PACKAGES = frozenset({"com.local.droidhand", "com.android.systemui"})
UIA_BLOCKED_PACKAGES = set(UIA_HOST_PACKAGES | UIA_SYSTEM_BLOCKED_PACKAGES)
UIA_PROTECTED_PACKAGES = frozenset({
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
UIA_IME_HINTS = ("inputmethod", "inputservice", ".ime", ".input")


def is_protected_package(pkg: str) -> bool:
    if not pkg:
        return False
    return pkg in UIA_PROTECTED_PACKAGES or pkg.startswith("keepass2android.")


def _allow_companion_hosts() -> bool:
    return os.environ.get("DROIDHAND_ALLOW_COMPANION_HOSTS", "").strip() == "1"


def is_host_package(pkg: str) -> bool:
    if not pkg or pkg not in UIA_HOST_PACKAGES:
        return False
    if _allow_companion_hosts() and pkg in COMPANION_HOST_PACKAGES:
        return False
    return True


def _is_uia_blocked_package(pkg: str) -> bool:
    return bool(pkg and (is_host_package(pkg) or pkg in UIA_SYSTEM_BLOCKED_PACKAGES))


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
    if is_protected_package(package_filter):
        return {"ok": False, "error": "protected_package_blocked",
                "package": package_filter,
                "hint": "受保护应用窗口（支付/银行/2FA/密码/授权）禁止读取"}
    if shutil.which("priv") is None:
        return {"ok": False, "error": "priv_not_available",
                "hint": "当前环境没有 priv（Shizuku）；请在 cccodroid 设置里启用 Shizuku"}
    xml_path = f"/data/local/tmp/droidhand-uia-{os.getpid()}-{secrets.token_hex(6)}.xml"
    started = time.monotonic()
    dump = None
    cat = None
    try:
        try:
            dump = subprocess.run(
                ["priv", "--", "uiautomator", "dump", xml_path],
                capture_output=True, text=True, timeout=30)
        except FileNotFoundError:
            return {"ok": False, "error": "priv_not_available"}
        except subprocess.TimeoutExpired:
            return {"ok": False, "error": "uiautomator_timeout",
                    "hint": "uiautomator dump 超过 30 秒；可稍后重试或改用 shot + 坐标 tap"}

        if priv_denied(dump):
            return {"ok": False, "error": "priv_denied", "detail": priv_denied_hint()}

        try:
            cat = subprocess.run(["priv", "--", "cat", xml_path],
                                 capture_output=True, timeout=20)
        except FileNotFoundError:
            return {"ok": False, "error": "priv_not_available"}
        except subprocess.TimeoutExpired:
            return {"ok": False, "error": "uiautomator_read_timeout",
                    "hint": "读取 dump 文件超时；可重试或改用 shot + 坐标 tap"}

        if priv_denied(cat):
            return {"ok": False, "error": "priv_denied", "detail": priv_denied_hint()}
    finally:
        try:
            subprocess.run(["priv", "--", "rm", "-f", xml_path],
                           capture_output=True, timeout=10)
        except Exception:
            pass

    if dump.returncode != 0 or cat.returncode != 0 or not cat.stdout:
        detail = redact_secrets((dump.stderr or dump.stdout or "")).strip()[:300]
        return {"ok": False, "error": "uiautomator_dump_failed", "detail": detail,
                "hint": "确认 Shizuku 已启动并授权；或改用 shot + 坐标 tap"}

    try:
        root = ET.fromstring(cat.stdout)
    except ET.ParseError as exc:
        return {"ok": False, "error": "uiautomator_xml_invalid", "detail": str(exc)}

    for element in root.iter("node"):
        pkg = element.get("package", "")
        if is_protected_package(pkg):
            return {"ok": False, "error": "protected_package_blocked",
                    "package": pkg,
                    "hint": "受保护应用窗口（支付/银行/2FA/密码/授权）禁止读取"}

    nodes = []
    lines = []
    packages = []
    all_packages = []
    for element in root.iter("node"):
        pkg = element.get("package", "")
        if pkg and pkg not in all_packages:
            all_packages.append(pkg)
        if is_host_package(pkg):
            continue
        if package_filter:
            if pkg != package_filter:
                continue
        elif not raw:
            if _is_uia_blocked_package(pkg):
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
        checked = element.get("checked") == "true"
        selected = element.get("selected") == "true"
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
            item["checked"] = checked
        if selected:
            item["selected"] = True
        if not enabled:
            item["enabled"] = False
        if password:
            item["password"] = True
        nodes.append(item)

        lines.append(_format_tree_node_line(item, multi=False, norm=False))
        if len(nodes) >= limit:
            break

    took_ms = int((time.monotonic() - started) * 1000)
    if not nodes:
        only_own = all_packages and all(_is_uia_blocked_package(p)
                                        or any(h in p.lower() for h in UIA_IME_HINTS)
                                        for p in all_packages)
        result = {"ok": False,
                  "error": "uiautomator_only_system_windows" if only_own else "uiautomator_empty",
                  "captured_packages": [p for p in all_packages if not is_protected_package(p)],
                  "detail": redact_secrets(dump.stdout or dump.stderr or "").strip()[:300]}
        if only_own:
            result["hint"] = ("uiautomator 只抓到自身/系统浮窗；把宿主应用切到后台，"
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


def _is_actionable_node(item: dict) -> bool:
    return bool(
        item.get("clickable")
        or item.get("long_clickable")
        or item.get("editable")
        or item.get("scrollable")
        or item.get("checkable")
    )


def _px_to_norm(value: int, size: int) -> int:
    if size <= 1:
        return 0
    return min(1000, max(0, round(value * 1000 / (size - 1))))


def _tree_screen_size(client: Client, result: dict, display: int):
    screen = result.get("screen")
    if isinstance(screen, (list, tuple)) and len(screen) >= 2:
        try:
            w, h = int(screen[0]), int(screen[1])
            if w > 0 and h > 0:
                return w, h
        except (TypeError, ValueError):
            pass
    return display_size(client, display)


def _format_tree_node_line(item: dict, multi: bool = False, norm: bool = False) -> str:
    index = item.get("id", "?")
    line = f"[{index}]"
    if multi and item.get("window") is not None:
        line += f"[w{item['window']}]"
    label = item.get("text") or item.get("desc") or ""
    if item.get("password") and not label:
        label = "[PASSWORD]"
    if label:
        clean_label = str(label).replace("\n", " ").replace('"', "'")
        line += f' "{clean_label}"'
    agg = item.get("agg") or ""
    if agg:
        clean_agg = str(agg).replace("\n", " ").replace('"', "'")
        line += f' 子文本="{clean_agg}"'
    if item.get("clickable"):
        line += " 可点击"
    if item.get("long_clickable"):
        line += " 可长按"
    if item.get("editable"):
        line += " 可输入"
    if item.get("scrollable"):
        line += " 可滚动"
    if item.get("checkable"):
        line += " 已勾选" if item.get("checked") else " 未勾选"
    if item.get("selected"):
        line += " 已选中"
    if item.get("enabled") is False:
        line += " 已禁用"
    if item.get("visible") is False:
        line += " 不可见"
    if item.get("area") is False:
        line += " 无面积"
    if norm and item.get("norm_center") and item.get("norm_bounds"):
        center = item["norm_center"]
        bounds = item["norm_bounds"]
    else:
        center = item.get("center") or [0, 0]
        bounds = item.get("bounds") or [0, 0, 0, 0]
    line += (f" 中心=({center[0]},{center[1]})"
             f" 区域=({bounds[0]},{bounds[1]},{bounds[2]},{bounds[3]})")
    return line


def _apply_tree_transforms(client: Client, result: dict, args, display: int) -> dict:
    if not result.get("ok"):
        return result
    want_norm = bool(getattr(args, "norm", False))
    want_actionable = bool(getattr(args, "actionable", False))
    nodes = result.get("nodes")
    if not isinstance(nodes, list):
        return result

    transformed = dict(result)
    already_actionable = bool(result.get("actionable_only"))
    if want_actionable and not already_actionable:
        nodes = [dict(n) for n in nodes if _is_actionable_node(n)]
        transformed["nodes"] = nodes
        transformed["count"] = len(nodes)
        transformed["actionable_only"] = True
    else:
        nodes = [dict(n) for n in nodes]
        transformed["nodes"] = nodes
        if want_actionable:
            transformed["actionable_only"] = True

    need_local_norm = want_norm and any(
        not (isinstance(item.get("norm_center"), (list, tuple))
             and isinstance(item.get("norm_bounds"), (list, tuple)))
        for item in nodes
    )
    if want_norm:
        if need_local_norm:
            width, height = _tree_screen_size(client, transformed, display)
            for item in nodes:
                center = item.get("center")
                if not isinstance(item.get("norm_center"), (list, tuple)) \
                        and isinstance(center, (list, tuple)) and len(center) >= 2:
                    item["norm_center"] = [
                        _px_to_norm(int(center[0]), width),
                        _px_to_norm(int(center[1]), height),
                    ]
                bounds = item.get("bounds")
                if not isinstance(item.get("norm_bounds"), (list, tuple)) \
                        and isinstance(bounds, (list, tuple)) and len(bounds) >= 4:
                    item["norm_bounds"] = [
                        _px_to_norm(int(bounds[0]), width),
                        _px_to_norm(int(bounds[1]), height),
                        _px_to_norm(int(bounds[2]), width),
                        _px_to_norm(int(bounds[3]), height),
                    ]
        transformed["norm"] = True

    if (want_actionable and not already_actionable) or need_local_norm or (
            (want_actionable or want_norm) and not transformed.get("text")):
        multi = bool(transformed.get("multiWindow"))
        lines = [_format_tree_node_line(item, multi=multi, norm=want_norm) for item in nodes]
        transformed["text"] = ("\n".join(lines) + "\n") if lines else ""
    return transformed


def cmd_tree(client: Client, args) -> int:
    display = getattr(args, "display", 0)
    want_norm = bool(getattr(args, "norm", False))
    want_actionable = bool(getattr(args, "actionable", False))
    want_compact = bool(getattr(args, "compact", False))
    want_brief = bool(getattr(args, "brief", False))
    want_important = bool(getattr(args, "important", False))
    diff_from = getattr(args, "diff_from", None)
    params = [f"limit={args.limit}", f"depth={args.depth}"]
    if display > 0:
        params.append(f"display={display}")
    if args.package:
        params.append("package=" + urllib.parse.quote(args.package))
    if args.raw:
        params.append("raw=1")
    if want_norm:
        params.append("norm=1")
    if want_actionable:
        params.append("actionable=1")
    if want_brief:
        params.append("brief=1")
    if want_compact:
        params.append("compact=1")
    if want_important:
        params.append("important=1")
    if diff_from is not None:
        params.append(f"diff_from={int(diff_from)}")
    if not (args.json or want_norm or want_actionable or want_compact):
        # 非 JSON 且不需要 norm/actionable/compact 时，只需要 text；不再让服务端构造完整 nodes 数组。
        params.append("text_only=1")
    result = client.json("/screen/tree?" + "&".join(params))
    used_uia = False
    need_fallback = (display <= 0 and args.fallback_uia
                     and (not result.get("ok") or result.get("count", 0) < 5))
    if display > 0 and args.fallback_uia and not result.get("ok"):
        print("提示：uiautomator 不支持指定副屏；--fallback-uia 在 --display 下已跳过。",
              file=sys.stderr)
    if need_fallback:
        uia_res = uia_tree(args.package, args.raw, args.limit)
        if (uia_res.get("ok")
                or not result.get("ok")
                or uia_res.get("error") == "protected_package_blocked"):
            result = uia_res
            used_uia = bool(uia_res.get("ok"))
        else:
            result = dict(result)
            result["uia_fallback_error"] = uia_res.get("error", "uiautomator_failed")
            if uia_res.get("detail"):
                result["uia_fallback_detail"] = uia_res["detail"]
    result.setdefault("source", "accessibility")
    result = _apply_tree_transforms(client, result, args, display)
    _capture_last_result(args, result)

    if args.json:
        print_json(result)
        if not used_uia and result.get("ok"):
            low_node_hint(result.get("count", 0))
        return 0 if result.get("ok") else 1
    if not result.get("ok"):
        return check(result, client, display)
    if want_compact and result.get("compact_text") is not None:
        text = result.get("compact_text", "")
    else:
        text = result.get("text", "")
        if want_brief:
            text = brief_tree_text(text)
    if text:
        print(text, end="" if text.endswith("\n") else "\n")
    else:
        print("（没有可读节点）")
    window_count = result.get("windowCount") or 0
    window_part = f" · {window_count} 个窗口" if window_count else ""
    source_part = " · uiautomator 兜底" if result.get("source") == "uiautomator" else ""
    display_part = f" · display {display}" if display > 0 else ""
    rev_part = f" · rev={result['rev']}" if result.get("rev") is not None else ""
    print(f"-- {result.get('package', '')} · {result.get('count', 0)} 个节点"
          f"{window_part}{source_part}{display_part}{rev_part} · {result.get('took_ms', '?')} ms"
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
    ref = getattr(args, "ref", "") or ""
    if xy:
        if len(xy) != 2:
            die("坐标必须成对给出：tap X Y")
        if getattr(args, "norm", False):
            x, y = validate_norm_coords(xy, ("X", "Y"))
            payload["x"] = x
            payload["y"] = y
            payload["norm"] = True
        else:
            payload["x"] = xy[0]
            payload["y"] = xy[1]
    elif ref:
        payload["ref"] = ref
    elif getattr(args, "text", None):
        payload["text"] = args.text
    elif getattr(args, "desc", None):
        payload["desc"] = args.desc
    else:
        die("请给出坐标 X Y，或用 --ref / --text / --desc 指定目标")
    anchor = getattr(args, "anchor", "") or ""
    if anchor:
        payload["anchor"] = anchor
    apply_write_options(payload, args, include_ref=True)
    return payload


def cmd_tap(client: Client, args) -> int:
    endpoint = "/screen/longpress" if args.long else "/screen/tap"
    payload = build_target_payload(client, args)
    result = _capture_last_result(args, client.json(endpoint, "POST", payload))
    if args.json:
        print_json(result)
        return 0 if result.get("ok") else 1
    display = getattr(args, "display", 0)
    if not result.get("ok"):
        return check(result, client, display)
    method = result.get("method", result.get("action", "tap"))
    target = result.get("text") or result.get("ref") or result.get("center") or ""
    suffix = f" · display {display}" if display > 0 else ""
    print(f"OK {method} {target}{suffix}")
    if result.get("observation"):
        _print_observation(result["observation"])
    return 0


def blind_input(client: Client, text: str, x: int, y: int, auto: bool = False,
                tap_first: bool = True, display: int = 0) -> dict:
    """0 节点页面的盲贴：点坐标 → 写剪贴板 → KEYCODE_PASTE(279)。

    文本走 JSON UTF-8 到 /clipboard，由 DroidHand 的 ClipboardManager 写入，
    可以完整支持中文和标点；粘贴键定向发往 --display 指定副屏。
    剪贴板只在所有粘贴路径结束后清理，避免先清空再回退导致“假成功”。
    """
    started = time.monotonic()
    if display <= 0 and priv_binary() is None:
        return {"ok": False, "error": "priv_not_available", "stage": "precheck",
                "detail": "当前环境没有 priv（Shizuku）", "method": "blind_paste",
                "coords": [x, y], "display": display, "clipboard_cleared": False,
                "hint": "主屏盲贴需要 Shizuku（priv）注入 KEYCODE_PASTE；请在宿主设置里启用 Shizuku"}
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
                    detail = redact_secrets(pasted.stderr or pasted.stdout or "").strip()[:300]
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
    ref = getattr(args, "ref", "") or ""
    norm_used = bool(args.norm)
    display = getattr(args, "display", 0)

    if args.norm:
        if x is None or y is None:
            if args.blind:
                die("--blind 与 --norm 需要同时给出 --x 和 --y")
            if x is not None or y is not None:
                die("--norm 需要同时给出 --x 和 --y")
        else:
            x, y = validate_norm_coords((x, y), ("X", "Y"))

    if args.blind:
        if (x is None or y is None) and not ref:
            die("--blind 需要同时给出 --x 和 --y（或 --ref；归一化坐标请再加 --norm）")
        if display > 0:
            payload = {
                "text": text,
                "display": display,
                "tap": not args.no_tap,
            }
            if x is not None and y is not None:
                payload["x"] = x
                payload["y"] = y
            if norm_used:
                payload["norm"] = True
            if getattr(args, "submit", False):
                payload["submit"] = True
            if getattr(args, "restore_clipboard", False):
                payload["restore_clipboard"] = True
            apply_write_options(payload, args, include_ref=True)
            result = client.json("/screen/blind_input", "POST", payload)
            if not result.get("ok") and result.get("error") == "not_found" and x is not None and y is not None:
                px, py = resolve_norm(client, (x, y), display) if norm_used else (x, y)
                result = blind_input(client, text, px, py, auto=False,
                                     tap_first=not args.no_tap, display=display)
        else:
            # 主屏：先试 /screen/blind_input（若内置 DroidHandImeService 已就绪可单轮完成），
            # 否则返回 priv_required 后回退本地 blind_input()。
            payload = {"text": text, "display": 0, "tap": not args.no_tap}
            if x is not None and y is not None:
                payload["x"] = x
                payload["y"] = y
            if norm_used:
                payload["norm"] = True
            if getattr(args, "submit", False):
                payload["submit"] = True
            if getattr(args, "restore_clipboard", False):
                payload["restore_clipboard"] = True
            apply_write_options(payload, args, include_ref=True)
            result = client.json("/screen/blind_input", "POST", payload)
            if not result.get("ok") and result.get("error") in ("priv_required", "not_found"):
                if x is None or y is None:
                    if not args.no_tap:
                        result = {
                            "ok": False,
                            "error": "blind_input_requires_coordinates",
                            "stage": "precheck",
                            "display": 0,
                            "hint": "主屏盲贴需要 --x 和 --y 坐标（或启用内置输入法）",
                        }
                    else:
                        result = blind_input(client, text, 0, 0, auto=False,
                                             tap_first=False, display=0)
                elif priv_binary() is None:
                    result = blind_input(client, text, x, y, auto=False,
                                         tap_first=not args.no_tap, display=0)
                else:
                    px, py = resolve_norm(client, (x, y), 0) if norm_used else (x, y)
                    result = blind_input(client, text, px, py, auto=False,
                                         tap_first=not args.no_tap, display=0)
        result["norm"] = norm_used
        if result.get("ok"):
            result["norm_coords"] = [args.x, args.y] if norm_used else None
            if getattr(args, "wait", 0) and args.wait > 0 and "observation" not in result:
                time.sleep(args.wait)
        _capture_last_result(args, result)
        if args.json:
            print_json(result)
            return 0 if result.get("ok") else 1
        if not result.get("ok"):
            return check(result, client, display)
        where = f"display {display}" if display > 0 else "主屏"
        print(f"OK 已盲贴 {result.get('chars', len(text))} 个字符"
              f"（{where} 坐标 {x},{y}，method={result.get('method', 'blind_paste')}）"
              + ("；剪贴板已清空" if result.get("clipboard_cleared") else ""))
        if result.get("observation"):
            _print_observation(result["observation"])
        return 0

    payload = {"text": text}
    if display > 0:
        payload["display"] = display
    if x is not None and y is not None:
        payload["x"] = x
        payload["y"] = y
        payload["tap"] = not args.no_tap
        if norm_used:
            payload["norm"] = True
    if args.package:
        payload["package"] = args.package
    if args.raw:
        payload["raw"] = True
    if getattr(args, "submit", False):
        payload["submit"] = True
    if getattr(args, "restore_clipboard", False):
        payload["restore_clipboard"] = True
    if getattr(args, "clear", False):
        payload["clear"] = True
    apply_write_options(payload, args, include_ref=True)
    result = client.json("/screen/input", "POST", payload)
    result["norm"] = norm_used

    if (not result.get("ok") and result.get("error") == "no_editable_field"
            and x is not None and y is not None):
        print("无障碍没有找到输入框，自动改用剪贴板盲贴…", file=sys.stderr)
        # 服务端在返回 no_editable_field 前通常已经点过坐标，别重复点击。
        tap_first = (not args.no_tap) and not bool(result.get("tapped"))
        if display > 0:
            b_payload = {
                "text": text, "x": x, "y": y, "display": display, "tap": tap_first,
            }
            if norm_used:
                b_payload["norm"] = True
            if getattr(args, "submit", False):
                b_payload["submit"] = True
            if getattr(args, "restore_clipboard", False):
                b_payload["restore_clipboard"] = True
            apply_write_options(b_payload, args, include_ref=True)
            blind = client.json("/screen/blind_input", "POST", b_payload)
            if not blind.get("ok") and blind.get("error") == "not_found":
                px, py = resolve_norm(client, (x, y), display) if norm_used else (x, y)
                blind = blind_input(client, text, px, py, auto=True, tap_first=tap_first,
                                    display=display)
        else:
            px, py = resolve_norm(client, (x, y), display) if norm_used else (x, y)
            blind = blind_input(client, text, px, py, auto=True, tap_first=tap_first,
                                display=display)
        blind["norm"] = norm_used
        blind["fallback_from"] = "no_editable_field"
        if blind.get("ok"):
            result = blind
            if getattr(args, "wait", 0) and args.wait > 0 and "observation" not in result:
                time.sleep(args.wait)
        else:
            blind["original_error"] = result.get("error")
            result = blind

    _capture_last_result(args, result)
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
    if result.get("observation"):
        _print_observation(result["observation"])
    return 0


def cmd_swipe(client: Client, args) -> int:
    display = getattr(args, "display", 0)
    coords = (args.x1, args.y1, args.x2, args.y2)
    if args.norm:
        coords = validate_norm_coords(coords, ("X1", "Y1", "X2", "Y2"))
    payload = {"x1": coords[0], "y1": coords[1], "x2": coords[2], "y2": coords[3],
               "duration": args.duration}
    if args.norm:
        payload["norm"] = True
    if getattr(args, "curve", None) is not None:
        payload["curve"] = float(args.curve)
    if display > 0:
        payload["display"] = display
    apply_write_options(payload, args)
    result = _capture_last_result(args, client.json("/screen/swipe", "POST", payload))
    if args.json:
        print_json(result)
        return 0 if result.get("ok") else 1
    if not result.get("ok"):
        return check(result, client, display)
    suffix = f" · display {display}" if display > 0 else ""
    print(f"OK 滑动 {args.duration} ms{suffix}")
    if result.get("observation"):
        _print_observation(result["observation"])
    return 0


def cmd_key(client: Client, args) -> int:
    display = getattr(args, "display", 0)
    payload = {"key": args.key}
    if display > 0:
        payload["display"] = display
    apply_write_options(payload, args)
    result = _capture_last_result(args, client.json("/screen/key", "POST", payload))
    if args.json:
        print_json(result)
        return 0 if result.get("ok") else 1
    if not result.get("ok"):
        return check(result, client, display)
    suffix = f" · display {display}" if display > 0 else ""
    print(f"OK 按键 {result.get('key', args.key)}{suffix}")
    if result.get("observation"):
        _print_observation(result["observation"])
    return 0


def cmd_current(client: Client, args) -> int:
    display = getattr(args, "display", 0)
    path = "/screen/current" + (f"?display={display}" if display > 0 else "")
    result = _capture_last_result(args, client.json(path))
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
    result = _capture_last_result(args, client.json(path))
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
    text_q = getattr(args, "text", "") or ""
    desc_q = getattr(args, "desc", "") or ""
    gone = bool(getattr(args, "gone", False))
    pkg_q = getattr(args, "package", "") or ""
    stable = bool(getattr(args, "stable", False))
    stable_ms = int(getattr(args, "stable_ms", 400) or 400)
    any_q = getattr(args, "any", "") or ""
    exact = bool(getattr(args, "exact", False))
    observe = getattr(args, "observe", None)

    if not (text_q or desc_q or pkg_q or stable or any_q):
        die("wait 需要至少指定一个条件：--text / --desc / --package / --stable / --any")
    if gone and not (text_q or desc_q or any_q):
        die("--gone 需要配合 --text / --desc / --any 使用")

    timeout = max(0.0, float(args.timeout))
    interval = max(0.05, float(args.interval))
    started = time.monotonic()
    attempts = 0
    last = {}
    server_wait_supported = True

    while True:
        attempts += 1
        elapsed = time.monotonic() - started
        remaining_ms = max(0, int((timeout - elapsed) * 1000))

        if server_wait_supported:
            chunk_ms = min(25000, max(1, remaining_ms)) if timeout > 0 else 1
            params = [f"timeout_ms={chunk_ms}"]
            if display > 0:
                params.append(f"display={display}")
            if text_q:
                params.append("text=" + urllib.parse.quote(text_q))
            if desc_q:
                params.append("desc=" + urllib.parse.quote(desc_q))
            if gone:
                params.append("gone=1")
            if pkg_q:
                params.append("package=" + urllib.parse.quote(pkg_q))
            if stable:
                params.append("stable=1")
                params.append(f"stable_ms={stable_ms}")
            if any_q:
                params.append("any=" + urllib.parse.quote(any_q))
            if exact:
                params.append("exact=1")
            if observe:
                params.append("observe=" + urllib.parse.quote(observe))
            try:
                result = client.json("/screen/wait?" + "&".join(params))
            except Exception as exc:
                result = {"ok": False, "error": "request_failed", "detail": str(exc)}
            last = result
            err = result.get("error")
            if err == "not_found":
                server_wait_supported = False
                attempts -= 1
                continue
            if result.get("ok"):
                waited_ms = int(result.get("waited_ms", (time.monotonic() - started) * 1000))
                payload = dict(result)
                payload.setdefault("found", True)
                if text_q and "text" not in payload:
                    payload["text"] = text_q
                payload.setdefault("display", display)
                payload["attempts"] = attempts
                payload["waited_ms"] = waited_ms
                _capture_last_result(args, payload)
                if args.json:
                    print_json(payload)
                else:
                    cond = payload.get("matched_condition") or ("gone" if gone else "text")
                    val = payload.get("matched_value") or text_q or desc_q or pkg_q or any_q
                    print(f"OK 等待 {waited_ms / 1000:.1f}s 后满足 {cond}={val}（{attempts} 次）")
                return 0
            if err in ("unauthorized", "protected_package_blocked", "kill_switch_active"):
                break
            if err == "wait_timeout" and (time.monotonic() - started) >= timeout:
                break
            if err != "wait_timeout" and (time.monotonic() - started) >= timeout:
                break
            if err != "wait_timeout":
                time.sleep(min(interval, max(0.0, timeout - (time.monotonic() - started))))
            continue

        # 兼容旧服务端的客户端轮询兜底
        try:
            if pkg_q and not (text_q or desc_q or any_q):
                path = "/screen/current" + (f"?display={display}" if display > 0 else "")
                result = client.json(path)
                matched = bool(result.get("ok") and result.get("package") == pkg_q)
                match_item = result if matched else None
            else:
                q = text_q or desc_q or (any_q.split("|", 1)[0] if any_q else "")
                result = find_matches(client, q, exact, 1, pkg_q, False, display)
                matches = result.get("matches") or []
                matched = bool(result.get("ok") and (not matches if gone else bool(matches)))
                match_item = matches[0] if matches else None
            last = result
        except Exception as exc:
            result = {"ok": False, "error": "request_failed", "detail": str(exc)}
            last = result
            matched = False
            match_item = None

        if matched:
            waited_ms = int((time.monotonic() - started) * 1000)
            payload = {"ok": True, "found": not gone, "text": text_q,
                       "display": display, "attempts": attempts,
                       "waited_ms": waited_ms}
            if match_item is not None:
                payload["match"] = match_item
            _capture_last_result(args, payload)
            if args.json:
                print_json(payload)
            else:
                print(f"OK 等待 {waited_ms / 1000:.1f}s 后完成（{attempts} 次）")
            return 0

        if result.get("error") in ("unauthorized", "protected_package_blocked", "kill_switch_active"):
            break
        elapsed = time.monotonic() - started
        if elapsed >= timeout:
            break
        time.sleep(min(interval, max(0.0, timeout - elapsed)))

    waited_ms = int((time.monotonic() - started) * 1000)
    last_error = last.get("error") or ("no_match" if last.get("ok") else "?")
    payload = {"ok": False, "error": "wait_timeout", "text": text_q,
               "display": display, "timeout": timeout, "attempts": attempts,
               "waited_ms": waited_ms, "last_error": last_error,
               "hint": "确认条件是否出现在当前页面；必要时先 scroll-find 或 tree --brief"}
    _capture_last_result(args, payload)
    if args.json:
        print_json(payload)
    else:
        target_label = text_q or desc_q or pkg_q or any_q or ("stable" if stable else "")
        print(f"失败：wait_timeout（{timeout:.1f}s 内未满足“{target_label}”，"
              f"{attempts} 次，last={last_error}）")
    return 1


def cmd_scroll_find(client: Client, args) -> int:
    display = getattr(args, "display", 0)
    scrolls = 0
    last = {}
    try:
        width, height = display_size(client, display)
    except Exception as exc:
        err_obj = _capture_last_result(args, {"ok": False, "error": "display_size_unavailable",
                                              "detail": str(exc)})
        return check(err_obj, client, display, json_mode=args.json)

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
            _capture_last_result(args, payload)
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
            err_obj = _capture_last_result(args, {"ok": False, "error": "swipe_failed",
                                                  "detail": str(exc)})
            return check(err_obj, client, display, json_mode=args.json)
        if not swiped.get("ok"):
            swiped.setdefault("stage", "scroll")
            _capture_last_result(args, swiped)
            return check(swiped, client, display, json_mode=args.json)
        scrolls += 1
        time.sleep(0.35)

    last_error = last.get("error") or ("no_match" if last.get("ok") else "?")
    payload = {"ok": False, "error": "scroll_find_timeout", "text": args.query,
               "display": display, "scrolls": scrolls, "last_error": last_error,
               "hint": "已到 --max；可增大 --max、换 --direction，或先 tree --brief 看当前页面"}
    if isinstance(last, dict) and _is_sensitive_trace_data(last):
        payload["error"] = last.get("error") or "protected_package_blocked"
        if last.get("package"):
            payload["package"] = last.get("package")
        payload["redacted"] = True
    _capture_last_result(args, payload)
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
            if segment < 2:
                break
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


def _next_shot_path(ext: str) -> str:
    global _SHOT_SEQ
    with _SHOT_SEQ_LOCK:
        _SHOT_SEQ += 1
        seq = _SHOT_SEQ
    ts = time.strftime("%Y%m%d-%H%M%S")
    return os.path.join(VS_TMP_DIR, f"shot-{ts}-{os.getpid()}-{seq}.{ext}")


def _header_str(headers, name: str):
    if not isinstance(headers, dict):
        return None
    target = name.lower()
    for k, v in headers.items():
        if isinstance(k, str) and k.lower() == target:
            text = str(v).strip()
            return text if text else None
    return None


def _header_int(headers, name: str):
    val = _header_str(headers, name)
    if val is None:
        return None
    try:
        parsed = int(val)
        return parsed if parsed > 0 else None
    except (TypeError, ValueError):
        return None


def _parse_crop_arg(crop_str: str, norm: bool):
    if not crop_str:
        return None
    parts = [p.strip() for p in crop_str.split(",")]
    if len(parts) != 4:
        die("--crop 格式必须为 X1,Y1,X2,Y2", code=2, error="invalid_arguments")
    try:
        coords = tuple(int(p) for p in parts)
    except ValueError:
        die("--crop 坐标必须为整数：X1,Y1,X2,Y2", code=2, error="invalid_arguments")
    if norm:
        coords = validate_norm_coords(coords, ("X1", "Y1", "X2", "Y2"))
    x1, y1, x2, y2 = coords
    if x1 < 0 or y1 < 0 or x2 <= x1 or y2 <= y1:
        die("--crop 坐标需满足 0 <= X1 < X2 且 0 <= Y1 < Y2",
            code=2, error="invalid_arguments")
    return coords


def cmd_shot(client: Client, args) -> int:
    display = getattr(args, "display", 0)
    json_mode = bool(getattr(args, "json", False))
    use_norm = bool(getattr(args, "norm", False))
    crop_str = getattr(args, "crop", "") or ""
    crop_coords = _parse_crop_arg(crop_str, use_norm)
    want_client_grid = bool(getattr(args, "client_grid", False))
    want_grid = bool(getattr(args, "grid", False) or want_client_grid)
    want_som = bool(getattr(args, "som", False))
    server_grid = bool(want_grid and (not want_client_grid or not has_pillow()))

    params = [f"format={args.format}", f"quality={args.quality}"]
    if display > 0:
        params.append(f"display={display}")
    if args.max > 0:
        params.append(f"max={args.max}")
    if server_grid:
        params.append("grid=1")
    if want_som:
        params.append("som=1")
    if crop_coords is not None:
        params.append(f"crop={crop_coords[0]},{crop_coords[1]},{crop_coords[2]},{crop_coords[3]}")
        if use_norm:
            params.append("norm_crop=1")

    if args.b64:
        result, _ = fetch_shot(client, params, b64=True)
        if not result.get("ok"):
            _capture_last_result(args, result)
            return check(result, client, display, json_mode=json_mode)
        data = base64.b64decode(result.get("base64", ""))
        if want_grid and not server_grid:
            gridded = apply_grid(data, args.format, args.quality)
            if gridded is None:
                print("Pillow 网格失败，改用服务端网格…", file=sys.stderr)
                params2 = [p for p in params if p != "grid=1"] + ["grid=1"]
                result, _ = fetch_shot(client, params2, b64=True)
                if not result.get("ok"):
                    _capture_last_result(args, result)
                    return check(result, client, display, json_mode=json_mode)
                data = base64.b64decode(result.get("base64", ""))
            else:
                data = gridded
                result["base64"] = base64.b64encode(data).decode("ascii")
        _capture_last_result(args, result)
        if json_mode:
            print_json(result)
            return 0
        print(result.get("base64", ""))
        dims = (result.get("width"), result.get("height"))
        if not (dims[0] and dims[1]):
            dims = image_dimensions(data)
        shot_meta(client, args, dims, stream=sys.stderr)
        return 0

    result, ctype = fetch_shot(client, params, b64=False)
    if isinstance(result, dict):
        _capture_last_result(args, result)
        return check(result, client, display, json_mode=json_mode)
    if not isinstance(ctype, str) or not ctype.lower().startswith("image/"):
        err_obj = {"ok": False, "error": "invalid_content_type",
                   "content_type": ctype or "",
                   "detail": f"期望 image/* 响应，收到 {ctype or 'empty'}"}
        _capture_last_result(args, err_obj)
        return check(err_obj, client, display, json_mode=json_mode)
    data = result
    raw_headers = getattr(client, "last_headers", None)
    headers = raw_headers if isinstance(raw_headers, dict) else {}

    if want_grid and not server_grid:
        gridded = apply_grid(data, args.format, args.quality)
        if gridded is None:
            print("Pillow 网格失败，改用服务端网格…", file=sys.stderr)
            params2 = [p for p in params if p != "grid=1"] + ["grid=1"]
            result2, ctype2 = fetch_shot(client, params2, b64=False)
            if isinstance(result2, dict):
                _capture_last_result(args, result2)
                return check(result2, client, display, json_mode=json_mode)
            if not isinstance(ctype2, str) or not ctype2.lower().startswith("image/"):
                err_obj2 = _capture_last_result(args, {
                    "ok": False, "error": "invalid_content_type",
                    "content_type": ctype2 or "",
                    "detail": f"期望 image/* 响应，收到 {ctype2 or 'empty'}",
                })
                return check(err_obj2, client, display, json_mode=json_mode)
            data = result2
            ctype = ctype2
            raw_headers = getattr(client, "last_headers", None)
            headers = raw_headers if isinstance(raw_headers, dict) else {}
        else:
            data = gridded

    filename = args.file
    if not filename:
        ext = "jpg" if args.format in ("jpg", "jpeg") else "png"
        filename = _next_shot_path(ext)
    directory = os.path.dirname(os.path.abspath(filename))
    if directory:
        try:
            os.makedirs(directory, exist_ok=True)
        except OSError as exc:
            raise CliError(f"无法创建目录 {directory}（{exc}）",
                           error="shot_write_failed", code=2)
    tmp_path = None
    try:
        with tempfile.NamedTemporaryFile(
            mode="wb", dir=directory or ".", prefix=".shot.",
            suffix=".tmp", delete=False
        ) as f:
            tmp_path = f.name
            f.write(data)
            f.flush()
        os.replace(tmp_path, filename)
        tmp_path = None
    except OSError as exc:
        if tmp_path:
            try:
                os.unlink(tmp_path)
            except OSError:
                pass
        raise CliError(f"无法写入 {filename}（{exc}）",
                       error="shot_write_failed", code=2)

    hdr_w = _header_int(headers, "X-DroidHand-Width")
    hdr_h = _header_int(headers, "X-DroidHand-Height")
    dims = (hdr_w, hdr_h) if (hdr_w and hdr_h) else image_dimensions(data)
    dhash = _header_str(headers, "X-DroidHand-DHash")
    frame_seq = _header_int(headers, "X-Frame-Seq")
    scr_w = _header_int(headers, "X-DroidHand-Screen-Width")
    scr_h = _header_int(headers, "X-DroidHand-Screen-Height")

    out_payload = {
        "ok": True,
        "file": filename,
        "bytes": len(data),
        "content_type": ctype,
        "width": dims[0] if dims else None,
        "height": dims[1] if dims else None,
        "display": display,
        "grid": want_grid,
    }
    if want_som:
        out_payload["som"] = True
    if dhash:
        out_payload["dhash"] = dhash
    if frame_seq is not None:
        out_payload["frame_seq"] = frame_seq
    if scr_w and scr_h:
        out_payload["screen"] = [scr_w, scr_h]
    _capture_last_result(args, out_payload)
    if json_mode:
        print_json(out_payload)
        return 0
    print(f"已保存 {filename}（{len(data)} 字节，{ctype}）")
    shot_meta(client, args, dims)
    return 0


def cmd_vscreen_slots(client: Client, args) -> int:
    destroy_id = getattr(args, "destroy", None)
    idle_id = getattr(args, "idle", None)
    resume_id = getattr(args, "resume", None)
    do_create = bool(getattr(args, "create", False))

    if destroy_id is not None:
        result = _capture_last_result(
            args, client.json("/vscreen/slot/destroy", "POST", {"display_id": int(destroy_id)})
        )
    elif idle_id is not None:
        result = _capture_last_result(
            args, client.json("/vscreen/slot/idle", "POST", {"display_id": int(idle_id), "idle": True})
        )
    elif resume_id is not None:
        result = _capture_last_result(
            args, client.json("/vscreen/slot/idle", "POST", {"display_id": int(resume_id), "idle": False})
        )
    elif do_create:
        preset = getattr(args, "preset", None)
        payload = {}
        if preset == "fast":
            payload["width"] = getattr(args, "width", None) or 720
            payload["height"] = getattr(args, "height", None) or 1560
            payload["dpi"] = getattr(args, "dpi", None) or 280
            payload["preset"] = "fast"
        else:
            if getattr(args, "width", None):
                payload["width"] = args.width
            if getattr(args, "height", None):
                payload["height"] = args.height
            if getattr(args, "dpi", None):
                payload["dpi"] = args.dpi
        result = _capture_last_result(args, client.json("/vscreen/slot/create", "POST", payload))
    else:
        result = _capture_last_result(args, client.json("/vscreen/slots"))

    if args.json:
        print_json(result)
        return 0 if result.get("ok") else 1
    if not result.get("ok"):
        return check(result)
    if "slots" in result:
        slots = result.get("slots") or []
        print(f"虚拟屏槽位（共 {len(slots)} 个）")
        for s in slots:
            did = s.get("display_id", "?")
            w, h, d = s.get("width", "?"), s.get("height", "?"), s.get("density", "?")
            seq = s.get("frame_seq", "?")
            flags = []
            if s.get("idle_surface"):
                flags.append("idle")
            if s.get("paused"):
                flags.append("paused")
            flag_str = f" [{'/'.join(flags)}]" if flags else ""
            print(f"  display {did}: {w}x{h} @{d} · frame={seq}{flag_str}")
    else:
        print(f"OK slot display_id={result.get('display_id', '?')}")
    return 0


# ----------------------------------------------------------------------
# Wave 2 / Wave 3 新子命令：open / shortcuts / share / pinch / drag / batch /
# notifications / kill-switch / trace / replay / session
# ----------------------------------------------------------------------

def cmd_open(client: Client, args) -> int:
    display = getattr(args, "display", 0)
    target = args.target
    payload = {}
    if "://" in target or re.match(r"^[a-zA-Z][a-zA-Z0-9+.-]*:", target):
        payload["uri"] = target
    else:
        payload["alias"] = target
    if getattr(args, "package", ""):
        payload["package"] = args.package
    if getattr(args, "action", ""):
        payload["action"] = args.action
    if display > 0:
        payload["display"] = display
    apply_write_options(payload, args)
    result = _capture_last_result(args, client.json("/intent/start", "POST", payload))
    if args.json:
        print_json(result)
        return 0 if result.get("ok") else 1
    if not result.get("ok"):
        return check(result, client, display)
    suffix = f" · display {display}" if display > 0 else ""
    print(f"OK 已拉起 {result.get('package', target)}{suffix}")
    if result.get("observation"):
        _print_observation(result["observation"])
    return 0


def cmd_shortcuts(client: Client, args) -> int:
    display = getattr(args, "display", 0)
    launch_id = getattr(args, "launch", "") or ""
    if launch_id:
        payload = {"package": args.package, "id": launch_id}
        if display > 0:
            payload["display"] = display
        apply_write_options(payload, args)
        result = _capture_last_result(args, client.json("/app/shortcut", "POST", payload))
        if args.json:
            print_json(result)
            return 0 if result.get("ok") else 1
        if not result.get("ok"):
            return check(result, client, display)
        print(f"OK 已触发快捷方式 {args.package}/{launch_id}")
        if result.get("observation"):
            _print_observation(result["observation"])
        return 0

    path = "/app/shortcuts?package=" + urllib.parse.quote(args.package)
    result = _capture_last_result(args, client.json(path))
    if args.json:
        print_json(result)
        return 0 if result.get("ok") else 1
    if not result.get("ok"):
        return check(result)
    items = result.get("shortcuts") or []
    for item in items:
        mark = " [blocked]" if item.get("blocked") else ""
        print(f"  {item.get('id', '')}  {item.get('label', '')}{mark}")
    print(f"共 {len(items)} 个快捷方式")
    return 0


def cmd_share(client: Client, args) -> int:
    display = getattr(args, "display", 0)
    file_path = os.path.abspath(args.file)
    if os.path.islink(args.file) or not os.path.isfile(file_path):
        die(f"分享目标必须是存在的普通文件：{args.file}", code=2, error="invalid_file")
    size = os.path.getsize(file_path)
    if size > 32 * 1024 * 1024:
        die("分享文件不能超过 32MB", code=2, error="file_too_large")
    mime = getattr(args, "mime", "") or mimetypes.guess_type(file_path)[0] or "application/octet-stream"
    with open(file_path, "rb") as f:
        raw_bytes = f.read()
    payload = {
        "base64": base64.b64encode(raw_bytes).decode("ascii"),
        "filename": os.path.basename(file_path),
        "mime": mime,
    }
    if getattr(args, "to", ""):
        payload["package"] = args.to
    if display > 0:
        payload["display"] = display
    apply_write_options(payload, args)
    result = _capture_last_result(args, client.json("/intent/share", "POST", payload))
    if args.json:
        print_json(result)
        return 0 if result.get("ok") else 1
    if not result.get("ok"):
        return check(result, client, display)
    print(f"OK 已分享 {os.path.basename(file_path)} ({mime})")
    if result.get("observation"):
        _print_observation(result["observation"])
    return 0


def cmd_pinch(client: Client, args) -> int:
    display = getattr(args, "display", 0)
    coords = (args.cx, args.cy)
    if args.norm:
        coords = validate_norm_coords(coords, ("CX", "CY"))
    payload = {
        "cx": coords[0],
        "cy": coords[1],
        "duration": args.duration,
        "angle": float(getattr(args, "angle", 0.0) or 0.0),
    }
    if args.norm:
        payload["norm"] = True
    if getattr(args, "scale", None) is not None:
        payload["scale"] = float(args.scale)
    if getattr(args, "start_dist", None) is not None:
        payload["start_dist"] = int(args.start_dist)
    if getattr(args, "end_dist", None) is not None:
        payload["end_dist"] = int(args.end_dist)
    if "scale" not in payload and ("start_dist" not in payload or "end_dist" not in payload):
        die("pinch 需要指定 --scale F 或成对的 --start-dist / --end-dist")
    if display > 0:
        payload["display"] = display
    apply_write_options(payload, args)
    result = _capture_last_result(args, client.json("/screen/pinch", "POST", payload))
    if args.json:
        print_json(result)
        return 0 if result.get("ok") else 1
    if not result.get("ok"):
        return check(result, client, display)
    print(f"OK 双指缩放 ({coords[0]},{coords[1]}) {args.duration} ms")
    if result.get("observation"):
        _print_observation(result["observation"])
    return 0


def cmd_drag(client: Client, args) -> int:
    display = getattr(args, "display", 0)
    coords = (args.x1, args.y1, args.x2, args.y2)
    if args.norm:
        coords = validate_norm_coords(coords, ("X1", "Y1", "X2", "Y2"))
    payload = {
        "x1": coords[0],
        "y1": coords[1],
        "x2": coords[2],
        "y2": coords[3],
        "hold_start": int(args.hold_start),
        "dwell_end": int(args.dwell_end),
        "duration": int(args.duration),
    }
    if args.norm:
        payload["norm"] = True
    if display > 0:
        payload["display"] = display
    apply_write_options(payload, args)
    result = _capture_last_result(args, client.json("/screen/drag", "POST", payload))
    if args.json:
        print_json(result)
        return 0 if result.get("ok") else 1
    if not result.get("ok"):
        return check(result, client, display)
    print(f"OK 拖拽 ({coords[0]},{coords[1]}) -> ({coords[2]},{coords[3]}) {args.duration} ms")
    if result.get("observation"):
        _print_observation(result["observation"])
    return 0


def cmd_batch(client: Client, args) -> int:
    display = getattr(args, "display", 0)
    raw_spec = args.spec.strip()
    if raw_spec.startswith("{") or raw_spec.startswith("["):
        text = raw_spec
    else:
        try:
            with open(args.spec, "r", encoding="utf-8") as handle:
                text = handle.read()
        except OSError as exc:
            die(f"无法读取 batch 文件 {args.spec}（{exc}）", code=2, error="invalid_file")
    try:
        parsed = json.loads(text)
    except json.JSONDecodeError as exc:
        die(f"batch JSON 解析失败：{exc}", code=2, error="invalid_json")
    if isinstance(parsed, list):
        payload = {"steps": parsed}
    elif isinstance(parsed, dict):
        payload = dict(parsed)
    else:
        die("batch 必须是 JSON 对象或 steps 数组", code=2, error="invalid_json")

    if isinstance(payload.get("steps"), list):
        normalized_steps = []
        for raw_step in payload["steps"]:
            if isinstance(raw_step, dict):
                step = dict(raw_step)
                if not step.get("op") and step.get("action"):
                    step["op"] = step["action"]
                normalized_steps.append(step)
            else:
                normalized_steps.append(raw_step)
        payload["steps"] = normalized_steps

    if display > 0 and "display" not in payload:
        payload["display"] = display
    if getattr(args, "norm", False):
        payload["norm"] = True
    if getattr(args, "observe", None):
        payload["observe"] = args.observe
    if getattr(args, "policy", None):
        payload["policy"] = args.policy
    if getattr(args, "dry_run", False):
        payload["dry_run"] = True
    confirm_token = getattr(args, "confirm_token", "") or ""
    if confirm_token:
        payload["confirm_token"] = confirm_token
    if getattr(args, "continue_on_error", False):
        payload["stop_on_error"] = False
    elif getattr(args, "stop_on_error", False):
        payload["stop_on_error"] = True

    result = _capture_last_result(args, client.json("/screen/batch", "POST", payload))
    if args.json:
        print_json(result)
        return 0 if result.get("ok") else 1
    if not result.get("ok"):
        return check(result, client, display)
    print(f"OK batch 完成 {result.get('completed', len(result.get('results') or []))} 步")
    if result.get("observation"):
        _print_observation(result["observation"])
    return 0


def cmd_notifications(client: Client, args) -> int:
    reply_args = getattr(args, "reply", None)
    if reply_args:
        target_id_or_key, reply_text = reply_args[0], reply_args[1]
        payload = {"text": reply_text}
        if target_id_or_key.isdigit():
            payload["id"] = int(target_id_or_key)
        else:
            payload["key"] = target_id_or_key
        if getattr(args, "policy", None):
            payload["policy"] = args.policy
        if getattr(args, "confirm_token", ""):
            payload["confirm_token"] = args.confirm_token
        result = _capture_last_result(args, client.json("/notifications/reply", "POST", payload))
        if args.json:
            print_json(result)
            return 0 if result.get("ok") else 1
        if not result.get("ok"):
            return check(result)
        print(f"OK 已回复通知 {result.get('package', '')} (id={result.get('id', '?')})")
        return 0

    if getattr(args, "wait", False):
        timeout_ms = max(1, min(25000, int(float(getattr(args, "timeout", 10.0) or 10.0) * 1000)))
        params = [f"timeout_ms={timeout_ms}", f"after_id={int(getattr(args, 'after_id', 0) or 0)}"]
        if getattr(args, "package", ""):
            params.append("package=" + urllib.parse.quote(args.package))
        result = _capture_last_result(args, client.json("/notifications/wait?" + "&".join(params)))
        if args.json:
            print_json(result)
            return 0 if result.get("ok") else 1
        if not result.get("ok"):
            return check(result)
        n = result.get("notification") or {}
        print(f"[{n.get('id')}] {n.get('package', '')} | {n.get('title', '')}: {n.get('text', '')}")
        return 0

    params = [
        f"limit={int(getattr(args, 'limit', 50) or 50)}",
        f"since_id={int(getattr(args, 'since_id', 0) or 0)}",
    ]
    if getattr(args, "package", ""):
        params.append("package=" + urllib.parse.quote(args.package))
    result = _capture_last_result(args, client.json("/notifications?" + "&".join(params)))
    if args.json:
        print_json(result)
        return 0 if result.get("ok") else 1
    if not result.get("ok"):
        return check(result)
    items = result.get("notifications") or []
    for item in items:
        reply_tag = " [可回复]" if item.get("can_reply") else ""
        redacted_tag = " [已脱敏]" if item.get("redacted") else ""
        print(f"[{item.get('id')}] {item.get('package', '')} | "
              f"{item.get('title', '')}: {item.get('text', '')}{reply_tag}{redacted_tag}")
    print(f"共 {len(items)} 条通知（connected={result.get('connected', False)}）")
    return 0


def cmd_kill_switch(client: Client, args) -> int:
    if getattr(args, "on", False):
        result = client.json("/kill_switch", "POST", {"active": True})
    elif getattr(args, "off", False):
        result = client.json("/kill_switch", "POST", {"active": False})
    elif getattr(args, "toggle", False):
        cur = client.json("/kill_switch")
        if not cur.get("ok"):
            result = cur
        else:
            result = client.json("/kill_switch", "POST", {"active": not bool(cur.get("active"))})
    else:
        result = client.json("/kill_switch")
    _capture_last_result(args, result)
    if args.json:
        print_json(result)
        return 0 if result.get("ok") else 1
    if not result.get("ok"):
        return check(result)
    state = "已开启（所有 AI 写操作已熔断）" if result.get("active") else "已关闭（恢复正常）"
    print(f"急停开关：{state}")
    return 0


# ----------------------------------------------------------------------
# --trace 录制与 replay HTML / 视频回放
# ----------------------------------------------------------------------

def _is_sensitive_trace_data(obj, _depth: int = 0) -> bool:
    if _depth > 16:
        return False
    if isinstance(obj, dict):
        if obj.get("error") in ("protected_package_blocked", "password_field_refused"):
            return True
        if obj.get("password") is True:
            return True
        for key in ("package", "pkg"):
            pkg = obj.get(key)
            if isinstance(pkg, str) and (is_protected_package(pkg) or is_host_package(pkg)):
                return True
        for pkg in (obj.get("packages") or []):
            if isinstance(pkg, str) and (is_protected_package(pkg) or is_host_package(pkg)):
                return True
        for nested_key in ("match", "matches", "nodes", "observation", "results",
                           "notifications", "notification"):
            val = obj.get(nested_key)
            if val is not None and _is_sensitive_trace_data(val, _depth + 1):
                return True
        return False
    if isinstance(obj, (list, tuple)):
        return any(_is_sensitive_trace_data(item, _depth + 1) for item in obj)
    return False


def _sanitize_trace_result(res):
    sensitive = _is_sensitive_trace_data(res)
    cleaned = redact_secrets(res)
    if not isinstance(cleaned, dict):
        return cleaned, sensitive
    out = dict(cleaned)
    # 始终避免把大段 base64 图片塞进 trace.jsonl
    for key in ("base64", "preview_base64"):
        if key in out:
            out[key] = "<omitted>"
    if isinstance(out.get("observation"), dict):
        obs = dict(out["observation"])
        if isinstance(obs.get("image"), dict):
            img = dict(obs["image"])
            if "base64" in img:
                img["base64"] = "<omitted>"
            obs["image"] = img
        out["observation"] = obs
    if sensitive:
        for field in ("nodes", "text", "compact_text", "diff", "image", "match", "matches"):
            out.pop(field, None)
        if isinstance(out.get("observation"), dict):
            out["observation"] = {"mode": "blocked", "error": "protected_package_blocked"}
        out["redacted"] = True
        out["protected_stopped"] = True
    return out, sensitive


def _annotate_trace_frame(image_bytes: bytes, command: str, args, screen_size) -> bytes:
    try:
        from PIL import Image, ImageDraw
    except Exception:
        return image_bytes
    try:
        img = Image.open(io.BytesIO(image_bytes)).convert("RGBA")
    except Exception:
        return image_bytes

    w, h = img.size
    sw = int(screen_size[0]) if screen_size and len(screen_size) >= 2 and screen_size[0] else w
    sh = int(screen_size[1]) if screen_size and len(screen_size) >= 2 and screen_size[1] else h
    norm = bool(getattr(args, "norm", False))

    def _map_pt(px, py):
        if norm:
            return (round(float(px) * (w - 1) / 1000.0), round(float(py) * (h - 1) / 1000.0))
        return (round(float(px) * w / max(1, sw)), round(float(py) * h / max(1, sh)))

    overlay = Image.new("RGBA", (w, h), (0, 0, 0, 0))
    draw = ImageDraw.Draw(overlay)
    stroke = max(2, round(w / 220))

    if command in ("tap", "longpress"):
        xy = getattr(args, "xy", None)
        if xy and len(xy) == 2:
            mx, my = _map_pt(xy[0], xy[1])
            r = max(12, round(w / 32))
            draw.ellipse([mx - r, my - r, mx + r, my + r], outline=(255, 23, 68, 230), width=stroke)
            draw.line([(mx - r - 6, my), (mx + r + 6, my)], fill=(255, 23, 68, 230), width=stroke)
            draw.line([(mx, my - r - 6), (mx, my + r + 6)], fill=(255, 23, 68, 230), width=stroke)
    elif command == "input":
        x, y = getattr(args, "x", None), getattr(args, "y", None)
        if x is not None and y is not None:
            mx, my = _map_pt(x, y)
            r = max(10, round(w / 36))
            draw.rectangle([mx - r * 2, my - r, mx + r * 2, my + r],
                           outline=(0, 229, 255, 230), width=stroke)
    elif command in ("swipe", "drag"):
        x1 = getattr(args, "x1", None)
        y1 = getattr(args, "y1", None)
        x2 = getattr(args, "x2", None)
        y2 = getattr(args, "y2", None)
        if None not in (x1, y1, x2, y2):
            p1 = _map_pt(x1, y1)
            p2 = _map_pt(x2, y2)
            draw.line([p1, p2], fill=(0, 229, 255, 230), width=max(3, stroke))
            r = max(6, round(w / 70))
            draw.ellipse([p1[0] - r, p1[1] - r, p1[0] + r, p1[1] + r], fill=(0, 230, 118, 230))
            draw.ellipse([p2[0] - r, p2[1] - r, p2[0] + r, p2[1] + r], fill=(255, 23, 68, 230))
    elif command == "pinch":
        cx = getattr(args, "cx", None)
        cy = getattr(args, "cy", None)
        if cx is not None and cy is not None:
            mx, my = _map_pt(cx, cy)
            r = max(18, round(w / 20))
            draw.ellipse([mx - r, my - r, mx + r, my + r], outline=(255, 145, 0, 230), width=stroke)

    out = Image.alpha_composite(img, overlay).convert("RGB")
    buf = io.BytesIO()
    out.save(buf, "JPEG", quality=75)
    return buf.getvalue()


def generate_replay_html(trace_dir: str) -> str:
    jsonl_path = os.path.join(trace_dir, "trace.jsonl")
    events = []
    if os.path.isfile(jsonl_path):
        with open(jsonl_path, "r", encoding="utf-8", errors="replace") as handle:
            for line in handle:
                line = line.strip()
                if not line:
                    continue
                try:
                    events.append(json.loads(line))
                except Exception:
                    continue

    cards = []
    for ev in events:
        step = html.escape(str(ev.get("step", "?")), quote=True)
        cmd = html.escape(str(ev.get("command", "")), quote=True)
        ts = html.escape(str(ev.get("ts", "")), quote=True)
        rc = html.escape(str(ev.get("rc", "")), quote=True)
        display = html.escape(str(ev.get("display", 0)), quote=True)
        argv_str = html.escape(" ".join(str(a) for a in (ev.get("argv") or [])), quote=True)
        stopped = bool(ev.get("protected_stopped"))
        badge = '<span class="badge warn">PROTECTED_REDACTED</span>' if stopped else ""
        frame_rel = ev.get("keyframe")
        img_html = ""
        if isinstance(frame_rel, str) and frame_rel and not stopped:
            safe_rel = html.escape(frame_rel, quote=True)
            img_html = f'<div class="frame"><img src="{safe_rel}" alt="step {step}"></div>'
        detail_json = html.escape(json.dumps(ev, ensure_ascii=False, indent=2), quote=True)
        cards.append(
            f'<section class="card">'
            f'<header><strong>#{step} {cmd}</strong> {badge} '
            f'<span class="meta">display={display} rc={rc} {ts}</span></header>'
            f'<div class="argv">{argv_str}</div>'
            f'{img_html}'
            f'<pre>{detail_json}</pre>'
            f'</section>'
        )

    doc = (
        "<!doctype html><html lang='zh-CN'><head><meta charset='utf-8'>"
        "<title>DroidHand Trace Replay</title>"
        "<style>"
        "body{font-family:system-ui,-apple-system,sans-serif;background:#111;color:#eee;margin:20px;}"
        ".card{background:#1b1b1f;border:1px solid #333;border-radius:8px;padding:14px;margin-bottom:16px;}"
        ".meta{color:#aaa;font-size:12px;margin-left:8px;}"
        ".argv{font-family:monospace;font-size:12px;color:#80d8ff;margin:6px 0;word-break:break-all;}"
        ".badge.warn{background:#b71c1c;color:#fff;padding:2px 6px;border-radius:4px;font-size:11px;}"
        ".frame img{max-width:340px;border-radius:6px;border:1px solid #444;margin:8px 0;}"
        "pre{background:#0d0d10;padding:10px;border-radius:6px;overflow:auto;max-height:240px;font-size:12px;}"
        "</style></head><body>"
        "<h1>DroidHand 执行轨迹回放</h1>"
        + ("\n".join(cards) if cards else "<p>暂无轨迹记录。</p>")
        + "</body></html>"
    )
    out_path = os.path.join(trace_dir, "replay.html")
    with open(out_path, "w", encoding="utf-8") as handle:
        handle.write(doc)
    try:
        os.chmod(out_path, 0o600)
    except OSError:
        pass
    return out_path


_TRACE_SECRET_VALUE_FLAGS = frozenset({
    "--token", "--confirm-token", "--x-droidhand-token",
    "--x-droidhand-vscreen", "--core-id", "--password", "--passcode", "--secret",
})
_TRACE_GLOBAL_VALUE_FLAGS = frozenset({
    "--url", "--token", "--timeout", "--trace",
})
_TRACE_INPUT_VALUE_FLAGS = frozenset({
    "--x", "--y", "--package", "--display", "--observe",
    "--policy", "--confirm-token", "--ref", "--rev", "--sig", "--wait",
    "--text",
})


def _redact_trace_argv(argv, command: str, sensitive: bool, args=None) -> list:
    raw = [str(item) for item in (argv or [])]
    out = []
    skip_next_secret = False
    for item in raw:
        if skip_next_secret:
            out.append("***")
            skip_next_secret = False
            continue
        low = item.lower()
        if low in _TRACE_SECRET_VALUE_FLAGS:
            out.append(item)
            skip_next_secret = True
            continue
        eq_idx = item.find("=")
        if eq_idx > 0 and low[:eq_idx] in _TRACE_SECRET_VALUE_FLAGS:
            out.append(item[:eq_idx + 1] + "***")
            continue
        out.append(redact_secrets(item))

    if sensitive and command == "input":
        # 找到真正的 input 子命令位置，脱敏其位置文本参数与 --text 参数（不假设位于索引 0）
        sub_idx = -1
        i = 0
        while i < len(out):
            tok = out[i]
            if tok in _TRACE_GLOBAL_VALUE_FLAGS:
                i += 2
                continue
            if "=" in tok and tok.split("=", 1)[0] in _TRACE_GLOBAL_VALUE_FLAGS:
                i += 1
                continue
            if tok.startswith("-"):
                i += 1
                continue
            if tok == "input":
                sub_idx = i
            break
        if sub_idx >= 0:
            j = sub_idx + 1
            while j < len(out):
                tok = out[j]
                if tok == "--text" and j + 1 < len(out):
                    out[j + 1] = "***"
                    j += 2
                    continue
                if tok.startswith("--text="):
                    out[j] = "--text=***"
                    j += 1
                    continue
                if tok in _TRACE_INPUT_VALUE_FLAGS:
                    j += 2
                    continue
                if "=" in tok and tok.split("=", 1)[0] in _TRACE_INPUT_VALUE_FLAGS:
                    j += 1
                    continue
                if tok.startswith("-"):
                    j += 1
                    continue
                out[j] = "***"
                j += 1
        raw_text = getattr(args, "text", None) if args is not None else None
        if isinstance(raw_text, str) and raw_text:
            for k in range(max(0, sub_idx + 1), len(out)):
                if out[k] == raw_text:
                    out[k] = "***"
    return out


class TraceRecorder:
    def __init__(self, trace_dir: str):
        self.trace_dir = os.path.abspath(trace_dir)
        self.frames_dir = os.path.join(self.trace_dir, "frames")
        os.makedirs(self.trace_dir, mode=0o700, exist_ok=True)
        os.makedirs(self.frames_dir, mode=0o700, exist_ok=True)
        self.jsonl_path = os.path.join(self.trace_dir, "trace.jsonl")

    def _next_step(self) -> int:
        if not os.path.isfile(self.jsonl_path):
            return 1
        try:
            with open(self.jsonl_path, "r", encoding="utf-8") as handle:
                return sum(1 for line in handle if line.strip()) + 1
        except OSError:
            return 1

    def record_step(self, client: Client, args, rc: int, argv):
        step = self._next_step()
        display = int(getattr(args, "display", 0) or 0)
        command = getattr(args, "command", "")
        raw_result = getattr(args, "_last_result", None)
        sanitized_res, sensitive = _sanitize_trace_result(raw_result)

        keyframe_rel = None
        if not sensitive and command not in ("session", "replay", "kill-switch", "health", "apps"):
            frame_bytes = None
            screen_dims = None
            if isinstance(raw_result, dict):
                obs = raw_result.get("observation")
                if isinstance(obs, dict):
                    screen_dims = obs.get("screen")
                    img_obj = obs.get("image")
                    if isinstance(img_obj, dict) and img_obj.get("base64"):
                        try:
                            frame_bytes = base64.b64decode(img_obj["base64"])
                        except Exception:
                            frame_bytes = None
                if frame_bytes is None and raw_result.get("preview_base64"):
                    try:
                        frame_bytes = base64.b64decode(raw_result["preview_base64"])
                    except Exception:
                        frame_bytes = None
                if frame_bytes is None and command == "shot" and raw_result.get("file"):
                    try:
                        with open(raw_result["file"], "rb") as f:
                            frame_bytes = f.read()
                        screen_dims = raw_result.get("screen")
                    except OSError:
                        frame_bytes = None

            if frame_bytes is None and command != "shot":
                try:
                    q = "format=jpg&quality=65&max=768" + (f"&display={display}" if display > 0 else "")
                    shot_data, shot_ctype = client.raw("/screen/shot?" + q)
                    if isinstance(shot_data, dict):
                        if _is_sensitive_trace_data(shot_data):
                            sensitive = True
                            if isinstance(sanitized_res, dict):
                                for field in ("nodes", "text", "compact_text", "diff", "image", "match", "matches"):
                                    sanitized_res.pop(field, None)
                                sanitized_res["protected_stopped"] = True
                                sanitized_res["redacted"] = True
                    elif isinstance(shot_ctype, str) and shot_ctype.lower().startswith("image/"):
                        frame_bytes = shot_data
                        hdrs = getattr(client, "last_headers", None)
                        if isinstance(hdrs, dict):
                            sw = _header_int(hdrs, "X-DroidHand-Screen-Width")
                            sh = _header_int(hdrs, "X-DroidHand-Screen-Height")
                            if sw and sh:
                                screen_dims = [sw, sh]
                except Exception:
                    pass

            if frame_bytes and not sensitive:
                annotated = _annotate_trace_frame(frame_bytes, command, args, screen_dims)
                rel = os.path.join("frames", f"step-{step:04d}.jpg")
                abs_frame = os.path.join(self.trace_dir, rel)
                with open(abs_frame, "wb") as f:
                    f.write(annotated)
                try:
                    os.chmod(abs_frame, 0o600)
                except OSError:
                    pass
                keyframe_rel = rel

        safe_argv = _redact_trace_argv(argv, command, sensitive, args=args)

        event = {
            "step": step,
            "ts": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
            "command": command,
            "display": display,
            "rc": rc,
            "argv": safe_argv,
            "protected_stopped": bool(sensitive),
            "result": sanitized_res,
        }
        if keyframe_rel:
            event["keyframe"] = keyframe_rel
        with open(self.jsonl_path, "a", encoding="utf-8") as handle:
            handle.write(json.dumps(event, ensure_ascii=False) + "\n")
        try:
            os.chmod(self.jsonl_path, 0o600)
        except OSError:
            pass
        generate_replay_html(self.trace_dir)


def cmd_replay(client, args) -> int:
    trace_dir = os.path.abspath(args.trace_dir)
    if not os.path.isdir(trace_dir):
        die(f"轨迹目录不存在：{args.trace_dir}", code=2, error="trace_not_found")
    html_path = generate_replay_html(trace_dir)
    out = {"ok": True, "trace_dir": trace_dir, "replay_html": html_path}

    if getattr(args, "video", False):
        ffmpeg = shutil.which("ffmpeg")
        if not ffmpeg:
            out.update({"ok": False, "error": "ffmpeg_not_available",
                        "hint": "需要安装 ffmpeg 才能合成 MP4 视频"})
            if args.json:
                print_json(out)
            else:
                print("失败：未找到 ffmpeg（已生成 replay.html）")
            return 1
        frames_dir = os.path.join(trace_dir, "frames")
        frames = sorted(
            f for f in (os.listdir(frames_dir) if os.path.isdir(frames_dir) else [])
            if f.lower().endswith((".jpg", ".jpeg", ".png"))
        )
        if not frames:
            out.update({"ok": False, "error": "no_keyframes",
                        "hint": "轨迹目录中没有可用关键帧图片"})
            if args.json:
                print_json(out)
            else:
                print("失败：轨迹目录中没有关键帧图片")
            return 1
        out_mp4 = os.path.abspath(args.out) if getattr(args, "out", "") else os.path.join(trace_dir, "replay.mp4")
        concat_path = None
        try:
            with tempfile.NamedTemporaryFile(
                mode="w", encoding="utf-8", dir=trace_dir, prefix=".concat.", suffix=".txt", delete=False
            ) as cf:
                concat_path = cf.name
                for name in frames:
                    abs_f = os.path.join(frames_dir, name).replace("'", "'\\''")
                    cf.write(f"file '{abs_f}'\nduration 0.6\n")
                abs_last = os.path.join(frames_dir, frames[-1]).replace("'", "'\\''")
                cf.write(f"file '{abs_last}'\n")
            proc = subprocess.run(
                [ffmpeg, "-y", "-f", "concat", "-safe", "0", "-i", concat_path,
                 "-vf", "pad=ceil(iw/2)*2:ceil(ih/2)*2", "-c:v", "libx264",
                 "-pix_fmt", "yuv420p", out_mp4],
                capture_output=True, text=True, timeout=60,
            )
            if proc.returncode != 0:
                out.update({"ok": False, "error": "ffmpeg_failed",
                            "detail": redact_secrets(proc.stderr or proc.stdout or "")[:300]})
                if args.json:
                    print_json(out)
                else:
                    print(f"失败：ffmpeg 合成失败 {out['detail']}")
                return 1
            out["video"] = out_mp4
        finally:
            if concat_path:
                try:
                    os.unlink(concat_path)
                except OSError:
                    pass

    if args.json:
        print_json(out)
    else:
        print(f"已生成回放：{html_path}" + (f" · 视频：{out['video']}" if out.get("video") else ""))
    return 0


def cmd_session(client: Client, args) -> int:
    """常驻 NDJSON 交互模式：复用单个 Keep-Alive Client 连续处理指令。"""
    for raw_line in sys.stdin:
        line = raw_line.strip()
        if not line:
            continue
        req_id = None
        try:
            req = json.loads(line)
        except json.JSONDecodeError as exc:
            sys.stdout.write(json.dumps(
                {"ok": False, "error": "invalid_json", "detail": str(exc)},
                ensure_ascii=False,
            ) + "\n")
            sys.stdout.flush()
            continue

        if not isinstance(req, dict):
            sys.stdout.write(json.dumps(
                {"ok": False, "error": "invalid_request"},
                ensure_ascii=False,
            ) + "\n")
            sys.stdout.flush()
            continue

        req_id = req.get("id")
        cmd_name = str(req.get("cmd") or req.get("command") or "").strip().lower()
        if cmd_name in ("quit", "exit"):
            resp = {"ok": True, "closed": True}
            if req_id is not None:
                resp["id"] = req_id
            sys.stdout.write(json.dumps(resp, ensure_ascii=False) + "\n")
            sys.stdout.flush()
            return 0

        try:
            if "path" in req:
                method = str(req.get("method") or ("POST" if req.get("body") is not None else "GET")).upper()
                res = client.json(str(req["path"]), method, req.get("body"))
                out_obj = {"ok": bool(res.get("ok")), "result": res}
            else:
                argv_list = req.get("argv")
                if not isinstance(argv_list, list):
                    cmd = req.get("cmd") or req.get("command")
                    extra_args = req.get("args") or []
                    if not cmd:
                        raise CliError("session 请求缺少 argv / cmd / path", code=2, error="invalid_arguments")
                    argv_list = [str(cmd)] + [str(a) for a in extra_args]
                else:
                    argv_list = [str(a) for a in argv_list]

                if "--json" not in argv_list:
                    argv_list = ["--json"] + argv_list

                buf = io.StringIO()
                err_buf = io.StringIO()
                try:
                    with contextlib.redirect_stdout(buf), contextlib.redirect_stderr(err_buf):
                        rc = main(argv_list, _shared_client=client)
                    txt = buf.getvalue().strip()
                    try:
                        parsed = json.loads(txt) if txt else {"ok": rc == 0}
                    except Exception:
                        parsed = {"ok": rc == 0, "output": txt}
                    out_obj = {"ok": rc == 0 and bool(parsed.get("ok", True)), "rc": rc, "result": parsed}
                except SystemExit as exc:
                    exit_code = exc.code if isinstance(exc.code, int) else 2
                    err_msg = redact_secrets((err_buf.getvalue() or buf.getvalue() or "").strip())
                    if exit_code == 0:
                        out_obj = {"ok": True, "rc": 0, "result": {"ok": True, "output": err_msg}}
                    else:
                        out_obj = {
                            "ok": False,
                            "rc": exit_code,
                            "result": {
                                "ok": False,
                                "error": "invalid_arguments",
                                "detail": err_msg[:400] or f"exit {exit_code}",
                            },
                        }
        except CliError as exc:
            out_obj = {"ok": False, "rc": exc.code,
                       "result": {"ok": False, "error": exc.error, "detail": redact_secrets(str(exc))}}
        except Exception as exc:
            out_obj = {"ok": False, "rc": 1,
                       "result": {"ok": False, "error": "session_error", "detail": redact_secrets(str(exc))}}

        if req_id is not None:
            out_obj["id"] = req_id
        sys.stdout.write(json.dumps(out_obj, ensure_ascii=False) + "\n")
        sys.stdout.flush()
    return 0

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
            print(f"  最近错误  {redact_secrets(str(core.get('last_error')))[:400]}")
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
    preset = getattr(args, "preset", None)
    independent_power = bool(getattr(args, "independent_power", False))
    max_slots = getattr(args, "max_slots", None)
    raw_width = getattr(args, "width", None)
    raw_height = getattr(args, "height", None)
    raw_dpi = getattr(args, "dpi", None)
    width = raw_width if raw_width is not None else (720 if preset == "fast" else 1080)
    height = raw_height if raw_height is not None else (1560 if preset == "fast" else 2340)
    dpi = raw_dpi if raw_dpi is not None else (280 if preset == "fast" else 420)
    if not (320 <= width <= VS_MAX_DIMENSION and 320 <= height <= VS_MAX_DIMENSION):
        die(f"--width/--height 必须在 320-{VS_MAX_DIMENSION} 之间", error="invalid_dimensions")
    if width * height > VS_MAX_PIXELS:
        die(f"虚拟屏总像素不能超过 {VS_MAX_PIXELS}（当前 {width * height}）", error="invalid_dimensions")
    if not (120 <= dpi <= 640):
        die("--dpi 必须在 120-640 之间", error="invalid_dpi")

    with _vscreen_state_lock():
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
                    "请先运行 ./droidhand.py vscreen destroy，或加 --force 重建。",
                    error="vscreen_register_failed")
            if not stop_state_core(client, state):
                die("旧虚拟屏核心仍存活且无法安全退出；"
                    "请先运行 ./droidhand.py vscreen destroy。",
                    error="vscreen_stop_failed")
            clear_vscreen_state()
            state_alive = False

        if app_error and not status:
            die(f"DroidHand App 不可达，且没有可复用的旧核心：{app_error}",
                error="app_unreachable")

        if status.get("registered") or args.force:
            try:
                cleared = client.json("/vscreen/destroy", "POST", {})
            except Exception:
                cleared = {}
            if cleared.get("kept_registered"):
                die("旧虚拟屏核心可能仍存活，注册线索尚未清除；"
                    "请先运行 ./droidhand.py vscreen destroy 确认清理后再 create。",
                    error="vscreen_cleanup_required")

        if priv_binary() is None:
            die("当前环境没有 priv（Shizuku）；虚拟屏核心必须以 shell 身份启动。",
                error="priv_not_available")
        try:
            apk = apk_path_via_priv()
        except RuntimeError as exc:
            die(f"读取 DroidHand APK 路径失败：{exc}", error="apk_path_failed")

        command = ["/system/bin/app_process", f"-Djava.class.path={apk}",
                   "/system/bin", "com.local.droidhand.VsCore", "--launch",
                   "--width", str(width), "--height", str(height), "--dpi", str(dpi)]
        if preset:
            command += ["--preset", str(preset)]
        if independent_power:
            command += ["--independent-power"]
        if max_slots is not None and int(max_slots) > 0:
            command += ["--max-slots", str(int(max_slots))]
        if args.idle_exit and args.idle_exit > 0:
            command += ["--idle-exit", str(args.idle_exit)]
        try:
            result = run_priv(command, timeout=90)
        except RuntimeError as exc:
            die(f"启动虚拟屏核心失败：{exc}", error="vscreen_start_failed")
        output = (result.stdout or "") + "\n" + (result.stderr or "")
        if priv_denied(result):
            die(priv_denied_hint() + "\n原始输出：" + redact_secrets(output).strip()[:500],
                error="priv_denied")

        bootstrap = parse_bootstrap(output)
        if bootstrap is None:
            error = parse_core_error(output)
            die("虚拟屏核心启动失败：" + redact_secrets(error or output).strip()[:800],
                error="vscreen_start_failed")

        port = int(bootstrap.get("port") or 0)
        token = bootstrap.get("token") or ""
        display_id = int(bootstrap.get("display_id") or 0)
        actual_width = int(bootstrap.get("width") or width)
        actual_height = int(bootstrap.get("height") or height)
        actual_density = int(bootstrap.get("density") or dpi)
        pid = int(bootstrap.get("pid") or 0)
        core_id = bootstrap.get("core_id") or ""
        rollback_state = {
            "port": port,
            "token": token,
            "display_id": display_id,
            "pid": pid,
        }
        try:
            if port <= 0 or display_id <= 0 or not token:
                die("虚拟屏核心返回的 bootstrap 不完整：" + json.dumps(
                    redact_secrets(bootstrap), ensure_ascii=False)[:400],
                    error="invalid_bootstrap")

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
                die("核心已启动，但注册到 DroidHand App 失败：" + json.dumps(
                    redact_secrets(registered), ensure_ascii=False)[:500],
                    error="vscreen_register_failed")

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
        except BaseException:
            try:
                stop_state_core(client, rollback_state, request_app=False)
            except Exception:
                pass
            raise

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
    status = _capture_last_result(args, client.json(path))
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


def cmd_vscreen_clear(client: Client, args) -> int:
    display = int(getattr(args, "display", 0) or 0)
    if display <= 0:
        args.vscreen = True
        try:
            display = resolve_display(client, args, force_refresh=True)
        except RuntimeError as exc:
            err = {"ok": False, "error": "vscreen_only", "hint": str(exc)}
            _capture_last_result(args, err)
            if args.json:
                print_json(err)
                return 1
            return check(err)
    if display <= 0:
        err = {"ok": False, "error": "vscreen_only",
               "hint": "vscreen clear 仅允许用于后台虚拟屏（display > 0），不会触碰主屏"}
        _capture_last_result(args, err)
        if args.json:
            print_json(err)
            return 1
        return check(err)
    result = _capture_last_result(args, client.json("/vscreen/clear", "POST", {"display": display}))
    if args.json:
        print_json(result)
        return 0 if result.get("ok") else 1
    if not result.get("ok"):
        return check(result, client, display)
    print(f"OK vscreen clear display {display}")
    return 0


def cmd_vscreen_destroy(client: Client, args) -> int:
    with _vscreen_state_lock():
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
        payload["ok"] = bool(destroyed)
        payload["destroyed"] = destroyed
        payload["display_id"] = display_id
        payload["state_cleared"] = state_cleared
        if noop:
            payload["noop"] = True
        if app_error:
            payload["app_error"] = app_error
        _capture_last_result(args, payload)
        print_json(payload)
        return 0 if destroyed else 1
    _capture_last_result(args, {"ok": bool(destroyed), "destroyed": destroyed,
                                "display_id": display_id, "state_cleared": state_cleared})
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
    json_mode = bool(getattr(args, "json", False))
    failures = 0
    try:
        health = client.json("/health")
    except urllib.error.URLError as exc:
        if getattr(args, "_autodiscover_pending", False) and not isinstance(exc.reason, (TimeoutError, socket.timeout)):
            raise
        if json_mode:
            print_json({
                "ok": False,
                "error": "bridge_unreachable",
                "detail": redact_secrets(str(exc)),
                "hint": "请先打开 DroidHand App，确认“本地 HTTP 服务”开关为开。",
            })
        else:
            print(f"FAIL  连接本地桥：{redact_secrets(str(exc))}")
            print("      请先打开 DroidHand App，确认“本地 HTTP 服务”开关为开。")
        return 2
    except Exception as exc:
        if json_mode:
            print_json({
                "ok": False,
                "error": "bridge_unreachable",
                "detail": redact_secrets(str(exc)),
                "hint": "请先打开 DroidHand App，确认“本地 HTTP 服务”开关为开。",
            })
        else:
            print(f"FAIL  连接本地桥：{redact_secrets(str(exc))}")
            print("      请先打开 DroidHand App，确认“本地 HTTP 服务”开关为开。")
        return 2

    ok = bool(health.get("ok") and health.get("service") == "droidhand")
    failures += 0 if ok else 1

    accessible = bool(health.get("accessibility"))
    failures += 0 if accessible else 1

    apps = client.json("/apps?launchable=1")
    app_count = apps.get("count", 0)
    apps_ok = bool(apps.get("ok") and app_count > 0)
    failures += 0 if apps_ok else 1

    tree = client.json("/screen/tree?limit=120")
    tree_count = tree.get("count", 0)
    skipped = 0
    tree_ok = False
    if not tree.get("ok") and tree.get("error") == "no_active_window":
        skipped += 1
        tree_ok = True
    else:
        tree_ok = bool(tree.get("ok") and tree_count > 0)
        failures += 0 if tree_ok else 1

    current = client.json("/screen/current")
    current_ok = bool(current.get("ok"))
    failures += 0 if current_ok else 1

    summary_payload = {
        "ok": failures == 0,
        "failures": failures,
        "skipped": skipped,
        "checks": {
            "health": {"ok": ok, "error": health.get("error")},
            "accessibility": {"ok": accessible},
            "apps": {"ok": apps_ok, "count": app_count, "error": apps.get("error")},
            "tree": {
                "ok": tree_ok,
                "skipped": skipped > 0,
                "count": tree_count,
                "windowCount": tree.get("windowCount", 0),
                "package": tree.get("package", ""),
                "error": tree.get("error"),
            },
            "current": {
                "ok": current_ok,
                "package": current.get("package", ""),
                "error": current.get("error"),
            },
        },
    }
    _capture_last_result(args, summary_payload)
    if json_mode:
        print_json(summary_payload)
        return 0 if failures == 0 else 1

    print(("PASS" if ok else "FAIL") + "  /health")
    print(("PASS" if accessible else "FAIL") + "  无障碍服务已连接")
    print(("PASS" if apps_ok else "FAIL") + f"  应用列表（{app_count} 个可启动应用）")
    if skipped:
        # 从宿主里跑时，前台往往只有宿主/系统窗口；这不算失败。
        print("SKIP  读屏（当前只有 DroidHand/系统窗口；打开任意应用后再跑）")
    else:
        print(("PASS" if tree_ok else "FAIL")
              + f"  读屏（{tree_count} 个节点，{tree.get('windowCount', 0)} 个窗口，"
                f"{tree.get('took_ms', '?')} ms，当前 {tree.get('package', '?')}）")
    print(("PASS" if current_ok else "FAIL")
          + f"  /screen/current（{current.get('package', '?')}）")

    if failures == 0:
        if skipped:
            print(f"\n无失败（{skipped} 项跳过）。")
        else:
            print("\n全部通过。")
        return 0
    print(f"\n{failures} 项未通过。")
    return 1


def main(argv=None, _shared_client=None) -> int:
    parser = argparse.ArgumentParser(
        description="DroidHand 本地控制命令行（127.0.0.1:18765）",
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog=__doc__.split("常用：", 1)[-1])
    parser.add_argument("--url", default=None, help=f"服务地址，默认 {DEFAULT_URL}")
    parser.add_argument("--token", default=None, help="访问 Token（推荐用 DROIDHAND_TOKEN 环境变量）")
    parser.add_argument("--timeout", type=float, default=30.0, help="请求超时秒数")
    parser.add_argument("--json", action="store_true", help="输出原始 JSON")
    parser.add_argument("--trace", default=None, help="录制 JSONL + 轨迹标注关键帧 + replay.html 到指定目录")

    sub = parser.add_subparsers(dest="command", required=True)

    sub.add_parser("health", help="查看服务与无障碍状态").set_defaults(func=cmd_health)

    p = sub.add_parser("apps", help="列出应用")
    p.add_argument("-q", "--query", default="", help="按名称或包名过滤")
    p.add_argument("--all", action="store_true", help="包含不可启动的应用")
    p.set_defaults(func=cmd_apps)

    p = sub.add_parser("launch", help="按包名或应用名打开应用（可指定虚拟屏）")
    p.add_argument("query")
    add_display_options(p)
    add_write_action_options(p)
    p.add_argument("--wait", type=float, default=0,
                   help="动作后额外等待秒数（透传 wait_ms，服务端最多 3s）")
    p.set_defaults(func=cmd_launch)

    p = sub.add_parser("open", help="直接通过 DeepLink URI 或预设别名拉起页面")
    p.add_argument("target", help="URI（如 https://... / tel:...）或预设别名")
    p.add_argument("--package", default="", help="限定目标包名")
    p.add_argument("--action", default="", help="显式 Intent Action")
    add_display_options(p)
    add_write_action_options(p)
    p.add_argument("--wait", type=float, default=0)
    p.set_defaults(func=cmd_open)

    p = sub.add_parser("shortcuts", help="枚举或触发应用 App Shortcuts")
    p.add_argument("package", help="目标包名")
    p.add_argument("--launch", default="", help="直接触发指定 shortcut id")
    add_display_options(p)
    add_write_action_options(p)
    p.add_argument("--wait", type=float, default=0)
    p.set_defaults(func=cmd_shortcuts)

    p = sub.add_parser("share", help="通过内置 FileProvider 分享文件给目标应用")
    p.add_argument("file", help="要分享的本地文件路径")
    p.add_argument("--to", default="", help="目标应用包名")
    p.add_argument("--mime", default="", help="MIME 类型（默认按扩展名推断）")
    add_display_options(p)
    add_write_action_options(p)
    p.add_argument("--wait", type=float, default=0)
    p.set_defaults(func=cmd_share)

    p = sub.add_parser("tree", help="读取当前屏幕结构（默认合并所有应用窗口）")
    p.add_argument("--limit", type=int, default=400)
    p.add_argument("--depth", type=int, default=60)
    p.add_argument("--package", default="", help="只读指定包名的窗口")
    p.add_argument("--raw", action="store_true", help="不过滤，返回原始节点（排查用）")
    p.add_argument("--fallback-uia", action="store_true",
                   help="节点少于 5 个时用 uiautomator dump 兜底（仅主屏）")
    p.add_argument("--brief", action="store_true",
                   help="精简输出：去掉区域等字段，只留文字/中心/动作标记")
    p.add_argument("--compact", action="store_true",
                   help="输出折叠后的 @eN 紧凑语义树")
    p.add_argument("--important", action="store_true",
                   help="按需包含非重要视图")
    p.add_argument("--diff-from", type=int, default=None,
                   help="指定上一版本号 rev 返回增量 Diff")
    p.add_argument("--norm", action="store_true",
                   help="将节点中心与区域换算为 0-1000 归一化坐标")
    p.add_argument("--actionable", action="store_true",
                   help="只保留可交互节点（可点击/长按/输入/滚动/勾选）")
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

    p = sub.add_parser("wait", help="等待文字出现/消失、前台包名或界面稳定")
    p.add_argument("--text", default="", help="要等待的文字")
    p.add_argument("--desc", default="", help="要等待的 content-desc")
    p.add_argument("--gone", action="store_true", help="等待目标消失")
    p.add_argument("--stable", action="store_true", help="等待界面稳定")
    p.add_argument("--stable-ms", type=int, default=400, help="界面稳定静默阈值（毫秒）")
    p.add_argument("--any", default="", help="多条件或匹配，如 'A|B|C'")
    p.add_argument("--timeout", type=float, default=10.0, help="超时秒数，默认 10")
    p.add_argument("--interval", type=float, default=0.3, help="轮询间隔秒数，默认 0.3")
    p.add_argument("--exact", action="store_true", help="精确匹配")
    p.add_argument("--package", default="", help="只在指定包名的窗口里找/等待指定包名")
    p.add_argument("--observe", choices=["auto", "diff", "full", "visual", "none"], default=None)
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

    for name, help_text in (("tap", "点击（坐标、@eN 句柄或文字）"),
                            ("longpress", "长按（坐标、@eN 句柄或文字）")):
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
                       help="坐标按 0-1000 归一化，由服务端按目标显示分辨率换算")
        p.add_argument("--anchor", choices=["center", "left", "right", "top", "bottom", "a11y"],
                       default="",
                       help="@eN 点击落点（默认 center；网页整行宽按钮用 left 或 a11y）")
        add_display_options(p)
        add_write_action_options(p, include_ref=True)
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
                   help="--x/--y 按 0-1000 归一化，由服务端按目标显示分辨率换算")
    p.add_argument("--blind", action="store_true",
                   help="0 节点页面盲贴：副屏走单轮 /screen/blind_input，主屏回退 priv")
    p.add_argument("--submit", action="store_true", help="输入后自动触发回车/搜索")
    p.add_argument("--restore-clipboard", action="store_true",
                   help="剪贴板粘贴前后自动备份并异步恢复原内容")
    p.add_argument("--clear", action="store_true", help="输入前先清空原有内容")
    add_display_options(p)
    add_write_action_options(p, include_ref=True)
    p.add_argument("--wait", type=float, default=0,
                   help="输入后额外等待秒数（服务端 wait_ms，服务端最多 3s）")
    p.set_defaults(func=cmd_input)

    p = sub.add_parser("swipe", help="滑动（支持 --curve 贝塞尔弧线）")
    p.add_argument("x1", type=int)
    p.add_argument("y1", type=int)
    p.add_argument("x2", type=int)
    p.add_argument("y2", type=int)
    p.add_argument("--duration", type=int, default=300, help="毫秒")
    p.add_argument("--curve", type=float, default=None, help="中点垂直弧度偏移像素")
    p.add_argument("--norm", action="store_true",
                   help="四个坐标都按 0-1000 归一化")
    add_display_options(p)
    add_write_action_options(p)
    p.add_argument("--wait", type=float, default=0,
                   help="滑动后额外等待秒数（透传 wait_ms，服务端最多 3s）")
    p.set_defaults(func=cmd_swipe)

    p = sub.add_parser("pinch", help="双指捏合/放大")
    p.add_argument("cx", type=int)
    p.add_argument("cy", type=int)
    p.add_argument("--scale", type=float, default=None, help="缩放倍率（>1 放大，<1 缩小）")
    p.add_argument("--start-dist", type=int, default=None)
    p.add_argument("--end-dist", type=int, default=None)
    p.add_argument("--angle", type=float, default=0.0, help="双指角度（度）")
    p.add_argument("--duration", type=int, default=300, help="毫秒")
    p.add_argument("--norm", action="store_true", help="中心点坐标按 0-1000 归一化")
    add_display_options(p)
    add_write_action_options(p)
    p.add_argument("--wait", type=float, default=0)
    p.set_defaults(func=cmd_pinch)

    p = sub.add_parser("drag", help="带起止停顿的拖拽手势（防惯性）")
    p.add_argument("x1", type=int)
    p.add_argument("y1", type=int)
    p.add_argument("x2", type=int)
    p.add_argument("y2", type=int)
    p.add_argument("--hold-start", type=int, default=300, help="起点按住毫秒")
    p.add_argument("--dwell-end", type=int, default=150, help="终点停顿毫秒")
    p.add_argument("--duration", type=int, default=500, help="移动耗时毫秒")
    p.add_argument("--norm", action="store_true", help="四个坐标按 0-1000 归一化")
    add_display_options(p)
    add_write_action_options(p)
    p.add_argument("--wait", type=float, default=0)
    p.set_defaults(func=cmd_drag)

    p = sub.add_parser("key", help="全局/系统按键与组合键：back/home/enter/delete/ctrl+a 等")
    p.add_argument("key")
    add_display_options(p)
    add_write_action_options(p)
    p.add_argument("--wait", type=float, default=0,
                   help="按键后额外等待秒数（透传 wait_ms，服务端最多 3s）")
    p.set_defaults(func=cmd_key)

    p = sub.add_parser("shot", help="截屏并保存（默认 max=768 quality=65）")
    p.add_argument("file", nargs="?", help="保存路径，默认为脚本目录下的 tmp/shot.jpg")
    p.add_argument("--format", choices=["png", "jpg", "jpeg"], default="jpg")
    p.add_argument("--max", type=int, default=768, help="最长边缩放到该像素（默认 768）")
    p.add_argument("--quality", type=int, default=65, help="JPEG 质量 30-100（默认 65）")
    p.add_argument("--b64", action="store_true", help="输出 base64 到标准输出")
    p.add_argument("--grid", action="store_true",
                   help="叠加 0-1000 半透明坐标网格（默认由服务端绘制）")
    p.add_argument("--client-grid", action="store_true",
                   help="强制由本机 Pillow 绘制网格（兜底模式）")
    p.add_argument("--som", action="store_true",
                   help="叠加与 @eN 句柄对齐的 Set-of-Marks 编号框")
    p.add_argument("--crop", default="", help="局部原生裁剪 X1,Y1,X2,Y2")
    p.add_argument("--norm", action="store_true", help="--crop 使用 0-1000 归一化坐标")
    add_display_options(p)
    p.set_defaults(func=cmd_shot)

    p = sub.add_parser("current", help="当前前台应用")
    add_display_options(p)
    p.set_defaults(func=cmd_current)

    p = sub.add_parser("batch", help="执行本地声明式批处理宏（JSON 字符串或文件路径）")
    p.add_argument("spec", help="JSON 字符串或 JSON 文件路径")
    p.add_argument("--norm", action="store_true", help="步骤坐标按 0-1000 归一化")
    p.add_argument("--observe", choices=["auto", "diff", "full", "visual", "none"], default=None)
    p.add_argument("--policy", choices=["normal", "safe"], default=None)
    p.add_argument("--dry-run", action="store_true", help="仅预览高危目标并截图，不执行真实动作")
    p.add_argument("--confirm-token", default="", help="30s 单次有效的 L2 高危确认令牌")
    p.add_argument("--stop-on-error", action="store_true")
    p.add_argument("--continue-on-error", action="store_true")
    add_display_options(p)
    p.set_defaults(func=cmd_batch)

    p = sub.add_parser("notifications", help="读取、等待或直接回复通知")
    p.add_argument("--wait", action="store_true", help="长轮询等待新通知")
    p.add_argument("--package", default="", help="按包名过滤")
    p.add_argument("--limit", type=int, default=50)
    p.add_argument("--since-id", type=int, default=0)
    p.add_argument("--after-id", type=int, default=0)
    p.add_argument("--timeout", type=float, default=10.0)
    p.add_argument("--reply", nargs=2, metavar=("KEY_OR_ID", "TEXT"),
                   help="通过 RemoteInput 后台回复指定通知")
    p.add_argument("--policy", choices=["normal", "safe"], default=None)
    p.add_argument("--confirm-token", default="")
    p.set_defaults(func=cmd_notifications)

    p = sub.add_parser("kill-switch", help="查询或切换急停 AI 开关")
    kg = p.add_mutually_exclusive_group()
    kg.add_argument("--on", action="store_true", help="开启急停熔断")
    kg.add_argument("--off", action="store_true", help="关闭急停恢复")
    kg.add_argument("--toggle", action="store_true", help="切换急停状态")
    kg.add_argument("--status", action="store_true", help="查询当前状态（默认）")
    p.set_defaults(func=cmd_kill_switch)

    p = sub.add_parser("session", help="常驻 NDJSON 标准输入/输出交互模式（复用连接）")
    p.set_defaults(func=cmd_session)

    p = sub.add_parser("replay", help="生成/导出 --trace 轨迹回放 HTML 与可选 MP4")
    p.add_argument("trace_dir", help="轨迹目录")
    p.add_argument("--video", action="store_true", help="调用 ffmpeg 合成 replay.mp4")
    p.add_argument("--out", default="", help="视频输出路径")
    p.set_defaults(func=cmd_replay)

    p = sub.add_parser("vscreen", help="后台虚拟屏：create / status / clear / destroy / slots")
    vs = p.add_subparsers(dest="vscreen_command", required=True)
    vc = vs.add_parser("create", help="通过 priv 启动 shell 虚拟屏核心")
    vc.add_argument("--width", type=int, default=None)
    vc.add_argument("--height", type=int, default=None)
    vc.add_argument("--dpi", type=int, default=None)
    vc.add_argument("--preset", choices=["fast", "default"], default=None,
                    help="fast=720x1560 @280")
    vc.add_argument("--independent-power", action="store_true", default=False,
                    help="实验特性：尝试申请独立亮屏/解锁标志")
    vc.add_argument("--max-slots", type=int, default=None, help="核心最大虚拟屏槽位数 (1-3)")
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
    vcl = vs.add_parser("clear", help="清掉虚拟屏残留弹窗/协议框并退回桌面（不碰主屏）")
    vcl.add_argument("--display", type=int, default=0,
                     help="指定虚拟屏 display_id（默认自动查找当前活跃虚拟屏）")
    vcl.add_argument("--json", action="store_true", default=argparse.SUPPRESS,
                     help=argparse.SUPPRESS)
    vcl.set_defaults(func=cmd_vscreen_clear)
    vd = vs.add_parser("destroy", help="销毁虚拟屏并清理注册")
    vd.add_argument("--json", action="store_true", default=argparse.SUPPRESS,
                    help=argparse.SUPPRESS)
    vd.set_defaults(func=cmd_vscreen_destroy)
    vsl = vs.add_parser("slots", help="查看或管理多虚拟屏槽位")
    vsl.add_argument("--create", action="store_true", help="在同一核心中新增槽位")
    vsl.add_argument("--preset", choices=["fast", "default"], default=None)
    vsl.add_argument("--width", type=int, default=None)
    vsl.add_argument("--height", type=int, default=None)
    vsl.add_argument("--dpi", type=int, default=None)
    vsl.add_argument("--destroy", type=int, default=None, help="销毁指定 display_id 槽位")
    vsl.add_argument("--idle", type=int, default=None, help="挂起指定 display_id Surface")
    vsl.add_argument("--resume", type=int, default=None, help="恢复指定 display_id Surface")
    vsl.add_argument("--json", action="store_true", default=argparse.SUPPRESS,
                     help=argparse.SUPPRESS)
    vsl.set_defaults(func=cmd_vscreen_slots)

    p = sub.add_parser("selftest", help="一键验收：健康/无障碍/应用/读屏")
    p.set_defaults(func=cmd_selftest)

    # 让 --json 和 --trace 放在子命令后面也生效（例如 tree --json）。
    # default=SUPPRESS 很关键：子命令未显式传时不能覆盖顶层值。
    for subparser in sub.choices.values():
        subparser.add_argument("--json", action="store_true", default=argparse.SUPPRESS,
                               help=argparse.SUPPRESS)
        subparser.add_argument("--trace", default=argparse.SUPPRESS,
                               help=argparse.SUPPRESS)

    args = parser.parse_args(argv)
    raw_display = getattr(args, "display", None)
    if raw_display is None:
        args.display = 0
    resolved_url = args.url if args.url is not None else (getattr(_shared_client, "base", None) or DEFAULT_URL)
    resolved_token = args.token if args.token is not None else (getattr(_shared_client, "token", None) or DEFAULT_TOKEN)
    can_autodiscover = (
        args.url is None
        and not _URL_EXPLICIT
        and DEFAULT_URL == "http://127.0.0.1:18765"
    )
    client_base = resolved_url

    def _run_once(target_url: str, autodiscover_pending: bool) -> int:
        nonlocal client_base
        own_client = _shared_client is None
        client = _shared_client if not own_client else Client(target_url, resolved_token, args.timeout)
        try:
            client_base = getattr(client, "base", target_url)
            if args.command not in ("health", "replay") and not resolved_token:
                raise CliError(
                    "请在 DroidHand 首页复制本机 Token 并设置 DROIDHAND_TOKEN",
                    error="missing_token",
                    code=2,
                )
            args._autodiscover_pending = autodiscover_pending
            args._vscreen_optimistic = False
            if getattr(args, "vscreen", False) and raw_display is None:
                args.display = resolve_display(client, args)

            if getattr(args, "_vscreen_optimistic", False) and args.command != "session":
                try:
                    rc = args.func(_OptimisticVscreenClient(client), args)
                except _StaleVscreenError:
                    args._vscreen_optimistic = False
                    args.display = resolve_display(client, args, force_refresh=True)
                    rc = args.func(client, args)
            else:
                rc = args.func(client, args)

            trace_dir = getattr(args, "trace", None)
            if trace_dir and args.command not in ("session", "replay"):
                try:
                    trace_argv = list(sys.argv[1:]) if argv is None else list(argv)
                    TraceRecorder(trace_dir).record_step(client, args, rc, trace_argv)
                except Exception as exc:
                    print(f"提示：--trace 写入失败（{redact_secrets(str(exc))}）", file=sys.stderr)
            return rc
        finally:
            if own_client:
                close_fn = getattr(client, "close", None)
                if callable(close_fn):
                    try:
                        close_fn()
                    except Exception:
                        pass

    try:
        try:
            return _run_once(resolved_url, can_autodiscover)
        except urllib.error.URLError as exc:
            if (can_autodiscover
                    and not isinstance(exc.reason, (TimeoutError, socket.timeout))):
                discovered = discover_bridge_url()
                if discovered and discovered != resolved_url:
                    return _run_once(discovered, False)
            raise
    except CliError as exc:
        if args.json:
            payload = {"ok": False, "error": exc.error, "detail": redact_secrets(str(exc))}
            if exc.extra:
                payload.update(redact_secrets(exc.extra))
            print_json(payload)
        else:
            print(f"失败：{redact_secrets(str(exc))}", file=sys.stderr)
        return exc.code
    except urllib.error.HTTPError as exc:
        raw_body = getattr(exc, "_cached_body", None)
        if raw_body is None:
            try:
                raw_body = exc.read()
            except Exception:
                raw_body = b""
        body = raw_body.decode("utf-8", "replace") if isinstance(raw_body, bytes) else str(raw_body)
        if args.json:
            parsed = None
            try:
                candidate = json.loads(body)
                if isinstance(candidate, dict):
                    parsed = redact_secrets(candidate)
            except Exception:
                parsed = None
            if parsed is not None:
                parsed["ok"] = False
                parsed["http"] = exc.code
                print_json(parsed)
            else:
                print_json({
                    "ok": False,
                    "error": "unauthorized" if exc.code == 401 else f"http_{exc.code}",
                    "http": exc.code,
                    "detail": redact_secrets(body)[:300],
                })
        else:
            if exc.code == 401:
                print("失败：Token 不对（HTTP 401）。用 --token 或 DROIDHAND_TOKEN 指定。")
            else:
                print(f"失败：HTTP {exc.code} {redact_secrets(body)[:300]}")
        return 1
    except (TimeoutError, socket.timeout) as exc:
        if args.json:
            print_json({
                "ok": False,
                "error": "request_timeout",
                "detail": redact_secrets(str(exc)),
            })
        else:
            print(f"失败：请求超时（{redact_secrets(str(exc))}）", file=sys.stderr)
        return 1
    except urllib.error.URLError as exc:
        if isinstance(exc.reason, (TimeoutError, socket.timeout)):
            if args.json:
                print_json({
                    "ok": False,
                    "error": "request_timeout",
                    "detail": redact_secrets(str(exc.reason)),
                })
            else:
                print(f"失败：请求超时（{redact_secrets(str(exc.reason))}）", file=sys.stderr)
            return 1
        if args.json:
            print_json({
                "ok": False,
                "error": "connection_failed",
                "url": client_base,
                "detail": redact_secrets(str(exc.reason)),
                "hint": "请先打开 DroidHand App，确认“本地 HTTP 服务”开关为开。",
            })
        else:
            print(f"失败：连不上 {client_base}（{redact_secrets(str(exc.reason))}）")
            print("      请先打开 DroidHand App，确认“本地 HTTP 服务”开关为开。")
        return 2
    except RuntimeError as exc:
        if args.json:
            print_json({
                "ok": False,
                "error": "runtime_error",
                "detail": redact_secrets(str(exc)),
            })
        else:
            print(f"失败：{redact_secrets(str(exc))}", file=sys.stderr)
        return 2
    except KeyboardInterrupt:
        return 130


if __name__ == "__main__":
    sys.exit(main())
