# Native text and hex editing

`TextViewerActivity` is the common entry for local, network, archive and SAF text files.
Its shared host (`LargeEditorActivity`) uses `LargeTextView`; there is no separate
EditText editor or large-file menu entry. Ordinary opens start in viewing mode; **Edit**
activates input. New files and explicit edit requests enter editing directly. Markdown/HTML
retain their WebView preview and source editing. HTML streams into WebView before the
native editor opens its first window. HTML remembers JavaScript and external-resource
choices per document; Markdown retains its session-only external-resource action.
Preview keeps Edit and Search in the toolbar. The toolbar slides with vertical
drags and settles open or closed on release. Returning to the top restores it.
Previews share WebsiteWebView's gesture handling and nested scroll probe without
enabling pull-to-refresh or double-tap shortcuts. With JavaScript disabled, only
native WebView scroll bounds are available. The probe never enables scripts.
During search, the search field and navigation buttons stay visible as the toolbar slides away.
Preview searches rendered text literally and hides regex, selection scope and replacement.
The default WebView search ignores case and updates highlights and the in-field match count as you type. Aa switches to
case-sensitive navigation with a single selected match and no total. This option
is independent of source search. Markdown enables script evaluation for exact search
under its generated CSP. HTML offers Aa only when the file already allows JavaScript.
The overflow menu offers encoding, external resources and either Markdown soft breaks
or HTML JavaScript. Source actions return when
leaving preview.
The toolbar shows the encoding below the file title; there is no bottom status bar.
Native sources open with read-only handles; a write handle is acquired and checked only
when an in-place save actually mutates the file. Editing itself writes scratch data.
Third-party apps open text with Android's View action. For content URIs, Twig forwards
the received URI grants to each editor instance and checks the provider's write flag
when supplied. Tap Edit to focus the editor and open the keyboard for writable text.
Save writes the complete
result back through the same URI, so interruption can leave the original incomplete.
A read-only grant opens the viewer.

In edit mode, a floating chevron above the right side of the quick action bar collapses it.
The chevron stays in the editor viewport when the bar is collapsed.
The bar starts expanded, retains its state across recreation and hides during search.
The bar and its keys follow the selected editor color scheme.
Swipe horizontally between two pages of eight keys per row. Home and End jump to
logical line boundaries. Ctrl+Home/End reaches document boundaries and Shift extends
a selection. Ctrl and Shift stay active until tapped again.
The upper-right hint shows the long-press action. Shift swaps the center and corner labels and their actions.
With Shift off, tap an opening parenthesis, brace, square bracket or single quote on the
symbol page to insert a pair with the caret inside. Hold an opening bracket to insert it alone. Hold the single quote for a double quote.
Angle brackets insert individually. Long-press an action icon for its label. Tab and Paste replace the selection. Duplicate and
Move act on the logical line at the caret, including wrapped text. Each command
commits one undo step and keeps the caret at the same column on the target line.
Line operations rearrange snapshot pieces and keep the separator between swapped lines.
The toolbar's Undo and Redo buttons are dimmed and disabled when their history is empty.
Save stays visible in edit mode and is dimmed and disabled when there are no unsaved changes.
Multi-line pastes leave the caret at the insertion point. Paste, Cut, Undo, Redo, Duplicate
and Move keep the current viewport when possible and scroll as needed to reveal the caret.

## Document modes

- **Sources up to 1 MiB, inclusive:** read and strictly decode the complete file, including
  network sources. Keep Unicode content internally as UTF-16LE in the shared byte rope.
  Runtime-supported encodings such as Big5, Shift-JIS and ISO-2022-JP are editable without
  implementing random access in those original encodings. Full-document selection is available.
