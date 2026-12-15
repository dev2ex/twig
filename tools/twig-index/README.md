# twig-index

A standalone Rust CLI for servers. Scan a directory and generate `.twigindex.db`
inside it. SQLite is bundled; no Android SDK, JVM, database service or installed
SQLite CLI is required.

## Build and run

```sh
cargo build --release --locked
./target/release/twig-index                   # Current directory
./target/release/twig-index /srv/media        # /srv/media/.twigindex.db
./target/release/twig-index --full /srv/media # Refresh every file's metadata
./target/release/twig-index -- ./-data
```

The executable must match the server's CPU and libc. ARM64 Linux builds can use
`aarch64-unknown-linux-musl` for a statically linked executable.

### Cross-compile for ARM64

```sh
tools/twig-index/build-arm64.sh
```

The script needs the Rust target (`rustup target add aarch64-unknown-linux-musl`),
`cargo-zigbuild` (`cargo install cargo-zigbuild`) and `zig` (Arch:
`pacman -S zig`). It writes `tools/twig-index/target/dist/twig-index-linux-arm64`
plus its `.sha256` file.

```cron
0 3 * * * /usr/local/bin/twig-index /srv/media
```

Default updates retain unchanged file metadata and check each directory. `--full`
performs a fresh traversal and replaces the database after successful completion.
The root needs read/search/write access. Unreadable, missing or stale descendants
are skipped with warnings. Skipped entry metadata errors do not mark the root record
incomplete; their parent directory is listed again on the next update. A listing
that stops early or a directory that changes during scanning remains incomplete.
Fatal traversal/database errors preserve the previous
published database and return exit status 1. Invalid arguments return 2.

## Inspect an existing index

```sh
twig-index query mkv --db /srv/media/.twigindex.db --path /Movies --min-size 1073741824
twig-index du /Movies --db /srv/media/.twigindex.db
twig-index browse /Movies --db /srv/media/.twigindex.db
```

These commands open a portable index read-only and default to `.twigindex.db` in
the current directory. Paths inside an index start at its virtual `/`.
The indexed filesystem can be offline. To scan a relative directory named
`query`, `du` or `browse`, pass it after `--` or prefix it with `./`.

- `query` matches literal text in filenames, ignoring ASCII case. It prints up
  to 100 matches by default in descending size order. Use `--limit` to change
  the cap. Output columns are human-readable size, UTC modification time
  (`YYYY-MM-DD HH:MM:SS`) and virtual path. Inclusive size and time bounds use
  bytes and Unix milliseconds, respectively.
- `du` opens an interactive space-usage view sorted by size. It shows directory
  totals, file sizes and each entry's share of the current directory. Open a
  directory to see its breakdown. With redirected input or output, or with
  `--summary` or `--depth N`, it prints recursive bytes, files, directories
  and virtual path. Depth defaults to 1. Totals reflect the last scan's coverage.
- `browse` shows the parent, current directory and a preview of the selected
  directory or file metadata. It switches to a compact list in narrow terminals.
  With redirected input or output it accepts line commands such as row numbers,
  `n`, `p`, `u`, `/text` and `q`.

In either interactive view, use the arrows or `h/j/k/l` to navigate,
`Page Up` and `Page Down` to scroll, `/` to search filenames and `D` to search
directory names across the index,
`s` to cycle through name, size and modification time, `i` for details and
`q` to quit. Modification time sorts newest first, with unknown times last.
In search results, Left or Enter opens the file's directory and highlights the
file. Select a directory result to open that directory. After jumping, Left goes to the parent and highlights the directory you
just left. Esc returns to the directory and selection where you started the
search. Pressing Esc in the results closes the results without jumping.
Each search prepares an ordered temporary result set so scrolling does not have
to repeat the search.

The batch output is tab-separated without headers. Unknown
metadata appears as `-`. Paths escape control characters and backslashes
so each result occupies a single line.

### Open a shell from browse

Run `twig-index browse` and press `c` to leave the browser and open an
interactive shell in the highlighted directory or the containing directory
of a highlighted file. It also works from search results. On Unix this uses
`$SHELL`, defaulting to `/bin/sh`. Type `exit` to return to the original shell
session. Press `q` to leave the browser without opening a shell.

The directory holding the database is the default local root. Use
`--root /path/to/mounted/files` if the database was copied elsewhere. When the
selected directory is unavailable locally, the browser shows an error and stays
open.

## Database format

The shared core follows Android's current schema version 11:

- `index_directories`: integer ID, directory path/name, parent/target IDs,
  listing/completion state and direct/recursive summaries.
- `index_entries`: leaves only, identified by `(directory_id, name)`. Files do not
  repeat full paths. The table uses `WITHOUT ROWID`.
- `index_records`: the latest generation's root record, run ID, trigger, times and
  completion state. Incomplete traversals do not publish a completed record.

There are no snapshot, staging, revision, tombstone or migration tables. The only
server extension is nullable `index_directories.portable_signature`, which holds
an optional directory reuse fingerprint. `PRAGMA application_id=1415006535`
identifies this portable generator format, and `PRAGMA user_version=11` identifies
its shared schema. A small partial index covers symlinks for reuse snapshots without
scanning regular-file rows. Unsupported formats are replaced by a fresh database; old records
are never converted.

Paths use a virtual `/` root and slash-separated children such as `/Movies/Series`.
They are relative to the chosen server directory, not absolute server paths.
The root row's name is `/` and its parent is NULL. Leaf paths are reconstructed by
joining the parent directory path and filename. Kinds and states use the same
ordinals as Android. Hard links count per path.

