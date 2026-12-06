package com.twig.app.index

import android.content.Context
import com.twig.app.Connections
import com.twig.core.DirectoryIgnore
import com.twig.core.FsRegistry
import com.twig.core.XFile
import com.twig.fs.local.DirectoryIdentity
import org.json.JSONObject
import java.util.concurrent.CancellationException

data class ScanExclusionConfig(
    val commonEnabled: Boolean = true,
    val commonRules: String = DEFAULT_COMMON,
    val gitignore: Boolean = false,
    val directories: Map<String, String> = emptyMap(),
) {
    companion object {
        const val DEFAULT_COMMON = ".Trash*/\nlost+found/"
    }
}

private val standardStoragePaths = DirectoryIdentity.EMPTY.storageExclusions("/")
private val systemRootRules = (listOf("/proc", "/sys", "/dev") + standardStoragePaths).joinToString("\n") { "$it/" }

/** Global defaults plus source-bound directory text. No rule editor writes to a filesystem. */
object ScanExclusionSettings {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("twig_prefs", Context.MODE_PRIVATE)
    private fun source(ctx: Context, root: XFile): String {
        if (root.scheme == "file") return "file"
        val connection = Connections.ofScheme(root.scheme)
            ?: com.twig.app.ConnectionStore.all(ctx).firstOrNull { Connections.schemeOf(it) == root.scheme }
            ?: return root.scheme
        return FileIndexSource.connection(connection.label()).id
    }
    fun load(ctx: Context, root: XFile): ScanExclusionConfig {
        val p = prefs(ctx)
        val json = runCatching { JSONObject(p.getString("index_rules.${source(ctx, root)}", "{}")!!) }.getOrElse { JSONObject() }
        val directories = json.keys().asSequence().associateWith { json.optString(it) }.toMutableMap()
        if (root.scheme == "file") directories.putIfAbsent("/", systemRootRules)
        return ScanExclusionConfig(p.getBoolean("index_common_enabled", true),
            p.getString("index_common", ScanExclusionConfig.DEFAULT_COMMON)!!,
            gitignore(ctx), directories)
    }
    @Synchronized
    fun saveDirectory(ctx: Context, root: XFile, path: String, text: String) {
        val directories = load(ctx, root).directories
        saveDirectories(ctx, root, directories + (normalize(path) to text))
    }
    private fun saveDirectories(ctx: Context, root: XFile, directories: Map<String, String>) {
        val json = JSONObject()
        directories.forEach { (path, text) ->
            if (text.isNotBlank() || (root.scheme == "file" && path == "/")) json.put(path, text)
        }
        prefs(ctx).edit().putString("index_rules.${source(ctx, root)}", json.toString()).apply()
    }

    fun defaultDirectoryRules(root: XFile): String =
        if (root.scheme == "file" && normalize(root.path) == "/") systemRootRules else ""

    internal fun canExcludeFromParent(directory: XFile): Boolean =
        exclusionPattern(directory.copy(path = directory.parentPath), directory) != null

    @Synchronized
    internal fun excludeFromParent(ctx: Context, directory: XFile) {
        val parent = directory.copy(path = directory.parentPath)
        val pattern = exclusionPattern(parent, directory) ?: return
        val path = normalize(parent.path)
        val directories = load(ctx, parent).directories
        val existing = directories[path].orEmpty()
        if (existing.lineSequence().lastOrNull { it.isNotBlank() } == pattern) return
        val separator = if (existing.isEmpty() || existing.endsWith('\n')) "" else "\n"
        saveDirectories(ctx, parent, directories + (path to (existing + separator + pattern + "\n")))
    }
    fun gitignore(ctx: Context) = prefs(ctx).getBoolean("scan_gitignore", false)
    @Synchronized
    fun saveGlobalRules(ctx: Context, enabled: Boolean, rules: String) {
        prefs(ctx).edit().putBoolean("index_common_enabled", enabled).putString("index_common", rules).apply()
    }
    fun setGitignore(ctx: Context, enabled: Boolean) { prefs(ctx).edit().putBoolean("scan_gitignore", enabled).apply() }
    fun propertiesUseIndex(ctx: Context) = prefs(ctx).getBoolean("index_properties", true)
    fun usageUseIndex(ctx: Context) = prefs(ctx).getBoolean("index_usage", true)
    fun setPropertiesUseIndex(ctx: Context, enabled: Boolean) { prefs(ctx).edit().putBoolean("index_properties", enabled).apply() }
    fun setUsageUseIndex(ctx: Context, enabled: Boolean) { prefs(ctx).edit().putBoolean("index_usage", enabled).apply() }
    fun normalize(path: String) = path.trimEnd('/').ifEmpty { "/" }
    fun exclusionPattern(root: XFile, selected: XFile): String? {
        val parent = normalize(root.path); val child = normalize(selected.path)
        if (root.scheme != selected.scheme || child == parent || !contains(parent, child) || '\n' in child || '\r' in child) return null
        val relative = child.removePrefix(parent.trimEnd('/') + "/")
        val literal = buildString { for (c in relative) { if (c in "\\*?[]#! ") append('\\'); append(c) } }
        return "/$literal/"
    }
    fun contains(parent: String, child: String) = child == parent || child.startsWith(parent.trimEnd('/') + "/")
}

