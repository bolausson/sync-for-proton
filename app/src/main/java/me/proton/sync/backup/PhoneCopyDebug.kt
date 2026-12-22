package me.proton.sync.backup

import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import me.proton.sync.SyncLog
import java.io.File

/**
 * The phone_copy debug command (2.2.10), reached only from SyncSettingsActivity.handleDebugCommand, which refuses
 * everything in a release build, and in the recovery state, where that screen makes room for the recovery screen, from the
 * debug builds' DebugCommandActivity: what the recovery screen does with PhoneCopyWriter, without its save dialog, so that
 * the files and the numbers can be compared with Proton on a real phone. "contacts" and "events" write phone-copy.vcf and
 * phone-copy.ics into the app's external files/debug/ folder (they hold the account's real contacts and events: pull them,
 * then delete them there), "unsynced" logs what is not on Proton yet, no word does all three. Reads the phone's storage
 * alone and changes nothing in it; logs counts, never a name or a title.
 */
internal object PhoneCopyDebug {
    private const val TAG = "DebugCommand"
    private val PARTS = listOf("contacts", "events", "unsynced")

    fun run(context: Context, scope: CoroutineScope, intent: Intent) {
        val part = intent.getStringExtra("part")
        intent.removeExtra("part")
        if (part != null && part !in PARTS) {
            SyncLog.w(TAG, "phone_copy ignored: give one of ${PARTS.joinToString()}, or nothing for all")
            return
        }
        val writer = PhoneCopyWriter(context)
        scope.launch(Dispatchers.IO) {
            if (part == null || part == "contacts") save(context, writer, PhoneCopyFile.Kind.CONTACTS, "phone-copy.vcf")
            if (part == null || part == "events") save(context, writer, PhoneCopyFile.Kind.EVENTS, "phone-copy.ics")
            if (part == null || part == "unsynced") {
                val unsynced = writer.unsynced()
                SyncLog.i(
                    TAG,
                    "phone_copy unsynced: ${unsynced.contacts ?: "?"} contact(s), ${unsynced.events ?: "?"} event(s)" +
                        (if (unsynced.onlyHere) ", others only here" else "")
                )
            }
        }
    }

    private suspend fun save(context: Context, writer: PhoneCopyWriter, kind: PhoneCopyFile.Kind, name: String) {
        val file = File(context.getExternalFilesDir("debug"), name)
        val started = System.currentTimeMillis()
        try {
            val count = PhoneCopyFile.write(writer, kind, file)
            val tooLarge = PhoneCopySize.tooLargeForProton(file.length(), count.written, kind == PhoneCopyFile.Kind.EVENTS)
            SyncLog.i(
                TAG,
                "phone_copy ${kind.key}: ${count.written} written, ${count.failed} could not be, ${file.length() / 1024} KB" +
                    (if (tooLarge) ", more than Proton takes," else "") + " in ${System.currentTimeMillis() - started} ms -> ${file.absolutePath}"
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SyncLog.w(TAG, "phone_copy ${kind.key} failed: ${e.javaClass.simpleName}")
        }
    }
}
