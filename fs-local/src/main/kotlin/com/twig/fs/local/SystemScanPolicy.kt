package com.twig.fs.local

import java.util.concurrent.CancellationException

/** Whole-device scans retain mount entries but omit kernel trees and duplicate mount views. */
internal val SYSTEM_SCAN_SKIPS = setOf("/proc", "/sys", "/dev")

internal fun literalFindPath(path: String) = buildString {
    for (character in path) {
        if (character in "\\*?[]") append('\\')
        append(character)
    }
}

internal fun systemScanSkips(root: String,
    accessible: (Set<String>) -> Set<String> = { it }, mountLines: () -> List<String>,
): Set<String> {
    if (root != "/") return emptySet()
    val mounts = try { mountLines().mapNotNull(ScanMount::parse).associateBy { it.path }.values.toList() }
    catch (error: Exception) {
        if (error is CancellationException) throw error
        return SYSTEM_SCAN_SKIPS
    }
    val skipped = SYSTEM_SCAN_SKIPS.toMutableSet()
    val forced = SYSTEM_SCAN_SKIPS.toMutableSet()
    val aliases = LinkedHashMap<String, String>()
    for (mount in mounts) {
        if (mount.type in KERNEL_FILE_SYSTEMS) { skipped += mount.path; forced += mount.path; continue }
        val sameDevice = mounts.filter { it.device == mount.device }
        val bases = sameDevice.filter { it.root == "/" }.ifEmpty { sameDevice.filter { it.root == mount.root } }
        val base = bases.minWithOrNull(compareBy<ScanMount> { '@' in it.path }.thenBy { it.path.length }.thenBy { it.path }) ?: continue
        val target = if (base.root == "/") mountJoin(base.path, mount.root) else base.path
        if (target == mount.path) continue
        // An overmount can hide the original location. Keep the alias when the
        // corresponding bytes are no longer reachable through the preferred path.
        val covering = mounts.filter { mountContains(it.path, target) }.maxByOrNull { it.path.length } ?: continue
        val targetRoot = mountJoin(covering.root, target.removePrefix(covering.path.trimEnd('/')))
        if (covering.device == mount.device && targetRoot == mount.root) aliases[mount.path] = target
    }
    // Permission boundaries can differ along alias parents. Only discard an
    // alias after its preferred directory is accessible to this scan's identity.
    val readable = try { accessible(aliases.values.toSet()) } catch (error: Exception) {
        if (error is CancellationException) throw error
        emptySet()
    }
    aliases.filterValues { it in readable }.keys.forEach { skipped += it }
    // A bind mount's own files can be duplicated while a disk mounted below it
    // is unique. Do not prune that disk together with its parent alias.
    do {
        val retain = skipped.filter { parent -> parent !in forced && mounts.any { child ->
            child.path != parent && mountContains(parent, child.path) && skipped.none {
                it != parent && mountContains(parent, it) && mountContains(it, child.path)
            }
        } }
        skipped.removeAll(retain.toSet())
    } while (retain.isNotEmpty())
    return skipped.filterTo(LinkedHashSet()) { path -> skipped.none { it != path && mountContains(it, path) } }
}

private val KERNEL_FILE_SYSTEMS = setOf("proc", "sysfs", "devpts", "selinuxfs", "debugfs", "tracefs",
    "securityfs", "configfs", "bpf", "pstore", "fusectl", "cgroup", "cgroup2", "mqueue", "binder", "functionfs")
internal fun mountContains(root: String, path: String) = path == root || path.startsWith(root.trimEnd('/') + "/")
internal fun mountJoin(root: String, suffix: String) = (root.trimEnd('/') + "/" + suffix.trimStart('/')).trimEnd('/').ifEmpty { "/" }

internal data class ScanMount(val device: String, val root: String, val path: String, val type: String, val source: String) {
    companion object {
        fun parse(line: String): ScanMount? {
            val split = line.indexOf(" - ").takeIf { it > 0 } ?: return null
            val fields = line.substring(0, split).split(' ')
            val tail = line.substring(split + 3).split(' ')
            val type = tail.firstOrNull().orEmpty()
            if (fields.size < 6 || type.isEmpty()) return null
            val root = decode(fields[3]); val path = decode(fields[4])
            if (!root.startsWith('/') || !path.startsWith('/')) return null
            return ScanMount(fields[2], root, path, type, tail.getOrNull(1)?.let(::decode).orEmpty())
        }
        private fun decode(value: String) = Regex("""\\(040|011|012|134)""").replace(value) {
            it.groupValues[1].toInt(8).toChar().toString()
        }
    }
}
