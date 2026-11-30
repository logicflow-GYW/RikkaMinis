#!/usr/bin/env bash
# Prepare Android sandbox files from the checked-out rootfs and the same
# PRoot source builder used by CI. Do not put a Termux package in jniLibs:
# the executable and the standalone loader must be built as a matching set.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
ASSETS_DIR="$PROJECT_ROOT/src/android/app/src/main/assets"
JNILIBS_DIR="$PROJECT_ROOT/src/android/app/src/main/jniLibs/arm64-v8a"

if [[ ! -s "$ASSETS_DIR/alpine-minirootfs.tar" && ! -s "$ASSETS_DIR/alpine-minirootfs.tar.gz" ]]; then
    echo 'Missing bundled Alpine rootfs; restore it from the project checkout.' >&2
    exit 1
fi

bash "$PROJECT_ROOT/deps/build_proot.sh"
for binary in libproot.so libproot-loader.so; do
    if [[ ! -s "$JNILIBS_DIR/$binary" || ! -x "$JNILIBS_DIR/$binary" ]]; then
        echo "Missing executable: $JNILIBS_DIR/$binary" >&2
        exit 1
    fi
done
if [[ -e "$ASSETS_DIR/proot-aarch64" || -L "$ASSETS_DIR/proot-aarch64" ]]; then
    echo 'Retired assets/proot-aarch64 is still present.' >&2
    exit 1
fi
printf 'Sandbox ready: %s\n' "$JNILIBS_DIR"