- **Larger sources:** keep original encoded bytes behind lazy positional readers.
  Known-size remote sources above 1 MiB sample one 64 KiB page for encoding,
  line counts and the initial viewport. Reuse the fresh size probe as the opening
  version and recheck metadata after reading. Restored distant windows still
  perform their own version checks. Editable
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
The focused editing caret alternates between visible and hidden every 500 ms.
Typing and moving the caret restart the cycle with the caret visible.
The keyboard resizes the editor viewport. A previously visible editing caret stays visible
as the viewport shrinks, including at EOF; a manually scrolled-away caret retains its position.
Scrolling carries existing syntax colors across overlapping windows and retained row samples
while the background lexer fills in newly loaded text. Unchanged color runs keep their spans
and drawing caches. Line duplication and movement keep lexer checkpoints before the edit
and publish the new window with its colors when one bounded worker turn can resolve them,
so the background pass can skip that window. For large remote sources a lexer
checkpoint may advance through cached pages only. A distant jump stays plain
when determining the correct lexical state would download a missing prefix.
Viewing and editing color each logical
row's first 2,048 UTF-16 units and at most 256 runs within that prefix; only the excess
stays plain. Clipping never splits a surrogate pair. Each new row gets its own budget,
so a long or dense row retains its prefix colors without disabling later short rows.
The first fragment of a window starting mid-row stays plain until its line-start
status is known; later complete row starts remain eligible. Input clips existing syntax
spans before the next layout. The lexer scans uncolored tails for lexical state, without
collecting their colors, so cross-line comments and strings retain their state on
subsequent rows. Separately retained following-row samples participate in the same
background highlighting, including when the primary window has no eligible text;
results validate both viewport generation and the target window's identity. Highlight
results cannot apply during IME composition or while input awaits its document flush.
These rules only change colors, never file content or composition spans.
Unwrapped lines wider than two viewports reuse native text drawing commands, avoiding
per-frame shaping and color-span traversal during horizontal scrolling. Recordings cover
only the bounded window's visible vertical band plus overscan, and allocate no full-line
bitmap. Text, style, theme and layout changes invalidate them; selection and the caret
remain separate live overlays. Unchanged input is not copied/flushed on every scroll,
and single-line window rollover delays expensive hit testing until near a window edge.

Selection endpoints live in document coordinates. In edit mode, tapping with Shift active
extends from the caret or the fixed endpoint of an existing selection. Both the quick
action bar and a hardware keyboard can supply Shift. Long press groups consecutive ASCII letters,
digits and underscores, and selects one grapheme anywhere else, including combined emoji.
Tabs display at the width of two spaces. Selected ASCII spaces display dots and selected tabs
display arrows in the theme's comment color.
Double tap uses whitespace and VS Code's default ASCII separators and keeps underscores in
identifiers. Finger jitter preserves the initial selection; dragging beyond it extends the
selection. Handles can shrink or cross the endpoints.
Edge dragging can load adjacent windows without losing the anchor. IME replacement of an
external selection operates on its complete range, including composition commits.

**Select all** (Ctrl+A) selects the document after the BOM across all windows.
The toolbar shows the selection length in source bytes for large files or UTF-16
code units for small documents. Ctrl+Shift+Home/End extends to either boundary.
**Go to line** (Ctrl+G) uses one-based logical lines, including a final empty line
after LF. With Shift active (Ctrl+Shift+G), the original anchor stays fixed and
the selection ends at the target line start. In edit mode,
Copy and Cut are available from the quick action bar and the Ctrl+C and Ctrl+X shortcuts.
With no selection, they use the caret's logical line, including its line ending when present.
Cutting a final line without a line ending removes the preceding separator, if present.
Pasting a whole line copied or cut by Twig at a collapsed caret inserts it above the
current logical line and keeps the caret in that line at the same column. If the copied
line has no ending, Paste appends the destination document's line ending. With a selection,
Paste replaces the selected text with the clipboard text.
Copy/Cut strictly decode
at most **256 KiB of UTF-8 clipboard text**. An oversized or failed copy preserves the
clipboard, selection and document; Cut deletes only after clipboard publication succeeds.
Large selections can still be deleted and undone without materializing them as strings.
Selection menus also expose sharing and installed text processors. Writable processor results
apply only to the captured document revision; stale results cannot overwrite later edits.

With wrapping off, each one-finger drag locks to its initial dominant direction, and
the fling stays on that axis. With wrapping on, touch scrolling is vertical.

