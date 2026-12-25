# Phase 4: transactional batch replacement and regex

Branch: `feat/large-file-editor`, following `ed677af0`. No version bump, install or publication.

## Behavior

The editor's search panel offers streaming literal replacement, regex per
logical line, and cross-line regex on a bounded range. Find, single replacement and **Replace
all** share the find-in-selection icon toggle: checked uses the captured selection and
unchecked searches the entire file. The adjacent Aa toggle controls case sensitivity in
all modes and defaults on; literal ignore-case remains streaming. Opening search with a selection captures that range.
Cross-line regex retains the chosen scope; oversized ranges disable it in the mode menu,
using the editing document's 256 KiB limit. Regex supports
inline flags, numbered capture replacement, escapes and zero-length matches. Named replacement
references require Android 8+ (`Matcher.group(String)` is API 26); Android 7 reports a clear
error and can use numbered references instead. Line mode
excludes CR/LF and preserves original CRLF/BOM bytes. Cross-line mode treats the range as the
entire regex input, including its anchor/lookaround boundaries.

A frozen document revision produces a private prepared snapshot, up to 20 bounded previews
and a match count. Confirmation publishes one undo entry; no match is no transaction. Cancel,
malformed regex, bad capture references, worker failure and stale revision publish nothing.
Preview and confirmation do not save the file. Existing selective/replacement policy still
controls Save, including the native/remote cost rules.

Literal KMP searches encoded bytes across source pieces and 64 KiB chunks, with UTF-16 alignment
checks. Encoded replacement bytes are shared while output is sparse. At 4096 pending pieces with sufficient edit density, or a hard 65,536-piece cap,
checked every 1024 matches, output switches once to buffered disk materialization of the
changed interval. Untouched outer prefix/suffix references survive. A generated 8 GiB fixture
with 10,000 tail matches materializes only 20,000 bytes and retains a 20,000-byte selective save
plan; it does not read/copy the huge prefix. Dense output caches small original ranges to avoid
one disk read per tiny unchanged island.

Each preview has private scratch files; cancel/failure deletes them. Applied sources seal their
write handles and open bounded reads on demand, avoiding a descriptor retained for every old
batch. Scratch files no longer referenced by current/saved/history/exported snapshots are
reclaimed on subsequent batch operations. Save-as exports pin their sources until session exit.

## Regex containment and limits

Android's real regex implementation runs in a non-exported `:large_regex` service process;
the worker skips normal Twig initialization. Up to 512 lines / 256 KiB are batched through
bounded file IPC, with no per-match Binder payload. The compiled pattern is cached per worker
thread. Another editor cannot take ownership until the first operation releases the worker.

- Each encoded line/cross-line range: at most 256 KiB. Oversized units fail, never silently split.
- Find/replacement query: at most 16 Ki UTF-16 units each.
- Expanded replacement: at most 1 Mi UTF-16 units; batch result file at most 32 MiB.
- Startup: five-second deadline. Matching: two seconds per batch; Cancel also kills the worker.
- Nonempty matches cannot split surrogate pairs. Empty matches inside a pair are skipped.
- The main process validates response ordering, ranges and Unicode boundaries before building
  the prepared result. Failures never publish partial replacements.

This is separate-process containment, not a guarantee that every valid expression finishes.
Literal mode has no regex line/range cap. Cancellation checks occur during scanning, matching
response consumption and scratch copying; a blocking backend read can delay observing Cancel.

## Host comparison

Reproduce from the worktree:

```sh
TWIG_BATCH_BENCHMARK_DIR="$PWD/docs/benchmarks/large-editor-2026-11-12" \
  ./gradlew :core-fs:test --tests '*BatchReplaceBenchmarkTest' \
  --offline --no-parallel --max-workers=1 --rerun-tasks
```

