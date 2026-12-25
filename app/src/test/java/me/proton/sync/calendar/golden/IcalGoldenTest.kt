package me.proton.sync.calendar.golden

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.URLClassLoader
import java.util.Locale
import java.util.TimeZone
import java.util.function.Supplier

/**
 * The move from ical4j 3.2.14 to 4.x changes nothing the app makes of a calendar (B-141) but what is listed: resources/ical4j/golden-3.2.14.txt holds what
 * 3.2.14 gave for [IcalGoldenCorpus], recorded with this test before the switch, in five time zones and with a Turkish and an Arabic phone. That file is
 * the contract and is never edited or recorded again. resources/ical4j/differences-4.5.2.txt holds every line that is another one with 4.5.2, under a
 * comment that says why.
 *
 * Their form: a case's name after "## ", then "key=value" lines as Berlin and English give them, then "@environment" and only the lines that differ there
 * ("key" alone: not there). What the run gives now goes to build/ical4j-golden.txt in the same form, to compare.
 */
class IcalGoldenTest {

    private val zone = TimeZone.getDefault()
    private val locale = Locale.getDefault()

    @After
    fun restore() {
        TimeZone.setDefault(zone)
        Locale.setDefault(locale)
    }

    private class Environment(val zone: String, val language: String) {
        val name get() = "$zone $language"
    }

    private val environments = listOf(
        Environment("Europe/Berlin", "en-GB"), Environment("America/New_York", "en-US"), Environment("UTC", "en-GB"), Environment("Pacific/Midway", "en-US"), Environment("Asia/Kolkata", "en-IN"),
        Environment("Europe/Berlin", "tr-TR"), Environment("Europe/Berlin", "ar-EG")
    )

    /**
     * ical4j and the app loaded anew: both keep formats and zones of the first language and time zone they see, as on a phone that has had only this one.
     *
     * [android]: as on Android, where java.time.zone.ZoneRulesProvider is hidden. ical4j 4 finds that out by registering its two providers, which ends in a
     * LinkageError there. So it does here: the name of the method they call is changed in their classes to one that does not exist.
     */
    private class Fresh(urls: Array<java.net.URL>, parent: ClassLoader, private val android: Boolean) : URLClassLoader(urls, parent) {
        override fun loadClass(name: String, resolve: Boolean): Class<*> {
            if (OWN.none { name.startsWith(it) }) return super.loadClass(name, resolve)
            return synchronized(this) { findLoadedClass(name) ?: if (android && name in PROVIDERS) withoutProvider(name) else findClass(name) }
        }

        private fun withoutProvider(name: String): Class<*> {
            val code = getResourceAsStream(name.replace('.', '/') + ".class")!!.use { it.readBytes() }.toString(Charsets.ISO_8859_1)
            check("registerProvider" in code) { "$name registers nothing" }
            return code.replace("registerProvider", "notOnAndroid_xyz").toByteArray(Charsets.ISO_8859_1).let { defineClass(name, it, 0, it.size) }
        }

        private companion object {
            val OWN = listOf("net.fortuna.", "me.proton.sync.")
            val PROVIDERS = setOf("net.fortuna.ical4j.model.ZoneRulesProviderImpl", "net.fortuna.ical4j.model.GlobalZoneRules")
        }
    }

    private fun run(environment: Environment, android: Boolean = true): Map<String, Map<String, String>> {
        TimeZone.setDefault(TimeZone.getTimeZone(environment.zone))
        Locale.setDefault(Locale.forLanguageTag(environment.language))
        val urls = System.getProperty("java.class.path").split(File.pathSeparator).map { File(it).toURI().toURL() }.toTypedArray()
        val before = Thread.currentThread().contextClassLoader
        return Fresh(urls, javaClass.classLoader, android).use { loader ->
            Thread.currentThread().contextClassLoader = loader
            try {
                val provider = loader.loadClass("net.fortuna.ical4j.model.ZoneRulesProviderImpl").getMethod("isAvailable").invoke(null)
                assertEquals("ical4j's own zone rules", !android, provider)
                @Suppress("UNCHECKED_CAST")
                (loader.loadClass(IcalGolden::class.java.name).getDeclaredConstructor(Boolean::class.javaPrimitiveType).newInstance(environment === environments.first()) as Supplier<Map<String, Map<String, String>>>).get()
            } finally {
                Thread.currentThread().contextClassLoader = before
            }
        }
    }

