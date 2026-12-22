package me.proton.sync

import java.io.File

/**
 * The app's data classes as their sources declare them, for the scans of [SecretFieldsTest] (credentials and key
 * material) and [PersonalFieldsTest] (personal data, B-117): each one's constructor properties with their types, and
 * the text of its own toString. A data class's generated toString prints every constructor property, so these are what
 * one would give away in a log line, an exception's message or a crash report.
 */
internal object DataClassSources {

    /** One constructor property: its [name] and its declared [type], whitespace collapsed ("List<String>?"). */
    class Property(val name: String, val type: String)

    /** One data class of [file]: its [properties], its [body] as declared and its own toString's text, or null. */
    class DataClass(
        val file: String,
        val name: String,
        val properties: List<Property>,
        val body: String,
        val toStringText: String?,
    ) {
        val label: String get() = "$file: $name"
    }

    /** Every Kotlin file of the main, debug and flavour source sets, as the build compiles them. */
    val files: List<File> by lazy {
        listOf("src/main/java", "src/debug/java", "src/direct/java", "src/play/java").map(::File)
            .filter { it.isDirectory }
            .flatMap { root -> root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
    }

    /** Every data class of [files], local ones and those nested in other declarations included. */
    val dataClasses: List<DataClass> by lazy {
        files.flatMap { file ->
            val text = file.readText().replace("\r\n", "\n")
            DECLARATION.findAll(text).map { m ->
                val open = m.range.last
                val close = closing(text, open)
                check(close > open) { "${file.name}: ${m.groupValues[2]} has no closing parenthesis" }
                val body = bodyAfter(text, close, m.groupValues[1].length)
                DataClass(file.name, m.groupValues[2], parameters(text, open, close), body, toStringOf(body))
            }.toList()
        }
    }

    /**
     * The names of the classes, interfaces and type aliases [files] declare: the app's own types, whose text is theirs to
     * hold (a data class among them is held by the scans itself). An object is left out: it is no property's type, and the
     * name of one (an app's Email object) would hide a library's type of that name.
     */
    val declaredTypes: Set<String> by lazy {
        files.flatMap { file -> TYPE_DECLARATION.findAll(file.readText()).map { it.groupValues[1] }.toList() }.toSet()
    }

    /**
     * Whether [toStringText] prints [property] as it is: anywhere but as its own label ("name="), inside a
     * SecretFields.shown(...) call or as a collection's size ("names.size", "names?.size").
     */
    fun printsRaw(toStringText: String, property: String): Boolean {
        val masked = Regex("""\bshown\(\s*$property\s*\)|\b$property\??\.size\b""")
        val label = Regex("""\b$property=(?!=)""")
        return Regex("""\b$property\b""").containsMatchIn(label.replace(masked.replace(toStringText, ""), ""))
    }

    /** A data class's declaration up to its constructor's '(': annotations (on its line too) and modifiers before it. */
    private val DECLARATION =
        Regex("""(?m)^([ \t]*)(?:@[\w.]+(?:\([^)]*\))?\s+)*(?:[a-z]+ )*data class\s+(\w+)\s*(?:<[^>]*>)?\s*\(""")

    private val TYPE_DECLARATION = Regex("""\b(?:class|interface|typealias)\s+([A-Z]\w*)""")

    private val PARAMETER = Regex("""\b(?:val|var)\s+(\w+)\s*:\s*([\s\S]+)""")

    /**
     * Index of the ')' closing the '(' at [open], past strings, characters and comments; -1 when there is none. Also how
     * LogNamesTest reads a log call whole.
     */
    fun closing(text: String, open: Int): Int {
        var depth = 0
        var i = open
        while (i < text.length) {
            when {
                text.startsWith("//", i) -> i = text.indexOf('\n', i).let { if (it < 0) text.length else it }
                text.startsWith("/*", i) -> i = text.indexOf("*/", i + 2).let { if (it < 0) text.length else it + 2 }
                text.startsWith("\"\"\"", i) -> i = afterRawString(text, i)
                text[i] == '"' -> i = afterString(text, i)
                text[i] == '\'' -> i = afterChar(text, i)
                else -> {
                    if (text[i] == '(') depth++
                    if (text[i] == ')' && --depth == 0) return i
                    i++
                }
            }
        }
        return -1
    }

    /** The index after the raw string that starts at [start]. */
    private fun afterRawString(text: String, start: Int): Int {
        var end = text.indexOf("\"\"\"", start + 3).let { if (it < 0) text.length else it + 3 }
        while (end < text.length && text[end] == '"') end++
        return end
    }

    /** The index after the character literal that starts at [start]. */
    private fun afterChar(text: String, start: Int): Int =
        if (text.getOrNull(start + 1) == '\\') text.indexOf('\'', start + 3) + 1 else start + 3

    /** The index after the string that starts at [start], its templates' own strings included. */
    private fun afterString(text: String, start: Int): Int {
        var i = start + 1
        while (i < text.length) {
            when {
                text[i] == '\\' -> i += 2
                text[i] == '"' -> return i + 1
                text.startsWith("\${", i) -> {
                    var depth = 0
                    while (i < text.length) {
                        if (text[i] == '"') { i = afterString(text, i); continue }
                        if (text[i] == '{') depth++
                        if (text[i] == '}' && --depth == 0) break
                        i++
                    }
                    i++
                }
                else -> i++
            }
        }
        return text.length
    }

    /** The constructor's parameters between [open] and [close], split at their top-level commas, comments left out. */
    private fun parameters(text: String, open: Int, close: Int): List<Property> {
        val parts = ArrayList<String>()
        val current = StringBuilder()
        var depth = 0
        var i = open + 1
        while (i < close) {
            when {
                text.startsWith("//", i) -> i = text.indexOf('\n', i).let { if (it < 0 || it > close) close else it }
                text.startsWith("/*", i) -> i = text.indexOf("*/", i + 2).let { if (it < 0) close else it + 2 }
                text.startsWith("\"\"\"", i) -> afterRawString(text, i).let { current.append(text, i, it); i = it }
                text[i] == '"' -> afterString(text, i).let { current.append(text, i, it); i = it }
                text[i] == '\'' -> afterChar(text, i).let { current.append(text, i, it); i = it }
                else -> {
                    val c = text[i]
                    if (c in "(<[{") depth++
                    if (c in ")]}" || c == '>' && text[i - 1] != '-') depth--
                    if (c == ',' && depth == 0) {
                        parts += current.toString()
                        current.setLength(0)
                    } else {
                        current.append(c)
                    }
                    i++
                }
            }
        }
        if (current.isNotBlank()) parts += current.toString()
        return parts.mapNotNull { part ->
            PARAMETER.find(part)?.let { Property(it.groupValues[1], typeOf(it.groupValues[2])) }
        }
    }

    /** A parameter's type: what follows its ':' up to a default value's top-level '=', whitespace collapsed. */
    private fun typeOf(text: String): String {
        var depth = 0
        var end = text.length
        for ((i, c) in text.withIndex()) {
            if (c in "(<[{") depth++
            if (c in ")]}" || c == '>' && text.getOrNull(i - 1) != '-') depth--
            if (c == '=' && depth == 0) {
                end = i
                break
            }
        }
        return text.substring(0, end).replace(Regex("""\s+"""), " ").trim()
    }

    /** What follows the constructor ending at [close] up to the next declaration as deep as the class: its body. */
    private fun bodyAfter(text: String, close: Int, indent: Int): String {
        val lineEnd = text.indexOf('\n', close).let { if (it < 0) text.length else it }
        val rest = text.substring(lineEnd).lines().drop(1)
        val body = rest.takeWhile { line -> line.isBlank() || line.indentOf() > indent || line.trim().startsWith("}") && line.indentOf() == indent }
        // A body closes at the class's own depth with "}"; anything after it belongs to the next declaration.
        val end = body.indexOfFirst { it.trim().startsWith("}") && it.indentOf() == indent }
        return text.substring(close, lineEnd) + "\n" + (if (end >= 0) body.take(end + 1) else body).joinToString("\n")
    }

    /**
     * The toString [body] declares itself, from "override fun toString()" to the end of its expression or block, or null:
     * one on the line that closes the constructor (a body of one line), else one at the indentation of the body's own
     * members, the least of its lines but the closing braces. A class nested in the body declares its toString deeper, so
     * it never stands in for the body's, whether the body has one or not (review finding F5 of B-117).
     */
    private fun toStringOf(body: String): String? {
        val lines = body.split('\n')
        lines.first().indexOf(TO_STRING).takeIf { it >= 0 }?.let { return lines.first().substring(it) }
        val members = lines.drop(1).filter { it.isNotBlank() && !it.trimStart().startsWith("}") }
        val indent = members.minOfOrNull { it.indentOf() } ?: return null
        val start = lines.indexOfFirst { it.indentOf() == indent && it.trimStart().startsWith("override fun toString()") }
        if (start < 1) return null
        val text = StringBuilder(lines[start].trimStart())
        for (line in lines.drop(start + 1)) {
            if (line.isNotBlank() && line.indentOf() <= indent) break
            text.append('\n').append(line)
        }
        return text.toString()
    }

    private const val TO_STRING = "override fun toString()"

    private fun String.indentOf(): Int = length - trimStart().length
}