The right-edge scrollbar grows in proportion to the visible content, with a 44 dp minimum
for long documents. Fully loaded windows use exact layout height; partial windows use known
indexed total lines and the window’s average laid-out line height. Unknown totals retain
the minimum, without fetching source bytes for scrollbar sizing. Thumb length stays fixed
during each drag. On large remote sources both thumbs track the gesture locally
and only request the released destination. The right-edge fast scrollbar preserves the editing caret and conflates pending requests,
including seeks received while an edit is being applied. A viewport containing the entire
document uses exact pixel scrolling; other positions use internal-byte proportions.
Vertical seeks retain the horizontal position, including at EOF; a byte target inside
a row determines its vertical position without shifting all visible rows to that column.
With wrapping off, overflowing text also has a draggable bottom scrollbar. Complete loaded
lines use pixel scrolling. For a line spanning multiple windows, dragging resolves that
logical line's byte bounds in background 64 KiB chunks, caches them for the document revision
and seeks within the complete line. This explicit navigation may read the rest of a remote
line. Unwrapped viewport filling also resolves the boundaries of the visible logical rows;
scrollbar sizing itself does not start a scan. Progress follows the
logical line across windows, so releasing at its start/end retains 0%/100%. Seeking retains
the editing caret and conflates pending requests. When a long unwrapped row exhausts the
input window, separately retained bounded samples fill the following visible logical rows.
Their text, gutter numbers, selection and input still use real document offsets. Resolving
these visible row boundaries can read the remainder of a remote line in the background;
text layout and retained samples stay bounded by the viewport, not the line's byte length.
An unwrapped row retains its line number when its window begins mid-line. Known logical
rows that fit vertically do not acquire a vertical scrollbar when horizontal windows change.
Vertical byte progress uses the top visual line’s start, independently of the horizontal offset.
Both scrollbars fade when idle and yield to selection
handles. Horizontal dragging preserves the caret and can request an adjacent byte window.
Large files build their line index on demand. A jump skips known blocks and counts
missing blocks through the requested line on the session worker. Cancelling retains
completed blocks and leaves the viewport unchanged. Build line index still scans
the whole source explicitly. Remote jumps require confirmation before scanning
unknown original blocks. Remote full indexing also requires confirmation;
small Unicode documents can index their already resident baseline without further network IO.
The gutter starts at the digits needed for the complete small document or the opening
sample (1 MiB for large local files, 64 KiB for large remote files). Later line counts may widen it; navigation,
deletion, Undo and toggling line numbers never reduce the reserved digit count in that session.
`LineIndex` caches immutable source-block counts and rope-subtree sums, so edits and Undo/Redo
reuse unchanged counts. Unknown prefixes display `…`; wrapped continuations do not repeat numbers.
The Line numbers menu places the gutter on the left or right, or hides it. Existing
on/off preferences carry over. Paragraph direction follows the first strong character.
Unwrapped RTL rows align to the viewport edge when they fit and remain horizontally scrollable
when they exceed the viewport.

GBK/GB18030 alignment can require prefix IO on the first distant seek through ambiguous byte
runs. Cached finite-state transitions and boundary checkpoints avoid repeating those downloads.
This alignment requirement is independent of the gutter's no-extra-download policy.

## Encoding, search and saving

Encoding detection and strict conversion use `TextCodec`. Explicit encoding choices are
previewed against original bytes and remembered per file; Automatic clears the override.
Reopening requires discard consent for dirty documents. Unknown encodings and malformed bytes
remain read-only rather than writing replacement characters. Sequential recovery keeps decoder
state between bounded pages. UTF-8-copy cancellation or invalid input removes incomplete output.

Regex is off by default. Literal search is case-insensitive by default; **Aa** switches to
exact matching. The regex and match-case toggles are kept while the app is running and
reset when Twig restarts. Search and replacement automatically use the whole active range
(up to 4 MiB) for patterns that may span lines. Other regexes run per line (256 KiB per line). The search bar shows the current match number and total in the active
scope. Counting stops at the 2,001st hit and displays the total as `2000+`.
Search uses amber backgrounds rather than editor selections, with a
stronger background for the current hit. Loaded windows are matched in the background and cached;
drawing visits only hits intersecting visible rows, including independently retained rows.
Next and Previous move the current-hit background while keeping the cached match backgrounds.
Literal matching includes bounded context across window edges. Regex highlighting preserves complete
line/range context and skips oversized units; explicit Find still reports their limits.
Closing search or changing the query clears the backgrounds. Android regex runs in the killable `:large_regex` service process.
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
SAF checks the write grant and content-write flag. For a cost-effective patch with unchanged
encoded length, the editor requests `rw` on the original URI and checks for a seekable
regular descriptor with read/write access and no append flag. It writes changed ranges
with pwrite and syncs before closing. A proxy descriptor can support these operations
without supporting truncate, so size changes still use replacement. When positioned
access is unavailable before writing, small text files use the normal replacement path.
Large text and hex edits retain the whole-file confirmation. Without a parent, replacement
streams to the original URI. Provider writes are non-atomic. A mutation failure retains
editor content and reports an uncertain/partial save without replaying the write.
Non-seekable SAF descriptors fall back to stream reads.

