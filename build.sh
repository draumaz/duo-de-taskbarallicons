#!/usr/bin/env bash
set -euo pipefail

DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SDK_TOOLS="/mnt/external/duo-de-a17/aosp/prebuilts/sdk/tools/linux/bin"
SDK_LIB="/mnt/external/duo-de-a17/aosp/prebuilts/sdk/tools/linux/lib"
ANDROID_JAR="/mnt/external/duo-de-a17/aosp/prebuilts/sdk/36/public/android.jar"

BUILD_DIR="$DIR/build"
STUBS_CLASSES="$BUILD_DIR/stubs-classes"
APP_CLASSES="$BUILD_DIR/app-classes"
RES_DIR="$BUILD_DIR/res-compiled"
OUT_APK="$DIR/taskbar-all-icons.apk"
KEYSTORE="$DIR/debug.keystore"

rm -rf "$BUILD_DIR"
mkdir -p "$STUBS_CLASSES" "$APP_CLASSES" "$RES_DIR"

echo "[1/5] Compiling compile-only Xposed stubs..."
javac --release 17 -cp "$ANDROID_JAR" -d "$STUBS_CLASSES" \
    $(find "$DIR/stubs" -name '*.java')

echo "[2/5] Compiling module Java sources..."
javac --release 17 -cp "$ANDROID_JAR:$STUBS_CLASSES" -d "$APP_CLASSES" \
    $(find "$DIR/src" -name '*.java')

echo "[3/5] Converting module classes to classes.dex..."
java -cp "$SDK_LIB/d8.jar" com.android.tools.r8.D8 \
    --min-api 33 \
    --lib "$ANDROID_JAR" \
    --output "$BUILD_DIR" \
    $(find "$APP_CLASSES" -name '*.class')

echo "[4/5] Compiling resources and linking APK..."
"$SDK_TOOLS/aapt2" compile --dir "$DIR/res" -o "$RES_DIR/res.zip"
"$SDK_TOOLS/aapt2" link \
    -o "$BUILD_DIR/unsigned.apk" \
    -I "$ANDROID_JAR" \
    --manifest "$DIR/AndroidManifest.xml" \
    -A "$DIR/assets" \
    "$RES_DIR/res.zip"

# Add classes.dex to APK
(cd "$BUILD_DIR" && zip -q -u unsigned.apk classes.dex)

echo "[5/5] Aligning and signing APK..."
if [ ! -f "$KEYSTORE" ]; then
    keytool -genkeypair -v \
        -keystore "$KEYSTORE" \
        -storepass android \
        -alias androiddebugkey \
        -keypass android \
        -keyalg RSA \
        -keysize 2048 \
        -validity 10000 \
        -dname "CN=DuoTaskbarAllIcons,O=Local,C=US" >/dev/null 2>&1
fi

"$SDK_TOOLS/zipalign" -f 4 "$BUILD_DIR/unsigned.apk" "$BUILD_DIR/aligned.apk"
java -jar "$SDK_LIB/apksigner.jar" sign \
    --ks "$KEYSTORE" \
    --ks-pass pass:android \
    --key-pass pass:android \
    --ks-key-alias androiddebugkey \
    --out "$OUT_APK" \
    "$BUILD_DIR/aligned.apk"

java -jar "$SDK_LIB/apksigner.jar" verify "$OUT_APK"
echo "Built and signed: $OUT_APK"
