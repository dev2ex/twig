#!/usr/bin/env python3
"""Compare full builds and unchanged updates on one synthetic, warm-cache fixture."""

import argparse
import hashlib
import json
import platform
import re
import shutil
import sqlite3
import statistics
import subprocess
import tempfile
import time
from pathlib import Path


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--before", type=Path, required=True)
    parser.add_argument("--after", type=Path, required=True)
    parser.add_argument("--directories", type=int, default=7790)
    parser.add_argument("--files", type=int, default=83552)
    parser.add_argument("--runs", type=int, default=3)
    parser.add_argument("--temp-dir", type=Path, help="Place the fixture on a selected filesystem")
    args = parser.parse_args()
    if args.directories < 1 or args.files < 0 or args.runs < 1:
        parser.error("counts must be positive (file count may be zero)")
    before, after = args.before.resolve(), args.after.resolve()
    with tempfile.TemporaryDirectory(prefix="twig-update-benchmark-", dir=args.temp_dir) as temp:
        base = Path(temp)
        root = base / "tree"
        root.mkdir()
        for i in range(args.directories):
            folder = root / f"Series-{i:05}.2160p.WEB-DL.DDP.5.1.Atmos.DoVi.HDR.H265"
            folder.mkdir()
            count = args.files // args.directories + (i < args.files % args.directories)
            for j in range(count):
                (folder / f"Show.S02E{j:02}.Feel.Her.Love.2160p.Max.WEB-DL.DDP.5.1.Atmos.DoVi.HDR.H.265-CHDWEB.mkv").touch()
        # Let fresh directory stamps become eligible for the production reuse guard.
        time.sleep(3.2)
        output = root / "twig-index.db"

        expected_schema = None
        expected_rows = None

        def run(binary, label, full=False):
            nonlocal expected_schema, expected_rows
            started = time.perf_counter()
            command = [str(binary)] + (["--full"] if full else [])
            result = subprocess.run(command, cwd=root, check=True, capture_output=True, text=True)
            elapsed = time.perf_counter() - started
            with sqlite3.connect(output) as db:
                assert db.execute("PRAGMA integrity_check").fetchone() == ("ok",)
                assert db.execute("SELECT total_dirs,total_files,total_bytes FROM index_entries WHERE entry_key='.'").fetchone() == (args.directories, args.files, 0)
                schema = db.execute("SELECT type,name,tbl_name,sql FROM sqlite_schema WHERE name NOT LIKE 'sqlite_%' ORDER BY type,name").fetchall()
                columns = [row[1] for row in db.execute("PRAGMA table_info(index_entries)")]
                projection = ','.join(
                    "CASE WHEN entry_key='.' THEN NULL ELSE mtime_ms END" if col == 'mtime_ms' else col
                    for col in columns if col != 'listed_ms'
                )
                digest = hashlib.sha256()
                for row in db.execute(f"SELECT {projection} FROM index_entries ORDER BY entry_key,born_rev"):
                    digest.update(json.dumps(row, ensure_ascii=False).encode())
                for row in db.execute("SELECT * FROM portable_directories ORDER BY entry_key"):
                    digest.update(json.dumps(row).encode())
                row_hash = digest.hexdigest()
                if expected_schema is None:
                    expected_schema, expected_rows = schema, row_hash
                assert schema == expected_schema, 'Published schema changed'
                assert row_hash == expected_rows, 'Entry metadata, summaries or reuse hints changed'
            print(f"{label}: {elapsed:.3f}s {result.stdout.strip()}", flush=True)
            phases = {name: float(value) for name, value in re.findall(r"([a-z+]+) (\d+\.\d+)s", result.stdout)}
            return {"wall": elapsed, **phases}

        run(before, "before seed", full=True)
        old_seed = base / "old-seed.db"
        shutil.copy2(output, old_seed)
        full_times = {"before": [], "after": []}
        update_times = {"before": [], "after": []}
        for i in range(args.runs):
            # Alternate order to reduce systematic warm-cache/order bias.
            variants = [("before", before), ("after", after)]
            if i % 2:
                variants.reverse()
            for label, binary in variants:
                output.unlink()
                full_times[label].append(run(binary, f"{label} full", full=True))
            for label, binary in variants:
                shutil.copy2(old_seed, output)
                update_times[label].append(run(binary, f"{label} update"))

        def medians(times):
            return {phase: statistics.median(row[phase] for row in times)
                    for phase in times[0]}

        print(json.dumps({
            "architecture": platform.machine(),
            "fixture": {"directories": args.directories, "empty_files": args.files},
            "database_bytes": output.stat().st_size,
            "full_median_seconds": {label: medians(times) for label, times in full_times.items()},
            "update_median_seconds": {label: medians(times) for label, times in update_times.items()},
            "full_runs": full_times,
            "update_runs": update_times,
            "validation": "Exact schema and normalized entry/hint contents match; integrity and totals pass. Observation timestamps and root mtime are excluded.",
            "limits": "Synthetic local warm-cache fixture; excludes fixture creation and integrity/content checks. Not a prediction for another server.",
        }, indent=2))


if __name__ == "__main__":
    main()
