package me.proton.sync.calendar

import java.time.Duration
import java.util.Collections
import java.util.function.IntFunction
import java.util.stream.Collector
import java.util.stream.Collectors

/**
 * What ical4j 4 takes from Java that Android has only since 12 or 13 (B-141). The build replaces the calls in ical4j's classes with these (app/build.gradle.kts,
 * ForOlderAndroid): without them its Recur class did not load on Android 10 to 12, a NoSuchMethodError at every event with a rule or a zone, which no catch of the
 * sync takes. To go when minSdk is 33. tools/api_level_gate.py looks for further ones before each release.
 *
 * Each does what Java's does; the names are Java's. Called from ical4j's bytecode only.
 */
object OlderAndroid {

    /** Collectors.toUnmodifiableList(), since Android 13. */
    @JvmStatic
    fun toUnmodifiableList(): Collector<Any, *, List<Any>> =
        Collectors.collectingAndThen(Collectors.toList<Any>()) { Collections.unmodifiableList(it) }

    /** Collection.toArray(IntFunction), since Android 13. */
    @JvmStatic
    fun toArray(of: Collection<*>, generator: IntFunction<Array<Any?>>): Array<Any?> = (of as java.util.Collection<*>).toArray(generator.apply(0))

    /** Duration.toMinutesPart(), since Android 12. */
    @JvmStatic
    fun toMinutesPart(of: Duration): Int = (of.toMinutes() % 60).toInt()

    /** Duration.toSecondsPart(), since Android 12. */
    @JvmStatic
    fun toSecondsPart(of: Duration): Int = (of.seconds % 60).toInt()
}
