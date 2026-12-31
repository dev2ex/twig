# Trash and manual deletion

The first implementation (2026-10-21, issue #11) deliberately supports only ordinary,
directly writable local shared storage. TrashStore discovers internal/removable roots
through Environment and StorageVolumes. It never uses root, Shizuku, SAF, or a
copy-and-delete fallback. A plan is computed on IO before confirmation; unsupported
items use their existing direct deletion path. If a planned move later becomes
impossible, report failure and retain the source rather than changing that decision.

Each volume owns .TwigTrash with a version marker and .nomedia. UUID entry directories
contain info.json and data. Write and sync metadata before moving the source. Discover
trash only on currently available storage roots, without persisting volume paths in
application preferences or retaining notices for unplugged media. Recovery metadata
is self-contained on the volume; reattachment or an app reinstall can rediscover it.
A crash before a move or after restore may leave metadata without a payload; that is
not a deleted file. A payload with damaged metadata remains visible with its physical
path and cannot be restored using an untrusted destination. Do not adopt existing
unmarked directories or follow symlink buckets/entries.

Restores validate the original parent against the same volume, refuse an existing
name (including dangling symlinks), and require confirmation before recreating missing
parents. Both move directions prefer renameat2(RENAME_NOREPLACE), avoiding the race between
a Java existence check and renameTo. The small JNI helper shares the existing twigpty
library; old FUSE implementations use the reservation fallback described below, never
a copy/delete fallback. Pass
actual UTF-8 bytes across JNI, since GetStringUTFChars breaks supplementary filenames. Keep metadata until a purge has removed the payload successfully. Recursive
purge uses lstat, never following symlink targets. Empty only the confirmed entry
snapshot, so concurrent new trash entries survive. All TrashStore mutations share a
process lock. External filesystem changes can still make an operation fail; revalidate
at execution and do not delete on failure.

DeleteUi is shared by the pane, space map, image viewer, directory compare, and mirror
sync's target-only deletions. Move/compress source cleanup remains part of those
operations, not a second deleted-file copy. Read-only backends and failed compare
listings keep their existing protections. TrashFileSystem is a read-only virtual source
that expands directly in the pane, behind the main app unlock gate. The tree preserves
deleted folder hierarchies and lists each directory only when expanded. There is no
flat display mode. Listings do not follow symlinks. Hidden deleted files remain visible
regardless of the ordinary hidden-file preference. TrashDialogs provides restore/purge
and root-level empty actions, reads on IO, and dismisses dialogs when the pane stops.
Deleted entries also offer read-only inspection/export (properties, copy, compression,
clipboard, file opening/sharing and directory search/refresh/space map). Keep rename,
move, new-file and ordinary delete out of that menu. Properties use the entry metadata
for the original location and deletion date, the payload for its current location and
actual modification time, and retain directory counts/media details. XFile.lastModified
also uses the payload mtime so copying or packing retains the original timestamp.
Tree rows display only the deletion date, read from TrashFileSystem's listing cache
without filesystem IO during binding; do not repurpose XFile.lastModified for display. Damaged records
still expose the payload location and permit copying without trusting a restore path.
Symlinks expose properties/restore/purge only: never follow them for content or hashes.
Nested restore/purge keeps siblings and the entry recovery record; validate original
ancestors before creating missing parents, too. Disabling trash hides its tree root
and clears its expansion/current selection, without deleting any recovery data.
Re-enabling shows the root again and permits recovery. Include trashEnabled in
Prefs.uiSignature so returning from settings updates both panes. DeleteUi shows
a Use trash checkbox when enabled and eligible. It starts checked and remembers the last confirmed choice for the process lifetime. Deletion dialogs
use a red delete icon/title and only a filename or selected count; toggling the checkbox
does not expand the copy. The same compact dialog applies to purge/empty actions. Settings explain that recycling
is limited to directly writable local shared storage, excluding network and
privileged/SAF-only paths. A resumed pane refreshes expanded trash directories.

TrashStoreTest exercises real filesystem bytes and inode identity, interrupted moves,
name conflicts, missing parents, symlinks, damaged records and unplugged volumes on
API 24 and 34. Robolectric's default lstat invents stat results for missing paths and
follows symlinks; TrashOsShadow uses host Unix attributes for these tests instead.
TrashUiTest exercises cancellation, compact single/mixed confirmation, checkbox routing and restore.
Device UI verification is still user-operated, as required by AGENTS.local.md.

Run `python3 tools/test_trash_moves.py` for the production JNI source on Linux.
The source was compiled and exercised on the host with two concurrent moves to one
destination: only one wins and the losing source survives. A native probe on the test
phone also verified no-overwrite, emoji filenames and directory moves on shared storage.
This verifies filesystem behavior, not a user walkthrough of the Android UI.

Review regressions (2026-10-21): comparison scans exclude local .TwigTrash directories
with a Twig format marker, on either side. Otherwise a later mirror sync sees its own
recovery store as a target-only extra and permanently deletes it, even with Use trash
checked. An unmarked same-named ordinary directory keeps normal compare/sync behavior.
TrashFileSystem.list returns only real payloads; empty/damaged notices are nonselectable
pane action rows, not XFile placeholders that corrupt counts and copy plans. Carry
notices through Listing and include changes in quiet-refresh equality checks.
Date sorting in the trash uses cached deletion dates for files and directories via
SortSpec's date accessor, while XFile.lastModified remains the actual payload mtime.

Background deletion (2026-10-25, issue #32): confirmed manual deletions, nested
trash purges and empty-trash batches run as Transfers.Work.Delete / Work.Purge in
TransferService. The host scope owns only its TransferBox observer and completion
callback; destroying a screen detaches it without cancelling the service. A deferred
session completion refreshes a surviving host even after Hide, while notification
entry reuses MainActivity.transferIntent and the ordinary pane progress box.
Progress counts confirmed top-level items, not bytes or recursively scanned children;
the current backend call is indeterminate. Do not prewalk directories or replace
backend recursion: local/privileged/SAF/symlink semantics must stay with their owner.
Cancellation takes effect between backend calls. A failed item does not stop the
remaining batch, but errors are retained and mirror sync must not continue after
failed or cancelled deletion. Empty-trash work contains only the confirmed snapshot;
newly recycled entries survive. A planned trash move still cannot fall back to
permanent deletion. Restore remains a separate foreground dialog operation.
DeleteProgressTest and TrashUiTest cover service/notification progress, detachment,
reattachment, cancellation, partial failure, real recursive deletion, preserved
trash decisions and post-confirmation trash additions.

Empty-root visibility (2026-10-25): hide the root after a successful empty listing
with no damage notices. Probe the root on resume and mutation refresh even while
hidden or collapsed, otherwise the first new deletion cannot bring it back. Failed
listings remain unknown; damage notices keep the root visible. The root menu toggles
selection of its direct children. Selected deleted items support restore and permanent
purge; normalize away selected descendants of selected folders. Batch restoration
confirms missing parents, retains conflicting sources without overwriting, continues
other items and reports failures. Purges retain the existing confirmed-snapshot service
path. Unreadable symlinks may be selected for recovery/purge but not content export.

Both-pane recovery refresh (2026-10-25): trash management callbacks must refresh the
initiating pane and its sibling. Refreshing only the dialog's pane leaves the other
root visible after emptying, especially when it is collapsed and has no filesystem
observer. TrashUiTest exercises the real empty-menu confirmation and service completion
with both collapsed and expanded sibling roots.

Android 11 FUSE compatibility (2026-10-28): QV7203Z58G could create and sync recovery
records but every payload move failed. The cause was not missing all-files access:
the device's shared-storage FUSE rejects renameat2(RENAME_NOREPLACE) with EINVAL,
while ordinary rename works and the same flagged syscall works in /data/local/tmp.
Preserve the native errno in the reported error instead of reducing it to trash_failed.
On EINVAL, ENOSYS or EOPNOTSUPP only, exclusively reserve the destination using
O_CREAT|O_EXCL|O_NOFOLLOW for files/symlinks or mkdir for directories, then rename
over that empty reservation. Existing files, directories and dangling symlinks refuse
the reservation; concurrent moves to one name have only one winner. On failure,
remove only a reservation whose device/inode still matches; retain the source and
recovery record. All other errors, including EXDEV and permission errors, fail directly.
Both recycling and restoration use this path, retaining inode, contents and timestamps.

This compatibility path is weaker than atomic no-replace: another actor that explicitly
unlinks/replaces the reservation between verification and rename can still race it.
A killed process can also leave an empty reservation: during recycling the original
remains at its source and an empty payload may be listed; during restoration the actual
payload remains recoverable in trash and the empty destination can block another restore.
Never describe this as equivalent to atomic RENAME_NOREPLACE or fall back to an unguarded
existence-check plus rename. The native host suite exercises both the normal syscall
and a build forcing the old-FUSE path, including conflicts, concurrent moves, Unicode,
directory restoration, symlinks and failed-move cleanup. The production helper also
passed file/directory recycle and restore, inode preservation, conflicts and failed-move
cleanup on this device's shared storage; Android UI verification remains user-operated.