Save as adopts the returned destination and parent, including changing opaque identities, while
retaining Unicode undo and selection. Subsequent saves update that destination. Source-change
checks and partial-save recovery remain in force; mutations are never automatically replayed.
Unicode viewing, search and edits use the decoded snapshot without rechecking the original;
overwriting the source still checks it. Initial local opening retries once with a fresh descriptor
if the file changes during sampling. Local metadata is checked every two seconds while
foregrounded; remote metadata is checked on resume and source-dependent operations. A clean
conflict reloads the source near the previous viewport. Pending composition is committed before
checking whether reload would discard edits.

Dirty conflicts freeze editing and retain the document, undo and visible window across rotation.
Unicode content can always be exported. Lazy documents allow complete export/explicit overwrite
only when every referenced original range is still retained (including stable old local descriptors,
validated remote pages or an explicit backup); deleted ranges need not be retained. Missing pages
are never fetched from a changed source. Explicit overwrite builds standalone output, pins consent
to the external version and checks again before replacement. Native replacement syncs a sibling
file before rename and updates the committed file's modification time after rename. Remote replacement keeps the
existing two-rename protocol and uncertain-outcome handling. SAF providers without replacement
support can still report partial writes.

The conflict dialog also exports a `.twig-recovery.zip`: a versioned manifest with source ranges,
missing-base markers, encoding metadata and actual retained/inserted byte payloads. It is not a
complete text file or a patch safe to apply to an arbitrary new base. Export does not adopt the
package as the document. Create complete backup is opt-in and retains original dependencies for
later recovery; opening/editing never automatically copies a large file in full. Recovery streaming
uses the same cancellation gate as UTF-8 conversion so output cleanup waits for queued IO.
Edits accepted while the destination picker is open remain dirty after its captured snapshot
is exported, ready for the next save to the adopted destination.

## Hex viewer/editor

`HexViewerActivity` keeps `HexPane` rendering (also used by comparison), with a
`HexEditorSession` over the same byte document, source validation and save engine.
There is no text decoding or BOM interpretation in binary mode. All known-size sources,
local or remote, open without preloading content, including remote files at or below 1 MiB. Text alone opts into small-file preloading and decoding.
Unknown-length remote sources use a single sequential fallback stream to determine the
complete byte count; larger fallback data is spooled to disk. Visible pages use a bounded
512 KiB RAM cache. Remote Hex panes display cached bytes during drags and flings.
After 120 ms at rest, each pane loads one missing visible chunk at a time and
rechecks the viewport before fetching another. An active read can finish after a jump.
Validated local original bytes that were actually read are retained in the disk history,
so old viewed pages remain recoverable after external writes. Opening does not snapshot
an entire large file. Retention grows with visited original ranges and is deleted with
the session. Source-range inspection is limited to the requested window using rope splits.

A pinned column ruler above the main Hex list numbers byte columns in hexadecimal from `00`.
It shares the rows' font, column widths and pair spacing, follows zoom/width changes and
uses the muted offset color from the active editor theme. Scrolling leaves it fixed.

Selection actions can copy hexadecimal bytes with or without spaces, or copy characters.

The toolbar menu offers Go to address with a byte address and Hex/Dec/Oct choices (Hex by default).
Switching bases converts valid input; Hex also accepts a `0x` prefix. Confirming scrolls to
and selects the addressed byte in the current edited document. Invalid, overflowing and
out-of-range addresses keep the dialog open with an inline error. Empty files disable this action.

Long-press either byte column to select a byte, then drag across rows to extend the range.
Both Hex and character columns highlight the same byte range. Persistent endpoint handles
adjust the range, including across one another; dragging near the viewport edge scrolls
the list. Selection retains byte offsets through resizing and rotation. The floating menu
copies Hex bytes or the displayed ASCII characters (nonprintable bytes remain dots), with
a 256 KiB output-character limit, and offers Edit for writable sources. The offset column retains row actions.
The main Hex view highlights unsaved modifications amber and additions green in both
columns, relative to the most recently saved snapshot. It shares the edit dialog's byte
classification and colors; deletion adds no history rows or markers. Shared piece ranges
identify unchanged islands without reading them, so shifted original bytes remain clear.
Visible changed blocks up to 64 KiB use the bounded byte diff; larger inherited replacements
compare only their visible intersection. Byte and change chunks share the eight-chunk cache,
and refined block classifications have a separate eight-block bound. Undo/redo and rotation
retain the appropriate baseline; saving clears the marks. Search/selection overlay change colors.

