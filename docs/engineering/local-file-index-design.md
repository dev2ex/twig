# On-device filesystem index — proposed design

Status: implementation in progress. The standalone persistence layer and its JVM
SQLite tests are implemented in `app/index`. Search, recursive properties and usage
now share traversal coverage handling and record eligible sources through production
observation factories. Stable local-volume and saved-account bindings enforce access
changes while scans run. Filename search now reuses authorized complete, unchanged
indexes, offers covering-scope selection and live refresh, and exposes inclusive size/date
bounds. Recursive properties and usage also reuse authorized complete indexes with
known sizes, with explicit scope selection and live update controls. Settings/storage
management remain pending. Recursive scans leave descendant
symlinks untraversed and exclude their contents from byte totals.

## Scope

Twig maintains one private SQLite database per persistent source. Recursive search,
directory-properties size calculation, and usage analysis record metadata while doing
their existing work. Later requests can reuse those observations. Users see when the
relevant directory was indexed and can explicitly refresh it.

V1 has no server generator, shared database discovery, remote database downloads or
index publication. The source is never modified to create an index. The same indexing
service accepts observations from different filesystem implementations; it does not
depend on SMB, a writable source, or globally meaningful server paths.

An index records observations over time, not current truth or an atomic source snapshot.
Opening files and planning destructive operations still validate current backend state.
V1 indexes metadata, not content, hashes, archive members, or viewer-derived properties.

## Source identity and storage

- Use a stable source ID, not `FsRegistry`'s process/session scheme or display label.
  Network sources include the persistent connection/account identity and logical root.
  Do not merge independent accounts, even if their server paths match.
- Store databases under app-private `noBackupFilesDir/file-index/<source-id>.db`.
  They survive normal restarts, are excluded from configuration/system backups, and
  can be cleared independently of connections and preferences.
- A changed connection endpoint/account/root invalidates its source binding. Renaming
  its display label does not. Removing a source removes its index after jobs/readers close.
  Local volumes need a stable volume identity; remounting another volume at the same
  path must not inherit the old index.
- Source identity includes access context where needed. Private-space indexes must
  follow its lock state, and elevated-only observations cannot become accessible after
  elevated access is disabled. Credential revocation never becomes an offline-data bypass.
- Backend paths are opaque identities. Hierarchical paths can supply ancestor keys;
  SAF/document providers use parent relationships learned from actual listings. No URI
  splitting or string-prefix ancestry for opaque paths. A backend lacking a trustworthy
  parent chain can use exact scopes until ancestry is learned.
- Initial producer adapters cover local and connected hierarchical file sources.
  Capability-specific sources retain native `SearchSource` behavior. Archive, media
  server, and snapshot backends require an explicit identity/traversal adapter before
  joining the index; a common database service does not imply identical traversal rules.

## Data model

Use Android's SQLite and ordinary tables; no additional database library or FTS
dependency. Version the schema explicitly. Two tables separate directory index management
from file observations; v1 keeps no scan-history table or historical index chooser:

| Table | Main fields | Purpose |
|---|---|---|
| `index_scopes` | `id`, `root_key`, `root_path`, `active_generation`, `indexed_ms`, `coverage_state`, `policy_version`, `known_changed`, `pending_generation`, `attempt_started_ms`, `attempt_finished_ms`, `attempt_trigger`, `attempt_state`, `start_mutation_seq` | One row per scanned directory; reusable version plus the latest update attempt |
| `index_entries` | `scope_id`, `generation`, `entry_key`, `parent_key`, `path`, `name`, `kind`, `size_bytes`, `mtime_ms`, `listing_state`, `subtree_state`, `covered_ms` | File metadata and directory coverage within one version |

Each scan includes its root row. Entry identity is unique within a scope generation;
the primary key is `(scope_id, generation, entry_key)`. Index
`(scope_id, generation, parent_key)` for children,
and metadata predicates as justified by query measurements. Paths/names retain their
backend spelling. Unknown size/time is NULL, not zero. Track unsupported entries and
listing errors as coverage failures rather than silently discarding them.

