package com.twig.app.index

import android.content.Context
import com.twig.app.ConnectionStore
import com.twig.app.Connections
import com.twig.core.DirectoryIgnore
import com.twig.core.FsRegistry
import com.twig.core.XFile
import org.json.JSONObject
import java.util.concurrent.CancellationException

data class ScanExclusionConfig(
    val commonEnabled: Boolean = true,
    val commonRules: String = DEFAULT_COMMON,
    val rootEnabled: Boolean = true,
    val rootRules: String = DEFAULT_ROOT,
    val gitignore: Boolean = false,
    val directories: Map<String, String> = emptyMap(),
) {
    companion object {
        const val DEFAULT_COMMON = ".Trash*/\nlost+found/"
        const val DEFAULT_ROOT = "/proc/\n/sys/\n/dev/\n/data/media/\n/storage/\n/sdcard/\n/mnt/sdcard/\n/mnt/media_rw/\n/mnt/runtime/\n/mnt/user/\n/mnt/installer/\n/mnt/androidwritable/\n/mnt/pass_through/"
    }
}

/** Global defaults plus source-bound directory text. No rule editor writes to a filesystem. */
object ScanExclusionSettings {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("twig_prefs", Context.MODE_PRIVATE)
    private fun source(ctx: Context, root: XFile): String {
        if (root.scheme == "file") return "file"
        val connection = Connections.ofScheme(root.scheme) ?: return root.scheme
        return ConnectionStore.indexBinding(ctx, connection) ?: root.scheme
    }
    fun load(ctx: Context, root: XFile): ScanExclusionConfig {
        val p = prefs(ctx)
        val json = runCatching { JSONObject(p.getString("index_rules.${source(ctx, root)}", "{}")!!) }.getOrElse { JSONObject() }
        val directories = json.keys().asSequence().associateWith { json.optString(it) }
        return ScanExclusionConfig(p.getBoolean("index_common_enabled", true),
            p.getString("index_common", ScanExclusionConfig.DEFAULT_COMMON)!!,
            p.getBoolean("index_root_enabled", true), p.getString("index_root", ScanExclusionConfig.DEFAULT_ROOT)!!,
            gitignore(ctx), directories)
    }
    fun save(ctx: Context, root: XFile, config: ScanExclusionConfig) {
        val json = JSONObject()
        config.directories.filterValues { it.isNotBlank() }.forEach { (path, text) -> json.put(normalize(path), text) }
        prefs(ctx).edit().putBoolean("index_common_enabled", config.commonEnabled).putString("index_common", config.commonRules)
            .putBoolean("index_root_enabled", config.rootEnabled).putString("index_root", config.rootRules)
            .putBoolean("scan_gitignore", config.gitignore).putString("index_rules.${source(ctx, root)}", json.toString()).apply()
    }
    fun saveDirectory(ctx: Context, root: XFile, path: String, text: String) {
        val saved = load(ctx, root)
        save(ctx, root, saved.copy(directories = saved.directories + (normalize(path) to text)))
    }
    fun gitignore(ctx: Context) = prefs(ctx).getBoolean("scan_gitignore", false)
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
class ScanExclusions(val root: XFile, val config: ScanExclusionConfig,
    private val warning: (XFile, Exception) -> Unit = { file, error ->
        android.util.Log.w("twig-index", "Cannot read scan rules: ${file.path}", error)
    },
) {
    private fun key(file: XFile) = file.scheme + "\u0000" + file.path
    private val base = DirectoryIgnore.parse("/", if (config.commonEnabled) config.commonRules else "")
    private val parents = HashMap<String, String>()
    private val paths = hashMapOf(key(root) to root.path.takeIf { it.startsWith('/') }.orEmpty().ifEmpty { "/" })
    private val layers = HashMap<String, DirectoryIgnore>()
    private val omitted = HashSet<String>()
    var localPolicy: com.twig.fs.local.LocalScanPolicy? = null
    val isSystemRoot = root.scheme == "file" && root.path == "/"
    private val rootRules = DirectoryIgnore.parse("/", if (config.rootEnabled && isSystemRoot) config.rootRules else "")
    private var dynamicPaths: Set<String> = emptySet()
    fun rootPaths(paths: Set<String>): Set<String> {
        dynamicPaths = if (isSystemRoot && config.rootEnabled) paths else emptySet()
        return dynamicPaths.filterTo(LinkedHashSet(), ::rootPatternExcludes)
    }
    private fun rootPresetExcludes(path: String) = rootRules.decision(path) ?: (path in dynamicPaths)
    private fun parentLayer(file: XFile): DirectoryIgnore? = parents[key(file)]?.let(layers::get)
        ?: if (file.path.startsWith('/')) layers[key(file.copy(path = file.parentPath))] else null
    private fun inherited(directory: XFile): DirectoryIgnore {
        parentLayer(directory)?.let { return it }
        var rules = base
        config.directories.entries.filter { it.key != directory.path && ScanExclusionSettings.contains(it.key, directory.path) }
            .sortedBy { it.key.length }.forEach { (path, text) -> rules = rules.layer(path, text) }
        return rules
    }
    private fun path(file: XFile) = paths[key(file)] ?: file.path
    private fun decision(file: XFile) = (parentLayer(file) ?: inherited(file)).decision(path(file))
    fun excluded(file: XFile) = decision(file) == true
    fun rootPatternExcludes(path: String) = rootPresetExcludes(path) && base.decision(path) == null
    fun rootExcluded(file: XFile) = decision(file) == null && rootPresetExcludes(path(file))
    fun omitted(file: XFile): Boolean = key(file) != key(root) && (key(file) in omitted || excluded(file) || rootExcluded(file))

    fun listed(directory: XFile, entries: List<XFile>) {
        val directoryKey = key(directory)
        val directoryPath = path(directory)
        for (file in entries) {
            if (!file.isDir) continue
            parents[key(file)] = directoryKey
            paths[key(file)] = directoryPath.trimEnd('/') + "/" + file.scanRuleName()
            if (directory != root && omitted(directory)) omitted += key(file)
        }
        if (directory != root && omitted(directory)) return
        var rules = inherited(directory)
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
        layers[directoryKey] = rules
    }
}

internal fun XFile.scanRuleName(): String = if (path.startsWith('/')) path.trimEnd('/').substringAfterLast('/') else name
