# Panes, navigation and file rows

Shared rules and the task index are in [AGENTS.md](../../AGENTS.md).
Read the matching [lessons](../lessons/) before changing this area.
Update this reference in place when behavior changes.

## Pane layout

The shared `fragment_pane` keeps left-to-right geometry in every locale: tree
indentation, icons, selection buttons, grid order and path segments retain their
positions in Main and both pickers. Text retains Android's bidirectional rendering,
including Arabic file names. Row titles, including root/group names, saved server
names and Add actions, align to the left edge of their title box regardless of text
direction. Other screens keep their locale-directed layout.
The size and date text aligns to the right edge of the metadata row.
The shared size formatter shows exact byte counts below 1024 B and rounds scaled
sizes to three significant digits, omitting trailing decimal zeros. From 1000 up
to the 1024 unit boundary, it displays the whole-unit count.

App list rows keep the version to the right of the name. `AppTitleRow` caps the
version at one third of the available title width with end ellipsis, preserving
space for the name even in narrow panes. Short versions keep their natural width;
the package name remains on the next line.

`MainActivity` + two resident `PaneFragment`s (ViewPager2 was dropped; visibility
toggling + fling gestures). `Prefs.paneLayout` chooses follow-orientation (default),
single or dual panes; `Prefs.dualPane` drives visibility, focus, swipe handling and
directory-count subscriptions across Main and both pickers. In Main, toolbar visibility
follows orientation unless the default-off `Prefs.hideTitleBarPortrait` hides it in
portrait too. Hidden toolbar actions stay pinned above the strip with the same
separator, using one column in portrait and two in landscape. Action-strip density
still follows orientation. Hiding the toolbar disables and dims its bottom-placement
setting without clearing the saved placement; showing it restores that setting immediately.
Both settings participate in `uiSignature` and
configuration backups. `Prefs.hidePathBarSinglePane` defaults off. In single-pane
layouts, including both pickers, it hides a pane's address bar while that pane has
no selection and temporarily shows it below the file list with the count when items
are selected.
Dual-pane layouts always show both address bars. The setting participates in
`uiSignature` and configuration backups.
`Prefs.pathBarAtBottom` defaults off and places each pane’s address bar below its file
list in Main and both pickers, independently of toolbar placement and path-bar hiding.
Its settings row follows single-pane path-bar hiding; it participates in `uiSignature`
and configuration backups.

## Pane responsibilities

`PaneViewModel` owns expansion, selection, row identity and state publication.
`PaneNavigation` plans path reveals and reads saved locations. Independent local
reads start together. Results reach the view model in descriptor order, with a
check for Collapse All before each merge. Only the view model applies the plans.
Absolute reveals use filesystem paths. Go to Path descends from the supplied row
key by matching child names, preserving aliases and opaque backend identifiers.

`PaneProperties` and `PaneSearch` own their jobs and caches. The tree chooses which
occurrence gets attached rows, then reports the remaining owners after each rebuild.
An index reload can temporarily hide a search owner without cancelling its search.
`PaneArchive` resolves archive hosts and cached copies. The view model still decides
whether an asynchronous expansion may land. `PaneMedia` builds viewer lists and
tracks, and `PaneHistory` maps persistent locations to history entries.

`PaneFragment` connects the current view, adapter and host to the pane actions.
`PaneFileMenu` and `PaneSourceMenu` build menus. File opening and viewer return
state live in `PaneFileOpener`. File changes, transfers and archive dialogs live in
`PaneFileActions`, `PaneTransfer` and `PaneArchiveActions`. The two transfer paths
share the destination draft and session UI. Destroying a view detaches that UI
while the session continues.

`PaneSearchDialog` collects filters for live and indexed searches.
`PaneSqliteActions` owns SQL, filter, export and row editor interactions.
`PaneCommandDialog` handles command setup and script picking.
Register activity results in a stable order during
fragment construction, including launchers owned by its action objects.

## Tree navigation and protected branches