Do not persist total bytes, file counts, directory counts, or unknown-size counts in
either table. Compute them from the selected subtree's file observations when requested.
`covered_ms` is when that directory's subtree traversal completed, not
the time a much larger ancestor scan eventually finished. Names coverage and metadata
availability are separate: unknown file size does not invalidate a complete name listing,
but prevents claiming an exact recursive byte total.

One source database may contain overlapping scopes, such as `/share` and `/share/Movies`.
V1 deliberately permits duplicate observations across scopes to keep each generation
independent. Store only the active and in-progress generations, plus old versions pinned
by readers, and measure overlap cost.
Do not introduce a global deduplicated entries table until its invalidation and merge
rules justify the added complexity. V1 does not require depth-first contiguous IDs:
ordinary parent relationships support streamed updates and opaque paths.

## Collecting and committing observations

All three existing recursive tasks feed the same observation sink in bounded batches.
Searching with an existing index only reads it; no new scan means no new update timestamp.
Showing a file's ordinary properties does not start recursive work: attach only to the
existing directory size/count calculation. Usage scans can collect their full traversal.
Ordinary expansion is not an additional v1 producer.

Set a new `pending_generation` and latest-attempt fields on the directory's scope row.
Successfully enumerating a directory replaces its
direct listing within that staging generation; it does not yet prove that descendants
were visited. Record listing and subtree states separately: complete, partial, unreadable,
or unvisited. Derive subtree coverage bottom-up without persisting aggregate counts or
sizes. Query-time totals count logical regular-file lengths and directories, excluding
the root itself, and remain partial if enumeration or required sizes are missing.
Record symlinks without following them; exclude
special-file contents and never escape the selected scope through a link.

On completion, atomically switch `active_generation`, its coverage/time and changed state
in a short transaction. Readers pin
their generation using an in-process lease; old rows are deleted only after leases end.
Do not hold one SQLite transaction open during network traversal. Serialize database
writes per source and permit only one indexing generation per scope; requests can join
the existing scope job without ownership of its cancellation. Filesystem tasks may still
run independently; indexing must not queue an interactive search behind an unrelated
usage traversal. Keep database I/O off the main thread with bounded queues/backpressure.

A failed/cancelled/limited scan cannot replace a previous name-complete scan of that
scope. Update only the latest-attempt fields and discard its staged entries. V1 deliberately
does not salvage completed child subtrees from that failed refresh. If no complete active
version exists, a new partial generation may become active, explicitly labeled as partial;
its fully covered child subtrees can serve child requests. Never merge versions.
Completeness for activation means complete name enumeration; unknown sizes remain
explicit. A successful newer version replaces older metadata even if some sizes are now
unknown; do not silently resurrect old exact totals. The user can choose another covering
scope or refresh if exact statistics are required.
Process death leaves the old active generation intact; prune orphan staging rows on open.

Search depth/result limits and usage entry limits must propagate to coverage. A search
that stops at 5,000 results must never become a complete directory index. Listing errors
currently swallowed by scanners need to reach the observation sink. Do not perform extra
unbounded traversal merely to finish indexing after the original task ends.

## Selecting an index for a directory

Resolve the selected directory's own scope and known ancestor scopes from the local
database, with no remote ancestor probing. For each scope's active generation, find the selected
directory's row. An absent row is unavailable coverage, never an empty directory.

Choose among candidates in this order:

1. Coverage adequate for the requested operation. Name search requires subtree name
   coverage; exact size statistics also require known sizes. Offer partial data only
   explicitly when adequate candidates exist, or with a clear incomplete status otherwise.
2. Newest `covered_ms` for the selected directory, not database modification time or
   an unrelated ancestor's scan completion time. Use a local generation sequence to
   break ambiguous ordering if the device clock changes.
3. For equal coverage time, the nearest scope, then a stable scope-ID tie breaker.

