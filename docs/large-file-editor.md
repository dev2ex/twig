# Native text viewer and editor

`TextViewerActivity` is the common entry for local, network, archive and SAF text files.
Its shared host (`LargeEditorActivity`) uses `LargeTextView`; there is no separate
EditText editor or large-file menu entry. Ordinary opens start in viewing mode; **Edit**
activates input. New files and explicit edit requests enter editing directly. Markdown/HTML
retain their WebView preview, source editing and session-only external-resource action.
Native sources open with read-only handles; a write handle is acquired and checked only
when an in-place save actually mutates the file. Editing itself writes scratch data.

## Document modes

- **Sources up to 1 MiB, inclusive:** read and strictly decode the complete file, including
  network sources. Keep Unicode content internally as UTF-16LE in the shared byte rope.
  Runtime-supported encodings such as Big5, Shift-JIS and ISO-2022-JP are editable without
  implementing random access in those original encodings. Full-document selection is available.
- **Larger sources:** keep original encoded bytes behind lazy positional readers. Editable
  encodings remain UTF-8, explicit-endian UTF-16, GBK/GB18030 and ASCII-compatible single-byte
  encodings. Other decoders use sequential read-only recovery and strict UTF-8-copy conversion.
- The mode is fixed for the session. A growing small document stays in Unicode mode, capped
  at **8 MiB of UTF-16 content**. Oversized edits are rejected completely, retaining the
  selection. Individual pasted/committed payloads have the same decoded-size bound.
- Missing or underestimated source size is resolved by reading up to 1 MiB + 1 byte. A
  larger unknown-length stream continues into disk scratch using the same stream, so its
  length is known before random navigation. It is not accumulated in heap memory.

Both modes use persistent `ByteDocument` snapshots, append-only disk additions and at most
128 undo roots by default. Undo survives saves and Activity recreation, but not process death.
Obsolete additions are not compacted during the session. Small documents retain their decoded
baseline in memory; large-document heap usage follows pieces/history, windows and bounded IO
buffers rather than source size. `DocumentOffset` belongs to the internal document, not
necessarily to the original file encoding.

## View, selection and navigation

The View owns only a bounded `Editable`/`StaticLayout`, normally decoded from 16 KiB of
internal bytes. Full small-file decoding never creates a whole-file Android layout.
Wrapping, themes, text size, pinch zoom and line-number preferences are shared across modes.
Highlighting runs in bounded background turns with the existing oversized-line guards.

Selection endpoints live in document coordinates. Long press/double tap use whitespace and
VS Code's default ASCII separators; underscores remain in identifiers. No extra Chinese
punctuation or emoji classification is applied. Finger jitter preserves the original word;
dragging beyond it extends the selection. Handles can shrink or cross the endpoints.
Edge dragging can load adjacent windows without losing the anchor. IME replacement of an
external selection operates on its complete range, including composition commits.

Small documents provide **Select all**; large documents do not. Copy/Cut strictly decode
at most **256 KiB of UTF-8 clipboard text**. An oversized or failed copy preserves the
clipboard, selection and document; Cut deletes only after clipboard publication succeeds.
Large selections can still be deleted and undone without materializing them as strings.
Selection menus also expose sharing and installed text processors. Writable processor results
apply only to the captured document revision; stale results cannot overwrite later edits.

The right-edge scrollbar grows in proportion to the visible content, with a 44 dp minimum
for long documents. Fully loaded windows use exact layout height; partial windows use known
indexed total lines and the window’s average laid-out line height. Unknown totals retain
the minimum, without fetching source bytes for scrollbar sizing. Thumb length stays fixed
during each drag. The right-edge fast scrollbar preserves the editing caret and conflates pending requests,
including seeks received while an edit is being applied. A viewport containing the entire
document uses exact pixel scrolling; other positions use internal-byte proportions.
With wrapping off, overflowing text also has a draggable bottom scrollbar, using the current
bounded window’s horizontal range. An unwrapped single-line window that fits vertically
has no vertical scrollbar, even when the line continues into unloaded bytes. Vertical
byte progress uses the top visual line’s start, independently of the horizontal offset.
Both scrollbars fade when idle and yield to selection
handles. Horizontal dragging preserves the caret and can request an adjacent byte window.
Remote line numbers use downloaded pages only. Explicit full indexing requires confirmation;
small Unicode documents can index their already resident baseline without further network IO.
The gutter starts at the digits needed for the complete small document, or the first 1 MiB
of a larger source (downloaded once on opening). Later line counts may widen it; navigation,
deletion, Undo and toggling line numbers never reduce the reserved digit count in that session.
`LineIndex` caches immutable source-block counts and rope-subtree sums, so edits and Undo/Redo
reuse unchanged counts. Unknown prefixes display `…`; wrapped continuations do not repeat numbers.

GBK/GB18030 alignment can require prefix IO on the first distant seek through ambiguous byte
runs. Cached finite-state transitions and boundary checkpoints avoid repeating those downloads.
This alignment requirement is independent of the gutter's no-extra-download policy.

## Encoding, search and saving

Encoding detection and strict conversion use `TextCodec`. Explicit encoding choices are
previewed against original bytes and remembered per file; Automatic clears the override.
Reopening requires discard consent for dirty documents. Unknown encodings and malformed bytes
remain read-only rather than writing replacement characters. Sequential recovery keeps decoder
state between bounded pages. UTF-8-copy cancellation or invalid input removes incomplete output.

