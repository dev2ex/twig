package com.twig.app

import com.twig.app.ui.FakeFileSystem
import com.twig.core.FsRegistry
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.Description
import org.junit.runners.model.Statement

class FsRegistryRuleTest {
    @get:Rule val outer = FsRegistryRule()

    @Test fun restoresOriginalAndRemovesNewSchemesAfterFailure() {
        val original = FakeFileSystem("rule-original", emptyMap())
        outer.register(original)
        val inner = FsRegistryRule()
        val body = object : Statement() {
            override fun evaluate() {
                repeat(2) {
                    inner.register(FakeFileSystem(original.scheme, emptyMap()))
                    inner.register(FakeFileSystem("rule-new", emptyMap()))
                }
                error("Expected test failure")
            }
        }
        assertThrows(IllegalStateException::class.java) { inner.apply(body, Description.EMPTY).evaluate() }
        assertSame(original, FsRegistry.of(original.scheme))
        assertFalse(FsRegistry.all().any { it.scheme == "rule-new" })
    }
}
