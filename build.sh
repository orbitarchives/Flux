#!/bin/bash
# Manual Android build: aapt2 + javac + d8 + zipalign + apksigner (no Gradle).
set -e
cd "$(dirname "$0")"
export JAVA_HOME="$HOME/workspace/tools/jdk"
export PATH="$JAVA_HOME/bin:$PATH"
SDK="$HOME/workspace/tools/android-sdk"
BT="$SDK/build-tools/35.0.0"
ANDROID_JAR="$SDK/platforms/android-35/android.jar"
OUT=build
rm -rf "$OUT" && mkdir -p "$OUT/classes" "$OUT/dex"

echo "== aapt2 compile/link"
"$BT/aapt2" compile --dir res -o "$OUT/res.zip"
"$BT/aapt2" link -o "$OUT/unsigned.apk" -I "$ANDROID_JAR" \
  --manifest AndroidManifest.xml "$OUT/res.zip" \
  --min-sdk-version 26 --target-sdk-version 34

echo "== javac"
find src -name '*.java' > "$OUT/sources.txt"
javac -encoding UTF-8 -source 8 -target 8 -nowarn -cp "$ANDROID_JAR:libs/aar/classes.jar" \
  -d "$OUT/classes" @"$OUT/sources.txt"

echo "== d8"
"$BT/d8" --lib "$ANDROID_JAR" --min-api 26 --output "$OUT/dex" \
  $(find "$OUT/classes" -name '*.class') libs/aar/classes.jar libs/kotlin-stdlib.jar

echo "== package"
cp "$OUT/unsigned.apk" "$OUT/packaged.apk"
cd "$OUT/dex" && zip -q ../packaged.apk classes.dex && cd ../..
# native libs from libaums (usbcomm) if present
if [ -d libs/aar/jni ]; then
  (cd libs/aar && zip -qr ../../"$OUT"/packaged.apk jni 2>/dev/null || true)
fi
"$BT/zipalign" -f 4 "$OUT/packaged.apk" "$OUT/aligned.apk"

echo "== sign (debug keystore)"
KS="$HOME/workspace/tools/debug.keystore"
"$BT/apksigner" sign --ks "$KS" --ks-pass pass:android --key-pass pass:android \
  --out Flux.apk "$OUT/aligned.apk"
"$BT/apksigner" verify --verbose Flux.apk | head -5
"$BT/aapt2" dump badging Flux.apk | head -8
ls -la Flux.apk
