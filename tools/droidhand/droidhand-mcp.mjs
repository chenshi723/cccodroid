#!/usr/bin/env node
/**
 * DroidHand thin persistent 4-tool stdio MCP server (Node.js ESM, zero npm deps).
 *
 * Exposes exactly 4 tools over MCP JSON-RPC 2.0 (newline-delimited stdin/stdout):
 *   - dh_observe
 *   - dh_act
 *   - dh_batch
 *   - dh_manage
 *
 * Transport: persistent HTTP/1.1 Keep-Alive connection pool strictly bound to 127.0.0.1.
 * Privacy: built-in PROTECTED_PACKAGES / HOST_PACKAGES / self filtering before reading,
 *          recording, or injecting # app_hints from app_memory.json.
 */

import { spawn } from "node:child_process";
import crypto from "node:crypto";
import fs from "node:fs";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import readline from "node:readline";

const SERVER_NAME = "droidhand";
const SERVER_VERSION = "1.3.2";
const MCP_PROTOCOL_VERSION = "2024-11-05";

const DEFAULT_HOST = "127.0.0.1";
const DEFAULT_PORT = 18765;
const DISCOVERY_PORT_START = 18765;
const DISCOVERY_PORT_END = 18774;
const DEFAULT_TIMEOUT_MS = 30000;
const HEALTH_SCAN_TIMEOUT_MS = 450;

const KEEPASS2ANDROID_PREFIX = "keepass2android.";

const PROTECTED_PACKAGES = new Set([
  // 系统权限、安装包确认、凭据与 VPN 授权框
  "com.android.permissioncontroller",
  "com.google.android.permissioncontroller",
  "com.android.packageinstaller",
  "com.google.android.packageinstaller",
  "com.miui.packageinstaller",
  "com.miui.securitycenter",
  "com.oplus.appdetail",
  "com.vivo.permissionmanager",
  "com.huawei.systemmanager",
  "com.android.vpndialogs",
  "com.android.credentialmanager",
  "com.android.keychain",
  // 支付与数字钱包
  "com.eg.android.AlipayGphone",
  "com.unionpay",
  "com.paypal.android.p2pmobile",
  "com.google.android.apps.walletnfcrel",
  "com.mipay.wallet",
  "com.huawei.wallet",
  "com.finshell.wallet",
  "com.nearme.atlas",
  "com.vivo.wallet",
  // 手机银行与金融客户端
  "com.icbc",
  "com.chinamworld.main",
  "com.chinamworld.bocmbci",
  "com.android.bankabc",
  "com.bankcomm.Bankcomm",
  "cmb.pb",
  "com.yitong.mbank.psbc",
  "com.ecitic.bank.mobile",
  "cn.com.spdb.mobilebank.per",
  "cn.com.cmbc.newmbank",
  "com.cebbank.mobile.cemb",
  "com.pingan.paces.ccms",
  "com.cib.cibmb",
  "com.hxb.mobile.client",
  "com.webank.wemoney",
  "com.mybank.android.phone",
  "hk.com.hsbc.hsbchkmobilebanking",
  "com.chase.sig.android",
  // 2FA 动态口令与密码管理器
  "com.google.android.apps.authenticator2",
  "com.azure.authenticator",
  "com.duosecurity.duomobile",
  "com.authy.authy",
  "com.beemdevelopment.aegis",
  "org.fedorahosted.freeotp",
  "org.fedorahosted.freeotpplus",
  "me.jmh.authenticatorpro",
  "com.twofasapp",
  "com.x8bit.bitwarden",
  "com.agilebits.onepassword",
  "com.dashlane",
  "com.lastpass.lpandroid",
  "proton.android.pass",
  "com.kunzisoft.keepass.free",
  "com.kunzisoft.keepass.libre",
]);

const COMPANION_HOST_PACKAGES = new Set([
  "ha.chi.neo",
  "ha.chi.codnexture",
]);

const HOST_PACKAGES = new Set([
  "ha.chi.neo",
  "ha.chi.codnexture",
  "ha.chi.mia",
  "cc.codroid",
  "cc.fork.v4",
]);

const SYSTEM_BLOCKED_PACKAGES = new Set([
  "com.local.droidhand",
  "com.android.systemui",
]);

function allowCompanionHosts() {
  return String(process.env.DROIDHAND_ALLOW_COMPANION_HOSTS || "").trim() === "1";
}

function normalizePkg(pkg) {
  return typeof pkg === "string" ? pkg.trim() : "";
}

function isProtectedPackage(pkg) {
  const p = normalizePkg(pkg);
  if (!p) return false;
  return PROTECTED_PACKAGES.has(p) || p.startsWith(KEEPASS2ANDROID_PREFIX);
}

function isHostPackage(pkg) {
  const p = normalizePkg(pkg);
  if (!p || !HOST_PACKAGES.has(p)) return false;
  if (allowCompanionHosts() && COMPANION_HOST_PACKAGES.has(p)) return false;
  return true;
}

function isProtectedOrBlocked(pkg) {
  const p = normalizePkg(pkg);
  if (!p) return false;
  return isProtectedPackage(p) || isHostPackage(p) || SYSTEM_BLOCKED_PACKAGES.has(p);
}

// ---------------------------------------------------------------------------
// Config, token & loopback-only URL resolution
// ---------------------------------------------------------------------------

function candidateConfigPaths() {
  const paths = [];
  if (process.env.DROIDHAND_CONFIG) {
    paths.push(process.env.DROIDHAND_CONFIG);
  }
  const home = os.homedir();
  if (home) {
    paths.push(path.join(home, ".config", "droidhand", "config.json"));
  }
  paths.push(
    "/data/data/ha.chi.neo/files/home/.config/droidhand/config.json",
    "/data/user/0/ha.chi.neo/files/home/.config/droidhand/config.json",
    "/data/data/ha.chi.codnexture/files/home/.config/droidhand/config.json",
    "/data/user/0/ha.chi.codnexture/files/home/.config/droidhand/config.json",
    "/data/data/ha.chi.mia/files/home/.config/droidhand/config.json",
    "/data/user/0/ha.chi.mia/files/home/.config/droidhand/config.json",
    "/data/data/com.termux/files/home/.config/droidhand/config.json",
  );
  return [...new Set(paths)];
}

function loadConfigFile() {
  for (const filePath of candidateConfigPaths()) {
    try {
      const raw = fs.readFileSync(filePath, "utf8");
      const parsed = JSON.parse(raw);
      if (parsed && typeof parsed === "object" && !Array.isArray(parsed)) {
        return parsed;
      }
    } catch {
      // Ignore missing or unreadable candidate files.
    }
  }
  return {};
}

function parseLoopbackUrl(rawUrl) {
  if (typeof rawUrl !== "string" || !rawUrl.trim()) {
    throw new Error("Empty DroidHand URL");
  }
  let parsed;
  try {
    parsed = new URL(rawUrl.trim());
  } catch {
    throw new Error(`Invalid DroidHand URL: ${rawUrl}`);
  }
  if (parsed.protocol !== "http:") {
    throw new Error("DroidHand URL must use http://127.0.0.1:<port>");
  }
  if (parsed.hostname !== DEFAULT_HOST) {
    throw new Error("DroidHand URL must target loopback 127.0.0.1 only");
  }
  if (parsed.username || parsed.password) {
    throw new Error("DroidHand URL must not contain credentials");
  }
  if ((parsed.pathname && parsed.pathname !== "/") || parsed.search || parsed.hash) {
    throw new Error("DroidHand URL must not contain path, query, or fragment");
  }
  const port = Number(parsed.port);
  if (!Number.isInteger(port) || port < 1 || port > 65535) {
    throw new Error("DroidHand URL must specify a valid port (1..65535)");
  }
  if (parsed.host !== `${DEFAULT_HOST}:${port}`) {
    throw new Error("DroidHand URL must be http://127.0.0.1:<port>");
  }
  return {
    baseUrl: `http://${DEFAULT_HOST}:${port}`,
    host: DEFAULT_HOST,
    port,
  };
}

// ---------------------------------------------------------------------------
// Persistent Keep-Alive loopback HTTP client
// ---------------------------------------------------------------------------

const httpAgent = new http.Agent({
  keepAlive: true,
  maxSockets: 4,
  keepAliveMsecs: 2000,
});

class BridgeClient {
  constructor() {
    this.config = loadConfigFile();
    this.explicitUrl = Boolean(process.env.DROIDHAND_URL || this.config.url);
    const initialUrl = process.env.DROIDHAND_URL || this.config.url || `http://${DEFAULT_HOST}:${DEFAULT_PORT}`;
    this.endpoint = parseLoopbackUrl(initialUrl);
    this.token = String(process.env.DROIDHAND_TOKEN || this.config.token || "");
    this.discovered = false;
  }

  refreshCredentialsIfNeeded() {
    if (!this.token || !this.explicitUrl) {
      const latest = loadConfigFile();
      if (!this.token) {
        this.token = String(process.env.DROIDHAND_TOKEN || latest.token || "");
      }
      if (!this.explicitUrl && latest.url) {
        this.endpoint = parseLoopbackUrl(latest.url);
        this.explicitUrl = true;
      }
    }
  }

  async rawRequest(endpoint, reqPath, { method = "GET", payload = undefined, timeoutMs = DEFAULT_TIMEOUT_MS, headers = {} } = {}) {
    const bodyBuf = payload !== undefined
      ? Buffer.from(JSON.stringify(payload), "utf8")
      : null;

    const reqHeaders = {
      Host: `${endpoint.host}:${endpoint.port}`,
      Connection: "keep-alive",
      ...headers,
    };
    if (this.token) {
      reqHeaders["X-DroidHand-Token"] = this.token;
    }
    if (bodyBuf !== null) {
      reqHeaders["Content-Type"] = "application/json; charset=utf-8";
      reqHeaders["Content-Length"] = String(bodyBuf.length);
    }

    const doOnce = () => new Promise((resolve, reject) => {
      const req = http.request({
        agent: httpAgent,
        hostname: endpoint.host,
        port: endpoint.port,
        path: reqPath,
        method,
        headers: reqHeaders,
        timeout: timeoutMs,
      }, (res) => {
        const chunks = [];
        res.on("data", (chunk) => chunks.push(chunk));
        res.on("end", () => {
          resolve({
            status: res.statusCode || 0,
            headers: res.headers,
            body: Buffer.concat(chunks),
          });
        });
        res.on("error", reject);
      });

      req.on("timeout", () => {
        req.destroy(Object.assign(new Error("request_timeout"), { code: "ETIMEDOUT" }));
      });
      req.on("error", reject);

      if (bodyBuf !== null) {
        req.write(bodyBuf);
      }
      req.end();
    });

    try {
      return await doOnce();
    } catch (err) {
      // Retry once if a pooled Keep-Alive socket was closed by server idle timeout.
      if (err && (err.code === "ECONNRESET" || err.code === "EPIPE" || err.message === "socket hang up")) {
        return await doOnce();
      }
      throw err;
    }
  }

