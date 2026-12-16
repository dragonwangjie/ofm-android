#!/usr/bin/env bash
# 从上游仓库拉取 dsh-our-free-model 的 standalone 服务，并裁剪成最小运行文件集。
# 输出：<目标目录>/ofm-root
set -euo pipefail

UPSTREAM="${UPSTREAM:-https://github.com/Ebony-Vinyl/dsh-our-free-model.git}"
OUT_DIR="${1:-$PWD/ofm-service}"

BUILD="${BUILD_DIR:-$PWD/.build}/upstream-src"
mkdir -p "$(dirname "$BUILD")"

if [[ ! -d "$BUILD/.git" ]]; then
  echo "==> clone 上游 ($UPSTREAM, 浅克隆)"
  git clone --depth 1 "$UPSTREAM" "$BUILD"
else
  echo "==> 更新上游"
  git -C "$BUILD" fetch --depth 1 origin && git -C "$BUILD" reset --hard origin/main
fi

ROOT="$OUT_DIR/ofm-root"
rm -rf "$OUT_DIR"
mkdir -p "$ROOT/packages"

# 只复制运行时需要的目录
cp -r "$BUILD/packages/standalone"   "$ROOT/packages/standalone"
cp -r "$BUILD/packages/market-service" "$ROOT/packages/market-service"
cp -r "$BUILD/packages/plugin-sdk"    "$ROOT/packages/plugin-sdk"
cp -r "$BUILD/packages/local-hub"     "$ROOT/packages/local-hub"
cp -r "$BUILD/src"                    "$ROOT/src"

# 剔除 win32 桌面引擎分片（安卓用不到，42MB）
rm -rf "$ROOT/src/engine-parts"

# 剔除测试与文档
find "$ROOT" -type d -name tests -prune -exec rm -rf {} +
find "$ROOT" -type d -name test-fixtures -prune -exec rm -rf {} +
find "$ROOT" -type f \( -name '*.test.mjs' -o -name '*.spec.mjs' \) -delete

# 修补所有 Unicode 属性正则（Node --with-intl=none 不支持 \p{...}）
# 使用全面的 Python 脚本替换所有 \p{...} 为等效的 Unicode 码点范围
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
if [[ -f "$SCRIPT_DIR/patch_unicode_regex.py" ]]; then
  echo "==> 修补 Unicode 属性正则..."
  python3 "$SCRIPT_DIR/patch_unicode_regex.py" "$ROOT"
else
  echo "WARNING: patch_unicode_regex.py not found, skipping Unicode regex patch"
fi

echo "==> 服务文件集已生成: $(du -sh "$ROOT" | cut -f1)"