`FileAdapter` renders the visible rows.
Tapping the path bar reveals horizontally scrollable path buttons; its source icon toggles
the compact display; clicking a tree node also restores it. Buttons have square corners,
fill the bar height, omit slash separators and prefer display aliases. Only the selected
segment changes background. `pathSegments` uses
real tree keys and mount roots, retaining child segments when selecting a parent and
replacing them on another branch. `selectPathSegment` opens the selected directory with
only its direct children visible and all child directories collapsed, keeping ancestors
open; never split SAF/media-server paths. Long press and double tap still edit paths.
When a SQLite database or one of its virtual rows is selected, the bar shows its
database location. Incoming content URIs display the filename. In the expanded
bar the database is the last segment. Up from a SQLite table or result frames its
database row. Up from that row frames its containing directory when available.
Filesystem operations resume when a filesystem row is selected.
`TreeIndentation` subtracts the shallowest visible depth from display indentation,
with a shared 250 ms transition. It updates during normal scrolling. While the
scrollbar is held, the offset stays fixed and updates on release. Partially visible rows
retain their depth, and properties cards use their owner's depth. Grid cells
retain their full width.
`Prefs.autoTreeIndent` defaults on, has a settings-only toggle, participates in
`uiSignature` and is backed up with `twig_prefs`. Actual node depths never change.
Expanding a directory reuses its cached children immediately, then re-lists in the background
(`relistQuietly`) on every backend, including server and favorite roots. Only changed listings
update the rows. Native pane listings retain Unix mode and sort metadata while deferring
access checks for ordinary entries until an action or destination eligibility needs them.
Each row snapshot shares its first access result between checks. SAF, privileged listings,
symlinks, and ordinary filesystem listings keep their existing access checks. Expanded local directories stay live through inotify
(`PaneFragment.syncObservers`), including attribute-only changes such as timestamp updates.
Watcher-triggered refreshes wait for an active copy or move into a local destination
to finish. Transfer completion refreshes both panes, including after cancellation or failure.
The action strip's refresh button additionally resets the pane: it drops the file
selection together with the listing (see [Operations](operations.md)).
During a batch deleting local entries, each watching pane defers its refresh and
catches up once the deletion session ends.
The watchers stay registered while the app is in the background. Returning to the file
manager or switching the active pane quietly re-lists expanded directories in the visible pane or both
visible panes. Each backend publishes its results independently. Cached rows remain visible during the reads; collapsed branches re-list
when reopened. A refresh requested during an existing read runs again afterward.
The main activity checks storage volumes and persisted local SAF routes on IO
when resuming. Volume broadcasts and the foreground poll share this scan path;
both panes refresh their access metadata and trees when the result changes.
The tree always expands/collapses **in place**, it never "enters" a directory.
When retained row keys stay in order, the adapter computes insertions, removals and
content changes in linear time and dispatches adjacent updates as ranges. Reordering
retains the move-aware diff.
`Prefs.allowMultipleExpandedNodes` defaults off; enabling it retains other expanded
branches across folders, archives, sources and path navigation. Independent visible
loads can finish without replacing the selected destination; folding an ancestor or
Collapse All prevents pending loads from reopening hidden branches. Disabling it
restores accordion folding on the next expansion. Path buttons still collapse the
selected directory’s descendants. The setting participates in `uiSignature` and
configuration backups through `twig_prefs`.
Generic document icons in lists, grids and index results carry a short extension
label. The bitmap cache is keyed by density and label. Dedicated format icons,
saved app choices and loaded thumbnails take precedence.

Tapping a row's **icon** (not its name or chevron) is the "keep this branch"
gesture: a small pin at the icon’s upper-left marks that row as protected from the
accordion, so expanding another node does not fold it away (`PaneViewModel.keptOpen` / `toggleKeepingOpen`). The
icon is still a toggle — tapping it again collapses the branch and drops the
protection, and so do Collapse All and a path-button selection. Explicitly folding
any ancestor clears all descendant expansion and protection in either tree mode;
reopening shows only direct children while reusing cached listings. The protected node's
ancestors stay open as well, otherwise it would be invisible. Capture the clicked
row’s ancestor chain when pinning: favorites and source listings can share a file
key, and another visible occurrence must not change which ancestors are protected. With the setting above
enabled the gesture changes nothing (nothing folds anyway).

