# Incremental update comparison

`compare_updates.py` creates a temporary tree with long media-style paths, waits
for directory timestamps to become reusable, and seeds an index with the older
binary. It alternates binary order across runs, comparing fresh full builds and
unchanged updates restored from the same seed database. After every run it checks
SQLite integrity, exact totals, the published schema, and normalized entry/reuse-hint
contents. Observation timestamps and the root modification time are excluded.
Fixture setup and integrity checks are excluded from timings.

```sh
python3 benchmarks/compare_updates.py \
  --before /path/to/previous/twig-index \
  --after target/release/twig-index
```

Defaults: 7,790 direct child directories, 83,552 empty regular files, three full
builds and three update runs per binary. Use `--temp-dir /path/on/disk` to select
the fixture filesystem. `--directories`, `--files` and `--runs` adjust these counts.
This requires space for the generated database, two seed copies, SQLite's update
journal and the atomic replacement database. The temporary tree is removed on exit.

## Local comparison, 2026-11-17

Native x86_64 release binaries, local `/tmp` tmpfs, warm caches, default fixture.
The resulting database was 143,085,568 bytes. Every update reused 7,790 listings.

| Operation | Seconds |
| --- | ---: |
| Previous implementation: full scan | 0.724 |
| Previous implementation: unchanged update, median of 3 | 0.944 |
| Current implementation: first update of old index | 0.349 |
| Current implementation: unchanged update, median of 3 | 0.404 |

The previous implementation avoided regular-file stats but fetched every retained
entry into Rust and reinserted every row and index. The current implementation
copies the prior SQLite snapshot, retains unchanged file and directory rows,
visits directory/symlink entries, and updates only changed listings and summaries.
It adds a partial index for these directory/symlink queries to older compatible
databases on the first update.

The measured update speedup was about 2.34 times. This isolates a synthetic local
case; it does not predict wall-clock time on an ARM server, mechanical disk or
network mount. Files contain no data because the scanner reads metadata only.

## Directory descriptor comparison, 2026-11-17

The next change retains SQLite and the exact schema, but opens known directories
relative to their parent's descriptor. Descriptor metadata replaces a preceding
path lookup; cached listings skip `read_dir` construction and the final metadata
recheck. Newly enumerated listings still receive a final descriptor check.

Repeat the command above with the prior direct-update binary as `--before` and
the descriptor-update binary as `--after`. On the same default warm-cache fixture:

| Unchanged update | Seconds |
| --- | ---: |
| Before, three runs | 0.478, 0.380, 0.378 |
| After, three runs | 0.358, 0.361, 0.353 |
| Median | 0.380 → 0.358 (about 6% less time) |

A separate `strace -c -e trace=openat,close,fstat,newfstatat,statx,getdents64`
comparison used 100 root child directories, each with one subdirectory containing
10 empty files (200 directories and 1,000 files). Both binaries started from the
same database seed and reused all 200 directories. Counts cover the whole process,
including SQLite and runtime setup:

| System call | Before | After |
| --- | ---: | ---: |
| `statx` | 402 | 202 |
| `fstat` | 219 | 19 |
| `newfstatat` | 32 | 32 |
| `openat` | 216 | 217 |
| `close` | 216 | 217 |
| `getdents64` | 2 | 2 |

The change removes two metadata calls per reused directory. On this Linux Rust
build, descriptor metadata is obtained through `statx`; the old `read_dir`
construction also performed an internal `fstat`. The old implementation already
avoided reading cached directory contents, so `getdents64` does not decrease.
SQLite integrity and exact totals passed for both outputs. These measurements
confirm fewer metadata calls, but do not predict speedup on the ARM server or
identify how the remaining runtime is divided between database and filesystem work.

## SQL work reduction, 2026-11-17

