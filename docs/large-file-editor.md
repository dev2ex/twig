# Native large-file editor experiment

Branch: `feat/large-file-editor`. Open a local or remote file in the text viewer, then choose
**Large-file editor (experimental)**. The regular viewer remains the default. No version
number has been spent on this experiment.

The file pane's **Open as** menu also opens the editor directly. Use this for huge single
lines so the regular viewer never has to lay out its initial megabyte first.

## Implemented scope

- A custom `View` owns a bounded `Editable` and `StaticLayout`, not an `EditText` or a
  whole-file Android layout. The underlying byte document is never truncated for display.
- UTF-8, explicit-endian UTF-16, GBK, GB18030 and ASCII-compatible single-byte encodings
  (including Windows-125x, ISO-8859 variants, Windows-874, KOI8 and ASCII), with original BOM
  and unchanged bytes retained. Other runtime-supported decoders, including Big5, Shift-JIS
  and ISO-2022-JP, have a bounded sequential read-only preview and UTF-8-copy conversion.
  Encoding detection samples the beginning; each editable window is strictly decoded.
  This is not validation of the whole file.
- Windows normally decode at most 16 KiB of source bytes. A window may grow to 64 Ki UTF-16
  units during editing. Oversized input/paste is rejected as a whole, without deleting the
  selection. Move to another window to reload a bounded portion of the document.
- Rolling vertical scrolling loads overlapping windows automatically, preserving a visible
  byte/pixel anchor. Unwrapped long lines can roll horizontally. Fling, byte-proportional
  seeking, wrapping, caret, local drag selection, clipboard and native IME are supported.
  Double tap or long press selects a word; persistent start/end handles adjust the range
  after lifting. Whitespace and VS Code's default ASCII separator set delimit words,
  including path separators, dots and brackets. Underscores remain in identifiers;
  Chinese punctuation has no extra boundary rule. Combining marks and emoji stay together
  without an intervening separator.
  Touching whitespace or operators selects their respective contiguous run.
  Holding a word selection preserves the original token despite finger jitter; dragging
  outside either edge extends the range. Separate handle drags can shorten it.
  Dragging near an edge scrolls within the loaded window. Selection respects surrogate byte
  boundaries and RTL run affinity. Full-window selection is labelled **Select current window**
  unless the complete document is loaded. An active selection or composition defers rolling;
  the right fast scrollbar yields to selection handles until the range collapses.
  A caret outside the displayed window retains its byte position; subsequent input reloads
  its window and replays queued IME updates instead of inserting at the viewport anchor.
- A conventional toolbar provides Save, Search and Undo, with remaining actions in overflow.
  The old bottom slider/window buttons are removed. A compact footer shows encoding, file size
  and navigation position; unsaved state is shown beside the filename. A right-edge draggable
  `FastScrollBar` reuses the Hex View control, including its transient thumb and touch target.
  Fully loaded documents scroll by exact viewport pixels; unloaded text navigates by byte
  proportion, not globally indexed visual line heights. Dragging retains the editing caret.
- A fixed left gutter draws logical line numbers for visible rows only. Wrapped continuations
  and an indexed window's leading partial line have no repeated number. Unknown prefixes show
  `…`. LF and CRLF count as line endings; a standalone CR remains ordinary text, matching the View.
  Native local files build a sparse index in cooperative background turns. Remote files index
  already downloaded cache pages; they never fetch an unknown prefix just for the gutter.
  **Build complete line index** explicitly offers a remote whole-file read with confirmation;
  **Stop line indexing** cancels the scan and retains its completed blocks.
- Find/replace offers next/previous matches, automatic wraparound and single replacement followed
  by next. Literal and line-regex search cover the document; cross-line search freezes the current
  window or selection as its bounded scope. The complete byte match is retained for single replace,
  even if only part fits the viewport. Search is cancellable by closing it or changing its query.
- Background lexical highlighting for recognized filenames, with resumable comment/string,
  XML tag and Markdown fence state. Only foreground-color spans are applied; old IME spans
  and row geometry are preserved. Distant unknown lexical state displays plain text while
  bounded worker turns advance checkpoints. Existing oversized-line guards still apply.
- Undo/redo, including across saves, survives Activity recreation through a ViewModel.
  It does not survive process death. Hardware arrow keys and deletion are supported;
  keyboard shortcut completeness and accessibility remain work to do.
- Small saves overwrite changed byte ranges, append, truncate, or rewrite changed tails.
  The planner chooses temporary replacement when selective saving would move more bytes.
  Larger operations otherwise offer both options. A dedicated menu command offers replacement
  regardless of size. Cancel allows manual backup.

This is an editing/save prototype, not yet a replacement for the complete text viewer.
Cross-window selections and SAF mutation adapters remain unimplemented.
Remote saving uses selective writes on SFTP, SMB2/3 and NFSv3/v4.0 connections;
other backends retain the full-replacement path. Neither
desktop-class text behavior nor device frame-time performance is claimed by JVM tests.

