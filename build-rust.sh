#!/usr/bin/env bash
# Build the Rust core for Android and copy the .so into the app's jniLibs.
# arm64-v8a only: the target phone (Realme C11, Helio G35 Cortex-A53)
# is 64-bit, and shipping armeabi-v7a as well cost ~444 KB of APK for
# a library that device never loads.
set -euo pipefail
cd "$(dirname "$0")"
export PATH="$HOME/.cargo/bin:$PATH"
NDK="${ANDROID_NDK_HOME:-$HOME/Android/sdk/ndk/26.3.11579264}"
BIN="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
mkdir -p rust-core/.cargo app/src/main/jniLibs/arm64-v8a
# Drop any stale 32-bit lib from older builds so it cannot sneak
# back into an APK through any other build path.
rm -rf app/src/main/jniLibs/armeabi-v7a
cat > rust-core/.cargo/config.toml <<EOF
[target.aarch64-linux-android]
linker = "$BIN/aarch64-linux-android29-clang"
rustflags = ["-C", "link-arg=-Wl,-z,max-page-size=16384"]
EOF
cd rust-core
cargo build --release --locked --target aarch64-linux-android
cp target/aarch64-linux-android/release/libsinglethread_core.so ../app/src/main/jniLibs/arm64-v8a/
ls -lh ../app/src/main/jniLibs/*/*.so
