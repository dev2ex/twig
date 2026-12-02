package com.twig.core

/**
 * Copies regular-file bytes within one filesystem into a transfer-owned staging file.
 * For non-resumable writes to new names, [FileSystem.moveWithin] publishes the staged file.
 */
interface ServerSideCopy {
    /**
     * Returns false only when unsupported, before copying any bytes or calling [onBytes].
     * [checkCancelled] throws on cancellation. [onBytes] reports newly copied bytes.
     * Call [onIndeterminate] before a request that only reports completion, even if it may decline the copy.
     */
    fun copyToPartial(
        source: XFile,
        partial: XFile,
        offset: Long,
        checkCancelled: () -> Unit,
        onIndeterminate: () -> Unit,
        onBytes: (Long) -> Unit,
    ): Boolean
}

/** A backend whose server-side write publishes a complete file directly at its final name. */
interface AtomicServerSideCopy {
    fun copyAtomically(
        source: XFile,
        target: XFile,
        replacing: Boolean,
        checkCancelled: () -> Unit,
        onIndeterminate: () -> Unit,
        onBytes: (Long) -> Unit,
    )
}