## Document model

`core-fs/.../edit/ByteDocument.kt` contains a persistent AVL rope. Leaves store a source,
source offset and byte length. Branches store subtree byte lengths and heights. Changes
split/join the path to the edit; no following absolute offsets are rewritten. Adjacent
contiguous leaf sources are coalesced. Snapshots and undo share immutable nodes.

Original data stays behind a positional reader. Added data is append-only in an app-private
scratch file. A maximum of 128 undo roots is kept by default. Current memory is proportional
to pieces/history roots, active windows and bounded transfer buffers, not file bytes.
Scratch storage still grows with the editing session; obsolete additions are not compacted
yet. History metadata and pending input also need future budgets for very long sessions.

`LineIndex` keeps one LF count per known 64 KiB immutable source block in a sparse sum tree.
Known-count and line-count aggregates distinguish an unscanned prefix from a known zero.
It caches complete piece-subtree counts against immutable rope-node identities, so edits,
Undo/Redo and saves reuse unchanged subtrees without rewriting later line numbers. Split
source ranges use bounded boundary reads from known blocks; added/spooled sources can be
indexed on demand, with a 256 KiB read budget per turn. Weak source/node keys and a 128-entry
boundary-count cache avoid permanently retaining obsolete document trees.

The index stores no per-line offsets and does not change document revisions or dirty state.
Memory grows with indexed source blocks and visited piece nodes, rather than the number of
lines. A completely scanned contiguous source needs roughly two sparse-tree nodes per block
plus its fixed-depth leading path; scattered remote pages need more paths, bounded by the
47-level source-block address space. This is an algorithmic description, not a measured heap
size. The View's logical-start array is bounded by its current Editable. LF-only counting
also makes a CRLF pair spanning source blocks or pieces count once without boundary repair.

`TextWindow` maps valid UTF-16 boundaries to encoded byte offsets. Surrogate interiors
cannot be used as edits. Seeking into a multi-byte character advances to a valid boundary;
the untouched bytes before it remain in the document. Window end trimming is permitted
only at a non-EOF boundary, never to hide malformed trailing bytes. Decoding is injected
from Android's existing `TextCodec.strict`.

Legacy windows map decoded UTF-16 indices to their **original** byte token lengths; they do
not re-encode unchanged text to infer positions. An edit joins the old prefix/suffix offset
maps with the strictly encoded insertion. Unrepresentable input/paste is rejected as a whole
with an encoding-specific message, retaining the old text and selection contents. There is
no automatic conversion or replacement with `?`. Explicit GBK and ASCII choices are available
in both viewers' encoding menus; automatic detection continues using the existing preference
order (GB18030 covers ordinary GBK bytes).

GBK/GB18030 are not universally self-synchronizing. `TextEncoding` composes two-/four-state
block transitions backwards until a boundary checkpoint or an unambiguous state is reached.
It stores one latest checkpoint per 64 KiB immutable source block, plus full-block transition
summaries. Piece boundaries produced by text edits are also known character boundaries.
Metadata follows immutable source identities through edits and Undo/Redo, using weak reader
keys without retaining byte buffers. Local line scans and remote original-cache page fills
seed these summaries without extra IO. Sequential windows remember their endpoints.

**A first distant seek through an unread, ambiguous GBK/GB18030 run can read the entire
preceding run, including on a network file.** Random positional IO cannot infer its phase
without that information. Previously observed transitions avoid downloading that prefix again,
but metadata traversal can still be proportional to its block count. Alignment checks
cancellation between blocks; a blocking backend read itself may finish first. This encoding
requirement is separate from the gutter's policy of never downloading an unknown prefix
solely to count its lines.

## Encoding recovery and UTF-8 copies

The editor's **Text encoding** action previews at most 4,096 UTF-16 units of the original
file before reopening it. Explicit choices override the BOM and automatic detection, and
successful choices are remembered per file. Automatic clears the override. Reopening with
another encoding requires explicit discard consent if there are unsaved edits; cancelling
the preview or discard prompt retains those edits and the original bytes.

Three states are distinct: no encoding recognized, a decoder recognized but random-access
editing not implemented, and invalid bytes under the chosen encoding. They lead to read-only
recovery, not replacement-character editing or a dead-end error. Supported inputs continue
into the custom editable View. Unsupported decoders retain their state between sequential
**Next segment** pages; **Start** restarts from the beginning. Each page retains at most 4,096
UTF-16 units and requests at most 64 KiB of new input, even for escape-only ISO-2022-JP.
The original identification sample is a separate bounded 64 KiB read. Preview does not build
a whole-file character/line index. There is no arbitrary seek in this sequential fallback.

