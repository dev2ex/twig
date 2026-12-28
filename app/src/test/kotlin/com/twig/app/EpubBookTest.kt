package com.twig.app

import com.twig.app.ui.EpubBook
import com.twig.app.ui.Thumbs
import com.twig.core.XFile
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EpubBookTest {
    private fun withBook(nav: String, epub3: Boolean, check: (EpubBook) -> Unit) {
        val file = File.createTempFile("twig", ".epub")
        try {
            ZipOutputStream(file.outputStream()).use { zip ->
                fun entry(path: String, text: String) {
                    zip.putNextEntry(ZipEntry(path))
                    zip.write(text.toByteArray())
                    zip.closeEntry()
                }
                entry("META-INF/container.xml", """<container><rootfile full-path="OPS/book.opf"/></container>""")
                val properties = if (epub3) "nav" else ""
                entry("OPS/book.opf", """<package><manifest>
                    <item id="n" properties="$properties" href="toc/index.xml"/>
                    <item id="b" href="second.xhtml"/>
                    <item id="a" href="first%20part.xhtml" media-type="application/xhtml+xml"/>
                    </manifest><spine toc="n"><itemref idref="a"/><itemref idref="b"/></spine></package>""")
                entry("OPS/toc/index.xml", nav)
                entry("OPS/first part.xhtml", "Hello")
                entry("OPS/second.xhtml", "World")
            }
            EpubBook(XFile("file", file.path, false)).use {
                it.load()
                assertEquals(listOf("OPS/first%20part.xhtml", "OPS/second.xhtml"), it.chapters)
                check(it)
            }
        } finally {
            file.delete()
        }
    }

    @Test fun navigationAndResourceBounds() {
        withBook("""<nav xmlns:epub="http://www.idpf.org/2007/ops" epub:type="toc">
            <a href="../first%20part.xhtml#start"><span>First</span></a></nav>""", true) {
            assertEquals(listOf("First" to "OPS/first%20part.xhtml#start"), it.contents)
            assertEquals("Hello", it.read("OPS/first part.xhtml").decodeToString())
            assertThrows(IllegalArgumentException::class.java) { it.read("OPS/second.xhtml", 4) }
            assertThrows(IllegalArgumentException::class.java) { it.read("other!/OPS/second.xhtml") }
        }
    }

    @Test fun ncxAndMissingNavigation() {
        withBook("""<navPoint><navLabel><text>Second</text></navLabel>
            <content src="../second.xhtml"/></navPoint>""", false) {
            assertEquals(listOf("Second" to "OPS/second.xhtml"), it.contents)
        }
        withBook("<broken", true) { assertTrue(it.contents.isEmpty()) }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun markedCoversOnly() {
        val file = File.createTempFile("cover", ".epub")
        val source = XFile("file", file.path, false)
        fun writeBook(meta: String, properties: String) {
            ZipOutputStream(file.outputStream()).use { zip ->
                fun entry(name: String, data: ByteArray) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(data)
                    zip.closeEntry()
                }
                entry("META-INF/container.xml", """<container><rootfile full-path="OPS/book.opf"/></container>""".toByteArray())
                entry("OPS/book.opf", """<package><metadata>$meta</metadata><manifest>
                    <item id="art" href="../art%20work.png" media-type="image/png" properties="$properties"/>
                    <item id="bad" href="bad.jpg" media-type="image/jpeg"/>
                    </manifest></package>""".toByteArray())
                entry("OPS/bad.jpg", "invalid".toByteArray())
                zip.putNextEntry(ZipEntry("art work.png"))
                val bitmap = android.graphics.Bitmap.createBitmap(800, 1200, android.graphics.Bitmap.Config.ARGB_8888)
                bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, zip)
                bitmap.recycle()
                zip.closeEntry()
            }
        }
        try {
            assertTrue(Thumbs.canThumb(source))
            writeBook("", "")
            assertNull(Thumbs.genEpub(source))
            val bad = """<meta name="cover" content="bad"/>"""
            writeBook(bad, "")
            assertNull(Thumbs.genEpub(source))
            writeBook(bad, "other cover-image")
            val thumb = requireNotNull(Thumbs.genEpub(source))
            assertTrue(thumb.height < 1200)
            assertEquals(thumb.width * 3, thumb.height * 2)
            writeBook("""<meta name="cover" content="art"/>""", "")
            assertNotNull(Thumbs.genEpub(source))
        } finally {
            file.delete()
        }
    }
}