Writable sources open ready for byte taps, without an Edit mode toggle. Tapping a byte
opens up to 24 bytes of context, normally starting 12 bytes before it; near either file
boundary the window shifts to retain 24 bytes when available. The caret starts before
the tapped byte in the tapped column (Hex or decoded text) and the dialog requests the keyboard once its buffer has loaded.
The custom caret blinks every 500 ms while focused; typing or moving it restarts the visible phase.
Explicit range edits retain the selected range and start in the column used to select it. The toolbar uses the
text editor's compact subtitle style and white overflow icon. Undo, Redo and Save
appear in that order to the left of Search for writable sources. Undo and Redo are
dimmed and disabled when their history is empty. Save is dimmed and disabled when there
are no unsaved changes. Edit data stacks byte-aligned Original data/Editable data Hex and decoded-text previews
vertically at up to 14sp, fixed to eight bytes per row. Portrait previews show at most
eight rows and shrink both tables together when needed to fit their available width,
without horizontal scrolling or a horizontal scrollbar. Rulers, row heights, carets and
hit testing use the same scaled metrics; wider windows restore the normal 14sp size.
Titles and settings retain their normal text sizes.
In landscape the dialog fills the available window, with Cancel/OK alongside the compact
title and Insert/encoding/change counts in a shared control row. Preview areas share the
remaining height and resize with the keyboard, keeping headings and rulers pinned.
At 600 dp of content width or more they sit side by side; narrower windows stack them.
Both previews, headings and rulers remain visible as the window resizes.
Data tables retain their eight-byte width instead of stretching across wide panes.
Landscape previews align to the left, leaving unused width on the right for an input
method's floating keyboard. Original-row sizing measures the full rendered line,
including divider/fallback glyphs, end padding and the vertical scrollbar.
In wide windows the title actions and settings row end at the data area's right edge;
the main settings controls use 14 sp text and 48 dp rows with consistent spacing.
The decoded-text column reserves the widest rendered row across both buffers, plus
caret space, rather than a fixed sixteen-character allowance. Both tables share this
width; landscape retains horizontal scrolling where needed. Landscape previews cap
their height at their content when buffers are short, and the content has 12 dp of
bottom padding above the keyboard or window edge.
Layout geometry is applied together after layout/data changes. Measurement only measures
the fixed-width tables and caps short preview heights; it does not rebuild input glyphs
or refresh adapters. Both previews share pixel font metrics converted from sp once, so
Android's nonlinear accessibility font scaling cannot introduce a second conversion.
Shrinking the editable viewport reveals a previously visible caret, while a manually
scrolled-away caret does not pull the viewport back. Both layouts retain
synchronized vertical scrolling through the byte diff's position mapping; landscape also
synchronizes horizontal scrolling by pixel offset in both directions. Insertions/deletions retain correspondence
with shifted unchanged content; bytes without a counterpart map to the other side's
change boundary. Each side stops at its own content boundary. Fractional row positions
are mapped too; fixed eight-byte rows need not start at corresponding byte columns.
Mapping uses the same bounded alignment as change colors, including its replacement-block
fallback for highly dissimilar buffers. While a new diff is pending, vertical synchronization
pauses rather than using a stale mapping. Applying the result preserves the editable
viewport and aligns Original data to it.
A shared viewport within each preview keeps its ruler and data aligned. It preloads a range of up to
64 KiB into a bounded input buffer; larger ranges require selecting a smaller range first.
The Editable data preview is the editor: tap its left Hex column or right decoded-text column to
edit in place; the other column updates from the same bytes. Offsets and rulers remain
read-only. There is no separate input field or text-mode checkbox. Insert/overtype and
encoding controls share one row above Editable data, with encoding after Insert mode. Long-press and drag selects input across rows, with
cut/copy/paste/select-all actions. Input starts in the originating column and overtype: typed nibbles replace following nibbles across separators;
text-mode overtype replaces Unicode code points. Insert mode (also the hardware Insert key)
preserves the following input. In overtype mode, Backspace moves the caret left without
removing input (skipping Hex separators); selected input collapses to its left edge.
Insert mode retains normal Backspace deletion. An IME can still delete within its unfinished
composition. IME composition retains overwritten original text so shorter
updates restore the tail and committing cannot consume it twice.
The selected encoding controls both text columns and text input conversion. Invalid bytes
use the decoder's replacement character; text not representable in the encoding uses its
normal encoder replacement. Merely viewing the text column, changing encoding or returning
to Hex preserves the current bytes. Undecodable bytes stay attached to their replacement
characters until those characters are deleted or overwritten. Other text uses the
selected encoding. The single title combines Edit data, the read-only hexadecimal starting offset
and decimal range length with a compact `b` suffix; choose the affected range in the Hex pane before opening the dialog.
Every preview row starts with its absolute file offset, including in the modified buffer;
both previews use the selected range's file position as their origin.
Each preview has a pinned two-digit hexadecimal column ruler, aligned with its byte
columns, fixed at `00–07` regardless of selection or scrolling. The ruler and absolute
row offsets share the main Hex view's muted offset color. The dialog uses that same
editor color scheme for its background, Hex foreground, decoded text, dividers and
selection; controls follow the scheme's light/dark appearance even when it differs from
the app theme. A byte-aligned diff marks additions green in Editable data, deletions red
in Original data and replacements amber in both; the legend counts each kind in bytes.
Decoded characters receive the classification of their affected bytes. Insertion/deletion
alignment keeps the unchanged following bytes clear. Diffing runs on a cancellable worker
with bounded Myers trace memory/work; highly dissimilar regions fall back to replacement
blocks after preserving common prefixes and suffixes. Preview headings and row offsets align with
the dialog title's left edge.
Confirm replaces that original range with the resulting buffer, regardless of typing mode.
Zero range length inserts; an empty buffer deletes; Append bytes starts at EOF.
Invalid/odd hex is rejected, and an unchanged confirmed range is a no-op.
Undo/Redo and accepted edits survive rotation and saving.
Save as adopts only its exported revision, keeping edits accepted while the picker was open dirty.
Search runs streaming KMP against the edited document, with ASCII folding in text mode.
The search bar displays `2000+` when it finds the 2,001st hit. The arrows cycle through the
first 2,000 hits. During a scan,
manual list scrolling or a document action cancels an ongoing scan to release the IO queue.
The existing search toolbar includes a replacement row for writable sources. Hex mode accepts
exact bytes (spaces, commas and `0x` prefixes allowed); text mode uses UTF-8 bytes and the same
ASCII folding as text search. An empty replacement deletes matches. Replace changes the current
highlighted match and searches for the next match; the existing arrows navigate search results. Replace all streams the complete original snapshot with non-overlapping
matches, independently of the highlight hit cap. It reuses the text batch builder, bounds dense
piece growth with disk spooling, supports cancellation before publication, and commits as one
undoable edit after checking the document revision and source version. Saving remains separate.

