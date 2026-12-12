#!/usr/bin/env bash
# 交叉编译 Node 26 -> libnode.so (android-arm64)，编译 JNI 桥，并打进 APK assets/jniLibs。
# 在 GitHub Actions (Ubuntu) 或装有 Android NDK 的机器上运行。
set -euo pipefail

NODE_VERSION="${NODE_VERSION:-v26.13.1}"
NDK_VERSION="${NDK_VERSION:-r30}"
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
# Node 的 GYP 在 android 目标下需要 ANDROID_NDK_ROOT（不是 ANDROID_NDK）
export ANDROID_NDK_ROOT="${ANDROID_NDK_ROOT:-$ANDROID_NDK}"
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
# ⚠️ 不要设 LINK/LINK_host 为 target 编译器：GYP 用 LINK 链接 host 工具
# （如 node_js2c），设成 android clang 会把 host 工具链成 aarch64 而无法在本机跑。
# host 工具链交给 CC_host/CXX_host，GYP 会用它们生成 host 链接。
export CC_host="gcc"
export CXX_host="g++"
export AR_host="ar"

# Node 的 GYP 在 android 目标下必须从 GYP_DEFINES 里拿到 android_ndk_path，
# 否则报 "Undefined variable android_ndk_path"。这就是 Node 官方
# android_configure.py 注入的方式。
export GYP_DEFINES="target_arch=$ARCH v8_target_arch=$ARCH android_target_arch=$ARCH host_os=linux OS=android android_ndk_path=$ANDROID_NDK v8_enable_trap_handler=0"

LIB_OUT="$BUILD_DIR/libnode-$ARCH"
mkdir -p "$LIB_OUT"

# zlib 的 cpu_features.c 在 android 下引用 android_getCpuFeatures()，但 Node 的
# gyp 不链接其实现。用 getauxval 的等价 stub 满足符号解析。
CPUFEAT_O="$BUILD_DIR/cpufeatures-stub.o"
"$CC" -c -o "$CPUFEAT_O" "$ROOT/android-cpufeatures-stub.c"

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
    # LDFLAGS 把 stub 对象加进最终链接，满足 android_getCpuFeatures 符号。
    make -j"$(nproc)" LDFLAGS="$CPUFEAT_O"
    echo "==> make install (到 prefix)"
    make install LDFLAGS="$CPUFEAT_O" 2>/dev/null || true
  fi
popd

# --shared 产物位置：out/Release/libnode.so（make 后），或 prefix/lib/libnode.so（install 后）
if [[ ! -f "$LIB_OUT/lib/libnode.so" ]]; then
  mkdir -p "$LIB_OUT/lib"
  cp "$NODE_SRC/out/Release/libnode.so" "$LIB_OUT/lib/libnode.so" 2>/dev/null || true
fi
if [[ -f "$LIB_OUT/lib/libnode.so" ]]; then
  LIB_DIR="$LIB_OUT/lib"
else
  LIB_DIR="$LIB_OUT"
fi
ls -la "$LIB_DIR" | head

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
  -L"$LIB_DIR" -lnode \
  -Wl,-rpath="\$ORIGIN" \
  -o "$BRIDGE_OUT/ofm_bridge.so"

echo "==> ofm_bridge.so:"
ls -la "$BRIDGE_OUT/ofm_bridge.so"

# libnode.so 也要放进 jniLibs，运行时 dlopen 依赖它。
cp "$LIB_DIR/libnode.so" "$BRIDGE_OUT/libnode.so"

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
