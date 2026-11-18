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

Local bindings include volume identity, profile and permission/elevation context.
Reported volumes and private space retain separate sources. The system `/` scope has
a separate persistent source keyed by Android profile, permission/elevation context and
the reported volume identity/path layout. It can include nested volumes; changing that
layout makes the previous system source ineligible. Elevated paths outside reported
volumes use this system binding as well. A known volume's own index remains independent.
Saved network accounts use persistent random binding IDs; endpoint/account/root edits rotate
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

## Three-table storage

Schema version 5 is a disposable cache format. Opening an older format discards its
index tables and creates an empty current layout; no old records are migrated.
Files on the indexed filesystem are never affected.

| Table | Responsibility |
|---|---|
| `index_directories` | Stable integer ID, source-relative path, learned parent ID, metadata, listing state and summaries |
| `index_entries` | Current leaves only: directory ID, filename, optional display name, kind, size and time |
| `index_records` | One updatable record per explicit scan root: run ID, trigger, times and outcome |

A directory path is stored once. Its ID survives rescans and is never rebound to a
different path. A file's identity is `(directory_id, name)`; its source path is built
only when returning results. The file table uses `WITHOUT ROWID` and has no full paths,
parent path strings, directory summary columns or historical row versions. Directory
symlinks are leaf records and are not traversed. Hierarchical source adapters preserve
real filename components separately from optional display names. Opaque document routes
stay on live traversal until an explicit identity adapter exists.

There are no staging, version, state or tombstone tables and no stored SQL views.
Short-lived in-memory counters identify writes and invalidate open readers after data
changes. They do not retain old data or SQLite read transactions. Existing indexed
views request a refresh when their reader becomes stale; they cannot read a mixture of
old summaries and newly updated details. Reader references only defer connection closure
when a source is removed or its database file is manually deleted.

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
interrupted after process death, or stopped by the storage limit. Failed, cancelled and
limited tasks retain committed observations, with incomplete coverage marked interrupted.
Readers return stored states directly, without converting partial records to complete.

## Recording and publication

Search, recursive properties and usage feed `FileIndexObservation` through the same
shared walker and optional sink. It records visited entries independently of the search
pattern, without extra listings or stats. Ordinary directory expansion does not create
an index. Buffers hold at most 256 entries; each buffer is applied in a short SQLite
transaction. No database transaction or source mutex spans filesystem/network traversal,
UI emission or waiting for another task.

A directory refresh has one `refresh_run` marker. Observed child directories and files
receive the current `seen_run`. These are current-row scan markers, not row versions.
Only a complete listing deletes children not seen in that run. Partial, failed and
cancelled listings never infer deletion from missing observations. Completed directory
updates survive later task failure; uncompleted directories remain explicitly interrupted.
A finished partial result can be reused without changing that state. A failed batch rolls
back that batch only. Startup marks
unfinished refreshes and running records interrupted. There is no whole-scan rollback.

The source budget also applies during refreshes. Storage or adapter failure stops the
optional sink while the live filesystem operation continues. Root permission/listing
failure fails the task; unreadable descendant directories remain recorded with skipped
coverage. Their cached descendants are retained but excluded from totals and search.
Child symlinks are recorded without following them; an explicitly selected starting
alias such as `/sdcard` remains traversable. Local privileged listing outcomes are only
confirmed after the command succeeds. Depth/result/entry limits remain interruptions.
Privileged recursive scans also accept a normal `find` exit of 1 when every diagnostic
identifies an entry-local permission denial, disappeared entry, stale handle or
non-directory path. Known unreadable directories are skipped; readable siblings remain
complete and reusable. Unknown diagnostics, malformed records, abnormal exits and
unfinished diagnostic streams remain incomplete. This scan policy does not weaken
ordinary directory listing or copy/move error handling.
Whole-system local scans starting at `/` retain skipped mount entries but omit their
contents. `/proc`, `/sys`, `/dev` and kernel filesystems reported by mountinfo are skipped.
Device/root pairs identify bind-mount aliases such as `/data/user/0`, data mirrors,
repeated emulated-storage views and versioned APEX mounts. A duplicate is pruned only
when its preferred directory is accessible to the scan identity, not hidden by another
mount, and no unique nested mount would be lost. Temporary filesystems and real disks
are not excluded merely by name or filesystem type. Mount-table failure keeps the three
fixed kernel exclusions. Checks are limited to scan startup, with privileged access
tests batched in one shell command. The same exclusions apply to completed-child task
reuse, so a previous explicit kernel scan cannot reintroduce it into a system scan.
These skips do not make the scan incomplete. Selecting
an excluded directory explicitly still scans it normally. Search-result, depth and
entry limits still report incomplete work.

### Overlapping tasks and ownership

Each open source repository coordinates write scopes in memory. Different sources have
independent coordinators. Same-source writers share only short batch/listing transactions:

- An existing writer owns its selected root and descendants except excluded subtrees.
  A later observer inside its owned scope receives no database sink; its UI scan remains live.
- A parent starting after a child excludes the child's entire subtree for its lifetime,
  including after that child finishes. It may attach the child's stable directory ID,
  but cannot overwrite its metadata, contents or completion state.
- An earlier parent that deliberately skips a completed child does not own that child.
  A later explicit child refresh can write there. The parent protects this new work from
  older missing-entry observations as well.
- Unrelated scopes can interleave commits on separate workers. Database write ownership
  is distinct from scanning, result display and completed-child cache reuse.

