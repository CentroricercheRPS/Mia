package mia.desktop

/**
 * rsync exclusion semantics for the patterns of [mia.sync.SyncFilter.patterns], used in desktop mode where there is
 * no rsync. A pattern without "/" matches a name at any depth, a leading "/" anchors it at the folder's root, a
 * trailing "/" matches folders only, and an excluded folder excludes everything below it.
 */
class ExcludeFilter(patterns: List<String>) {
    private class Rule(val regex: Regex, val dirOnly: Boolean, val anchored: Boolean, val wholePath: Boolean)

    private val rules = patterns.filter { it.isNotBlank() }.map { raw ->
        var p = raw.trim()
        val dirOnly = p.endsWith("/")
        p = p.trimEnd('/')
        val anchored = p.startsWith("/")
        p = p.trimStart('/')
        Rule(toRegex(p), dirOnly, anchored, anchored || p.contains('/') || p.contains("**"))
    }

    /** True when [path] (a file, '/'-separated) or one of its folders is excluded. */
    fun excluded(path: String): Boolean {
        val parts = path.split('/')
        for (i in parts.indices) {
            val sub = parts.subList(0, i + 1).joinToString("/")
            val isDir = i < parts.size - 1
            if (rules.any { matches(it, sub, isDir) }) return true
        }
        return false
    }

    private fun matches(r: Rule, path: String, isDir: Boolean): Boolean {
        if (r.dirOnly && !isDir) return false
        if (!r.wholePath) return r.regex.matches(path.substringAfterLast('/'))
        if (r.anchored) return r.regex.matches(path)
        // unanchored with a "/": matches the end of the path, at a component boundary
        if (r.regex.matches(path)) return true
        var i = path.indexOf('/')
        while (i >= 0) {
            if (r.regex.matches(path.substring(i + 1))) return true
            i = path.indexOf('/', i + 1)
        }
        return false
    }

    companion object {
        fun toRegex(glob: String): Regex {
            val sb = StringBuilder()
            var i = 0
            while (i < glob.length) {
                val c = glob[i]
                when {
                    c == '*' && i + 1 < glob.length && glob[i + 1] == '*' -> { sb.append(".*"); i++ }
                    c == '*' -> sb.append("[^/]*")
                    c == '?' -> sb.append("[^/]")
                    c == '[' -> {
                        val end = glob.indexOf(']', i + 1)
                        if (end < 0) sb.append("\\[") else {
                            var cls = glob.substring(i + 1, end)
                            if (cls.startsWith("!")) cls = "^" + cls.substring(1)
                            sb.append('[').append(cls.replace("\\", "\\\\")).append(']')
                            i = end
                        }
                    }
                    else -> sb.append(Regex.escape(c.toString()))
                }
                i++
            }
            return Regex(sb.toString())
        }
    }
}
