# SQLite browsing and extension points

SQLite databases expand inside the existing tree. Tables and views are dedicated UI
nodes. Views follow the tables in name order and use a table icon with an eye on
the right. They support expansion, filtering, search, CSV export and schema
inspection. View rows are read-only in the browser. Copying or deleting these
nodes must never become a filesystem operation. While a table or result has focus,
file action buttons are disabled and the pane cannot serve as a transfer destination. Cell copy, CSV export and SQLite
search are available in their usual places. Only one table per database is expanded at a time, matching directory
accordion behavior; switching tables cancels the previous table's page reads and drops
its data cache. Database files retain their ordinary file actions. Recognized suffixes
are `.db`, `.db3`, `.sqlite`, `.sqlite3` and `.s3db`; unknown file types have an explicit
**SQLite** option in **Open as…**. Database browsing leases are temporary and are not restored
as directory paths after process death. Android **Open with Twig** accepts SQLite MIME
types and expands the database as a temporary row at the top of the active pane.

## Responsibilities

- `sqlite/SqliteSession.kt` owns a source lease and implements schema, count, page and
  cell reads. It returns immutable schema and typed, bounded cell previews. No Android
  views, cursors or database handles escape this layer.
- `ui/SqliteTree.kt` owns jobs, expanded tables, property tabs, pagination and viewport
  positions. Tree nodes contain result snapshots. Removing the database from the visible
  tree cancels its jobs and releases its lease. Refresh replaces schema/counts/pages
  together and preserves the surviving tables' expansion and viewport state.
- `ui/SqliteGridView.kt` renders only visible cells, fixes the header and locks each
  gesture to one axis. Data and property cards occupy the pane width independently of
  tree indentation. Vertically scrollable grids retain gestures at either scroll
  boundary. When all rows fit, vertical drags return to the outer tree; horizontal
  drags still belong to the grid. Data and Columns share alternating row backgrounds,
  scroll indicators and row selection: taps select a row, long presses open details.
  Virtual accessibility nodes expose visible cells and the same selection actions.
- `ui/SqliteInfoView.kt` provides Columns and DDL content inside the common
  `item_info_card` shell. Columns use the grid; DDL uses the common selectable text
  body with wrapping, without a grid header or cell borders. `InfoCardTabs` renders both ordinary and SQLite property tabs,
  including their typography, close action and tree indentation. SQLite content keeps
  horizontal drags for grid scrolling; tab clicks use the common page transition.
  `FileAdapter` and `PaneFragment` connect these views to the tree and menus.

## Reading and resource limits

Opening first reads only the 16-byte `SQLite format 3\0` signature. A mismatch stops
before SQLite is opened or a remote snapshot is downloaded; schema reading remains the
final validation for action-bar search availability.

Directly accessible local sources use Android's SQLite implementation with
`OPEN_READONLY | NO_LOCALIZED_COLLATORS`. The corruption callback never deletes the
source or its journals. Each operation owns and closes its connection/cursor; a long
browsing session does not retain a read transaction that could indefinitely pin a WAL.
Consequently, separate count/page/detail reads can observe separate committed states.
Refresh when another application changes a database.

Other sources, including opaque SAF documents, are materialized on explicit expansion.
The tree supplies their actual containing directory; never derive a SAF parent by
splitting its document URI. Sibling enumeration must succeed before deciding whether
there is a WAL. Copy a present `-wal` beside the database, reject nonempty rollback
journals, and reject detected size/time/WAL/journal changes during copying. These checks
are best effort, not an atomic backup of a live remote database: export a database copy
from its writer when it is changing or metadata is unreliable. Large or unknown-size
nonlocal sources use the existing materialization confirmation flow.

A single `content://` file sent through **Open with Twig** supplies only the
granted database bytes. Twig takes a private snapshot for read-only browsing and does not
probe for sibling URIs. Any changes available only in an unshared WAL are outside
that snapshot.

Android 7/8 cannot reliably open read-only WAL databases. Local WAL databases on those
versions also use a disposable snapshot. A private snapshot may be opened read/write
for WAL recovery/checkpointing, with `query_only` enabled before browsing queries;
source files are never written back. Each snapshot has a unique directory. Active leases
protect one another, closing removes their files, and opening a new snapshot removes
orphans left by a previous process.