Literal and line-regex search cover the document. Cross-line regex uses an explicit bounded
window/selection scope. Android regex runs in the killable `:large_regex` service process.
Replacement previews apply only to their captured revision and form one undo step. The Unicode
mode's capacity limit is enforced during batch preparation, before any result is published.

Unicode-mode saves first strictly encode the complete content using the original charset/BOM.
Byte comparison retains unchanged islands for fixed-length edits, or common prefix/suffix for
structural edits, and feeds the existing save planner. Stateful/unsupported window encodings
use complete replacement. Unmappable content requires explicit UTF-8 conversion consent;
failed/cancelled Save as does not change the document's encoding or destination.

The planner retains overwrite, append, truncate and changed-tail rewrites, choosing temporary
replacement when staging plus retained-old-data IO would cost more. Small-document saves use
the chosen strategy directly; large/destructive operations retain the existing choice dialog.
Native replacement uses a synced sibling and rename. SFTP, SMB and optional NFS use selective
writes only through their declared capabilities; other network backends replace complete files.
SAF checks content-write permission, retains its opaque URI and uses provider writes when a
parent cannot be obtained. Such writes are not atomic; failure retains editor content and
reports an uncertain/partial save. Non-seekable SAF descriptors fall back to stream reads.

Save as adopts the returned destination and parent, including changing opaque identities, while
retaining Unicode undo and selection. Subsequent saves update that destination. Source-change
checks and partial-save recovery remain in force; mutations are never automatically replayed.
Unicode viewing, search and edits use the decoded snapshot without rechecking the original;
overwriting the source still checks it. Local metadata is checked every two seconds while
foregrounded; remote metadata is checked on resume and source-dependent operations. A clean
conflict reloads the source near the previous viewport. Pending composition is committed before
checking whether reload would discard edits.

Dirty conflicts freeze editing and retain the document, undo and visible window across rotation.
Unicode content can always be exported. Lazy documents allow complete export/explicit overwrite
only when every referenced original range is still retained (including stable old local descriptors,
validated remote pages or an explicit backup); deleted ranges need not be retained. Missing pages
are never fetched from a changed source. Explicit overwrite builds standalone output, pins consent
to the external version and checks again before replacement. Native replacement uses a sibling
and rename; remote replacement retains its existing two-rename/uncertain-outcome behavior; SAF
providers without replacement support can still report partial writes.

The conflict dialog also exports a `.twig-recovery.zip`: a versioned manifest with source ranges,
missing-base markers, encoding metadata and actual retained/inserted byte payloads. It is not a
complete text file or a patch safe to apply to an arbitrary new base. Export does not adopt the
package as the document. Create complete backup is opt-in and retains original dependencies for
later recovery; opening/editing never automatically copies a large file in full. Recovery streaming
uses the same cancellation gate as UTF-8 conversion so output cleanup waits for queued IO.
Edits accepted while the destination picker is open remain dirty after its captured snapshot
is exported, ready for the next save to the adopted destination.

## Verification

Run `:core-fs:test` and app `testFullReleaseUnitTest` for `com.twig.app.ui.largeeditor.*`,
`TextViewerSaveAsTest`, `PreviewResourcesTest`, `TextFileCharsetTest`, `TextCharsetPickerTest`,
`SaveAsDialogTest`, `CodeHighlighter*`, `AndroidDataAccessTest` and `OpenFilesEditTest`.
Build and verify full/libre APKs using the repository guide before installation.

Set `TWIG_EDITOR_BENCHMARK_DIR` to run `LargeEditorViewBenchmarkTest`. It compares the
historical capped EditText control, bounded EditText, previous native windows and the unified
native path, recording source reads, load/layout time and JVM allocation. Samples live in the
build directory. These host software-rendering samples do not measure phone frame times,
retained heap or native allocations. Historical save/IO comparisons remain under `docs/benchmarks/`.

## Device checks (user-operated)

1. Open files just below, at and above 1 MiB, locally and remotely. Verify the same entry,
   default viewing mode, editing action and small-file-only Select all.
2. Edit Big5, Shift-JIS and ISO-2022-JP small files; save/reopen in the original encoding.
   Check UTF-8/UTF-16 BOM, CRLF and unmappable-character conversion consent.
3. Select `value` and both `ORIGINAL` occurrences in `value=ORIGINAL/value-ORIGINAL`.
   Slight finger jitter must not truncate words. Drag across windows and both handles;
   test mixed Arabic/English, wrapped lines and an unwrapped long line.
4. Replace a cross-window selection using the IME, including composition. Undo once, save,
   undo again and rotate. Check that offscreen-caret input returns to the correct position.
5. Copy/Cut over 256 KiB: clipboard and original remain intact. Delete the same range and undo.
   Paste beyond the Unicode capacity over a selection: the complete operation must be rejected.
6. Drag the scrollbar immediately after editing/pasting, including after Save and at EOF.
   The last requested position must win; line-index completion must not move the viewport.
7. Open Markdown/HTML previews, edit and return, search, follow an external link, and enable
   external resources. A newly opened document must start with external resources blocked.
8. Edit writable SAF documents, check read-only/content-write-only permissions, then Save as
   to a provider with changing document IDs. Subsequent Save must target the adopted document.
9. Exercise overwrite/append/truncate/tail rewrite, external modification and failed saves on
   supported backends. Accepted edits must remain available; never silently retry an uncertain write.

Use `tools/large-editor-fixtures.py` and `tools/large-editor-encoding-fixtures.py` for fixtures.
Phone UI checks are user-operated under `AGENTS.local.md`.
