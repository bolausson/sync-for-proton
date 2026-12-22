package me.proton.sync.settings

import android.app.Activity
import android.content.ActivityNotFoundException
import androidx.activity.result.ActivityResultLauncher
import me.proton.sync.R
import me.proton.sync.SyncLog

/**
 * The system's dialogs for a file or a folder (2.2.10). Another app shows them, Android's own Files app on most phones, and on
 * one where it was removed or turned off opening them throws: through 2.2.9 that ended the app at "Save log", at an import, an
 * export and the choice of a backup or log folder. Every such dialog opens here (FileDialogsTest).
 */
internal object FileDialogs {

    private const val TAG = "FileDialogs"

    /** Opens the dialog of [launcher] with [input]; on a phone without one, says so and returns false. */
    fun <I> open(activity: Activity, launcher: ActivityResultLauncher<I>, input: I): Boolean = try {
        launcher.launch(input)
        true
    } catch (e: ActivityNotFoundException) {
        SyncLog.w(TAG, "No app of this phone lets the user choose a file or a folder")
        AppDialogBuilder.showMessage(activity, R.string.error_no_files_app)
        false
    }
}