**Create UTF-8 copy** streams the current byte-document snapshot, including accepted unsaved
edits, to a newly named file through the ordinary Save as picker. It uses strict decoding,
removes a matching leading source BOM, writes UTF-8 without BOM, and preserves line endings
and embedded U+FEFF. Progress counts input bytes; Cancel removes the incomplete destination.
An existing destination is never overwritten. Success opens the copy and leaves the original
editor available, with its edits retained. Unknown input requires choosing an encoding first.

Invalid sequences stop preview/conversion at their original byte offset, never substitute
U+FFFD or skip bytes. A failed conversion removes its partial output and leaves the original
unchanged. Later window/search decoding failures block further input only after already
accepted edits have passed through the serialized document queue. The exact current raw
snapshot remains available through ordinary **Save as**. Editing across invalid-byte
placeholder blocks remains unimplemented; the recovery UI stops at the bad sequence.

Conversion uses the serialized source queue without downloading and retaining every original
remote page just for Undo. Cancellation waits for an already-running blocking producer before
closing/deleting its output, including during Activity/ViewModel destruction; a queued producer
cancelled before starting cannot later write to that closed stream. A blocking backend call
may still finish before cancellation takes effect. Source stamps are checked before/after
conversion; source changes fail the operation and discard the partial copy.

## Saving

`SavePlan.between` compares source identities and source offsets at equal destination
offsets in the saved and current piece sequences. This costs O(old pieces + new pieces),
not O(file size), and does not read file contents. Matching spans are skipped; adjacent
changed spans are merged. It also skips re-aligned unchanged islands after structural edits.
Identical bytes from different source identities can cause an unnecessary write, never a
false unchanged classification.

Examples for a 10 GB file:

| Change | Planned writes |
| --- | --- |
| Equal-byte-length replacement at 1 MB | The replaced range |
| Append at EOF | Added bytes only |
| Delete the last 2 KB | No writes, final truncation |
| Insert near EOF | The inserted bytes and displaced tail |
| Replace 4 bytes at 1 MB and insert near EOF | The 4-byte patch and changed tail; middle skipped |

Before mutation, `InPlaceSave` stages every planned output range. It also retains original
bytes that would be overwritten/truncated in a disk-backed `PreservedReader`. This avoids
read-after-overwrite corruption and keeps old snapshots/undo valid. Adjacent preservation
records are merged, so a sequential large save does not create a record per transfer block.

For native local files, the session compares estimated write volume: `2 * S + H` for
selective saving versus `N` for full replacement. `S` is the planned changed output, `H` is original data not yet retained
that would be destroyed, and `N` is the complete result size. Selective saving writes `S`
to staging and again to the target, plus `H` to history; approximate read volumes have the
same comparison. Already retained ranges and an original inode detached by replacement
reduce `H`; estimating this requires no source reads. Ties keep selective saving. Arithmetic
avoids overflow. If selective saving costs more, the UI offers replacement or Cancel only;
the session also enforces this routing when saving directly.

For a small insertion with a displaced tail of length `T` on a fresh session, `S` and `H`
are approximately `T`, so the IO boundary is `3 * T > N`: insertion before roughly two
thirds of the file favors replacement. Counting temporary space alone gives `2 * T > N`,
which explains a midpoint boundary. Equal-length sparse patches do not obey a position
boundary. This heuristic does not predict latency: sync cost, random IO, cache/storage type,
old inode retention and available space also matter. Existing benchmark samples compare
forced saver paths and predate this automatic policy; they remain algorithm comparisons.

**Truncation itself is cheap, but preserving a large deleted tail for undo still costs IO
and disk space.** The save choice includes this cost. Keeping undo while making arbitrary
destructive changes cannot be free. Preparation failure/cancellation leaves the target
unmodified. After mutation begins, cancellation is deferred; short writes are completed,
zero-progress writes fail, truncation follows data writes, and successful completion requires
sync. An interrupted save leaves the document readable, reports partial mutation, and
requires complete replacement rather than silently retrying against an uncertain baseline.

Native replacement creates a unique sibling, streams the full document, syncs the file,
copies permission bits, checks for external changes and renames over the original without
deleting it first. It never silently falls back to in-place writing. The initial descriptor
is retained for undo after replacement; subsequent obsolete target descriptors are closed.
This can retain the old inode's disk allocation until the session closes. Existing hard
links continue to refer to the old inode. Ownership, ACLs, xattrs and directory-fsync crash
durability are not yet fully covered; replacement is experimental for this reason too.

Conflict detection uses file identity, size and timestamps. It is best effort, not a lock
against an uncooperative concurrent writer or a full-file integrity check. Do not test with
the only copy of valuable data or with a log being actively written by another process.

## Rolling layout and highlighting

