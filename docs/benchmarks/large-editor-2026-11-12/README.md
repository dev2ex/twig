# Large-file editor: host comparison report

This report contains measured host results, not Android-device frame times. The existing correctness report is [Native large-file editor experiment](../../large-file-editor.md).

## Main findings

- Small patches and tail changes avoid rewriting the full file. The byte counts below are more portable than the timings.
- Head insertion is a counterexample: the current selective saver stages almost the entire new file and retains almost the entire old file, making it slower than full streaming replacement.
- Large truncation writes no target data but still reads and stores the deleted tail for undo.
- The equal-window EditText control separates the benefit of bounded loading from the choice of a custom View. Most whole-document comparisons change both at once.

## Environment and method

- Production source baseline: `efcf176b0bb309d6f33830c508a31c33be7e8fb6`; benchmark harness is committed alongside this report.
- Recorded: 2026-11-12T06:53:38.662047+00:00.
- CPU: AMD Ryzen 7 8845HS w/ Radeon 780M Graphics; x86_64; Linux 6.18.54-1-lts.
- Runtime: openjdk version "17.0.20.1" 2026-08-18. Filesystem: ext4.
- Storage: checkout filesystem on local NVMe; not /tmp (tmpfs).
- Cache conditions: warm; freshly generated inputs synced before timed saves; no page-cache eviction.
- Sampling: one discarded warmup and three measured samples per case and method; tables show medians. These small samples do not establish p95/p99 latency.
- Save order alternates; view order rotates across methods. Fixture generation, GC requests, compilation and SHA-256 verification are outside timed intervals. No exclusive CPU reservation or cold-cache test.

## Save comparison

Both paths use the same piece document and edits. `full-stream` streams the complete result to a sibling, syncs it and renames it over the original. It is an algorithmic baseline, not the old app editing a 256 MiB file: the old text viewer caps input at 1 MiB and forbids editing truncated files. `selective` calls the production `InPlaceSave`, including staging, old-byte preservation and target sync. Their interruption guarantees differ.

Counts are logical API bytes, not physical SSD traffic. JVM allocation is cumulative allocation on the benchmark thread, not retained heap, peak RSS or Android native memory.

### Median save time

| File | Change | Full stream (ms) | Selective (ms) | Full / selective |
| --- | --- | ---: | ---: | ---: |
| 1 MiB | patch-16 | 2.706 | 2.338 | 1.16x |
| 1 MiB | append-64 | 2.194 | 1.905 | 1.15x |
| 1 MiB | truncate-4KiB | 2.182 | 1.967 | 1.11x |
| 1 MiB | tail-insert-64 | 2.277 | 1.866 | 1.22x |
| 1 MiB | patch-and-tail-insert | 2.009 | 1.798 | 1.12x |
| 1 MiB | head-insert-64 | 2.190 | 2.819 | 0.78x |
| 1 MiB | truncate-half | 1.976 | 2.183 | 0.91x |
| 64 MiB | patch-16 | 36.456 | 1.826 | 19.97x |
| 64 MiB | append-64 | 35.952 | 1.944 | 18.49x |
| 64 MiB | truncate-4KiB | 35.926 | 1.993 | 18.03x |
| 64 MiB | tail-insert-64 | 35.994 | 1.919 | 18.76x |
| 64 MiB | patch-and-tail-insert | 36.226 | 2.040 | 17.76x |
| 64 MiB | head-insert-64 | 35.646 | 73.605 | 0.48x |
| 64 MiB | truncate-half | 19.018 | 14.449 | 1.32x |
| 256 MiB | patch-16 | 140.600 | 2.253 | 62.39x |
| 256 MiB | append-64 | 135.631 | 2.200 | 61.65x |
| 256 MiB | truncate-4KiB | 136.376 | 2.330 | 58.52x |
| 256 MiB | tail-insert-64 | 136.285 | 2.193 | 62.15x |
| 256 MiB | patch-and-tail-insert | 139.448 | 2.414 | 57.78x |
| 256 MiB | head-insert-64 | 139.211 | 288.038 | 0.48x |
| 256 MiB | truncate-half | 73.140 | 48.657 | 1.50x |

A ratio below 1 means selective saving was slower.

### Exact work for a 256 MiB source

| Change | Full target writes (bytes) | Selective target reads (bytes) | Selective target writes (bytes) | Old bytes retained | New bytes staged |
| --- | ---: | ---: | ---: | ---: | ---: |
| patch-16 | 268,435,456 | 16 | 16 | 16 | 16 |
| append-64 | 268,435,520 | 0 | 64 | 0 | 64 |
| truncate-4KiB | 268,431,360 | 4,096 | 0 | 4,096 | 0 |
| tail-insert-64 | 268,435,520 | 8,192 | 4,160 | 4,096 | 4,160 |
| patch-and-tail-insert | 268,435,520 | 8,208 | 4,176 | 4,112 | 4,176 |
| head-insert-64 | 268,435,520 | 536,854,528 | 268,427,328 | 268,427,264 | 268,427,328 |
| truncate-half | 134,217,728 | 134,217,728 | 0 | 134,217,728 | 0 |

Old-byte preservation and staging are additional scratch writes; they must not be hidden by reporting target writes alone. The full replacement's original inode remains readable until the source descriptor closes; the complete new sibling also consumes disk space.

## First-window CPU/layout comparison

