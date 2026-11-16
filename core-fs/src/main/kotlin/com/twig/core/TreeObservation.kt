package com.twig.core

/** Events from an existing traversal, with parents supplied by actual listings. */
interface TreeObservation {
    fun entry(parent: XFile, file: XFile)
    /** Includes empty and failed listings; a missing event never means an empty directory. */
    fun listed(directory: XFile, state: ListingState, completedAtMs: Long = System.currentTimeMillis())
}

enum class ListingState { COMPLETE, PARTIAL, UNREADABLE }

data class TreeWalkResult(val limited: Boolean = false, val failedListings: Boolean = false)
