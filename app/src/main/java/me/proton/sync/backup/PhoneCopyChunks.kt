package me.proton.sync.backup

import kotlinx.coroutines.CancellationException

/**
 * How both files of the phone's copy (PhoneCopyWriter, 2.2.10) are written: [SIZE] contacts or events at a time, so that
 * a large address book with its photos never sits in memory, and each one for itself, so that a bad one costs no other.
 * Pure, so that it is tested without a phone.
 */
internal object PhoneCopyChunks {

    /** Items read at once: enough to keep the queries few, few enough for their rows to need little memory. */
    const val SIZE = 100

    /** The items [written] to the file, and those that [failed]. */
    class Count(val written: Int, val failed: Int)

    /**
     * Writes [items] to [out] in their order. [read] answers what the phone holds of the items with these ids, one entry
     * each, and [text] one item's text of it. An item costs only itself and is counted when its rows are missing, when
     * they cannot be read (a chunk whose read throws is read again in halves, down to the item that does it), or when no
     * text can be made of them; [failed] then hears its id and why, null for missing rows. What [out] throws ends the
     * copy, since the file is broken then, and so does [alive], asked before each chunk whether to go on.
     */
    fun <I, R> write(
        items: List<I>,
        id: (I) -> Long,
        out: Appendable,
        read: (List<Long>) -> Map<Long, R>,
        text: (I, R) -> String,
        failed: (Long, Exception?) -> Unit,
        alive: () -> Unit = {},
    ): Count {
        var written = 0
        var missed = 0
        for (chunk in items.chunked(SIZE)) {
            alive()
            val refused = HashMap<Long, Exception>()
            val found = found(chunk.map(id), read, refused)
            for (item in chunk) {
                val rows = found[id(item)]
                val one = try {
                    if (rows == null) null else text(item, rows)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    refused[id(item)] = e
                    null
                }
                if (one == null) {
                    missed++
                    failed(id(item), refused[id(item)])
                } else {
                    out.append(one)
                    written++
                }
            }
        }
        return Count(written, missed)
    }

    private fun <R> found(ids: List<Long>, read: (List<Long>) -> Map<Long, R>, refused: MutableMap<Long, Exception>): Map<Long, R> = try {
        read(ids)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        if (ids.size == 1) {
            refused[ids[0]] = e
            emptyMap()
        } else {
            ids.chunked((ids.size + 1) / 2).fold(emptyMap()) { all, half -> all + found(half, read, refused) }
        }
    }
}
