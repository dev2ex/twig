# Text handling and editing

> One section of Twig's hard-won lessons. The index, the ship checklist and the
> shared conventions are in [AGENTS.md](../../AGENTS.md); the other sections live
> beside this file in [docs/lessons/](.).

- **Defer visible Hex row refreshes during RecyclerView layout**: saving swaps the
  display source and can trigger fast chunk loads while RecyclerView binds rows.
  Notifying visible rows during layout raises an exception and can leave rows
  partially rendered. Post one refresh when layout is in progress and recompute
  the visible range when it runs.

- **Android UTF-8 decoder error positions can differ from JVM positions**: for
  `96 87 20`, the Android decoder in report mode returned `MALFORMED[1]` with its
  input position already advanced past `96`. Advancing it again attached `87` to the
  first replacement character and dropped `96` on the next text edit. Hex uses shared
  UTF-8 byte ranges for the previews and editable buffer so the markers preserve
  exactly the bytes they represent.
- **Programmatic scrollbars need drawable initialization (2026-11-15)**: opening Hex's
  Edit data dialog crashed on its first frame in `View.onDrawScrollBars` because
  `ScrollabilityCache.scrollBar` was null. Setting `isVerticalScrollBarEnabled` on a
  programmatically constructed RecyclerView enables the flag without creating its drawable;
  disabling fading exposes the missing drawable immediately. Inflate preview lists from XML
  with `android:scrollbars="vertical"` and `android:fadeScrollbars="false"`, so View's
  constructor initializes both. Layout, scrolling and menu tests passed without drawing;
  regression tests must draw both previews to a Canvas. Native API 28/34 tests reproduce the
  same null pointer before the fix and exercise the corrected first frame.

- **Shared content needs item metadata (2026-11-14)**: external `content://` text
  stopped opening after editor unification, failing before any document read. The
  shared source could stream bytes but inherited `stat` through `list(parent)`,
  which always returned empty for these parentless items. Implement item-level
  `ShareSourceFileSystem.stat` using provider metadata and descriptor-size fallback;
  inline shared text derives its size from the payload. Keep shared sources read-only.
  Regression tests open small/large content, missing-size content in Hex and inline text
  through the actual editor sessions, rather than testing stream copying alone.

- **Decoder capacity is not character width (2026-11-14)**: Hex opening failed on the
  Android device with "Failed requirement", despite JVM tests passing. A device-side
  ART probe showed ISO-8859-1's encoder reporting `maxBytesPerChar=1` but its decoder
  reporting `maxCharsPerByte=2`; JVM decoders reported 1. The text encoding classifier
  treated that conservative output-capacity bound as proof of a multibyte encoding,
  and Hex unnecessarily constructed a text line index that rejected it. Binary opening
  no longer constructs or scans text indices. Single-byte classification uses encoder
  width and ASCII identity without requiring an exact decoder-capacity bound. Tests
  simulate the Android bound and explicitly reject the placeholder text charset while
  exercising binary editing. Log caught Hex exceptions with their complete stack.

- **Content versions must exclude ctime (2026-11-13)**: opening a shared-storage file
  failed once with "changed outside the editor", then succeeded on reopening. Device logs
  showed unchanged device/inode, byte count and modification time; only ctime advanced.
  The initial suspicion about path-versus-descriptor identity was wrong. ctime records
  inode status changes, including permissions and ownership, and is not a content version.
  `LocalEditTarget` checks path/descriptor identity, size and modification time, excluding
  ctime. Keep these checks: lazy windows and in-place saves still depend on unchanged
  originals. Metadata checks do not detect writes preserving both size and mtime.
- **Hidden HTML source exceeded the Activity state limit (2026-12-07)**. Opening
  the file picker stopped the preview Activity, and Android serialized its hidden
  source editor into the view hierarchy. The transaction exceeded Binder's limit
  and crashed. Save editor view state only while actively editing. Read-only text
  is derived from the file, including a truncated source opened from HTML preview.

