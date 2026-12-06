package com.twig.core

import org.junit.Assert.*
import org.junit.Test

class DirectoryIgnoreTest {
    @Test fun namesWildcardsAndAnchoredPaths() {
        val rules = DirectoryIgnore.parse("/project", "log\ntmp/log\n/cache\nlog*\n*dump*\n")
        for (path in listOf("log", "a/log", "tmp/log", "cache", "a/logs", "a/crashdump"))
            assertTrue(path, rules.excludes("/project/$path"))
        for (path in listOf("a/cache", "a/tmp/logs-other/x", "logs/x", "other"))
            assertFalse(path, rules.excludes("/project/$path"))
        assertFalse(rules.excludes("/another/log"))
        val anchored = DirectoryIgnore.parse("/project", "tmp/log")
        assertFalse(anchored.excludes("/project/a/tmp/log"))
    }
    @Test fun doubleStarsMatchZeroAndManyComponents() {
        val rules = DirectoryIgnore.parse("/", "a/**/cache\n**/temp\nb/**")
        for (path in listOf("/a/cache", "/a/x/y/cache", "/temp", "/x/temp", "/b/x", "/b/x/y"))
            assertTrue(path, rules.excludes(path))
        assertFalse(rules.excludes("/b"))
        assertFalse(rules.excludes("/acache"))
    }
    @Test fun layersAndExceptionsUseTheLastMatchingRule() {
        val base = DirectoryIgnore.parse("/", "cache\nlog*")
        val child = base.layer("/a", "!cache\n/log2\n!log3")
        assertFalse(child.excludes("/a/cache"))
        assertTrue(child.excludes("/a/log2"))
        assertFalse(child.excludes("/a/log3"))
        assertTrue(child.excludes("/else/cache"))
    }
    @Test fun commentsEscapesSpacesAndCharacterClasses() {
        val rules = DirectoryIgnore.parse("/", "#comment\n\\#literal\n\\!literal\nfoo   \nbar\\ \nfile[0-9]\nletter[!a-c]\nliteral\\*\ninvalid\\")
        for (path in listOf("/#literal", "/!literal", "/foo", "/bar ", "/file7", "/letterd", "/literal*"))
            assertTrue(path, rules.excludes(path))
        for (path in listOf("/#comment", "/foo ", "/bar", "/filex", "/letterb", "/literal123", "/invalid"))
            assertFalse(path, rules.excludes(path))
    }
}
