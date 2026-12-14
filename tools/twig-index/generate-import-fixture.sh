#!/usr/bin/env bash
# Refresh the small Rust-generated sample used by Android JVM tests.
set -euo pipefail
cd "$(dirname "$0")"
root=$(mktemp -d)
trap 'rm -rf -- "$root"' EXIT
mkdir -p "$root/Series/empty"
printf '1234567' > "$root/fresh"
printf '12345678901' > "$root/Series/电影_%'a.mkv"
ln -s missing "$root/broken"
cargo run --quiet --locked -- "$root"
dest=../../app/src/test/resources
mkdir -p "$dest"
gzip -nc "$root/.twigindex.db" > "$dest/twig-index.db.gz"
