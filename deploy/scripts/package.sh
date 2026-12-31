#!/usr/bin/env bash
# 生成可交付的 V1.1 部署包（压缩版验收 §七 第 6 项）。
#
# 为什么需要它：交付给运维的应该是"能直接起"的一组文件，而不是"去仓库里找那几样"。
# 本脚本只做**打包**，不改任何代码；每次产出带版本号、提交号、构建时间的清单，
# 便于事后核对"跑的是哪一版"。
#
# 用法：
#   bash deploy/scripts/package.sh [--out dist]
# 产物：
#   dist/dataark-etl-<version>-<shortsha>.tar.gz
#   dist/dataark-etl-<version>-<shortsha>.tar.gz.sha256
set -euo pipefail
export PYTHONUTF8=1 PYTHONIOENCODING=utf-8

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
OUT_DIR="${1:-$ROOT_DIR/dist}"
VERSION="$(grep -oE '"version"[[:space:]]*:[[:space:]]*"[^"]+"' "$ROOT_DIR/frontend/package.json" 2>/dev/null \
  | head -1 | sed -E 's/.*"([^"]+)"$/\1/' || true)"
VERSION="${VERSION:-0.3.0}"
SHA="$(git -C "$ROOT_DIR" rev-parse --short HEAD 2>/dev/null || echo unknown)"
BUILD_TIME="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
NAME="dataark-etl-${VERSION}-${SHA}"

JAR="$ROOT_DIR/backend/dataark-server/target/dataark-server.jar"
DIST="$ROOT_DIR/frontend/dist"

[[ -f "$JAR" ]] || { echo "缺少后端产物：$JAR（先跑 mvn -o -B -f backend/pom.xml -pl dataark-server -am package -DskipTests）" >&2; exit 1; }
[[ -d "$DIST" ]] || { echo "缺少前端产物：$DIST（先跑 pnpm build）" >&2; exit 1; }

STAGE="$(mktemp -d)"
trap 'rm -rf "$STAGE"' EXIT
PKG="$STAGE/$NAME"
mkdir -p "$PKG"/{backend,frontend,deploy,docs,tests}

cp "$JAR" "$PKG/backend/dataark-server.jar"
cp -r "$DIST"/. "$PKG/frontend/"
cp -r "$ROOT_DIR/deploy"/. "$PKG/deploy/"
for doc in ETL-RELEASE-READINESS.md ETL-NEXT-PLAN.md ETL-G-GATE.md SOAK-14H-REPORT.md S1-LIFECYCLE-REPORT.md \
           PROACTIVE-RISK-VERIFICATION.md S2-MEMORY-ANALYSIS.md ETL-V1.1-ACCEPTANCE-SUMMARY.md \
           DEVELOPMENT-PROGRESS.md ETL-HANDOFF.md UI-GUIDELINES.md RELEASE-VERIFICATION.md; do
  [[ -f "$ROOT_DIR/docs/$doc" ]] && cp "$ROOT_DIR/docs/$doc" "$PKG/docs/"
done
mkdir -p "$PKG/docs/evidence"
cp -r "$ROOT_DIR/docs/evidence"/. "$PKG/docs/evidence/" 2>/dev/null || true
cp -r "$ROOT_DIR/tests/etl-soak" "$PKG/tests/" 2>/dev/null || true
cp -r "$ROOT_DIR/tests/etl-g-gate" "$PKG/tests/" 2>/dev/null || true
cp -r "$ROOT_DIR/tests/release" "$PKG/tests/" 2>/dev/null || true
cp -r "$ROOT_DIR/tests/smoke" "$PKG/tests/" 2>/dev/null || true
cp "$ROOT_DIR/tests/etl-s1-cluster/soak-analyze.py" "$PKG/tests/" 2>/dev/null || true

# 源码目录里的 Python 缓存不进交付包；它们是本机产物，不是发布内容。
find "$PKG/tests" -type d -name '__pycache__' -prune -exec rm -rf {} + 2>/dev/null || true

cat > "$PKG/BUILD-INFO.txt" <<EOF
包名             : $NAME
版本             : $VERSION
提交             : $(git -C "$ROOT_DIR" rev-parse HEAD 2>/dev/null || echo unknown)
分支             : $(git -C "$ROOT_DIR" rev-parse --abbrev-ref HEAD 2>/dev/null || echo unknown)
构建时间(UTC)    : $BUILD_TIME
后端产物         : backend/dataark-server.jar ($(wc -c < "$JAR") bytes, sha256=$(sha256sum "$JAR" | awk '{print $1}'))
前端产物         : frontend/ (入口 index.html)
验收结论         : 见 docs/ETL-RELEASE-READINESS.md（五级分类）
生产开关         : dataark.etl.enabled 必须保持 false，由发布负责人确认后开启
EOF

mkdir -p "$OUT_DIR"
OUT_FILE="$OUT_DIR/$NAME.tar.gz"
tar -czf "$OUT_FILE" -C "$STAGE" "$NAME"
sha256sum "$OUT_FILE" > "$OUT_FILE.sha256"

echo "部署包：$OUT_FILE"
echo "校验和：$(cat "$OUT_FILE.sha256")"
echo "体积  ：$(du -m "$OUT_FILE" | awk '{print $1}') MiB"
echo "内容  ："
tar -tzf "$OUT_FILE" | sed -n '1,24p'
echo "  ... 共 $(tar -tzf "$OUT_FILE" | wc -l) 个文件"
