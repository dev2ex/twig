# GBK, GB18030 and single-byte editor encodings

Branch: `feat/large-file-editor`, following `97be59be`. No version bump, installation or publication.

## Scope

The large editor accepts GBK, GB18030 and runtime-supported ASCII-compatible single-byte
charsets, alongside UTF-8 and explicit-endian UTF-16. Examples include Windows-125x,
Windows-874, ISO-8859 variants, KOI8 and US-ASCII. The capability check verifies single-byte
encoder/decoder widths and the complete ASCII mapping. It does not enable arbitrary multibyte
or stateful formats. Big5, Shift-JIS, ISO-2022-JP, generic UTF-16 and UTF-32 remain excluded.

The regular viewer's per-file encoding menu now explicitly offers GBK and US-ASCII; its
selected/remembered charset carries into the large editor. Automatic priority remains the
existing preference order; ordinary GBK byte streams are also GB18030-compatible. Choosing
GBK explicitly preserves its stricter character repertoire. There is no automatic conversion
when editing: unrepresentable input/paste is rejected atomically with an encoding-specific
message. The selected original text remains intact. A failed pre-publication encode does not
poison the session; a later representable edit/save still works.

A sample ending mid-character is probed with end-of-input=false and reporting error actions.
Only a valid incomplete suffix may be trimmed (up to three bytes), and each candidate's valid
prefix is tried before the next charset. This preserves UTF-8/GB18030 priority over permissive
single-byte fallbacks. A malformed byte cannot be silently trimmed. BOMs and explicit charset
choices keep priority. EOF is final and never receives this truncation treatment.

## Byte mapping and matching

Decoded legacy windows use original encoded token widths (1/2 bytes for GBK; 1/2/4 for
GB18030; one for single-byte encodings). UTF-16 surrogate interiors remain invalid edit
boundaries. Applying an edit joins the original prefix/suffix maps with the strictly encoded
insertion; unchanged text is never re-encoded merely to calculate positions. This also avoids
assuming Java and Android code-page mappings are bijections.

Legacy literal matching uses streaming character KMP with a bounded ring of original byte
endpoints. It ignores ASCII-looking GBK trail bytes and GB18030's embedded digits. Backward
matching processes decoded bounded windows backwards, including surrogate units, and returns
the rightmost overlap. Forward replacement remains non-overlapping. Regex line/range maps now
come from original bytes, not re-encoding. Line splitting and the sparse line index count raw
ASCII LF/CRLF for these encodings, whose multibyte tokens cannot contain CR/LF. UTF-8/UTF-16
literal matching keeps the existing byte-oriented path.

## Boundary metadata and IO tradeoff

GBK/GB18030 do not always identify a boundary from a fixed number of neighboring bytes.
`TextEncoding` composes two-/four-state transitions backwards to a known text-piece boundary,
a checkpoint or a unique phase. It retains one latest checkpoint per 64 KiB source block and
full-block transition summaries, keyed weakly by immutable reader identity and charset. It
retains no source byte buffers. Text edits and Undo/Redo can reuse these source summaries.

Local line-index scans and remote cache-page fills seed the transitions without additional
reads. Sequential decoded windows remember their endpoints. **A first seek into a long,
unread ambiguous run may read its entire preceding run, including over a network.** Cached
transitions eliminate repeated prefix downloads, though lookup can still traverse the prefix's
block metadata. Search cancellation/session shutdown is checked between alignment blocks;
a currently blocking backend read may finish first. These costs must not be confused with
line-number lookup, which does not fetch an unknown prefix just to count lines.

A deterministic 2 MiB ambiguous fixture compares the initial seek near EOF with a later seek
at 1 MiB after a BOF insertion. Both GBK two-byte runs and GB18030 four-byte runs are exercised.
The second seek's endpoints are asserted against the known character boundaries and again
after Undo. Counts are original `ByteReader` bytes requested, not device timing/network packets.

| Charset | First ambiguous seek | Seek after edit, reusing block transitions |
| --- | ---: | ---: |
| GBK | 2,097,152 bytes | 65,536 bytes |
| GB18030 | 2,097,152 bytes | 65,536 bytes |

An additional test builds transitions through a line-index scan and checks that the subsequent
ambiguous seek needs only boundary-block IO. The initial scan is not free and is excluded
from that subsequent-query bound. No heap-size or real-server throughput claim is made.

## Verification

Final per-suite counts and verified APK metadata are in
[legacy-encodings-checks.json](legacy-encodings-checks.json).
The final run discovers 291 tests: **288 executed, zero failures/errors**, with three
optional benchmark skips. Core: 143 executed; app: 145 executed. Full/libre release builds,
R8, vital lint and APK verification passed with the configured release signature, unchanged
version 1.18.1 / 322 and arm64-v8a/x86_64.

Core coverage includes every byte seek of small independently encoded fixtures, sequential
large windows and 16/64 KiB edges, single-byte scripts, original byte maps, line numbers after
edits, literal/regex false-hit exclusion, cross-window matches, reverse overlaps/surrogate
pairs, malformed EOF, unrepresentable characters, cancellation and source-summary reuse.

Robolectric API 24/34 tests exercise Chinese composition and precise encoded edit offsets,
GB18030 emoji input, atomic rejected GBK/single-byte paste, full-byte comparisons after
save/Undo/batch regex/save, retained file encodings, valid edits after encoding rejection,
BOM and sample-truncation priorities. An API 34 viewer test selects explicit GBK and verifies
the charset passed to the large editor without changing source bytes. Existing editor,
scrollbar/IME, line-number, batch, highlighting, charset and Save-as suites run as regressions.

These use host-JVM codecs with Android UI/session behavior under Robolectric, not a real
phone's ICU mappings. Device check 20 in the [editor guide](../../large-file-editor.md#device-checks-user-operated)
covers actual keyboard input, stored-byte comparisons and first/repeated remote seek costs.
