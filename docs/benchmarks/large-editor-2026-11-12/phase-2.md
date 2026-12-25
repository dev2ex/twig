# Phase 2: rolling viewport, background highlighting and remote saves

Date: 2026-11-12. Branch: `feat/large-file-editor`, following save-cost policy commit
`eecfb647`. This is a functional validation record, not a new phone performance benchmark.
The [original comparison](README.md) and its 234 raw samples remain unchanged.

## Recorded checks

| Suite | Executed | Failed/errors | Opt-in benchmark skips |
| --- | ---: | ---: | ---: |
| `:core-fs:test` | 87 | 0 | 1 |
| Selected app suites below | 82 | 0 | 1 |
| FTP/SFTP/WebDAV adapter suites below | 29 | 0 | 0 |
| Total functional executions | 198 | 0 | 2 |

The two original benchmark tests were intentionally skipped; no new timing samples are
claimed for this phase. Release version remains 1.18.1 (322), with no test version bump.

Full/libre release assembly and vital lint passed with the serialized build command below.
`tools/verify-apk.py` verified version 1.18.1 (322), configured release signing, native
alignment, arm64-v8a/x86_64 contents and distribution checks for both APKs. Reported sizes:
full 11.01 MiB, libre 10.95 MiB. Artifact SHA-256:

- `app-full-release.apk`: `7040201831982ddfad53943c520ee6b2d1fb152a51018c881e0e0ca4fa68a219`
- `app-libre-release.apk`: `8cd8a09e2916384116030d90eb117c63163f820ceac3acf9ea5018f0ceb9399a`

## What changed

- The same bounded custom View now requests overlapping byte windows during vertical
  scrolling and flings; unwrapped long lines can roll horizontally. Completion uses the
  current visible byte/pixel anchor and a text-generation check. Active IME composition
  or selection defers rolling. An offscreen caret retains its global byte offset; input
  reloads that caret window and replays queued composition/commit operations. Rotation
  retains the visible byte anchor and the independent caret.
- A background lexer caches at most 512 sparse lexical states. Each serialized worker
  turn scans approximately 256 KiB plus a bounded decode window before yielding. Initial
  distant seeks may show plain text while preceding state is scanned. Only color spans
  are applied to the current Editable; no Android layout is built for the whole file.
- Remote originals are cached in 64 KiB disk-backed pages. Missing original pages are
  retained before replacement/export so undo cannot accidentally read a newly replaced
  path. Saving uploads the complete result, checks its size and source metadata, renames
  the original to a unique backup, then renames the completed upload into place.
  A failed or unacknowledged rename blocks retry and identifies recovery files. There is
  no delete-first/direct-write fallback. Save as streams snapshots for recovery.

## Evidence and bounds

| Area | Verification |
| --- | --- |
| Chunked lexer | Every UTF-16 split position in Kotlin, JavaScript, SQL, XML and Markdown fixtures matches the unsplit lexical result, including delimiter and escape splits. |
| Distant lexical state | Approximately 1 MiB Unicode/multiline-comment source needs multiple worker turns; first turn reads less than 400 KB. Repeating the same window needs no preceding-source reads. Removing the opening marker invalidates later state. |
| Huge cached original | A generated 8 GiB + 23 byte source reads only 64 KiB for a distant page, plus 23 bytes for the final partial page; repeat page reads need no source reads. |
| Fragmented cache/freeze | 100 seeded scattered reads on an 8 MiB source, cancelled freeze, retry and full comparison; source bytes fetched exactly once in total. Cached bytes survive mutation/closure of the source. |
| Rolling layout | Native Skia layout on API 28/34: Unicode windows scroll forward/backward, remain bounded, preserve nearby byte anchors and retain offscreen caret input. Unwrapped 80,000-character line rolls both ways horizontally. |
| Input races | Stale window completion cannot overwrite a pending edit; highlighting preserves composing spans. Chinese composition/commit queues while an offscreen caret window loads. |
| Activity flow | API 34 native layout: background styles appear, async scrolling advances, Activity recreation retains visible anchor/caret, Chinese IME commit returns to that caret, and Save writes the exact complete result. |
| Remote session routing | API 24/34: even a small patch routes to replacement, marks the snapshot saved and retains undo across another save. |
| Remote failures | Upload close, backup rename, commit rename, lost successful commit acknowledgement, backup cleanup failure, source conflict and cancellation. Original/new snapshots remain exact; uncertain outcomes retain recovery data and refuse retry. |
| Protocol adapters | Embedded Apache FTP and MINA SFTP servers: positioned reads, approximately 300 KB Unicode source, replacement and undo/save, with exact disk-byte comparison and no leftover successful-save siblings. |
| HTTP WebDAV | Stateful MockWebServer plus the production adapter: Range GET, PUT, MOVE with `Overwrite: F`, DELETE, undo/save and a 503 commit failure with original-name restoration. |

Two regressions were found while developing these tests. A stale completion checked its
text generation before flushing pending input; it now checks after flushing. An FTP server
omitted dot-prefixed temporary siblings from its default listing; unique temporary and
backup names are now visible, allowing upload verification and manual recovery.

## Reproduce

```sh
./gradlew :core-fs:test --offline
./gradlew :fs-network:test --offline \
  --tests '*FtpFileSystemTest' --tests '*SftpFileSystemTest' \
  --tests '*RemoteWebDavEditorTest'
./gradlew :app:testFullReleaseUnitTest --offline \
  --tests 'com.twig.app.ui.largeeditor.*' \
  --tests '*TextViewerSaveAsTest' --tests '*TextFileCharsetTest' \
  --tests '*TextCharsetPickerTest' --tests '*CodeHighlighter*'
./gradlew :app:assembleFullRelease :app:assembleLibreRelease --offline \
  --no-parallel --max-workers=1 --no-daemon \
  '-Dorg.gradle.jvmargs=-Xmx4096m -Dfile.encoding=UTF-8'
python3 tools/verify-apk.py --version-code 322 --version-name 1.18.1 \
  app/build/outputs/apk/full/release/app-full-release.apk \
  app/build/outputs/apk/libre/release/app-libre-release.apk
```

The final build uses a one-off 4 GiB JVM heap and one worker. An earlier concurrent
full/libre lint run exhausted the repository-default 2 GiB JVM heap; lint was retained,
and repository build settings were not changed.

## Practical limits

These are host tests. They establish correctness and source-IO bounds, not real-device
input/scrolling p95, network throughput, retained/peak heap or Android GPU frame time.
Phone UI remains user-operated. SMB/S3 server interoperability, mobile disconnections,
file attributes, unusual provider rename semantics and low-space behavior need further
validation before removing the experimental label.

The two remote renames are not atomic. A crash/disconnect can leave the original name
absent; the backup and completed upload are the recovery copies. Metadata checks are best
effort, without conditional protocol version tokens. Remote saving always uploads the
complete result and may download the rest of the original first. It has no positional
write/append/truncate optimization yet.

Rolling layout is not a global line index. A window beginning inside an extremely long
logical line can change wrap phase; anchoring keeps nearby content visible but cannot
promise pixel-identical reflow for arbitrary fonts/bidi text. Cross-window selection,
global search/line numbers, SAF editing and process-death recovery remain outstanding.
