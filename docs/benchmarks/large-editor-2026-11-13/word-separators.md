# Code-editor word selection

Baseline: `7b1d9805`. Long press and double tap now treat operators and punctuation as
word boundaries, replacing the previous whitespace-only rule. The ASCII separator set
follows VS Code's [usual word separators](https://github.com/microsoft/vscode/blob/main/src/vs/editor/common/core/wordHelper.ts).
There is no additional Unicode punctuation or symbol classification. Underscore
remains part of identifiers. Touching an operator selects its contiguous operator/punctuation
run; touching whitespace selects its whitespace run. Chinese, combining marks and emoji
remain intact within non-separator runs. This is a fixed default, without language-specific
word patterns or a configurable separator setting.

For `value=ORIGINAL/value-ORIGINAL`, the four word ranges are `value`, `ORIGINAL`,
`value`, `ORIGINAL`. Pressing either occurrence of `ORIGINAL` copies exactly that word.
The initial token remains protected from stationary/jittering MOVE events. Dragging
outside it extends selection, and separate handle gestures can shorten the selection.
Only the currently loaded window is inspected; no new document IO, index or dependency
is introduced.

Native-Skia Robolectric tests on API 28/34 cover both gestures on either side of each
ASCII separator and the separators themselves, plus `+=` selection. Regression checks
ensure Chinese punctuation and non-ASCII symbols introduce no extra boundaries.
Existing coverage retains underscore identifiers, Chinese,
emoji and combining marks, Unicode whitespace, glyph-right-half hit testing, second-tap
positioning, held-second-tap dragging, stationary/jittering MOVE over the reported example,
bidirectional token expansion, handle shortening and wrapped identifiers after multibyte text.

The final regression run executes 351 tests, with zero failures/errors and three optional
benchmark skips. Full/libre builds and APK metadata/signature verification pass at unchanged
version 1.18.1 / 322. Machine-readable counts and APK hashes are in
[word-separators-checks.json](word-separators-checks.json). Device interactions remain
user-operated; see check 24 in the [editor guide](../../large-file-editor.md#device-checks-user-operated).
