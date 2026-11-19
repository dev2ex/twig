package com.twig.fs.local

/** Shared for the entire traversal, including privileged/fresh subtree fallbacks. */
data class LocalScanPolicy(val identities: DirectoryIdentity, val excludedPaths: Set<String>)

/** A scan-start mount snapshot. Rewrites identities without per-entry filesystem calls. */
class DirectoryIdentity private constructor(val aliases: Map<String, String>, private val storageViews: Set<String> = emptySet()) {
    private fun alias(path: String): Pair<String, String>? {
        var parent = path
        while (true) {
            aliases[parent]?.let { return parent to it }
            if (parent == "/") return null
            parent = parent.substringBeforeLast('/', "").ifEmpty { "/" }
        }
    }

    /** Whole-device scans leave shared, USB and SD storage to explicit volume scans. */
    fun storageExclusions(root: String): Set<String> {
        if (root != "/") return emptySet()
        val roots = STORAGE_ROUTES + storageViews + storageViews.map(::resolve)
        return roots + aliases.keys.filter { alias -> roots.any { mountContains(it, resolve(alias)) } }
    }

    fun resolve(path: String): String {
        val original = path.trimEnd('/').ifEmpty { "/" }
        if (aliases.isEmpty()) return original
        var rewrite = alias(original) ?: return original
        var result = original
        val seen = HashSet<String>()
        repeat(aliases.size + 1) {
            if (!seen.add(result)) return path
            result = mountJoin(rewrite.second, result.removePrefix(rewrite.first))
            rewrite = alias(result) ?: return result
        }
        return path
    }

    /** Retain one accessible view inside the scan, even if its backing path is outside. */
    internal fun exclusions(root: String, readable: (Set<String>) -> Set<String>): Set<String> {
        val groups = aliases.keys.filter { it != root && mountContains(root, it) }.groupBy(::resolve)
        val candidates = groups.flatMap { (target, entries) -> entries + listOfNotNull(target.takeIf { mountContains(root,it) }) }.toSet()
        val coveringViews = groups.flatMap { (target, entries) ->
            groups.filterKeys { it != target && mountContains(it,target) }.flatMap { (parent, views) ->
                views.map { mountJoin(it,target.removePrefix(parent)) }
            } + entries
        }
        val allowed = try { readable(candidates + coveringViews) } catch (error: Exception) {
            if (error is java.util.concurrent.CancellationException) throw error
            emptySet()
        }
        return buildSet {
            val retained = LinkedHashMap<String,String>()
            for ((target, entries) in groups.entries.sortedBy { it.key.length }) {
                val covered = retained.any { (parent, view) -> mountContains(parent,target) && mountJoin(view,target.removePrefix(parent)) in allowed }
                if (covered) { addAll(entries); continue }
                val preferred = target.takeIf { mountContains(root,it) && it in allowed } ?: entries.filter { it in allowed }
                    .minWithOrNull(compareBy<String> { it.length }.thenBy { it }) ?: continue
                entries.filterTo(this) { it != preferred }
                retained[target] = preferred
            }
        }
    }

    companion object {
        private val STORAGE_ROUTES = setOf("/data/media", "/storage", "/sdcard", "/mnt/sdcard", "/mnt/media_rw",
            "/mnt/runtime", "/mnt/user", "/mnt/installer", "/mnt/androidwritable", "/mnt/pass_through")
        val EMPTY = DirectoryIdentity(emptyMap())

        /** The FUSE bridge needs positive backing-directory identity verification. */
        fun fromMountInfo(lines: List<String>, sameEmulatedBacking: Boolean = false): DirectoryIdentity {
            val mounts = lines.mapNotNull(ScanMount::parse).associateBy { it.path }.values.toList()
            val aliases = LinkedHashMap<String, String>()
            for (mount in mounts) {
                val sameDevice = mounts.filter { it.device == mount.device }
                val bases = sameDevice.filter { it.root == "/" }.ifEmpty { sameDevice.filter { it.root == mount.root } }
                val base = bases.minWithOrNull(compareBy<ScanMount> { '@' in it.path }.thenBy { it.path.length }.thenBy { it.path }) ?: continue
                val target = if (base.root == "/") mountJoin(base.path, mount.root) else base.path
                if (target == mount.path) continue
                val covering = mounts.filter { mountContains(it.path, target) }.maxByOrNull { it.path.length } ?: continue
                if (covering.device != mount.device || mountJoin(covering.root, target.removePrefix(covering.path.trimEnd('/'))) != mount.root) continue
                if (!equivalentNestedMounts(mounts, mount.path, target)) continue
                aliases[mount.path] = target
            }
            if (sameEmulatedBacking && mounts.any { it.path == "/storage/emulated" && it.type == "fuse" } &&
                equivalentNestedMounts(mounts, "/storage/emulated", "/data/media")) {
                aliases["/storage/emulated"] = "/data/media"
            }
            val storageViews = mounts.filter { mount -> STORAGE_ROUTES.any { mountContains(it, mount.path) } ||
                mount.source.startsWith("/dev/block/vold/") }.mapTo(HashSet()) { it.path }
            return DirectoryIdentity(aliases, storageViews)
        }

        /** Neither view may hide a distinct nested device or filesystem root. */
        private fun equivalentNestedMounts(mounts: List<ScanMount>, source: String, target: String): Boolean {
            fun matches(from: String, to: String) = mounts.none { child ->
                if (child.path == from || !mountContains(from, child.path)) false else {
                    val destination = mountJoin(to, child.path.removePrefix(from))
                    val visible = mounts.filter { mountContains(it.path, destination) }.maxByOrNull { it.path.length }
                    visible == null || visible.device != child.device ||
                        mountJoin(visible.root, destination.removePrefix(visible.path.trimEnd('/'))) != child.root
                }
            }
            return matches(source, target) && matches(target, source)
        }
    }
}