- **Minified code can freeze text measurement (2026-10-28)**: an 85 KB XML dump with
  a single 84,978-character line caused two Android 15 ANRs. The main-thread stacks
  were in `TextView.onMeasure → BoringLayout.isBoring → TextLine` (style comparison
  and font metrics), rather than the background tokenizer. The whole-file 512 KiB
  highlighting cap did not protect this case. Legacy `CodeHighlighter.tokenize` guards
  each call by its longest line (8,192 UTF-16 units) and total size. The native bounded
  lexer instead uses `WindowHighlightPolicy`: keep each row's first 2,048 UTF-16 units
  and at most 256 colored runs, leaving only the excess plain, in both viewing and editing.
  Restricting only editing leaves viewing vulnerable to the same style-run work. Budget
  exhaustion must preserve the already colored prefix and leave later rows' budgets
  available. Scan lexical state through uncolored tails to preserve cross-line comments
  and strings. Independently retained following rows need their own highlight targets:
  plain String-backed layouts silently bypass the primary Editable's spans. Test the
  complete Activity with a long row's colored prefix and actual colored pixels on its
  supplementary short neighbor, rather than only testing token lists. Drawing-command
  caching helps unchanged scrolling, but edits invalidate it and repeat layout. Remove
  unsafe syntax spans immediately on input without touching IME composition spans;
  apply empty token results to clear old colors. Reject highlight results while composition
  or unflushed input is pending. Unit tests cover mixed row lengths, density, lexical
  continuation, mode changes and Chinese input crossing the limit. Device validation still
  requires the original XML.