Flag known mutations/access changes separately from elapsed age. A candidate with known
changes is not silently selected as reliable just because its timestamp is newest. If
all candidates are known stale, offer their recorded data with a changed-since-scan notice.

The chooser shows scope root, relevant directory coverage time, completeness and known
changes. Users can select another covering index or live scanning. Use one generation
per request; do not implicitly union overlapping generations with different coverage.
Selecting another scope is request-local rather than a hidden permanent preference.

For example, `/share` scanned yesterday covers Movies, and `/share/Movies` scanned today
also covers Movies. Queries below Movies use today's complete observation. If today's
Movies attempt failed, yesterday's complete observation remains selectable/default over
partial data, with the failed refresh attempt shown separately.

## Search, properties and usage behavior

Scope queries through parent relationships (recursive queries where supported, otherwise
batched descendant enumeration in the repository). Escape neither paths nor SQL by hand:
use bound identities and values. Bound sizes/dates filter before name matching. Stream
names through Twig's current matcher to preserve Unicode/case/wildcard semantics; SQLite
default LIKE is not a replacement for the existing matcher. Return cancellable batches,
and show result truncation independently of the underlying index's coverage.

Properties compute `SUM` and conditional counts from the selected generation's subtree,
including a separate count of files with unknown sizes. Empty complete subtrees report
zero; missing or partial coverage never becomes confirmed zero. Usage loads the needed
subtree observations in bounded batches and folds totals in a worker, retaining only the
directory summaries and visible detail required by the renderer. Avoid one full descendant
query per child and avoid constructing the entire index as UI objects. Query-scoped
in-memory totals are allowed; no persistent aggregate columns are required in v1.
Unknown-size branches remain visible outside proportional size calculations. Expose
partial known totals as partial, never as exact or confirmed zero.

The shared `AuthorizedIndexRead` pins one generation and checks current source access,
lock state and mutation revision before/after reads and in entry batches. Automatic
properties/usage reuse requires exact totals; partial, changed or unknown-size snapshots
require explicit selection. Selected-directory listing failures report a read failure;
they never become a confirmed empty directory. Multi-selection removes overlapping roots
and reports mixed indexed/live provenance.

`IndexedUsage` folds one subtree traversal on a worker, retaining directory summaries
and at most 2,000 direct leaves for the current directory. Navigating probes current
access and loads that directory's details; the previous directory's leaf objects are
released. Omitted leaves become one synthetic group preserving their known byte total
and unknown-size count. The renderer also caps live/indexed positive tiles at 2,000 plus
a remainder group. Groups offer parent reveal/live update rather than file operations.
Zero/unknown-size entries remain available from the header menu outside proportional
tiles. Updating scans the currently displayed directory. Cancellation and view teardown
release the pinned reader off the main thread. Only exact, unchanged results supply
pane usage overlays; indexed overlays include directory summaries and loaded leaf details.

Display index provenance near the search controls, in recursive properties, and in the
usage header, for example: `Indexed 2 hours ago · Complete · Update` or
`Indexed yesterday · Partial · Update`. The detail/chooser can reveal the supplying scope.
Show last successful coverage and last failed attempt separately. Only three common
actions are needed: use index, scan now/update, and choose another covering index.

`Update` always scans the currently requested directory, not its possibly huge supplying
ancestor scope. It creates/refreshes that directory's own scope, streams live results to
the requesting UI and records them at the same time. No index means the existing live
task runs and builds one opportunistically. No automatic age-triggered full rescans in v1.
Old results can remain visible with a refresh indicator until replacement is ready.

## Freshness and maintenance

