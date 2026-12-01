package com.twig.core

/** Copies regular-file bytes within one filesystem into a transfer-owned staging file. */
interface ServerSideCopy {
    /**
     * Returns false only when unsupported, before writing any data or reporting progress.
     * [checkCancelled] throws on cancellation. [onBytes] reports newly copied bytes.
     */
    fun copyToPartial(
        source: XFile,
        partial: XFile,
        offset: Long,
        checkCancelled: () -> Unit,
        onBytes: (Long) -> Unit,
    ): Boolean
}
