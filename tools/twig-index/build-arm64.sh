#!/usr/bin/env bash
# Cross-compile twig-index for ARM64 Linux servers.
#
# The result is a statically linked musl executable that runs on any ARM64
# Linux server without a matching glibc.
#
# Requirements:
#   rustup target add aarch64-unknown-linux-musl
#   cargo install cargo-zigbuild
#   zig            (Arch: pacman -S zig)
set -euo pipefail

cd "$(dirname "$0")"

target=aarch64-unknown-linux-musl
out=target/dist/twig-index-linux-arm64

command -v zig >/dev/null || {
  echo "zig is required (Arch: pacman -S zig)" >&2
  exit 1
}
cargo zigbuild --release --locked --target "$target"

mkdir -p target/dist
cp "target/$target/release/twig-index" "$out"
(cd target/dist && sha256sum twig-index-linux-arm64 > twig-index-linux-arm64.sha256)

echo "built $out"