The generator retains SQLite, schema version 3 and all published indexes. Fresh
builds defer the four secondary entry indexes until the rows are populated.
Traversal accumulates recursive and direct summaries in Rust instead of running
per-directory SQL aggregates. Fresh builds skip deletion/pruning and visited-row
writes needed only for old database updates. Signature checks and hint writes
reuse prepared statements. Durability and the database-copy publication strategy
are unchanged.

Native x86_64 release binaries, default fixture, three alternating runs per binary.
The baseline is the version with separate filesystem/SQL timing, before these SQL
changes. Both local fixtures use warm caches; fixture creation, validation and
seed restoration are excluded from timing. The final implementation was also
checked on local NVMe/ext4 rather than only `/tmp` tmpfs:

| Operation | Before median | After median | Time reduction |
| --- | ---: | ---: | ---: |
| tmpfs full build | 0.820 s | 0.617 s | 25% |
| tmpfs unchanged update | 0.353 s | 0.302 s | 15% |
| NVMe/ext4 full build | 1.134 s | 0.775 s | 32% |
| NVMe/ext4 unchanged update | 0.300 s | 0.247 s | 18% |
| NVMe/ext4 full-build SQL | 0.821 s | 0.476 s | 42% |
| NVMe/ext4 update SQL | 0.136 s | 0.085 s | 38% |

Reproduce the disk comparison with:

```sh
python3 benchmarks/compare_updates.py \
  --before /path/to/before-sql-optimization \
  --after target/release/twig-index \
  --temp-dir /path/on/local-disk
```

The ext4 update still spends about 0.116 s copying the old database. The copy
preserves the old published inode until a successful replacement, including for
already-open readers. Eliminating it requires changing that publication behavior;
it is not part of this comparison.

A separate larger-page-cache trial (16 MiB writer / 8 MiB reader) did not improve
the tmpfs measurements and was reverted. No cache-budget increase is shipped.
Schema and normalized row/hint contents matched across full and incremental runs.
A changed-tree comparison also matched the baseline against native and emulated
ARM64 binaries after subtree deletion, directory/file/link type changes, unreadable
directories and in-place file modifications, including a subsequent full refresh.
These local measurements do not predict speedup on the user's ARM server, and
QEMU is used only for correctness checks, not performance claims.

## In-place incremental updates, 2026-11-17

The next change eliminates the full database copy on compatible incremental
updates. A single writer uses `BEGIN IMMEDIATE`, DELETE rollback journaling and
FULL synchronous durability. Directory/link metadata and reuse hints are frozen
in a connection-local TEMP table before any persistent row changes. Regular file
rows remain in place. First/full builds retain temporary-file replacement.

Native x86_64 on local NVMe/ext4, default fixture, three alternating runs per binary:

| Operation | Before median | After median |
| --- | ---: | ---: |
| Full build | 0.777 s | 0.779 s |
| Unchanged update | 0.238 s | 0.149 s |
| Update setup | 0.001 s | 0.049 s |
| Update full database copy | 0.113 s | Removed |
| Update SQL | 0.080 s | 0.057 s |

Total unchanged-update time fell by about 37%. The new setup time includes the
compact TEMP-table snapshot; its SQL is no longer in the traversal SQL phase.
Comparing just the traversal SQL column would therefore overstate SQL savings.
The published schema and normalized entry/hint contents match exactly, and all
integrity/total checks pass. Reproduce with the comparison script and the previous
SQL-optimized binary as `--before`. Local warm-cache times are not ARM predictions.

Failure validation checks rollback after changed listings, retention of the database
inode, visibility through an idle existing reader, and protection of an external
database reached through an output symlink. A separate interruption experiment
created 1,500 directories with 15,000 long-named files, then added a file in each
directory and killed the updater after its rollback journal exceeded 3 MB with a
nonzero journal header. The process exited on SIGKILL. SQLite's next writable open
recovered all pre-update entries, hints, metadata, state and attempt records, and
`integrity_check` passed. Readers and concurrent rebuild limitations are documented
in the generator README.