## Usage scan overlays

Returning from a usage treemap opened in the ordinary file tree keeps the existing tree
expansion and adds pane-local scan totals: proportional child-row backgrounds using the
selection color, recursive directory sizes and descending
size order within each listing. The scan target has no usage background; selected rows use
a stronger overlay over the selection background. These snapshots
live only in `PaneViewModel`, survive view recreation and never rewrite saved sort settings.
Analyzed directories temporarily render all entries as list rows, overriding global and
directory grid choices without saving changes; clearing the scan restores those choices.
`UsageAnalysis` carries the original target and total bytes through treemap navigation
and ordinary file-tree overlays. Index-tree treemaps also carry their library identity.
Archive analyses retain the visible host entry as their target even though page files
belong to a mounted filesystem.
`UsageSizes` supplies the shared byte policy: directory summaries retain the reader's
alias allocation, regular files contribute known bytes, and unknown/link/special leaves
contribute zero. Every descendant's list proportion uses the analysis total; treemap
geometry continues to distribute the current layer's rectangle independently.
Each subsequently loaded treemap layer merges its directory/file totals into the same
pane analysis, preserving earlier sibling totals. The pane retains at most 8,192 usage
values per analysis. Usage opened from the Index tree stays in the treemap.
On return, Index rows keep their recorded sizes and configured sort order.
Folding/reopening child directories, including accordion folding, retains the scan.
Folding the scan target or any ancestor discards that scan; Collapse All clears all scans.

Recursive usage, properties and filename-search scans do not follow descendant
symlinks; the links themselves remain searchable/indexed entries. This also applies
to remote backends that report link metadata, including SFTP and FTP. An explicitly
selected starting directory alias such as `/sdcard` remains
traversable. Byte totals count regular-file contents. Links and special entries
contribute zero bytes and are omitted from the treemap. The
[local file index reference](local-file-index-design.md) covers traversal coverage and
optional index observations.

Filename search, recursive properties and usage reuse only complete, unchanged coverage
from a completed task at the selected directory or an ancestor. Missing, partial, failed,
unvisited or active coverage triggers a full selected-scope scan and rebuild, including
previously indexed child directories. Properties
and usage have separate Use index settings; search offers a checked option when coverage
exists. Only source/directory menus generate indexes. Properties read stored summaries;
usage loads bounded current-layer summaries/details. Neither consumer exposes an index
rebuild action. See the [shared index reference](local-file-index-design.md) for exclusions,
scan provenance, storage, reader invalidation and access checks.

Android/data authorization indicators use IO-free path/root hints while rendering;
canonical identity and grant checks remain in the access layer. Streaming search starts
its refresh interval after each rebuild so a slow rebuild cannot trigger a repaint
for every subsequent hit.
Filename search results use the searched directory's effective sort and view settings,
including folder-specific overrides, and update when those settings change.
Completed deletions remove confirmed entries from pane search results, including
descendants for backends with hierarchical paths. Pending hits from a running
search use the same filter, and partial batches remove only successful targets.
When a pane update displaces the first visible row, the next surviving visible
row keeps its screen offset. If the viewport loses all its rows, the nearest
surviving neighbor takes its place. Explicit navigation takes precedence.

Long filenames in pane and instant index search results keep the earliest literal
match in view. Nearby matches are retained as width permits, with an ellipsis at
each omitted edge. The row still refers to the full filename.

## Directory counts