Twig copy/move/delete/rename/create operations mark intersecting scopes as known changed.
Capture both source and destination when applicable; a directory rename affects indexed
descendants too. Do not immediately delete or rewrite arbitrary cached subtrees in v1.
Capture a monotonic source mutation sequence at scan start. Activation must preserve
intersecting invalidations occurring during traversal; successful completion cannot
blindly clear a changed flag. Conservatively mark the new generation changed when an
intersecting mutation occurred after its start. Changing access context invalidates
the binding rather than merely marking cached data old.
FileObserver events may mark local scopes changed, but cannot guarantee freshness while
Twig is stopped. Remote external changes remain unknown until another scan. Age describes
observation time, never a freshness guarantee. Do not use parent directory mtime alone
to reuse child size/mtime observations.

Clear indexes per source or all sources from settings. Never silently evict explicitly
retained active scopes; show index bytes and provide scope-level removal. Clean obsolete
generations automatically. Bound database growth with a measured storage budget: when
it is reached, stop optional observation writes and retain prior usable generations,
reporting that the live result was not fully indexed. The original filesystem operation
must continue if indexing fails, including storage exhaustion. V1 adds no background scan
scheduler or per-file stat beyond metadata already needed by the producer.

## Persistence API and integration boundary

`app/index/FileIndexStore` owns repositories under `noBackupFilesDir/file-index`.
There must be one open store owner per source database; a second owner is rejected
before startup recovery can touch an active producer's staging data. Call these
blocking APIs from workers. The production adapter initially allows 64 MiB per source
binding, including staging/WAL pressure. Reaching it stops optional recording without
interrupting the live task or evicting active scopes. Larger budgets and user-facing
storage management remain pending.

`FileIndexSource.of` hashes length-framed backend, persistent identity, logical root
and access-context fields. It accepts no display label or session scheme. This is an
identity primitive, not an authorization check. `FileIndexes` supplies the production
bindings described below; the storage API alone cannot authorize access. Indexed
search passes through the production read authorization gate described below.

`FileIndexRepository.begin` creates one scope's pending generation. A busy scope
returns no writer immediately; the independent filesystem task must continue. A
producer can also skip indexing if storage is unavailable. There is no shared-job
joining API yet. `FileIndexWriter.listing` takes the actual parent key, all observed
children (as an iterable), listing coverage and completion time. It writes batches of
256 entries and disables only the sink on write/adapter failure. Every directory,
including an empty one, needs a listing event. Repeated listings, duplicate identities
and traversal through a symlink are rejected. An unlisted directory stays incomplete.
`observe`/`listed` provide the equivalent streaming API without constructing a
whole-directory metadata list. Parent-before-child entry events can remain in one
bounded buffer, including pre-order privileged traversal. Listing completion flushes
that buffer before updating directory coverage. Producer cancellation must close the
writer; limits must call `finish(LIMITED)`.

Normal termination derives subtree coverage bottom-up from listing states. Each
directory retains the latest completion time within its own subtree, rather than
inheriting the scope's final activation time. `depth` is a derived structural column
for this fold; it is not an aggregate. `last_generation` allocates a monotonic sequence
across attempts and scopes; `mutation_seq` preserves changes during a pending scan.
Neither table stores recursive byte or entry-count totals.

`candidates` finds exact directory identities in active generations and ranks coverage,
known changes and directory coverage time; statistics callers can additionally require
known sizes. It performs no backend ancestor probes. Acquisition rechecks the active
generation and returns a closeable `FileIndexReader` lease. A lease can keep reading
an old generation after refresh. Reader iteration streams metadata through a supplied
name matcher after bound SQL size/time predicates; truncation is returned independently
of coverage. Totals distinguish unknown sizes and unsupported entries from zero.
These APIs report partial/changed data. Search explicitly presents their status and
automatically selects only complete candidates without known changes.

`markChanged` accepts changed keys, their learned ancestors and affected scope roots.
Directory moves/deletions whose descendant scope relationships are unavailable must
conservatively invalidate the whole source. Scope removal hides data
from new readers immediately and deletes it after producers and leases finish. A
successful refresh prunes unleased old generations. SQLite page limits and write
budget checks stop optional writes while retaining prior active data; freed pages
remain reusable. Store close requires producers and leases to have finished.

## Live traversal observation adapters

