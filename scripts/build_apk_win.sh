#!/usr/bin/env bash
# Windows (Git Bash) 本地构建脚本, 与 build_apk.sh 步骤一致; 工具路径通过环境变量传入:
#   SDK_JAVA / SDK_PLATFORM / SDK_BT  (使用 cygpath 可处理的路径)
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SDK_JAVA="${SDK_JAVA:-}"
SDK_PLATFORM="${SDK_PLATFORM:-}"
SDK_BT="${SDK_BT:-}"
OUT_APK="${1:-$ROOT/androidrdp.apk}"

JAVA_BIN="$SDK_JAVA/bin"
JAVAC="$(cygpath -m "$JAVA_BIN/javac.exe")"
KEYTOOL="$(cygpath -m "$JAVA_BIN/keytool.exe")"
JAVA="$(cygpath -m "$JAVA_BIN/java.exe")"
JAR="$(cygpath -m "$JAVA_BIN/jar.exe")"
BT="$(cygpath -m "$SDK_BT")"
PLAT="$(cygpath -m "$SDK_PLATFORM")"
AAPT2="$BT/aapt2.exe"
ZIPALIGN="$BT/zipalign.exe"
ANDROID_JAR="$PLAT/android.jar"

ROOTW="$(cygpath -m "$ROOT")"
BUILD="$ROOTW/build"
rm -rf "$BUILD"
mkdir -p "$BUILD/gen" "$BUILD/classes" "$BUILD/dex"

echo "[1/6] aapt2 编译资源..."
"$AAPT2" compile --dir "$ROOTW/app/res" -o "$BUILD/res.zip"

echo "[2/6] aapt2 链接资源 + 生成 R.java..."
"$AAPT2" link \
    -o "$BUILD/base.apk" \
    -I "$ANDROID_JAR" \
    --manifest "$ROOTW/app/AndroidManifest.xml" \
    -R "$BUILD/res.zip" \
    --java "$BUILD/gen" \
    --auto-add-overlay \
    --min-sdk-version 14 \
    --target-sdk-version 33

echo "[3/6] javac 编译 Java 源码..."
find "$ROOT/app/src" -name "*.java" | while read -r f; do cygpath -m "$f"; done > "$ROOT/build/sources.txt"
find "$ROOT/build/gen" -name "*.java" | while read -r f; do cygpath -m "$f"; done >> "$ROOT/build/sources.txt"
"$JAVAC" --release 8 -nowarn -encoding UTF-8 \
    -classpath "$ANDROID_JAR" \
    -d "$BUILD/classes" \
    @"$BUILD/sources.txt"

echo "[4/6] d8 转换为 dex..."
find "$ROOT/build/classes" -name "*.class" | while read -r f; do cygpath -m "$f"; done > "$BUILD/classes.txt"
"$JAVA" -cp "$BT/lib/d8.jar" com.android.tools.r8.D8 --release \
    --lib "$ANDROID_JAR" --min-api 14 \
    --output "$BUILD/dex" \
    @"$BUILD/classes.txt"

echo "[5/6] 打包 APK..."
cp "$BUILD/base.apk" "$BUILD/unsigned.apk"
"$JAR" uf "$BUILD/unsigned.apk" -C "$BUILD/dex" classes.dex

if [ ! -f "$ROOT/debug.keystore" ]; then
    echo "    生成签名密钥..."
    "$KEYTOOL" -genkeypair -keystore "$ROOTW/debug.keystore" -alias literdp \
        -storepass literdp123 -keypass literdp123 \
        -dname "CN=LiteRDP,O=LiteRDP,C=CN" -keyalg RSA -keysize 2048 -validity 10950
fi

echo "[6/6] zipalign + 签名..."
"$ZIPALIGN" -f 4 "$BUILD/unsigned.apk" "$BUILD/aligned.apk"
OUTW="$(cygpath -m "$OUT_APK")"
"$JAVA" -jar "$BT/lib/apksigner.jar" sign --ks "$ROOTW/debug.keystore" \
    --ks-pass pass:literdp123 --key-pass pass:literdp123 \
    --ks-key-alias literdp --out "$OUTW" "$BUILD/aligned.apk"

"$JAVA" -jar "$BT/lib/apksigner.jar" verify "$OUTW" && echo "OK: $OUT_APK ($(du -h "$OUT_APK" | cut -f1))"