Directory counts (`DirectoryCounts`) use separate background workers for direct local
storage and other sources. Only attached rows in visible panes request probes;
prefetch does not enumerate directories. Detaching/recycling a row, hiding its pane
or stopping its screen releases that row's subscription, while another pane's
subscription to the same directory remains valid. Pending work without subscribers
is dropped. Queued counts follow live adapter positions, from top to bottom in the
displayed sort order, including after pane activation or a resort. Local entry
processing checks cancellation; an already-running blocking
backend call may finish, without holding up the local count worker. Ordinary listings
populate the shared cache, and failed reads stay unknown rather than becoming zero.
`DirectoryCountSource` optionally provides streaming count-only enumeration. SFTP
checks cancellation per entry, skips unused metadata and stops once both visible
counts reach 1000 (`999+`); rarer categories still require reaching the end to be exact.
Hidden and all-entry counts are cached separately. Never cap ordinary `list` results.
Probes have a three-second soft deadline starting when IO begins, excluding queue
wait. Streaming/local entry processing checks it; late blocking results are discarded.
Timeouts keep existing cache entries, deliver no zero and share the failure cooldown.
Ordinary expansion/refresh listings can still populate counts after any duration.
Confirmed empty directories hide their row chevron across supported backends,
retaining click/destination behavior and arrows for synthetic children. Reuse
ordinary listings even with counts disabled; extra nonlocal probes remain opt-in.

## Persistence, history and directory overrides

Persistence: connections in `ConnectionStore`, favorites in `FavoritesStore`,
preferences in `Prefs` — all SharedPreferences.
When an expanded directory, saved connection root or favorite points to a restic
repository, the pane shows a repository row. Tap it to unlock and browse snapshots.
Recent locations also record directories used inside restic snapshots, storing the repository
connection/path, snapshot selector and internal path rather than a session scheme. Fixed
snapshot metadata is frozen for display; `latest` remains a dynamic alias. Restoring reconnects
and unlocks as needed, expands the repository chain, then matches snapshot rows by path ID
(their display names are dates). Favorites and Recent share the repository unlock resolver;
a live unlocked repository needs no password prompt. Missing snapshots/listings report errors
without changing the selected directory. Newer navigation or Collapse abandons pending restores.
Favorites, websites, saved services, saved comparisons and document trees keep their
stored order within each group. Long-press a heading and choose Sort to show inline
drag handles. Jellyfin and Emby can be reordered together under media services.
When a location is opened under a hidden source, the pane shows a temporary
directory row with a loading indicator. The pane enables directory operations
after the listing succeeds. Failure or Back restores the previous selection,
and later navigation can supersede the pending listing.
Instant search also opens archives without a visible tree row in a temporary
top-level row. System Back dismisses the row and restores the previous tree and
selection, just as for a temporary directory.

Expanded favorites, services and document trees temporarily hide their children.
Websites use list rows even in grid mode. Document-tree order uses full document URIs.
New grants appear after ordered trees, and revoked grants are skipped.
If release fails, Twig hides the exact tree URI locally until the user adds it again.
The system grant can remain active.
Twig grants show `Twig · ` followed by the recent-location path, including current
connection aliases. When the user grants a tree, Twig records its connection label
and path locally for display after sharing stops. Releasing the grant clears them.
The original SAF URI still controls identity, ordering and navigation.
Dropping an item saves its order for both panes. A tap outside the drag handles or
Back restores normal expansion. Scrolling leaves sorting active.
`SortDialog` provides separate sorting and view dialogs, each with defaults or overrides
for the selected directory. Resetting one leaves the other unchanged.
Defaults remain in `twig_sort` / `twig_prefs`; `DirectoryViewStore` stores only explicit
directory overrides in `twig_directory_views` (included in `.twigbak`). Sorting and
view mode inherit independently. Each has a default-off recursive flag: a directory's own
override wins, otherwise the nearest recursive ancestor wins, then the global default.
Nonrecursive overrides do not propagate or block more distant recursive ancestors.
Resolve once per directory listing/render, without scanning descendants or persisting copies;
ordinary paths derive ancestry, while opaque paths use parent links learned from listings.
Listing identities (`mountRoots` / `keyFile`) identify the containing directory, including
favorites, servers and opaque SAF paths. `FileNode.gridMode` carries its effective view
to the adapter; directory overrides are parsed per settings refresh, not per rendered row.
Network display paths share `formatLocationPath` / `Format.pathLabel` and use
`type://server/path`; aliases follow history, raw addresses are used for favorites and
playlist exports. M3U network locations use `type://server/path`; malformed single-slash
source addresses are skipped.
Internal `scheme:path` keys remain separate from display text.

