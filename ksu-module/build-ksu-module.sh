#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
APK_PATH="${1:-$SCRIPT_DIR/../android-app/app/release/app-release.apk}"
OUT_ZIP="${2:-$SCRIPT_DIR/renkei-privapp-ksu.zip}"

if [ ! -f "$APK_PATH" ]; then
  echo "Error: Signed APK not found at $APK_PATH" >&2
  echo "Usage: $0 [path/to/signed-app-release.apk] [output.zip]" >&2
  exit 1
fi

STAGING_DIR="$(mktemp -d)"
trap 'rm -rf "$STAGING_DIR"' EXIT

mkdir -p "$STAGING_DIR/system/priv-app/RenKei"
mkdir -p "$STAGING_DIR/system/etc/permissions"

cp "$SCRIPT_DIR/module.prop" "$STAGING_DIR/module.prop"
cp "$SCRIPT_DIR/customize.sh" "$STAGING_DIR/customize.sh"
cp "$SCRIPT_DIR/system/etc/permissions/privapp-permissions-renkei.xml" \
  "$STAGING_DIR/system/etc/permissions/privapp-permissions-renkei.xml"
cp "$APK_PATH" "$STAGING_DIR/system/priv-app/RenKei/RenKei.apk"

rm -f "$OUT_ZIP"
(cd "$STAGING_DIR" && zip -qr "$OUT_ZIP" .)
echo "Built KernelSU module: $OUT_ZIP"
