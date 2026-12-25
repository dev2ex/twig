package com.twig.app.ui

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.twig.app.ConnectionStore
import com.twig.app.Connections
import com.twig.app.SavedConnection
import com.twig.app.index.*
import com.twig.app.secure.Secrets
import com.twig.core.FileSystem
import com.twig.core.FsRegistry
import com.twig.core.XFile
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import com.twig.app.ui.index.FileSearchEvent
import com.twig.app.ui.index.directoryStats
import com.twig.app.ui.pane.scanSearch
import com.twig.app.ui.index.searchFiles

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24, 34])
class ScanExclusionsTest {
    private lateinit var ctx: Context
    private lateinit var fake: FakeFileSystem
    private lateinit var fs: FileSystem
    private lateinit var scheme: String
    private val dirs = linkedMapOf("/" to listOf("child", "cache", "root.txt"),
        "/child" to listOf("cache", "old.txt"), "/child/cache" to listOf("nested.txt"), "/cache" to listOf("hidden.txt"))
    private val files = linkedMapOf("/root.txt" to "r", "/child/old.txt" to "o", "/child/cache/nested.txt" to "n", "/cache/hidden.txt" to "h")
    private val opened = ArrayList<String>()
    private var unreadable: String? = null
    private fun root(path: String = "/") = XFile(scheme, path, true)
    private fun addRule(path: String, text: String) {
        files[path] = text
        val parent = path.substringBeforeLast('/').ifEmpty { "/" }
        dirs[parent] = dirs.getValue(parent) + path.substringAfterLast('/')
    }
    private suspend fun scan(path: String = "/", useIndex: Boolean = false): Set<String> {
        val events = searchFiles(ctx, root(path), "*", forceLive = !useIndex).toList()
        assertFalse(events.contains(FileSearchEvent.Failed))
        return events.filterIsInstance<FileSearchEvent.Hit>().map { it.file.path }.toSet()
    }
    @Before fun setup() {
        ctx = ApplicationProvider.getApplicationContext()
        FileIndexes.resetForTests(ctx)
        File(ctx.noBackupFilesDir, "file-index").deleteRecursively()
        ctx.getSharedPreferences("twig_prefs", 0).edit().clear().commit()
        ctx.getSharedPreferences(ConnectionStore.FILE, 0).edit().clear().commit()
        Secrets.reset(ctx)
        val connection = SavedConnection("ftp", "exclusion-test", user = "alice")
        ConnectionStore.save(ctx, connection)
        scheme = Connections.schemeOf(connection)
        fake = FakeFileSystem(scheme, dirs, files)
        fs = object : FileSystem by fake {
            override fun openInput(file: XFile): java.io.InputStream {
                opened += file.path
                if (file.path == unreadable) throw java.io.IOException("Permission denied")
                return fake.openInput(file)
            }
        }
        FsRegistry.register(fs)
        Connections.ensure(ctx, connection)
    }
    @After fun cleanup() {
        FileIndexes.resetForTests(ctx)
        FsRegistry.unregister(scheme)
        ctx.getSharedPreferences("twig_prefs", 0).edit().clear().commit()
        Secrets.reset(ctx)
    }
    @Test fun restoredNetworkRulesKeepTheirSourceAssociationOnAnotherDevice() = runBlocking {
        val connection = Connections.ofScheme(scheme)!!
        val source = FileIndexes.connectionSource(connection.label())
        val config = ScanExclusionConfig(directories = mapOf("/" to "/cache/", "/child" to "/cache/"))
        config.directories.forEach { (path, rules) -> ScanExclusionSettings.saveDirectory(ctx, root(), path, rules) }
        scan()
        val out = java.io.ByteArrayOutputStream()
        com.twig.app.secure.Backup.export(ctx, out, null)
        FileIndexes.resetForTests(ctx)
        ctx.getSharedPreferences("twig_prefs", 0).edit().clear().commit()
        ctx.getSharedPreferences(ConnectionStore.FILE, 0).edit().clear().commit()
        com.twig.app.secure.Backup.import(ctx, out.toByteArray(), null)
        FileIndexes.resetForTests(ctx)
        assertEquals(source, FileIndexes.connectionSource(ConnectionStore.all(ctx).single().label()))
        assertEquals(config, ScanExclusionSettings.load(ctx, root()))
        assertEquals(setOf("/root.txt", "/child", "/child/old.txt"), scan())
    }

    @Test fun ordinaryDirectoriesDoNotAccumulateParentPathsOrIdenticalRuleLayers() {
        val rules = ScanExclusions(root(), ScanExclusionConfig())
        rules.listed(root(), emptyList())
        repeat(5000) { rules.listed(root("/d$it"), listOf(root("/d$it/child"))) }
        fun size(name: String) = (rules.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(rules) as Map<*, *>).size
        assertEquals(0, size("parents"))
        assertEquals(0, size("paths"))
        assertEquals(1, size("layers"))
    }

