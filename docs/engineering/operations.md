# Selection, transfers and external file access

Shared rules and the task index are in [AGENTS.md](../../AGENTS.md).
Read the matching [lessons](../lessons/) before changing this area.
Update this reference in place when behavior changes.

## Selection and relative output paths

Checked files belong to a pane-owned `PaneSelection`, keyed by filesystem identity,
rather than visible adapter rows. Checks span directories and survive view
recreation; folding clears checks for rows that disappear, while other visible branches
retain theirs. Aliases share one check. The path-bar count and file context menus open a selection review
with individual removal and Clear all, including when the path bar is hidden. Directory checkbox cycles and virtual select-all
affect only their branch. The folder long-press menu offers Select all / none when
the folder has displayed children. It toggles those direct children and follows
the folder menu visibility setting. Range selection stays within displayed siblings
or a single group of search results. Within a search group, ranges follow display
order across directories.
Copy to clipboard clears the source pane's checks. The clipboard bar is hidden while
either pane has checked files and returns when all checks are cleared, retaining its contents.
The refresh button in the action strip is the pane's reset: it re-reads the listings
and drops the selection with them — the tree checks, the treemap tiles and the
properties card that described them — so a refresh always leaves a clean state. Only
the refreshed pane is reset; the other side keeps its checks.
The main action panel's Pattern dialog uses the file search name matcher on visible
direct children of the open directory. When a file search header is current,
Pattern actions and long-press inversion apply only to its displayed results,
including matches from subdirectories. Every whitespace-separated keyword must
occur in the name, in any order. `*` or `?` switches to full-name wildcard matching
and treats spaces literally. Both ignore case. Files and Folders
are independent filters. Files is on by default. Select and Deselect update
matches and save the type filters and pattern. Invert selection in the dialog
saves its type filters and flips all checks for those types. Long-press uses
the saved filters to invert the same checks. The last 20 applied patterns and
type filters are stored in `twig_prefs`.
Operations normalize selected ancestors/descendants using cached tree parents (including
opaque SAF/media paths), falling back to lexical parents only for absolute paths.
Copy/move and compression confirmations show the default-off Keep directory structure
option only when the normalized sources span multiple containing directories. The
confirmations preview output paths. `SourceLayout` starts at the highest selected/containing
directories, never adding their ancestors: `/photos/trip/a` and `/downloads/docs/b`
become `trip/a` and `docs/b`. Repeated anchor names receive stable numbered prefixes.
One shared highest directory supplies the action-strip archive name regardless of
the structure option; structured compression omits that directory inside the archive. Independent top-level directories
retain their prefixes. Compression from a file context menu names the batch after
the pressed entry (file stem or full directory name), even when multiple items are
checked. Structure/format toggles preserve manually edited names. An empty relative
archive path means pack that selected directory’s contents at archive root; files
must always have nonempty safe paths.
Frozen relative paths travel with the transfer work and its retries; intermediate
destination files fail rather than being replaced by directories. Flat compression
rejects duplicate top-level names; archive writing rejects duplicate/conflicting entry
paths in all formats, keeping an existing archive intact on failure. Destination
selection still uses the opposite pane’s current directory, independently of its checks.

In internal storage, single rename, new text file and new folder keep the name
dialog open when the destination already exists. The warning appears below the
input and clears when the user edits the name.

Local rename supports changing only capitalization. When the destination resolves
to the source spelling, the parent listing must confirm that there is only one
matching entry. If a direct rename leaves the spelling unchanged, Twig renames
through a temporary sibling and attempts to restore the original name if the
final rename fails.

## File comparison

The main action strip compares two distinct, readable checked files across both panes,
including two files in the same pane or files with different names. It uses left-pane
checks first and follows row order within a pane. Long-press reverses the inputs.
Without an eligible pair, the action compares the panes' current directories.

Directory comparison keeps its browser content left-to-right in every locale:
left/right panes and the status column retain their physical order, as do path
icons, tree indentation and selection buttons. Row names align left while keeping
bidirectional text rendering. The toolbar retains the locale's layout direction.

