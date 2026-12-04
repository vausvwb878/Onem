#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
RUST_DIR="$ROOT_DIR/rust"
JNI_LIBS_DIR="$ROOT_DIR/app/src/main/jniLibs"

# Ensure cargo-ndk and Android targets exist
if ! command -v cargo-ndk >/dev/null 2>&1; then
  echo "[One Tunnel] cargo-ndk tidak ditemukan. Install dengan: cargo install cargo-ndk"
  exit 1
fi

rustup target add aarch64-linux-android armv7-linux-androideabi

echo "[One Tunnel] Membangun Rust core (arm64-v8a & armeabi-v7a)..."
mkdir -p "$JNI_LIBS_DIR/arm64-v8a" "$JNI_LIBS_DIR/armeabi-v7a"

(
  cd "$RUST_DIR"
  cargo ndk \
    -t arm64-v8a \
    -t armeabi-v7a \
    -p 24 \
    -o "$JNI_LIBS_DIR" \
    build --release
)

echo "[One Tunnel] Ukuran library .so:"
ls -lh "$JNI_LIBS_DIR"/*/libonetunnel_core.so

BUILD_TASK="${1:-assembleRelease}"
echo "[One Tunnel] Menjalankan Gradle ($BUILD_TASK)..."
cd "$ROOT_DIR"
if [ -x "./gradlew" ]; then
  ./gradlew "$BUILD_TASK"
else
  gradle "$BUILD_TASK"
fi

echo "[One Tunnel] Selesai! Output APK:"
find "$ROOT_DIR/app/build/outputs/apk" -name "*.apk" -exec ls -lh {} +