Rows use at most 100 entries per page, reduced for wide tables to at most 4,096 cells.
Only eight pages remain cached per open table. Preserve the furthest loaded offset even
when evicting its page, so an unknown-count table does not shrink while scrolling back.
A known end bounds the scroll range. Counts have a three-second soft deadline and may
remain unknown; failure is never a zero. Native reads use a `CancellationSignal`.

Preview SQL bounds text to 256 characters and BLOBs to 32 bytes before crossing the
CursorWindow boundary. Cell details are bounded to 65,536 text characters or 32,768
BLOB bytes and explicitly report truncation, including what copying contains. The BLOB viewer uses `SqliteBlobDialog` with the shared `HexPane`.
`HexByteSource` separates row rendering from file access; `ChunkedHexSource` requests
64 KiB ranges through SQLite `substr()` and retains at most eight chunks (512 KiB).
Filtered row offsets use the same predicate/order as the grid. A reader captures its
database/search job, so refresh, replacement or closure cannot silently retarget later
chunks. Dismissal and screen destruction cancel pending reads. Type/length changes
reject a range; as with other browsing reads, concurrent same-size value changes are
not an atomic snapshot. Reopen from a stable database copy for a consistent inspection.
Save as uses the shared `SaveAsDialog` and the same reader to stream raw bytes to a
filename and writable directory chosen through Twig's picker, with foreground progress
and cancellation. It never
exports a hex dump or just the cached preview. Existing names are rejected; cancellation
or an incomplete read removes the new partial output. Leaving the source screen cancels
an active export, and pending picker drafts remain in memory only.

The text editor uses the same Save as controller with a complete encoded text snapshot.
It preserves charset/BOM, requires consent for UTF-8 conversion, and adopts the new file
only after successful writing. Later saves retain the selected parent and actual
replacement document URI, including opaque SAF destinations.

NULL, empty text and BLOBs retain distinct types. SQL identifiers are quoted centrally.
Ordering prefers an unshadowed SQLite rowid alias, then the declared primary key.
Pagination currently uses LIMIT/OFFSET; deep-offset optimization can be added behind
this reader without changing tree or renderer contracts. Encrypted databases require a
separate future reader; no SQLCipher library is bundled.

Data-grid taps select a single whole row. Selection lives with its viewport, survives
paging/rebinding and uses a softer tint so matched search cells stay distinct. Long
pressing a cell in a writable row opens its row editor. Other cells open their
text/copy or BLOB dialog. Accessibility exposes selection and
long-click actions independently. Sorting, collapsing or refreshing clears selection;
property-grid cells retain their existing click behavior.

## SQL editor

The **SQL** item in database and table menus opens a multiline editor. Table entries prefill a quoted
`SELECT * FROM ... LIMIT 100`; database entries offer recent SQL for that source.
History keeps up to ten statements per database and 32 databases; statements over
16,384 UTF-16 units are not persisted. Loading history never executes it.

SQL editing, history items, completed-query summaries and DDL reuse `CodeHighlighter`
with SQL syntax and colors selected for the app's light/dark surface; card/dialog
backgrounds stay unchanged. Live recoloring is debounced, scans off the main thread,
preserves the Editable/selection and defers during IME composition. Closing the editor
removes its watcher and cancels pending work. Shared size/line limits bound static and
live coloring; flattened summaries retain the original SQL's comment boundaries.

A query adds one result heading directly under the database, followed by the shared
data grid. Running queries show elapsed seconds; their long-press menu offers cancellation. Results support
collapse, edit, rerun, CSV column selection/export and close. They share the normal
accordion, row selection, striping, long-press cell/BLOB viewers and accessibility;
headers retain the SQL's ordering rather than applying another sort.

`SqliteSql` lexes comments, quoted identifiers/literals and a trailing semicolon to
reject multiple statements. SELECT/WITH/VALUES, EXPLAIN and an explicit allowlist of
read-only PRAGMA getters/introspection calls run through a source cursor with
query_only enabled. Original local sources retain OPEN_READONLY; existing disposable
remote/SAF and old-Android WAL browsing snapshots retain their existing recovery mode.
SQL execution does not create an additional copy of any source database. The query
path rejects PRAGMA setters, ATTACH, transaction controls and DDL/DML entry points.
Query-only mode also blocks WITH-prefixed writes before they can execute.

A statement starting with INSERT, UPDATE or DELETE opens a write confirmation and
requires a directly writable local database. The write runs on a separate connection
inside a transaction with foreign keys enabled. Errors roll back the transaction.
After commit the editor reports SQLite's direct affected-row count, excluding
trigger and foreign-key cascades, and refreshes the open database. RETURNING,
WITH-prefixed writes and multiple statements are outside the write path.

