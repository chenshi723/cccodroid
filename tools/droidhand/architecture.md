# DroidHand 实现与本机协议

```text
同一设备的 Python CLI ── 回环 HTTP ── DroidHand 前台服务 / HttpServer
      │                                     │   ├─ 无障碍服务（主屏、节点动作、截图）
      │                                     │   └─ VscreenManager（注册和副屏代理）
      └─ 经设备所有者授权的 cccodroid priv ── VsCore（shell UID 的独立回环服务）
                                                └─ VirtualDisplay + ImageReader + 定向输入
```

## 文件地图

| 源码 | 职责 |
| --- | --- |
| [`droidhand.py`](droidhand.py) | CLI 参数、JSON/图片客户端、查找与等待、坐标换算和有限回退；虚拟屏创建、注册、诊断和清理。 |
| [`MainActivity.java`](app/src/main/java/com/local/droidhand/MainActivity.java)、[`HttpBridgeService.java`](app/src/main/java/com/local/droidhand/HttpBridgeService.java)、[`BridgeToken.java`](app/src/main/java/com/local/droidhand/BridgeToken.java) | 本机服务开关、通知、授权状态、Token 和副屏状态。每次安装生成独立的 32 字节随机 Token，保存在应用私有首选项。旧的固定默认值不再用作授权。 |
| [`HttpServer.java`](app/src/main/java/com/local/droidhand/HttpServer.java)、[`AppIndex.java`](app/src/main/java/com/local/droidhand/AppIndex.java)、[`Json.java`](app/src/main/java/com/local/droidhand/Json.java) | 轻量回环 HTTP、请求检查、应用枚举和启动、响应与代理分发；服务不接受任意 shell 命令。 |
| [`DroidAccessibilityService.java`](app/src/main/java/com/local/droidhand/DroidAccessibilityService.java)、[`res/xml/accessibility_service_config.xml`](app/src/main/res/xml/accessibility_service_config.xml) | 由系统绑定和值守，按窗口/包名/显示筛选；读树和查找、节点点击/长按、触摸手势、文字和截图。无障碍仍需用户手动授权。 |
| [`VscreenManager.java`](app/src/main/java/com/local/droidhand/VscreenManager.java)、[`VsCore.java`](app/src/main/java/com/local/droidhand/VsCore.java) | 应用侧保存和验证副屏注册；shell 核心创建显示、读取最新帧、启动指定活动、把坐标/按键定向到同一个 display ID。 |
| [`ScreenGrid.java`](app/src/main/java/com/local/droidhand/ScreenGrid.java)、[`toolchain/zipalign.py`](toolchain/zipalign.py) | 共用的 0–1000 网格绘制；调试 APK 的手工 ZIP 对齐与 DEX 插入。 |

### 主屏

默认只读可见应用窗口，排除状态栏、输入法、桥本身与宿主浮窗。`--raw` 是排障，不保证 Android 或应用会开放更多内容。文本动作先用节点的无障碍 action，再尝试可点父节点或当前节点中心；换屏、切焦点后应重新查找，不用旧节点。主屏截图来自 Android 无障碍截图接口；限频时错开请求；平台禁止的安全窗口不应当被截图。

输入先尝试 `ACTION_SET_TEXT`，失败则可用剪贴板辅助节点粘贴。结构化路径不回传密码字段的内容，也不写密码框；自绘界面缺乏字段类型信息，盲贴只适用用户已明确核对过的普通输入框。CLI 的 `--norm` 通过 `/health` 或指定副屏的状态取真实尺寸，截屏缩放不改变坐标基准。

### 虚拟屏

`vscreen create` 通过已授权的 `priv` 定位本机安装 APK，启动其中的 shell 核心。公共虚拟显示及跨应用的定向输入依赖 Android 给 shell 的系统权限；普通 App 直接发 `/vscreen/create` 只检查/复用，不授予这些权限。`VsCore` 只绑定回环随机端口并使用独立随机凭据；启动后 CLI 向应用注册核心、保存本次元数据并等待首帧。不要手工发布核心端口或状态，也不要复制运行状态到另一台设备。

