#!/usr/bin/env bash
# DroidHand 手工构建脚本（不依赖 Gradle / 不需要 arm64 版 build-tools）。
#
# 本机 SDK 的 build-tools 是 x86_64 的，手机上跑不了；这里用 Termux 自带的
# arm64 aapt2 / d8 / apksigner + SDK 的 android.jar 完成编译、打包、签名。
#
# 用法： ./build-apk.sh [--dry-run|--check-env]
# 产物： build/outputs/apk/debug/DroidHand-debug.apk
set -euo pipefail

DRY_RUN=0
for arg in "$@"; do
  case "$arg" in
    --dry-run|--check-env)
      DRY_RUN=1
      ;;
    -h|--help)
      echo "用法: $0 [--dry-run|--check-env]"
      exit 0
      ;;
    *)
      echo "未知参数: $arg" >&2
      exit 2
      ;;
  esac
done

B="$(cd "$(dirname "$0")" && pwd)"
cd "$B"

resolve_android_jar() {
  if [ -n "${ANDROID_JAR:-}" ]; then
    printf '%s\n' "$ANDROID_JAR"
    return 0
  fi
  local sdk_candidates=()
  for var_sdk in "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}" "$HOME/.cccodroid/android-sdk"; do
    if [ -n "$var_sdk" ]; then
      sdk_candidates+=("$var_sdk")
    fi
  done
  local sdk api candidate
  for sdk in "${sdk_candidates[@]}"; do
    for api in 35 34; do
      candidate="$sdk/platforms/android-$api/android.jar"
      if [ -f "$candidate" ]; then
        printf '%s\n' "$candidate"
        return 0
      fi
    done
  done
  if [ -f "$HOME/.bldtools/android.jar" ]; then
    printf '%s\n' "$HOME/.bldtools/android.jar"
    return 0
  fi
  return 1
}

resolve_java_home() {
  local candidate=""
  if [ -n "${JAVA_HOME:-}" ] && [ -f "$JAVA_HOME/jmods/java.base.jmod" ]; then
    printf '%s\n' "$JAVA_HOME"
    return 0
  fi
  if command -v java >/dev/null 2>&1; then
    candidate="$(java -XshowSettings:properties -version 2>&1 \
      | tr -d '\r' \
      | sed -n 's/^[[:space:]]*java\.home[[:space:]]*=[[:space:]]*//p' \
      | head -n 1)"
    if [ -n "$candidate" ] && [ -f "$candidate/jmods/java.base.jmod" ]; then
      printf '%s\n' "$candidate"
      return 0
    fi
  fi
  if command -v javac >/dev/null 2>&1; then
    candidate="$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")"
    if [ -n "$candidate" ] && [ -f "$candidate/jmods/java.base.jmod" ]; then
      printf '%s\n' "$candidate"
      return 0
    fi
  fi
  return 1
}

ANDROID_JAR="$(resolve_android_jar || true)"
if [ -z "$ANDROID_JAR" ] || [ ! -f "$ANDROID_JAR" ]; then
  echo "缺少 android.jar（已检查 ANDROID_JAR、ANDROID_HOME/ANDROID_SDK_ROOT/platforms/android-{35,34}、\$HOME/.bldtools/android.jar）" >&2
  exit 1
fi
FRAMEWORK="${ANDROID_FRAMEWORK:-$ANDROID_JAR}"
if [ ! -f "$FRAMEWORK" ]; then
  echo "缺少 ANDROID_FRAMEWORK: $FRAMEWORK" >&2
  exit 1
fi

JAVA_HOME_DIR="$(resolve_java_home || true)"
JDK_JMOD="${JAVA_HOME_DIR:+$JAVA_HOME_DIR/jmods/java.base.jmod}"
if [ -z "$JAVA_HOME_DIR" ] || [ ! -f "$JDK_JMOD" ]; then
  echo "缺少 jmods/java.base.jmod（已检查 JAVA_HOME、java -XshowSettings:properties、javac 符号链接）" >&2
  exit 1
fi

VERSION_CODE="${VERSION_CODE:-10}"
VERSION_NAME="${VERSION_NAME:-1.3.2}"
KEYSTORE="${DROIDHAND_KEYSTORE:-$B/build/droidhand-debug.keystore}"
ALIAS="${DROIDHAND_KEY_ALIAS:-droidhand-debug}"
JDK_LIB="$B/build/jdkbase.jar"
D8_ARGS=(--min-api 30 --lib "$ANDROID_JAR" --lib "$JDK_LIB" --output build/dex)

if [ "$DRY_RUN" -eq 1 ]; then
  echo "ANDROID_JAR=$ANDROID_JAR"
  echo "FRAMEWORK=$FRAMEWORK"
  echo "JAVA_HOME_DIR=$JAVA_HOME_DIR"
  echo "JDK_JMOD=$JDK_JMOD"
  echo "JDK_LIB=$JDK_LIB"
  echo "D8_ARGS=${D8_ARGS[*]}"
  echo "DEX_PATTERN=build/dex/classes*.dex"
  exit 0
fi

# The generated key is local and debug-only. Never ship it or its password.
if [[ -n "${DROIDHAND_KEYSTORE:-}" && -z "${DROIDHAND_KS_PASS:-}" ]]; then
  printf '%s\n' '使用自备签名库时请通过 DROIDHAND_KS_PASS 提供口令' >&2
  exit 2
fi
export DROIDHAND_KS_PASS="${DROIDHAND_KS_PASS:-android}"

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
mapfile -t JAVAS < <(find app/src/main/java build/gen -name '*.java' -print | LC_ALL=C sort)
javac -encoding UTF-8 --release 8 -Xlint:-options \
  -cp "$ANDROID_JAR" -d build/classes "${JAVAS[@]}"

echo "[4/6] d8"
if [ ! -f "$JDK_LIB" ] || [ "$JDK_JMOD" -nt "$JDK_LIB" ]; then
  rm -rf build/jdkbase "$JDK_LIB"
  mkdir -p build/jdkbase
  jmod extract --dir build/jdkbase "$JDK_JMOD"
  jar --create --file "$JDK_LIB" -C build/jdkbase/classes .
fi
if [ ! -f "$JDK_LIB" ]; then
  echo "生成 jdkbase.jar 失败: $JDK_LIB" >&2
  exit 1
fi
mapfile -t CLASSES < <(find build/classes -name '*.class' -print | LC_ALL=C sort)
d8 "${D8_ARGS[@]}" "${CLASSES[@]}"

echo "[5/6] zipalign + classes*.dex"
mapfile -t DEXES < <(find build/dex -maxdepth 1 -name 'classes*.dex' -print | LC_ALL=C sort)
if [ "${#DEXES[@]}" -eq 0 ]; then
  echo "未生成 classes*.dex" >&2
  exit 1
fi
python3 toolchain/zipalign.py build/base.apk build/unsigned.apk "${DEXES[@]}"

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
