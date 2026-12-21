# On-device filesystem index

Status: shared-tree storage, scan observations, filename search, recursive properties,
and usage reuse are implemented. Explicit generation is available on source/directory menus, with directory rules in Twig settings.
The Index root browses stored source trees and searches across libraries. V1 stores metadata only: no content, hashes, archive members,
publication in the app. The standalone Rust
[server generator](../../tools/twig-index/README.md) creates a portable
`.twigindex.db` with the shared schema-11 three-table core, virtual-root paths and
a server-only reuse-signature column/format marker. Authorized hierarchical network
sources can import these files from source/directory menus.

## Source identity and access

Each persistent source owns one private SQLite database under
`noBackupFilesDir/file-index/<source-id>.db`. It survives process restarts and is excluded
from configuration/system backups. Indexing never writes to the indexed filesystem.
Different connection labels, volumes and local access contexts do not share records. If a database is
manually deleted while the app is running, the next store lookup retires its cached
connection. Existing readers/writers drain before its sidecars are removed and a new
scan can recreate it; existence checks alone do not recreate a missing database.

Local paths share one source per Android profile, permission/elevation context and
reported volume identity/path layout. System `/`, individual volumes and private-space
paths use absolute normalized directory identities in this same source. A volume or
access-context change selects a different source. This lets a scan through a storage
alias reuse the same records as its backing directory, including after process restart.
Network database names and directory-rule settings keys both use lowercase hexadecimal
`SHA-256(SavedConnection.label())`, matching the connection locator used by favorites and
recent locations. No random binding or identity mapping is stored. Existing label semantics
are retained, including their current account distinctions; display names and passwords
are not part of the key. Local source identity and mount/permission partitioning are unchanged.
Access-changing edits revoke in-flight snapshots using an in-memory connection revision
and retire the stable database. A pending-removal set is persisted with connection changes
so process death before asynchronous cleanup cannot expose an old cache after restart.
Removal waits for active readers/writers to drain before the same database path is usable
again. First SFTP host-key learning retains the cache; subsequent trust edits invalidate it.
Directory rules keep their stable key across credential edits and backup restore. There is
no migration of development UUID-based settings or caches.

An index is neither an authorization grant nor a current filesystem snapshot. Before
reuse, the access gate lists the selected root through the current backend and checks
connection identity, private-space lock, permissions, volume, elevation and filesystem
instance. It validates again before/after reads and in entry batches. Usage drill-down
probes the selected child directory before exposing its recorded contents. Index writes
stop ongoing reads. Filesystem mutations do not invalidate saved snapshots. Opening files
and planning destructive operations continue to validate actual backend state.

Paths and keys remain backend identities. Parent relationships come from actual listings;
never derive opaque ancestors by splitting a URI or by display-name prefixes. Initial
adapters cover stable local and saved hierarchical connections. Archives, media servers
and snapshots need explicit adapters; native `SearchSource` requests keep their server
search behavior and do not create traversal indexes.

## Index management tree

Each pane has its own `IndexBrowser`. It loads private sources and listings, sorts
cached entries through the pane's ordinary sorter, and reads stored properties and
search results. A reload supersedes outstanding listing reads. Every expansion still
reports completion so the pane can retire its loading indicator. `PaneViewModel`
owns expansion, focus, search attachments and navigation across the whole tree.
`IndexBrowserMenu` handles stored-entry actions and resolves live connections only
for operations that need them. The fragment supplies its ordinary search form,
transfer, slideshow and usage actions.

The configurable Index root catalogs app-private databases and saved hierarchical source
labels without connecting to a backend or inspecting local volumes/mounts. Saved local
access contexts appear as separate local libraries when several databases exist. Network
libraries match their saved connection hashes; pending/retired connections are hidden. Opening a source lists all
its `index_records` entries, including `/` alongside independently indexed directories.
Opening a directory lists stored immediate children, including incomplete observations,
without generating new facts. Browsing, sorting, indexed search, index deletion and explicit
index usage analysis operate on the private database. They honor the app lock and source
retirement. Library queries and sorting use stored metadata, and the management tree
does not connect or subscribe to filesystem observers. Rows keep their type icons until
a preview is available. With thumbnails enabled, file rows and search results reuse
the ordinary memory and disk caches. A cache miss can generate a thumbnail for a
directly readable local file whose size and modification time match the index.
Remote previews use cached images only. APK parsing, file sniffing and link probes stay
disabled. This management view does not make incomplete data eligible for automatic
properties/usage reuse.