    private fun written(results: List<Map<String, Map<String, String>>>): String = buildString {
        for ((case, base) in results.first()) {
            append("## ").append(case).append('\n')
            for ((key, value) in base) append(key).append('=').append(value).append('\n')
            for ((environment, result) in environments.zip(results).drop(1)) {
                val lines = result[case] ?: continue
                val other = (base.keys + lines.keys).filter { base[it] != lines[it] }
                if (other.isEmpty()) continue
                append('@').append(environment.name).append('\n')
                for (key in other) append(key).append(lines[key]?.let { "=$it" }.orEmpty()).append('\n')
            }
        }
    }

    /** A file read back: case, "environment: key", value. */
    private fun read(text: String): Map<String, LinkedHashMap<String, String>> {
        val out = LinkedHashMap<String, LinkedHashMap<String, String>>()
        var lines = LinkedHashMap<String, String>()
        var environment = environments.first().name
        for (line in text.split('\n')) when {
            line.startsWith("## ") -> { lines = out.getOrPut(line.substring(3)) { LinkedHashMap() }; environment = environments.first().name }
            line.startsWith("@") -> environment = line.substring(1)
            line.isNotEmpty() && !line.startsWith("// ") -> lines["$environment: ${line.substringBefore('=')}"] = line.substringAfter('=', GONE)
        }
        return out
    }

    private fun resource(name: String) = javaClass.classLoader!!.getResourceAsStream("ical4j/$name")!!.use { it.readBytes().toString(Charsets.UTF_8) }

    @Test
    fun `the app makes of every calendar what it made with 3_2_14, but for the listed differences`() {
        val text = written(environments.map { run(it) })
        File("build").mkdirs()
        File("build/ical4j-golden.txt").writeText(text)
        val now = read(text)
        val then = read(resource("golden-3.2.14.txt"))
        assertEquals("the cases", then.keys, now.keys)
        val listed = read(resource("differences-4.5.2.txt"))
        for ((case, lines) in listed) for ((key, value) in lines) {
            assertNotEquals("$case, $key is no difference", then.getValue(case)[key] ?: SAME, value)
            if (value == SAME || value == NOT_THERE) then.getValue(case).remove(key) else then.getValue(case)[key] = value
        }
        val different = then.flatMap { (case, lines) ->
            val other = now.getValue(case)
            (lines.keys + other.keys).filter { lines[it] != other[it] && !(case in UNSETTLED && it.endsWith("cancelled rows")) }.map { "$case\n  $it\n    was ${lines[it]}\n    now ${other[it]}" }
        }
        assertTrue("${different.size} differences:\n" + different.take(40).joinToString("\n"), different.isEmpty())
    }

    /** ical4j 4 has two ways to a zone's rules, its own on a JVM and the platform's on Android. The app takes neither. */
    @Test
    fun `it is the same with ical4j's own zone rules, as on a JVM`() {
        assertEquals(run(environments.first()), run(environments.first(), android = false))
    }

    private companion object {
        /** Morocco and Alberta in November 2026: this JVM's zone data says one thing or the other, by its age. */
        val UNSETTLED = setOf("text zone 5", "text zone 15")

        /** A line Berlin has and another environment has not. */
        const val GONE = "(none)"

        /** In the list of differences: a line that was another one than Berlin's and is Berlin's now, and one of Berlin's that is no more. */
        const val SAME = "(as in Berlin)"
        const val NOT_THERE = "(gone)"
    }
}
