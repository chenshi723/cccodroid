# DroidHand：在安卓本机读屏和操作设备

DroidHand 是可单独安装的 Android 辅助应用与 Python CLI。它能读无障碍控件树、启动应用、点击、长按、输入、滑动、按键和截屏，也能用可选的 Shizuku 后台虚拟屏在不切走主屏的情况下操作兼容应用。它**不是** cccodroid 原有的 `mcp__device__*`，也不是跨设备投屏协议；只为本机已获设备所有者授权的操作设计。

- [构建与安装](#构建与安装)
- [主屏操作](#主屏操作)
- [后台虚拟屏](#后台虚拟屏)
- [排障与验收](#排障与验收)
- [架构、接口与权限](architecture.md)

## 构建与安装

源码位于主仓库的 `tools/droidhand/`。应用 ID `com.local.droidhand`，Android 11+（minSdk 30），编译/目标 API 34；Java 源码无第三方运行库。Python 3.9+，核心只用标准库；Pillow 可选，用于在截屏上绘制带刻度的网格，未安装时由 Android 绘制。

**桌面构建**：JDK 17、Gradle 8.7、AGP 8.5.2、Android SDK Platform 34 和 Build Tools 34。自行从 SDK 管理器安装平台，设置 `ANDROID_HOME` 或本地 `local.properties`，然后进入本目录：

```sh
gradle :app:assembleDebug
```

产物 `app/build/outputs/apk/debug/app-debug.apk`。仓库只带 Wrapper 配置，不带其 JAR；使用已安装 Gradle 或按官方方式自行生成 Wrapper。

**安卓本机手工构建**：在 cccodroid 私有工作区运行，不在 `/sdcard` 编译。准备 Bash、JDK、`aapt2`、`d8`、`apksigner`、`unzip`、Python 3 和 API 34 的 `android.jar`。`build-apk.sh` 默认用 `ANDROID_HOME` / `ANDROID_SDK_ROOT` 或应用的本地 SDK 缓存寻找平台；也可显式设 `ANDROID_JAR`。将 `ANDROID_FRAMEWORK` 设为 `/system/framework/framework-res.apk` 可让资源链接用真机框架，但 Java 编译仍需要正式 API 34 平台 JAR。

```sh
bash build-apk.sh
apksigner verify --verbose build/outputs/apk/debug/DroidHand-debug.apk
```

手工脚本依次编译和链接资源、生成 `R.java`、`javac`、`d8`、对齐 APK 并签名。默认生成只供本机测试的调试签名；覆盖更新已有构建需要相同包名和签名。自备签名库可用 `DROIDHAND_KEYSTORE`、`DROIDHAND_KEY_ALIAS`、`DROIDHAND_KS_PASS`，不要提交签名库或口令。与既有版本签名冲突时，不要为了测试先卸载有数据的应用；可以用另一台设备。

1. 用系统安装器安装自己的 APK，打开 DroidHand。需要 APK 在文件管理器可见时，只复制最终 APK 到共享目录；不要把源码环境、密钥等一起复制。
2. 点「打开无障碍设置」→「DroidHand 设备控制」并亲自授权。回到首页确认无障碍已连接、本地 HTTP 服务运行中；Android 13+ 的通知授权用于显示前台服务状态。若 Android 对安装来源限制无障碍，先核实 APK 来源和系统设置，由设备所有者决定，不跳过宿主授权。
3. 在**同一台设备**的终端，用首页显示的地址和 Token。每次安装会生成独有 Token；由旧版升级时若 Token 变化，以首页为准。默认端口 `18765`，占用时向后最多试到 `18774`。

```bash
# Bash：无回显粘贴 Token，不作为命令历史的一部分。
read -rsp 'DroidHand Token: ' DROIDHAND_TOKEN; printf '\n'
export DROIDHAND_TOKEN
python3 droidhand.py health
python3 droidhand.py selftest
```

端口变化时令 `DROIDHAND_URL` 指向首页的 `http://127.0.0.1:<端口>`。也可用 `--url` / `--token`（放子命令前），优先使用环境变量，以免 Token 进入命令历史或进程参数。CLI 只接受本机 IPv4 回环地址，不使用代理或跟随 HTTP 重定向。结束后可 `unset DROIDHAND_TOKEN`；不用时在 App 首页关闭桥或在系统中关闭无障碍服务。不要把桥端口转发到网络，也不要把 Token 和截屏交给不可信的应用。

## 主屏操作

先 `health`，再用 `current` / `tree` 确认目标和焦点。下面以系统设置为例，不变更系统设置值：

```sh
python3 droidhand.py apps -q 设置
python3 droidhand.py launch com.android.settings --wait 0.5
python3 droidhand.py current
python3 droidhand.py tree --package com.android.settings --brief
python3 droidhand.py find 搜索 --package com.android.settings
# 只有确认返回唯一、正确的控件后再点；不同系统语言请替换文本。
python3 droidhand.py tap --text 搜索 --package com.android.settings --wait 0.5
python3 droidhand.py tree --package com.android.settings --brief
```

| 要做什么 | 命令和注意事项 |
| --- | --- |
| 确认节点与窗口 | `tree --brief` 列文字、窗口 ID、中心坐标和动作；`tree --json` 给结构化数据，`--raw` 在排障时拓宽可见窗口范围。`--package` 限定目标应用。 |
| 等界面准备好 | `wait --text 搜索 --timeout 10`；`scroll-find 蓝牙 --direction down --max 5` 表示手指上滑向下看。不要盲等后自动点第一条结果。 |
| 点击或长按 | `tap --text 标签 --exact`、`longpress --text 标签`，或 `tap X Y` 用树返回的中心像素。多匹配时先核对 `find` 的返回，必要时用 `--index`。 |
| 文字、滑动、按键 | `input 文本` 作用于当前焦点或匹配输入框；可 `--x X --y Y` 先定位。`swipe X1 Y1 X2 Y2 --duration 400`、`key back` 等同于本地手势/按键。大屏浮窗先点标题栏或空边获取焦点。 |
| 截图与归一化坐标 | `shot --grid --max 1200` 写入脚本旁的 `tmp/shot.jpg`；根据 0–1000 网格用 `tap X Y --norm` 或 `swipe … --norm`。换分辨率/横竖屏后先重新看，不照搬像素。 |

**没有节点的自绘界面**：普通应用先 `tree`，确需时才用获授权的 `tree --fallback-uia`；确认页面就是自绘且不提供节点后，用新网格截图定位，不反复点击旧坐标。`input 文本 --x X --y Y --norm --blind` 通过剪贴板粘贴，只在确认目标是普通可编辑文本时使用；它不会清除原文本，会临时替换剪贴板，结束后尽力清空。禁止对密码/验证码、隐私聊天、支付、删除等界面使用盲贴或盲点。不能靠应用的得分或返回 `ok` 判断用户是否授权最终动作。每次实际操作后，重新读树或截一张合适的图核对结果。

## 后台虚拟屏

还需要 cccodroid 的 `priv` 和运行且已明确授权的 Shizuku；这是系统允许的 shell 通道，不要求 root。先 `priv --status`，未授权时请设备所有者在设置中处理。普通 App 无权创建承载其他 App 的虚拟屏；不要直接用 HTTP 替代这一步。

```sh
python3 droidhand.py vscreen create
python3 droidhand.py vscreen status
python3 droidhand.py launch com.android.settings --vscreen
python3 droidhand.py wait --text 搜索 --vscreen --timeout 10
python3 droidhand.py tree --vscreen --brief
python3 droidhand.py shot --vscreen --grid --max 1200
# 按本次副屏的目标位置操作并回读；无须手抄 display_id。
python3 droidhand.py key back --vscreen
python3 droidhand.py vscreen destroy
```

- 默认 `1080×2340 @420`。按需改 `--width`、`--height`、`--dpi`；切换尺寸或休眠恢复后用 `vscreen create --force`。核心可能复用已运行的副屏，若副屏属于别的任务，先不要接管或销毁。结束即销毁本次创建的副屏，不只依赖 600 秒空闲自动销毁。
- `--vscreen` 只在支持副屏的命令上生效。显式 `--display N` 优先，包括 `--display 0` 回到主屏。`--norm` 取目标屏真实尺寸，副屏的按键/手势不会用主屏坐标。
- 副屏按键支持 `back/home/recents/enter/delete/tab/escape/paste`；系统通知栏、多任务界面变更、锁屏等按设备实现，通知/锁屏动作留在主屏。单实例、会强制调到主屏或自身拒绝虚拟屏的应用不要强推到副屏。
- 保持设备唤醒；熄屏时虚拟显示可能冻结，系统升级或覆盖 APK 后也可能让旧核心失效。先确认无进行中的任务，再销毁并重建，最后用 `status` 复核。

## 排障与验收

| 现象 | 先检查什么 |
| --- | --- |
| 连接失败或 HTTP 401 | 看 App 的桥开关、实际端口和最新 Token。`health` 能成功但有鉴权的动作仍失败时，重新在终端设置 Token。 |
| `no_active_window` / 零节点 | 在非敏感的普通应用确认无障碍已连接；排除输入法、浮窗和本应用独占窗口；自绘控件使用网格流程。 |
| 输入拒绝或粘贴失败 | 确认焦点、实际编辑框与权限，再看服务返回的操作方法；结构化输入拒绝密码字段，盲贴不能作保护机制。 |
| `privileged_create_required` | 需要 CLI + 已授权的 `priv` 来启动副屏。主屏普通操作不需要此权限。 |
| `frame_not_ready`、核心离线或 Token 不匹配 | 先看 `vscreen status`、设备是否唤醒和当前注册情况；CLI 会短重试，错误仍在时按提示清理、重建。 |
| 截屏被拒或为空 | 不是所有窗口都允许截屏；部分系统有截屏限频和安全窗口保护。不要尝试绕过限制。 |

本地代码验证：`python3 -B -m unittest discover -s tests` 使用合成数据和临时回环服务，不操作设备。真机用没有私密内容的系统设置或测试应用单独验收：核对健康、读树、点击后回读、截图尺寸、主/副屏切换、清理后无残留。不要上传过程截图、树、剪贴板内容、设备列表或 `tmp/vscreen-state.json`。

代码按本仓库 [Apache-2.0 许可](../../LICENSE) 分发。
