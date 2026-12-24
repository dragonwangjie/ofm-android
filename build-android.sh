#!/usr/bin/env bash
# 交叉编译 Node 26 for android-arm64，产出可作为可执行文件的 libnode.so，
# 放进 jniLibs/arm64-v8a/，并布置服务文件集到 assets。
#
# 核心思路（来自 android-code-ide 的验证方案）：
#   Android 的 W^X 策略禁止 app 在 data 目录 exec() ELF，但 nativeLibraryDir
#   （/data/app/<pkg>/lib/arm64/）里的 lib*.so 有执行权限。把编译出的 node
#   可执行文件改名为 libnode.so 放进 jniLibs，app 就能直接 exec 它。
#   因此不需要 JNI 桥 / 嵌入式 libnode。
set -euo pipefail

NODE_VERSION="${NODE_VERSION:-v26.13.1}"
ANDROID_API="${ANDROID_API:-29}"
TARGET_TRIPLE="${TARGET_TRIPLE:-aarch64-linux-android}"
JOBS="${JOBS:-$(nproc)}"

ROOT="$(cd "$(dirname "$0")" && pwd)"
BUILD_DIR="${BUILD_DIR:-$ROOT/.build}"
WORK="$BUILD_DIR/work"
mkdir -p "$WORK"

# ---------------------------------------------------------------------------
# 0. 工具检查
# ---------------------------------------------------------------------------
command -v curl >/dev/null || { echo "缺少 curl"; exit 1; }
command -v unzip >/dev/null || { echo "缺少 unzip"; exit 1; }
command -v make >/dev/null || { echo "缺少 make"; exit 1; }
command -v readelf >/dev/null || { echo "缺少 readelf (binutils)"; exit 1; }

# Python：node configure 拒绝 3.14+，需要 3.10-3.13
PYTHON=""
for p in python3.13 python3.12 python3.11 python3.10 python3; do
  command -v "$p" >/dev/null && PYTHON="$(command -v "$p")" && break
done
[ -n "$PYTHON" ] || { echo "error: 需要 python3.10-3.13" >&2; exit 1; }
echo "==> python: $PYTHON"

# NDK
if [[ -z "${ANDROID_NDK:-}" ]]; then
  echo "请设置 ANDROID_NDK 指向 Android NDK 根目录"; exit 1
fi
TOOLCHAIN="$ANDROID_NDK/toolchains/llvm/prebuilt/linux-x86_64"
[ -x "$TOOLCHAIN/bin/aarch64-linux-android${ANDROID_API}-clang" ] \
  || { echo "error: 缺少 aarch64-linux-android${ANDROID_API}-clang" >&2; exit 1; }

# ---------------------------------------------------------------------------
# 1. 下载 Node 源码
# ---------------------------------------------------------------------------
NODE_SRC="$WORK/node-$NODE_VERSION"
if [[ ! -d "$NODE_SRC" ]]; then
  echo "==> 下载 Node $NODE_VERSION"
  curl -fsSL "https://nodejs.org/dist/$NODE_VERSION/node-$NODE_VERSION.tar.gz" -o "$WORK/node.tgz"
  tar xzf "$WORK/node.tgz" -C "$WORK"
  rm -f "$WORK/node.tgz"
fi
cd "$NODE_SRC"

# ---------------------------------------------------------------------------
# 2. Patch：禁用 V8 trap handler（修 host mksnapshot 链接失败）
# ---------------------------------------------------------------------------
# x64 host 面向 arm64 target 时 V8_TRAP_HANDLER_SUPPORTED 被自动置 true，
# 但 trap-handler 源文件因 OS=android 被排除 → 链接缺 TryHandleSignal /
# RegisterDefaultTrapHandler / v8_internal_simulator_ProbeMemory。
TRAP_H="deps/v8/src/trap-handler/trap-handler.h"
if ! grep -q "OFM_TRAP_HANDLER_DISABLED" "$TRAP_H"; then
  echo "==> 禁用 V8 trap handler"
  "$PYTHON" - "$TRAP_H" <<'PY'
import sys
p = sys.argv[1]
s = open(p).read()
start = s.index("// X64 on Linux, Windows, MacOS, FreeBSD.")
guard = s.index("#if V8_OS_ANDROID && V8_TRAP_HANDLER_SUPPORTED")
end = s.rindex("#endif", start, guard) + len("#endif")
s = s[:start] + (
    "// OFM_TRAP_HANDLER_DISABLED — see build-android.sh\n"
    "#define V8_TRAP_HANDLER_SUPPORTED false"
) + s[end:]
open(p, "w").write(s)
PY
  grep -q "OFM_TRAP_HANDLER_DISABLED" "$TRAP_H" \
    || { echo "error: trap-handler patch 未生效" >&2; exit 1; }
fi

# ---------------------------------------------------------------------------
# 3. Patch：zlib 用 getauxval 而不是 NDK cpufeatures
# ---------------------------------------------------------------------------
# ARMV8_OS_ANDROID 让 zlib 调 android_getCpuFeatures()（NDK 符号未链接）。
# 改成 ARMV8_OS_LINUX 走 getauxval(AT_HWCAP)，bionic 自 API18 提供。
ZLIB_GYP="deps/zlib/zlib.gyp"
if grep -q "ARMV8_OS_ANDROID" "$ZLIB_GYP"; then
  echo "==> zlib: ARMV8_OS_ANDROID -> ARMV8_OS_LINUX"
  sed -i "s/'ARMV8_OS_ANDROID'/'ARMV8_OS_LINUX'/g" "$ZLIB_GYP"
fi