The View normally owns one 16 KiB decoded window, not a whole-file Android layout. Near
its edge it requests an overlapping replacement on the serialized IO worker. Completion
checks the text generation, active selection/composition and the **current** visible anchor,
so stale reads cannot overwrite subsequent input. Vertical overscroll is carried into the
new layout; the original global caret remains independent of the viewport. Horizontal
extent is cached per layout rather than measured on every gesture. No network or decoding
runs in drawing or gesture callbacks.

Rolling is bounded overlap and anchoring, not an exact global visual-line index. Word
wrapping can reflow a long logical line when an earlier window starts inside that line;
byte anchoring keeps the same content nearby but does not promise identical pixel positions
for every font, bidi paragraph or arbitrary wrap boundary. Real-device fling/IME behavior
still needs user-operated validation. Selections remain local to a window.

`WindowHighlighter` retains at most 512 sparse lexical checkpoints, with no retained source
strings. A worker turn scans at most approximately 256 KiB plus one bounded decode window,
then yields to queued edits/navigation. Local edits invalidate checkpoints near and after
the edit; undo/redo invalidates all checkpoints. Sequential viewing reuses the previous
states. The first distant seek may need to scan the intervening bytes in the background;
its latency is not claimed to be O(1). Highlighting is lexical, not a language parser;
Markdown support currently focuses on headings and fenced code.

## Remote files

`RemoteEditFile` uses the registered `FileSystem`, real `stat` metadata and `openRandom`.
Original 64 KiB pages are retained in a sparse private disk cache; sequential pages merge
interval metadata. Memory scales with visited disjoint intervals, not file byte count.
Backend positional-read efficiency still determines seek latency. All cached original bytes
remain immutable to snapshots; before replacement or export, remaining original pages are
downloaded and the network reader is closed, preserving undo independently of the path.

The optional `RandomWrite` capability opens **existing** files without create/truncate/append
flags and exposes positioned writes, length changes and synchronization. SFTP, SMB2/3 and
NFSv3/v4.0 opt in; backend names are never used as capability evidence. Selective saves
reuse `SavePlan` and the same staged `InPlaceSave` engine. Before mutation, affected original
64 KiB pages are retained, including full boundary pages and any original truncated suffix.
This prevents later page fills from mixing changed server bytes into the original snapshot.
The cache supplies undo directly, without copying those pages into another history spool.
Append reads no original bytes; repeated edits reuse retained pages.

Remote cost compares `2 * S + H` with `N + C`, where `C` is every original page still missing
from the cache: full replacement must download those pages too to retain undo. Both costs
are IO-volume heuristics, not latency predictions, and comparisons avoid Long overflow.
A broad original deletion can therefore remain selective even when the local-file planner
would choose replacement. Restoring a large cached suffix may favor complete replacement.

Each mutation handle belongs to its own native connection where required; SMB serializes
all handle calls on that connection's executor. Mutations never reconnect/replay. Short
writes loop, truncation follows data writes, and synchronization/CLOSE failures retain the
editable snapshot and require full replacement or export instead of blind retry. SFTP uses
`fsync@openssh.com` only when advertised with version 1; otherwise the UI reports server
acknowledgement without claiming stable-storage flush. SMB and NFS call their native fsync.
Original read-handle failures discard that reader, allowing a later explicit read attempt
to reopen; original pages affected by our own writes have already been retained.

When selective writes are unavailable or more costly, saving uploads the **complete** result to a unique visible `.twigpart` sibling, closes the
stream, verifies its size and rechecks target metadata. It renames the old target to a
unique `.twigbackup` sibling, then renames the completed upload to the original name. There
is no delete-first or direct-overwrite fallback. The exchange is **not atomic**: the original
name can briefly be absent, and protocols that emulate rename with copy/delete cost more.
The backup is deleted only after an acknowledged commit. Cleanup failure is a successful
save with a retained-backup warning. This flow requires directory create/rename permissions.

Upload failure leaves the old target and reports the temporary path. Failed/lost rename
acknowledgement reports recovery names, attempts restoration only when the destination is
absent, and blocks further saves until reopening. It never overwrites a possibly committed
destination to roll back. A foreground **Save as** streams the editable snapshot to another
destination for rescue; it does not mark the original saved. Caches/undo do not survive
process death, and retained remote temporary files/backups may need manual cleanup.
Metadata conflict checks remain best effort, with no cross-protocol ETag/CAS guarantee.

Embedded FTP and SFTP servers plus an HTTP WebDAV test exercise real adapters. Isolated
Samba SMB2/SMB3 and Ganesha VFS NFSv3/NFSv4.0 servers exercise the production JNI stack for
selective saves. S3 interoperability, ACL/ownership behavior and slow/mobile-network
performance remain unmeasured; no protocol-wide atomic-save claim is made. FTP positional
overwrite, WebDAV partial-update extensions and SMB1 selective writes are not enabled.

## Search and right-edge scrolling