Save chooses overwrite/append/truncate/tail rewrite or full replacement with the existing
IO-cost heuristic. Expensive saves show write/retention costs and replacement options.
Selective remote writes remain capability-based; other backends use full upload. Source
monitoring, overwrite confirmation pinned to an external version, complete backup and
conflict recovery ZIPs follow the text editor rules above. A dirty conflict pauses cache
misses and retains the visible cache across rotation. Hex comparison remains read-only.

## Verification

Run `:core-fs:test` and app `testFullReleaseUnitTest` for `com.twig.app.ui.largeeditor.*`,
`TextViewerSaveAsTest`, `PreviewResourcesTest`, `TextFileCharsetTest`, `TextCharsetPickerTest`,
`SaveAsDialogTest`, `CodeHighlighter*`, `AndroidDataAccessTest` and `OpenFilesEditTest`.
Build and verify full/libre APKs using the repository guide before installation.

Set `TWIG_EDITOR_BENCHMARK_DIR` to run `LargeEditorViewBenchmarkTest`. It compares the
historical capped EditText control, bounded EditText, previous native windows and the unified
native path, recording source reads, load/layout time and JVM allocation. Samples live in the
build directory. These host software-rendering samples do not measure phone frame times,
retained heap or native allocations. `TextDrawingCacheTest` also writes direct-versus-cached
long-line drawing samples when that environment variable is set, including the first recording
in each sample; these isolate drawing rather than full editor frames. Historical save/IO comparisons remain under `docs/benchmarks/`.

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
10. In edit mode, pause after typing and watch the caret blink. Tap with the quick Shift key
    active or hardware Shift held to extend from the previous caret. Tap on the other side
    of the anchor while Shift is active, then tap without Shift to clear the range.
11. Open a disposable text file from another app with a write grant. Replace its contents
    with shorter text, save and reopen it in the original app to check the whole file.
    Open it again with only a read grant and verify that the source stays read-only.

Use `tools/large-editor-fixtures.py` and `tools/large-editor-encoding-fixtures.py` for fixtures.
Phone UI checks are user-operated under `AGENTS.local.md`.
