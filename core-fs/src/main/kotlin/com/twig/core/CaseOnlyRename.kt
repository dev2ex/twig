package com.twig.core

import java.util.UUID

/**
 * Retries case-only renames after a confirmed destination collision.
 * [renameOnce] must reject an occupied destination without replacing it.
 */
fun FileSystem.renameWithCaseFallback(
    file: XFile,
    newName: String,
    renameOnce: (XFile, String) -> XFile,
): XFile {
    val conflict = try {
        return renameOnce(file, newName)
    } catch (failure: NameConflictException) {
        if (file.name == newName || !file.name.equals(newName, ignoreCase = true)) throw failure
        failure
    }

    val temporaryName = "twig-${UUID.randomUUID()}"
    val temporary = try {
        renameOnce(file, temporaryName)
    } catch (failure: NameConflictException) {
        throw conflict
    } catch (failure: Exception) {
        throw FsException("Could not move ${file.path} to temporary name $temporaryName: ${failure.message}", failure)
    }

    try {
        return renameOnce(temporary, newName)
    } catch (failure: Exception) {
        try {
            // If the reply was lost, the final rename may already have landed.
            if (failure !is NameConflictException) {
                val parent = parentOf(file) ?: throw FsException("Could not locate parent directory")
                val entries = list(parent)
                if (entries.none { it.path == temporary.path }) {
                    val renamed = entries.singleOrNull { it.name == newName && it.isDir == file.isDir }
                    if (renamed != null && entries.none { it.path == file.path }) return renamed
                    throw FsException("Could not locate temporary entry")
                }
            }
            renameOnce(temporary, file.name)
        } catch (recovery: Exception) {
            throw FsException("Could not restore ${file.path}. Check temporary path ${temporary.path}: ${recovery.message}", failure)
        }
        throw failure
    }
}
