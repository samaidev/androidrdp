#!/usr/bin/env bash
# LiteRDP APK 构建脚本 (无需 Gradle):
#   aapt2 编译资源 -> javac 编译 -> d8 转换 dex -> 打包 -> zipalign -> apksigner 签名
# 用法: scripts/build_apk.sh [输出.apk]
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SDK_JAVA="${SDK_JAVA:-/tmp/sdk/jdk-17.0.21.1+2}"
SDK_PLATFORM="${SDK_PLATFORM:-/tmp/sdk/plat/android-13}"
SDK_BT="${SDK_BT:-/tmp/sdk/bt/android-14}"
OUT_APK="${1:-$ROOT/androidrdp.apk}"

JAVA_BIN="$SDK_JAVA/bin"
JAVAC="$JAVA_BIN/javac"
KEYTOOL="$JAVA_BIN/keytool"
AAPT2="$SDK_BT/aapt2"
D8="$SDK_BT/d8"
ZIPALIGN="$SDK_BT/zipalign"
APKSIGNER="$SDK_BT/apksigner"
ANDROID_JAR="$SDK_PLATFORM/android.jar"

BUILD="$ROOT/build"
rm -rf "$BUILD"
mkdir -p "$BUILD/gen" "$BUILD/classes" "$BUILD/dex"

export PATH="$JAVA_BIN:$PATH"

echo "[1/6] aapt2 编译资源..."
"$AAPT2" compile --dir "$ROOT/app/res" -o "$BUILD/res.zip"

echo "[2/6] aapt2 链接资源 + 生成 R.java..."
"$AAPT2" link \
    -o "$BUILD/base.apk" \
    -I "$ANDROID_JAR" \
    --manifest "$ROOT/app/AndroidManifest.xml" \
    -R "$BUILD/res.zip" \
    --java "$BUILD/gen" \
    --auto-add-overlay \
    --min-sdk-version 14 \
    --target-sdk-version 33

echo "[3/6] javac 编译 Java 源码..."
find "$ROOT/app/src" -name "*.java" > "$BUILD/sources.txt"
find "$BUILD/gen" -name "*.java" >> "$BUILD/sources.txt"
"$JAVAC" --release 8 -nowarn -encoding UTF-8 \
    -classpath "$ANDROID_JAR" \
    -d "$BUILD/classes" \
    @"$BUILD/sources.txt"

echo "[4/6] d8 转换为 dex..."
find "$BUILD/classes" -name "*.class" > "$BUILD/classes.txt"
"$D8" --release --lib "$ANDROID_JAR" --min-api 14 \
    --output "$BUILD/dex" \
    @"$BUILD/classes.txt"

echo "[5/6] 打包 APK..."
cp "$BUILD/base.apk" "$BUILD/unsigned.apk"
cd "$BUILD/dex"
zip -q "$BUILD/unsigned.apk" classes.dex
cd "$ROOT"

if [ ! -f "$ROOT/debug.keystore" ]; then
    echo "    生成签名密钥..."
    "$KEYTOOL" -genkeypair -keystore "$ROOT/debug.keystore" -alias literdp \
        -storepass literdp123 -keypass literdp123 \
        -dname "CN=LiteRDP,O=LiteRDP,C=CN" -keyalg RSA -keysize 2048 -validity 10950
fi

echo "[6/6] zipalign + 签名..."
"$ZIPALIGN" -f 4 "$BUILD/unsigned.apk" "$BUILD/aligned.apk"
"$APKSIGNER" sign --ks "$ROOT/debug.keystore" \
    --ks-pass pass:literdp123 --key-pass pass:literdp123 \
    --ks-key-alias literdp --out "$OUT_APK" "$BUILD/aligned.apk"

"$APKSIGNER" verify "$OUT_APK" && echo "OK: $OUT_APK ($(du -h "$OUT_APK" | cut -f1))"