`TextSearch` shares the streaming matcher with batch replacement, without constructing replacement
snapshots during search. Forward search stops at the first accepted match. Literal previous-search
runs reversed KMP from the cursor. Regex previous-search scans bounded blocks backwards, preserving
complete logical-line context for anchors/lookbehind and avoiding synthetic empty matches at block
ends. Zero-length navigation advances a complete Unicode code point. Exact byte ranges and expanded
replacement are tagged with the document revision; stale matches cannot be applied.

Cross-line search operates on the window/selection captured when search opens or its mode changes,
not on arbitrary fragments of a huge document. It retains the existing 256 KiB regex-unit limit and
killable worker. Single replacement recalculates capture expansion from the current replacement field,
commits one ordinary edit and then searches onward. It does not save automatically. Highlights and
native selection remain viewport-bounded; the explicit Replace button operates on the complete match.

A frame overlays the Hex View `FastScrollBar` in a 24 dp strip physically on the right, including RTL
layouts. The editor reserves right padding for it. Thumb movement keeps only the latest pending seek,
with at most one window read in flight; releasing cannot leave the last destination behind queued
intermediate seeks. Navigation invalidates older rolling requests, preserves the editing caret and
uses exact top/bottom endpoints. Within a complete loaded document, fraction maps to the local pixel
scroll range. For unloaded variable-width/wrapped text, byte proportion is an approximation until a
global visual-line index exists. This phase does not build that index or claim pixel-accurate global
scroll fractions. See [phase 5](benchmarks/large-editor-2026-11-12/phase-5.md) for checks and IO comparison.

## Batch replacement

**Replace all** offers literal text, line regex and cross-line regex, with an optional current
selection scope. Literal matching is case-sensitive streaming KMP over encoded bytes, including
piece/chunk boundaries. UTF-16 matches must be aligned; range endpoints must be complete Unicode
characters. Regex supports inline flags, numbered/named capture replacement and escaped replacement
characters. Named replacement references require Android 8+; Android 7 must use numbered
references because `Matcher.group(String)` is API 26. `\n` in a replacement means an escaped literal `n`; paste an actual newline to insert one.
Line mode excludes CR/LF, treats CRLF as one delimiter and includes the final empty logical line.
Cross-line mode treats the selected range (or whole file) as its complete regex input; it cannot
look outside that range. Each encoded line/range is capped at 256 KiB and queries at 16 Ki UTF-16
units. Oversized input fails the operation rather than silently splitting its regex semantics.

Preparation freezes the document revision, builds a new snapshot and shows up to 20 bounded
previews at original byte offsets. Confirmation publishes one undo step; cancellation, matching
failure or stale revision leaves the document unchanged. Saving is a separate operation through
the existing selective/replacement planner. No match produces no undo entry. Empty matches advance
according to the regex engine; positions inside surrogate pairs are skipped, and consuming a partial
surrogate pair is rejected. BOM and untouched line endings retain their original bytes.

The Android backtracking engine runs in a non-exported `:large_regex` process. Up to 512 logical
lines / 256 KiB are batched through bounded temporary-file IPC; no per-match Binder calls or giant
Binder payloads. A main-thread timer kills a worker taking more than two seconds per batch; Cancel
also terminates it. Expanded replacements are capped at 1 Mi UTF-16 units and each batch response
at 32 MiB. Startup has a five-second deadline. Only one editor owns the regex worker at a time.
The worker skips normal application initialization. Process failure never publishes partial output.

Sparse output shares original slices and reuses one encoded literal replacement. At 4096 pieces and sufficient edit density,
or a hard 65,536-piece limit (checked every 1024 matches), output switches once to buffered sequential disk
storage. Untouched outer prefix/suffix ranges remain references, including edits near a multi-GiB
file tail. This trades scratch IO for bounded new tree metadata; dense replacement can be slower
than whole-string replacement. Applied scratch sources are sealed to release file descriptors;
files remain until current/saved/undo/redo/exported snapshots no longer need them. Exported sources
are pinned for the session. Preview cancellation immediately reclaims its private scratch files.
See [phase 4](benchmarks/large-editor-2026-11-12/phase-4.md) for measurements and remaining device checks.

## Automated verification

```sh
./gradlew :core-fs:test --offline
./gradlew :app:testFullReleaseUnitTest --offline \
  --tests 'com.twig.app.ui.largeeditor.*' \
  --tests '*TextViewerSaveAsTest' --tests '*TextFileCharsetTest' \
  --tests '*TextCharsetPickerTest' --tests '*CodeHighlighter*'
./gradlew :app:assembleFullRelease --offline
```

Core tests include independent flat-reference comparison across 5,000 seeded edits and
undo, AVL invariants, an 8 GiB generated source with no original reads during editing or
planning, repeated saves with preserved old snapshots, all save classes, re-aligned spans,
short/zero writes, read/truncate/sync failures, conflict detection and cancellation. Encoding
tests exercise arbitrary seek offsets and source-window boundaries with supplementary
characters, combining characters, RTL text, CRLF and UTF-8/UTF-16 BOMs.