    @Test fun inheritedRulesAnchorsAndNestedExceptionsMatchAcrossLiveAndStoredQueries() = runBlocking {
        addRule("/.twigignore", "/cache\n*.txt\n")
        addRule("/child/.twigignore", "cache\n!cache\n")
        val live = scan()
        assertFalse("/cache" in live)
        assertTrue("/root.txt" in live)
        assertTrue("/child/cache/nested.txt" in live)
        assertFalse("/cache" in fake.listed)
        val stored = searchFiles(ctx, root(), "*").toList().filterIsInstance<FileSearchEvent.Hit>().map { it.file.path }.toSet()
        assertEquals(live, stored)
        assertEquals(listOf("/.twigignore", "/child/.twigignore", "/.twigignore", "/child/.twigignore"), opened)
    }
    @Test fun optionalGitignoreIsOffByDefaultAndTwigRulesOverrideIt() = runBlocking {
        addRule("/.gitignore", "cache\n*.txt")
        assertTrue("/cache/hidden.txt" in scan())
        assertTrue(opened.isEmpty())
        ScanExclusionSettings.setGitignore(ctx, true)
        addRule("/child/.twigignore", "!cache")
        fake.listed.clear()
        val live = scan()
        assertFalse("/cache" in live)
        assertTrue("/root.txt" in live)
        assertTrue("/child/cache/nested.txt" in live)
        assertFalse("/cache" in fake.listed)
    }
    @Test fun unreadableRuleFilesDoNotAbortOrCauseExistenceProbes() = runBlocking {
        addRule("/.twigignore", "cache")
        unreadable = "/.twigignore"
        assertTrue("/cache/hidden.txt" in scan())
        assertEquals(listOf("/.twigignore"), opened)
        assertEquals(IndexScanState.COMPLETE, FileIndexes.candidate(ctx, root())!!.candidate.scanState)
    }
    @Test fun changingUnifiedRulesFiltersExistingAndLiveSearchResults() = runBlocking {
        scan("/child")
        scan()
        ScanExclusionSettings.saveGlobalRules(ctx, true, "cache")
        assertNotNull(FileIndexes.runtime(ctx).openRead(root())?.also { it.close() })
        fake.listed.clear()
        val live = scan(useIndex = true)
        assertFalse(live.any { it.contains("/cache") })
        val stats = directoryStats(ctx, root()).toList().last()
        assertFalse(stats.incomplete)
    }
    @Test fun newParentRuleFilesApplyWhenScanningAnUnindexedParent() = runBlocking {
        scan("/child")
        addRule("/.twigignore", "cache")
        fake.listed.clear()
        val live = scan(useIndex = true)
        assertFalse("Inherited exclusion did not apply: $live", "/child/cache" in live)
        val stored = searchFiles(ctx, root(), "*").toList().filterIsInstance<FileSearchEvent.Hit>().map { it.file.path }.toSet()
        assertEquals(live, stored)
    }
    @Test fun unindexedParentsRescanExplicitlyCompletedChildTasks() = runBlocking {
        scan("/child")
        fake.listed.clear()
        val live = scan(useIndex = true)
        assertTrue("/child/cache/nested.txt" in live)
        assertEquals(1, fake.listed.count { it=="/child" })
        assertTrue("/child/cache" in fake.listed)
    }
    @Test fun excludingARecordedChildPreservesItsIndependentIndex() = runBlocking {
        scan("/cache")
        addRule("/.twigignore", "cache")
        assertFalse("/cache" in scan())
        val stored = searchFiles(ctx, root("/cache"), "*").toList()
        assertTrue(stored.any { it is FileSearchEvent.Hit && it.file.path == "/cache/hidden.txt" })
    }
    @Test fun globalRulesApplyToAllSourcesAndSystemDefaultsStayLocal() = runBlocking {
        ScanExclusionSettings.saveGlobalRules(ctx, true, "child")
        assertEquals("child", ScanExclusionSettings.load(ctx, XFile("file", "/", true)).commonRules)
        assertTrue("/proc/" in ScanExclusionSettings.load(ctx, XFile("file", "/", true)).directories.getValue("/"))
        val rules = ScanExclusions(root(), ScanExclusionSettings.load(ctx, root()))
        rules.listed(root(), fake.list(root()))
        assertFalse(rules.rootExcluded(root("/child")))
    }
    @Test fun livePropertiesAndUsagePruneKernelTreesWithoutApplyingConfiguredExclusions() {
        dirs["/"] = listOf("proc", "sys", "dev", "cache", "storage")
        for (path in listOf("/proc", "/sys", "/dev", "/storage")) dirs[path] = emptyList()
        for (forSize in listOf(true, false)) {
            fake.listed.clear()
            val rules = ScanExclusions(root(), ScanExclusionConfig(commonRules = "cache"))
            rules.localPolicy = com.twig.fs.local.LocalScanPolicy(com.twig.fs.local.DirectoryIdentity.EMPTY,
                setOf("/proc", "/sys", "/dev", "/storage"))
            val observation = object : ScanObservation {
                override val exclusions = rules
                override val appliesExclusions = false
                override fun entry(parent: XFile, file: XFile) = Unit
                override fun listed(directory: XFile, state: com.twig.core.ListingState, completedAtMs: Long) = Unit
                override fun finished(outcome: IndexAttempt) = Unit
            }
            val visited = ArrayList<String>()
            val result = walkTree(root(), 64, forSize, { false }, observation) { _, file -> visited += file.path }
            assertFalse(result.limited)
            assertFalse(result.failedListings)
            assertEquals(3, result.skippedDirectories)
            assertTrue(fake.listed.containsAll(listOf("/cache", "/storage")))
            for (path in listOf("/proc", "/sys", "/dev")) {
                assertTrue(path in visited)
                assertFalse(path in fake.listed)
            }
        }
    }
    @Test fun systemRootRulesCanOverrideDetectedStorageAndAreInherited() {
        val system = XFile("file", "/", true)
        val storage = XFile("file", "/storage", true)
        val config = ScanExclusionSettings.load(ctx, system)
        val rules = ScanExclusions(system, config.copy(directories = mapOf("/" to
            config.directories.getValue("/") + "\n!/storage/\n!/detected/")))
        rules.setStoragePaths(setOf("/storage", "/data/media", "/detected", "/other-mount"))
        rules.listed(system, listOf(storage, XFile("file", "/proc", true)))
        assertFalse(rules.rootExcluded(storage))
        assertTrue(rules.omitted(XFile("file", "/proc", true)))
        assertFalse(rules.omitted(XFile("file", "/detected", true)))
        assertTrue(rules.rootExcluded(XFile("file", "/other-mount", true)))
        val data = XFile("file", "/data", true)
        val selected = ScanExclusions(data, config)
        assertTrue(selected.omitted(XFile("file", "/data/media", true)))
        ScanExclusionSettings.saveDirectory(ctx, system, "/", "")
        val cleared = ScanExclusions(system, ScanExclusionSettings.load(ctx, system))
        cleared.setStoragePaths(setOf("/storage"))
        assertFalse(cleared.omitted(storage))
    }
    @Test fun exclusionRulesStillApplyWhenTheBackendHasNoIndexAdapter() = runBlocking {
        val unbound = "unbound-rules"
        val backend = FakeFileSystem(unbound, dirs, files)
        FsRegistry.register(backend)
        try {
            addRule("/.twigignore", "cache")
            val hits = scanSearch(backend.root(), "*", FileIndexes.observations(ctx, "search")).toList()
            assertFalse(hits.any { it.path.contains("/cache") })
        } finally { FsRegistry.unregister(unbound) }
    }