- **Text decoding priority (★ 2026-08-18, `TextCodec` + the "Text encoding" setting)**: the text
  viewer, subtitles, lyrics and m3u each used to implement "BOM → try UTF-8 → fall back to GBK"
  separately, and inconsistently (some used a strict decoder, some looked for U+FFFD in the decoded
  string), so the same file rendered correctly in the viewer and as mojibake in subtitles. There is
  now a single entry point, `TextCodec.decode`: BOM → strict UTF-8 → the list the user arranged in
  settings, each tried **strictly**, first one that decodes and does not look like mojibake wins;
  only if none work do we decode UTF-8 leniently and mark `charset = null`.
  - **Order is priority, and GB18030 / windows-125x accept almost any byte sequence** — anything
    after them never gets a turn. The default list is ordered "pickiest first", and users
    rearranging it are on their own. `plausible()` (the ratio of control characters) only catches
    absurdities like decoding UTF-16 as a single-byte encoding; it cannot catch GBK↔Big5 confusion
    (both decode fine, the content is just wrong), for which there is no reliable general test.
  - **★ Writing back must use the encoding the file was read with** (`fileCharset` + `fileBom`).
    Always writing UTF-8 back **looks completely fine inside Twig** (it reads it too), but the user
    changed one line and every other program now shows a screen of mojibake. When the original
    encoding cannot represent the new content (an emoji inserted into GBK), `TextCodec.encode`
    returns null and a dialog asks whether to convert to UTF-8; **it never silently substitutes
    `?`**. The BOM is stripped on decode and restored on write, so it never leaks into the body.
  - **The "can it be edited" test changed from "is it UTF-8" to "was it strictly decoded"**: GBK
    files are editable too. Truncated files are a separate case — a cut landing in the middle of a
    multi-byte character is **our own doing** and does not mean the file's encoding is suspect
    (truncation already disables editing anyway).
  - **Media servers (Jellyfin/Emby) take two paths; do not assume wiring one covers both**:
    **subtitles** come from `MediaInfoSource.subtitlesOf` as XFiles you can `openInput`, so the
    bytes reach `:app` before being decoded and follow this preference automatically; **lyrics**
    are a **String** returned directly by `LyricsSource.lyricsOf`, decoded inside `fs-network`,
    which has no Context and cannot read preferences. The old `body.string()` meant "whatever the
    response header says, defaulting to UTF-8", while Emby's subtitle endpoint may return the raw
    file bytes (users' `.lrc` files are often GBK) → a page of replacement characters, looking like
    "the lyrics the server gives are simply broken". It now goes through `core-fs`'s `TextDecoding`
    hook (injected by `:app` in `TwigApp.onCreate`), the same pattern as `LocalFileSystem.changed`;
    **when the response header explicitly states another charset, that still wins**.
    ★ Any path that can hand over a byte stream should not use this hook — the hook is the exit of
    last resort, everything else should let the upper layer decode.
  - Tests: `TextCodecTest` (priority / BOM / encoding round trip, `plausible` verified by
    inversion), `JellyfinFileSystemTest.GBK lyrics are decoded with the injected decoder…` (the
    same case first asserts "without injection it is a page of replacement characters", pinning the
    symptom itself; inverted, reverting to `body.string()` fails immediately), `TextFileCharsetTest`
    (read → edit → write back, byte-level round trip) and `TextCharsetPickerTest` (the options are
    really rendered and the order is really saved). ★ Under Robolectric, **a dialog button's
    callback is dispatched through a Handler message** (AlertController's `mButtonHandler`), so
    `performClick()` alone does nothing and every assertion sees the initial values, looking like
    "the click had no effect at all" — follow it with `shadowOf(mainLooper).idle()`.
  - **Viewer overrides (2026-11-10, issue #58)**: the text viewer's encoding menu reopens
    bytes with an explicit charset through `TextCodec.decodeAs`, including BOM-less
    UTF-16LE/BE. Automatic mode retains the existing detection order. Explicit decoding
    bypasses guessing and plausibility checks, strips only a matching BOM and rejects
    malformed bytes; a failed switch leaves the current document and edits intact.
    Unsaved edits require discard consent before reopening. Save still uses the actual
    decoded charset/BOM. `TextEncodingStore` remembers only deliberate choices, capped at
    200 entries, keyed by full path plus local/SAF source or saved connection label.
    Temporary sources use bounded process memory. Automatic clears the override;
    an invalid remembered encoding falls back to detection and clears that record.
    Successful saves update manual records, including UTF-8 conversion and changed
    document identities. Detection results are never cached as user choices.
- **The text editor's caret (★ 2026-08-16, `TextViewerActivity`/`CodeEditText`)**: two symptoms,
  both rooted in the framework rather than in our state machine:
  - **"The caret is invisible until you type a character"**: the blink timer is only restarted in
    `Editor.onFocusChanged`, and `setCursorVisible(true)` only `invalidate()`s once. But the body
    text **already has focus from layout time** (`setTextIsSelectable` makes it the only focusable
    view on the page), so `requestFocus()` returns immediately and does nothing — and if the frame
    drawn happens to fall in the "off" phase of the blink, nothing ever redraws it (a text change
    goes through `handleTextChanged → makeBlink`, which is why typing fixes it). The fix is to
    `clearFocus()` and then `requestFocus()` when entering edit mode, forcing a real focus change.
  - **"At the end of a line the caret sits on top of the last character"**:
    `Editor.clampHorizontalPosition` pulls the caret left by one caret width to keep it inside the
    visible area as soon as its x reaches the text area's right edge, and a `wrap_content` text
    area's width is **exactly the width of the longest line**, so the caret reaching the end of
    that line always triggers it. Padding does not help (`viewClippedWidth` already excludes
    padding); it has to be added to the **measured width** — `CodeEditText.onMeasure` adds 3dp, and
    the word-wrap path's `maxWidth` must subtract the same amount, otherwise wrapped text is those
    few pixels wider than the viewport and gains a pointless horizontal scroll.
- **Copied images did not appear in the gallery (★ 2026-08-16, `MediaScan`)**: MediaStore only knows
  what it has scanned, and writing a file with `java.io` does not trigger a scan — without notifying
  it, an image copied from a network drive into `DCIM/` simply never appears in the gallery, and not
  notifying on delete/rename leaves dead records that error when tapped. The hook hangs off
  `LocalFileSystem.changed` (**the single exit for all local writes**), so copying, extracting,
  saving in the editor and WiFi-sharing uploads are all covered at once with no changes at the call
  sites. Three points: **a write is reported when the stream closes** (reporting at open time scans
  a 0-byte shell); `FilterOutputStream`'s `write(ByteArray,Int,Int)` **must** be overridden (the
  default forwards byte by byte); and the `:app` side only reports paths under `/storage` (the media
  library does not index private directories or cacheDir anyway) and batches them at 800 ms
  intervals — copying a directory produces one callback per file.

- **Rolling completion must validate after flushing input (2026-11-12, experimental large-file
  editor)**: a completed background window read can arrive while unflushed text is already
  visible. Checking its generation and then flushing increments the generation too late,
  allowing the old window to replace new input. `LargeTextView.roll` flushes first, then
  checks generation. Active composition/selection defers replacement. The global caret is
  retained separately when it leaves the bounded viewport; input queues while its window
  reloads, and rotation stores the visible byte anchor separately from that caret.
  Tests cover stale completion, queued Chinese composition and the Activity round trip.

- **Backward rolling must retain the viewport's bottom rows (2026-11-15)**: scrolling toward
  earlier text jumped backward by dozens of lines, while scrollbar seeks worked. Prepending
  a fixed half-window dropped still-visible trailing rows, so restoring the correct top
  anchor exceeded the new layout's maximum scroll offset and clamped it backward. Bound
  the prepend distance by the bytes needed through the viewport bottom and overscan, with
  room for encoding alignment. The window stays bounded; tall unwrapped UTF-16 viewports
  exercise repeated rolls and verify that the visible byte anchor survives each replacement.

- **IME bookkeeping must not undo viewport navigation (2026-11-12, experimental large-file
  editor)**: after editing, dragging the thumb jumped back or appeared ineffective, even
  after saving. `finishComposingText` used the same offscreen-caret reload path as typing,
  and unchanged `setSelection` echoes requested caret visibility. Window replacement's
  `restartInput` could also deliver an old connection's completion against the new text.
  Completion now only clears composition; unchanged selection echoes preserve the viewport,
  and completion/selection callbacks from a replaced Editable are ignored. Actual queued
  input still reloads the retained caret; completion waits behind any already queued
  composition. Native-Skia API 28/34 tests cover unsaved and saved edits, real thumb events,
  complete-document scrolling and detached carets. API 24/28/34 tests cover queued Chinese
  composition and closing a stale connection without ending a newer composition.

- **Remote editor temporary files must remain discoverable (2026-11-12)**: an embedded FTP
  server omitted dot-prefixed siblings from default listings. The upload succeeded, but
  `stat` could not verify it. Unique editor `.twigpart`/`.twigbackup` names now have a visible
  `twig-` prefix. Remote saving verifies the upload before renaming anything, keeps the old
  file through the rename exchange and treats lost acknowledgements as uncertain; it never
  retries by overwriting a possibly committed target. Real FTP/SFTP adapter tests and a
  stateful HTTP WebDAV test cover replacement, undo and failed commit restoration.

- **Line-index completion can change viewport geometry (2026-11-12, experimental large-file
  editor)**: a late accurate line number adds gutter digits, narrows the wrapping layout and
  changes its pixel range. Preserving the old numeric scroll offset can then move a thumb away
  from EOF. Gutter growth retains the byte/pixel anchor, with an explicit EOF branch restoring
  the new layout's maximum offset. The anchor stores row top minus scroll offset, so
  subtract that displacement from the row's new top when restoring the scroll offset.
  Native API 28/34 tests cover the late update. Network
  original counts come only from downloaded immutable pages; unknown prefixes remain unknown.
  Coalesce page notifications and keep one line lookup in flight per viewport generation,
  otherwise a whole-file cache fill during Save can enqueue thousands of obsolete lookups.

- **Editor commands must retain the current window when it still covers the caret (2026-12-16)**.
  Paste, cut and line commands rebuilt the display with reset scroll offsets, so an edit in
  the visible area could jump to a different row. Reuse the current window start and its scroll
  offsets, as undo and redo do, and reveal the caret only as needed. When a line edit already
  produced syntax tokens for the installed window, exclude that window from the background
  highlight request. Keep valid lexer checkpoints before the edit and recheck downstream
  state when needed, since moving a line can change which later text is inside a comment or
  string. Verify the top visible row and caret after edits in a scrolled document.

- **Legacy byte offsets must come from original tokens (2026-11-12, experimental editor)**:
  GBK trail bytes can look like ASCII and GB18030's four-byte characters contain ASCII digits.
  Raw-byte literal matching can therefore edit the middle of a character. Legacy literals now
  stream decoded UTF-16 units with original byte endpoints; regex units also retain their input
  byte maps. Editing joins the unchanged prefix/suffix maps with only the encoded insertion.
  Never infer unchanged offsets by re-encoding decoded text: platform code-page mappings need
  not be bijective. Strict unrepresentable input is rejected before the document changes.
  A truncated sample must first pass the decoder with end-of-input=false before trimming up
  to three incomplete tail bytes. Try that valid prefix for each charset before falling back
  to the next: otherwise a cut UTF-8/GB18030 character can falsely select Windows-1252.
  Malformed bytes must not be "fixed" by trimming them. BOM/explicit choices retain priority.

- **Decoding support is not random-access editing support (2026-11-12)**: combining unknown
  encodings, unsupported editing and malformed bytes in one error stranded readable files.
  The editor now keeps its raw byte document before detection and offers distinct recovery
  states, original-file charset previews and sequential read-only pages. A stateful decoder
  must survive between pages; reopening a decoder at each byte boundary corrupts ISO-2022-JP.
  Bound both output characters and newly read bytes: an escape-only stream can emit no text
  for gigabytes. Strict UTF-8-copy conversion reports original invalid-byte offsets, retains
  accepted edits and cleans incomplete output. Never substitute replacement characters.
  Detection samples do not validate later windows. Transitioning to recovery must wait behind
  already accepted input; a background decode failure must not reject an edit already shown.
  Search/replacement must release their busy flag before loading recovery's first page.
- **Cancellation must join a queued output producer (2026-11-12)**: cancelling an Activity's
  await does not stop the serialized session worker. Closing/deleting Save as output immediately
  races a producer still blocked in IO. UTF-8 conversion uses a pending/running cancellation
  gate and an independent completion signal, since ViewModel cancellation also cancels the
  ordinary work result before IO finishes. A cancelled pending operation cannot start; a
  running one finishes before output cleanup. Tests cover cancellation while queued, while
  a write blocks, and while its ViewModel is cleared. Jump-to-end computes document size on
  that same queue, after pending edits, rather than using the lagging UI byte count.

- **Long-press movement is not GestureDetector.onScroll (2026-11-13)**: the editor selected
  one character on long press but had no persistent handles, and its drag branch lived in
  `onScroll`. Android's GestureDetector suppresses that callback once it enters long press,
  making manual range adjustment effectively unavailable. Selection now processes raw pointer
  moves after long press, selects words/graphemes initially and draws separate start/end handles
  with 48 dp hit targets. Edge dragging scrolls only the loaded window; release, cancellation,
  window replacement and detach stop its animation callbacks. Selection updates must not reveal the
  caret and undo the user's drag. Bidi handle affinity follows the selected run, not necessarily
  the paragraph's primary caret position. Hit testing must also consider secondary boundary
  positions and preserve the moving endpoint on ties, or a stationary Arabic handle collapses
  the range. Compare bounded neighboring visual/logical candidates, not every character of
  a long line. The overlaid right fast scrollbar yields while a
  range is selected so it cannot intercept a nearby handle. Native API 28/34 tests exercise
  real long-press/move/up events, crossed handles, RTL placement, clipboard/Cut and cancellation.
  RecyclerView-based Hex selection must also process the first intercepted event itself:
  ViewGroup can send only CANCEL to the child without delivering that event to the parent's
  touch handler. A stationary long-press followed directly by UP otherwise leaves dragging
  active. Cover both direct release and release after MOVE, then start another gesture.

- **Stationary MOVE events must preserve word selection (2026-11-13)**: tests that sent
  only DOWN, timeout and UP missed a real-finger regression: a subsequent MOVE reset the
  selection end to the hit-tested caret, shortening `value` to `val`. Preserve the initial
  word during the held gesture, ignore touch-slop jitter, and extend from its opposite edge
  when dragged outside. Separate handle gestures can still shorten it. Regressions must
  include zero-distance MOVE and jitter before release, not just the initial selection.

- **A horizontal window is not a whole line (2026-11-13)**: a 16 MiB single line could not
  be reached by dragging the bottom thumb to the right. The thumb covered only the decoded
  16 KiB window; reaching its edge rolled another window under it and reset its fraction.
  Keep a logical-line byte range across thumb seeks and overlapping window rolls, with
  explicit start/end handling. Resolve remote bounds only for requested navigation, in
  cancellable bounded reads; never decode or lay out the whole line. Real DOWN/MOVE/UP
  tests cover both ends of a 16 MiB line, release/IME callbacks, and a long middle line
  with CRLF, multibyte text and independent header/footer lines. Endpoint-only tests missed
  a second failure: the window omitted a following short row at the left edge, suppressed
  the long row's number when starting mid-line, and inferred vertical overflow from missing
  bytes. Retain following logical rows independently, keep unwrapped row numbers and derive
  vertical overflow from logical height. Compare actual row pixels and both gutter labels
  through repeated horizontal seeks; also exercise selection, copying and queued input on
  separately retained rows. Returning the caret to a later logical row (including Enter
  at the right edge) must also return the first row to its true line start, not the start
  of its loaded tail. Retain an independent bounded prefix with its own byte map for
  drawing, hit testing, selection and highlighting; omit the overlapping tail. Request
  it even when the primary window already fills the viewport vertically. Pixel checks
  must distinguish the original head from its tail, then exercise typing, CRLF/hardware
  Enter, prefix copying and subsequent horizontal seeks.
