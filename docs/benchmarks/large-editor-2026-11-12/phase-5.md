# Phase 5: editor layout, draggable scrollbar and find/replace

Branch: `feat/large-file-editor`, following `7c2cfcd2`. No version bump, installation or publication.

## User-visible changes

- The editor uses a filename toolbar with Save/Search and Undo/Redo, an expandable two-row search
  panel, a full-height editing surface and a compact encoding/size/position footer. Dirty state
  appears beside the filename. The bottom SeekBar and Previous/Next window buttons are removed.
- The right thumb reuses Hex View's `FastScrollBar`, with the same 24 dp interaction strip,
  fixed-size draggable thumb, fade behavior and hit testing. The editor reserves text padding
  and the strip stays on the physical right under RTL. Small documents disable it.
- Find/replace supports literal and per-line regex across the document, next/previous, wraparound
  and single replacement followed by next. Cross-line regex search uses the window/selection
  captured when opening search or selecting the mode; it is explicitly labeled as such.
- Query/mode/panel state survives rotation. Closing search or changing its query cancels the work;
  regex retains its killable process and limits. Changing replacement text recalculates captures
  before applying the current match. A stale match cannot replace newer edits. Save remains separate.

## Navigation and matching

Scrollbar drag updates keep only the latest pending fraction, with one IO read in flight. A
sequence of intermediate moves must not queue every window or lose the final release. Older
rolling completions are invalidated when a drag starts. Navigation changes the viewport, retaining
the original editing caret; input restores its off-screen window. Exact EOF/BOF endpoints are
handled explicitly. For a completely loaded document, scrolling maps to viewport pixels and the
thumb reports the local pixel fraction. Unloaded content uses byte proportion: this is **not** a
complete visual-line index for proportional fonts, wrapping or giant logical lines.

`BatchReplace.scan` now exposes early-stop matching without building document edits. Forward
search stops at the first accepted hit. Literal previous-search uses reversed streaming KMP;
regex previous-search works backwards through bounded blocks with complete line context. It
preserves anchors/lookbehind and excludes artificial final empty lines at internal block edges.
Zero-length navigation steps whole Unicode code points. BOMs and UTF-16 byte alignment remain
part of range validation. No match/search/cancel creates an undo entry.

Single replacement retains a full document-byte range and revision, independent of clipped visible
selection. It refreshes capture expansion before mutation, commits one undoable edit and searches
onward. For a match larger than a viewport, only its visible portion can be selected/highlighted;
the explicit Replace button replaces the complete matched byte range. Global cross-window drag
selection remains outside this phase.

## Read-volume comparison

`TextSearchTest.previous literal reads bounded tail compared with a forward prefix rescan`
compares the same previous-match lookup at EOF on a generated 64 MiB source, with `needle` once per
64 KiB. Both methods must find the same final byte range. Counters measure bytes requested from
the `ByteReader`, including boundary validation, not physical disk traffic or protocol packets.
Raw values appear in [phase-5-checks.json](phase-5-checks.json).

| Method | Source bytes read | Same final match |
| --- | ---: | --- |
| Reversed KMP | 81,924 | Yes |
| Forward prefix rescan | 67,125,252 | Yes |

The directional lookup reads one tail chunk plus bounded validation. The forward-rescan baseline
reads the complete prefix to retain its final match. The suite also exercises an 8 GiB generated
source near EOF without allocating/reading the complete document. These are deterministic IO-volume
checks, not phone timing benchmarks; no updated device speed claim is made from the phase-4 timings.

## Verification

The functional suites discover 249 tests: **246 executed, zero failures/errors**, plus three
optional benchmark skips. Core: 130 discovered / 128 executed. App: 119 discovered / 118 executed.

The core suite includes independent flat literal references, 100 seeded regex directional cases,
CRLF, Unicode, captures, zero-length advancement, chunk boundaries, regex anchors/lookbehind,
bounded cross-line scopes, early exit, cancellation and the read-volume comparison. Existing
batch replacement tests run after the scanner refactor.

Robolectric API 24/34 tests cover find directions/wrap, query rotation, replacement-field changes,
single replace followed by Undo and Save, and stale-match refusal. API 28/34 native-Skia tests cover
actual thumb hit/drag callbacks, conflation of rapid seeks, exact endpoints, RTL placement, preserving
an off-screen caret and subsequent IME input, seeking while a document-size update is queued,
exact local pixel fractions and tiny-file disabling.
Existing viewport, highlighting, rolling/IME, batch, charset and Save-as suites run as regressions.

The optional `TWIG_EDITOR_SCREENSHOT_DIR` environment variable captures the host-rendered layout
from the scrollbar integration test. These previews verify host layout only, not a real phone's
input method, frame time or native regex engine. Full/libre release builds and APK verification
cover resource/shrinker/signing integration. Final counts and artifact hashes are in the checks JSON.
The native regex/real Binder process-death checks listed in phase 4 remain device work.

Reproduce functional checks:

```sh
./gradlew :core-fs:test --offline
./gradlew :app:testFullReleaseUnitTest --offline \
  --tests 'com.twig.app.ui.largeeditor.*' --tests '*TextViewerSaveAsTest' \
  --tests '*TextFileCharsetTest' --tests '*TextCharsetPickerTest' --tests '*CodeHighlighter*'
```

Manual steps are appended to the [editor guide](../../large-file-editor.md#device-checks-user-operated).
