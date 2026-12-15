package mia.harness

import java.io.File

/** A family of models from one company, e.g. claude or gemini: harnesses declare which families they can use. */
data class ModelFamily(val name: String, val models: List<ModelRef>)

/**
 * The models proposed for each family, in a plain text file the user keeps up to date by hand (~/.mia/models.txt).
 * It is created from the built-in list the first time; from then on it is the user's and Mia never rewrites it.
 */
class ModelCatalog(val file: File) {
    data class Parsed(val families: Map<String, ModelFamily>, val problems: List<String>)

    /** Creates the file from the built-in list if it does not exist yet. */
    fun ensure() {
        if (file.exists()) return
        file.parentFile?.mkdirs()
        file.writeText(builtIn())
    }

    fun read(): Parsed {
        ensure()
        return parse(file.readText())
    }

    /** The models of [families], in the order of the families and of the file, without duplicates. */
    fun modelsOf(families: List<String>): List<ModelRef> {
        val all = read().families
        return families.flatMap { all[it]?.models.orEmpty() }.distinctBy { it.ident }
    }

    companion object {
        fun builtIn(): String = ModelCatalog::class.java.getResource("/harnesses/models.txt")!!.readText()

        private val header = Regex("""^\[([a-z0-9][a-z0-9-]{0,39})]\s*(\S+)?$""")

        fun parse(text: String): Parsed {
            val families = LinkedHashMap<String, MutableList<ModelRef>>()
            val problems = ArrayList<String>()
            var family: String? = null
            var email: String? = null
            text.lineSequence().forEachIndexed { i, raw ->
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#")) return@forEachIndexed
                val h = header.matchEntire(line)
                if (h != null) {
                    family = h.groupValues[1]
                    email = h.groupValues[2].ifEmpty { null }
                    if (email != null && !ModelRef.valid("x", email!!)) {
                        problems += "line ${i + 1}: '$email' is not an email address"
                        email = null
                    }
                    families.getOrPut(family!!) { ArrayList() }
                    return@forEachIndexed
                }
                val f = family ?: run { problems += "line ${i + 1}: model outside a [family]"; return@forEachIndexed }
                val m = if (line.endsWith(">")) ModelRef.parse(line)
                else email?.let { e -> ModelRef(line, e).takeIf { ModelRef.valid(it.name, it.email) } }
                if (m == null) problems += "line ${i + 1}: '$line' is not a valid model" + if (email == null && !line.endsWith(">")) " (the family has no email: write Name <email>)" else ""
                else families.getValue(f) += m
            }
            return Parsed(families.mapValues { (n, ms) -> ModelFamily(n, ms.distinctBy { it.ident }) }, problems)
        }
    }
}
