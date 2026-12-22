package me.proton.sync.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The backup settings' two number rows go through LabelFieldRow (2.2.10, B-032): the label above the box and its unit
 * when a word would break between letters beside them. Found with the word-breaks verb on the Note 10+: at font size
 * 1.3 the Greek "Keep the last" broke inside words, at 1.5 also French, as the long unit beside it took the row.
 */
class LabelFieldRowTest {

    private val layout = File("src/main/res/layout/activity_backup_settings.xml").readText()
    private val row = File("src/main/java/me/proton/sync/settings/LabelFieldRow.kt").readText()

    @Test
    fun `both number rows are label-field rows of a label and a box with its unit`() {
        assertEquals(2, Regex("<me\\.proton\\.sync\\.settings\\.LabelFieldRow").findAll(layout).count())
        for ((label, box, unit) in listOf(
            Triple("backup_interval_label", "et_interval_days", "backup_unit_days"),
            Triple("backup_retention_label", "et_retention", "backup_unit_runs"),
        )) {
            val start = layout.indexOf("@string/$label")
            val end = layout.indexOf("</me.proton.sync.settings.LabelFieldRow>", start)
            assertTrue(label, start > 0 && end > start)
            val body = layout.substring(start, end)
            assertTrue(label, body.contains("@+id/$box") && body.contains("@string/$unit"))
            // The label is the row's first child, measured by the row: no weight left from the LinearLayout it was.
            val labelView = layout.substring(layout.lastIndexOf("<TextView", start), start)
            assertFalse(label, labelView.contains("layout_weight"))
        }
        assertFalse(layout.contains("android:layout_weight=\"1\"\n                android:text=\"@string/backup_retention_label\""))
    }

    @Test
    fun `the row decides at each measure, by Android's own break check, and never turns a LinearLayout`() {
        assertTrue(row.contains("stacked = beside <= 0 || breaksInsideWord(label) || breaksInsideWord(field)"))
        // Any break inside a word beside the field puts the label above it: also one at a syllable, now that the labels
        // hyphenate (2.2.10, Widget.SyncForProton.Label), so a row that stacked before still does.
        assertTrue(row.contains("SoftHyphens.insideWord("))
        assertTrue(row.contains(") : ViewGroup(context, attrs) {"))
        assertFalse(row.contains("orientation ="))
    }

    @Test
    fun `the row's label and the unit hyphenate`() {
        for (key in listOf("backup_interval_label", "backup_retention_label", "backup_unit_days", "backup_unit_runs")) {
            val start = layout.lastIndexOf("<TextView", layout.indexOf("@string/$key"))
            val view = layout.substring(start, layout.indexOf("/>", start))
            assertTrue(key, view.contains("style=\"@style/Widget.SyncForProton.Label\""))
        }
    }
}
