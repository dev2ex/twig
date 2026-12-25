# Large-editor encoding recovery and UTF-8-copy conversion

Branch: `feat/large-file-editor`, following `e2b03bc8`. Version stays 1.18.1 / 322.
No installation or publication is part of this change.

## Behavior comparison

| Situation | Before | After |
| --- | --- | --- |
| No encoding recognized | Generic unsupported-encoding error | Distinct unknown diagnosis, original-byte preview and encoding selection |
| Big5 / Shift-JIS / ISO-2022-JP decoded | Generic unsupported-encoding error | Bounded sequential read-only preview, with decoder state retained between pages |
| Wrong encoding selected or initial malformed bytes | Same generic error | Encoding-specific invalid-byte diagnosis; preview stops and reports the byte offset |
| Malformed bytes encountered later | Window/search error dialog | Read-only recovery retaining committed edits, current composition and raw malformed bytes |
| Change encoding in the large editor | Return to the regular viewer | Original-file encoding preview, explicit discard consent, remembered manual selection |
| Edit an unsupported encoding | No path in the large editor | Stream a new UTF-8 copy and open it; retain the original editor and its changes |
| Failed/cancelled conversion | No conversion action | Stop strictly, remove incomplete output and keep original bytes unchanged |

This does not implement random-access editing for stateful encodings or invalid-byte
placeholder blocks. Read-only recovery is a sequential preview with Next/Start, not a
whole-file Android text layout. Invalid sequences stop it rather than displaying U+FFFD.
The ordinary raw Save as action remains available for exact byte-preserving recovery.

## IO and memory comparison

Deterministic core tests use a synthetic **5 GiB ByteReader**; they do not create/read a
physical 5 GiB file and do not measure device/network throughput or heap size. The full-file
column is the known source length, not a measured run of the previous viewer.

| One preview request | Hypothetical full-file decode input | Actual new source bytes requested | Output retained |
| --- | ---: | ---: | ---: |
| UTF-8 ASCII | 5,368,709,120 | 65,536 | 4,096 UTF-16 units |
| ISO-2022-JP escape-only input | 5,368,709,120 | 65,536 | 0 UTF-16 units |

The second case is essential: limiting output characters alone would still scan gigabytes
of valid escape sequences while waiting for visible text. Each `next()` caps newly read
input at 64 KiB as well as output at 4,096 UTF-16 units. A later page reuses buffered input
and decoder state. Automatic identification separately samples up to 64 KiB; the table
measures the sequential reader, not the total opening/detection IO or backend cache traffic.

The reader retains a 64 KiB byte buffer, a bounded character page and decoder state. UTF-8
conversion reuses those bounds plus the writer buffer; it never creates a full-file String.
Existing document metadata, scratch files and remote disk caches have their previous costs.
Conversion necessarily reads the complete source and writes the complete UTF-8 result.
It does not retain all remote source bytes solely to protect Undo. UI progress posts are
throttled to approximately ten per second, plus initial/final notifications.

## Integrity and cancellation checks

- UTF-8 / UTF-16 LE/BE / GB18030 / GBK / Big5 / Shift-JIS / ISO-2022-JP / Windows-1252
  sequential decoding and complete UTF-8 output comparisons, including one-byte short reads
  and page / 64 KiB boundaries.
- Strict invalid-byte offsets, including an initial BOM, malformed tails and valid prefixes;
  leading matching BOM removal, embedded U+FEFF preservation and unchanged line endings.
- No recognition, unsupported editing and invalid bytes produce different recovery states.
  Manual encoding choices persist; Automatic clears previous manual overrides.
- Charset preview/cancel/discard cancellation leave original bytes and accepted edits intact.
  A valid conversion includes unsaved edits; failed conversions remove partial destinations.
- Late invalid bytes discovered through window navigation or search enter recovery only after
  accepted edits are queued. Current IME composition is committed before disabling editing.
  Jump-to-end calculates its offset after pending edits, avoiding a lagging UI size.
- Read-only Activity recreation retains its session/source instead of reopening descriptors.
- Cancel before conversion starts prevents future output writes. Cancel during a blocking
  write joins that producer before cleanup, including ViewModel destruction. A blocking
  backend read/write can still finish before cancellation takes effect.
- Non-EOF window trimming accepts only incomplete character suffixes. Actual malformed
  suffix bytes cannot be hidden by trying shorter decodes.
- Existing destination names are rejected by Save as; source stamps are checked before and
  after conversion. Existing Save-as destination safety/cleanup tests run as regressions.

## Verification

The final run discovers 328 tests: **325 executed, zero failures/errors**,
with 3 optional benchmark skips. Full/libre release builds and APK verification passed.
Suite counts, test names and APK hashes/metadata are recorded in
[encoding-recovery-checks.json](encoding-recovery-checks.json). Automated UI/session tests use
Robolectric API 24 and 34 with host-JVM codecs, not a real phone's ICU implementation.
Existing core, editor, IME/scrollbar, line-number, search/replacement, highlighting, viewer
encoding and Save-as tests run alongside the new recovery cases.

Full/libre release builds use the configured signing key, R8 and vital lint; APK metadata
and signatures are checked with `tools/verify-apk.py`. No device frame-time or real-server
transfer benchmark is claimed. User-operated device checks 21–23 in the
[editor guide](../../large-file-editor.md#device-checks-user-operated) cover the remaining
keyboard, file-byte and network behavior on Android.