# ---------------------------------------------------------------------------
# 4. Patch：host 工具链（torque/mksnapshot 必须用 host gcc 编译）
# ---------------------------------------------------------------------------
export CC_host="${CC_host:-gcc}"
export CXX_host="${CXX_host:-g++}"
export LINK_host="${LINK_host:-g++}"
export AR_host="${AR_host:-ar}"
echo "==> host toolchain: CC_host=$CC_host CXX_host=$CXX_host"

# ---------------------------------------------------------------------------
# 5. configure + make
# ---------------------------------------------------------------------------
# 手动复刻 android_configure.py 的设置（CC/CXX/NDK、GYP_DEFINES 含 android_ndk_path）。
# 用 --with-intl=full-icu：服务代码的正则依赖 \p{...}（Unicode 属性），
# 需要 ICU 的完整数据；small-icu/none 不支持，system-icu 依赖系统 libicu
# 可能版本不匹配。full-icu 静态编 ICU，最稳。
if [[ ! -f config.gypi ]] || ! grep -q "full-icu" config.gypi; then
  export CC="$TOOLCHAIN/bin/aarch64-linux-android${ANDROID_API}-clang"
  export CXX="$TOOLCHAIN/bin/aarch64-linux-android${ANDROID_API}-clang++"
  export AR="$TOOLCHAIN/bin/llvm-ar"
  export GYP_DEFINES="target_arch=arm64 v8_target_arch=arm64 android_target_arch=arm64 host_os=linux OS=android android_ndk_path=$ANDROID_NDK"
  # 静态链 libc++：node 运行时不依赖 libc++_shared.so（app 沙箱里 linker 可能
  # 找不到外部 .so，导致 exec 成功但立即退出码 1 无输出）。android-code-ide
  # 的验证方案就是这么做的。
  export LDFLAGS="-static-libstdc++ ${LDFLAGS:-}"
  echo "==> configure for android-$ANDROID_API/arm64"
  # ⚠️ 不要 --shared：我们要编译完整的 node 可执行文件，改名成 libnode.so 以
  # 获得 exec 权限；--shared 产出的是真共享库，无法 exec。
  # --v8-disable-temporal-support：Node 的 Rust crates（Temporal/ICU4X）在交叉
  # 编译时不区分 host/target，Linux 上 cargo 编 x86_64 会被链进 arm64，架构不兼容。
  # 禁用 Temporal 即绕开 Rust 组件（Termux 的 nodejs 也这么编）。
  "$PYTHON" configure \
    --dest-cpu=arm64 \
    --dest-os=android \
    --openssl-no-asm \
    --cross-compiling \
    --with-intl=full-icu \
    --v8-disable-temporal-support
  # 快速失败：host_arch 不应是 arm64（说明 CC_host 没生效）
  if grep -q "'host_arch': 'arm64'" config.gypi; then
    echo "error: configure 记录 host_arch=arm64；CC_host 未生效" >&2
    exit 1
  fi
fi

echo "==> make -j$JOBS（耗时长）"
make -j"$JOBS" LDFLAGS="-static-libstdc++ ${LDFLAGS:-}"

# ---------------------------------------------------------------------------
# 6. 产出 libnode.so（node 可执行文件改名）
# ---------------------------------------------------------------------------
BIN="$NODE_SRC/out/Release/node"
[ -f "$BIN" ] || { echo "error: 未产出 $BIN" >&2; exit 1; }

BRIDGE_OUT="$ROOT/app/src/main/jniLibs/arm64-v8a"
mkdir -p "$BRIDGE_OUT"
install -Dm755 "$BIN" "$BRIDGE_OUT/libnode.so"
"$TOOLCHAIN/bin/llvm-strip" "$BRIDGE_OUT/libnode.so" || true

# libnode.so 动态链接 libc++_shared.so；系统自带的版本可能与 NDK r30 不匹配，
# 把 NDK 的 libc++_shared.so 也打包进 jniLibs，启动时经 LD_LIBRARY_PATH 命中。
CPP_SHARED="$TOOLCHAIN/sysroot/usr/lib/${TARGET_TRIPLE}/libc++_shared.so"
if [[ -f "$CPP_SHARED" ]]; then
  echo "==> 附带 NDK libc++_shared.so"
  cp "$CPP_SHARED" "$BRIDGE_OUT/libc++_shared.so"
else
  echo "==> 未找到 NDK libc++_shared.so（可能系统版本够用）"
fi

# 验证：必须是 Android (Bionic) 链接，不能是 glibc
if readelf -l "$BRIDGE_OUT/libnode.so" 2>/dev/null | grep -q "ld-linux-aarch64"; then
  echo "error: 产物请求 glibc loader，无法在安卓运行" >&2; exit 1
fi
echo "==> libnode.so:"
readelf -h "$BRIDGE_OUT/libnode.so" | grep -E "Class|Machine"
ls -la "$BRIDGE_OUT/libnode.so"

# ---------------------------------------------------------------------------
# 7. 服务文件集 -> assets/app
# ---------------------------------------------------------------------------
SERVICE_DIR="$BUILD_DIR/ofm-service"
bash "$ROOT/fetch-service.sh" "$SERVICE_DIR"

ASSETS_DIR="$ROOT/app/src/main/assets/app"
rm -rf "$ASSETS_DIR"
mkdir -p "$ASSETS_DIR"
cp -r "$SERVICE_DIR/ofm-root" "$ASSETS_DIR/ofm-root"

echo "==> 完成。jniLibs:"; ls -la "$BRIDGE_OUT"
echo "==> assets:"; du -sh "$ASSETS_DIR"
