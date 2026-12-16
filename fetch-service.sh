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

# 修补 Unicode 属性正则（Node --with-intl=none 不支持 \p{...}）
# 用 Python 避免 sed 的转义问题
TEXT_MJS="$ROOT/packages/local-hub/voice/text.mjs"
if [[ -f "$TEXT_MJS" ]] && grep -q 'Extended_Pictographic' "$TEXT_MJS"; then
  echo "==> 修补 Unicode 属性正则 (text.mjs)"
  python3 -c "
import re
with open('$TEXT_MJS', 'r') as f:
    content = f.read()
# 替换 Unicode 属性正则
old = r'/[\\p{Extended_Pictographic}\\p{Emoji_Presentation}\\uFE0F\\u200D]/gu'
new = r'/[\\u{1F600}-\\u{1F64F}\\u{1F300}-\\u{1F5FF}\\u{1F680}-\\u{1F6FF}\\u{1F1E0}-\\u{1F1FF}\\u{2600}-\\u{26FF}\\u{2700}-\\u{27BF}\\u{FE00}-\\u{FE0F}\\u{200D}\\u{1F900}-\\u{1F9FF}\\u{1FA00}-\\u{1FA6F}\\u{1FA70}-\\u{1FAFF}\\u{2000}-\\u{206F}\\u{E0020}-\\u{E007F}]/gu'
content = content.replace(old, new)
with open('$TEXT_MJS', 'w') as f:
    f.write(content)
print('  ✓ Unicode regex patched')
"
fi

echo "==> 服务文件集已生成: $(du -sh "$ROOT" | cut -f1)"