    @Test fun opaqueDirectoryRoutesInheritFromObservedParentsRatherThanUriComponents() {
        val opaque = "opaque-rules"
        val backend = object : FileSystem by fs {
            override val scheme = opaque
            override fun openInput(file: XFile) = "cache".byteInputStream()
        }
        FsRegistry.register(backend)
        try {
            val top = XFile(opaque, "document:root", true, displayName = "root")
            for ((childPath, cachePath) in listOf("unrelated:child-id" to "unrelated:cache-id", "/actual/one" to "/actual/one/cache")) {
                val child = XFile(opaque, childPath, true, displayName = "one")
                val cache = XFile(opaque, cachePath, true, displayName = "cache")
                val file = XFile(opaque, "unrelated:rule-id", false, displayName = ".twigignore")
                val rules = ScanExclusions(top, ScanExclusionConfig(commonRules = ""))
                rules.listed(top, listOf(child, file))
                rules.listed(child, listOf(cache))
                assertTrue("Actual listing parents must preserve inherited rules: $childPath", rules.excluded(cache))
            }
        } finally { FsRegistry.unregister(opaque) }
    }

    @Test fun savedDirectoryLayersAreSourceBoundAndOverrideInheritedRules() = runBlocking {
        ScanExclusionSettings.saveDirectory(ctx, root(), "/", "cache")
        ScanExclusionSettings.saveDirectory(ctx, root(), "/child", "!cache")
        assertEquals(setOf("/"), ScanExclusionSettings.load(ctx, XFile("file","/",true)).directories.keys)
        val live=scan()
        assertFalse("/cache" in live)
        assertTrue("/child/cache/nested.txt" in live)
        assertTrue("/child/cache/nested.txt" in scan("/child"))
    }
    @Test fun pickerPatternsAreAnchoredEscapedAndRestrictedToTheSelectedScope() {
        assertEquals("/a\\[1\\]/", ScanExclusionSettings.exclusionPattern(root("/parent"),root("/parent/a[1]")))
        assertNull(ScanExclusionSettings.exclusionPattern(root("/parent"),root("/else")))
        assertNull(ScanExclusionSettings.exclusionPattern(root("/parent"),root("/parent")))
        assertNull(ScanExclusionSettings.exclusionPattern(root("/parent"),XFile("file","/parent/child",true)))
    }

}