/** Inherited directory-only rules, fed by actual live or indexed listings. */
class ScanExclusions(val root: XFile, private val config: ScanExclusionConfig,
    private val warning: (XFile, Exception) -> Unit = { file, error ->
        android.util.Log.w("twig-index", "Cannot read scan rules: ${file.path}", error)
    },
) {
    private fun hierarchical(file: XFile) = file.scheme == root.scheme && file.path.startsWith('/')
    private fun key(file: XFile) = if (hierarchical(file)) ScanExclusionSettings.normalize(file.path) else file.scheme + "\u0000" + file.path
    private val base = DirectoryIgnore.parse("/", if (config.commonEnabled) config.commonRules else "")
    private val parents = HashMap<String, String>()
    private val paths = HashMap<String, String>().apply { if (!hierarchical(root)) put(key(root), "/") }
    private fun direct(file: XFile) = hierarchical(file) && key(file) !in parents && key(file) !in paths
    private val layers = HashMap<String, DirectoryIgnore>()
    private val omitted = HashSet<String>()
    private var depthBoundary: XFile? = null

    fun recordDepthBoundary(file: XFile, record: () -> Unit) {
        depthBoundary = file
        try {
            record()
        } finally {
            depthBoundary = null
        }
    }

    var localPolicy: com.twig.fs.local.LocalScanPolicy? = null
    val isSystemRoot = root.scheme == "file" && root.path == "/"
    private var detectedStoragePaths: Set<String> = emptySet()
    fun setStoragePaths(paths: Set<String>) {
        detectedStoragePaths = if (isSystemRoot) paths - standardStoragePaths else emptySet()
    }
    private fun rootStoragePath(path: String) = isSystemRoot &&
        (path in standardStoragePaths || path in detectedStoragePaths)
    private fun layerAt(parent: String): DirectoryIgnore? {
        var path = parent
        while (true) {
            layers[path]?.let { return it }
            if (!path.startsWith('/') || path == "/") return null
            path = parentPath(path)
        }
    }
    private fun parentLayer(file: XFile): DirectoryIgnore? = parents[key(file)]?.let(::layerAt)
        ?: if (hierarchical(file)) layerAt(parentPath(ScanExclusionSettings.normalize(file.path))) else null
    private fun inherited(directory: XFile): DirectoryIgnore {
        parentLayer(directory)?.let { return it }
        var rules = base
        config.directories.entries.filter { it.key != directory.path && ScanExclusionSettings.contains(it.key, directory.path) }
            .sortedBy { it.key.length }.forEach { (path, text) -> rules = rules.layer(path, text) }
        return rules
    }
    private fun path(file: XFile) = paths[key(file)] ?: file.path
    private fun decision(file: XFile) = (parentLayer(file) ?: inherited(file)).decision(path(file))
    fun excluded(file: XFile) = file === depthBoundary || !rootStoragePath(path(file)) && decision(file) == true
    fun rootExcluded(file: XFile): Boolean {
        val path = path(file)
        return rootStoragePath(path) && (decision(file) ?: (path in detectedStoragePaths))
    }
    private fun omittedAncestor(file: XFile): Boolean {
        var path = key(file)
        while (true) {
            if (path in omitted) return true
            if (!hierarchical(file) || path == "/") return false
            path = parentPath(path)
        }
    }
    fun omitted(file: XFile): Boolean = key(file) != key(root) &&
        (omittedAncestor(file) || excluded(file) || rootExcluded(file))

    fun listed(directory: XFile, entries: List<XFile>) {
        val directoryKey = key(directory)
        val directoryPath = path(directory)
        for (file in entries) {
            if (!file.isDir) continue
            val rulePath = directoryPath.trimEnd('/') + "/" + file.scanRuleName()
            if (!hierarchical(file) || !direct(directory) || file.parentPath != directory.path.trimEnd('/').ifEmpty { "/" })
                parents[key(file)] = directoryKey
            if (rulePath != file.path) paths[key(file)] = rulePath
        }
        if (directory != root && omitted(directory)) {
            if (!omittedAncestor(directory)) omitted += directoryKey
            // Opaque children cannot derive their parent route from their own identifiers.
            if (!direct(directory)) entries.filter { it.isDir }.forEach { omitted += key(it) }
            return
        }
        val inherited = inherited(directory)
        var rules = inherited
        for (name in if (config.gitignore) listOf(".gitignore", ".twigignore") else listOf(".twigignore")) {
            val file = entries.firstOrNull { !it.isDir && !it.isSymbolicLink && it.scanRuleName() == name } ?: continue
            try {
                val text = FsRegistry.of(file).openInput(file).use { input ->
                    val out = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        require(out.size() + n <= 1024 * 1024) { "Scan rule file exceeds 1 MiB" }
                        out.write(buffer, 0, n)
                    }
                    out.toString("UTF-8")
                }
                rules = rules.layer(directoryPath, text)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                warning(file, e)
            }
        }
        config.directories[ScanExclusionSettings.normalize(directoryPath)]?.let { rules = rules.layer(directoryPath, it) }
        if (directory == root || !direct(directory) || rules !== inherited) layers[directoryKey] = rules
        else layers.remove(directoryKey)
    }
}

internal fun XFile.scanRuleName(): String = if (path.startsWith('/')) path.trimEnd('/').substringAfterLast('/') else name
