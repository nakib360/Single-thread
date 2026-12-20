#!/usr/bin/env bash
# Manual APK build pipeline (no Gradle needed):
# aapt2 (resources) -> kotlinc + javac R.java (code) -> R8 (shrink/obfuscate/dex)
# -> zipalign -> apksigner
# There is no Gradle build in this repo (no build.gradle/settings.gradle);
# this manual pipeline is the only supported build. It needs: JDK 17,
# Android SDK platform 34 + build-tools 34.0.0, NDK 26.3.11579264,
# kotlinc, cargo + aarch64-linux-android target, and the signing
# keystore (singlethread.keystore, not in git) with
# SINGLETHREAD_KEYSTORE_PASSWORD set. Paths default to ~/tools and
# ~/Android/sdk; override with JAVA_HOME, ANDROID_HOME, KOTLINC,
# ANDROID_NDK_HOME.
set -euo pipefail
if [ -z "${SINGLETHREAD_KEYSTORE_PASSWORD:-}" ]; then
  echo "error: SINGLETHREAD_KEYSTORE_PASSWORD is not set; export it before building a release APK" >&2
  exit 1
fi
cd "$(dirname "$0")"

export JAVA_HOME="${JAVA_HOME:-$HOME/tools/jdk17}"
SDK="${ANDROID_HOME:-$HOME/Android/sdk}"
BT="$SDK/build-tools/34.0.0"
ANDROID_JAR="$SDK/platforms/android-34/android.jar"
KOTLINC="${KOTLINC:-$HOME/tools/kotlinc/bin/kotlinc}"
KOTLIN_LIB="$HOME/tools/kotlinc/lib"
export PATH="$JAVA_HOME/bin:$PATH"

bash build-rust.sh
# Legacy PNG launcher mipmaps beside the adaptive icon, so OEM Settings
# lists (Usage access, VPN, Always-on) show the real logo instead of the
# generic Android icon. Generated, not committed (repo stays text-only).
python3 tools/make-launcher-icons.py || \
  echo "warning: legacy PNG mipmaps not generated; adaptive icon only" >&2
mkdir -p app/src/main/assets

rm -rf build/manual && mkdir -p build/manual/{res,gen,classes,dex}
# 1. resources
"$BT/aapt2" compile --dir app/src/main/res -o build/manual/res/res.zip
# AGP-equivalent aapt2 link flags (canonical packaging since 1.1.22;
# the Gradle daemon cannot run in this sandbox - its loopback TCP is
# intercepted - so app/build.gradle is the reference and this script
# mirrors AGP's output: uses-sdk + extractNativeLibs in the merged
# manifest, no versioned vectors, resources.arsc stored).
"$BT/aapt2" link -o build/manual/base.apk \
  -I "$ANDROID_JAR" \
  --manifest app/src/main/AndroidManifest.xml \
  --java build/manual/gen \
  --min-sdk-version 29 --target-sdk-version 34 \
  --version-code 132 --version-name 1.1.22 \
  --no-version-vectors \
  -A app/src/main/assets \
  build/manual/res/res.zip
# 2. code (Kotlin + generated R.java)
find app/src/main/java build/manual/gen -name "*.kt" -o -name "*.java" > build/manual/sources.txt
"$KOTLINC" @build/manual/sources.txt \
  -classpath "$ANDROID_JAR" \
  -jvm-target 17 \
  -d build/manual/classes.jar
# kotlinc does not emit bytecode for Java sources: R.java constants
# are inlined, but R.class itself would be missing from the DEX.
# Compile it with javac and merge so the class really exists.
mkdir -p build/manual/rclasses
javac -cp build/manual/classes.jar:"$ANDROID_JAR" -d build/manual/rclasses \
  $(find build/manual/gen -name '*.java')
(cd build/manual/rclasses && zip -q ../classes.jar $(find . -name '*.class'))
if ! unzip -l build/manual/classes.jar | grep -q 'com/nakib/singlethread/R.class'; then
  echo "error: R.class missing from classes.jar" >&2; exit 1
