# twig-index

A standalone Rust CLI for servers. Recursively scan a directory and publish a
metadata-only SQLite database named `twig-index.db` in that directory.
No Android SDK, JVM, SQLite installation or running service is required.

## Build and run

Install a stable Rust toolchain, then run from this project directory:

```sh
cargo build --release --locked
./target/release/twig-index                 # Index the current directory
./target/release/twig-index /srv/media      # Write /srv/media/twig-index.db
./target/release/twig-index --full /srv/media # Refresh every file's size/time
./target/release/twig-index -- ./-data      # Directory beginning with a dash
```

Copy `target/release/twig-index` to a server with a compatible operating system,
CPU architecture and libc. SQLite is compiled into the executable. For another
server architecture, build on that server or use a suitable cross compiler.
The scanner needs read/search/write access to its root. Unreadable, disappeared
or stale descendants are skipped with a warning. Run it again, manually or with
cron, to refresh the index. Compatible indexes are updated in place in one durable
transaction, with incremental directory reuse by default; use `--full` to refresh
all file metadata. First/full builds publish a temporary database by atomic rename.
On Unix, first/full builds create an owner-only database (mode 0600); incremental
updates retain the existing file's permissions. If a separate server account needs
to serve it, apply the intended permissions after each first/full build.

```sh
# Example crontab: rebuild nightly at 03:00
0 3 * * * /usr/local/bin/twig-index /srv/media
```

## Exclude directories

Create a UTF-8 text file named `twig-excludes` in the scan root or any visited
subdirectory. Write one directory-name pattern per line:

```text
# Exact name, prefix, and substring examples
log
log*
*log*
cache/
/log
/log*
临时?
```

Patterns match complete directory names, case-sensitively. `*` matches zero or
more Unicode characters and `?` matches exactly one. Blank lines and lines starting
with `#` are ignored; leading/trailing whitespace is trimmed. LF, CRLF and a UTF-8
BOM are accepted. An optional trailing `/` is accepted. A leading `/` anchors a
pattern to the rule file's own directory: `/log` excludes only its direct `log/`
child, and `/log*` excludes only direct children whose names start with `log`.
For example, `/log` in the scan root does not exclude `tmp/log/`; the same rule in
`tmp/twig-excludes` excludes `tmp/log/` but not `tmp/sub/log/`. Unanchored `log`
continues to match that directory name at any depth. Multi-component paths such
as `media/log` and `/media/log` are not supported.
Other characters are literal; there are no character classes, escaping or negation.

Unanchored rules apply to the defining directory's children and all descendants;
anchored rules apply only to its direct children. Rules in subdirectories add to
inherited unanchored rules and do not affect siblings or ancestors.
Only actual directories are excluded; a matching regular file or symbolic link
retains the normal scan behavior. Excluded directories and their entire subtrees
are omitted from entries, counts and byte totals. `twig-excludes` itself is a
reserved control filename at every level and is not indexed.

Each visited directory checks its local rule file, including during incremental
updates. Effective rules participate in directory reuse signatures. Editing a rule
file in place, adding/removing it, or changing ancestor rules refreshes affected
listings automatically: newly excluded old subtrees are removed and newly included
ones are rediscovered. No `--full` is required. Existing indexes created before
this feature refresh their listings once on the first run with this version.

Probe the local rule file by opening its exact name, without a separate existence
check or directory listing. If it is absent, continue with inherited rules. A
readable directory may still lack search permission: if the rule-file probe fails
and its metadata cannot be inspected because directory access is denied, skip
that descendant as unreadable and continue scanning. Extra metadata checks are
performed only on probe errors, keeping ordinary incremental updates inexpensive.
Existing rule files must be readable regular files, not symbolic
links or special files. An existing unreadable file, invalid UTF-8 or invalid path
pattern aborts the scan with a filename/line error where available and preserves
the previously published index. Files inside an excluded subtree are not read.

## Scan behavior

