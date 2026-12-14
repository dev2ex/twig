package com.twig.app

import com.twig.core.FileSystem
import com.twig.core.FsRegistry
import org.junit.rules.ExternalResource

/** Restore only schemes registered by this test, including replacements made in setup. */
class FsRegistryRule : ExternalResource() {
    private val previous = mutableMapOf<String, FileSystem?>()

    fun register(fs: FileSystem) {
        val scheme = fs.scheme
        if (scheme !in previous) previous[scheme] = FsRegistry.all().firstOrNull { it.scheme == scheme }
        FsRegistry.register(fs)
    }

    override fun after() {
        previous.forEach { (scheme, original) ->
            if (original == null) FsRegistry.unregister(scheme) else FsRegistry.register(original)
        }
        previous.clear()
    }
}