`TreeObservation` in `core-fs` is a traversal event contract, not a mandatory backend
capability. It carries entries with actual listing parents and explicit directory
listing results/times. `LocalFileSystem.walk` and `PrivilegedFs.walk` report stop/depth
limits and failed listings separately from returned entries. The app's `walkTree`
shares this policy across search, directory statistics and usage analysis. Native
`SearchSource` queries keep their existing behavior and do not create a sink.

`scanSearch`, `scanDirStat`, `scanSelectionStat` and `TreemapScanner` accept an optional
`ScanObservationFactory`. It runs on the traversal worker after the actual root is
known. `FileIndexObservation` adapts these events into bounded writer calls; its caller
must inject stable keys and explicit metadata mapping from the authorized source.
Failure to open optional storage, write failure or mapper failure leaves live task
results intact. Cancellation propagates, discarding staging data. `PaneViewModel`
installs production factories for search and recursive properties; `PaneFragment`
installs one for usage. Ordinary directory expansion does not write an index.

All three scans skip descendant links. An explicitly selected starting directory link
(such as `/sdcard`) remains traversable. Local size scans use one `lstat` per entry,
retaining link/type information and unknown metadata after syscall failure. Their
byte totals include regular files only; usage retains link/special entries as zero-size
leaves. Remote usage folds parent-first observations bottom-up instead of recursively
calling one scanner per child. Parent handles from routed SAF listings stay intact.

Privileged traversal retains one streaming `find` process per unreadable subtree,
NUL-separated filenames and EOF exit-status verification. Successful pre-order streams
record empty directories and retain the observed subtree completion boundary for each
directory; callbacks wait for process success before claiming complete listings. A
non-zero exit conservatively marks all directories from that process incomplete, since
the stream cannot identify which listing failed. It does not salvage purportedly
complete child coverage from that process. Older `find` implementations keep the
per-directory listing fallback and propagate non-zero or malformed listing results.
No additional recursive traversal is started to finish an index after a live task stops.

## Production observation bindings

`FileIndexes` resolves bindings on recursive-task workers. Local paths use the longest
containing reported volume, canonicalizing the selected root once; per-entry keys are
volume-relative and require no extra stat/canonical-path request. An explicitly selected
alias such as `/sdcard` shares its target scope. Internal shared storage includes the
Android profile serial; removable storage requires the OS volume UUID. Unknown volume
identities and paths outside supported roots remain live-only. Known nested mounts do
not inherit the enclosing volume identity. On Android 11+, public-volume recording
requires all-files permission or the explicitly enabled privileged provider; scoped
media grants do not constitute a directory-wide access context. Private space remains
eligible under its own app-private identity.

Local permission/grant snapshots and elevation mode/UID partition source identity.
Permission changes, remounts, changed canonical roots, locks, elevation changes or a
replaced filesystem instance prevent publication. Cross-route SAF observations disable
only the optional sink; opaque providers need their own identity adapter.

Saved FTP/SFTP/SMB/WebDAV/S3/NFS accounts get random binding UUIDs in a separate
`ConnectionStore` preference catalog. Display renames and first-time SSH host-key
learning retain the binding. Endpoint/account/root/credential edits, replacement of a
known host key, removal and backup import retire it. Comparison uses decrypted access
fields in memory; no password-derived fingerprint is persisted. Session schemes never
enter persistent identity. Retired bindings are revoked synchronously; worker deletion
hides old scopes immediately and waits for active producers/readers before closing and
removing database sidecars. Removed/re-added accounts receive new UUIDs.

Every event checks lock, binding revocation and filesystem instance. Finalization also
checks current permission and volume context, discarding staging on changes or failed
checks. Index failures never prevent saving connection configuration. Network listing
size zero is conservatively unknown except for SMB, whose listing contract distinguishes
empty files. Local zero is known when Unix metadata succeeded. No adapter adds remote
stat calls to resolve ambiguous size/time metadata.

## Indexed search and read authorization

