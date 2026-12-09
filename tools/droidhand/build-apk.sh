#!/usr/bin/env bash
# DroidHand 手工构建脚本（不依赖 Gradle / 不需要 arm64 版 build-tools）。
#
# 本机 SDK 的 build-tools 是 x86_64 的，手机上跑不了；这里用 Termux 自带的
# arm64 aapt2 / d8 / apksigner + SDK 的 android.jar 完成编译、打包、签名。
#
# 用法： ./build-apk.sh
# 产物： build/outputs/apk/debug/DroidHand-debug.apk
set -euo pipefail

B="$(cd "$(dirname "$0")" && pwd)"
cd "$B"

SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/.cccodroid/android-sdk}}"
ANDROID_JAR="${ANDROID_JAR:-$SDK/platforms/android-34/android.jar}"
FRAMEWORK="${ANDROID_FRAMEWORK:-$ANDROID_JAR}"
VERSION_CODE="${VERSION_CODE:-8}"
VERSION_NAME="${VERSION_NAME:-1.2.2}"
KEYSTORE="${DROIDHAND_KEYSTORE:-$B/build/droidhand-debug.keystore}"
ALIAS="${DROIDHAND_KEY_ALIAS:-droidhand-debug}"
# The generated key is local and debug-only. Never ship it or its password.
if [[ -n "${DROIDHAND_KEYSTORE:-}" && -z "${DROIDHAND_KS_PASS:-}" ]]; then
  printf '%s\n' '使用自备签名库时请通过 DROIDHAND_KS_PASS 提供口令' >&2
  exit 2
fi
export DROIDHAND_KS_PASS="${DROIDHAND_KS_PASS:-android}"

for f in "$ANDROID_JAR" "$FRAMEWORK"; do
  if [ ! -e "$f" ]; then
    echo "缺少文件: $f" >&2
    exit 1
  fi
done
for tool in aapt2 d8 apksigner keytool javac jar jmod unzip python3; do
  if ! command -v "$tool" >/dev/null 2>&1; then
    echo "缺少命令: $tool" >&2
    exit 2
  fi
done

rm -rf build/flat build/gen build/classes build/dex build/res.zip \
       build/base.apk build/unsigned.apk build/AndroidManifest.xml
mkdir -p build/flat build/gen build/classes build/dex build/outputs/apk/debug

echo "[1/6] aapt2 compile"
aapt2 compile --dir app/src/main/res -o build/res.zip
unzip -q build/res.zip -d build/flat

echo "[2/6] aapt2 link"
# Gradle 用 namespace 声明包名；手工 aapt2 需要清单里的 package 属性，构建时注入。
python3 - "$B" <<'PY'
import re
import sys
base = sys.argv[1]
src = base + "/app/src/main/AndroidManifest.xml"
dst = base + "/build/AndroidManifest.xml"
with open(src, encoding="utf-8") as f:
    s = f.read()
if not re.search(r"<manifest[^>]*\bpackage\s*=", s):
    s = re.sub(r"<manifest(\s)", r'<manifest package="com.local.droidhand"\1', s, count=1)
s = re.sub(r"<application(\s)", r'<application android:debuggable="true"\1', s, count=1)
with open(dst, "w", encoding="utf-8") as f:
    f.write(s)
PY
mapfile -t FLATS < <(find build/flat -name '*.flat' -print)
aapt2 link -o build/base.apk \
  -I "$FRAMEWORK" \
  --manifest build/AndroidManifest.xml \
  --java build/gen \
  --min-sdk-version 30 \
  --target-sdk-version 34 \
  --version-code "$VERSION_CODE" \
  --version-name "$VERSION_NAME" \
  "${FLATS[@]}"

echo "[3/6] javac"
mapfile -t JAVAS < <(find app/src/main/java build/gen -name '*.java' -print)
javac -encoding UTF-8 --release 8 -Xlint:-options \
  -cp "$ANDROID_JAR" -d build/classes "${JAVAS[@]}"

echo "[4/6] d8"
JDK_LIB="$B/build/jdkbase.jar"
if [ ! -f "$JDK_LIB" ]; then
  JAVA_HOME_DIR="$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")"
  rm -rf build/jdkbase
  mkdir -p build/jdkbase
  if jmod extract --dir build/jdkbase "$JAVA_HOME_DIR/jmods/java.base.jmod" >/dev/null 2>&1; then
    jar --create --file "$JDK_LIB" -C build/jdkbase/classes . >/dev/null 2>&1 || rm -f "$JDK_LIB"
  fi
fi
mapfile -t CLASSES < <(find build/classes -name '*.class' -print)
D8_ARGS=(--min-api 30 --lib "$ANDROID_JAR" --output build/dex)
if [ -f "$JDK_LIB" ]; then
  D8_ARGS+=(--lib "$JDK_LIB")
fi
d8 "${D8_ARGS[@]}" "${CLASSES[@]}"

echo "[5/6] zipalign + classes.dex"
python3 toolchain/zipalign.py build/base.apk build/unsigned.apk build/dex/classes.dex

echo "[6/6] sign"
if [ ! -f "$KEYSTORE" ]; then
  if [[ -n "${DROIDHAND_KEYSTORE:-}" ]]; then
    printf '%s\n' '找不到自备签名库；不会创建或覆盖' >&2
    exit 2
  fi
  (umask 077; keytool -genkeypair -keystore "$KEYSTORE" -alias "$ALIAS" \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass:env DROIDHAND_KS_PASS -keypass:env DROIDHAND_KS_PASS \
    -dname 'CN=DroidHand Debug' -noprompt)
fi
APK="$B/build/outputs/apk/debug/DroidHand-debug.apk"
apksigner sign --ks "$KEYSTORE" --ks-key-alias "$ALIAS" \
  --ks-pass env:DROIDHAND_KS_PASS --key-pass env:DROIDHAND_KS_PASS \
  --v1-signing-enabled true --v2-signing-enabled true --v3-signing-enabled true \
  --out "$APK" build/unsigned.apk

apksigner verify --print-certs "$APK" | sed -n '1,4p'
echo
ls -lh "$APK"
echo "APK: $APK"
