# Whitespace word selection and double tap

Historical report for `7b1d9805`. The later
[code-editor word-boundary report](word-separators.md) supersedes the whitespace-only rule.

Following `a5c50a97`, the large editor's custom View now uses the same whitespace-based
selection routine for long press and double tap. Spaces, tabs, CR/LF and Unicode space
characters delimit runs; punctuation, underscores, paths, email addresses, Chinese and emoji
are not split within a non-whitespace run. Touching whitespace selects its contiguous blank
run. This replaces locale-dependent word segmentation and remains bounded by the loaded window.

Double tap uses the actual second DOWN position. Token lookup accounts for the glyph under
the finger rather than merely the nearest caret: a word's rightmost glyph must not select
its following blank, and the right half of a space must not select the next word. Its second press can be held and dragged,
and a later long-press callback does not reset that active range. Lifting preserves the
selection handles and action menu. Existing single taps still place a caret outside the
handle touch targets. Token scanning reads only the current Editable; it does not fetch
another window or change file bytes.

The first implementation missed real pointer MOVE events after selection. With
`value=ORIGINAL/value-ORIGINAL`, a long press at character 3 followed by a MOVE at the
same coordinates shortened the 29-character selection to `val`. The regression test
fails before this fix on both API 28 and 34 (expected byte range 0..29, actual 0..3).
Selection now ignores initial movement within Android's touch slop and preserves the
original token during the held gesture. Moving beyond either edge extends from the
opposite edge; returning inside restores the initial token. Separate handle gestures can
still shorten it. No timer or extra document read is needed.

Native-Skia Robolectric API 28/34 tests cover both gestures, readonly copying, Chinese,
paths/identifiers, punctuation, emoji, spaces/tabs/LF/CRLF/NBSP/full-width spaces on either
side, glyph/space right-half hit accuracy (including combining marks and surrogate pairs),
second-tap positioning, held second-tap dragging past the long-press timeout, handle
adjustment and subsequent single taps. Regressions replay stationary/jittering MOVE events
over `value` and both `ORIGINAL` occurrences, drag inside/outside both token edges, shorten
with a handle, and select a token spanning visual wraps after multibyte Chinese text.
Existing selection, bidi, IME/scrollbar, session,
encoding recovery, replacement, highlighting and Save-as tests run as regressions.

The final run executes **349 tests with zero failures/errors**, plus three optional benchmark
skips. Full/libre release builds and APK metadata/signature verification pass at unchanged
version 1.18.1 / 322. Counts, affected native case names and APK hashes are in
[whitespace-selection-checks.json](whitespace-selection-checks.json). No device installation
or publication is included; user-operated device check 24 in the
[editor guide](../../large-file-editor.md#device-checks-user-operated) covers phone behavior.
