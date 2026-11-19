# File index lessons

## Fragmented coverage must not multiply work or retain an entire source graph

Promoting completed descendants after cancelling a system-root scan produced tens of
thousands of branch records while unfinished ancestors remained unavailable for reuse.
These were completed branches sharing one attempt ID, rather than duplicate copies of
file data. Record only predetermined highest writable roots after their entire branch
finishes; never split an interrupted writer into descendant tasks. Never merge branches from different attempts based on
timestamps or mark their mixed ancestors as one newly completed scan.

On a device with roughly 160,000 directory rows and 33,000 completed branch records,
reusing each branch rebuilt mount bindings and enumerated the task records again. Final
alias recounting also materialized every directory, its path and adjacency lists on the
Java heap, causing an OutOfMemoryError under the 256 MiB heap limit. A later live
properties scan also reached 250–255 MiB and spent most of its time in repeated blocking
GC. Release per-listing routing caches promptly and avoid allocating path-prefix strings
inside repeated ownership/alias checks. Once heap pressure was reduced, a live worker
still spent CPU repeatedly resolving mount scopes for the same ancestors. Bound and
cache those fixed scan-snapshot decisions; do not cache the actual reader access gate.
Generation profiling also found repeated file/parent identity conversion and blocking GC
near the heap limit. Reuse canonical parent identities, index mount-prefix lookups, retain
only changed hierarchical rule layers, and represent writer scan flags with sparse ID
bits. Verify workloads with many small directories: a 256-file buffer still creates
per-directory transactions when every listing flushes it. Buffer ordered listing events
as well, with bounded queues and atomic state/content application; never hold a database
transaction across filesystem reads or UI callbacks.

Sharing a walker does not bound its consumers: properties added cached subtree totals,
but the mixed usage fallback streamed every cached file into a retained treemap node and
exhausted the 256 MiB heap. Fresh and mixed usage must aggregate reused totals directly
and retain only bounded current-layer details, just like the fully indexed path. Release
previous directory details as well as file details when navigating. Close an old reader
before a live branch starts observing the same source; preserve revision checks when
continuing within that reader's coverage.

Keep coverage membership proportional to path depth/logarithmic lookup, and use indexed
ancestor queries to authorize task coverage. Index active writer scopes as well: thousands
of disjoint branches must not scan all existing writers when claiming ownership. Share
source/mount bindings within a scan and batch real listing authorization without disabling
the permission, revision or access-change gates. Store a provenance sample plus a count
for UI statistics rather than a new copy of every selection on every progress update.

Use SQLite recursive queries to deduplicate canonical IDs and compute alias totals;
do not rebuild a source-wide Kotlin directory graph for a summary or lazy usage page.
Inspect query plans: even a sparse `target_id IS NOT NULL` join can scan the entire directory
table after every write unless its existing target index is used. Keep forced-index hints
out of recursive compound terms: older Android SQLite planners can reject such queries
with `no query solution`. Verify both supported Android SQL behavior and a large directory
fixture, not only small file-entry fixtures. The opt-in directory benchmark is documented
in [the engineering reference](../engineering/local-file-index-design.md).

## Fresh parent scans must clear inherited invalidations before their final recount

BFS refreshed a parent before its children and inherited their old `known_changed` flags.
The later bottom-up recount only set positive flags, so thousands of refreshed directories
remained dirty even though all current file rows were clean. A full root generation finished
successfully but failed its reusable-reader check, displayed “Last update incomplete”, and
retained old descendant task records. When the writer's mutation revision is unchanged,
clear change flags only for its finished listings before final aggregation. Never clear
unvisited directory flags or invalidations from mutations during that scan. Test a dirty
multi-level tree refreshed in BFS order, not just an empty or single-file root.

Clearing finished listings alone is insufficient for a system-root scan: ordinary
`/data` totals still include dirty, unvisited internal storage. A later graph recount
excludes that storage but can inherit its derived flags through `/data` and `/`.
Distinguish intrinsic invalidations from inherited child flags in the existing integer
bit mask; graph recounts inspect intrinsic flags on visited canonical directories rather
than flags derived for a different coverage scope. A transient snapshot alone is insufficient:
reopening or a later recount would reinterpret saved derived flags as intrinsic changes.
Keep excluded volume invalidations intact and test both the reusable root and the
independently dirty volume after reopening.

## Nested mount aliases must resolve before direct-child queries

On Android, `/data_mirror/data_ce/null` can map to `/data/user` while
`/data/user/0` maps to `/data/data`. Resolving only the first prefix let the summary
join read the final target's bytes but queried children under the intermediate alias.
Usage consequently showed the entire 51 GiB subtree as an aggregate remainder despite
344 indexed child directories. Resolve alias prefixes repeatedly, with cycle/expansion
bounds, for both summaries and direct-child reads. Test logical child paths across two
successive alias mappings, not only a single alias selected as the root.
