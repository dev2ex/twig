package com.twig.app.ui

import android.content.Context
import com.twig.app.R
import com.twig.app.TextCodec
import com.twig.core.FsException
import com.twig.core.FsRegistry
import com.twig.core.SafeWrite
import com.twig.core.XFile
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * Write text back to its original source. Originally a private implementation in
 * [TextViewerActivity]; the two-column diff's "merge this hunk to the other side"
 * also needs to write back, so it was lifted out and shared — every branch here is
 * the result of a past incident, and a copy of it would inevitably drift.
 */

/** Result of reading a text file: contents, whether it was truncated, the charset and BOM that decoded it (used when writing back). */
internal class TextRead(
    val text: String,
    val truncated: Boolean,
    /** null = no charset decoded it strictly; [text] is the result of lenient UTF-8 — which cannot be written back. */
    val charset: Charset?,
    val bom: ByteArray?,
)

/**
 * Read up to [max] bytes of text. Decoding is delegated to [TextCodec]
 * (BOM → strict UTF-8 → the user-ordered encodings from settings); the encoding it
 * recognizes also decides whether the file is editable: a strict decode means every
 * byte has a known meaning, so we can write it back as-is; when nothing decoded
 * strictly we can only show a lenient decode (illegal bytes become U+FFFD), and
 * writing that back would be irreversible damage.
 *
 * ★ A truncation point can easily fall in the middle of a multi-byte character —
 * that's **our** cut, not a flaw in the file's encoding (truncation already disables
 * editing, no need to layer another reason on top).
 */
internal fun readTextFile(file: XFile, max: Int, charset: Charset? = null, fallback: Boolean = false): TextRead =
    FsRegistry.of(file).openInput(file).use { readTextFile(it, max, charset, fallback) }

internal fun readTextFile(
    input: InputStream,
    max: Int,
    charset: Charset? = null,
    fallback: Boolean = false,
    sample: Boolean = false,
): TextRead {
    val buf = ByteArray(max)
    var read = 0
    while (read < buf.size) {
        val n = input.read(buf, read, buf.size - read)
        if (n < 0) break
        read += n
    }
    val truncated = input.read() >= 0
    val d = if (charset == null) {
        TextCodec.decode(buf, 0, read, allowIncompleteTail = sample && truncated)
    } else {
        // A viewer limit can split a character. Decode the complete prefix without
        // accepting malformed bytes elsewhere; truncated documents cannot be edited.
        var decoded = TextCodec.decodeAs(buf, 0, read, charset)
        if (truncated) for (cut in 1..minOf(4, read)) {
            if (decoded != null) break
            decoded = TextCodec.decodeAs(buf, 0, read - cut, charset)
        }
        decoded ?: if (fallback) TextCodec.decode(buf, 0, read)
            else throw java.nio.charset.CharacterCodingException()
    }
    return TextRead(d.text, truncated, d.charset ?: if (truncated) Charsets.UTF_8 else null, d.bom)
}

/**
 * Strict UTF-8 decode: returns null if the input is not valid UTF-8 (no lenient
 * substitution).
 *
 * The two-column diff's "merge to other side" uses this to decide whether each side
 * is writeable. U+FFFD produced by lenient decoding, written back, is **irreversible
 * damage**, so any write path has to clear this gate first.
 */
internal fun strictUtf8(bytes: ByteArray): String? = runCatching {
    Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes))
        .toString()
}.getOrNull()

/**
 * Save back to the source through [SafeWrite.replace]: a same-directory temp file, then
 * delete the original, then rename the temp into place —
 * [com.twig.core.FileSystem.openOutput] truncates the original in most implementations, so
 * a half-finished write over the network would otherwise leave a fragment and the original
 * would be gone for good. The details (the zip / S3 direct path, the fallback for shares
 * that allow modifying a file but not creating one next to it) live there.
 *
 * A known [parent] supports documents whose identifiers are opaque. Return the actual
 * saved entry: replacing/renaming a document may change its URI.
 *
 * ★ When the final rename fails, the temp file is the only complete copy and is kept;
 * the message names it so the user can rescue it.
 */
internal fun Context.writeAtomically(file: XFile, bytes: ByteArray, parent: XFile? = null): XFile {
    val fs = FsRegistry.of(file)
    val existing = file.takeIf { runCatching { fs.exists(it) }.getOrDefault(true) }
    val directory = parent ?: fs.resolve(file.parentPath)
    try {
        return SafeWrite.replace(fs, directory, file.name, existing) { it.write(bytes) }
    } catch (e: SafeWrite.RenameFailed) {
        throw FsException(
            getString(R.string.err_saved_but_rename_failed, e.tmpName, e.targetName, e.cause?.message ?: ""),
            e,
        )
    }
}

/** Whether this entry can be written right now: the whole-source read-only case is covered by `writable()`; the per-entry writable bit is checked live. */
internal fun canWriteTo(file: XFile): Boolean {
    val fs = FsRegistry.of(file)
    // The default-true canWrite is not trustworthy (an XFile built from intent/path never
    // asked the source), so ask for the real entry — resolve() would hand back an optimistic
    // stub on half the backends. Unknown (stat returned null) stays permissive: the write
    // itself will report the truth.
    return fs.writable() && (runCatching { fs.stat(file.path) }.getOrNull()?.isWritable ?: true)
}
