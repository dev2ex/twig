package com.twig.app.ui

import android.util.Xml
import com.twig.core.XFile
import com.twig.fs.archive.ZipFileSystem
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.net.URI

internal class EpubBook(file: XFile) : Closeable {
    private val zip = ZipFileSystem { listOf(Charsets.UTF_8) }
    private val root = zip.rootOf(file)
    private val batch = zip.openReadBatch()
    private var closed = false
    val chapters = mutableListOf<String>()
    val types = mutableMapOf<String, String>()
    val contents = mutableListOf<Pair<String, String>>()

    // A batch owns one seekable channel. WebView may request several resources concurrently.
    @Synchronized
    fun read(path: String, limit: Int = 16 shl 20): ByteArray {
        check(!closed)
        require("!/" !in path && '\\' !in path && ".." !in path.split('/'))
        return batch.openInput(root.copy(path = root.path + path, isDir = false)).use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                require(out.size() + n <= limit)
                out.write(buf, 0, n)
            }
            out.toByteArray()
        }
    }

    @Synchronized
    override fun close() {
        closed = true
        batch.close()
    }

    private fun xml(path: String, visit: XmlPullParser.() -> Unit) {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
        parser.setInput(read(path, 2 shl 20).inputStream(), null)
        while (parser.next() != XmlPullParser.END_DOCUMENT) parser.visit()
    }

    private fun XmlPullParser.attr(key: String) = getAttributeValue(null, key).orEmpty()

    private fun resolve(base: String, href: String): String? {
        val uri = URI(null, null, "/$base", null).resolve(href.trim().replace(" ", "%20"))
        if (uri.isAbsolute || uri.rawAuthority != null) return null
        return uri.rawPath.removePrefix("/") + (uri.rawFragment?.let { "#$it" } ?: "")
    }

    fun load() {
        readPackage(true)
    }

    fun cover(): ByteArray? {
        val path = readPackage(false) ?: return null
        return read(path, 8 shl 20)
    }

    private fun readPackage(readChapters: Boolean): String? {
        var opf = ""
        xml("META-INF/container.xml") {
            if (eventType == XmlPullParser.START_TAG && name == "rootfile" && opf.isEmpty())
                opf = attr("full-path")
        }
        require(opf.isNotEmpty())
        val items = mutableMapOf<String, String>()
        val order = mutableListOf<String>()
        var coverId = ""
        var coverPath: String? = null
        var nav: String? = null
        var ncx = ""
        xml(opf) {
            if (eventType != XmlPullParser.START_TAG) return@xml
            when (name) {
                "meta" -> if (attr("name") == "cover") coverId = attr("content")
                "item" -> {
                    val href = resolve(opf, attr("href")) ?: return@xml
                    val path = URI(href).path
                    items[attr("id")] = href
                    types[path] = attr("media-type")
                    val properties = attr("properties").split(' ')
                    if ("cover-image" in properties) coverPath = path
                    if ("nav" in properties) nav = path
                }
                "spine" -> ncx = attr("toc")
                "itemref" -> order.add(attr("idref"))
            }
        }
        if (!readChapters) {
            val path = coverPath ?: items[coverId]?.let { URI(it).path } ?: return null
            return path.takeIf { types[it]?.startsWith("image/") == true }
        }
        chapters.addAll(order.mapNotNull(items::get))
        require(chapters.isNotEmpty())
        try {
            val toc = nav ?: items[ncx]?.let { URI(it).path } ?: return null
            parseContents(toc, nav == null)
        } catch (_: Exception) {
            // A damaged optional navigation document should not prevent reading the spine.
            contents.clear()
        }
        return null
    }

    private fun parseContents(path: String, ncx: Boolean) {
        var inside = ncx
        var label = false
        var target: String? = null
        val title = StringBuilder()
        val spine = chapters.map { URI(it).path }.toSet()
        fun add() {
            val link = target ?: return
            if (URI(link).path in spine && title.isNotBlank()) contents.add(title.toString().trim() to link)
            target = null
        }
        xml(path) {
            when (eventType) {
                XmlPullParser.START_TAG -> when {
                    name == "nav" -> inside = (0 until attributeCount).any {
                        getAttributeName(it) == "type" && "toc" in getAttributeValue(it).split(' ')
                    }
                    inside && name == (if (ncx) "navLabel" else "a") -> {
                        title.clear()
                        label = true
                        if (!ncx) target = resolve(path, attr("href"))
                    }
                    ncx && name == "content" -> {
                        target = resolve(path, attr("src"))
                        add()
                    }
                }
                XmlPullParser.TEXT -> if (label) title.append(text)
                XmlPullParser.END_TAG -> when (name) {
                    "nav" -> inside = false
                    "navLabel", "a" -> {
                        label = false
                        if (!ncx) add()
                    }
                }
            }
        }
    }
}