File compare: ★ **a listing that fails is unknown, never empty** — `scanCompare` marks such a
directory `PairState.ERROR` (no children, sync skips it), and `statSides` / `lookupChild`
report failure separately from "not found". Reading a failed listing as empty turned the
other side's contents into "extras" that mirror sync deleted (2026-09-17 review).
Both entry points dispatch a file pair to `ImageCompareActivity`
(images) or `DiffActivity` (two-column text). ★ `DiffActivity` **hands binaries and oversized
pairs on to `HexCompareActivity`** rather than dead-ending on `diff_binary` — whether a file is
binary is only knowable after reading it, so that routing cannot happen back on the compare page.
Hex compare aligns **same offset against same offset** with no resynchronisation (`HexDiff`):
inserting a byte makes everything after it differ, which is the honest answer for the case this
page is for (firmware, headers, patched binaries — structures that keep their offsets).
Two constraints that are easy to get wrong, both with tests in `HexDiffTest`:
both columns must share **one** bytes-per-row and **one** offset-digit count (otherwise the two
offset columns disagree and "the same row on both sides" is a lie), and the shorter file's column
is **padded with blank rows** (`HexPane.padTo`) — without that it bottoms out first and, since the
columns push their scroll positions onto each other, drags the longer side back up, so the tail
difference can never be reached.

## Intents, pickers and sharing files

Interop with other apps: two ways in (`SEND` → `ShareTargetActivity` "copy to…";
`VIEW` → `ViewIntentActivity` "open with Twig") and one way out
(`OpenFiles.openWith` exposes a streaming `content://` via `StreamProvider`).
Outgoing opens use `ACTION_VIEW` so readers remain visible even when editors are
installed. Writable local/SAF documents and text retain write permission to the
original; SAF uses its original document URI. The forced chooser and shortcut app
list also include edit-only components once, dispatched with `ACTION_EDIT`.
Outgoing file opens request `FLAG_ACTIVITY_NEW_TASK` on the chooser's payload
and explicit external targets so users can switch back to Twig while editing.
Network/archive and other read-only handoffs do not offer edit-only targets.
Plain shared text uses the same destination picker with an editable filename and
UTF-8 bytes carried by `ShareSourceFileSystem` as an internal data URI. Incoming
data URIs remain forbidden by `IncomingUri`; attachments take precedence over text
captions. Text sources are self-contained so retries need no Activity or cache file.
File picking, the share destination picker and the main screen share `view_panes.xml`,
`PaneLayout` and the `PaneSwitch` toolbar control: single-pane mode uses one continuous
track with the strip between panes; dual-pane mode shows both panes around the middle strip.
`PickerBrowser` shares both picker screens' navigation, strip actions and pane-switch
behavior. File picking also supports locked-source panes and retains its file/path/directory
result modes. Each picker keeps independent root visibility and navigation. The active
pane changes through the toolbar switch, or the strip switch when the title bar is
hidden. Single-pane mode also supports horizontal swipes. Only the active pane controls the destination
button, through a replaceable `enableOnWritableDir`
observer. The active side and edited filename survive Activity recreation.
`SortDialog` is shared with the main screen; picker strip actions delegate search
and history to the active pane, while compress and WiFi sharing stay hidden.
Both pickers follow `Prefs.fullscreen` through `StatusBarFullscreen`, including
resume and window-focus changes.
Copy/move and compression confirmation default to the other pane's directory
but can choose another writable directory directly in the opposite resident pane.
For copy, move, compression and extraction, confirming or cancelling restores the opposite
pane's original directory and expanded branches only if the current directory was
expanded when browsing began and was outside the favorite root rows. Otherwise the
pane keeps its last browsed location. Main temporarily pins that pane active and
shows a destination bar; source touch,
keyboard/accessibility focus and destructive/context actions are blocked while choosing.
Copy/move choose missing/read-only defaults first, followed by confirmation; Cancel/Back returns
to the source, restoring an existing confirmation or keeping the checked files.
Preserve the clipboard independently. A pane-owned in-memory draft retains sources,
mode and choosing flags across rotation; process death discards it. Other hosts keep
the directory-picker fallback through `PickerActivity`.
Confirm only writable targets outside the source directory/subtree, using the shared
clipboard destination checks. Compression permits the sources' containing directory,
while still rejecting selected directory subtrees. Its separate `CompressConfirmDialog`
retains filename, format, move mode and password in the shared `DestinationState` draft;
passwords never enter saved view state and are cleared when the draft is discarded.
Compression opens its form without a target too; "Save to source folder" uses the
known writable common parent and leaves the other target intact until replaced.
Without a usable opposite-pane target, it defaults on when that parent is writable;
the form stays open instead of entering destination selection automatically.
ZIP, 7z and tar.gz offer Fast / Standard / Store. Format and level are remembered.
For tar.gz, Store streams a plain tar and switches the suggested suffix to `.tar`.
Fast and Standard switch it to `.tar.gz` and stream through the platform gzip encoder
at DEFLATE levels 1 and 6 respectively. Both variants stream to the selected backend
in one pass. TAR has no password option. A password retained while switching formats
applies only to ZIP and 7z. ZIP/7z retain
their encryption options. Password-protected 7z defaults to encrypted file names, with
an opt-out; ZIP file names stay visible.