In the Android app, open the corresponding network directory and use **Import index**
from its source/directory menu. The menu appears when its cached listing contains
`.twigindex.db`, including when hidden files are hidden. The containing directory
becomes the virtual `/`; importing into a subdirectory replaces only that subtree,
with confirmation when an index already exists. The app validates and downloads the
file before an atomic replacement. Wait for the server generator to finish first;
files with SQLite journal/WAL companions are rejected.

## Directory exclusions

Create a UTF-8 `.twigignore` file in the root or any visited subdirectory. The
syntax matches Twig's directory-only gitignore-style rules:

```gitignore
# Match these directory names at any depth
log
log*
*log*
# Only the defining directory's immediate child
/cache/
# Paths are relative to the rule file
media/tmp/
**/build/
# Later matching rules override earlier ones
cache-*
!cache-keep/
folder[0-9]/
```

`*` and `?` do not cross `/`; a complete `**` component can cross directories.
Character ranges, `!` negation and backslash escapes are supported. Matching is
case-sensitive. Leading whitespace is significant. Unescaped trailing spaces,
blank lines and comments beginning with `#` are ignored. CRLF and a UTF-8 BOM are
accepted. Trailing `/` is optional because only directories are filtered.

Rules apply within their defining directory and descendants. Local rules override
inherited rules; later matches win. As with gitignore traversal, a child cannot be
re-included while its parent is excluded and therefore unvisited. Files and child
symlinks are not filtered by directory patterns. `.twigignore` itself is a reserved
control name at every level and is not indexed. `.gitignore` is not loaded by this
CLI. No legacy `twig-excludes` filename is recognized.

Rule files are opened relative to the retained directory descriptor, without a
separate existence probe. Missing files mean inherited rules only. Existing rule
files must be readable regular files; symlinks, invalid UTF-8, NUL patterns,
trailing escapes or files over 1 MiB fail the scan and preserve the previous index.
Files inside excluded directories are not read. Rule contents and their defining
paths participate in reuse fingerprints, so edits/additions/removals refresh
changed coverage without `--full`.

## Incremental behavior and durability

On Unix, a fingerprint includes device/inode and `max(mtime, ctime)` with nanosecond
precision. Directory stamps must already be more than three seconds old before
reuse. Known directories use `openat(O_DIRECTORY | O_NOFOLLOW)` and descriptor
metadata to verify current access and identity. Reused listings avoid `read_dir`
and a second metadata check. Fresh listings are checked again before a reusable
fingerprint is saved. All child directories are still checked individually.
Directory/symlink cache rows are read in pages of at most 256. Regular/special
file rows remain in SQLite without per-file stats, enumeration or reinsertion.

Changing file contents in place may leave the parent directory's time unchanged,
so default updates can retain old file sizes/times. Use `--full` to refresh them.
Directory changes normally detect additions, deletion and renames. The root is
always enumerated because writing `.twigindex.db` changes its timestamps.
Non-Unix builds perform live enumeration without reuse hints.

Compatible updates modify the existing database in one `BEGIN IMMEDIATE`
transaction, with DELETE rollback journaling and FULL synchronous durability.
Connection-local TEMP tables freeze only directory/link reuse data and track
visited directories; regular files are never copied. Unchanged directory IDs and
file rows remain stable. Changed listings remove obsolete leaves/subtrees and
update summaries bottom-up. File/directory kind changes remove old descendants.
A failed update rolls back; SQLite recovers interrupted rollback journals on the
next writable open. Do not manually remove a leftover journal.

First/full builds use an owner-only temporary file beside the destination, then
sync and atomically rename it. Failures preserve the old output. Full replacement
needs space for both old and new databases. If another account must serve the
file, apply the intended permissions after each first/full build. Incremental
updates retain existing permissions. SQLite lock waits time out after 5 seconds.
All generators take an exclusive advisory lock on the root directory on Unix
(or a reserved writer lock file elsewhere) through publication. A concurrent
generator fails immediately. Both modes check existing SQLite databases for writer
contention. Lock and I/O errors abort generation. Use `--full` to explicitly
replace a non-database output. Keep other SQLite writers stopped during generation.

## Links, errors and progress

Hidden files and empty directories are included. Child symlinks resolving inside
the scan root are ignored, including duplicate aliases and links back to the root.
Directories with ignored links are listed again on each scan because a target
can disappear without changing the link's parent. External and unresolved
symlinks are recorded without following them and rechecked on reuse. An explicitly
selected starting symlink is resolved first. Special files are recorded without
opening their contents. Non-UTF-8 names fail rather than corrupting identities.

The selected root reserves `.twigindex.db`, its `-journal`/`-wal`/`-shm` companions,
`twig-index-error.log`, and `.twig-index-*` temporary names. These names in nested
directories remain ordinary indexed entries.

Every two seconds stderr shows compact counts, size, skipped errors and current
relative directory; the root appears as `.`. A separate timer keeps reporting
while filesystem calls are blocked. The final result includes `reuse N`. Fast
scans show only start/final messages. Counts are observations, not remaining-work
estimates. On fatal failure, stderr shows the cause and appends timestamp,
progress and current directory to `twig-index-error.log` (new files use mode 0600).
Successful scans do not create a log. Ordinary skip warnings remain on stderr.

## Verification

```sh
cargo test --locked
cargo clippy --all-targets --locked -- -D warnings
```

Tests cover the shared three-table format, CLI/default path, repeated/full builds,
relative paths, direct/recursive totals, directory IDs, paged reuse without leaf
stats/writes, descriptor access, in-place size changes, kind changes, changed
children, stale metadata, partial retries, SQL/I/O rollback, exclusion inheritance,
rule edits, Unicode paths, symlinks, output reservation and failure logging.
The [benchmark](benchmarks/README.md) compares binaries using this same format.
