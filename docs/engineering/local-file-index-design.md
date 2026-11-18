# On-device filesystem index

Status: shared-tree storage, scan observations, filename search, recursive properties,
and usage reuse are implemented. Management UI is deferred; a future dedicated root
node can expose it. V1 stores metadata only: no content, hashes, archive members,
remote index download, or publication in the app. The standalone Rust
[server generator](../../tools/twig-index/README.md) creates a portable
`twig-index.db` with relative paths and a separate format marker; importing these
files into an authorized app source remains unimplemented.

## Source identity and access

Each persistent source owns one private SQLite database under
`noBackupFilesDir/file-index/<source-id>.db`. It survives process restarts and is excluded
from configuration/system backups. Indexing never writes to the indexed filesystem.
Different accounts, volumes and access contexts do not share records. If a database is
manually deleted while the app is running, the next store lookup retires its cached
connection. Existing readers/writers drain before its sidecars are removed and a new
scan can recreate it; existence checks alone do not recreate a missing database.

Local bindings include volume identity, profile and permission/elevation context. Saved
network accounts use persistent random binding IDs; endpoint/account/root edits rotate
those IDs, while display-name edits retain them. SFTP host-key verification must still
match the saved connection snapshot. Removing a connection retires its source immediately;
physical cache deletion waits for active writers and readers.

An index is neither an authorization grant nor a current filesystem snapshot. Before
reuse, the access gate lists the selected root through the current backend and checks
connection identity, private-space lock, permissions, volume, elevation and filesystem
instance. It validates again before/after reads and in entry batches. Usage drill-down
probes the selected child directory before exposing its recorded contents. Known app
mutations stop ongoing reads and disable automatic reuse until refreshed. Opening files
and planning destructive operations continue to validate actual backend state.

Paths and keys remain backend identities. Parent relationships come from actual listings;
never derive opaque ancestors by splitting a URI or by display-name prefixes. Initial
adapters cover stable local and saved hierarchical connections. Archives, media servers
and snapshots need explicit adapters; native `SearchSource` requests keep their server
search behavior and do not create traversal indexes.

## One shared tree per source

A directory update replaces records in the same tree used by ancestor queries. Scanning
`/Music/Normal` after `/Music` immediately updates `/Music` search results and summaries;
it does not create a second independently selectable subtree snapshot. There is one
candidate for each recorded directory at the current source revision.

A separately scanned directory may initially have no recorded parent. It becomes attached
when a later parent listing observes its identity, retaining its existing subtree. Only
recorded parent links participate in aggregation. Scanning `/700/Music` does not mark
`/700` or `/` scanned, nor provide complete totals for them. Future navigation nodes can
represent those unscanned ancestors without claiming indexed coverage.

## Tables and revisions

Schema version 3 is development-only. Old device caches are removed with ADB; there is
no migration, upgrade SQL, or interpretation of old snapshot records.

| Table | Responsibility |
|---|---|
| `index_state` | Source publication revision and mutation sequence |
| `index_entries` | Shared entry metadata, learned parent, directory state and stored summaries |
| `index_attempts` | Latest task per explicitly scanned root, including start revision, mutation sequence and termination |
| `index_staging` | Bounded-batch observations belonging to active tasks |
| `index_tombstones` | Short-lived deletion revisions protecting against older in-flight scans |

Current entries have `dead_rev IS NULL`; a unique index allows only one current row per
entry key. Readers pin a source revision. A changed row retains its previous version
with a half-open `[born_rev, dead_rev)` visibility interval until no reader needs it.
This retains changed rows temporarily rather than duplicating whole subtrees. Query
snapshots require no transaction spanning a network scan or usage interaction. Pruning
reclaims retired versions and deletion guards when their readers/writers finish.

## Independent scan facts

Three kinds of information remain separate:

- `IndexListing`: direct enumeration is unvisited, complete, partial or unreadable.
- `IndexScanState`: recursive work is unvisited, complete, interrupted or failed.
- Metadata availability: nullable sizes/times, unsupported entry kinds, and derived
  counts of unknown sizes and skipped directories.

A directory whose own listing completed is complete when its children are complete or
failed. Failed children are skipped and do not add partial/known-size warnings. An
unvisited or interrupted child interrupts its ancestors. An unreadable requested root
fails the task and never publishes a reusable empty result. Zero or unavailable lengths
contribute zero bytes. Unsupported leaves and skipped unreadable descendants do not
make a completed traversal partial, block reuse, or produce unknown-size warnings.
Raw missing metadata remains nullable for search bounds and internal summary counters.

