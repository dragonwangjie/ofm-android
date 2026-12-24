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

# 不再修补 Unicode 属性正则：patch 脚本把 \p{...} 换成 \u{...} 范围，
# 而 \u{} 在此 node/V8 的正则引擎里会报 "Lone quantifier brackets"。
# 改为 node 用带 ICU 的 intl 配置（system-icu），原生支持 \p{...}。

echo "==> 服务文件集已生成: $(du -sh "$ROOT" | cut -f1)"