[Raw samples](batch-samples.csv): 36 recorded rows, one discarded warmup and three measured
samples per case/method, alternating method order. Fixtures are real nonsparse files on the
checkout filesystem. Every paired result passes complete SHA-256 comparison. Measurements
exclude digest verification, preview UI, confirmation, saving, fsync and regex process startup.
The bounded method includes byte-snapshot/scratch construction; whole-string includes input
decoding and `String.replace`, returning a String before output encoding. This favors the
whole-string baseline when comparing output preparation time. These are warm-cache host JVM
measurements, **not Android timings or peak-memory measurements**.

Median values:

| Fixture | Bounded time | Whole-string time | Bounded cumulative allocation | Whole-string cumulative allocation |
| --- | ---: | ---: | ---: | ---: |
| Sparse, 1 MiB | 3.03 ms | 2.14 ms | 0.41 MiB | 5.02 MiB |
| Sparse, 16 MiB | 17.11 ms | 22.87 ms | 0.67 MiB | 80.13 MiB |
| Sparse, 64 MiB | 66.49 ms | 77.30 ms | 1.66 MiB | 320.49 MiB |
| Dense, 1 MiB | 19.61 ms | 7.26 ms | 4.51 MiB | 7.52 MiB |
| Dense, 16 MiB | 162.30 ms | 107.78 ms | 4.52 MiB | 120.13 MiB |
| Sparse-many, 64 MiB | 68.75 ms | 65.36 ms | 5.94 MiB | 320.49 MiB |

Standard sparse fixtures contain one equal-length match per 64 KiB. The sparse-many case
contains one per 16 KiB (4096 matches on 64 MiB), retaining 8192 pieces without materialization. They materialize no original bytes;
the 64 MiB result contains 2048 pieces. Dense fixtures replace every `a` in alternating `ab`
with `XY`: 8,388,608 matches on 16 MiB input, producing 24 MiB output and two final pieces.
The dense changed interval writes 25,165,823 scratch bytes; the untouched final byte remains
a source reference. Baseline rows use zero in match/materialization/piece counters because
those counters are not instrumented for whole-string replacement.

The density heuristic compares the changed byte volume with one eighth of the pending
output size, preventing wide sparse spans from being materialized at the lower threshold.
The hard cap still bounds new metadata when matches remain sparse. This bounds metadata
per prepared batch, not the combined heap of every retained undo root.

The tradeoff is visible: bounded preparation uses less allocation, while dense disk output
is slower than whole-string replacement. These samples measure literal mode only; the regex
service adds process startup, file IPC and engine costs that are not represented in this table.

## Validation

The final suites discover 229 tests: **226 executed, zero failures/errors**, plus three
optional benchmark skips (two core, one app). Core: 120 discovered / 118 executed. App:
109 discovered / 108 executed. The separate opt-in benchmark produces 36 measured samples.

Final counts, artifact sizes and hashes are recorded in [phase-4-checks.json](phase-4-checks.json).
Core coverage includes 100 seeded differential literal cases, overlap behavior, piece/chunk
boundaries, UTF-16 alignment, supplementary characters, BOM, CRLF across input buffers, empty
matches, named/optional groups, dense metadata bounds, generated multi-GiB offsets/tail editing,
mid-scan cancellation, runner failure, invalid expressions/references, stale commits and one-step
undo/redo. Robolectric API 24/34 tests cover JVM regex behavior and the worker file protocol,
512-line batching, output limits, IPC, deadline/cancel handling, single-worker ownership, preview
confirmation/cancellation, selection scope, saving followed by undo, scratch reclamation and
exported-source retention. Existing view/session/highlighting/charset/Save-as regression suites
also run.

The timer/death tests use a blocked Binder double and Robolectric's process-kill recorder. They
verify client behavior and the intended PID; they do **not** execute a real Android OS process
kill. Full/libre release builds exercise manifest, shrinker and resource integration. No live remote
protocol rerun was required for this change; the previous phase remains the protocol evidence. Physical
phone native-regex semantics, process startup/termination, native Binder death delivery, responsiveness under a real
pathological expression, UI/IME/rotation and device memory remain user-operated checks, listed
in [the editor guide](../../large-file-editor.md#device-checks-user-operated).