Robolectric tests exercise Chinese composition, emoji deletion, UTF-16 edit offsets,
oversized paste rejection, bounded long-line drawing, queued edit ordering, save-followed-by-
undo, replacement followed by in-place saving, a real sparse 1 GiB source, Activity recreation
and immediate Save while input is queued. These tests do not measure a real phone's IME or
GPU behavior.

### Recorded verification, 2026-11-12

Measured save and viewport comparisons, raw samples and reproduction commands are in the
[host comparison report](benchmarks/large-editor-2026-11-12/README.md). It includes an equal-window
EditText control and the head-insertion case where selective saving is slower. The
[phase 2 validation](benchmarks/large-editor-2026-11-12/phase-2.md) records rolling, highlighting
and remote-save coverage separately; the original timing samples predate those features.
The [selective remote-save report](benchmarks/large-editor-2026-11-12/phase-3.md) adds protocol
coverage and measured transfer-byte comparisons.

- `:core-fs:test`: 73 tests, zero failures/errors; 17 tests belong to the new document/window engine.
- Selected app suites above: 66 tests, zero failures/errors. The new editor contributes
  35 executions: view behavior on API 24/28/34, sessions and Activity recreation on API 24/34.
- Full and libre release assemblies and their vital lint checks passed. `tools/verify-apk.py`
  verified version 1.18.1 (322), configured release signing, native alignment, ABI contents
  and distribution checks for both APKs. Reported sizes: full 10.99 MiB, libre 10.95 MiB.
- A regression test initially demonstrated piece growth during 10,000 adjacent keystrokes.
  Boundary coalescing now leaves exactly two current pieces: the original and additions.
- Disposable fixture generation ran successfully. No phone UI was automated; the checks
  below remain pending user observations. No device timing or peak-heap measurements are claimed.

### Save-cost policy follow-up, 2026-11-12

- 77 core and 70 selected app functional tests passed, zero failures/errors. Each suite
  also skipped its one opt-in benchmark. The earlier raw comparison samples were retained.
- New coverage checks the IO tie boundary, one-byte insertions around two thirds, sparse
  head patches, append/truncate, Long overflow, retained/clipped/detached history estimates
  without source IO, automatic target replacement versus in-place saving, and undo afterward.
- API 24/34 Activity checks verify that an expensive selective save offers replacement only,
  Cancel leaves the original untouched, and accepting replacement writes the pending edit.
- Full release assembly and vital lint passed; the resulting 1.18.1 (322) full APK passed
  `tools/verify-apk.py`, including signing, alignment, ABI and distribution checks (10.99 MiB).
  No phone interaction or timing was automated.

### Rolling/highlighting/remote follow-up, 2026-11-12

- 87 core, 82 selected app and 29 FTP/SFTP/WebDAV adapter functional executions passed,
  zero failures/errors. Two opt-in benchmark tests were skipped; timing samples were
  not regenerated. See the phase 2 report above for the case matrix and reproduction.
- Final full/libre assemblies, vital lint and APK verification passed. Concurrent lint
  exceeded the default JVM heap once; a one-off 4 GiB heap and serialized workers passed
  without changing repository defaults. Version remains 1.18.1 (322).

### Selective remote-save follow-up, 2026-11-12

- 219 functional executions passed: 97 core, 84 app, 32 FTP/SFTP/WebDAV, 4 native NFSv3/v4
  and 2 native SMB2/3. Two optional timing benchmarks were skipped.
- Real adapters verify non-truncating handles, exact positional writes, append, truncate,
  tail insertion, fsync and undo. A lost SFTP WRITE reply is reported without mutation
  replay and supports explicit replacement recovery.
- Full, libre and optional full NFS release APKs passed R8/resource shrinking, vital lint
  and APK verification at unchanged version 1.18.1 (322). See phase 3 for byte counters,
  raw check counts, artifact hashes and live-test reproduction. No phone UI was automated.

### Search and right-edge scrolling

`TextSearch` shares the streaming matcher with batch replacement, without constructing replacement
snapshots during search. Forward search stops at the first accepted match. Literal previous-search
runs reversed KMP from the cursor. Regex previous-search scans bounded blocks backwards, preserving
complete logical-line context for anchors/lookbehind and avoiding synthetic empty matches at block
ends. Zero-length navigation advances a complete Unicode code point. Exact byte ranges and expanded
replacement are tagged with the document revision; stale matches cannot be applied.

Cross-line search operates on the window/selection captured when search opens or its mode changes,
not on arbitrary fragments of a huge document. It retains the existing 256 KiB regex-unit limit and
killable worker. Single replacement recalculates capture expansion from the current replacement field,
commits one ordinary edit and then searches onward. It does not save automatically. Highlights and
native selection remain viewport-bounded; the explicit Replace button operates on the complete match.