Index root, source, directory and file properties expose only the shared Basic tab.
They show stored modification times and direct child directory/file counts (unavailable
when absent), plus recursive totals from private libraries, including in
usage maps; opening properties never connects to the source, scans files, reads Unix
metadata, extracts media details or computes hashes. Source and all-library summaries
exclude nested task roots when combining totals to avoid counting overlapping records twice.

Directory rows show stored recursive directory/file counts and bytes. Counts use the
ordinary fixed icon slots, hidden zeros and `999+` formatting. Cached index listings use
the ordinary sort/grouping path and directory overrides; changing sort preferences resorts
them without reading the backend. Date ordering uses the displayed record timestamp for
explicit scan roots, otherwise filesystem mtime. Explicit scan roots
show the record's finish/start time in green; other entries retain their filesystem mtime.
Source headings and record occurrences have distinct tree keys, including overlapping
records. Searches stay attached to the index branch and read only stored facts, with the
ordinary 5,000-result cap. An owner with search results shows an expanded chevron.
The ordinary listing stays hidden if it was closed when the search started. Tapping the
Index heading, source or directory that owns a search closes its results and folds any
open listing. In accordion mode, opening another branch folds the search unless an
expanded result is on the active or pinned branch. Search uses stored paths and skips
mount alias entries in the scope.
When the selected search directory resolves through a mount alias, only that starting
path is resolved and matching paths are mapped back under it. Independent records without a
learned parent remain searchable.
Long-pressing the Index heading offers Search all libraries.
The action-strip Search follows the selected Index heading, source, directory or index
search-result heading. Stored-data search shares the filename, size and modification-date
fields of ordinary search. The date filter and result rows use filesystem mtime.

On the main screen, tap Search when the current target has no scoped search, or long-press
Search from any target, to query saved filenames as you type. Search in Twig’s launcher
long-press menu opens the same dialog. Launchers that list Twig
Shortcut in their widget picker also offer a Search shortcut that opens the same
dialog. The filter to the left of
the input selects libraries and entry types. All libraries, files and folders are
selected on first use. Twig keeps the filters and last input in memory for the app process.
Reopening the dialog restores and selects the last input and runs the search immediately.
With an empty query and the Files filter enabled, the dialog shows up to 50 files most
recently added to the system media library. Clearing the query restores this list.
Read up to four selected libraries at a time through the private stored-data gate.
Instant search also queries the system media library (`MediaStore.Files`, external volume) with the same filename
query and merges those rows with the stored ones, so files created after the last index run are still found. The
media library contributes files only. The provider filters candidates by filename keywords before returning
them in `DATE_ADDED` order. Twig reads at most 500 of those candidates and accepts up to 50 matches. It needs no additional permission beyond the storage access Twig already requires, and any failure (denied
access, absent provider, unsupported query) contributes nothing instead of failing the search. Rows are deduplicated
by backend path. Each source publishes its results as soon as they are ready. A stored row replaces a media-library
row for the same backend path, regardless of which source finished first.
`InstantIndexSearchDialog` owns the dialog lifecycle and cancels pending opens
and queries on dismissal. `InstantIndexFilterDialog` commits filters on confirmation.
`InstantIndexSearch` runs each query with a filter snapshot, merges results on the
caller dispatcher and forwards cancellation to SQLite. `InstantIndexSearchAdapter`
binds result rows and releases thumbnails when recycling them.

The Index browser and instant search prepare the same filename query once per request
and reuse it for each library. Plain queries require every keyword in the name.
Wildcards use the same matcher as ordinary search. SQLite applies the instant search
match limit directly when its name predicate
can reproduce the matcher. Other queries read bounded batches and resume from the
last candidate's key until Kotlin accepts 50 matches or exhausts the source.
Cancelling a query also releases its worker when it is waiting for a store or library lock.
As each library finishes, merge its first 50 matches into the displayed list and
rank the combined results by keyword order, exact or prefix matches and gaps
between terms. A failed library is reported alongside results from readable
libraries. Keep the top result visible until the user scrolls. Highlight the
matching keywords in each name. Each result shows its source-type icon and library
label before its parent path, which truncates from the start in the remaining width.
The list uses the Index tree's file icons and thumbnail rules, including local
generation and cache-only remote previews.
A file tap in the Index tree or search registers the live source with the pane
and matches the path in the backend's live parent listing. The listing determines
how to open the entry, including symbolic links. Directory targets open in the live
tree. Expandable files use an existing live tree row when available. Rows omit
the size when the index has no byte count. Open failures
are shown independently of incremental search updates. A directory tap opens
that directory through Recent locations' navigation. A file long press locates
the file inside its live containing directory. Both gestures dismiss the search and
navigate in the pane where search started. Returning from an image opened by
a file tap preserves the pane location.