Folders come first by default. The sorting dialog can put files first in both list and
grid views. Files and folders each have their own sort key and direction. Both offer natural name
sorting by default, an alphabetical name option, and date sorting. Natural name sorting
compares consecutive ASCII digits numerically and uses fewer leading zeros to break ties.
Files also support size and extension sorting. Extension sorting uses natural name order
within an extension.

## List and grid views

Scrollable panes show a transient scrollbar while scrolling. Its square-cornered
thumb sits flush against the right edge, has a 44dp minimum height, widens inward
while held, and can be dragged to jump through the list or grid. Touches away
from the thumb continue to reach the file rows. At the left pane's right edge,
the visible thumb also accepts drag starts up to 10dp into the adjacent action strip.

Grid view (independent of the thumbnail preference): the same RecyclerView switches to
a `GridLayoutManager` and mixes spans — ordinary rows take a full span, file cells take
one column, and the column count adapts to the pane width / 96dp. Directories and
expandable items (archives) always take a full row, and tree expansion logic is
unchanged. In `PaneDirectoryViews.sortFiles`, Group thumbnails defaults to on and applies
to the regular list with thumbnails enabled and to the All files grid even with
thumbnail loading off. Turning it off mixes file types in the chosen sort order.
The media grid always groups thumbnail cells together to avoid intervening full-width
rows. The All files grid always places expandable archives first among files because
they occupy full rows. Folder position follows the selected sort in every mode.

List · Compact (view value `3`) keeps the selected file/folder sorting without media
grouping. Thumbnails and directory covers stay in the regular square icon slot,
including memory-cache hits and asynchronous loads; cached large-thumbnail shapes
do not resize compact rows. The thumbnail master switch still controls image loading.
It uses the same global defaults, directory overrides, recursion and backup storage
as the other views.

## SQLite browsing

SQLite: database files expand into dedicated table nodes; tables expand into a
pane-width virtual data grid, with row/column counts and Columns/DDL property tabs.
`SqliteSession` owns read-only source leases and bounded typed previews; `SqliteTree`
owns cancellable jobs and an eight-page cache per table. Never model tables as writable
filesystem directories or use displayed row offsets for future edits. Nonlocal sources
use disposable snapshots including WAL; opaque parents come from the tree, and failed
sibling listings cannot prove WAL absence. See [SQLite browsing](../sqlite-browser.md)
for limits, source consistency and the planned editing/query boundaries.

## Properties cards