Environment: Robolectric 4.14.1, API 34, mdpi, native Skia, 360x640 software Canvas.

The input is UTF-8 containing Chinese and emoji in fixed-size records, tested as multiline or a single logical line, with wrapping on/off. All methods use the same font preference and viewport. No syntax highlighting is measured: the new editor does not implement it yet.

- `old-capped-EditText`: actual `readTextFile` with the 1 MiB cap, lowercased search copy, `CodeEditText` and nested scroll containers with the current layout settings.
- `native-window`: includes a 64 KiB encoding probe, bounded `TextWindow` decoding/mapping, `LargeTextView.show`, measurement, layout and first software draw.
- `windowed-EditText-control`: the exact same bounded decode/probe as the custom View, displayed in CodeEditText and scroll containers. This is a control, not an implemented app mode.

Toolbar, line-number gutter, WebView setup, full Activity startup, IO dispatcher/queue startup, input latency, flinging, hardware rendering and display presentation are excluded. Fresh standalone views are used. The original path processes more text; this is an architecture comparison, not proof that custom drawing alone accounts for the gain.

### 1 MiB file: median load + first layout/draw

| Content | Wrap | Old capped EditText (ms) | Equal-window EditText (ms) | Custom View (ms) |
| --- | --- | ---: | ---: | ---: |
| multiline | false | 202.163 | 12.282 | 3.777 |
| multiline | true | 203.958 | 11.965 | 3.338 |
| single-line | false | 150.768 | 8.216 | 2.806 |
| single-line | true | 146.726 | 8.896 | 3.158 |

### Multiline, wrapped: scaling and JVM allocation

| Source | Method | Source bytes read | Decoded UTF-16 units | Median load + layout/draw (ms) | JVM allocation (MiB) | Truncated |
| --- | --- | ---: | ---: | ---: | ---: | --- |
| 0.0625 MiB | old-capped-EditText | 65536 | 59392 | 24.846 | 8.513 | false |
| 0.0625 MiB | windowed-EditText-control | 81924 | 14848 | 14.658 | 3.622 | false |
| 0.0625 MiB | native-window | 81924 | 14848 | 4.813 | 1.523 | false |
| 1 MiB | old-capped-EditText | 1048576 | 950272 | 203.958 | 93.764 | false |
| 1 MiB | windowed-EditText-control | 81924 | 14848 | 11.965 | 3.569 | false |
| 1 MiB | native-window | 81924 | 14848 | 3.338 | 1.507 | false |
| 64 MiB | old-capped-EditText | 1048577 | 950272 | 199.183 | 93.763 | true |
| 64 MiB | windowed-EditText-control | 81924 | 14848 | 12.008 | 3.568 | false |
| 64 MiB | native-window | 81924 | 14848 | 3.546 | 1.507 | false |

**Allocation numbers include Robolectric/framework instrumentation and omit native Skia allocations. They must not be described as phone memory consumption or peak memory.** The old 64 MiB case only renders its first 1 MiB and is read-only in the actual app. The new path shows a bounded window of an untruncated document; it does not lay out all 64 MiB.

## Integrity and remaining evidence

- 126 measured save samples, all output sizes/content verified by SHA-256 against the edited snapshot; warmups verified too.
- 108 measured first-window samples; decoded-size bounds and old-path search-copy lengths asserted.
- Functional regression rerun: 73 core and 66 selected app tests passed, zero failures/errors. The two opt-in benchmark tests were skipped in that ordinary run and passed separately with measurements enabled. Random-edit, undo, failure-injection and IME tests remain the correctness evidence.
- Still needed: real-device first visible frame, input p50/p95, scrolling jank, peak Java/native heap and RSS, slow/removable storage and long editing sessions. Phone UI remains user-operated.
- These measurements predate automatic save routing and compare forced saver paths. The session now selects replacement when `2 * changed output bytes + newly preserved old bytes > result size`; see `docs/large-file-editor.md` for the cost model and its limits.

## Reproduce

Run from the isolated checkout:

```sh
export TWIG_EDITOR_BENCHMARK_DIR="$PWD/docs/benchmarks/large-editor-2026-11-12"
python3 tools/large-editor-report.py --capture-environment "$TWIG_EDITOR_BENCHMARK_DIR"
./gradlew :core-fs:test --tests '*LargeEditorBenchmarkTest' --offline --rerun-tasks
./gradlew :app:testFullReleaseUnitTest --tests '*LargeEditorViewBenchmarkTest' --offline --rerun-tasks
python3 tools/large-editor-report.py "$TWIG_EDITOR_BENCHMARK_DIR"
```

The benchmark tests are skipped unless this environment variable is present. Keep inputs and scratch files on the checkout filesystem; using a tmpfs changes the save experiment. A normal rerun without `--rerun-tasks` may be considered up-to-date by Gradle.

## Raw evidence

- [environment.json](environment.json) — SHA-256 `ee1416c646722d3b5ab8ff9768fb279450c750a6066ba91edee4163c38c49c97`.
- [save-samples.csv](save-samples.csv) — SHA-256 `9473f3862796f3c7c36ec402ff3194e0f6b0649c9c14007a2a036091fc20175f`.
- [view-samples.csv](view-samples.csv) — SHA-256 `086edad0153ebbd382d784781f134b67b7a03d4f11c17ef7d9c846b07643d566`.
