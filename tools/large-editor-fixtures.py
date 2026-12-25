#!/usr/bin/env python3
"""Generate disposable, bounded-memory fixtures for native large-file editor device checks."""
import argparse
import hashlib
import json
from pathlib import Path


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    parser.add_argument("--size-mib", type=int, default=64)
    args = parser.parse_args()
    if not 1 <= args.size_mib <= 16384:
        parser.error("--size-mib must be between 1 and 16384")
    args.directory.mkdir(parents=True, exist_ok=True)
    names = ["unicode.txt", "utf16le.txt", "single-line.xml", "huge-line.txt", "large-log.txt", "manifest.json"]
    existing = [name for name in names if (args.directory / name).exists()]
    if existing:
        parser.error("Refusing to overwrite existing fixtures: " + ", ".join(existing))
    text = "head=ORIGINAL\r\n中文 😀 é مرحبا\r\n" * 2000 + "tail=ORIGINAL\r\n"
    (args.directory / "unicode.txt").write_bytes(b"\xef\xbb\xbf" + text.encode("utf-8"))
    (args.directory / "utf16le.txt").write_bytes(b"\xff\xfe" + text.encode("utf-16-le"))
    (args.directory / "single-line.xml").write_bytes(b"<root>" + b'<item key="value"/>' * 5000 + b"</root>")
    with (args.directory / "huge-line.txt").open("wb") as out:
        for _ in range(16):
            out.write(b"x" * (1024 * 1024))
        out.write(b"\nTAIL\n")
    line = "2026-11-12 head=ORIGINAL 中文 😀 value=1234567890\r\n".encode("utf-8")
    block = line * 4096
    remaining = args.size_mib * 1024 * 1024
    with (args.directory / "large-log.txt").open("wb") as out:
        while remaining >= len(block):
            out.write(block)
            remaining -= len(block)
        # Keep the last write at a complete UTF-8/CRLF record boundary.
        out.write(line * (remaining // len(line)))
        out.write(b"tail=ORIGINAL\r\n")
    manifest = {}
    for name in names[:-1]:
        path = args.directory / name
        digest = hashlib.sha256()
        with path.open("rb") as source:
            for chunk in iter(lambda: source.read(1024 * 1024), b""):
                digest.update(chunk)
        manifest[name] = {"bytes": path.stat().st_size, "sha256": digest.hexdigest()}
    (args.directory / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n")
    print(f"Created fixtures in {args.directory}; originals and checksums are in manifest.json")


if __name__ == "__main__":
    main()