- On Unix, reuse an unchanged directory's direct listing and stored regular-file
  and special-file metadata from the previous index. Match device/inode identity
  and `max(mtime, ctime)` with nanosecond precision. The stamp must already be more
  than 3 seconds old when the directory is first observed. On Unix, known child
  directories are opened relative to their parent's retained directory descriptor
  with `openat(O_DIRECTORY | O_NOFOLLOW)`, then inspected through the open descriptor (`fstat`/`statx`). This both
  checks current read access and obtains the signature without a separate path
  metadata lookup. A reused directory is not opened with `read_dir` and is not
  checked again after traversal. Newly enumerated directories are rechecked using
  their open handles; changing or incomplete listings do not receive reusable hints.
  A change to a reused directory after its initial check may be observed next run.
  Child directories are always checked individually and recursively visited. Reused directory/symlink lists are read in
  pages of at most 256 entries. Regular and special file rows stay in the existing
  database without individual enumeration or reinsertion; their progress counts
  use stored direct totals. Existing symlinks in reused lists are inspected again.
  Unchanged directory records and hints retain their previous values; summaries
  are rewritten only when that directory or a descendant changes. Their listing
  timestamps continue to identify the original observation.
- The root is always enumerated because publishing `twig-index.db` changes its
  timestamps. Old databases without incremental hints trigger a live scan. On
  non-Unix platforms, incremental hints are disabled. The final summary shows
  `reuse N`, the number of direct directory listings reused.
- Fast updates intentionally retain old file sizes/times for reused entries:
  changing file contents in place normally does not change the parent's time.
  Use `--full` after such changes, or when externally changed link targets require
  reassessing previously ignored links. Full scans bypass all reuse and seed new
  hints for later fast updates. First runs and changed directories still read all
  observed entry metadata. Directory changes detect additions, deletions and
  renames under normal filesystem timestamp semantics.

- Include hidden files and empty directories. Store names, paths, kinds, regular
  file sizes, nullable modification times in Unix milliseconds, and recursive and
  direct directory summaries. File counts and byte totals count regular files;
  directory counts exclude the selected root. Hard links count per path.
- Ignore child symbolic links whose resolved target is inside the scan root,
  including links back to the root and duplicate aliases of files/directories.
  Resolve link chains before checking path component boundaries. Record external
  links and links with unresolved targets (including dangling links) without following them.
  A symbolic link explicitly supplied as the scan root is resolved first.
  Special files are recorded without opening them or counting their contents.
- Use paths relative to the scan root with `/` separators; the root key/path/name
  is `.` and its parent is SQL NULL. No server absolute path is stored.
- Reserve `twig-index.db`, its `-journal`/`-wal`/`-shm` companions,
  `twig-index-error.log`, and names starting
  with `.twig-index-` directly inside the root. These are omitted from the index.
  Identically named entries in nested directories are indexed normally.
- Reject non-UTF-8 entry names rather than silently corrupting their identities.
  Inaccessible, disappeared or stale child listings (for example `lost+found`
  or Linux `ESTALE`, error 116, on network mounts) produce a warning
  and an unreadable/failed directory record, then scanning continues. Its contents
  are excluded from totals and ancestors accumulate `skipped_dirs`. These
  errors during enumeration or child metadata lookup mark that directory partial
  and its recursive scan interrupted, rather than claiming complete coverage.
  Failure to open the scan root and other traversal/database errors abort publication
  and return exit status 1. Invalid CLI arguments return 2; successful scans,
  including scans with skipped descendants, return 0.
- Show compact progress on stderr every 2 seconds: recorded directory count,
  regular-file count, accumulated size in readable units, skipped error count,
  and current directory relative to the scan root (`.` for the root itself).
  For example: `120 dirs | 3500 files | 1.25 TiB | skip 2 | TV/Series`.
  The root itself is excluded from directory counts; ignored links and entries
  whose metadata could not be read do not contribute. Counts are observations so
  far, not estimates of the remaining work. A separate timer keeps reporting
  unchanged counts while a filesystem call is blocked; it does not interrupt that
  call. Scans shorter than 2 seconds show only the start and final result.
  The final result on stdout also includes the skipped error count. An entry may
  be encountered in more than one failed operation, so this is an error count.
- On a scan failure, print the reason to stderr and append it to
  `twig-index-error.log` in the scan root, together with a Unix timestamp, final
  progress counts and current directory. Newly created logs use mode 0600 on Unix;
  existing logs are retained. Log-write failures are also reported on stderr.
  Successful scans do not create a failure log, and the log is excluded from the
  index. Ordinary skip warnings remain on stderr.
