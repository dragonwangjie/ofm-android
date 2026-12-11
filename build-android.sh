#!/usr/bin/env bash
# 交叉编译 Node 26 -> libnode.so (android-arm64)，编译 JNI 桥，并打进 APK assets/jniLibs。
# 在 GitHub Actions (Ubuntu) 或装有 Android NDK 的机器上运行。
set -euo pipefail

NODE_VERSION="${NODE_VERSION:-v26.13.1}"
NDK_VERSION="${NDK_VERSION:-r28b}"
ARCH="arm64"
TARGET_TRIPLE="aarch64-linux-android"
API_LEVEL="24"

ROOT="$(cd "$(dirname "$0")" && pwd)"
BUILD_DIR="${BUILD_DIR:-$ROOT/.build}"
mkdir -p "$BUILD_DIR"

# ---------------------------------------------------------------------------
# 1. 工具检查
# ---------------------------------------------------------------------------
command -v curl >/dev/null || { echo "缺少 curl"; exit 1; }
command -v unzip >/dev/null || { echo "缺少 unzip"; exit 1; }
command -v make >/dev/null || { echo "缺少 make"; exit 1; }
command -v java >/dev/null || { echo "缺少 java (JDK 17+)"; exit 1; }

# NDK 路径（可通过环境变量注入）
if [[ -z "${ANDROID_NDK:-}" ]]; then
  echo "请设置 ANDROID_NDK 指向 Android NDK 根目录"
  exit 1
fi
TOOLCHAIN_BIN="$ANDROID_NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"

# ---------------------------------------------------------------------------
# 2. 下载并解压 Node 源码
# ---------------------------------------------------------------------------
NODE_SRC="$BUILD_DIR/node-$NODE_VERSION"
if [[ ! -d "$NODE_SRC" ]]; then
  echo "==> 下载 Node $NODE_VERSION"
  curl -fsSL "https://nodejs.org/dist/$NODE_VERSION/node-$NODE_VERSION.tar.gz" -o "$BUILD_DIR/node.tgz"
  tar xzf "$BUILD_DIR/node.tgz" -C "$BUILD_DIR"
fi

# ---------------------------------------------------------------------------
# 3. 交叉编译 libnode.so
# ---------------------------------------------------------------------------
export AR="$TOOLCHAIN_BIN/llvm-ar"
export CC="$TOOLCHAIN_BIN/${TARGET_TRIPLE}${API_LEVEL}-clang"
export CXX="$TOOLCHAIN_BIN/${TARGET_TRIPLE}${API_LEVEL}-clang++"
export LINK="$CXX"
export CC_host="gcc"
export CXX_host="g++"
export AR_host="ar"

LIB_OUT="$BUILD_DIR/libnode-$ARCH"
mkdir -p "$LIB_OUT"

pushd "$NODE_SRC"
  if [[ ! -f "$LIB_OUT/libnode.so" ]]; then
    echo "==> configure Node (android/$ARCH, shared)"
    ./configure \
      --dest-cpu=$ARCH \
      --dest-os=android \
      --openssl-no-asm \
      --with-intl=none \
      --cross-compiling \
      --shared \
      --prefix="$LIB_OUT"
    echo "==> make"
    make -j"$(nproc)"
  fi
popd

cp "$NODE_SRC/out/Release/libnode.so" "$LIB_OUT/libnode.so" 2>/dev/null || true
cp "$NODE_SRC/out/Release/libnode.a"  "$LIB_OUT/libnode.a" 2>/dev/null || true
ls -la "$LIB_OUT" | head

# ---------------------------------------------------------------------------
# 4. 编译 JNI 桥 ofm_bridge.so（链 libnode）
# ---------------------------------------------------------------------------
BRIDGE_OUT="$ROOT/app/src/main/jniLibs/arm64-v8a"
mkdir -p "$BRIDGE_OUT"

"$CXX" \
  -shared \
  -fPIC \
  -std=c++17 \
  -I"$ANDROID_NDK/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/include" \
  -I"$NODE_SRC/src" \
  -I"$NODE_SRC/deps/uv/include" \
  -I"$NODE_SRC/deps/v8/include" \
  "$ROOT/app/src/main/cpp/ofm_bridge.cpp" \
  -L"$LIB_OUT" -lnode \
  -Wl,-rpath="\$ORIGIN" \
  -o "$BRIDGE_OUT/ofm_bridge.so"

echo "==> ofm_bridge.so:"
ls -la "$BRIDGE_OUT/ofm_bridge.so"

# libnode.so 也要放进 jniLibs，运行时 dlopen 依赖它。
cp "$LIB_OUT/libnode.so" "$BRIDGE_OUT/libnode.so"

# ---------------------------------------------------------------------------
# 5. 服务文件集 -> assets/app（从上游拉取并裁剪）
# ---------------------------------------------------------------------------
SERVICE_DIR="$BUILD_DIR/ofm-service"
bash "$ROOT/fetch-service.sh" "$SERVICE_DIR"

ASSETS_DIR="$ROOT/app/src/main/assets/app"
rm -rf "$ASSETS_DIR"
mkdir -p "$ASSETS_DIR"
cp -r "$SERVICE_DIR/ofm-root" "$ASSETS_DIR/ofm-root"

echo "==> 完成。jniLibs:"; ls -la "$BRIDGE_OUT"
echo "==> assets:"; du -sh "$ASSETS_DIR"