  async discoverPort() {
    for (let port = DISCOVERY_PORT_START; port <= DISCOVERY_PORT_END; port++) {
      const candidate = { baseUrl: `http://${DEFAULT_HOST}:${port}`, host: DEFAULT_HOST, port };
      try {
        const res = await this.rawRequest(candidate, "/health", {
          method: "GET",
          timeoutMs: HEALTH_SCAN_TIMEOUT_MS,
        });
        if (res.status === 200) {
          const parsed = JSON.parse(res.body.toString("utf8"));
          if (parsed && parsed.ok && parsed.service === "droidhand") {
            this.endpoint = candidate;
            this.discovered = true;
            return candidate;
          }
        }
      } catch {
        // Continue scanning next port.
      }
    }
    return null;
  }

  async request(reqPath, options = {}) {
    this.refreshCredentialsIfNeeded();
    try {
      return await this.rawRequest(this.endpoint, reqPath, options);
    } catch (err) {
      const canDiscover = !this.explicitUrl && err && (err.code === "ECONNREFUSED" || err.code === "ECONNRESET");
      if (canDiscover) {
        const found = await this.discoverPort();
        if (found) {
          return await this.rawRequest(this.endpoint, reqPath, options);
        }
      }
      throw err;
    }
  }

  async json(reqPath, method = "GET", payload = undefined, timeoutMs = DEFAULT_TIMEOUT_MS) {
    let res;
    try {
      res = await this.request(reqPath, { method, payload, timeoutMs });
    } catch (err) {
      return {
        ok: false,
        error: err && err.code === "ETIMEDOUT" ? "request_timeout" : "bridge_unreachable",
        detail: err ? String(err.message || err) : "unknown_error",
        url: this.endpoint.baseUrl,
        hint: "Ensure DroidHand App is open with Local HTTP Bridge enabled, or check DROIDHAND_URL/DROIDHAND_TOKEN.",
      };
    }

    if (res.status === 304) {
      return { ok: true, not_modified: true, http: 304 };
    }
    const text = res.body.toString("utf8");
    try {
      const parsed = JSON.parse(text);
      if (parsed && typeof parsed === "object" && !Array.isArray(parsed)) {
        if (res.status >= 400 && parsed.ok === undefined) {
          parsed.ok = false;
        }
        if (res.status >= 400) {
          parsed.http = res.status;
        }
        return parsed;
      }
    } catch {
      // Non-JSON response below.
    }
    return {
      ok: res.status >= 200 && res.status < 300,
      http: res.status,
      error: res.status === 401 ? "unauthorized" : (res.status >= 400 ? `http_${res.status}` : "non_json_response"),
      detail: text.slice(0, 300),
    };
  }

  async binaryOrJson(reqPath, timeoutMs = DEFAULT_TIMEOUT_MS) {
    let res;
    try {
      res = await this.request(reqPath, { method: "GET", timeoutMs });
    } catch (err) {
      return {
        kind: "json",
        data: {
          ok: false,
          error: err && err.code === "ETIMEDOUT" ? "request_timeout" : "bridge_unreachable",
          detail: err ? String(err.message || err) : "unknown_error",
          url: this.endpoint.baseUrl,
        },
      };
    }

    const ctype = String(res.headers["content-type"] || "").toLowerCase();
    if (res.status === 200 && ctype.startsWith("image/")) {
      const mimeType = ctype.split(";")[0].trim() || "image/jpeg";
      return {
        kind: "image",
        mimeType,
        base64: res.body.toString("base64"),
        width: Number(res.headers["x-droidhand-width"]) || undefined,
        height: Number(res.headers["x-droidhand-height"]) || undefined,
        screenWidth: Number(res.headers["x-droidhand-screen-width"]) || undefined,
        screenHeight: Number(res.headers["x-droidhand-screen-height"]) || undefined,
        dhash: res.headers["x-droidhand-dhash"] ? String(res.headers["x-droidhand-dhash"]) : undefined,
        frameSeq: res.headers["x-frame-seq"] !== undefined ? Number(res.headers["x-frame-seq"]) : undefined,
        etag: res.headers["etag"] ? String(res.headers["etag"]) : undefined,
      };
    }

    const text = res.body.toString("utf8");
    try {
      const parsed = JSON.parse(text);
      if (parsed && typeof parsed === "object" && !Array.isArray(parsed)) {
        if (res.status >= 400 && parsed.ok === undefined) {
          parsed.ok = false;
        }
        if (res.status >= 400) {
          parsed.http = res.status;
        }
        if (parsed.ok && typeof parsed.base64 === "string" && parsed.base64.length > 0) {
          return {
            kind: "image",
            mimeType: parsed.mime || "image/jpeg",
            base64: parsed.base64,
            width: parsed.width,
            height: parsed.height,
            dhash: parsed.dhash,
          };
        }
        return { kind: "json", data: parsed };
      }
    } catch {
      // Fall through to non-JSON error.
    }

    return {
      kind: "json",
      data: {
        ok: false,
        http: res.status,
        error: res.status === 401 ? "unauthorized" : `http_${res.status}`,
        detail: text.slice(0, 300),
      },
    };
  }
}

const bridge = new BridgeClient();

// ---------------------------------------------------------------------------
// Privacy-preserving local app_memory.json & # app_hints
// ---------------------------------------------------------------------------

function primaryAppMemoryPath() {
  if (process.env.DROIDHAND_APP_MEMORY) {
    return process.env.DROIDHAND_APP_MEMORY;
  }
  const home = os.homedir();
  return path.join(home || "/data/user/0/ha.chi.neo/files/home", ".config", "droidhand", "app_memory.json");
}

function candidateAppMemoryPaths() {
  const paths = [primaryAppMemoryPath()];
  if (!process.env.DROIDHAND_APP_MEMORY) {
    paths.push(
      "/data/data/ha.chi.neo/files/home/.config/droidhand/app_memory.json",
      "/data/user/0/ha.chi.neo/files/home/.config/droidhand/app_memory.json",
      "/data/data/ha.chi.codnexture/files/home/.config/droidhand/app_memory.json",
      "/data/user/0/ha.chi.codnexture/files/home/.config/droidhand/app_memory.json",
      "/data/data/ha.chi.mia/files/home/.config/droidhand/app_memory.json",
      "/data/user/0/ha.chi.mia/files/home/.config/droidhand/app_memory.json",
      "/data/data/com.termux/files/home/.config/droidhand/app_memory.json",
    );
  }
  return [...new Set(paths)];
}

const SECRET_FIELD_NAMES = new Set([
  "password",
  "passcode",
  "otp",
  "pin",
  "token",
  "confirm_token",
  "lease_token",
  "secret",
  "core_id",
  "authorization",
  "cookie",
  "x-droidhand-token",
  "x-droidhand-vscreen",
  "x-droidhand-lease",
]);