`SqliteQueryResult` consumes returned rows into a separate private result database,
using affinity-free columns to preserve runtime value types. Duplicate column names
get numbered suffixes. Android 9+ uses a bounded 8 MiB CursorWindow; older versions
use the platform window. Rows exceeding that window fail explicitly and discard the
partial result, rather than truncating values or cloning the source. Only returned
rows are copied; no INSERT/ATTACH or other write SQL runs on the source connection.

Complete reading finishes before the first data page is displayed. Result viewing
then loads bounded pages/cell/BLOB ranges from the immutable cache. SQLiteCursor can
refill its window internally, so this is ordinary cursor execution rather than an
atomic snapshot of a concurrently changing source or a guarantee that nondeterministic
expressions evaluate just once inside the platform. All subsequent view/detail/export
operations use the cached values without rerunning the query.

Each execution has an ID, owning job, immutable result lease and separate page-cache
namespace. Pages, details, BLOB ranges and CSV all read that result rather than
rerunning SQL. Rerun, close, database refresh/collapse and screen destruction cancel
its jobs and remove the result; refresh/reopen never automatically reruns SQL. Failed
or cancelled builds remove partial results. Active result
folders protect one another; a later query prunes orphan folders after process death.

## Table ordering

Tapping a data header sorts the complete table or current result set in ascending
SQLite value order; tapping it again reverses direction. Another column starts in
ascending order. The active header shows an arrow and exposes its direction and click
action to accessibility. Property-grid headers remain static.

Long-pressing a data column header offers value selection, keyword matching, a custom
condition and (when active) clearing that column. Only value selection starts the
cancellable background aggregation: `GROUP BY` that column, ordered by `COUNT(*) DESC`, limited to ten candidates.
The existing LIKE search and other column filters apply; this column's own filter
is excluded so it can be changed. Checked values outside the current top ten remain
available without inventing counts. NULL and empty text are distinct; BLOB columns
and runtime BLOB values do not offer candidates. Candidate text is bounded to
256 KiB per value; larger winners remain visible but disabled rather than filtering
on a truncated prefix. The scan can still be expensive on large tables.

Selections within one column use OR; columns combine with AND. Bound, typed predicates
preserve numeric versus text values, NULL, and the column's collation. Apply resets
selection, vertical position, and cached pages, and starts a new cancellable count.
Filtered headers show a dot and background. Clearing a column restores its values.
Paging, details, BLOB reads, sorting and CSV all share these predicates. Normal tables,
LIKE results and cached SQL results share the same implementation; filtering a SQL
result never reruns its SQL or changes its ordering. Source tables remain live reads.

Each column has either selected values or one condition; changing modes replaces that
column's previous filter. Keyword mode uses the same automatic `%keyword%` rule as
search, while a handwritten LIKE uses the exact pattern. Custom input accepts `=`,
`!=`/`<>`, `>`, `>=`, `<`, `<=`, `LIKE`, `NOT LIKE`, `IS NULL` and `IS NOT NULL`.
The editor can insert operators or accept a handwritten condition. Empty input clears
the column; invalid input leaves the editor open. Single quotes preserve text (with
SQL doubled-quote escaping); bare numbers compare numeric values, quoted numbers
compare text, and bare nonnumeric operands are text. `= NULL` and `!= NULL` normalize
to null checks. Comparisons keep text and numeric storage classes separate; LIKE
casts non-BLOB values to text. Operators come from an enum and all operands are bound
parameters, so this editor never runs arbitrary SQL or accepts compound expressions.
Conditions use the same count/page/detail/BLOB/CSV path and column markers as value
selection, including on cached SQL results. Candidate aggregation retains other
columns' conditions and ignores its own condition.

`SqliteSort` is part of table state. Sorting cancels pending page reads, clears the
page cache and resets vertical scrolling while preserving horizontal position. SQL
quotes the selected column and appends rowid/primary-key tie breakers. Pages, cell
reads, BLOB ranges and CSV export all use the captured ordering, including readers
opened before a later sort change. Normal and searched tables keep separate ordering.
Database refresh retains normal-table ordering while its column still exists.

## CSV export

