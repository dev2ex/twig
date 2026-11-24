# Incremental update comparison

`compare_updates.py` creates a temporary tree with long media-style paths, waits
for reusable directory timestamps, and alternates full builds and unchanged
updates between two binaries using the current schema-10 `.twigindex.db` format.
Each binary seeds its own update database. The script verifies SQLite integrity,
exact totals, the three-table schema, normalized directory summaries/reuse hints
and file metadata. Row IDs and observation times are excluded from comparison.

```sh
python3 benchmarks/compare_updates.py \
  --before /path/to/schema-10/twig-index \
  --after target/release/twig-index
```

Defaults: 7,790 directories, 83,552 empty regular files and three runs per variant.
Use `--temp-dir` to choose a filesystem and `--directories`, `--files`, `--runs`
to change the fixture. Both binaries must use the current format; this script
does not convert or compare old snapshot databases. Fixture setup and integrity
checks are excluded from timings. Results describe warm-cache local metadata
work, not expected wall time on another server or filesystem.