const SENSITIVE_TEXT_RE = /(?:\b(?:token|core_id|password|passcode|otp|2fa|pin|secret|authorization|cookie)\s*[:=]\s*\S+|\bBearer\s+\S+|(?:验证码|校验码|动态码|安全码|动态口令|一次性密码|支付密码).{0,16}\d{4,8})/i;
const BLOCKED_URI_PREFIXES = ["file:", "intent:", "android-app:", "content://com.local.droidhand"];
const BLOCKED_URI_RE = /(?:^|[\s"'(=])(?:file:|intent:|android-app:|content:\/\/com\.local\.droidhand)/i;

function containsSensitiveText(value) {
  return typeof value === "string" && SENSITIVE_TEXT_RE.test(value);
}

function isBlockedUri(value) {
  if (typeof value !== "string") return false;
  const trimmed = value.trim().toLowerCase();
  if (!trimmed) return false;
  return BLOCKED_URI_PREFIXES.some((prefix) => trimmed.startsWith(prefix)) || BLOCKED_URI_RE.test(trimmed);
}

function sanitizeStepValue(val) {
  if (typeof val === "string") {
    if (containsSensitiveText(val) || isBlockedUri(val)) return undefined;
    return val;
  }
  if (Array.isArray(val)) {
    const out = [];
    for (const item of val) {
      const cleaned = sanitizeStepValue(item);
      if (cleaned !== undefined) out.push(cleaned);
    }
    return out;
  }
  if (val && typeof val === "object") {
    const out = {};
    for (const [k, v] of Object.entries(val)) {
      if (SECRET_FIELD_NAMES.has(String(k).toLowerCase())) continue;
      const cleaned = sanitizeStepValue(v);
      if (cleaned !== undefined) out[k] = cleaned;
    }
    return out;
  }
  return val;
}

function sanitizeSteps(steps) {
  if (!Array.isArray(steps)) return [];
  const cleaned = [];
  for (const raw of steps) {
    if (!raw || typeof raw !== "object" || Array.isArray(raw)) continue;
    const op = String(raw.op || raw.action || "").trim().toLowerCase();
    const item = {};
    for (const [k, v] of Object.entries(raw)) {
      const kl = String(k).toLowerCase();
      if (SECRET_FIELD_NAMES.has(kl)) {
        continue;
      }
      if (kl === "text") {
        if (op === "input" || op === "blind_input" || op === "notifications_reply") {
          continue;
        }
        if (raw.password || containsSensitiveText(String(v)) || isBlockedUri(String(v))) {
          continue;
        }
      }
      const sanitizedVal = sanitizeStepValue(v);
      if (sanitizedVal !== undefined) {
        item[k] = sanitizedVal;
      }
    }
    if (Object.keys(item).length > 0) {
      cleaned.push(item);
    }
  }
  return cleaned;
}

function sanitizeDeeplinks(deeplinks) {
  if (!Array.isArray(deeplinks)) return [];
  const result = [];
  const seen = new Set();
  for (const entry of deeplinks) {
    if (!entry || typeof entry !== "object" || Array.isArray(entry)) continue;
    const uri = typeof entry.uri === "string" ? entry.uri.trim() : "";
    const label = typeof entry.label === "string" ? entry.label.trim() : "";
    if (!uri) continue;
    if (isBlockedUri(uri) || containsSensitiveText(uri) || containsSensitiveText(label)) {
      continue;
    }
    if (seen.has(uri)) continue;
    seen.add(uri);
    result.push({ label: label.slice(0, 80), uri: uri.slice(0, 512) });
  }
  return result;
}

function sanitizeStrList(items, maxItems = 32, maxLen = 160) {
  if (!Array.isArray(items)) return [];
  const result = [];
  const seen = new Set();
  for (const item of items) {
    if (typeof item !== "string") continue;
    const val = item.trim();
    if (!val || val.length > maxLen || containsSensitiveText(val) || isBlockedUri(val)) {
      continue;
    }
    if (!seen.has(val)) {
      seen.add(val);
      result.push(val);
    }
    if (result.length >= maxItems) break;
  }
  return result;
}

function sanitizeAppEntry(entry) {
  if (!entry || typeof entry !== "object" || Array.isArray(entry)) {
    return {};
  }
  const out = {};
  if (typeof entry.profile === "string") {
    const prof = entry.profile.trim();
    if (prof && !containsSensitiveText(prof) && !isBlockedUri(prof)) {
      out.profile = prof.slice(0, 64);
    }
  }
  const vc = Number(entry.version_code || 0);
  if (Number.isInteger(vc) && vc > 0) {
    out.version_code = vc;
  }
  const deeplinks = sanitizeDeeplinks(entry.deeplinks);
  if (deeplinks.length > 0) {
    out.deeplinks = deeplinks;
  }
  if (entry.recipes && typeof entry.recipes === "object" && !Array.isArray(entry.recipes)) {
    const recipesOut = {};
    for (const [task, rec] of Object.entries(entry.recipes)) {
      if (typeof task !== "string" || !task.trim() || containsSensitiveText(task) || isBlockedUri(task)) {
        continue;
      }
      if (!rec || typeof rec !== "object" || Array.isArray(rec)) continue;
      const steps = sanitizeSteps(rec.steps);
      if (steps.length === 0) continue;
      const rvc = Number(rec.version_code || 0);
      const updatedAt = Number(rec.updated_at || 0);
      recipesOut[task.trim().slice(0, 120)] = {
        version_code: Number.isInteger(rvc) && rvc > 0 ? rvc : 0,
        steps,
        updated_at: Number.isFinite(updatedAt) && updatedAt > 0 ? Math.trunc(updatedAt) : 0,
      };
    }
    if (Object.keys(recipesOut).length > 0) {
      out.recipes = recipesOut;
    }
  }
  const skipTexts = sanitizeStrList(entry.skip_texts);
  if (skipTexts.length > 0) {
    out.skip_texts = skipTexts;
  }
  const hints = sanitizeStrList(entry.hints);
  if (hints.length > 0) {
    out.hints = hints;
  }
  return out;
}

function sanitizeMemoryDoc(data) {
  const appsOut = {};
  if (data && typeof data === "object" && !Array.isArray(data) && data.apps && typeof data.apps === "object" && !Array.isArray(data.apps)) {
    for (const [pkg, entry] of Object.entries(data.apps)) {
      const cleanPkg = normalizePkg(pkg);
      if (!cleanPkg || isProtectedOrBlocked(cleanPkg)) continue;
      const cleaned = sanitizeAppEntry(entry);
      if (Object.keys(cleaned).length > 0) {
        appsOut[cleanPkg] = cleaned;
      }
    }
  }
  return { version: 1, apps: appsOut };
}

const SCRIPT_DIR = path.dirname(decodeURIComponent(new URL(import.meta.url).pathname));

const PY_FLOCK_MERGE_SCRIPT = [
  "import fcntl, json, os, sys, tempfile",
  "req = json.load(sys.stdin)",
  "target = os.path.abspath(req['target'])",
  "pkg = str(req['pkg']).strip()",
  "delta = req.get('delta') or {}",
  "directory = os.path.dirname(target) or '.'",
  "os.makedirs(directory, mode=0o700, exist_ok=True)",
  "lock_path = target + '.lock'",
  "fd = os.open(lock_path, os.O_CREAT | os.O_RDWR, 0o600)",
  "try:",
  "    os.chmod(lock_path, 0o600)",
  "except OSError:",
  "    pass",
  "try:",
  "    fcntl.flock(fd, fcntl.LOCK_EX)",
  "    try:",
  "        with open(target, 'r', encoding='utf-8') as f:",
  "            doc = json.load(f)",
  "        if not isinstance(doc, dict):",
  "            doc = {}",
  "    except Exception:",
  "        doc = {}",
  "    apps = doc.get('apps')",
  "    if not isinstance(apps, dict):",
  "        apps = {}",
  "    cur = dict(apps[pkg]) if isinstance(apps.get(pkg), dict) else {}",
  "    if delta.get('profile'):",
  "        cur['profile'] = delta['profile']",
  "    if delta.get('version_code'):",
  "        cur['version_code'] = delta['version_code']",
  "    if delta.get('hints'):",
  "        seen = []",
  "        for item in list(cur.get('hints') or []) + list(delta['hints']):",
  "            if isinstance(item, str) and item and item not in seen:",
  "                seen.append(item)",
  "        cur['hints'] = seen[-20:]",
  "    if delta.get('skip_texts'):",
  "        seen = []",
  "        for item in list(cur.get('skip_texts') or []) + list(delta['skip_texts']):",
  "            if isinstance(item, str) and item and item not in seen:",
  "                seen.append(item)",
  "        cur['skip_texts'] = seen[-20:]",
  "    if delta.get('deeplinks'):",
  "        seen_u = set()",
  "        merged_dl = []",
  "        for d in list(cur.get('deeplinks') or []) + list(delta['deeplinks']):",
  "            if isinstance(d, dict) and isinstance(d.get('uri'), str) and d['uri'] and d['uri'] not in seen_u:",
  "                seen_u.add(d['uri'])",
  "                merged_dl.append(d)",
  "        cur['deeplinks'] = merged_dl[:20]",
  "    if isinstance(delta.get('recipes'), dict) and delta['recipes']:",
  "        r = dict(cur.get('recipes') or {})",
  "        r.update(delta['recipes'])",
  "        cur['recipes'] = r",
  "    apps[pkg] = cur",
  "    out_doc = {'version': 1, 'apps': apps}",
  "    script_dir = req.get('script_dir')",
  "    if script_dir and os.path.isfile(os.path.join(script_dir, 'app_memory.py')):",
  "        sys.path.insert(0, script_dir)",
  "        try:",
  "            import app_memory",
  "            out_doc = app_memory._sanitize_memory_doc(out_doc)",
  "        except Exception:",
  "            pass",
  "    tmp_path = None",
  "    try:",
  "        with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', dir=directory, prefix='.app_memory.', suffix='.tmp', delete=False) as h:",
  "            tmp_path = h.name",
  "            os.chmod(tmp_path, 0o600)",
  "            json.dump(out_doc, h, ensure_ascii=False, indent=2)",
  "            h.flush()",
  "        os.chmod(tmp_path, 0o600)",
  "        os.replace(tmp_path, target)",
  "        tmp_path = None",
  "    finally:",
  "        if tmp_path:",
  "            try:",
  "                os.unlink(tmp_path)",
  "            except OSError:",
  "                pass",
  "    sys.stdout.write(json.dumps({'ok': True, 'target': target, 'entry': out_doc.get('apps', {}).get(pkg, cur)}, ensure_ascii=False))",
  "finally:",
  "    try:",
  "        fcntl.flock(fd, fcntl.LOCK_UN)",
  "    finally:",
  "        os.close(fd)",
].join("\n");

function isPidDead(pid) {
  if (!Number.isInteger(pid) || pid <= 0) return true;
  try {
    process.kill(pid, 0);
    return false;
  } catch (err) {
    return err && err.code === "ESRCH";
  }
}

async function withFallbackMjsLock(targetPath, fn) {
  const resolved = path.resolve(targetPath);
  const dir = path.dirname(resolved);
  fs.mkdirSync(dir, { recursive: true, mode: 0o700 });
  const lockPath = `${resolved}.mjs.lock`;
  const deadline = Date.now() + 3000;
  let lockFd = null;

  while (lockFd === null) {
    try {
      lockFd = fs.openSync(
        lockPath,
        fs.constants.O_CREAT | fs.constants.O_EXCL | fs.constants.O_RDWR,
        0o600,
      );
      fs.writeFileSync(lockFd, `${process.pid}\n${Date.now()}\n`, "utf8");
      break;
    } catch (err) {
      if (!err || err.code !== "EEXIST") {
        throw err;
      }
      try {
        const st = fs.statSync(lockPath);
        let stale = Date.now() - st.mtimeMs > 10000;
        if (!stale) {
          const content = fs.readFileSync(lockPath, "utf8").trim();
          const ownerPid = content ? Number(content.split("\n")[0]) : 0;
          if (!Number.isInteger(ownerPid) || ownerPid <= 0) {
            stale = Date.now() - st.mtimeMs > 250;
          } else if (ownerPid !== process.pid && isPidDead(ownerPid)) {
            stale = true;
          }
        }
        if (stale) {
          fs.unlinkSync(lockPath);
          continue;
        }
      } catch {
        // Lockfile may have just been released; retry.
      }
      if (Date.now() >= deadline) {
        throw new Error("app_memory_lock_timeout");
      }
      await new Promise((r) => setTimeout(r, 15));
    }
  }

  try {
    return await fn(resolved);
  } finally {
    try {
      fs.closeSync(lockFd);
    } catch {
      // Ignore.
    }
    try {
      fs.unlinkSync(lockPath);
    } catch {
      // Ignore.
    }
  }
}

function mergeMemoryWithPythonFlock(targetPath, pkg, cleanDelta) {
  return new Promise((resolve, reject) => {
    const child = spawn("python3", ["-c", PY_FLOCK_MERGE_SCRIPT], {
      stdio: ["pipe", "pipe", "pipe"],
      env: { ...process.env, PYTHONDONTWRITEBYTECODE: "1" },
    });
    let stdout = "";
    let stderr = "";
    child.stdout.on("data", (d) => {
      stdout += d.toString("utf8");
    });
    child.stderr.on("data", (d) => {
      stderr += d.toString("utf8");
    });
    child.on("error", (err) => reject(err));
    child.on("close", (code) => {
      if (code !== 0) {
        reject(new Error(`python3_flock_failed (${code}): ${stderr.slice(0, 200)}`));
        return;
      }
      try {
        resolve(JSON.parse(stdout));
      } catch (err) {
        reject(new Error(`python3_flock_invalid_json: ${err?.message || err}`));
      }
    });
    child.stdin.end(JSON.stringify({
      target: path.resolve(targetPath),
      pkg,
      delta: cleanDelta,
      script_dir: SCRIPT_DIR,
    }));
  });
}

function mergeAppEntry(existingRaw, delta) {
  const existing = sanitizeAppEntry(existingRaw);
  if (delta.profile) existing.profile = delta.profile;
  if (delta.version_code) existing.version_code = delta.version_code;
  if (delta.hints) {
    const merged = new Set([...(existing.hints || []), ...delta.hints]);
    existing.hints = [...merged].slice(-20);
  }
  if (delta.skip_texts) {
    const merged = new Set([...(existing.skip_texts || []), ...delta.skip_texts]);
    existing.skip_texts = [...merged].slice(-20);
  }
  if (delta.deeplinks) {
    existing.deeplinks = sanitizeDeeplinks([...(existing.deeplinks || []), ...delta.deeplinks]).slice(0, 20);
  }
  if (delta.recipes) {
    existing.recipes = { ...(existing.recipes || {}), ...delta.recipes };
  }
  return sanitizeAppEntry(existing);
}

async function mergeAndSaveAppMemory(targetPath, pkg, cleanDelta) {
  try {
    const result = await mergeMemoryWithPythonFlock(targetPath, pkg, cleanDelta);
    return {
      target: result.target || path.resolve(targetPath),
      entry: sanitizeAppEntry(result.entry || cleanDelta),
    };
  } catch (err) {
    if (!err || err.code !== "ENOENT") {
      throw err;
    }
    return withFallbackMjsLock(targetPath, (resolved) => {
      const mem = loadAppMemoryUnlocked();
      const mergedEntry = mergeAppEntry(mem.apps[pkg] || {}, cleanDelta);
      mem.apps[pkg] = mergedEntry;
      writeAppMemoryAtomic(resolved, mem);
      return { target: resolved, entry: mergedEntry };
    });
  }
}

function loadAppMemoryUnlocked() {
  for (const filePath of candidateAppMemoryPaths()) {
    try {
      const raw = fs.readFileSync(filePath, "utf8");
      const parsed = JSON.parse(raw);
      return sanitizeMemoryDoc(parsed);
    } catch {
      // Ignore missing/corrupt files.
    }
  }
  return { version: 1, apps: {} };
}

function loadAppMemory() {
  return loadAppMemoryUnlocked();
}

function writeAppMemoryAtomic(target, memory) {
  const dir = path.dirname(path.resolve(target));
  fs.mkdirSync(dir, { recursive: true, mode: 0o700 });
  const tmpName = `.app_memory.${process.pid}.${crypto.randomBytes(6).toString("hex")}.tmp`;
  const tmpPath = path.join(dir, tmpName);
  const sanitized = sanitizeMemoryDoc(memory);
  const payload = JSON.stringify(sanitized, null, 2);
  try {
    fs.writeFileSync(tmpPath, payload, { encoding: "utf8", mode: 0o600 });
    fs.chmodSync(tmpPath, 0o600);
    fs.renameSync(tmpPath, target);
  } catch (err) {
    try {
      fs.unlinkSync(tmpPath);
    } catch {
      // Ignore cleanup failure.
    }
    throw err;
  }
  return target;
}

async function saveAppMemory(memory) {
  const target = primaryAppMemoryPath();
  return withFallbackMjsLock(target, (resolved) => writeAppMemoryAtomic(resolved, memory));
}

function formatAppHints(pkg) {
  const cleanPkg = normalizePkg(pkg);
  if (!cleanPkg || isProtectedOrBlocked(cleanPkg)) {
    return null;
  }
  const memory = loadAppMemory();
  const entry = memory.apps[cleanPkg];
  if (!entry || typeof entry !== "object") {
    return null;
  }
  const parts = [];
  if (typeof entry.profile === "string" && entry.profile.trim()) {
    parts.push(`profile=${entry.profile.trim()}`);
  }
  if (Array.isArray(entry.hints) && entry.hints.length > 0) {
    const h = entry.hints.filter((x) => typeof x === "string" && x.trim()).slice(0, 4);
    if (h.length > 0) parts.push(`hints=${h.join(" | ")}`);
  }
  if (Array.isArray(entry.deeplinks) && entry.deeplinks.length > 0) {
    const dl = entry.deeplinks
      .filter((x) => x && typeof x.uri === "string" && x.uri.trim())
      .slice(0, 3)
      .map((x) => (x.label ? `${x.label}:${x.uri}` : x.uri));
    if (dl.length > 0) parts.push(`deeplinks=${dl.join(", ")}`);
  }
  if (Array.isArray(entry.skip_texts) && entry.skip_texts.length > 0) {
    const sk = entry.skip_texts.filter((x) => typeof x === "string" && x.trim()).slice(0, 5);
    if (sk.length > 0) parts.push(`skip=${sk.join("/")}`);
  }
  if (entry.recipes && typeof entry.recipes === "object") {
    const recipeNames = Object.keys(entry.recipes).slice(0, 4);
    if (recipeNames.length > 0) parts.push(`recipes=${recipeNames.join(",")}`);
  }
  if (parts.length === 0) {
    return null;
  }
  return `# app_hints (${cleanPkg}): ${parts.join("; ")}`;
}

// ---------------------------------------------------------------------------
// Query string & payload helpers
// ---------------------------------------------------------------------------

function buildQuery(params) {
  const sp = new URLSearchParams();
  for (const [key, value] of Object.entries(params)) {
    if (value === undefined || value === null || value === "") continue;
    if (typeof value === "boolean") {
      sp.set(key, value ? "1" : "0");
    } else {
      sp.set(key, String(value));
    }
  }
  const qs = sp.toString();
  return qs ? `?${qs}` : "";
}

function blockedErrorResponse(pkg) {
  return {
    content: [{
      type: "text",
      text: JSON.stringify({
        ok: false,
        error: "protected_package_blocked",
        package: pkg || undefined,
        hint: "Target package is in protected/host/self blocklist and cannot be observed, controlled, or stored.",
      }),
    }],
    isError: true,
  };
}

function extractImageAndCleanPayload(obj) {
  if (!obj || typeof obj !== "object") {
    return { clean: obj, imageBlock: null };
  }
  const clone = structuredClone(obj);
  let imageBlock = null;

  const obs = clone.observation;
  if (obs && typeof obs === "object" && obs.image && typeof obs.image === "object") {
    const img = obs.image;
    if (typeof img.base64 === "string" && img.base64.length > 0) {
      imageBlock = {
        type: "image",
        data: img.base64,
        mimeType: img.mime || img.mimeType || "image/jpeg",
      };
      delete img.base64;
    }
  }

  if (!imageBlock && typeof clone.preview_base64 === "string" && clone.preview_base64.length > 0) {
    imageBlock = {
      type: "image",
      data: clone.preview_base64,
      mimeType: clone.preview_mime || "image/jpeg",
    };
    delete clone.preview_base64;
  }

  return { clean: clone, imageBlock };
}

function findBlockedPackageInTree(treeRes, requestedPkg = "") {
  if (requestedPkg && isProtectedOrBlocked(requestedPkg)) {
    return normalizePkg(requestedPkg);
  }
  if (!treeRes || typeof treeRes !== "object") {
    return null;
  }
  if (treeRes.package && isProtectedOrBlocked(treeRes.package)) {
    return normalizePkg(treeRes.package);
  }
  if (Array.isArray(treeRes.packages)) {
    for (const pkg of treeRes.packages) {
      if (pkg && isProtectedOrBlocked(pkg)) {
        return normalizePkg(pkg);
      }
    }
  }
  if (Array.isArray(treeRes.windows)) {
    for (const win of treeRes.windows) {
      if (!win || typeof win !== "object") continue;
      const pkg = win.package || win.pkg;
      if (!pkg) continue;
      if (isProtectedPackage(pkg)) {
        return normalizePkg(pkg);
      }
      if (isHostPackage(pkg)) {
        if (win.included !== false || win.active === true || win.focused === true) {
          return normalizePkg(pkg);
        }
        continue;
      }
      // System overlays (e.g. status bar / HyperOS tablet dock owned by com.android.systemui)
      // appear in windows[] metadata with included: false; do not false-block normal apps or
      // launchers when WindowCollector has already excluded them from the tree.
      if (win.included !== false && isProtectedOrBlocked(pkg)) {
        return normalizePkg(pkg);
      }
    }
  }
  if (Array.isArray(treeRes.nodes)) {
    for (const node of treeRes.nodes) {
      const pkg = node && typeof node === "object" ? (node.pkg || node.package) : null;
      if (pkg && isProtectedOrBlocked(pkg)) {
        return normalizePkg(pkg);
      }
    }
  }
  if (treeRes.observation && typeof treeRes.observation === "object") {
    const obsBlocked = findBlockedPackageInTree(treeRes.observation, "");
    if (obsBlocked) return obsBlocked;
  }
  return null;
}

function formatObserveTreeText(treeRes, extraMeta = null, includeHints = true) {
  const lines = [];
  const meta = {};
  for (const k of ["ok", "mode", "rev", "package", "activity", "display", "screen", "count", "windowCount", "took_ms", "error", "hint"]) {
    if (treeRes[k] !== undefined) meta[k] = treeRes[k];
  }
  if (extraMeta) {
    Object.assign(meta, extraMeta);
  }
  lines.push(JSON.stringify(meta));

  if (typeof treeRes.compact_text === "string" && treeRes.compact_text.trim()) {
    lines.push(treeRes.compact_text.trimEnd());
  } else if (Array.isArray(treeRes.diff)) {
    for (const d of treeRes.diff) {
      lines.push(JSON.stringify(d));
    }
  } else if (Array.isArray(treeRes.nodes)) {
    for (const n of treeRes.nodes) {
      const ref = n.ref ? `${n.ref} ` : "";
      const txt = n.text || n.desc || n.agg || "";
      const c = n.norm_center || n.center;
      const coord = Array.isArray(c) ? ` (${c[0]},${c[1]})` : "";
      lines.push(`${ref}${n.class || "node"} "${txt}"${coord}`);
    }
  }

  if (includeHints && !findBlockedPackageInTree(treeRes)) {
    const hintsLine = formatAppHints(treeRes.package);
    if (hintsLine) {
      lines.push(hintsLine);
    }
  }
  return lines.join("\n");
}

function formatActionResponse(res, includeHints = true) {
  if (findBlockedPackageInTree(res)) {
    return blockedErrorResponse(findBlockedPackageInTree(res));
  }
  const { clean, imageBlock } = extractImageAndCleanPayload(res);
  const obs = clean && typeof clean === "object" ? clean.observation : null;
  let compactText = "";
  if (obs && typeof obs === "object" && typeof obs.compact_text === "string") {
    compactText = obs.compact_text;
    delete obs.compact_text;
  }

  const lines = [JSON.stringify(clean)];
  if (compactText.trim()) {
    lines.push(compactText.trimEnd());
  }

  const fgPkg = (obs && obs.package) || (clean && clean.package) || "";
  if (includeHints && fgPkg && !isProtectedOrBlocked(fgPkg) && clean?.ok !== false) {
    const hintsLine = formatAppHints(fgPkg);
    if (hintsLine) {
      lines.push(hintsLine);
    }
  }

  const content = [{ type: "text", text: lines.join("\n") }];
  if (imageBlock) {
    content.push(imageBlock);
  }
  return {
    content,
    isError: clean?.ok === false,
  };
}

// ---------------------------------------------------------------------------
// Tool implementations
// ---------------------------------------------------------------------------

async function handleObserve(args = {}) {
  const rawMode = typeof args.mode === "string" ? args.mode.trim().toLowerCase() : "tree";
  const mode = rawMode === "full" ? "tree" : (rawMode || "tree");
  const display = Number.isInteger(args.display) ? args.display : 0;
  const max = args.max !== undefined ? Number(args.max) : 768;
  const quality = args.quality !== undefined ? Number(args.quality) : 65;
  const includeHints = args.app_hints !== false;

  if (args.package && isProtectedOrBlocked(args.package)) {
    return blockedErrorResponse(args.package);
  }
  if (!["tree", "visual", "both", "crop"].includes(mode)) {
    return {
      content: [{
        type: "text",
        text: JSON.stringify({
          ok: false,
          error: "invalid_mode",
          mode: rawMode,
          supported: ["tree", "full", "visual", "both", "crop"],
        }),
      }],
      isError: true,
    };
  }
  if (mode === "crop" && !args.crop) {
    return {
      content: [{ type: "text", text: JSON.stringify({ ok: false, error: "missing_crop", hint: "mode='crop' requires crop='x1,y1,x2,y2'" }) }],
      isError: true,
    };
  }

  const treeQuery = buildQuery({
    display: display > 0 ? display : undefined,
    norm: args.norm !== undefined ? Boolean(args.norm) : true,
    actionable: args.actionable !== undefined ? Boolean(args.actionable) : undefined,
    brief: args.brief !== undefined ? Boolean(args.brief) : undefined,
    compact: args.compact !== undefined ? Boolean(args.compact) : true,
    package: args.package || undefined,
    diff_from: args.diff_from !== undefined ? args.diff_from : undefined,
  });

  const needTree = mode === "tree" || mode === "both";
  const needImage = mode === "visual" || mode === "both" || mode === "crop";

  let treeRes = null;
  if (needTree) {
    treeRes = await bridge.json(`/screen/tree${treeQuery}`, "GET");
    if (!treeRes.ok) {
      return {
        content: [{ type: "text", text: JSON.stringify(treeRes) }],
        isError: true,
      };
    }
    const blockedPkg = findBlockedPackageInTree(treeRes, args.package);
    if (blockedPkg) {
      return blockedErrorResponse(blockedPkg);
    }
  } else if (needImage) {
    // Even for mode="visual"/"crop", pre-check visible packages via lightweight tree when possible?
    // Wait: /screen/shot already enforces checkScreenshotSafety(display) server-side; also block args.package locally.
    if (args.package && isProtectedOrBlocked(args.package)) {
      return blockedErrorResponse(args.package);
    }
  }

  if (!needImage) {
    return {
      content: [{ type: "text", text: formatObserveTreeText(treeRes, null, includeHints) }],
      isError: false,
    };
  }

  const shotQuery = buildQuery({
    display: display > 0 ? display : undefined,
    format: "jpg",
    max: max > 0 ? max : 768,
    quality: quality > 0 ? quality : 65,
    grid: args.grid !== undefined ? Boolean(args.grid) : undefined,
    som: args.som !== undefined ? Boolean(args.som) : (mode === "both" && !args.grid ? true : undefined),
    crop: args.crop || undefined,
    norm_crop: args.crop && args.norm ? true : undefined,
  });

  const shotRes = await bridge.binaryOrJson(`/screen/shot${shotQuery}`);
  if (shotRes.kind !== "image") {
    return {
      content: [{ type: "text", text: JSON.stringify(shotRes.data) }],
      isError: true,
    };
  }

  const shotMeta = {
    image_width: shotRes.width,
    image_height: shotRes.height,
    dhash: shotRes.dhash,
    som: args.som !== undefined ? Boolean(args.som) : (mode === "both" && !args.grid),
    crop: args.crop || undefined,
  };

  let text;
  if (treeRes) {
    text = formatObserveTreeText(treeRes, shotMeta, includeHints);
  } else {
    const meta = {
      ok: true,
      mode,
      display,
      ...shotMeta,
    };
    const lines = [JSON.stringify(meta)];
    if (includeHints && args.package && !isProtectedOrBlocked(args.package)) {
      const hintsLine = formatAppHints(args.package);
      if (hintsLine) lines.push(hintsLine);
    }
    text = lines.join("\n");
  }

  return {
    content: [
      { type: "text", text },
      { type: "image", data: shotRes.base64, mimeType: shotRes.mimeType },
    ],
    isError: false,
  };
}

async function handleAct(args = {}) {
  const action = args.action;
  if (!action || typeof action !== "string") {
    return {
      content: [{ type: "text", text: JSON.stringify({ ok: false, error: "missing_action" }) }],
      isError: true,
    };
  }

  if (args.package && isProtectedOrBlocked(args.package)) {
    return blockedErrorResponse(args.package);
  }
  if (args.expected_package && isProtectedOrBlocked(args.expected_package)) {
    return blockedErrorResponse(args.expected_package);
  }
  if (action === "launch" && args.query && isProtectedOrBlocked(args.query)) {
    return blockedErrorResponse(args.query);
  }

  const display = Number.isInteger(args.display) ? args.display : 0;
  const rawObserve = typeof args.observe === "string" ? args.observe.trim().toLowerCase() : args.observe;
  const observe = rawObserve === "tree" ? "full" : (args.observe !== undefined ? args.observe : "auto");
  const basePayload = {
    display,
    observe,
  };
  for (const key of [
    "ref", "sig", "rev", "anchor", "x", "y", "x1", "y1", "x2", "y2", "cx", "cy",
    "text", "desc", "key", "uri", "alias", "query", "id", "file_path",
    "package", "expected_package", "direction", "distance",
    "submit", "norm", "scale", "curve", "duration",
    "hold_start", "dwell_end", "gone", "stable", "any", "timeout_ms",
    "policy", "dry_run", "confirm_token", "lease_token",
    "ime_lease", "restore_clipboard",
    "force_relaunch", "multiple_task", "allow_main_conflict",
  ]) {
    if (args[key] !== undefined) {
      basePayload[key] = args[key];
    }
  }

  let endpoint;
  switch (action) {
    case "tap":
      endpoint = "/screen/tap";
      break;
    case "longpress":
      endpoint = "/screen/longpress";
      break;
    case "input":
      endpoint = args.blind ? "/screen/blind_input" : "/screen/input";
      break;
    case "blind_input":
      endpoint = "/screen/blind_input";
      break;
    case "swipe":
      endpoint = "/screen/swipe";
      break;
    case "scroll":
      endpoint = "/screen/scroll";
      break;
    case "pinch":
      endpoint = "/screen/pinch";
      break;
    case "drag":
      endpoint = "/screen/drag";
      break;
    case "key":
      endpoint = "/screen/key";
      break;
    case "open":
      endpoint = "/intent/start";
      break;
    case "launch":
      endpoint = "/app/launch";
      if (basePayload.query && !basePayload.name) {
        basePayload.name = basePayload.query;
      }
      break;
    case "shortcut":
      endpoint = "/app/shortcut";
      break;
    case "share":
      endpoint = "/intent/share";
      break;
    case "wait":
      endpoint = "/screen/wait";
      break;
    default:
      return {
        content: [{ type: "text", text: JSON.stringify({ ok: false, error: "unknown_action", action }) }],
        isError: true,
      };
  }

  const timeoutMs = action === "wait"
    ? Math.max(DEFAULT_TIMEOUT_MS, (Number(args.timeout_ms) || 10000) + 5000)
    : DEFAULT_TIMEOUT_MS;
  const res = await bridge.json(endpoint, "POST", basePayload, timeoutMs);
  return formatActionResponse(res, true);
}

async function handleBatch(args = {}) {
  if (!Array.isArray(args.steps) || args.steps.length === 0) {
    return {
      content: [{ type: "text", text: JSON.stringify({ ok: false, error: "missing_steps" }) }],
      isError: true,
    };
  }

  const normalizedSteps = [];
  for (const rawStep of args.steps) {
    if (rawStep && typeof rawStep === "object" && !Array.isArray(rawStep)) {
      if (rawStep.package && isProtectedOrBlocked(rawStep.package)) {
        return blockedErrorResponse(rawStep.package);
      }
      if (rawStep.expected_package && isProtectedOrBlocked(rawStep.expected_package)) {
        return blockedErrorResponse(rawStep.expected_package);
      }
      const step = { ...rawStep };
      if ((!step.op || typeof step.op !== "string" || !step.op.trim())
        && typeof step.action === "string" && step.action.trim()) {
        step.op = step.action.trim();
      }
      normalizedSteps.push(step);
    } else {
      normalizedSteps.push(rawStep);
    }
  }

  const rawObserve = typeof args.observe === "string" ? args.observe.trim().toLowerCase() : args.observe;
  const observe = rawObserve === "tree" ? "full" : (args.observe !== undefined ? args.observe : "auto");
  const payload = {
    steps: normalizedSteps,
    display: Number.isInteger(args.display) ? args.display : 0,
    observe,
    stop_on_error: args.stop_on_error !== undefined ? Boolean(args.stop_on_error) : true,
  };
  if (args.policy !== undefined) {
    payload.policy = args.policy;
  }
  if (args.norm !== undefined) {
    payload.norm = Boolean(args.norm);
  }
  if (args.dry_run !== undefined) {
    payload.dry_run = Boolean(args.dry_run);
  }
  if (args.confirm_token !== undefined) {
    payload.confirm_token = args.confirm_token;
  }
  if (args.lease_token !== undefined) {
    payload.lease_token = args.lease_token;
  }

  const res = await bridge.json("/screen/batch", "POST", payload, Math.max(DEFAULT_TIMEOUT_MS, 45000));
  return formatActionResponse(res, true);
}

function redactTokenText(text, token) {
  let out = typeof text === "string" ? text : "";
  if (token && token.length >= 6) {
    out = out.split(token).join("***");
  }
  return out;
}

function parseLastJsonObject(raw) {
  if (typeof raw !== "string") return null;
  const trimmed = raw.trim();
  if (!trimmed) return null;
  try {
    const parsed = JSON.parse(trimmed);
    if (parsed && typeof parsed === "object" && !Array.isArray(parsed)) {
      return parsed;
    }
  } catch {
    // Fall back to line-by-line scan below.
  }
  const lines = trimmed.split(/\r?\n/);
  for (let i = lines.length - 1; i >= 0; i--) {
    const line = lines[i].trim();
    if (!line.startsWith("{")) continue;
    try {
      const parsed = JSON.parse(line);
      if (parsed && typeof parsed === "object" && !Array.isArray(parsed)) {
        return parsed;
      }
    } catch {
      // Keep scanning earlier lines.
    }
  }
  return null;
}

function runVscreenCreateCli(args = {}) {
  const cliPath = process.env.DROIDHAND_CLI || path.join(SCRIPT_DIR, "droidhand.py");
  if (!fs.existsSync(cliPath)) {
    return Promise.resolve({
      ok: false,
      error: "cli_not_found",
      path: cliPath,
      hint: "droidhand.py CLI script not found next to droidhand-mcp.mjs.",
    });
  }

  const cliArgs = [cliPath, "--json", "vscreen", "create"];
  if (args.preset !== undefined && args.preset !== null && args.preset !== "") {
    const preset = String(args.preset).trim().toLowerCase();
    if (preset !== "fast" && preset !== "default") {
      return Promise.resolve({
        ok: false,
        error: "invalid_preset",
        preset: args.preset,
        hint: "preset must be 'fast' or 'default'.",
      });
    }
    cliArgs.push("--preset", preset);
  }
  if (args.independent_power === true) {
    cliArgs.push("--independent-power");
  }
  for (const [key, flag, minVal] of [
    ["width", "--width", 1],
    ["height", "--height", 1],
    ["dpi", "--dpi", 1],
    ["max_slots", "--max-slots", 1],
    ["idle_exit", "--idle-exit", 0],
  ]) {
    if (args[key] !== undefined && args[key] !== null) {
      if (!Number.isInteger(args[key]) || args[key] < minVal) {
        return Promise.resolve({
          ok: false,
          error: "invalid_parameter",
          parameter: key,
        });
      }
      cliArgs.push(flag, String(args[key]));
    }
  }
  if (args.force === true) {
    cliArgs.push("--force");
  }

  bridge.refreshCredentialsIfNeeded();
  const childEnv = {
    ...process.env,
    PYTHONDONTWRITEBYTECODE: "1",
    DROIDHAND_URL: bridge.endpoint.baseUrl,
  };
  if (bridge.token) {
    childEnv.DROIDHAND_TOKEN = bridge.token;
  }

  const requestedTimeout = Number(args.timeout_ms);
  const timeoutMs = Number.isFinite(requestedTimeout) && requestedTimeout > 0
    ? Math.max(5000, Math.min(requestedTimeout, 120000))
    : 95000;

  return new Promise((resolve) => {
    let settled = false;
    let stdout = "";
    let stderr = "";
    let child;
    const finish = (payload) => {
      if (settled) return;
      settled = true;
      resolve(payload);
    };

    try {
      child = spawn("python3", cliArgs, {
        stdio: ["ignore", "pipe", "pipe"],
        env: childEnv,
      });
    } catch (err) {
      finish({
        ok: false,
        error: "python3_spawn_failed",
        detail: redactTokenText(String(err?.message || err), bridge.token),
      });
      return;
    }

    const timer = setTimeout(() => {
      try {
        child.kill("SIGTERM");
      } catch {
        // Ignore.
      }
      setTimeout(() => {
        try {
          child.kill("SIGKILL");
        } catch {
          // Ignore.
        }
      }, 1000).unref?.();
      finish({
        ok: false,
        error: "vscreen_create_timeout",
        timeout_ms: timeoutMs,
      });
    }, timeoutMs);
    timer.unref?.();

    child.stdout.on("data", (chunk) => {
      stdout += chunk.toString("utf8");
    });
    child.stderr.on("data", (chunk) => {
      stderr += chunk.toString("utf8");
    });
    child.on("error", (err) => {
      clearTimeout(timer);
      finish({
        ok: false,
        error: "python3_spawn_failed",
        detail: redactTokenText(String(err?.message || err), bridge.token),
      });
    });
    child.on("close", (code) => {
      clearTimeout(timer);
      const parsed = parseLastJsonObject(stdout);
      if (parsed) {
        delete parsed.token;
        if (code !== 0 && parsed.ok === undefined) {
          parsed.ok = false;
        }
        finish(parsed);
        return;
      }
      const rawDetail = (stderr || stdout).trim().slice(0, 500);
      finish({
        ok: false,
        error: "vscreen_create_failed",
        exit_code: code,
        detail: redactTokenText(rawDetail, bridge.token),
      });
    });
  });
}

async function handleManage(args = {}) {
  const op = args.op;
  if (!op || typeof op !== "string") {
    return {
      content: [{ type: "text", text: JSON.stringify({ ok: false, error: "missing_op" }) }],
      isError: true,
    };
  }

  let res;
  switch (op) {
    case "health":
      res = await bridge.json("/health", "GET");
      break;
    case "apps": {
      const qs = buildQuery({ q: args.query || undefined, launchable: 1 });
      res = await bridge.json(`/apps${qs}`, "GET");
      break;
    }
    case "vscreen_create": {
      if (args.force === true) {
        const ks = await bridge.json("/kill_switch", "GET");
        if (!ks.ok) {
          res = ks;
        } else if (ks.active === true) {
          res = { ok: false, error: "kill_switch_active" };
        } else {
          res = await runVscreenCreateCli(args);
        }
      } else {
        const payload = {};
        if (args.display !== undefined) payload.display = args.display;
        if (args.preset !== undefined) payload.preset = args.preset;
        if (args.independent_power !== undefined) payload.independent_power = args.independent_power;
        if (args.lease_token !== undefined) payload.lease_token = args.lease_token;
        const pre = await bridge.json("/vscreen/create", "POST", payload);
        if (pre.ok) {
          res = pre;
        } else if (pre.error === "privileged_create_required") {
          res = await runVscreenCreateCli(args);
        } else {
          res = pre;
        }
      }
      break;
    }
    case "vscreen_status": {
      const qs = args.display !== undefined && args.display > 0
        ? buildQuery({ display: args.display })
        : "";
      res = await bridge.json(`/vscreen/status${qs}`, "GET");
      break;
    }
    case "vscreen_destroy": {
      if (args.display !== undefined && args.display > 0) {
        res = await bridge.json("/vscreen/slot/destroy", "POST", { display: args.display });
        if (!res.ok && res.http === 404) {
          res = await bridge.json("/vscreen/destroy", "POST", {});
        }
      } else {
        res = await bridge.json("/vscreen/destroy", "POST", {});
      }
      break;
    }
    case "vscreen_clear": {
      const payload = {};
      if (args.display !== undefined && args.display > 0) {
        payload.display = args.display;
      }
      if (args.force_home !== undefined) {
        payload.force_home = Boolean(args.force_home);
      }
      if (args.lease_token !== undefined) {
        payload.lease_token = args.lease_token;
      }
      res = await bridge.json("/vscreen/clear", "POST", payload);
      break;
    }
    case "vscreen_slots":
      res = await bridge.json("/vscreen/slots", "GET");
      break;
    case "policy":
      res = await bridge.json("/policy", "GET");
      break;
    case "lease_status":
      res = await bridge.json("/lease/status", "GET");
      break;
    case "lease_acquire": {
      const payload = {};
      if (args.purpose !== undefined) {
        payload.purpose = args.purpose;
      } else if (args.text !== undefined) {
        payload.purpose = args.text;
      }
      res = await bridge.json("/lease/acquire", "POST", payload);
      break;
    }
    case "lease_release": {
      const payload = {};
      if (args.lease_token !== undefined) {
        payload.lease_token = args.lease_token;
      }
      res = await bridge.json("/lease/release", "POST", payload);
      break;
    }
    case "notifications": {
      if (args.package && isProtectedOrBlocked(args.package)) {
        return blockedErrorResponse(args.package);
      }
      const qs = buildQuery({ package: args.package || undefined });
      res = await bridge.json(`/notifications${qs}`, "GET");
      break;
    }
    case "notifications_wait": {
      if (args.package && isProtectedOrBlocked(args.package)) {
        return blockedErrorResponse(args.package);
      }
      const qs = buildQuery({
        package: args.package || undefined,
        timeout_ms: args.timeout_ms !== undefined ? args.timeout_ms : undefined,
      });
      const waitTimeout = Math.max(DEFAULT_TIMEOUT_MS, (Number(args.timeout_ms) || 10000) + 5000);
      res = await bridge.json(`/notifications/wait${qs}`, "GET", undefined, waitTimeout);
      break;
    }
    case "notifications_reply": {
      if (args.package && isProtectedOrBlocked(args.package)) {
        return blockedErrorResponse(args.package);
      }
      const payload = {};
      if (args.key !== undefined) payload.key = args.key;
      if (args.text !== undefined) payload.text = args.text;
      if (args.package !== undefined) payload.package = args.package;
      if (args.lease_token !== undefined) payload.lease_token = args.lease_token;
      res = await bridge.json("/notifications/reply", "POST", payload);
      break;
    }
    case "kill_switch": {
      if (typeof args.active === "boolean") {
        res = await bridge.json("/kill_switch", "POST", { active: args.active });
      } else {
        res = await bridge.json("/kill_switch", "GET");
      }
      break;
    }
    case "memory_get": {
      const pkg = normalizePkg(args.package);
      if (pkg && isProtectedOrBlocked(pkg)) {
        return blockedErrorResponse(pkg);
      }
      const mem = loadAppMemory();
      if (pkg) {
        const entry = mem.apps[pkg] || null;
        res = {
          ok: true,
          package: pkg,
          found: Boolean(entry),
          entry,
          app_hints: formatAppHints(pkg),
        };
      } else {
        const safeApps = {};
        for (const [k, v] of Object.entries(mem.apps)) {
          if (!isProtectedOrBlocked(k)) {
            safeApps[k] = v;
          }
        }
        res = {
          ok: true,
          count: Object.keys(safeApps).length,
          packages: Object.keys(safeApps),
          apps: safeApps,
        };
      }
      break;
    }
    case "memory_record": {
      const pkg = normalizePkg(args.package);
      if (!pkg) {
        res = { ok: false, error: "missing_package" };
        break;
      }
      if (isProtectedOrBlocked(pkg)) {
        return blockedErrorResponse(pkg);
      }

      const delta = {};
      let rejectedReason = null;

      if (args.preset && typeof args.preset === "string") {
        const prof = args.preset.trim();
        if (containsSensitiveText(prof) || isBlockedUri(prof)) {
          rejectedReason = "sensitive_content_rejected";
        } else if (prof) {
          delta.profile = prof.slice(0, 64);
        }
      }

      if (typeof args.text === "string" && args.text.trim()) {
        const rawText = args.text.trim();
        let parsedObj = null;
        if (rawText.startsWith("{")) {
          try {
            const candidate = JSON.parse(rawText);
            if (candidate && typeof candidate === "object" && !Array.isArray(candidate)) {
              parsedObj = candidate;
            }
          } catch {
            // Treat as plain hint string.
          }
        }
        if (parsedObj) {
          const candidateEntry = sanitizeAppEntry(parsedObj);
          if (Object.keys(candidateEntry).length === 0) {
            rejectedReason = "sensitive_or_empty_memory";
          } else {
            Object.assign(delta, candidateEntry);
          }
        } else {
          if (containsSensitiveText(rawText) || isBlockedUri(rawText)) {
            rejectedReason = "sensitive_content_rejected";
          } else if (rawText.length <= 160) {
            delta.hints = [rawText];
          } else {
            rejectedReason = "empty_or_rejected_memory";
          }
        }
      }

      const cleanDelta = sanitizeAppEntry(delta);
      if (rejectedReason && Object.keys(cleanDelta).length === 0) {
        res = {
          ok: false,
          error: rejectedReason,
          package: pkg,
          hint: "Secrets, OTPs, typed text, and blocked URIs (file:/intent:/android-app:/content://com.local.droidhand*) cannot be stored in app_memory.json.",
        };
        break;
      }
      if (Object.keys(cleanDelta).length === 0) {
        res = {
          ok: false,
          error: rejectedReason || "empty_or_rejected_memory",
          package: pkg,
        };
        break;
      }

      const target = primaryAppMemoryPath();
      const saved = await mergeAndSaveAppMemory(target, pkg, cleanDelta);
      res = {
        ok: true,
        package: pkg,
        path: saved.target,
        entry: saved.entry,
        app_hints: formatAppHints(pkg),
        ...(rejectedReason ? { warning: rejectedReason } : {}),
      };
      break;
    }
    default:
      res = { ok: false, error: "unknown_op", op };
      break;
  }

  return {
    content: [{ type: "text", text: JSON.stringify(res) }],
    isError: res?.ok === false,
  };
}

// ---------------------------------------------------------------------------
// Exact 4 MCP tool definitions (SPEC.md §3.4)
// ---------------------------------------------------------------------------

const TOOLS = [
  {
    name: "dh_observe",
    description: "Observe device screen (compact UI tree, visual screenshot with SoM/grid/crop, or both) with lazy # app_hints injection.",
    inputSchema: {
      type: "object",
      properties: {
        display: { type: "integer", description: "Target display ID (0=main display)." },
        mode: { type: "string", enum: ["tree", "full", "visual", "both", "crop"], description: "Observation mode (default: tree; 'full' is accepted as an alias for 'tree')." },
        norm: { type: "boolean", description: "Normalize coordinates to 0-1000 (default: true)." },
        actionable: { type: "boolean", description: "Only include actionable UI nodes." },
        brief: { type: "boolean", description: "Emit brief tree representation." },
        compact: { type: "boolean", description: "Emit @eN compact semantic tree (default: true)." },
        crop: { type: "string", description: "Crop region x1,y1,x2,y2 for mode='crop' or visual." },
        max: { type: "integer", description: "Max longest edge pixels for image (default: 768)." },
        quality: { type: "integer", description: "JPEG quality 30-100 (default: 65)." },
        grid: { type: "boolean", description: "Overlay 0-1000 coordinate grid." },
        som: { type: "boolean", description: "Overlay [N] Set-of-Mark boxes matching @eN handles." },
        package: { type: "string", description: "Filter tree to package name." },
        diff_from: { type: "integer", description: "Prior rev number for incremental diff." },
        app_hints: { type: "boolean", description: "Inject # app_hints from local app_memory.json (default: true)." },
      },
      additionalProperties: false,
    },
  },
  {
    name: "dh_act",
    description: "Execute a single UI or system action (tap, longpress, input, blind_input, swipe, scroll, pinch, drag, key, open, launch, shortcut, share, wait) with closed-loop observation.",
    inputSchema: {
      type: "object",
      properties: {
        action: {
          type: "string",
          enum: ["tap", "longpress", "input", "blind_input", "swipe", "scroll", "pinch", "drag", "key", "open", "launch", "shortcut", "share", "wait"],
          description: "Action type to perform.",
        },
        display: { type: "integer" },
        ref: { type: "string", description: "Compact element handle e.g. @e5." },
        sig: { type: "string", description: "8-hex anti-misclick signature for ref." },
        rev: { type: "integer", description: "Snapshot revision for ref." },
        anchor: {
          type: "string",
          enum: ["center", "left", "right", "top", "bottom", "a11y"],
          description: "Click anchor inside @eN ref bounds for tap/longpress (default: center; use 'left' or 'a11y' for wide full-row web buttons).",
        },
        x: { type: "integer" },
        y: { type: "integer" },
        x1: { type: "integer" },
        y1: { type: "integer" },
        x2: { type: "integer" },
        y2: { type: "integer" },
        cx: { type: "integer" },
        cy: { type: "integer" },
        text: { type: "string" },
        desc: { type: "string" },
        key: { type: "string" },
        uri: { type: "string" },
        alias: { type: "string" },
        query: { type: "string" },
        id: { type: "string" },
        file_path: { type: "string" },
        package: { type: "string" },
        expected_package: { type: "string", description: "Abort with 409 foreground_package_changed if current foreground package differs before acting." },
        direction: { type: "string", enum: ["down", "up", "left", "right"], description: "Content scroll direction for action='scroll' (default: down = reveal content below)." },
        distance: { type: "number", description: "Scroll distance ratio 0.15-0.90 within container for action='scroll' (default: 0.65)." },
        submit: { type: "boolean" },
        blind: { type: "boolean" },
        norm: { type: "boolean" },
        scale: { type: "number" },
        curve: { type: "number" },
        duration: { type: "integer" },
        hold_start: { type: "integer" },
        dwell_end: { type: "integer" },
        gone: { type: "boolean" },
        stable: { type: "boolean" },
        any: { type: "string" },
        timeout_ms: { type: "integer" },
        observe: { type: "string", enum: ["auto", "diff", "full", "tree", "visual", "none"], description: "Post-action observation mode (default: auto; 'tree' is accepted as an alias for 'full')." },
        policy: { type: "string", enum: ["normal", "safe"] },
        dry_run: { type: "boolean" },
        confirm_token: { type: "string" },
        lease_token: { type: "string", description: "Control lease token from dh_manage(op='lease_acquire')." },
        ime_lease: { type: "boolean", description: "Allow switching to DroidHand IME for text input (default: true on display 0, false on display > 0)." },
        restore_clipboard: { type: "boolean", description: "Restore user clipboard after paste fallback (default: true)." },
        force_relaunch: { type: "boolean", description: "Request force-stopping and relaunching an app on virtual display if active on main display (requires user auto-relaunch setting)." },
        multiple_task: { type: "boolean", description: "Request FLAG_ACTIVITY_MULTIPLE_TASK when launching onto a virtual display." },
        allow_main_conflict: { type: "boolean", description: "Skip main-display active-app conflict guard (use with care)." },
      },
      required: ["action"],
      additionalProperties: false,
    },
  },
  {
    name: "dh_batch",
    description: "Execute a declarative multi-step local macro via POST /screen/batch. Each step uses 'op' (alias 'action' also accepted).",
    inputSchema: {
      type: "object",
      properties: {
        steps: {
          type: "array",
          items: {
            type: "object",
            properties: {
              op: {
                type: "string",
                enum: [
                  "tap", "longpress", "input", "blind_input", "swipe", "scroll", "pinch", "drag",
                  "key", "wait_for", "wait_gone", "scroll_to", "dismiss_if", "assert",
                ],
                description: "Step operation name (required; 'action' is accepted as an alias).",
              },
              action: { type: "string", description: "Alias for 'op'." },
              display: { type: "integer" },
              ref: { type: "string", description: "Compact element handle e.g. @e5." },
              sig: { type: "string" },
              rev: { type: "integer" },
              anchor: {
                type: "string",
                enum: ["center", "left", "right", "top", "bottom", "a11y"],
                description: "Click anchor within @eN ref bounds (use 'left' or 'a11y' for wide web rows).",
              },
              x: { type: "integer" },
              y: { type: "integer" },
              x1: { type: "integer" },
              y1: { type: "integer" },
              x2: { type: "integer" },
              y2: { type: "integer" },
              cx: { type: "integer" },
              cy: { type: "integer" },
              text: { type: "string" },
              desc: { type: "string" },
              key: { type: "string" },
              exact: { type: "boolean" },
              index: { type: "integer" },
              clear: { type: "boolean" },
              submit: { type: "boolean" },
              norm: { type: "boolean" },
              scale: { type: "number" },
              curve: { type: "number" },
              duration: { type: "integer" },
              hold_start: { type: "integer" },
              dwell_end: { type: "integer" },
              direction: { type: "string", enum: ["up", "down", "left", "right"] },
              distance: { type: "number", description: "Scroll distance ratio 0.15-0.90 for op='scroll' or 'scroll_to'." },
              max_scrolls: { type: "integer", description: "Max scroll iterations for op='scroll_to' (alias: max_swipes)." },
              max_swipes: { type: "integer" },
              gone: { type: "boolean" },
              stable: { type: "boolean" },
              any: { type: "string" },
              package: { type: "string" },
              expected_package: { type: "string", description: "Expected foreground package guard for this step." },
              timeout_ms: { type: "integer" },
              wait_ms: { type: "integer" },
              policy: { type: "string", enum: ["normal", "safe"] },
              dry_run: { type: "boolean" },
              confirm_token: { type: "string" },
            },
            additionalProperties: true,
          },
          description: "Ordered list of batch macro steps (each step uses 'op', e.g. {op:'tap', ref:'@e3'}).",
        },
        display: { type: "integer" },
        norm: { type: "boolean" },
        observe: { type: "string", enum: ["auto", "diff", "full", "tree", "visual", "none"] },
        policy: { type: "string", enum: ["normal", "safe"] },
        dry_run: { type: "boolean" },
        confirm_token: { type: "string" },
        lease_token: { type: "string", description: "Control lease token from dh_manage(op='lease_acquire')." },
        stop_on_error: { type: "boolean" },
      },
      required: ["steps"],
      additionalProperties: false,
    },
  },
  {
    name: "dh_manage",
    description: "Manage DroidHand bridge health, apps, virtual screens/slots, notifications, kill switch, and local privacy-preserving app memory.",
    inputSchema: {
      type: "object",
      properties: {
        op: {
          type: "string",
          enum: [
            "health",
            "apps",
            "vscreen_create",
            "vscreen_status",
            "vscreen_clear",
            "vscreen_destroy",
            "vscreen_slots",
            "policy",
            "lease_status",
            "lease_acquire",
            "lease_release",
            "notifications",
            "notifications_wait",
            "notifications_reply",
            "kill_switch",
            "memory_get",
            "memory_record",
          ],
          description: "Management operation. Note: kill_switch can only be queried or activated (active=true) remotely; unlocking requires manual action on device.",
        },
        display: { type: "integer" },
        query: { type: "string" },
        preset: { type: "string" },
        independent_power: { type: "boolean" },
        width: { type: "integer", description: "Virtual display width in pixels (320-2560)." },
        height: { type: "integer", description: "Virtual display height in pixels (320-2560)." },
        dpi: { type: "integer", description: "Virtual display density DPI (120-640)." },
        max_slots: { type: "integer", description: "Maximum virtual display slots (1-3)." },
        idle_exit: { type: "integer", description: "Auto-destroy idle timeout in seconds (0=disable)." },
        force: { type: "boolean", description: "Force recreate virtual display if one already exists." },
        force_home: { type: "boolean", description: "For vscreen_clear: force sending KEYCODE_HOME even if virtual display degraded without OWN_FOCUS." },
        purpose: { type: "string", description: "For lease_acquire: short description of task purpose." },
        lease_token: { type: "string", description: "Control lease token for lease_release or vscreen_clear." },
        package: { type: "string" },
        key: { type: "string" },
        text: { type: "string" },
        active: { type: "boolean" },
        timeout_ms: { type: "integer" },
      },
      required: ["op"],
      additionalProperties: false,
    },
  },
];

// ---------------------------------------------------------------------------
// Stdio MCP JSON-RPC 2.0 loop
// ---------------------------------------------------------------------------

function writeRpc(payload) {
  process.stdout.write(`${JSON.stringify(payload)}\n`);
}

function sendResult(id, result) {
  writeRpc({ jsonrpc: "2.0", id, result });
}

function sendError(id, code, message, data = undefined) {
  const error = { code, message };
  if (data !== undefined) {
    error.data = data;
  }
  writeRpc({ jsonrpc: "2.0", id, error });
}

async function handleRpcMessage(msg) {
  if (!msg || typeof msg !== "object" || Array.isArray(msg) || msg.jsonrpc !== "2.0" || typeof msg.method !== "string") {
    const id = msg && typeof msg === "object" && "id" in msg ? msg.id : null;
    sendError(id, -32600, "Invalid Request");
    return;
  }

  const hasId = Object.prototype.hasOwnProperty.call(msg, "id") && msg.id !== undefined && msg.id !== null;
  const { id, method, params } = msg;

  switch (method) {
    case "initialize": {
      if (!hasId) return;
      sendResult(id, {
        protocolVersion: MCP_PROTOCOL_VERSION,
        capabilities: {
          tools: {},
        },
        serverInfo: {
          name: SERVER_NAME,
          version: SERVER_VERSION,
        },
      });
      return;
    }
    case "notifications/initialized":
    case "notifications/cancelled": {
      if (hasId) {
        sendResult(id, {});
      }
      return;
    }
    case "ping": {
      if (hasId) {
        sendResult(id, {});
      }
      return;
    }
    case "tools/list": {
      if (!hasId) return;
      sendResult(id, { tools: TOOLS });
      return;
    }
    case "tools/call": {
      if (!hasId) return;
      if (!params || typeof params !== "object" || Array.isArray(params) || typeof params.name !== "string") {
        sendError(id, -32602, "Invalid params: tools/call requires { name, arguments? }");
        return;
      }
      const toolName = params.name;
      const args = params.arguments && typeof params.arguments === "object" && !Array.isArray(params.arguments)
        ? params.arguments
        : {};
      let result;
      try {
        switch (toolName) {
          case "dh_observe":
            result = await handleObserve(args);
            break;
          case "dh_act":
            result = await handleAct(args);
            break;
          case "dh_batch":
            result = await handleBatch(args);
            break;
          case "dh_manage":
            result = await handleManage(args);
            break;
          default:
            result = {
              content: [{ type: "text", text: JSON.stringify({ ok: false, error: "unknown_tool", tool: toolName }) }],
              isError: true,
            };
            break;
        }
      } catch (err) {
        result = {
          content: [{ type: "text", text: JSON.stringify({ ok: false, error: "tool_execution_error", detail: String(err?.message || err) }) }],
          isError: true,
        };
      }
      sendResult(id, result);
      return;
    }
    default: {
      if (hasId) {
        sendError(id, -32601, `Method not found: ${method}`);
      }
    }
  }
}

function isQueuedActionMessage(msg) {
  if (!msg || typeof msg !== "object" || msg.method !== "tools/call") {
    return false;
  }
  const params = msg.params;
  if (!params || typeof params !== "object") {
    return false;
  }
  const toolName = params.name;
  const args = params.arguments && typeof params.arguments === "object" ? params.arguments : {};
  if (toolName === "dh_observe" || toolName === "dh_act" || toolName === "dh_batch") {
    return true;
  }
  if (toolName === "dh_manage") {
    return (
      args.op === "vscreen_create"
      || args.op === "vscreen_clear"
      || args.op === "vscreen_destroy"
      || args.op === "notifications_reply"
      || args.op === "memory_record"
    );
  }
  return false;
}

function main() {
  const rl = readline.createInterface({
    input: process.stdin,
    crlfDelay: Infinity,
  });

  let actionQueue = Promise.resolve();
  const inFlight = new Set();
  let stdinClosed = false;

  const maybeExit = () => {
    if (stdinClosed && inFlight.size === 0) {
      httpAgent.destroy();
      process.exit(0);
    }
  };

  const dispatchItem = (msg) => {
    const runTask = async () => {
      await handleRpcMessage(msg);
    };

    let taskPromise;
    if (isQueuedActionMessage(msg)) {
      taskPromise = actionQueue.then(runTask);
      actionQueue = taskPromise.catch(() => {});
    } else {
      taskPromise = runTask();
    }

    const tracked = taskPromise
      .catch((err) => {
        process.stderr.write(`droidhand-mcp error: ${String(err?.stack || err)}\n`);
      })
      .finally(() => {
        inFlight.delete(tracked);
        maybeExit();
      });
    inFlight.add(tracked);
  };

  rl.on("line", (line) => {
    const trimmed = line.trim();
    if (!trimmed) return;
    let msg;
    try {
      msg = JSON.parse(trimmed);
    } catch {
      sendError(null, -32700, "Parse error");
      return;
    }
    if (Array.isArray(msg)) {
      for (const item of msg) {
        dispatchItem(item);
      }
    } else {
      dispatchItem(msg);
    }
  });

  rl.on("close", () => {
    stdinClosed = true;
    maybeExit();
  });
}

main();