The search dialog loads covering scopes on a worker. It defaults to a complete scope
without known changes, or a live scan when none qualifies. The chooser also offers
partial/changed snapshots explicitly. A default choice is re-evaluated at execution;
only a deliberate chooser selection can request recorded partial/changed data. Hints
include the persistent source ID and generation and cannot be applied across sources.
Disappeared or refreshed choices fall back to a live request. Each request leases one
generation and never unions overlapping snapshots.

Before returning candidates or names, `FileIndexes` resolves the current binding and
performs one real listing of the selected directory to validate current grants/login.
Cached permission flags and optimistic `resolve`/`stat` cannot authorize reads. There
are no remote ancestor probes or per-result stats. Local volume/canonical-root and
permission context, lock, revocation and filesystem-instance checks continue during
iteration and at completion. A stale SSH trust snapshot cannot authorize indexed reads;
after first-time key learning, a refreshed registration snapshot or reconnect may be
needed before recording or reuse. Optional storage failures before indexed output preserve live
search; access changes or failures after indexed output clear results and stop the
request. Native `SearchSource` backends retain their server search behavior.

Search controls and the result row/stats show recorded time, completeness, known
changes, incomplete/running update attempts and result truncation independently. The
result row menu offers scope selection and `Scan now / update index`; refresh scans
only the requested directory, even when an ancestor supplied the index. Reading alone
never advances its timestamp. Results preserve the selected local alias and directory
symlink UI type; directory links remain leaves for traversal and totals. Traversal
policy 2 rejects older observations whose symlink directory type was ambiguous; these
private development indexes become available again after a live scan.

Size input is an inclusive byte range, such as `1024..1048576`; either endpoint may be
blank, and a single value means equality. Modification dates use `yyyy-MM-dd` and the
same `..` range syntax. The upper date includes its entire local calendar day, including
DST transitions. Invalid or reversed bounds keep the dialog open. SQL applies index
size/time predicates before the existing Unicode/case/wildcard matcher. Live traversal
uses the same metadata-availability rules and filters before its 5,000-hit limit, while
still observing every visited entry. Missing size/time never satisfies a bound.

Mutation notifications increment a process revision synchronously and coalesce database
invalidation on a worker (200 ms). Candidate/read requests flush pending changes before
selection; changes during reads stop them, and changes during scans preserve the changed
flag at activation. Local write notifications, transfer start/end (including partial
failures), text replacement start/end, pane mutation invalidation and manual refresh
currently conservatively mark **all stored sources** changed, including sources not yet
opened in this process. This may cause extra live scans; narrower learned-subtree
invalidation can follow. No file contents or aggregate totals are rewritten. External
writes and changes while Twig is stopped remain unknown, so age is never a freshness
guarantee. Remote mutations outside these app entry points need explicit hooks before
their state can be described as known changed.

## Implementation order and verification

1. Source identity, database schema, observation sink and generation lifecycle.
2. Connect live search/properties/usage traversal to the sink, preserving error/limit states.
3. Candidate selection, indexed name/size/time search, provenance and manual update.
4. Database-backed properties and usage consumption (implemented).
5. Settings and storage management (pending).

Keep `FileIndexRepository`, `FileIndexWriter`, and `FileIndexReader` outside UI rendering;
inject source identity/parent mapping rather than adding mandatory methods to every
filesystem. The SQLite browser remains independent from this private persistent store.

Test complete/partial parent selection, a directory absent from an ancestor scan, failed
refresh preserving old data, cancellation/process death, generation leases, reconnects,
opaque parent identity, revoked access, mutations, NULL metadata and index-write failures.
Benchmark 100k/1m entries, overlapping scopes, two-character Chinese names, short keywords,
wildcards, subtree queries, peak memory and write overhead. Ordinary B-tree indexes do
not accelerate arbitrary substrings: add a measured name index only if local scanning
misses the latency target. Android interaction testing remains user-operated.

## Reproducible host scale experiment

