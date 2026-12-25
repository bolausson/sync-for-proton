package me.proton.sync.calendar

import android.provider.CalendarContract.Events
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement

/**
 * The phone's event rows on a real SQLite, for the tests that play the app's own selections and writes on them: the columns
 * of the provider's Events table those name, and none of what the provider does by itself. Close it when done.
 */
internal class EventRowsOnSqlite : AutoCloseable {

    private val db: Connection = DriverManager.getConnection("jdbc:sqlite::memory:")

    init {
        val columns = listOf(
            "${Events._ID} INTEGER PRIMARY KEY", "${Events.CALENDAR_ID} INTEGER", "${Events._SYNC_ID} TEXT", "${Events.TITLE} TEXT",
            "${Events.STATUS} INTEGER", "${Events.DIRTY} INTEGER DEFAULT 0", "${Events.DELETED} INTEGER DEFAULT 0", "${Events.DTSTART} INTEGER",
            "${Events.RRULE} TEXT", "${Events.EXDATE} TEXT", "${Events.ORIGINAL_ID} INTEGER", "${Events.ORIGINAL_SYNC_ID} TEXT",
            "${Events.ORIGINAL_INSTANCE_TIME} INTEGER", "${Events.ORIGINAL_ALL_DAY} INTEGER", "${Events.ALL_DAY} INTEGER DEFAULT 0", "${Events.EVENT_TIMEZONE} TEXT", "${GuestExclusions.MARK_COLUMN} TEXT"
        )
        db.createStatement().use { it.execute("CREATE TABLE Events (${columns.joinToString()})") }
    }

    private fun <T> run(sql: String, args: List<Any?>, use: (PreparedStatement) -> T): T =
        db.prepareStatement(sql).use { st -> args.forEachIndexed { i, v -> st.setObject(i + 1, v) }; use(st) }

    fun insert(id: Long, vararg values: Pair<String, Any?>) {
        val all = listOf(Events._ID to id, *values)
        run("INSERT INTO Events (${all.joinToString { it.first }}) VALUES (${all.joinToString { "?" }})", all.map { it.second }) { it.executeUpdate() }
    }

    /** The rows a selection of the app's picks, by id. */
    fun ids(selection: Pair<String, Array<String>>): List<Long> =
        run("SELECT ${Events._ID} FROM Events WHERE ${selection.first} ORDER BY ${Events._ID}", selection.second.toList()) { st ->
            st.executeQuery().use { r -> buildList { while (r.next()) add(r.getLong(1)) } }
        }

    fun delete(selection: Pair<String, Array<String>>): Int = run("DELETE FROM Events WHERE ${selection.first}", selection.second.toList()) { it.executeUpdate() }

    /** Row [id] with [values] written over it, as an update of the app's or a calendar app's does. */
    fun write(id: Long, values: Map<String, Any?>): Int =
        run("UPDATE Events SET ${values.keys.joinToString { "$it = ?" }} WHERE ${Events._ID} = ?", values.values + id) { it.executeUpdate() }

    /** [values] written over the rows a selection of the app's picks, as its provider updates do. */
    fun update(values: Map<String, Any?>, selection: Pair<String, Array<String>>): Int =
        run("UPDATE Events SET ${values.keys.joinToString { "$it = ?" }} WHERE ${selection.first}", values.values + selection.second.toList()) { it.executeUpdate() }

    fun value(id: Long, column: String): String? =
        run("SELECT $column FROM Events WHERE ${Events._ID} = ?", listOf(id)) { st -> st.executeQuery().use { r -> if (r.next()) r.getString(1) else null } }

    /** Every row there is. */
    fun all(): Set<Long> = ids("1 = 1" to emptyArray()).toSet()

    override fun close() = db.close()
}