A parent that finishes while a borrowed child is running remains pending. Child completion
recomputes learned ancestors and settles pending records. Failed/cancelled child coverage
cannot become a successful reusable task solely because its parent finished. If an old
parent listing omitted a protected child, retain the child and mark the parent limited;
a later refresh resolves the conflict. Ownership is not transferred midway through a
failed task: secondary live observers do not retroactively publish their earlier results.
Clearing/retiring a source disables in-flight writers so they cannot repopulate it.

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

Directory listing completion and its own summary are committed together. Task completion
recomputes affected directories and their learned ancestors once, from children upward,
using indexed direct children. This avoids recomputing a deep ancestor chain for every
completed directory. Active/pending scopes remain unavailable for automatic reuse. A file batch may update current observations while its
listing is incomplete, but that directory remains explicitly interrupted. Readers do
not pin old generations; an update invalidates existing normal read handles.

## Search and usage readers

Filename search streams indexed direct-child queries with a queue of directory keys.
Parent indexes bound each lookup, avoiding recursive tree materialization when Android
refills a cursor window. A visited-directory set prevents cycles. SQL applies inclusive
size/time bounds while retaining directories needed to reach matching descendants;
Twig's existing matcher preserves Unicode, case and wildcard behavior. Unknown metadata
does not satisfy a bound. Results remain capped at 5,000, independently of the stored
scan state. Queries stop on cancellation/access changes; partial indexed output is
cleared after a read failure.

Automatic reuse accepts complete or interrupted records without known changes, including
for properties, search and usage. Interrupted records need a recorded listing time;
unvisited/failed roots and active/pending scopes do not qualify. Partial results retain
their recorded incomplete status and do not automatically trigger another scan. Missing
lengths and unsupported leaves never block reuse. The
UI automatically reuses eligible records and shows their time/state, without an index
chooser. Indexed results expose a live-update action in search, property status and
the usage header menu. Without an index, source labels and index-update actions are
hidden; ordinary scan progress, errors and zero-size entry access remain available.
Known-changed records trigger a live scan; partial records offer an explicit live update.
A live update covers only the requested directory subtree. When that scope
already contains indexed directory records, search, recursive properties (including
multi-selection) and usage ask for scan options before traversal. The option starts
checked: skip completed child indexing tasks. This uses exact completed
`index_records` root records, not merely directory completion state. A matching child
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

Properties and usage share a 10,000,000-entry bound and a 64-level traversal depth.
Search shares the depth and traversal policy but stops after 5,000 matched results.
Fresh indexable usage scans stream metadata and byte totals into SQLite without building
a UI node for every file. After publication, even for a partial result, usage loads the
visible layer through the bounded index reader. If recording or opening those details
fails, the ordinary tree-building scan remains the fallback. Non-indexable scopes and
archives retain that ordinary path. Rendering bounds and zero-size menu entries do not
reduce the stored recursive totals.

Directory timestamps never qualify for Android scan reuse. Direct listings and file
metadata are refreshed unless covered by a completed child task. Reused tasks retain
recorded names, metadata, listing time and known-change flags; edits inside skipped
tasks remain absent from size/time filters and totals until a full scan. Reused
subtrees are neither staged nor rewritten. Live descendants update ancestor summaries.
The task set and excluded write scopes are captured before starting the new record,
under the same source lock. Internal scan readers may read these explicitly reused
current subtrees while their own writer updates other directories. Current root access and binding/permission checks still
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
Completed unchanged indexes provide pane overlays; lazy indexed overlays cover loaded
directory summaries and file details. Reader closure belongs on workers, including
cancellation, back navigation and view teardown.

## Invalidation, space and verification

Local write notifications, transfer start/end, text saves and pane mutation hooks
conservatively mark persistent sources changed. A 200 ms worker coalesces writes;
read/candidate requests flush pending invalidations first. Connection removal retires
its source immediately. Unknown external remote mutations remain observations until
explicitly refreshed, not a freshness guarantee.

The current per-source budget is 256 MiB, including relevant SQLite/WAL space.
The budget covers the current tree and SQLite journal/WAL overhead. There is no staged
copy or application-maintained historical tree. Optional storage failure must not
interrupt the original filesystem task; the limit must not be bypassed. Configurable
budgets, user-facing cleaning/exclusions and the separate management root are deferred.

`IncrementalIndexScanTest` additionally checks completed child-task pruning, absence of
descendant stats/writes, selected-root rescans and bounded usage details after publication.
Its optional `TWIG_INDEX_REUSE_BENCH_ENTRIES` comparison seeds 100 completed child tasks
and compares completed child-task summary reuse against a fresh full scan after
the selected parent task completes. `TWIG_INDEX_REUSE_BENCH_REPORT`
selects an optional report path. Clear the unit-test task and use `--no-build-cache` when
changing these experiment inputs, as with the scale test below.

JVM tests cover stable directory IDs, the three-table layout, unscanned ancestors,
integer parent indexes, same/parent/child ownership, parallel unrelated workers, missing
entry protection, pending parent completion, partial batches, failed listings, reader
invalidation, database deletion, access changes and bounded lazy usage.
`FileIndexScaleTest` is opt-in with `TWIG_INDEX_SCALE_ENTRIES`; it measures batched/shared
writes, summary reads, recursive name queries and subtree refresh. Optional
`TWIG_INDEX_SCALE_BUDGET_MIB` and `TWIG_INDEX_SCALE_PATH_PADDING` reproduce space
pressure from long paths. When changing these environment inputs, run
`:app:cleanTestFullDebugUnitTest :app:testFullDebugUnitTest --no-build-cache` to avoid
reusing results from another configuration. Android interaction testing remains
user-operated.
