package mia.harness

/** A family of models from one company, e.g. claude or gemini: harnesses declare which families they can use. */
data class ModelFamily(val name: String, val models: List<ModelRef>)

/**
 * The models proposed for each family. The list is part of Mia's sources (resources/harnesses/models.txt), kept up
 * to date with new releases like the harness descriptors; it is not a user setting.
 */
class ModelCatalog(text: String = builtIn()) {
    data class Parsed(val families: Map<String, ModelFamily>, val problems: List<String>)

    private val parsed = parse(text)
    val families: Map<String, ModelFamily> get() = parsed.families
    val problems: List<String> get() = parsed.problems

    /** The models of [families], in the order of the families and of the list, without duplicates. */
    fun modelsOf(families: List<String>): List<ModelRef> =
        families.flatMap { this.families[it]?.models.orEmpty() }.distinctBy { it.ident }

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
