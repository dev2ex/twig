# Manual text selection in the large editor

Branch: `feat/large-file-editor`, following `c05200bf`. Version remains 1.18.1 / 322.
No device installation or publication is included.

## Before and after

The previous long-press handler selected one code point and stored selection movement in
`GestureDetector.onScroll`. Once the detector entered its long-press state, that callback
was suppressed. There were no persistent selection handles after lifting, so the user could
not adjust an arbitrary range through normal phone interaction.

The editor now selects a word, or a character boundary for punctuation, on long press.
Raw pointer movement extends the range while held; lifting leaves visible start/end handles.
Either handle can be dragged, including across the fixed endpoint. Selection changes notify
the IME without revealing the caret and undoing the drag. Handles follow the selected bidi
run's caret affinity instead of always using the paragraph's primary caret location.
Native hit testing can still choose the opposite endpoint at that bidi boundary. Dragging
therefore compares a bounded set of neighboring visual/logical candidates and retains the
moving endpoint on equal-position ties. This avoids scanning every character of a long line.

Dragging near an edge scrolls the loaded layout while the pointer stays held. Release,
cancellation, byte-window replacement and view detach stop its animation callbacks. A
selected range blocks rolling into another byte window, and the right fast scrollbar yields
to handles while selected. Tapping to collapse the range restores the bar. Copy remains
available on read-only views; Cut/Paste remain guarded by edit permission. Cut is flushed
as one encoded document edit. The floating action menu is positioned near the selection.

This is still **selection within the loaded window**, not general cross-window selection or
the proposed complete-decoding small-file mode. The menu says **Select current window** when
the full document is not loaded, and uses **Select all** only for a complete loaded document.
No full-file scan or decoding was added to selection gestures.

## Verification

[manual-selection-checks.json](manual-selection-checks.json) records final suite counts,
native test names, APK metadata/hashes and generated screenshot hashes. The final run
executes **337 tests with zero failures/errors**, plus three optional benchmark skips.
Full/libre builds use the configured signature, R8 and vital lint, with APK verification.

New native-Skia Robolectric API 28/34 tests exercise real down/long-press/move/up events,
word selection, persistent visible handles, copied ranges, both handles crossing the fixed
endpoint, edge scrolling, cancellation, window retention, bidi handle positions and stationary/
interior RTL dragging, read-only
copy and one encoded Cut. A hosting-Activity test checks scrollbar handoff and restoration.
Existing API 24/28/34 IME, rolling/scrollbar, encoding-recovery, clipboard, session, batch,
highlighting and Save-as regressions also run.

Native render checks sample the visible handle color. Generated screenshots were visually
inspected; they can be reproduced by setting `TWIG_EDITOR_SELECTION_SCREENSHOT_DIR` during
the app tests. They render the editor View, not the separate system floating toolbar.
These checks do not replace real-phone selection hit-target, floating-menu, accessibility
or IME validation. User-operated device check 24 in the
[editor guide](../../large-file-editor.md#device-checks-user-operated) covers that work.
