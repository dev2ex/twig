# Sparse logical line numbers

Branch: `feat/large-file-editor`, following `44b2716a`. No version bump, installation or publication.

## Behavior

A fixed left gutter draws logical line numbers only for visible starts of lines. Wrapped
continuations have no repeated number; an indexed leading partial line also stays blank.
Unknown absolute positions display `…`. Index results carry the viewport generation, so old
results cannot renumber another window. Increasing gutter width preserves the byte/pixel
anchor and the exact EOF endpoint. Horizontal scrolling moves the text, keeping the gutter fixed.

Native local files build the original-source index in serialized background turns of at most
256 KiB, yielding between turns. Remote files observe the immutable 64 KiB cache pages already
fetched by other operations. A line-number query does not download an unknown original prefix.
Opening or seeking can therefore keep unknown numbers until preceding blocks are available.
The overflow menu offers **Build complete line index**, with a whole-file-read confirmation for
remote files. Cancel does not start scanning; **Stop line indexing** retains completed blocks.
An explicit remote scan reads at most one source block per worker turn, so cancellation and
queued editing can run between reads. Blocking backend calls cannot be interrupted immediately.

## Index design and editing

`LineIndex` stores LF counts in a sparse sum tree keyed by immutable source-block offsets.
Each subtree records both its line count and the number of known blocks; missing blocks are
never interpreted as zero. It also weakly caches LF totals by persistent document-rope node
identity. Querying a current document uses its pieces and cumulative lengths, rather than
rewriting absolute positions when edits shift the suffix. Undo/Redo and saves keep the same
source identities and can reuse these counts. A growing edit spool invalidates its formerly
partial final block without invalidating historical immutable piece ranges.

The View and index use LF and CRLF logical lines; a lone CR remains ordinary text. Counting
LF code units makes a CRLF spanning blocks/pieces count once, with no CRLF merge correction.
UTF-16 counts code units, not individual bytes, so U+0A00 cannot be mistaken for LF. BOMs do
not add a line. The empty document and a trailing LF's final empty line both have normal numbers.

There are no per-line source offsets. Metadata grows with indexed 64 KiB blocks and visited
piece nodes. Contiguous blocks share sparse-tree paths; isolated distant pages need more paths
(up to the fixed 47-level address space). An LRU stores at most 128 boundary-range counts,
not byte buffers. The View's start-offset array belongs only to its bounded Editable. There
is no heap-sized decoded copy or giant full-file Android Layout.

Known source-range boundaries may need up to one block each of positional reads; these use
already known/cached original blocks. Added/spooled data is indexed with a 256 KiB read budget
per lookup turn. Complete immutable piece-subtree counts are reused. Initial local indexing
still requires a full sequential read; a remote full scan has actual bandwidth and protocol
latency costs. No exact byte-per-block heap or phone frame-time claim is made here.

Page-fill notifications are coalesced and only one lookup per viewport generation stays in
flight. This prevents a whole-file Save/cache fill from creating one queued lookup per page.

## Read-volume comparison

A deterministic 16 MiB, newline-dense fixture first builds its source index. Then two LFs are
inserted near BOF and the current EOF line number is queried. The baseline actually streams
the same edited snapshot and counts LFs independently. Both methods return the same line.
Counters measure original `ByteReader` bytes requested, including the previous-character
check, not physical disk traffic or all scratch-spool IO.

| Method | Original source bytes read |
| --- | ---: |
| First indexed EOF lookup after head edit | 65,537 |
| Repeated indexed EOF lookup | 1 |
| Independent full-snapshot rescan | 16,777,216 |

The initial source scan is additional one-time IO and is excluded from the post-edit table.
This is an IO-volume regression, not a device speed benchmark. An 8 GiB generated source
also verifies that an isolated cached tail cannot infer an unknown prefix or initiate a read.

## Verification

Final suite totals, per-suite results and APK metadata are recorded in
[line-numbers-checks.json](line-numbers-checks.json).
The final run discovers 276 tests: **273 executed, zero failures/errors**, with three
optional benchmark skips. Core: 135 executed; app: 138 executed. Full/libre release builds,
R8, vital lint and APK verification passed with the configured release signature, version
1.18.1 / 322 and arm64-v8a/x86_64. The API 34 host preview was visually inspected.

- Core tests compare 70 seeded edits per UTF-8/UTF-16LE/UTF-16BE document, with eight random
  queries after each edit, against independent flat strings. They include BOMs, surrogate
  boundaries, LF/CRLF edits, Undo/Redo, saved roots, block/piece splits, dense batch replacement,
  growing append sources, empty files and false LF-looking UTF-16 bytes.
- Session API 24/34 tests cover automatic local scanning, edits/save/Undo/Redo, remote cache
  observation, no unsolicited prefix scan, explicit scanning, cancellation/resume and unchanged
  downloaded-byte totals after querying/editing indexed documents.
- Native-Skia API 28/34 tests cover wrapped/unwrapped rows, horizontal scrolling, leading partial
  lines, unknown placeholders, stale result refusal, newlines typed with the IME and late gutter
  growth at EOF. A remote Activity test checks cancelling/confirming the full-scan dialog, accurate
  late numbers, exact downloaded byte totals and retention of EOF and the global caret.
- Existing editor scrollbar/IME, rolling, batch, highlighting, charset and Save-as tests run as
  regressions. Host layout previews are generated by `TWIG_EDITOR_SCREENSHOT_DIR`.

Device checks 18/19 are in the [editor guide](../../large-file-editor.md#device-checks-user-operated).
These are host tests and an instrumented filesystem adapter, not a new real-server or phone
benchmark; actual network latency, keyboard behavior and rendering need user-operated checks.
