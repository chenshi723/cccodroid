# DroidHand（v1.3.0 · 协议 v3）：在安卓本机读屏和操作设备

DroidHand 是可单独安装的 Android 辅助应用、Node.js MCP 服务（`droidhand-mcp.mjs`）与 Python CLI（`droidhand.py`）。它提供紧凑 `@eN` 语义树、Set-of-Mark（SoM）标框截屏、动作后帧同步单轮闭环观察、声明式本地批处理宏、内置隐形输入法、系统 DeepLink/Shortcuts 直达、通知直回以及可选的 Shizuku 后台虚拟屏（支持多槽位与一键清场）。它**不是** cccodroid 原有的 `mcp__device__*`，也不是跨设备投屏协议；只为本机已获设备所有者授权的操作设计。

- [构建与安装](#构建与安装)
- [MCP 与 CLI 快速上手](#mcp-与-cli-快速上手)
- [主屏操作与进阶能力](#主屏操作与进阶能力)
- [后台虚拟屏](#后台虚拟屏)
- [安全护栏、排障与验收](#安全护栏排障与验收)
- [架构、接口与权限](architecture.md)

## 构建与安装

源码位于主仓库的 `tools/droidhand/`。应用 ID `com.local.droidhand`，Android 11+（minSdk 30），编译/目标 API 34；Java 源码无第三方运行库。Python 3.9+（核心只用标准库，Pillow 可选），Node.js 18+ 用于运行 `droidhand-mcp.mjs`。

**桌面构建**：JDK 17、Gradle 8.7、AGP 8.5.2、Android SDK Platform 34 和 Build Tools 34。自行从 SDK 管理器安装平台，设置 `ANDROID_HOME` 或本地 `local.properties`，然后进入本目录：

```sh
gradle :app:assembleDebug
```

产物 `app/build/outputs/apk/debug/app-debug.apk`。仓库只带 Wrapper 配置，不带其 JAR；使用已安装 Gradle 或按官方方式自行生成 Wrapper。

**安卓本机手工构建**：在私有工作区运行，不在 `/sdcard` 编译。准备 Bash、JDK、`aapt2`、`d8`、`apksigner`、`unzip`、Python 3 和 API 34 的 `android.jar`。`build-apk.sh` 默认用 `ANDROID_HOME` / `ANDROID_SDK_ROOT` 或本地 SDK 缓存寻找平台；也可显式设 `ANDROID_JAR`。将 `ANDROID_FRAMEWORK` 设为 `/system/framework/framework-res.apk` 可让资源链接用真机框架，但 Java 编译仍需要正式 API 34 平台 JAR。

```sh
bash build-apk.sh
apksigner verify --verbose build/outputs/apk/debug/DroidHand-debug.apk
```

手工脚本依次编译和链接资源、生成 `R.java`、`javac`、`d8`、对齐 APK 并签名。默认生成只供本机测试的调试签名；覆盖更新已有构建需要相同包名和签名。自备签名库可用 `DROIDHAND_KEYSTORE`、`DROIDHAND_KEY_ALIAS`、`DROIDHAND_KS_PASS`，不要提交签名库或口令。与既有版本签名冲突时，不要为了测试先卸载有数据的应用；可以用另一台设备。

1. 用系统安装器安装自己的 APK，打开 DroidHand。需要 APK 在文件管理器可见时，只复制最终 APK 到共享目录；不要把源码环境、密钥等一起复制。
2. 点「打开无障碍设置」→「DroidHand 设备控制」并亲自授权。按需可选启用内置隐形输入法（`DroidHandImeService`）与通知监听（`DroidNotificationListener`）。回到首页确认无障碍已连接、本地 HTTP 服务运行中；Android 13+ 的通知授权用于显示前台服务状态。若 Android 对安装来源限制无障碍，先核实 APK 来源和系统设置，由设备所有者决定，不跳过宿主授权。
3. 在**同一台设备**的终端，用首页显示的地址和 Token。每次安装会生成独有 Token；由旧版升级时若 Token 变化，以首页为准。默认端口 `18765`，占用时向后最多试到 `18774`。

```bash
# Bash：无回显粘贴 Token，不作为命令历史的一部分。
read -rsp 'DroidHand Token: ' DROIDHAND_TOKEN; printf '\n'
export DROIDHAND_TOKEN
python3 droidhand.py health
python3 droidhand.py selftest
```

也支持将连接信息存入 `~/.config/droidhand/config.json`（权限 `0600`），CLI 与 MCP 均自动读取。端口变化时令 `DROIDHAND_URL` 指向首页的 `http://127.0.0.1:<端口>`。CLI 只接受本机 IPv4 回环地址，不使用代理或跟随 HTTP 重定向。结束后可 `unset DROIDHAND_TOKEN`；不用时在 App 首页关闭桥或在系统中关闭无障碍服务。不要把桥端口转发到网络，也不要把 Token 和截屏交给不可信的应用。

## MCP 与 CLI 快速上手

**MCP 服务（4 工具单轮闭环）**：将 `node /path/to/tools/droidhand/droidhand-mcp.mjs` 注册到任意 MCP 客户端即可暴露 4 个核心工具：

- `dh_observe`：观察界面，支持紧凑 `@eN` 树（`compact=true`）、SoM 标框图（`som=true`）、树+图单轮同返（`mode="both"`）与局部原生高清裁剪（`mode="crop"`）。
- `dh_act`：单步闭环动作（`tap`/`longpress`/`input`/`blind_input`/`swipe`/`pinch`/`drag`/`key`/`open`/`launch`/`shortcut`/`share`/`wait`），默认 `observe="auto"`（操作前记录帧序号，完成后等画面/事件静默再返回紧凑树或 `rev` 增量 Diff；Chrome/WebView 网页自动延长静默窗口并按需补刷一次）。点击 `@eN` 支持 `anchor`（`center`/`left`/`right`/`top`/`bottom`/`a11y`）。
- `dh_batch`：将 2–8 步确定性操作合并成一次本地宏（`tap`/`longpress`/`input`/`blind_input`/`swipe`/`pinch`/`drag`/`key`/`wait_for`/`wait_gone`/`scroll_to`/`dismiss_if`/`assert`），支持步骤字段 `op`（并兼容 `action` 别名）与 `anchor`、`norm`/`dry_run`/`confirm_token`。
- `dh_manage`：`health`、`apps`、`vscreen_create`（支持复用已有虚拟屏与自定义分辨率/槽位）、`vscreen_status`、`vscreen_clear`、`vscreen_destroy`、`vscreen_slots`、`notifications`/`notifications_wait`/`notifications_reply`、`kill_switch`、`memory_get`/`memory_record`。

## 主屏操作与进阶能力

先 `health`，再用 `current` / `tree --compact --norm` 确认目标和焦点。下面以系统设置为例，不变更系统设置值：

```sh
python3 droidhand.py apps -q 设置
python3 droidhand.py launch com.android.settings --observe auto
python3 droidhand.py tree --package com.android.settings --compact --norm
python3 droidhand.py tap --ref @e3 --observe auto
# 网页整行宽按钮（紧凑树带 [wide:x1-x2] 标记）可指定偏左或无障碍点击：
python3 droidhand.py tap --ref @e5 --anchor left
python3 droidhand.py tap --ref @e5 --anchor a11y
```

| 要做什么 | 命令和注意事项 |
| --- | --- |
| 紧凑树与句柄 | `tree --compact --norm` 输出 `@eN` 句柄、防错点指纹 `sig` 与版本号 `rev`；对宽而短的网页整行按钮附加 `[wide:x1-x2]` 提示。`--diff-from REV` 返回增量 Diff。 |
| 截屏、SoM 与裁剪 | `shot --som --max 768 --quality 65` 叠加与 `@eN` 对齐的编号框（0 节点区自动降级为 0–1000 网格）；`--crop X1,Y1,X2,Y2 [--norm]` 支持局部原图裁剪。 |
| 点击、长按与锚点 | `tap --ref @eN [--anchor left\|right\|top\|bottom\|a11y] [--rev R --sig S]`、`tap --text 标签 --exact` 或 `tap X Y --norm`。 |
| 文本输入与手势 | `input 文本 [--ref @eN] [--submit] [--restore-clipboard]` 走无障碍 `SET_TEXT` → 隐形输入法 `DroidHandImeService` → 剪贴板备份还原三层管线；`swipe --curve`、`pinch`、`drag`、`key ctrl+a` 等支持细粒度手势与组合键。 |
| 本地批处理与常驻会话 | `batch '<json|file>' [--norm] [--observe auto]` 一次执行多步宏；`session` 提供复用 Keep-Alive 连接的 NDJSON 交互模式。 |
| 系统直达与通知 | `open <uri\|alias>`、`shortcuts <pkg>`、`share <file> --to <pkg>` 跳过多层菜单；`notifications [--wait] [--reply KEY TEXT]` 支持免切屏读/回通知（自动过滤 2FA 与受保护包）。 |

**没有节点的自绘界面**：普通应用先 `tree --compact`，确认页面是自绘/0 节点后切 `shot --som`（自动绘制 0–1000 网格）配合 `--norm` 点击。`input 文本 --x X --y Y --norm --blind` 仅用于普通可编辑框，禁止对密码/验证码、隐私聊天、支付、删除等界面使用盲贴或盲点。每次实际操作后核对返回的 `observation` 或重新读树/截屏。

## 后台虚拟屏

还需要 `priv` 和运行且已明确授权的 Shizuku；这是系统允许的 shell 通道，不要求 root。先 `priv --status`，未授权时请设备所有者在设置中处理。普通 App 无权创建承载其他 App 的虚拟屏；CLI（以及经本地安全托管调用的 MCP `vscreen_create`）负责通过 `priv` 启动独立 `VsCore` 进程。

```sh
python3 droidhand.py vscreen create --preset fast
python3 droidhand.py vscreen status
python3 droidhand.py launch com.android.settings --vscreen --observe auto
python3 droidhand.py tree --vscreen --compact --norm
python3 droidhand.py shot --vscreen --som --max 768
# 虚拟屏切换多 App 时，如前一个 App 留下协议框/弹窗遮挡，可一键清场（绝不碰主屏）：
python3 droidhand.py vscreen clear
python3 droidhand.py vscreen destroy
```

- 默认 `1080×2340 @420`，推荐使用 `--preset fast`（`720×1560 @280`，更省内存、渲染更快）；也支持 `--width`、`--height`、`--dpi`、`--max-slots 1..3` 与 `vscreen slots` 多槽位管理。切换尺寸或休眠恢复后用 `vscreen create --force`。任务结束请立即 `vscreen destroy`，不只依赖 600 秒空闲自动退出。
- `--vscreen` 只在支持副屏的命令上生效。显式 `--display N` 优先，包括 `--display 0` 回到主屏。`--norm` 与 L2 红框预览均按目标虚拟屏真实逻辑分辨率换算。
- `vscreen clear` 仅对 `display > 0` 生效，通过向虚拟屏发送 `back` + `home` 清除残留弹窗并清空快照缓存，绝不触碰主屏、绝不点击系统授权框。
- 保持设备唤醒；熄屏时虚拟显示可能冻结，系统升级或覆盖 APK 后也可能让旧核心失效。先确认无进行中的任务，再销毁并重建，最后用 `status` 复核。

## 安全护栏、排障与验收

- **受保护包硬拦截**：支付、网银、2FA、密码管理、系统权限框（`permissioncontroller`）、安装器以及宿主应用均在服务端硬拒绝读屏、截屏与写入。
- **L2 高危确认与急停**：敏感写入动作配合 `--policy safe` / `--dry-run` 可返回精确坐标对齐的红框预览与 30s 单次有效 `confirm_token`；随时可通过 App 首页或 `kill-switch --on` 一键熔断全部写入接口。

| 现象 | 先检查什么 |
| --- | --- |
| 连接失败或 HTTP 401 | 看 App 的桥开关、实际端口和最新 Token。`health` 能成功但有鉴权的动作仍失败时，重新配置 Token。 |
| `no_active_window` / 零节点 | 确认无障碍已连接，切页后短暂等待或开启 `--observe auto`；排除受保护包与宿主窗口；自绘控件改用 `shot --som`。 |
| 输入拒绝或粘贴失败 | 确认焦点、实际编辑框与权限；结构化输入拒绝密码字段，盲贴不能作保护机制。 |
| `privileged_create_required` | 启动虚拟屏需要已授权的 `priv`（Shizuku）。主屏普通操作不需要此权限。 |
| `frame_not_ready`、核心离线或 Token 不匹配 | 先看 `vscreen status`、设备是否唤醒和当前注册情况；错误仍在时 `vscreen destroy` 后 `create --force` 重建。 |
| 截屏被拒或为空 | 不是所有窗口都允许截屏；部分系统有截屏限频和安全窗口保护。不要尝试绕过限制。 |

本地代码验证：`python3 -B -m unittest discover -s tests` 与 `node --check droidhand-mcp.mjs` 使用合成数据和临时回环服务，不操作设备。真机用没有私密内容的系统设置或测试应用单独验收：核对健康、读树、点击后回读、截图尺寸、主/副屏切换、清场与销毁后无残留。不要上传过程截图、树、剪贴板内容、设备列表或 `tmp/vscreen-state.json`。

代码按本仓库 [Apache-2.0 许可](../../LICENSE) 分发。