Info card: long-press → "Properties" inserts a tab card below the file's row
(`PaneViewModel.InfoNode` + a second viewType in FileAdapter); the content comes from
`FileInfo` using system APIs only (EXIF / MediaMetadataRetriever / PackageManager;
media track details are enumerated with media3's `MetadataRetriever`).
In RTL locales, property labels start on the right, including rows with LTR values.
Copy icons sit to the left of their values, with separate spans for text and icon.
Hex digests read left to right and wrap at invisible boundaries within the value.
General offers a modification-time pencil for individual native local, SFTP, FTP
and SMB1 entries with a known timestamp, excluding known symbolic links. The
picker uses device local time at minute precision. Saving reads the timestamp
back and refreshes the parent listing. Directory edits affect only the directory.

The Unix tab offers an inline pencil, sized like the path copy icon, beside the
permission value for eligible local and SFTP entries. Its dialog groups
`r`, `w`, and `x` by owner, group, and others
and shows the resulting octal mode. Saving preserves special mode bits, verifies
the stored mode, and refreshes the property card and the parent listing.
The UID and GID rows use the same pencil for independent numeric edits.
Each dialog starts with the current ID and accepts values through 4294967294.
The other ID is preserved. A successful save refreshes the displayed ownership
and mode, including any special bits the filesystem clears during the change.
**No-full-read rule**: anything requiring a full file read is not fetched automatically
— remote APKs show no app info, and the hash tab computes automatically for local files
but requires a tap for network ones.

The Image tab offers the viewer’s Remove EXIF action below the metadata for
writable local JPEGs with removable EXIF. After removal, reload the card and
invalidate cached or in-flight hashes.

The Basic tab's Default app row shows the effective Twig or Android opener and
opens a two-tab picker. Matching type lists the built-in opener first, when available,
then external handlers for the file's open MIME. All types queries external handlers
with `*/*`. Tapping an app sets the default for that extension across both panes. Restoring
automatic selection returns to the built-in or Android opener. The row is hidden
for extensionless files. For expandable files, the icon still browses the tree,
even when the file row opens in a saved external app.

## Space map

Space map (SpaceSniffer-style treemap): `TreemapView` (hand-written squarified layout;
pinch zoom is a geometric transform and the font size stays fixed, so zooming in simply
reveals more labels) + `TreemapScanner`. `PaneTreemap` manages scans, navigation and
tile selection while the map replaces the tree in place. The back key is routed through
`MainActivity.onBackPressed → activePane().handleBack()` (up one level / exit); the
block menu and the tree's long-press menu share `PaneFileMenu.commonFileActions`. "Select" on the map
stores its multi-selection in `mapSelected`, and the sidebar's copy/move/delete prefer
it via `selectionOrCurrent()`; "Show on the other side" is
`PaneViewModel.revealPath`, expanding level by level (local and connected server
schemes only).

Usage and recursive properties share the 10,000,000-entry and 64-level traversal limits.
During a live usage scan, the pane shows the current directory below the item and byte counts.
The path reserves three lines and truncates at the end. Opening a stored layer shows a
loading status until the layer is ready.
Local and saved hierarchical usage scans retain at most 2,000 direct directories and
2,000 leaves plus a remainder group in the current layer. With index use off, a completed
traversal also keeps directory totals for the open analysis. Navigation lists the target
directory and combines its direct files with those retained child totals. The cache is
bounded to 100,000 directories and eight million path characters. Missing summaries fall
back to live traversal. Indexed navigation uses the stored layer. Both paths release
previous layer details and reload them on back. Non-indexable scopes and archives retain
ordinary tree construction. Search separately caps matched results at 5,000.

## Storage capacity labels

Local internal/removable/root shortcuts read available/total capacity asynchronously,
with independent in-flight reads and a ten-second success/failure cooldown. Connected
Dropbox, MEGA and MediaFire server rows show cached available/total space in place of the account
address on the right. MEGA and MediaFire use the account profile name when the custom label is blank,
falling back to the account email if the profile has no name. Listing the drive root refreshes the quota. A quota failure leaves the listing usable.

WebDAV server rows render `StorageSpaceSource` listing snapshots using the same capacity
format. Immediate source directories in a Twig all-sources share retain their capacity labels.
Other directories retain ordinary metadata, including when pinned. Unlimited, unsupported
and unknown quotas retain ordinary metadata.
SMB connections with a configured share show its available/total space after
connection. A whole-server connection shows capacity for each share, rather than an
aggregate. SampledStorageSpaceSource identifies these rows. They share the local
asynchronous sampler and its ten-second success/failure cooldown.
Remote labels update on listing/refresh. See [WiFi sharing](wifi-sharing.md#storage-capacity-over-webdav)
for quota semantics and protocol behavior.

### Shared Twig source rows

A marked Twig all-sources WebDAV endpoint presents its immediate source directories
with their source icons and prefix-free labels through `SourcePresentationSource`.
Internal storage, root, apps and trash use the local UI language. Paths and file names
keep their full canonical addresses; ordinary WebDAV directories are unchanged.
Available/total capacity remains visible on shared internal storage and root rows.
See [WiFi sharing](wifi-sharing.md#source-presentation-over-webdav) for the wire contract.

## Index browser

The configurable Index root displays persisted sources and their stored directory trees.
It uses separate row identities while retaining original files for operations; it never
populates the ordinary directory-listing cache. Source and directory listings reauthorize
on workers, including after returning to the foreground. See the
[local index reference](local-file-index-design.md#index-management-tree) for record-root
selection, recursive metadata, search and exclusion semantics.