`IndexAttempt` describes task termination: running, complete, cancelled, failed, limited,
interrupted after process death, or stopped by the storage limit. Failed/cancelled tasks
discard staging. A limited refresh preserves an existing completed root; without one,
observed partial data can be published with interrupted state and is refreshed on reuse.
Readers return stored states directly, without converting partial records to complete.

## Recording and publication

Search, recursive properties and usage feed `FileIndexObservation` through the same
shared walker and optional sink. It records every visited entry, not only matching search
results, without additional listings or stats. Ordinary directory expansion is not an
index producer. Batches hold at most 256 observations; storage or adapter failure disables
optional indexing while the live operation continues.

Each scan stages parent identities, metadata and terminal listing outcomes. Publication
is one source transaction: replace only successfully enumerated direct listings, install
observed metadata, and recompute affected directory summaries and their recorded ancestors.
Publication reads the source mutation sequence once under the source lock and reuses
already loaded current rows and their revisions for metadata/version writes. It does
not query those same facts again for every file. This retains overlap guards and pinned
reader versions while reducing per-entry SQL work.
Partial listings never delete missing children. Failed listings preserve cached children
but exclude their contents from traversal and totals until a successful update.

Search depth/result limits and usage entry limits are recorded as interruptions. Child
symlinks remain recorded entries but are never followed; an explicitly selected starting
alias such as `/sdcard` remains traversable. FTP listings preserve reported link flags
and targets, so the same policy applies to FTP and SFTP. Symlinks and special-file contents do not contribute regular-file
byte totals. Local privileged scans retain cancellation checks and only confirm directory
listings after the process succeeds.

### Overlapping scans

Each task captures the source revision at start. Every direct directory listing and
metadata observation records its publication revision. An older parent scan skips a
child listing already updated by a newer task. It also preserves a newer subtree that
its older parent listing did not observe. A newer deletion leaves a temporary tombstone
so an older child scan cannot resurrect that subtree. Retired sources and cleared roots
cannot be republished by in-flight tasks.

An updated child's actual metadata and summary are immediately used by ancestor queries.
The ancestor's own listing time is retained; updating a child does not advertise that the
entire ancestor was just scanned. A read hint identifies a directory and source
revision; acquisition rechecks it, while an acquired reader keeps its pinned revision.

## Persistent summaries

Each directory stores recursive regular-file count, directory count, known bytes,
unknown-size count, unsupported-entry count and skipped-directory count. It also stores
direct leaf/directory counts and direct known/unknown bytes for bounded usage grouping.
Publication computes children before affected ancestors using indexed direct-parent
lookups. It does not recursively query each child subtree.

Properties read one stored summary. An unreadable directory's summary excludes its
cached descendants, while its parent still records the observed directory and skipped
count. Complete empty directories are distinct from unvisited, interrupted or failed
ones. Multi-selection removes nested/duplicate selected roots and adds their summaries.

Summaries are published atomically with entry changes and versioned with the same source
revision. Old readers therefore keep matching counts, sizes, search entries and lazily
loaded child details during a refresh. If storage fails mid-publication, the entire
entry/summary transaction rolls back.

## Search and usage readers

Filename search streams indexed direct-child queries with a queue of directory keys.
Parent indexes bound each lookup, avoiding recursive tree materialization when Android
refills a cursor window. A visited-directory set prevents cycles. SQL applies inclusive
size/time bounds while retaining directories needed to reach matching descendants;
Twig's existing matcher preserves Unicode, case and wildcard behavior. Unknown metadata
does not satisfy a bound. Results remain capped at 5,000, independently of the stored
scan state. Queries stop on cancellation/access changes; partial indexed output is
cleared after a read failure.

Automatic reuse requires stored complete state without known changes, including for
properties and usage. Missing lengths and unsupported leaves never block reuse. The
UI automatically reuses eligible records and shows their time/state, without an index
chooser. Indexed results expose a live-update action in search, property status and
the usage header menu. Without an index, source labels and index-update actions are
hidden; ordinary scan progress, errors and zero-size entry access remain available. Interrupted/changed records trigger a live
scan. A live update covers only the requested directory subtree. When that scope
already contains indexed directory records, search, recursive properties (including
multi-selection) and usage ask for scan options before traversal. The option starts
checked: skip completed child indexing tasks. This uses exact completed
`index_attempts` root records, not merely `index_entries.scan_state`. A matching child
task reuses its entire subtree without probing or enumerating descendant directories.
The selected root itself is never skipped by this option. The checkbox remains enabled
and checked by default even when the selected root has a completed task. Each selected
root has its own scope. Clearing the option requests a full scan. Cancel starts no
traversal. Choices apply to one request.