应用侧请求 `getWindowsOnAllDisplays()`，按 display ID 读取副屏无障碍树；即便副屏节点不可见，核心仍能给已授权的画面截帧。坐标和按键操作由核心显式指向副屏；不会用主屏的无障碍触控手势假装命中副屏。`ImageReader` 保存最新帧，截图由核心编码；宽高、帧号、电源状态帮助区分尚无画面和核心离线。状态查询不延长空闲期，工作动作才续期；显式销毁会释放显示和读帧资源，CLI 清理自己的状态。

## API 概览

客户端通过 `http://127.0.0.1:<端口>` 请求 Android 桥。除了 `GET /health`，使用 `X-DroidHand-Token` 请求头；服务拒绝浏览器 `Origin`，不启用 CORS。写操作用 JSON，不把 Token 放进 query。`/health` 只返回元信息：版本、端口、屏幕尺寸和无障碍状态，不是鉴权成功的证明。JSON 回执以 `ok` 和 `error` 判结果；截图可能返回图片，错误返回 JSON。

| 方法 | 路径 | 常用参数与结果 |
| --- | --- | --- |
| GET | `/health`、`/apps` | 桥状态；应用枚举可用 `q`、`launchable`。 |
| POST | `/app/launch` | `package`、`name` 或 `q`（包名/名称），可选 `display`、`wait_ms`。 |
| GET | `/screen/tree`、`/screen/current`、`/screen/find` | `display`、树/查找可选 `package`、`raw`、`limit`；`find` 使用 `text` 或 `desc`，可指定 `exact`。节点包括文字、动作标记、位置，不包含密码文字。 |
| POST | `/screen/tap`、`/screen/longpress` | `x`,`y` 或文字/描述过滤；可选 `display`、`wait_ms`。 |
| POST | `/screen/input` | `text`，可选 `x`,`y`、`package`、`display`；优先无障碍输入。 |
| POST | `/screen/swipe`、`/screen/key` | 手势四端点和持续时间，或按键名；可选 `display`、`wait_ms`。 |
| GET | `/screen/shot` | `format`、`max`、`quality`、`grid`、`display`；CLI 可缩图或加网格。 |
| POST | `/clipboard` | 写入/清除剪贴板，供粘贴链路使用；没有独立的读取 API。 |
| GET | `/vscreen/status` | 注册、核心状态和可选窗口摘要；`brief=1` 减少窗口遍历。 |
| POST | `/vscreen/create`、`/vscreen/register`、`/vscreen/destroy` | 查询或复用已注册核心、CLI 内部注册、销毁/清理；创建请用 CLI。 |

核心用与桥分开的 `X-DroidHand-Vscreen` 鉴权。`/ping`、`/status`、`/snapshot`、`/launch`、`/input`、`/touch`、`/destroy` 由应用或 CLI 内部调用，不是另一套用于网络访问的产品接口。

## 边界与维护

- 回环不是 Android UID 隔离。不要公开端口、关闭 Token 校验或把安装密钥用作运行身份；只把实际 Token 交给可信的本机进程。调试和自动化结束后可关桥与无障碍，副屏则先销毁。工具不会替用户承担发布、发送、支付、删除或安全设置变更的授权决策。
- `tmp/vscreen-state.json` 含副屏凭据，`tmp/shot.jpg` 可能含当前画面。目录放在应用私有存储，写测试画面前确认没有私人信息；不要把原始截图、树、剪贴板、状态或日志纳入版本管理。导出文档用合成示例。
- 机型可能限制浮窗、系统控件树或虚拟屏，尤其在休眠、系统升级和覆盖 APK 后。先从 `health` 和 `vscreen status` 确认问题归属，再决定复查主屏、重建副屏或停止，不应反复重试被系统明确拒绝的权限。