- For a compatible incremental update, modify the existing database in one
  `BEGIN IMMEDIATE` transaction with DELETE rollback journaling and FULL synchronous
  durability. Before changing persistent rows, freeze directory/link reuse metadata
  and hints in a connection-local SQLite TEMP table. Regular/special file records
  are not copied. The temporary cache keeps traversal queries independent of the
  writer's changes without holding a second connection's read lock; it does not
  change the published schema.
  Retain unchanged file rows and indexes, replace changed direct listings, remove
  deleted directory subtrees and clear unreadable directory contents. Accumulate
  summaries in Rust and write one per changed directory. SQL errors or fatal scan
  failures roll the transaction back; SQLite recovers an interrupted update from
  its rollback journal on the next writable open. Do not remove a leftover journal
  manually. Journal space depends on the pages changed, not a full database copy.
- First/full builds and incompatible old indexes still use a fresh temporary
  database beside the destination and publish it by atomic rename. Defer the four
  secondary entry indexes until all rows are inserted; the published schema and
  indexes are identical. Ordinary failures remove the temporary file and preserve
  the old index. Forced termination can leave ignored `.twig-index-*` files.
  Full builds require space for both the old and new database plus the journal.
- An idle reader of an in-place updated file sees the new committed data on its
  next query. Active read transactions can delay or block the writer; database
  locks wait up to 5 seconds before failing and rolling back. Rollback journaling
  can also block readers during commit or cache spilling. First/full replacements
  still allow already-open readers to keep reading the old inode.
- Traverse iteratively and stream entries into SQLite rather than keeping the
  whole tree in memory. SQLite uses a bounded page cache; traversal retains one
  directory frame and retained directory handle per depth level, with at most
  256 pending entries per reused directory frame.

This is an observation of a live filesystem, not a filesystem snapshot. Files may
change during the scan. Use a quiescent directory or filesystem snapshot when a
consistent point-in-time index is required. Do not run concurrent rebuilds for
one root: full-build replacements and in-place writers are not coordinated. Intended for trusted server trees;
symlink replacement during traversal is not an isolation boundary.

## Database contract

The entry, summary and scan tables mirror Twig's development **schema version 3**
(`PRAGMA user_version = 3`), with one completed publication at revision 1.
`src/schema.sql` defines the tables; integer kind and state values follow
`app/src/main/kotlin/com/twig/app/index/FileIndexModel.kt` in the Twig repository.
Non-directory entries retain unvisited listing/scan state. Successfully listed
directories have complete listing state; their recursive state is complete unless
an interrupted child requires interrupted state. Unreadable child directories
have listing/scan states 3/3, distinct from empty directories, and increment their
ancestors' skipped counts. Partial listings have listing/scan states 2/2.
Fatal traversals are never published. Metadata and directory listing revisions are 1.
`index_attempts` contains one completed `server` task for `.`; staging and
tombstones are empty.

An extra `portable_metadata(key, value)` table identifies the portable contract:

| Key | Value |
| --- | --- |
| `format` | `twig-portable-index` |
| `format_version` | `1` |
| `generator_version` | CLI package version |
| `root_path` | `.` |
| `path_encoding` | `utf-8-relative-slash` |
| `started_ms`, `finished_ms` | Scan times in Unix milliseconds, stored as text |
| `incremental_version` | `1`; recognizes the optional directory reuse contract |
| `excludes_version` | `1`; directory reuse signatures account for effective exclusion rules |
| `scan_mode` | `incremental` or `full` |

`portable_directories(entry_key, signature)` stores hints for complete, stable
direct listings. The signature includes the Unix device/inode and the greater
directory modification/status-change timestamp, followed by the exact effective
exclusion-rule context when nonempty. These are performance hints,
not proof of unchanged descendant file metadata or a filesystem snapshot.
The additional parent/key indexes support bounded paging through reused
directories/symlinks without walking every retained regular-file row.
Reused leaf metadata preserves its earlier modification time; scan start/finish
times do not imply that every file was statted on this run.

This portable file is **not automatically consumed by the current Android app**.
The app currently uses private databases bound to a source/account/access context.
A future importer must validate this format, map relative paths onto the selected
backend root, and enforce its current authorization checks. Do not copy this file
directly over the app's private index caches.

## Verify

```sh
cargo fmt --check
cargo clippy --locked --all-targets -- -D warnings
cargo test --locked
```

The [update benchmark](benchmarks/README.md) compares older and current binaries
on the same synthetic tree and verifies the generated databases.