Index directories offer search, index deletion, usage, generation, slideshow, copy, compression
and navigation. Navigation mounts the selected directory (or a file's containing directory)
at the top of the opposite pane. File operations use the original backend identities.
Index rows, search results and current directories carry read-only UI metadata: they are
read sources, never create/paste destinations or move/delete targets. Navigation out of
the index resolves fresh backend metadata so the real directory regains its own rights.
Same-session reloads replace listings atomically, retaining visible rows, selection and
search attachments while workers run; superseded reloads are cancelled. Foreground
re-entry still checks private-library access before showing cached rows.
The Delete index action on a library directly under the Index root asks for confirmation
before removing its private database and SQLite sidecars once active readers and writers
release it. It leaves the source
connection, indexed files and scan rules intact.
Delete index is available on indexed directories below the source headings. It stops
overlapping writers, deletes the canonical scope's stored records and observations,
detaches aliases and recounts affected summaries. The confirmation dialog offers an
unchecked option to exclude the directory from future parent scans. Selecting it appends
an anchored literal pattern to the parent directory's rules. The same editor can change
or remove the pattern, and configuration backups include it. A directory without a
parent rule scope, such as a recorded `/`, only offers index deletion.
Returning to the foreground and completing generation reload visible index listings.

Explicit usage analysis from the Index tree reads stored recursive totals and bounded
current-layer details, including interrupted observations, independently of the
ordinary Use index preference. Drill-down and Back stay in the library. A fragmented source
with no recorded `/` presents its highest disjoint task roots as a virtual layer. Missing,
changed or unreadable database data reports an error; it never starts a live scan. Copy,
compression, opening a file, slideshow, regeneration and navigation to the live tree connect
to the original backend only when the user invokes those operations. Automatic reuse from
ordinary filesystem browsing retains its existing live authorization and completeness checks.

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

Schema version 11 is a disposable development format. Opening an earlier version
discards its index tables and creates an empty current layout; no records are migrated.
Files on the indexed filesystem are never affected.

| Table | Responsibility |
|---|---|
| `index_directories` | Stable integer ID, path, learned parent ID, nullable canonical target ID, metadata, listing state and summaries |
| `index_entries` | Current leaves only: directory ID, filename, optional display name, kind, size and time |
| `index_records` | One updatable record per selected scan root: run ID, trigger, times and outcome |

A directory path is stored once. Its ID survives rescans and is never rebound to a
different path. A file's identity is `(directory_id, name)`; its source path is built
only when returning results. The file table uses `WITHOUT ROWID` and has no full paths,
parent path strings, directory summary columns or historical row versions. Known
directory aliases retain their placement path/name and reference a canonical
row through `target_id`. Files and explicit scan records belong only to that target. Content lookups repeatedly
resolve matching alias prefixes: an alias's child can itself be another mounted alias.
Summaries, direct entries and traversal use the same final target while returning logical
paths under the selected directory. Cyclic mappings stop without unbounded rewrites.
Known directory symlinks use these directory rows with `is_link`; links whose target
type is unavailable remain leaf observations. Descendant symlinks are not traversed.
Hierarchical source adapters preserve
real filename components separately from optional display names. Opaque document routes
stay on live traversal until an explicit identity adapter exists.

There are no staging, version, state or tombstone tables. New Android and portable
databases expose two read-only inspection views. `index_files` shows the directory
path, real filename, entry kind, byte size and UTC modification time. `index_folders`
shows the stored directory rows with parent and target paths, readable listing and
scan states, summary counts and exclusion flags. It includes absent rows and shows
each alias row's own stored fields alongside its immediate target path. The views
share the existing schema version and are installed during database creation.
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
an index. Observations buffer at most 1,024 ordered entry/listing events, flushing on
that bound, the next callback after 50 ms, or task termination. Multiple small directories
share a short SQLite transaction; entries, missing-child cleanup and each listing state
are applied in order. The direct repository writer retains its immediate-listing API.
No database transaction or source mutex spans filesystem/network traversal,
UI emission or waiting for another task.

A directory refresh has one `refresh_run` marker. Observed child directories and files
receive the current `seen_run`. These are current-row scan markers, not row versions.
Only a complete listing deletes children not seen in that run. Partial, failed and
cancelled listings never infer deletion from missing observations. Completed directory
updates survive later task failure; uncompleted directories remain explicitly interrupted.
Incomplete observations remain stored for diagnostics and later refresh, but readers never reuse them. A failed batch rolls
back that batch only. Startup marks
unfinished refreshes and running records interrupted. There is no whole-scan rollback.

The source budget also applies during refreshes. Storage or adapter failure stops the
optional sink while the live filesystem operation continues. Root permission/listing
failure fails the task; unreadable descendant directories remain recorded with skipped
coverage. Their cached descendants are retained but excluded from totals and search.
Child symlinks are recorded without following them; an explicitly selected starting
alias such as `/sdcard` remains traversable. Local privileged listing outcomes are only
confirmed after the command succeeds. Result and entry limits remain interruptions.
Depth limits interrupt live recursive scans, while explicit generation excludes deeper branches.
Privileged recursive scans accept exit code 1 when every diagnostic identifies
a failed entry inside the scan scope. The error message can vary by provider.
Skip the affected entries and retain readable siblings. A failed selected root,
unattributed or out-of-scope errors, malformed records, abnormal exits and unfinished
diagnostic streams prevent complete coverage. This scan policy does not weaken
ordinary directory listing or copy/move error handling.
Whole-system scans starting at `/` exclude shared internal storage, USB and SD volumes
by default. The local `/` rule text covers standard storage paths such as `/data/media`,
`/storage` and routes below `/mnt`. Other detected storage mounts and views are skipped
automatically and can be included with a matching `!` exception. Explicit volume scans
retain normal traversal.
An `excluded_from_parent` directory-edge flag keeps these scopes out of root search
and usage without failing or clearing their independent saved indexes. Child summaries
remain full; readers opened at `/` apply exclusions to nested search and usage queries,
while readers opened at `/data` or a volume retain the full subtree. Generation always refreshes the selected scope; it never borrows an older completed task.
Root reads retain their recorded exclusions and do not fill excluded storage with live data.
These exclusions do not make root coverage incomplete. Application/system data below
`/data` remains included.

The initial rules for local `/` also omit `/proc`, `/sys` and `/dev`.
Additional kernel filesystem mounts and duplicate views from mountinfo remain traversal
policy; explicitly selecting such directories still permits a live scan. Bind mounts
are normalized using device plus filesystem root, preserving unique nested mounts and
locations hidden by overmounts. Stable APEX paths are preferred over versioned aliases.
Android emulated-storage FUSE views map to `/data/media` only when the mount type and
matching backing-directory identities for both the emulated root and user 0 confirm
that relationship. Inaccessible or unverified backing stores are not guessed from names.
In particular, an arbitrary inode number match across devices is not sufficient.

Local metadata maps each directory through a bounded 512-entry identity cache. Ordinary
files derive their identity from the canonical parent and filename; exact leaf mount
boundaries retain full resolution. Mount resolution uses indexed path prefixes rather
than scanning every alias, and the current entry's mapping is reused across validation.
Scan flags use sparse pages of directory-ID bits rather than sets of full paths.
Hierarchical exclusion rules retain only changed rule layers, deriving normal parents
from paths; opaque listing relationships keep their actual parent/rule paths.

The scan-start mount snapshot supplies alias edges without per-entry shell commands
and is shared by all fresh/native/privileged subtrees within the task.
Directory symlinks use available ordinary metadata/canonical paths; only an explicitly
selected unresolved link can require one privileged canonical-path query. Publication
rechecks the selected root and mount mapping. Directory identity is checked once per
route in each observation, so duplicate callbacks cannot replace a completed listing.
Static exclusions prune duplicate views before enumeration, retaining an accessible view
inside the selected scope even when its physical backing path lies outside that scope.
Access probes are batched. Native, privileged and completed-task traversal share these
exclusions, including when a remaining subtree starts a fresh streaming walk. Visited
canonical identities prevent repeat traversal; child symbolic links remain leaves for
traversal. Temporary filesystems and real disks are not excluded merely by type or name.
Mount-table failure retains the three fixed kernel exclusions. Explicitly selecting a
kernel directory still scans it normally. Expected skips do not make a scan incomplete;
result and entry limits still report incomplete work.

### Generation and directory exclusion configuration

Source and directory menus expose Generate index. It performs a fresh traversal of the
selected scope, applies exclusions and publishes its current observations. There is no
mtime shortcut, incremental-generation choice or completed-child skip option. Cancelling
leaves incomplete observations unavailable for reuse. Explicit generation runs in a foreground
service. The progress dialog and expanded notification show the current directory and observed
totals. The dialog reserves three lines for the path and two for the totals, with an
ellipsis at the end of overflowing text. During generation, the dialog ignores outside
touches and Back. Use the title bar button to dismiss it while generation continues.
Tapping the progress notification
reopens it, and the notification also offers cancellation. If a
generation is already running, the Generate index action reopens its progress. Completion
and failures use the shared operation feedback settings. The result reports known
storage and entry-count limits and read or access errors. Generation excludes branches
beyond the depth limit from coverage. Success identifies
the writer's own published scan record, including when another scan completes concurrently.

All rule text uses directory-only gitignore-style matching: `*`, `?`, component-aware
`**`, bracket ranges, backslash escapes, blank lines, `#` comments, trailing slashes,
escaped trailing spaces and `!` exceptions. A leading/internal slash anchors a pattern
to its layer; slashless patterns match names at every depth. Excluded parents are not
entered, so their internal exceptions cannot restore descendants. Ordinary files are
never filtered merely because their names match a directory pattern.

Inputs share one evaluator:

- Global rule text and its enable state apply to every source. Defaults are
  `.Trash*/` and `lost+found/`.
- Each source owns a map from normalized directory path to text in `twig_prefs`.
  Local paths share one map. Saved connections use the same SHA-256 label key as their
  database. `/` is the source rule layer and descendants have independent layers.
  Local `/` starts with kernel and standard storage paths in its ordinary editable
  rule layer. These settings are backed up with the existing preference file.
- `.twigignore` files found in actual listings are inherited from their containing
  directory. This replaces `twig-excludes`; the old filename is not recognized by the app.
- Optional `.gitignore` recognition is global and off by default. It only influences
  directory traversal, with no repository discovery or tracked-file semantics.

Layer order is global rules, ancestor layers, then the current directory:
`.gitignore`, `.twigignore`, and finally Twig-saved text for that directory. Saved ancestor
rules also apply when selecting a child directly. External file rules are read in directories
encountered during that traversal. Rules use actual listing parents, including opaque document
routes, rather than deriving parent URIs. Rule files are UTF-8, bounded to 1 MiB and opened
only when present in a live/indexed listing. Failures log a warning and retain inherited rules.

The source/directory editor uses the pane path format and places the current layer first.
Inherited rules expand as separate read-only blocks per scope. The preview shows exact
anchored paths under the current directory and keeps wildcard and unanchored rules.
Configured descendants open their own editors. The Twig directory picker adds anchored,
escaped relative patterns within the same source/scope. These controls only change
Twig settings. Reset restores the draft's defaults, including the initial rules for local
`/`. OK saves and Cancel retains preferences. Settings exposes global rules and Git
recognition. To restore observations after loosening rules, generate the index again.

Generation and filename search apply exclusions before entering directories. Properties
and usage apply the same generation rules when creating a missing index for indexed reads.
Indexed search also evaluates current rules using indexed parent/listing relationships,
reading only indexed rule-file entries and pruning directories before walking their contents.
With index use off, configurable exclusions affect only the optional recording sink.
Source alias/virtual-tree traversal policy remains independent.

### Importing a server index

FTP, SFTP, SMB, WebDAV, S3 and NFS source/directory menus expose Import index when the
full cached listing contains a regular `.twigindex.db` in that directory, even when
hidden files are not displayed. The label includes its modification time when known.
Detection never lists/stat-checks a directory or searches descendants. Local storage,
opaque/virtual sources and directory symlinks do not expose this action. Unopened
sources/directories need an ordinary listing before the action becomes available.

The selected directory is the portable database's virtual `/`. Importing at `/Media`
therefore maps `/Series/file.mkv` to `/Media/Series/file.mkv`. Existing observations or
scan records anywhere within the selected subtree require replacement confirmation.
Other subtrees are retained. Source-root imports use the same operation.

A worker downloads through the current backend to a private temporary file, bounded by
the per-source budget (256 MiB by default). This download temporarily requires space in
addition to the persistent database. Real listings authorize access before and after
download; changed size/time, SQLite journal/WAL companions, cancellation or revoked access
prevent publication. Format/application IDs, SQLite integrity, foreign keys, normalized
paths, direct parent relationships and scan-record structure are validated before deletion.
Current portable files have no directory alias targets. Remote content is never opened
using the app's cache-migration helper.

SQLite attaches the private download, preserves existing directory IDs by mapped path,
removes unreferenced old paths, and remaps parent/leaf/record IDs. Leaves are inserted with
one SQL bulk operation; directory metadata streams through a cursor and temporary SQL
maps keep memory bounded. Clearing old observations/records, insertion, ancestor recount,
budget checks and publication share one transaction. Failure or cancellation rolls it
back. Overlapping index writers block import; unrelated scopes continue afterwards.
Successful import advances the repository revision so old readers become stale. Recorded
scan times and incomplete states are preserved rather than replaced by the import time;
the completion dialog explicitly reports an incomplete imported scan, which cannot be reused.
Temporary downloads and attachments are released on both success and failure.

### Overlapping tasks and ownership

Each open source repository coordinates exclusive write scopes in memory. Disjoint
scopes can interleave short transactions. Canonical mount alias targets participate
in ownership when they are known before the scan or encountered during traversal.

If a requested scope overlaps an active writer, properties, usage and search can
finish their traversal without a database sink. Manual generation waits cancellably for the
active writer to finish, then obtains its own writer before traversing. A scan that
encounters a previously unknown alias whose target is already owned skips recording
that alias and finishes with limited coverage. The active writer's records remain
independent, and its later completion cannot publish the other scan's record.
Clearing or retiring a source disables in-flight writers so they cannot repopulate it.

## Persistent summaries

Each directory stores recursive regular-file count, directory count, known bytes,
unknown-size count, unsupported-entry count and skipped-directory count. It also stores
direct leaf/directory counts and direct known/unknown bytes for bounded usage grouping.
Publication computes children before affected ancestors using indexed direct-parent
lookups. When aliases exist, recursive SQLite queries recompute alias ancestors,
deduplicating canonical directory IDs inside SQLite; file rows are not reread and no
all-directory Kotlin object graph is built. Usage assigns shared descendants to the
first canonical sibling and then aliases, returning at most 2,000 summaries. Aliases
whose targets are already reachable cannot multiply totals, and cycles terminate.
Removing an alias removes its placement rather than the target contents.

Properties read one stored summary through the selected directory target. An unreadable directory's summary excludes its
cached descendants, while its parent still records the observed directory and skipped
count. Complete empty directories are distinct from unvisited, interrupted or failed
ones. Multi-selection removes nested/duplicate selected roots and adds their summaries.

Directory listing completion and its own summary are committed together. Task completion
recomputes affected directories and their learned ancestors once, from children upward,
using indexed direct children. This avoids recomputing a deep ancestor chain for every
completed directory. Active write scopes remain unavailable for automatic reuse. A file batch may update current observations while its
listing is incomplete, but that directory remains explicitly interrupted. Readers do
not pin old generations; an update invalidates existing normal read handles.

## Search and usage readers

Filename search streams indexed direct-child queries with a queue of directory keys.
Parent indexes bound each lookup, avoiding recursive tree materialization when Android
refills a cursor window. Leaf metadata is decoded directly from cursor columns, and each
search row shares one entry object between exclusion checks and result delivery. A visited canonical-directory set prevents cycles and duplicate alias contents. Returned
paths remain under the authorized logical entry, including lazy drill-down through aliases. SQL applies inclusive
size/time bounds while retaining directories needed to reach matching descendants;
Twig's existing matcher preserves Unicode, case and wildcard behavior. Unknown metadata
does not satisfy a bound. Results remain capped at 5,000, independently of the stored
scan state. Search checks cancellation and access as it reads directories and entries;
partial indexed output is cleared after a read failure. Scoped pane search streams
indexed hits first, then checks their live parent listings once per directory in the
background. It removes paths absent from a successful listing and retains hits when
a parent listing fails. Verification leaves the saved index intact. Index-tree offline search uses
SQL path ranges for directory and file rows, including scopes containing mount aliases.
Both indexed search paths push safe literal fragments from the keywords into SQLite
before decoding file rows. The same matcher still checks every result. The walker
keeps directory rows available for traversal and current exclusion rules regardless
of filename matches.

Only complete directory coverage belonging to a successfully completed task is reusable.
The selected subtree must be complete; an ancestor task's current aggregate may be
interrupted by a later cancelled sibling refresh without revoking untouched branches.
Imported task outcomes are normalized against the source root's coverage before storage.
Task success and selected-subtree completeness are checked separately. A nearer failed
or cancelled task blocks fallback to older ancestor coverage for its descendants.
Task coverage follows learned parent edges rather than path prefixes. A rule-excluded
edge blocks ancestor tasks; a storage-excluded edge blocks a system-root task. An
independent task at or below that edge remains eligible. Interrupted, failed, partial
and active write scopes never qualify, even through an explicit selection.
A completed listing alone is insufficient: its entire subtree must be finished.

Properties and usage have independent Use index preferences (default on). Filename search
shows a checked Use index option only when the selected directory has complete coverage
from its own task or an ancestor task. The checkbox shows the usable index's recorded
time when available. There is no global search preference. No consumer exposes
a rebuild/live-update action. Generate index belongs solely to source/directory menus.
Index labels show the recorded time in the configured date format and flag incomplete
coverage or updates. File search has separate optional lower and upper fields for
size and modification date. A calendar button next to each date field opens the
Android date picker and fills that field. Date fields and filter labels follow the
system region with four-digit years. Date bounds include each selected local day in full. Size
values default to bytes and accept K, M and G suffixes with binary multipliers.
Search results show the entered size bounds and flag incomplete or updating indexes.

With index use enabled, a covered selection returns its recorded subtree without recursive
filesystem traversal. Its intentionally excluded contents are not filled with live data.
Properties consume cached byte/count summaries directly; search streams recorded entries,
and usage loads bounded current-layer summaries/details. The current access gate still
lists the selected root before returning recorded data and validates source/access and
repository revisions throughout the read.

If the selected directory lacks reusable coverage, all three consumers scan the entire
selected scope fresh and rebuild its index, including previously indexed descendants.
They never mix cached child branches with live traversal, and never restrict recording to
branches disjoint from existing tasks. One observation writer owns the selected root.
Only a fully visited writer root can become a completed record. Properties and usage
with index use enabled follow the same whole-task completion policy as manual generation.
After publishing, properties read the stored summary and usage opens the stored layer,
so the first finished result and subsequent indexed reads use the same data. If publication
is unavailable or incomplete, the result comes from the traversal already performed.
An unfinished writer never promotes completed descendants into separate records.
Queued children with old coverage are marked interrupted rather than mistaken for visited results.
Search and index-disabled properties and usage can retain a completed root when cancelled
after its final listing.
Skipped unreadable descendants and unsupported leaves do not make an otherwise successful
task incomplete. Recording route caches are released after each listing; canonical duplicate
protection uses one route map. Reader coverage checks query indexed ancestor paths, and
active writer scopes use an ordered path index.

With index use off, properties and usage record exclusion-aware observations while
returning results from the live traversal. Whole-system live properties/usage still prune kernel virtual trees
(`/proc`, `/sys`, `/dev` and kernel mounts) and duplicate mount views; this structural scan
policy is independent of configured exclusions. Explicitly selected virtual trees remain
traversable. A completed record represents one fully live-scanned subtree from one attempt;
timestamps do not establish attempt identity. It must not combine coverage from different
attempts even if their timestamps match. Explicit generation always writes fresh observations.
Reuse leases close on completion, early limits, cancellation and failure; changing source/access
or data revision invalidates open readers.
After a successful full parent rebuild, task records in the covered descendant tree are
removed regardless of their previous outcome. Cleanup stops at rule-excluded directory
edges, and at storage-excluded edges for a `/` rebuild, preserving those directories'
independent records and all records below them. Directory/file data and external
alias-target records remain. Incomplete rebuilds do not
perform this consolidation.

After a successful direct parent listing confirms an excluded directory, its obsolete
observations are pruned when no independent record owns them. Any descendant task record,
including failed/cancelled tasks, protects its subtree; this retention does not make an
incomplete task reusable. Unrecorded sibling contents and old files on ancestor spines
are removed, retaining unvisited directory stubs, necessary path/foreign-key ancestors
and alias targets. External independently recorded alias views also protect their
canonical contents. Active scopes are left untouched. Partial/unreadable
parent listings do not perform this cleanup. Cleanup changes only private index data,
within the listing transaction; later cancellation retains these committed observations.

Properties and usage retain the 10,000,000-entry and 64-level bounds; search stops after
5,000 matching results. Usage retains only the visible layer for local and saved hierarchical sources, including
fresh scans. Live descendant entries contribute totals without creating UI nodes. Each layer holds
at most 2,000 direct directories and 2,000 leaves plus an aggregate remainder. Entering a
child uses its complete index when available or scans that child live. Previous layer
details are released; back navigation reloads them. An indexed reader keeps its revision
checks while navigating within its coverage and is closed before observing an outside
branch. Non-indexable sources/archives retain ordinary tree construction.
Rule-aware local traversals enumerate at most 128 frontier directories per batch, with
privileged shallow find commands also bounded by argument bytes. Children excluded by
rules are never submitted to the next generation/search batch. Directory timestamps do
not qualify any Android scope for reuse. Legacy find without printf retains listing fallback.

Indexed usage and pane overlays share `UsageSizes` and an immutable `UsageAnalysis`.
Directory bytes come from the supplied stored summary, preserving alias ownership;
known regular-file sizes contribute bytes while unknown and non-regular leaves contribute
zero. Navigation pages retain the original target, library and byte denominator. Reader
leases and bounded pane snapshots still have separate lifetimes.

Indexed usage opens with the root summary and direct children, without reading descendant
files or building every directory as a UI object. Entering another directory loads its
summary and direct children on a worker. Previous visible directory and file details are released.
For scopes containing aliases, usage allocates shared contents to one direct child using
the directory-only graph, preserving the parent's unique byte total. Opening that child
independently still reads its full target summary. Ordinary scopes retain bounded direct
SQL lookups. At most 2,000 direct directory summaries and 2,000 direct leaves are loaded per level;
remaining entries become one synthetic group conserving the recorded byte total.
The renderer separately limits positive tiles to 2,000 plus a remainder group. Groups
only offer parent reveal, never backend file operations.

Usage displays only positive-size tiles. The address bar's usage summary shows the
index time at the analysis root and any index status messages at every level.
Properties also display the index time and completion state.
A complete index can supply a usage overlay in the ordinary file tree. Index-tree
analysis displays sizes in the treemap and keeps the Index rows in their configured
sort order. Reader closure belongs on workers, including cancellation, back
navigation and view teardown.

## Invalidation, space and verification

Indexes are snapshots of their recorded scan time. Local writes, transfer start/end,
text saves and pane refresh/invalidation do not mark indexes changed, stop readers or
force live rebuilding. Generate index explicitly refreshes covered scopes. Missing complete
coverage still causes properties, usage and search to scan and record the whole selection;
disabling index use also retains live scanning and recording. No changed-since-scan
indicator is shown. Source/access checks, active writer exclusion and repository revision
checks remain mandatory; writes to the index itself invalidate existing readers.
Connection removal retires its source immediately. Deleting a directory's index removes its
stored subtree and recounts summaries. Remaining complete scopes stay reusable.

The current per-source budget is 256 MiB, including relevant SQLite/WAL space.
The budget covers the current tree and SQLite journal/WAL overhead. There is no staged
copy or application-maintained historical tree. Optional storage failure must not
interrupt the original filesystem task; the limit must not be bypassed. Configurable
budgets, user-facing cache cleaning and the separate management root are deferred.

`IncrementalIndexScanTest` covers full generation, rejection of partial task coverage,
whole-root rebuilding under unindexed parents with complete child tasks in all
three consumers, finished writer-root retention and rejection of descendant promotion on cancellation/search limits, rejection of
unvisited old coverage, independent consumer preferences, current-rule filtering of
indexed/live search and unfiltered property recording. Rule tests
cover saved scopes, file inheritance, escapes, opacity and optional sink failure. Dialog
checks verify the absence of generation reuse controls and read-only inherited rules.

JVM tests cover canonical target IDs, alias-first/target-first scans, external-target
ownership, alias removal, cycles, path restoration and unique usage allocation, as well as
stable directory IDs, the three-table layout, unscanned ancestors,
integer parent indexes, same/parent/child ownership, parallel unrelated workers, missing
entry protection, pending parent completion, partial batches, failed listings, reader
invalidation, database deletion, access changes and bounded lazy usage.
`FileIndexScaleTest` is opt-in with `TWIG_INDEX_SCALE_ENTRIES`; it measures batched/shared
writes, summary reads, recursive name queries and subtree refresh. The shared-write
benchmark compares cursor checkpoints and elapsed time for a selective multi-keyword
query with and without SQL filename prefiltering. The method
`measureDirectoryGraphAndFragmentedCoverage` seeds that many directories plus up to 32,768
completed tasks and measures publication, indexed coverage probes, alias usage summaries,
and offline range search against per-directory traversal on the same source with a mount alias.
`measureSmallDirectoryWriteBatches` compares the immediate and buffered writer paths
with up to 10,000 small directories containing three files each, reporting elapsed time
and actual write-transaction revisions. `measureExcludedCleanupWithIndependentRecordsAndAliasStubs`
measures pruning a large excluded subtree while retaining an independent child task
and unvisited alias/path stubs. Set `TWIG_INDEX_SCALE_REPORT` to retain
measurements outside the repository. Optional
`TWIG_INDEX_SCALE_BUDGET_MIB` and `TWIG_INDEX_SCALE_PATH_PADDING` reproduce space
pressure from long paths. When changing these environment inputs, run
`:app:cleanTestFullDebugUnitTest :app:testFullDebugUnitTest --no-build-cache` to avoid
reusing results from another configuration. Android interaction testing remains
user-operated. `FileIndexImportTest` imports a compressed sample generated by the
Rust CLI on API 24 and 34. Refresh it with `tools/twig-index/generate-import-fixture.sh`
after generator format changes and rerun the test. The test also accepts `TWIG_PORTABLE_IMPORT_FIXTURE` as the
path to a completed server-generated database for end-to-end import, properties and
search checks; use a clean test task and disable the build cache when changing it.