Both TAR variants record permission bits (including special bits), numeric UID/GID and modification
time when the source exposes Unix metadata. Local and SFTP use lstat attributes; SFTP
respects the configured connection root and has no inode change time. Bulk metadata
reads omit SELinux context lookups. Symbolic links retain their raw target, including
relative or dangling targets, and are never traversed while planning or packing.
Long/Unicode paths use POSIX/PAX extensions; unknown entry sizes and unsupported special
files fail the staged archive rather than producing malformed data. ACLs, xattrs,
SELinux labels and hard-link identity are not preserved. Android shared storage can
only supply the metadata its filesystem exposes.

Copy/move and extraction confirmations offer **Preserve permissions and owner**, default
unchecked for each new operation; the choice is not stored in preferences or backups.
Immediate transfers, clipboard pastes, duplicates and comparison copies leave it off.
The draft retains the current choice across rotation and destination selection, and background
work freezes it for retries. Modification times remain best effort regardless of this option, including directories after their children. With the option
off, source Unix attributes are not queried or copied, timestamp failures produce no attribute
warning and do not prevent move-source deletion. Native in-place moves retain their attributes.
Copy/overwrite and archive extraction share metadata restoration when enabled. Permission bits
are preserved across sources where the destination supports them.
Numeric UID/GID are applied only within a known shared ownership domain: local-to-local,
or SFTP connections to the same host/port/account even with different connection roots. Different
hosts and archives do not establish that namespace; archived UID/GID remain recorded but
are not automatically assigned during extraction. An overwrite falls back to the target's
current mode/owner when the source does not provide applicable values. `SafeWrite` also
preserves the existing mode/owner during staged replacements such as editor saves,
without restoring the old modification time.

Directories are restored after their children; streamed tar directories wait until the
whole archive reaches validated EOF, deepest first. Cancelling or failing a transfer
leaves those directories writable for retry. TAR and compressed-TAR extraction recreate
raw symbolic links instead of following them; later entry paths cannot traverse an
existing or newly created child link. Ordinary local/SFTP copies likewise copy links
without following them, and size planning never traverses those links. ZIP/7z packing
retains its existing followed-link behavior. Unsupported link destinations fail rather
than silently create an empty file. TAR hard links and special device/FIFO entries are
not restored. ZIP Unix permission bits are used when present; other formats retain the
metadata their readers expose.

Unsupported or denied metadata writes keep the completed content and are summarized in
completion feedback. Failed attributes remain in retry checkpoints. A streamed replay
queues explicit directories again even when their contents were already copied; known
completed files do not need another data transfer. A move retains its source when metadata
restoration fails. Attribute writes never chmod or touch a symbolic link's target; SFTP v3
cannot modify the link inode itself, so differing link ownership is reported as unpreserved.
SFTP modification times are recorded at server precision in completion checkpoints to
avoid retransferring completed files merely because a local timestamp had milliseconds.
Successful same-filesystem moves update the transfer's destination index when the
backend can refresh the moved name directly. If a backend declines the move, the
transfer rechecks the requested name when the backend supports direct lookup.

SFTP and WebDAV move files and directories across directories within a connection
when the destination name is free. Both request non-overwriting moves. SFTP v3 can
report cross-filesystem renames as a generic failure, so copy fallback requires the
source to still match and the target to be absent. After an interrupted SFTP rename,
the client checks the two paths before declaring success. WebDAV declines native
MOVE on HTTP 405 or 501.

FTP uses RNFR/RNTO for same-connection file and directory moves. It checks the
destination just before renaming. FTP has no portable atomic no-overwrite flag,
so concurrent writers can still race this check on servers that allow replacement.
After a rejected rename, fallback requires both paths to confirm the move did not
land. A lost RNTO reply is checked on a fresh connection before reporting success.
Long-press transfers remain immediate for valid targets;
otherwise choose a target or show confirmation. Source-size planning is shared across recreation. Native planning reads type and
size without sorting or checking per-entry access. A local directory copy can
start before size planning finishes, showing bytes copied without a percentage
when totals are unavailable. Source enumeration for copying defers access probes.
New local-to-local copies up to
8 MiB per file can write to an exclusively created final name on API 26 and later.
Writes validate the byte count and remove incomplete outputs on cancellation or a
handled failure. The final name is visible during the write. Existing targets,
larger files and owned partials use the existing resumable staging path.