A frame overlays the Hex View `FastScrollBar` in a 24 dp strip physically on the right, including RTL
layouts. The editor reserves right padding for it. Thumb movement keeps only the latest pending seek,
with at most one window read in flight; releasing cannot leave the last destination behind queued
intermediate seeks. Navigation invalidates older rolling requests, preserves the editing caret and
uses exact top/bottom endpoints. Within a complete loaded document, fraction maps to the local pixel
scroll range. For unloaded variable-width/wrapped text, byte proportion is an approximation until a
global visual-line index exists. This phase does not build that index or claim pixel-accurate global
scroll fractions. See [phase 5](benchmarks/large-editor-2026-11-12/phase-5.md) for checks and IO comparison.

## Batch replacement follow-up, 2026-11-12

The [phase 4 report](benchmarks/large-editor-2026-11-12/phase-4.md) records transactional literal
and bounded regex replacement, 226 functional executions and 36 host comparison samples. It
includes dense cases that are slower than whole-string replacement and sparse cases that avoid
materialization. Regex process termination and native engine behavior still need device checks;
Robolectric exercises the host JVM regex and simulated Binder/process-death paths.

### Search/layout follow-up, 2026-11-12

The [phase 5 report](benchmarks/large-editor-2026-11-12/phase-5.md) records the right-edge Hex View
scrollbar, toolbar/search/footer layout, directional find and single replacement. It includes
246 functional executions, host-rendered layout checks and a previous-search read-volume
comparison: 81,924 bytes versus 67,125,252 for a forward rescan of the generated 64 MiB fixture.
Unloaded text still uses byte-proportional navigation; no global visual-line index is claimed.

## Device checks (user-operated)

Generate disposable files with `python3 tools/large-editor-fixtures.py DIRECTORY --size-mib 64`
and encoding/recovery samples with
`python3 tools/large-editor-encoding-fixtures.py DIRECTORY/encodings`. Both refuse existing
fixture names. The encoding manifest includes zero-based malformed byte offsets, baseline
SHA-256 hashes and expected strict UTF-8-copy hashes before edits. See its README for
per-file expected behavior; choose explicit encodings to avoid ambiguous automatic detection.


Generate disposable fixtures with `python3 tools/large-editor-fixtures.py /tmp/twig-editor-fixtures`.
Copy them to the phone and keep the generated originals on the computer for comparison.
Build and verify APK version/signature before installing according to `AGENTS.local.md`.

1. Open `large-log.txt`, enter the experimental editor and jump to EOF. Opening must not
   show the regular viewer's truncation notice inside this editor. Edit the final line,
   save and reopen; preceding content must be byte-for-byte unchanged.
2. Replace ASCII with equal-length ASCII at the beginning and append at the end. Save must
   retain both edits and everything between them. Core tests check actual written ranges.
3. Delete a suffix, save, Undo, save again, then compare with the original. Repeat with
   a suffix large enough to trigger the save choice.
4. Use temporary replacement, then make another small edit and save in place. Undo across
   both saves. Reopen and compare the result; also check permission behavior on the actual
   storage volume.
5. In `unicode.txt` and `utf16le.txt`, enter Chinese with pinyin, replace a selection, type
   emoji and backspace. Rotate during composition and after committing. No duplicated or
   missing characters, accidental BOM removal or changed line endings should occur.
6. Open `single-line.xml` and `huge-line.txt`, toggle wrapping and rotate. Record slow frames,
   stalls and cursor problems. No whole-file line measurement should occur.
7. Paste beyond the window limit over a selection. The whole paste must be rejected and
   the selected original text retained. Copy/Select All must apply to the current window.
8. Change a test file externally while the editor is open. Saving must report a conflict.
   Cancel the large-save prompt and confirm that no write occurred.

9. Scroll continuously through many windows in both directions, then continue typing at a
   caret that has scrolled out of view. Repeat with Chinese composition, wrapping disabled,
   huge lines and a fling while rotating. Check for missing/duplicated input or content jumps.
10. On disposable FTP/SFTP/WebDAV files, save and Undo/save, compare bytes externally, then
    disconnect during upload. The original should remain until the rename phase. Try Save as
    after a reported failure and inspect the named `.twigpart`/`.twigbackup` recovery files.
11. On disposable SFTP/SMB/NFS files, patch a few bytes away from the opening page, append,
    truncate a suffix and insert near EOF. Save and Undo/save each case, comparing complete
    bytes externally. A failed selective write must retain edits and require replacement;
    no mutation is automatically replayed after reconnect.

12. Replace literal text across window boundaries; cancel the preview, then confirm it and
    Undo/Redo once. The on-disk file must change only after Save. Repeat with selection-only scope.
