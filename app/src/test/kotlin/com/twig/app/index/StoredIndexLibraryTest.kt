package com.twig.app.index

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.twig.core.XFile
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24, 34])
class StoredIndexLibraryTest {
    @Test fun localMetadataDoesNotInspectMountsPathsPermissionsOrTheBackend() {
        val ctx=ApplicationProvider.getApplicationContext<Context>()
        File(ctx.noBackupFilesDir,"file-index").deleteRecursively()
        var locked=false
        val source=FileIndexSource.of("file","offline-fixture","/","saved-context")
        FileIndexRuntime(ctx,volumes={ error("Must not inspect source volumes") },
            permissions={ error("Must not inspect live permission context") },locked={ locked },
            directoryIdentities={ error("Must not inspect mounts") }).use { runtime ->
            val repo=runtime.repository(source)
            val dir=IndexEntry("/offline","/offline","offline",IndexKind.DIRECTORY)
            repo.begin(dir,"fixture")!!.use { writer ->
                writer.listing("/offline",listOf(IndexEntry("/offline/item","/offline/item","item",IndexKind.FILE,4)),coveredMs=100)
                writer.finish()
            }
            assertEquals(source,runtime.libraries().single().source)
            val root=XFile("file","/offline",true,canWrite=false)
            assertEquals(listOf("/offline/item"),runtime.browseLibrary(source,root,false).map { it.entry.path })
            runtime.openStoredRead(source,root)!!.use { read ->
                assertEquals(4L,read.totals().knownBytes)
                read.probe(root)
            }
            for (pattern in listOf("item", "em it", "em\u00a0it")) {
                val hits = ArrayList<XFile>()
                runtime.searchStored(source, root, pattern, {}) { hits += it; true }
                assertEquals(pattern, listOf("/offline/item"), hits.map { it.path })
            }
            locked=true
            try { runtime.browseLibrary(source,root,false); fail("App lock must protect saved names") }
            catch (_: IndexAccessException) { }
            locked=false
            runtime.revoke(source)
            try { runtime.openStoredRead(source,root); fail("Retired sources must stay unavailable") }
            catch (_: IndexAccessException) { }
        }
    }
}
