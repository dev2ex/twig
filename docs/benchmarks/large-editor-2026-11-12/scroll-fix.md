# Scrollbar regression after editing

Branch: `feat/large-file-editor`, following `f5a99ceb`. No version bump, installation or publication.

## Reproduction and cause

A deterministic native-Skia test edits a fully loaded document, scrolls to EOF, then sends
`finishComposingText` and an unchanged `setSelection` echo through its input connection.
Before the fix it fails on both API 28 and 34: drawing reveals the editing caret and undoes
explicit scrollbar navigation. The focused pre-fix run executes six tests with two failures.

For unloaded windows, completion also used `deferToCaret`, initiating a window reload even
though no new input was supplied. Replacing a window calls `restartInput`; callbacks from
the old input connection could act on the newly installed Editable. Saving did not remove
these input connections, so the symptom persisted after saving.

## Change

Composition completion no longer requests caret visibility or initiates an offscreen reload.
Unchanged selection echoes retain the viewport. Completion/selection callbacks identify the
Editable at connection creation and ignore callbacks for a replaced window. Real input still
queues and restores the retained caret, and completion is ordered after already queued
composition. These are constant-time checks with no additional document reads or file-sized
allocations; no new throughput or device frame-time benchmark was performed.

## Regression coverage

- Native-Skia API 28/34: edited fully loaded documents, wrapping on/off, callbacks after EOF
  navigation, detached global caret and subsequent actual Chinese input.
- Activity API 28/34: unsaved edit followed by rapid drag requests; Save followed by real
  thumb down/move/up events; old/new connection completion; viewport stays at EOF and later
  typing restores the original caret. The disk stays unchanged by navigation and typing.
- API 24/28/34: completion follows Chinese composition already queued for an offscreen caret;
  closing an old connection does not finish the new connection's composition.

The full regression run discovers 257 tests: **254 executed, zero failures/errors** and
three optional benchmark skips (core 128 executed; app 126 executed). Per-suite counts
and APK metadata are recorded in [scroll-fix-checks.json](scroll-fix-checks.json).
Full/libre release builds, R8, vital lint and APK verification passed. Both APKs retain
version 1.18.1 / 322 and the configured release signature, with arm64-v8a and x86_64.
See [manual check 17](../../large-file-editor.md#device-checks-user-operated) for phone testing.
These tests reproduce the callback path on the host; a real phone/keyboard recheck remains
user-operated.
