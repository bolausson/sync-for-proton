package me.proton.sync.debug

import android.app.Activity
import android.content.ContentUris
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.provider.ContactsContract
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import me.proton.sync.DebugCommandGate
import me.proton.sync.ProtonSyncApp
import me.proton.sync.SyncLog
import me.proton.sync.backup.PhoneCopyDebug
import me.proton.sync.db.DatabaseEncryption
import me.proton.sync.recovery.DataRecovery
import me.proton.sync.settings.SyncSettingsActivity
import java.io.ByteArrayOutputStream
import kotlin.random.Random

/**
 * Debug builds only: the adb entry point for debug commands (`am start` with a debug_command extra).
 *
 * Declared in the debug manifest with android.permission.DUMP, so only the shell (adb) can start it.
 * User actions are handed to SyncSettingsActivity with a one-time token, which refuses any command
 * without one. Test fixtures the shell cannot set up itself run here directly. No UI of its own.
 */
class DebugCommandActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            val command = intent.getStringExtra("debug_command")
            if (command == "photo_probe") {
                writeNoisePhoto(intent.getLongExtra("raw_id", -1L), intent.getIntExtra("px", 1600))
            } else if (command == "ui_list" || command == "ui_press") {
                // On whatever the app shows, so the settings screen is not brought up for it.
                DebugUi.run(command, intent)
            } else if (command == "data_key") {
                breakDataKey(intent.getStringExtra("mode"), intent.getBooleanExtra("now", false))
            } else if (command == "phone_copy" && DataRecovery.active) {
                // The settings screen, which runs it otherwise, makes room for the recovery screen: here is the state the
                // copy is for, with no database and no session.
                PhoneCopyDebug.run(applicationContext, CoroutineScope(Dispatchers.IO), intent)
            } else {
                startActivity(
                    Intent(this, SyncSettingsActivity::class.java).apply {
                        intent.extras?.let { putExtras(it) }
                        putExtra("debug_token", DebugCommandGate.issue())
                        // Into the app's own task (this activity has none), reusing a running settings screen.
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    }
                )
            }
        }
        finish()
    }

    /**
     * Fixture (2.2.10): from the app's next start on, its data does not open: as if the key of the sync database's passphrase
     * was gone ([mode] "lost"), the Keystore failed to read with it ("silent") and to make another one too ("dead"), or the
     * app lacked the library that opens the database ("incomplete"). So the app starts in its recovery state
     * (recovery.DataRecovery); "off" ends it. The passphrase, its key and the database stay as they are, until "Sign in again"
     * on the recovery screen replaces them, as it does after a real loss (an app without an account does so at its next
     * start, unasked). With "dead" the app's key really goes then, and with it what else it sealed (the backup password).
     * [now]:
     * the app's process ends right away, so that the next start is the next sync, notification button or tap. Here and not
     * in the settings screen, which the recovery screen replaces.
     */
    private fun breakDataKey(mode: String?, now: Boolean) {
        val tag = "DebugCommand"
        if (mode !in listOf("lost", "silent", "dead", "incomplete", "off")) {
            SyncLog.w(tag, "data_key ignored: the mode must be lost, silent, dead, incomplete or off, not '$mode'")
            return
        }
        DatabaseEncryption.setDebugFault(this, mode.takeIf { it != "off" })
        SyncLog.i(
            tag,
            "data_key $mode: the next start " + (if (mode == "off") "opens the database again" else "cannot open the database") +
                "; this one is " + (DataRecovery.reason?.let { "in the recovery state ($it)" } ?: "a normal one") + (if (now) " and ends now" else "")
        )
        if (now) Handler(Looper.getMainLooper()).postDelayed({ Process.killProcess(Process.myPid()) }, 700L)
    }

    /**
     * Fixture: a [px] x [px] noise image as the display photo of one of this app's raw contacts. Noise
     * does not compress, so it gives the largest photo the upload will send, the case that tests how
     * big photos travel. The shell's `content write` cannot do this (the provider serves display photos
     * as asset files only). Written without the sync-adapter flag, so the contact is marked for upload
     * as a user's photo change would be.
     */
    private fun writeNoisePhoto(rawId: Long, px: Int) {
        val tag = "DebugCommand"
        val app = applicationContext
        Thread {
            try {
                val type = app.contentResolver.query(
                    ContentUris.withAppendedId(ContactsContract.RawContacts.CONTENT_URI, rawId),
                    arrayOf(ContactsContract.RawContacts.ACCOUNT_TYPE), null, null, null
                )?.use { if (it.moveToFirst()) it.getString(0) else null }
                if (type != ProtonSyncApp.ACCOUNT_TYPE_ADDRESS_BOOK) {
                    SyncLog.w(tag, "photo_probe ignored: raw contact $rawId is not one of this app's contacts")
                    return@Thread
                }
                val random = Random(rawId)
                val pixels = IntArray(px * px) { 0xFF000000.toInt() or random.nextInt(0x1000000) }
                val bitmap = Bitmap.createBitmap(pixels, px, px, Bitmap.Config.ARGB_8888)
                val bytes = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
                bitmap.recycle()
                val uri = Uri.withAppendedPath(
                    ContentUris.withAppendedId(ContactsContract.RawContacts.CONTENT_URI, rawId),
                    ContactsContract.RawContacts.DisplayPhoto.CONTENT_DIRECTORY
                )
                app.contentResolver.openAssetFileDescriptor(uri, "rw")?.use { afd ->
                    afd.createOutputStream().use { it.write(bytes) }
                }
                SyncLog.i(tag, "photo_probe: wrote a ${px}x$px noise photo (${bytes.size} bytes) to raw contact $rawId")
            } catch (e: Exception) {
                SyncLog.w(tag, "photo_probe failed for raw contact $rawId: ${e.javaClass.simpleName}: ${e.message}")
            }
        }.start()
    }
}
