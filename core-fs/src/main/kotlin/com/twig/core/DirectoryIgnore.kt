package com.twig.core

/** Gitignore-style rules evaluated only for directory traversal. Layers are immutable. */
class DirectoryIgnore private constructor(
    private val parent: DirectoryIgnore?, private val base: String, private val rules: List<Rule>,
) {
    private data class Rule(val pattern: Regex, val exclude: Boolean)

    fun excludes(path: String): Boolean = decision(path) == true

    fun decision(path: String): Boolean? {
        val prefix = base.trimEnd('/') + "/"
        if (!path.startsWith(prefix)) return parent?.decision(path)
        val relative = path.removePrefix(prefix)
        return rules.lastOrNull { it.pattern.matches(relative) }?.exclude ?: parent?.decision(path)
    }

    fun layer(directory: String, text: String) = parse(directory, text, this)

    companion object {
        fun parse(base: String, text: String, parent: DirectoryIgnore? = null): DirectoryIgnore {
            val rules = text.removePrefix("\uFEFF").lineSequence().mapNotNull { raw ->
                val pattern = rulePattern(raw) ?: return@mapNotNull null
                glob(pattern.removePrefix("/"), '/' in pattern)?.let { Rule(it, !raw.startsWith('!')) }
            }.toList()
            return DirectoryIgnore(parent, base.trimEnd('/'), rules)
        }

        /** Returns an exact target relative to the rule layer, when it can be determined from one line. */
        fun anchoredLiteralPath(line: String): String? {
            val pattern = rulePattern(line) ?: return null
            if ('/' !in pattern) return null
            val path = StringBuilder()
            val literal = pattern.removePrefix("/")
            var i = 0
            while (i < literal.length) {
                when (val c = literal[i++]) {
                    '\\' -> path.append(literal.getOrNull(i++) ?: return null)
                    '*', '?', '[' -> return null
                    else -> path.append(c)
                }
            }
            return path.toString()
        }

        private fun rulePattern(raw: String): String? {
            var line = raw.removeSuffix("\r")
            while (line.endsWith(' ')) {
                val before = line.dropLast(1).takeLastWhile { it == '\\' }.length
                if (before % 2 == 1) break
                line = line.dropLast(1)
            }
            if (line.startsWith('#')) return null
            return line.removePrefix("!").removeSuffix("/").takeIf { it.isNotEmpty() }
        }

        private fun glob(pattern: String, anchored: Boolean): Regex? = runCatching {
            val out = StringBuilder(if (anchored) "" else "(?:[^/]+/)*")
            var i = 0
            while (i < pattern.length) {
                when (val c = pattern[i]) {
                    '\\' -> {
                        require(++i < pattern.length)
                        out.append(Regex.escape(pattern[i].toString()))
                    }
                    '*' -> {
                        val start = i
                        while (i + 1 < pattern.length && pattern[i + 1] == '*') i++
                        val double = i > start && (start == 0 || pattern[start - 1] == '/') &&
                            (i + 1 == pattern.length || pattern[i + 1] == '/')
                        if (double && i + 1 < pattern.length) { out.append("(?:[^/]+/)*"); i++ }
                        else out.append(if (double) "[\\s\\S]*" else "[^/]*")
                    }
                    '?' -> out.append("[^/]")
                    '[' -> {
                        var end = i + 1
                        if (end < pattern.length && pattern[end] in "!^") end++
                        if (end < pattern.length && pattern[end] == ']') end++
                        while (end < pattern.length && pattern[end] != ']') end++
                        if (end == pattern.length) out.append("\\[") else {
                            var body = pattern.substring(i + 1, end)
                            if (body.startsWith('!')) body = "^" + body.drop(1)
                            else if (body.startsWith('^')) body = "\\^" + body.drop(1)
                            out.append("(?!/)[").append(body.replace("&&", "\\&\\&")).append(']')
                            i = end
                        }
                    }
                    else -> out.append(Regex.escape(c.toString()))
                }
                i++
            }
            Regex(out.toString())
        }.getOrNull()
    }
}
