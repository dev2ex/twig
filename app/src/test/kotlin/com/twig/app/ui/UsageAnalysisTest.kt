package com.twig.app.ui

import com.twig.app.index.IndexEntry
import com.twig.app.index.IndexKind
import com.twig.app.index.IndexScanState
import com.twig.app.index.IndexTotals
import com.twig.core.XFile
import org.junit.Assert.*
import org.junit.Test

class UsageAnalysisTest {
    private fun entry(kind: IndexKind, bytes: Long? = null) = IndexEntry("/entry","/entry","entry",kind,bytes)

    @Test fun unknownSizesAndNonRegularLeavesContributeZeroInBothSources() {
        assertEquals(7L,UsageSizes.indexed(entry(IndexKind.FILE,7)))
        assertEquals(0L,UsageSizes.indexed(entry(IndexKind.FILE)))
        assertEquals(0L,UsageSizes.file(XFile("file","/unknown",false,size=-1)))
        for (kind in listOf(IndexKind.SYMLINK,IndexKind.SPECIAL,IndexKind.UNSUPPORTED,IndexKind.DIRECTORY_SYMLINK))
            assertEquals(0L,UsageSizes.indexed(entry(kind,99)))
        assertEquals(0L,UsageSizes.file(XFile("file","/link",false,size=99,isSymbolicLink=true)))
        assertEquals(0L,UsageSizes.file(XFile("file","/pipe",false,size=99,unixMode=0x1000)))
    }

    @Test fun allocatedDirectorySummaryWinsOverDirectoryMetadataAndPartialCoverage() {
        val alias = entry(IndexKind.DIRECTORY_SYMLINK,999)
        val summary = IndexTotals(1,0,3,0,0,IndexScanState.INTERRUPTED)
        assertEquals(3L,UsageSizes.indexed(alias,summary))
        assertEquals(0L,UsageSizes.indexed(alias,summary.copy(knownBytes=0)))
        assertEquals(0L,UsageSizes.indexed(entry(IndexKind.DIRECTORY,999)))
    }

    @Test fun fractionsKeepTheAnalysisRootAndRespectScopeBoundaries() {
        val root = XFile("file","/photos",true)
        val analysis = UsageAnalysis(root,40)
        val leaf = XFile("file","/photos/nested/image.jpg",false,size=10)
        assertEquals(0.25f,analysis.fraction(leaf,10),0f)
        assertEquals(0f,analysis.fraction(root,40),0f)
        assertEquals(0f,analysis.copy(totalBytes=0).fraction(leaf,10),0f)
        assertTrue(analysis.containsIndexed(leaf))
        assertFalse(analysis.containsIndexed(leaf.copy(scheme="other")))
        assertFalse(analysis.containsIndexed(leaf.copy(path="/photos-old/image.jpg")))
        assertFalse(analysis.containsIndexed(root.copy(path="/")))
    }
}