Table menus export all rows; result-table menus and scoped search headers export only
matching rows. The column chooser defaults to all visible columns, supports select
all/none and requires at least one column. Output keeps schema order regardless of
selection order. Filtering still considers every searchable column.

`SqliteCsv` writes UTF-8 with a BOM, a column-name header and CRLF records. Text/header
fields are quoted with doubled embedded quotes; NULL is an empty field, empty text is
`""`, and BLOBs are uppercase `0x` hex (including `0x` for empty BLOBs). Complete values
are read in bounded byte chunks rather than through grid previews. Very large cells
use additional LIMIT/OFFSET range queries with the grid's ordering. Like other browsing
reads, export requires a stable source when concurrent writers may change its contents.

`SaveAsDialog.offerStream` shares the filename/picker, progress, existing-name checks
and partial-file cleanup with text/BLOB Save as. CSV size is unknown in advance, so
progress displays bytes written. The writer captures its database/search job; closing,
refreshing or replacing that source cancels it. Cancellation joins the reader before
closing/removing the destination. No temporary CSV or full-table byte array is needed.

## Database search

The database menu and action-bar search (when a database, table or result branch is
selected) search all tables with a bound LIKE pattern. Action-bar availability requires
a successful schema read, not just a recognized suffix. Confirmation survives collapse,
but reopening clears it until validation succeeds again. Removing the file from the visible tree also invalidates confirmation. Keywords containing
`%` are used as supplied; otherwise they become `%keyword%`. User `%` and `_` retain
their wildcard meaning. Eligible columns are cast to text, excluding
columns declared with a BLOB type and values whose runtime type is BLOB. A row matching
multiple columns counts once. Identifiers remain quoted and the pattern is never SQL.

A table or view menu searches that source. Action-bar search follows the selected
table, view or existing result branch. Selecting the database searches its tables.
Single-table results attach beneath their original table: a search summary followed by
the filtered grid directly, without a duplicate table node. The first page opens
automatically; tapping the original table closes the search. Database-wide results keep
the list of matching tables. Retry/refresh retains the scope. Filtering, pagination,
cell details and highlighting reuse the same reader.

A search-results branch reports the progressive total and includes only matching tables,
with matched-row and visible-column counts. Search counts are cancellable full scans,
without the ordinary background count deadline. Failed table scans produce an explicit
incomplete-results notice rather than being counted as empty. Filtered counts, pages and
cell details share the same predicate and ordering, so detail offsets refer to the result.
Matching cells use the shared selection background. The reader evaluates each cell's
match with SQLite against its full value, preserving LIKE semantics even when the
matching text lies outside the bounded preview; rendering never reimplements LIKE.

Normal and filtered tables have distinct node/cache identities but share the per-database
expansion accordion and renderer. Replacing or closing a search cancels its counts, pages
and details. Refresh reruns the current search; normal table expansion is preserved while
database-wide result expansion resets; a single-table result grid opens automatically
with fresh pages. Search text and results remain session-only.

## Editing rows

Long-press a data cell in a directly writable local table to open the bottom drawer
at that column. Each field shows its name beside its editable value. Numeric fields
retain their existing storage type. BLOB fields show their size, open the shared hex
viewer on demand, and accept a replacement file up to 1 MiB through Twig’s file
picker. The hex viewer shows the pending replacement when present. Imports remain
in the draft until Save. Entering text in another NULL field submits text subject
to the column's SQLite affinity.
Generated columns are visible and read-only. Snapshots, virtual tables, cached SQL
results and rows without a usable, non-null key retain the cell viewer. Primary-key
components exceeding 256 bytes also retain the viewer. A complete row must fit the
platform CursorWindow before it can be edited.

Editable pages carry the rowid or declared primary key from the same cursor as their
previews. The editor reads the complete typed row by that key. Save uses a separate
write connection with foreign-key enforcement. Within one transaction it checks the
schema and original values, binds the changed values and original key, and verifies
that exactly one row was updated. Failures roll back. A successful commit refreshes
the schema, pages, counts and active search. Dismissal discards an unsaved draft.

The drawer header switches to an empty form in place or deletes the original row
after confirmation. The table menu can also start a draft, including in an empty
table. Saving a new row leaves unspecified columns to SQLite defaults. Duplicate
inserts the displayed values plus pending edits. A manually assigned primary key
must change first. An unchanged automatic integer primary key is omitted so SQLite
can assign a new one. Other uniqueness constraints still apply. PK labels show
primary-key columns and the order of composite keys.