13. In regex line mode replace `(?<key>[a-z])=(\d+)` with `${key}:$2` in a CRLF fixture.
    Confirm that CRLF and BOM survive, and compare complete bytes after Save/Undo/Save.
    Test cross-line `(?s)a.*b` on a small selected range, and reject a range or line over 256 KiB.
14. On a disposable input try a pathological regex such as `(a+)+$` against a long run of
    `a` followed by `!`. Either the engine finishes or its worker times out; the editor must
    remain responsive and retain the document. Cancel mid-scan and rotate during a preview;
    reopen Replace all and confirm a subsequent operation still works.

15. Drag the right thumb rapidly between distant positions and release at EOF/BOF. Check that
    the last position wins and ordinary text scrolling/selection still works. Repeat with wrapping
    off, a small fully loaded file and RTL layout. After scrolling the caret out of view, type and
    confirm input returns to its original position.
16. Open Find and replace. Traverse matches in both directions, wrap around, then replace one and
    Undo. Repeat with Unicode, zero-length regex, captures, CRLF and a match longer than a viewport.
    Change the replacement after finding, then replace; the new capture expansion must be used.
    Close/change search during a long operation and rotate with the panel open.
17. With the keyboard still open, edit near BOF, drag to EOF and release. Repeat after Save,
    with wrapping both on and off and with a smaller fully loaded file. The viewport must
    stay where the thumb was released. Continue typing without tapping another position;
    input must return to the original editing caret. Repeat using Chinese composition and
    hiding/showing the keyboard; no completion callback should pull the viewport back.
18. Check line numbers on a local LF/CRLF file, wrapping on/off and a long line spanning
    windows. Add/remove newlines, Undo/Redo, Save and rotate; subsequent logical lines must
    update and wrapped continuations stay blank. Seek to a distant unindexed location and
    wait for local indexing: `…` must become accurate numbers without pulling away from EOF.
19. On a remote text file, seek to an uncached tail: the gutter must keep `…` while the prefix
    is unknown. Cancel the **Build complete line index** confirmation and verify no scan starts;
    confirm it, stop and resume. Once indexing reaches that position, check its numbers against
    a local copy. Network latency/cancellation and real keyboard behavior remain phone checks.
20. Select GBK/GB18030 or Windows-1252 in the viewer's encoding menu, then enter the large
    editor. Edit/save/Undo/save Chinese or accented text and compare the complete bytes in
    the original encoding. GBK must reject emoji paste without deleting the selected text;
    GB18030 must accept it. Search for ASCII characters/digits that also occur inside encoded
    GB characters: only real text matches should be found. Repeat distant seeks on an
    ambiguous no-newline GB file, including over a network, recording first/repeated read costs.

21. In the large editor, choose **Text encoding**, select an encoding and check the original-file
    preview. Cancel must retain edits; opening another encoding must request discard consent.
    Choose Automatic and reopen the same file: the previous manual choice must be cleared.
22. Open an ISO-2022-JP, Big5 or Shift-JIS file with its encoding selected. Expect a read-only
    explanation, bounded sequential Next/Start previews, and no Save/Replace actions. Create
    a UTF-8 copy, check its complete bytes externally and verify the original is unchanged.
    Cancel a large conversion: no partial copy should remain. Existing destination names
    must be rejected. Repeat with a network source and check that preview does not scan it all.
23. Open explicit UTF-8 with an invalid byte in the first page, then with an invalid byte after
    64 KiB. Expect a distinct invalid-byte diagnosis and strict conversion failure showing an
    offset. In the latter case, edit a valid prefix before visiting the malformed window;
    recovery must retain that edit and the exact invalid byte in ordinary raw Save as.
    Invalid bytes must never be saved as replacement-character UTF-8.

24. Double-tap or long-press English/Chinese text and release. Words must stop at whitespace,
    operators and punctuation; `file_name` remains one identifier.
    Long-press `value=ORIGINAL/value-ORIGINAL` over `value` and either `ORIGINAL`, slightly
    move the held finger, then release: only the complete `value` or `ORIGINAL` under the
    finger must remain selected and Copy must return it exactly. Check `-`, `/`, `=`, `+`,
    dots, quotes and brackets. Chinese punctuation must not introduce extra boundaries.
    Drag outside either edge to extend, then back inside to restore
    the original token. Drag both visible selection handles, including
    crossing their order; Copy/Cut/Paste must use the displayed range, and Cut/Undo must retain
    exact bytes. Hold a handle near viewport edges to scroll, then release/cancel: scrolling
    must stop and stay inside the loaded window. Check wrapping on/off, Arabic mixed with
    English, emoji and a read-only view. The right fast-scroll thumb must yield while selected
    and return after tapping to collapse the range. Floating menu placement/hit targets and
    actual IME behavior still require a phone check.

Record device model, Android version, fixture size, storage location and observations. Native
UI interactions are left to the user as required by this machine's working guide.