The archive context menu opens a dedicated **Extract to…** confirmation with
extraction progress. It shares the destination draft, clickable path field and
opposite-pane chooser with copying and compression. The default destination is the other pane's
current writable directory. With no usable target,
show the confirmation form and default "Save to source folder" on when the archive's
own parent is writable; otherwise leave confirmation disabled until a target is chosen.
Picking a different location clears source-folder mode; cancelling the picker preserves
it, including across rotation. One top-level file or directory extracts directly into
the chosen destination. Multiple top-level entries extract inside a folder named after
the archive without its extension (including `.tar.gz` and similar compound extensions).
A conventional `./` prefix is an archive root, not a single enclosing directory.
Create/merge that folder only in the confirmed background transfer, and use the actual
folder for retry checkpoints. A same-named file is never replaced by that folder.
Preserve internal directories and keep the source archive. Passwords and nested-archive
materialization follow the existing mount policy, without expanding or navigating the
source tree. **Extract to…** streams `.tar.gz`, `.tar.xz`, `.tar.bz2` and `.tar.zst`
(and the `.tgz`, `.txz`, `.tbz`, `.tbz2` and `.tzst` aliases) into the destination
without caching an intermediate tar. A cancellable preflight scans tar headers
until a second distinct top-level entry is found; a genuinely single-root archive needs a full scan. This preflight may
decompress data but never stores it. Confirmed extraction opens a fresh forward stream,
so even interleaved directories need only one source pass. Tree browsing retains its
random-access mount/materialization policy.

Streaming extraction shows per-file progress and an indeterminate overall total rather
than scanning every entry just to calculate totals. It validates the compression trailer
before reporting success. Retries replay the stream to find entries, skip completed
writes and resume owned partials; they do not seek backward in compressed input.
Extraction uses ordinary background copy work, including
conflicts, cancellation, progress and retries. Archive-entry copies also benefit from
the shared read batch. Selecting the archive row copies the original file even when
the archive is expanded. The mounted root can still serve as the destination.
Small files (up to 64 KiB) copy on the transfer thread; larger streams retain the
pipelined reader. Both paths combine short reads before writing to the destination.

Outgoing system sharing sends directly readable local files and known-size remote
files up to 512 KiB directly. If a batch includes a larger or unknown-size nonlocal
file, prepare its nonlocal sources in a separate cache as `Transfers.Work.Share`, using `TransferService` and `TransferBox`
for progress, cancellation, background execution and notification reopening. A headless
`ShareTransfers` fragment only bridges resumed UI to the completed local URIs; there
is no separate share dialog/ViewModel. Finished shares retain their cache leases until
handoff, independently of ordinary transfer results. Preparation completion suppresses
the success toast; notification and vibration follow ordinary operation preferences,
except an entirely cached share does not vibrate.
Preparation errors still show a toast.
External `ACTION_GET_CONTENT` selections in `PickerActivity` use the same preparation
policy before returning granted URIs to the caller. Each picker owns its result by a
saved ID: other resumed screens cannot consume it or launch a share chooser. Finishing
the picker cancels its preparation and releases unclaimed results; internal imports
and path/directory selections keep their existing streaming/path behavior.
Completed files are reused by scheme/path/name/size/mtime when size and time are
known; partial files are removed on failure/cancellation. Cache hits refresh the
24-hour idle retention, and the next preparation prunes expired files except those
held by an active preparation. **Open with other app** continues to stream.

**Open as…** lets the caller pick a viewer for a file regardless of its suffix.
Text opens the source, while Web page and Markdown force their respective previews.
Archive opening probes the header before falling back to the suffix and mounts supported
archives in the tree. SQLite follows the usual read-only tree path. External fallbacks
use the selected category's MIME type on both the intent and its Twig stream URI.
**Any type** immediately offers external apps with `*/*`.
APK files, split APK bundles and installed app rows also offer **Open as archive**
directly in their long-press menus to browse the package in the tree.