fi
# 3. dex with R8 shrink + obfuscation (app classes + kotlin stdlib).
# There is no standalone `r8` binary in build-tools, but d8.jar
# contains the R8 main class; keep rules live in app/proguard-rules.pro
# (manifest entry points + JNI names). Verified on the 0.5.4 classes:
# dex 2.25 MB -> 223 KB. The mapping file stays in build/manual (not
# in the APK) for deobfuscating any future stack trace.
# If R8 is present but fails, the build stops: silently shipping an
# unminified or wrongly-shrunk APK would hide a keep-rule bug. Only a
# missing d8.jar (different SDK layout) falls back to plain d8.
if [ -f "$BT/lib/d8.jar" ]; then
  java -Xmx2G -cp "$BT/lib/d8.jar" com.android.tools.r8.R8 \
    --release --min-api 29 \
    --lib "$ANDROID_JAR" \
    --pg-conf app/proguard-rules.pro \
    --pg-map-output build/manual/mapping.txt \
    --output build/manual/dex \
    build/manual/classes.jar "$KOTLIN_LIB/kotlin-stdlib.jar"
else
  echo "warning: $BT/lib/d8.jar not found; falling back to d8 (no minify)" >&2
  "$BT/d8" --release --min-api 29 \
    --lib "$ANDROID_JAR" \
    --output build/manual/dex \
    build/manual/classes.jar "$KOTLIN_LIB/kotlin-stdlib.jar"
fi
# 4. assemble apk: base + dex + native lib (arm64-v8a only; the
# target Realme C11 / Helio G35 is 64-bit, so armeabi-v7a was dead
# weight). The .so is deflate-compressed in the APK: the manifest
# does not set extractNativeLibs, so it defaults to true and the
# installer extracts the library at install time (same as Gradle's
# useLegacyPackaging). That is the standard, widely-used packaging
# and makes the APK ~440 KB smaller than storing the .so raw.
# Do NOT switch to extractNativeLibs=false without also storing the
# .so uncompressed and page-aligning it (zipalign -p 4): a compressed
# .so cannot be mapped directly from the APK.
cp build/manual/base.apk build/manual/unsigned.apk
cd build/manual
zip -9 -q unsigned.apk -j dex/classes*.dex
mkdir -p lib/arm64-v8a
cp ../../app/src/main/jniLibs/arm64-v8a/libsinglethread_core.so lib/arm64-v8a/
zip -9 -q unsigned.apk lib/arm64-v8a/libsinglethread_core.so
cd ../..
# 5. align + sign
"$BT/zipalign" -f 4 build/manual/unsigned.apk build/manual/aligned.apk
# NOTE: 1.1.21 padded resources.arsc to 8-byte alignment on a
# ColorOS-quirk theory; the user fresh-installed it and the name/
# logo were still wrong, so the theory is disproven and the padding
# (non-canonical zip extra field) is removed. Plain zipalign, as AGP.
"$BT/zipalign" -c 4 build/manual/aligned.apk
# Sign with ALL schemes (v1 JAR + v2 + v3): v3-only APKs fail to
# install ("the app wasn't installed") on some Realme/Android
# installer versions. Same keystore, so updates install over the
# existing app.
"$BT/apksigner" sign \
  --min-sdk-version 23 \
  --v1-signing-enabled true --v2-signing-enabled true --v3-signing-enabled true \
  --ks singlethread.keystore --ks-pass env:SINGLETHREAD_KEYSTORE_PASSWORD \
  --key-pass env:SINGLETHREAD_KEYSTORE_PASSWORD --ks-key-alias singlethread \
  --out SingleThread.apk build/manual/aligned.apk
"$BT/apksigner" verify --verbose --min-sdk-version 23 SingleThread.apk
ls -lh SingleThread.apk
