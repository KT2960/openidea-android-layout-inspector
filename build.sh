#!/usr/bin/env bash
# Builds bridge/bridge.jar, web/, dist/plugin.wasm and the .oiplugin package.
# Usage:
#   bash build.sh                                  # unsigned local test package
#   bash build.sh --key path/to/key --publisher ID # signed package for release
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
cd "$here"

key=""
publisher="${OPENIDEA_PUBLISHER:-kt2960}"
while [ $# -gt 0 ]; do
  case "$1" in
    --key) key="$2"; shift 2 ;;
    --publisher) publisher="$2"; shift 2 ;;
    *) echo "unknown argument: $1" >&2; exit 2 ;;
  esac
done

echo "==> 1/4 Java protocol bridge (Android Studio not required)"
bash bridge/build.sh

echo "==> 2/4 Web views (web-src -> web/)"
pnpm --dir web-src install --frozen-lockfile --ignore-workspace --silent
pnpm --dir web-src run build
node --test web-src/src/model.test.ts web-src/src/snapshotFile.test.ts

echo "==> 3/4 Rust WASM component (OpenIDEA SDK v0.1.63 / plugin API 1.26)"
cargo test --locked
cargo build --locked --release --target wasm32-wasip2
mkdir -p dist
cp target/wasm32-wasip2/release/openidea_android_layout_inspector.wasm dist/plugin.wasm

echo "==> 4/4 openidea-plugin check and pack"
if ! command -v openidea-plugin >/dev/null 2>&1; then
  echo "openidea-plugin CLI not on PATH; dist/plugin.wasm and web/ are built."
  exit 0
fi
openidea-plugin check .
id="$(sed -n 's/^id = "\([^"]*\)"$/\1/p' plugin.toml | head -n 1)"
version="$(sed -n 's/^version = "\([^"]*\)"$/\1/p' plugin.toml | head -n 1)"
pkg="dist/$id-$version.oiplugin"
if [ -n "$key" ]; then
  openidea-plugin pack . --key "$key" --publisher "$publisher" --out "$pkg"
else
  openidea-plugin pack . --out "$pkg"
fi
openidea-plugin check "$pkg"
echo "Built $pkg"
