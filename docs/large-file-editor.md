# Native large-file editor experiment

Branch: `feat/large-file-editor`. Open a native local file in the text viewer, then choose
**Large-file editor (experimental)**. The regular viewer remains the default. No version
number has been spent on this experiment.

The file pane's **Open as** menu also opens the editor directly. Use this for huge single
lines so the regular viewer never has to lay out its initial megabyte first.

## Implemented scope

- A custom `View` owns a bounded `Editable` and `StaticLayout`, not an `EditText` or a
  whole-file Android layout. The underlying byte document is never truncated for display.
- UTF-8 and explicit-endian UTF-16, with original BOM and unchanged bytes retained.
  Other encodings remain in the regular viewer. Encoding detection samples the beginning;
  each displayed window is strictly decoded. This is not validation of the whole file.
- Windows normally decode at most 16 KiB of source bytes. A window may grow to 64 Ki UTF-16
  units during editing. Oversized input/paste is rejected as a whole, without deleting the
  selection. Move to another window to reload a bounded portion of the document.
- Window navigation, byte-proportional seeking, local vertical/horizontal scrolling,
  wrapping, caret, drag selection after long press, clipboard operations and native IME
  composition. Select All selects the current window, not the entire file.
- Undo/redo, including across saves, survives Activity recreation through a ViewModel.
  It does not survive process death. Hardware arrow keys and deletion are supported;
  keyboard shortcut completeness and accessibility remain work to do.
- Small saves overwrite changed byte ranges, append, truncate, or rewrite changed tails.
  The planner chooses temporary replacement when selective saving would move more bytes.
  Larger operations otherwise offer both options. A dedicated menu command offers replacement
  regardless of size. Cancel allows manual backup.

This is an editing/save prototype, not yet a replacement for the complete text viewer.
Continuous scrolling across windows, syntax highlighting, global line numbers/search,
cross-window selections and remote/SAF mutation adapters are not implemented. Neither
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

`TextWindow` maps valid UTF-16 boundaries to encoded byte offsets. Surrogate interiors
cannot be used as edits. Seeking into a multi-byte character advances to a valid boundary;
the untouched bytes before it remain in the document. Window end trimming is permitted
only at a non-EOF boundary, never to hide malformed trailing bytes. Decoding is injected
from Android's existing `TextCodec.strict`.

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

The session compares estimated write volume: `2 * S + H` for selective saving versus `N`
for full replacement. `S` is the planned changed output, `H` is original data not yet retained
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
EditText control and the head-insertion case where selective saving is slower.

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

## Device checks (user-operated)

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

Record device model, Android version, fixture size, storage location and observations. Native
UI interactions are left to the user as required by this machine's working guide.