File launcher shortcuts offer the built-in types plus **Default app** and **Other app**.
Default app uses the app configured for the file extension when available, then falls
back to automatic opening.
Other app uses the default-app picker with matching and all-app lists. The shortcut
stores the chosen app and MIME mode without changing the file type's default app.
Archive and SQLite shortcuts open a temporary row in the file manager.
External file opens use `application/dwg` for DWG, `application/vnd.sqlite3` for
SQLite suffixes, and `application/octet-stream` when the extension has no system mapping. These MIME rules apply to the open intent and
its Twig stream URI. Share and picker URIs retain the ordinary system extension lookup.
Twig's extension defaults (in backed-up `twig_prefs`) store the external activity
and whether it came from the wildcard query. Wildcard launches use `*/*` on the
intent while keeping the stream URI's file MIME and ordinary read/write grants.
A missing or unusable activity falls back to the normal Twig opening flow.
Incoming `content://` URIs are all carried by `ShareSourceFileSystem` (scheme `share`),
whose `openRandom` seeks through `openFileDescriptor` — so archives are parsed
streaming without materializing and video can seek.
`ViewIntentActivity` is a headless relay: it dispatches by `OpenFiles`' extension rules
(falling back to the MIME major type) to the right viewer, while archives go through
`MainActivity.mountIntent` → `PaneViewModel.mountExternal` and are mounted at the top
of the tree, expanded in place. ★ Do **not** add `FLAG_ACTIVITY_NEW_TASK` when
dispatching: the temporary read grant on a `content://` follows the receiving task
stack, so in a new stack the viewer throws SecurityException on first read. That is
also why base FileSystem registration moved from MainActivity to
`TwigApp.registerBaseFs` — these entry points can cold-start the process with no
main UI present.

## Trash

Trash: `TrashStore` keeps local shared-storage deletions on their original volume;
`DeleteUi` distinguishes recoverable and permanent deletion across pane/viewer/compare
entry points. Deletion planning folds selected descendants into their selected local
ancestor and shares parent-directory checks within the batch. With trash disabled,
it skips recycle eligibility checks. Confirmed deletions and trash purges use `Transfers` / `TransferService`
for background progress; cancellation stops between backend calls. `TrashFileSystem`
expands in the pane. Child listings validate the payload directory once and reuse
one no-follow stat per child for display metadata. The resident panes share a root
probe on resume after volume discovery. A root probe rebuilds rows only when it
changes what a pane displays. `TrashDialogs` restores or purges entries and refreshes
expanded trash directories while retaining surviving branches and the current directory.
No privileged, SAF or network fallback for recycling. See [trash safety](../lessons/trash.md).

## Transfer retries

Transfer retries: failed copy/move/sync operations offer “Retry unfinished items” directly in
the failure dialog, along with the exact failing destination and “Skip this item”. Outside
touches must not dismiss this dialog or discard its partial files. Skipping
continues the remaining entries and keeps the skipped source (including its containing move
directory); repeated failures identify the next entry independently. During extraction, checking
“Skip later failures” and choosing “Skip this item” also skips subsequent failed entries that can
be skipped individually. Archive stream failures without an entry still stop the operation.
Completion feedback reports the number of failed entries skipped. `TransferCheckpoint` belongs
to that operation in memory only; there is no task history or persisted queue. Completed roots/files are skipped on retry; owned
`twig-<UUID>.twigpart` siblings (visible to FTP listings that omit dotfiles) retain partial bytes until retry, success, cancellation or dismissal.
`ResumableWrite` is an explicit optional capability (local direct paths, FTP, SFTP, SMB1/2/3, NFSv3/v4);
other destinations use `SafeWrite` and restart incomplete files. Resume requires known source
size and modification time. Original targets survive interrupted writes; only a complete
temporary file can replace them. A moving retry must still finish a failed source deletion.

SFTP uploads pipeline bounded WRITE requests using SSHJ's uploader window and the
negotiated packet-size limit. Staged uploads record the confirmed prefix after
each copy buffer is flushed. Retry overwrites from that prefix because a server
can accept later queued writes even after rejecting an earlier request.
SFTP downloads use bounded SSHJ read-ahead for sequential copies, starting
at the local partial's offset on retry. Random reads for viewers and media
seeking use the positioned read path.

Staged regular-file transfers within one SFTP connection can copy bytes through the
server's advertised `copy-data` extension. Each completed range reports progress,
and cancellation is checked between requests and before committing the staged file.
If the extension is unavailable, a fresh file can use SSH `cp` on servers accepting exec
and `hardlink@openssh.com`. The command only sees a temporary hard link created through
SFTP inside a private destination-side directory. This requires a shared path namespace
and filesystem. Progress advances after the command succeeds and its output is validated.
Other cases and existing incomplete files use the regular stream path. Directory transfers
retain the normal per-entry conflict and metadata handling.