Properties add a completed child task's stored summary directly. Search streams its
recorded names without per-directory scan decisions, retaining the remaining traversal
depth and result limits. Usage adds stored child summaries,
then opens the newly published root through the bounded lazy reader instead of building
all cached file nodes. If optional publication/read fails, usage falls back to building
usable live/cached details. The selected root is still refreshed.

Directory timestamps never qualify for Android scan reuse. Direct listings and file
metadata are refreshed unless covered by a completed child task. Reused tasks retain
recorded names, metadata, listing time and known-change flags; edits inside skipped
tasks remain absent from size/time filters and totals until a full scan. Reused
subtrees are neither staged nor rewritten. Live descendants update ancestor summaries.
The task set is captured before starting the new attempt, under the same source lock
as the cached revision lease. Current root access and binding/permission checks still
apply. Cheap lock, source, filesystem and mutation checks remain immediate; expensive
volume and permission/grant checks run at bounded checkpoints (256 checks or 100 ms),
on cached-entry batches and before publication. Task eligibility is checked in memory
before reading a summary. Only proper descendant task roots are eligible; without any
such tasks, the original walker is retained. Local fresh subtrees without descendant
tasks retain their streaming walker and single-command privileged fallback. There is
no per-directory cached-listing replay or mtime probe.

Indexed usage opens with the root summary and direct children, without reading descendant
files or building every directory as a UI object. Entering another directory loads its
summary and direct children on a worker. Previous visible file details are released.
At most 2,000 direct directory summaries and 2,000 direct leaves are loaded per level;
remaining entries become one synthetic group conserving the recorded byte total.
The renderer separately limits positive tiles to 2,000 plus a remainder group. Groups
only offer parent reveal or a live update, never backend file operations.

Zero-size entries remain available outside proportional tiles from the header
menu. Source time, state and known changes are shown in search, properties and usage.
Completed unchanged snapshots provide pane overlays; lazy indexed overlays cover loaded
directory summaries and file details. Reader closure belongs on workers, including
cancellation, back navigation and view teardown.

## Invalidation, space and verification

Local write notifications, transfer start/end, text saves and pane mutation hooks
conservatively mark persistent sources changed. A 200 ms worker coalesces writes;
read/candidate requests flush pending invalidations first. Connection removal retires
its source immediately. Unknown external remote mutations remain observations until
explicitly refreshed, not a freshness guarantee.

The current per-source budget is 256 MiB, including relevant SQLite/WAL space.
The budget covers staging and atomic publication as well as the final tree; long local
paths can require substantially more temporary space than their final index. Optional
storage failure must not interrupt the original filesystem task. Active readers can
retain old row versions; the limit must not be bypassed or their data evicted. Configurable
budgets, user-facing cleaning/exclusions and the separate management root are deferred.

`IncrementalIndexScanTest` additionally checks completed child-task pruning, absence of
descendant stats/staging, selected-root rescans and bounded usage details after publication.
Its optional `TWIG_INDEX_REUSE_BENCH_ENTRIES` comparison seeds 100 completed child tasks
and compares completed child-task summary reuse against a fresh full scan after
the selected parent task completes. `TWIG_INDEX_REUSE_BENCH_REPORT`
selects an optional report path. Clear the unit-test task and use `--no-build-cache` when
changing these experiment inputs, as with the scale test below.

JVM tests cover shared child/ancestor updates, deduplication, unscanned ancestors,
overlapping scans, deletion guards, nullable metadata, skipped/failed roots, atomic
summary rollback, pinned snapshots, mutation/access changes and bounded lazy usage.
`FileIndexScaleTest` is opt-in with `TWIG_INDEX_SCALE_ENTRIES`; it measures staged/shared
writes, summary reads, recursive name queries and subtree refresh. Optional
`TWIG_INDEX_SCALE_BUDGET_MIB` and `TWIG_INDEX_SCALE_PATH_PADDING` reproduce space
pressure from long paths. When changing these environment inputs, run
`:app:cleanTestFullDebugUnitTest :app:testFullDebugUnitTest --no-build-cache` to avoid
reusing results from another configuration. Android interaction testing remains
user-operated.