`FileIndexScaleTest` is opt-in: set `TWIG_INDEX_SCALE_ENTRIES=100000` or `1000000`,
optionally set `TWIG_INDEX_SCALE_REPORT` to a text output path, then run
`./gradlew :app:testFullReleaseUnitTest --offline --tests '*FileIndexScaleTest' --rerun`.
It uses native SQLite through Robolectric API 34 and an explicit 512 MiB experiment
budget. Entries are streamed into ten directories, with two-character Chinese names,
known times and every seventeenth size unknown. Queries check counts and NULL handling;
name matching uses the same compiled matcher as live search. A second `/g3` scope
measures 10% overlap, followed by a full root refresh while retaining the old version.

Representative Linux/JDK 17 host run (2026-11-16); these are **not phone timings**:

| Metric | 100k regular files | 1m regular files |
|---|---:|---:|
| Initial generation write | 822 ms | 5,479 ms |
| Database + sidecars after write | 18.6 MiB | 190.9 MiB |
| Whole-root totals | 445 ms | 4,858 ms |
| Chinese substring, first 5,000 hits | 212 ms | 1,934 ms |
| 10% subtree totals | 20 ms | 182 ms |
| Subtree wildcard with size/time bounds | 55 ms | 203 ms |
| Overlapping scope write | 81 ms | 527 ms |
| Storage including overlap | 20.5 MiB | 210.4 MiB |
| Root refresh | 726 ms | 7,274 ms |
| Storage peak during refresh | 38.6 MiB | 402.8 MiB |
| Worker peak RSS, baseline to final | 340 → 550 MiB | 325 → 740 MiB |

RSS includes the JVM, Android/Robolectric runtime, native SQLite and file mappings;
it is not an Android heap estimate. Phone latency/memory and a real producer's relative
scan overhead remain to be measured. The 64 MiB initial production cap accommodates
this 100k fixture's overlap plus refresh, but deliberately cannot persist the million
entry fixture. A configurable larger budget is required for that scale; silently
evicting old complete generations would violate the retention contract.

The experiment exposed a quadratic query plan: the older SQLite planner put the
entire generation before the queued parent in the recursive join. At only 10k entries,
root totals took 6.4 seconds. The recursive term now uses `selected p CROSS JOIN
index_entries e`, keeping the queued parent outside the `(scope_id, generation,
parent_key)` lookup. An API 24/34 query-plan regression requires an indexed parent
lookup. `UNION` still protects against cycles in damaged parent relationships.

## Future remote index import (outside v1)

A server may later publish a standalone `twig-index.db` at the configured source root
only, using the same two-table logical model and explicit schema version. Do not discover,
probe or import remote index files in subdirectories, even when a search starts there.
The root is the connection's configured logical root, not the server's filesystem root.
Exported paths are relative to that source root, with no server absolute paths,
credentials, local source IDs or Twig session
schemes. The importer binds those paths to the actual source root, validates containment,
and regenerates local keys/parent relationships. Opaque backends need an explicit mapping
adapter; portable relative paths are not assumed to address arbitrary document IDs.

Discovery can reuse the source-root listing or explicitly probe that one root-level file,
with first download initiated by the user. Child-directory requests can use this root
index with their normal subtree filter. Phone-generated directory scopes and local
ancestor-index selection remain supported independently of remote discovery.
Download to a private temporary file, validate format/schema/coverage, then import each
covered scope into a staged local generation. Never replace the whole per-source database
and lose unrelated phone-generated scopes. Activate each scope atomically; failed imports
leave its old version intact. Show the original indexing time separately from download time.

The producer must close/checkpoint a temporary database and atomically publish a standalone
file without required WAL/journal sidecars. Check source size/mtime around download and
validate the completed file; those checks are best effort, not a replacement for correct
publication. Later version tokens or a manifest can strengthen change detection. Provide
force download for same-size/same-time replacements. Query and statistics consumers remain
independent of whether the observations came from phone traversal or remote import.