WebDAV downloads use one sequential GET, with an open-ended Range and verified response offset on resume.
Same-connection WebDAV copies use per-file `COPY` to a unique staging sibling, then
validate the staged and final paths with depth-zero `PROPFIND` and rename with `MOVE`.
Progress advances when each file is
committed. HTTP 405 and 501 from COPY, or from the staging MOVE for a new name,
fall back to the regular GET/PUT path.
Copies from local files and transfers from other connections with a known positive
size send a fixed-length PUT directly to a unique WebDAV staging sibling, then share
the same validation and commit path. Sources opt in when their reported positive sizes
describe the bytes yielded by their copy streams. A zero remote size can also
mean unknown length. A server that lacks staging MOVE for new files falls back to
the regular PUT path. General output streams still use a local temporary file to
determine the request length.
The current-file bar is indeterminate for unknown file sizes, while waiting for
WebDAV `COPY` or SSH `cp`, and for any unmetered deferred stream. A cache-backed cloud upload shows
preparation and upload separately. Only HTTP payload bytes advance the task total.
Upload session retries report absolute file offsets and count each position once.
The speed sampler restarts on the transition from cache to network. The dialog and
notification refresh at most five times per second and once per second respectively,
except for phase changes. Slow short reads may leave the copy pipeline after 150 ms
without waiting for a complete 1 MiB buffer.
Measurable phases and subsequent files switch back to byte progress.

WebDAV, SMB1, SMB2/3 and SFTP share the fallback for case-only rename. An explicit
name collision triggers a retry through a unique sibling with overwrite disabled.
WebDAV uses HTTP 412, SMB uses its name collision status, and SFTP uses
`FILE_ALREADY_EXISTS`. For generic SFTP v3 `FAILURE`, matching path metadata and
the actual source spelling in the parent listing must support a case collision.
If the final
destination still conflicts, Twig attempts to restore the original name before
reporting the conflict. For other final failures, Twig checks the parent listing
to determine whether the move completed or the temporary entry needs recovery.

SMB2/3 moves within one share use a non-overwriting server rename when the target
name is free. File copies within the share use SMB COPYCHUNK against the owned
staging file, reporting confirmed bytes per batch and checking cancellation between
requests. An unsupported copy falls back to streaming before any bytes are committed
to the staging file. Cross-share operations and SMB1 use the regular transfer path.

S3 copies within one connection publish complete objects directly at the target key.
Objects above the 5 GB CopyObject limit use UploadPartCopy, with progress after each
confirmed part and abort on failure or cancellation. Moves and renames publish all
destination objects before deleting their sources. A multipart move deletes its source
with the ETag used for copying and reports an error if the source changed. A cancelled
move stops between requests, preserving any source objects whose deletion has not started.

## Completion feedback

Operation completion: `OperationFeedback` tracks resumed Twig activities and checks
screen/keyguard state; a detached progress dialog does not mean the app is in the
background. Foreground completion notifications and completion vibration are
independent, default-off preferences. Background/locked-screen results retain a
notification; transfer failures also retain a notification in the foreground, independently of the
successful-completion notification preference. Cancellation still suppresses result alerts.
Completion also requests a toast regardless of app visibility.
Running transfers always keep their progress notification.
The transfer progress dialog keeps the screen on while visible.
It dims to 5% after the system timeout (minimum 5 seconds).
Touch restores the original brightness. Dismissing it
restores normal screen timeout even if the transfer continues in the background.
`Transfers.finish` handles feedback and service shutdown on the main thread before
notifying UI observers, which only refresh their views. Never decide whether to
post a result from `Transfers.ui`: completion itself clears that observer, making
the old worker-thread check race with dismissal of an open progress dialog.
Completion vibration uses alarm alert attributes, so silent ringer mode does not
suppress it and background completion is allowed. Do not substitute touch usage:
Android restricts that usage for background processes. See the
[Android haptics guide](https://developer.android.com/develop/ui/views/haptics/haptics-apis).

## Directory index generation

Local and saved hierarchical source/directory menus expose Generate index. Generation
always traverses the scope fresh with directory exclusions. Properties and usage have
separate index-use preferences; search offers index use in its own dialog. These consumers
never expose a rebuild command. The dedicated Index tree also provides generation,
stored-data search, exclusions and ordinary read-source operations. See [the index reference](local-file-index-design.md)
for stored rules, completeness requirements and whole-scope rebuilding.
