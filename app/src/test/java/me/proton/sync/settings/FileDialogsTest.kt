package me.proton.sync.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The system's file and folder dialogs open in one place, which says so on a phone without an app for them (2.2.10): through
 * 2.2.9 "Save log", Import, Export and "Choose folder" ended the app there (ActivityNotFoundException). Read from the sources.
 */
class FileDialogsTest {

    private val sources = File("src").walkTopDown().filter { it.isFile && it.extension == "kt" && !it.path.contains("${File.separator}test${File.separator}") }.toList()

    @Test
    fun `every file and folder dialog opens through it`() {
        // The launchers the system answers with a file or a folder, by the contract each is registered with.
        val register = Regex("va[lr] (\\w+)(?:: [^=]+)?\\s*=\\s*(?:\\w+\\.)?registerForActivityResult\\(\\s*(?:[\\w.]+\\.)?(?:ActivityResultContracts\\.)?(CreateDocument|OpenDocument|OpenDocumentTree|OpenMultipleDocuments|GetContent)\\b")
        val names = sources.flatMap { register.findAll(it.readText()).map { m -> m.groupValues[1] } }.toSet()
        assertTrue("$names", names.size >= 6)
        for (file in sources) {
            val text = file.readText()
            // One handed on (BackupFlowController takes its launcher from the settings screen) keeps "Launcher" in its name.
            for (name in names + "exportLauncher") {
                assertTrue("${file.name}: $name.launch(", !Regex("\\b$name\\.launch\\(").containsMatchIn(text))
            }
        }
    }

    @Test
    fun `a switch whose dialog cannot open goes back to what is so, and no other caller has anything to put back`() {
        // Review finding R13-UI-2: "Save logs to a file" turned on with no folder chosen opens the folder dialog; on a phone
        // without an app for it the message came and the switch stayed on, with nothing saved, until the screen was built
        // again. Through 2.2.9 the launch threw inside the picker's try, whose catch put the switch back; FileDialogs.open
        // catches that itself and returns false.
        val settings = File("src/main/java/me/proton/sync/settings/SyncSettingsActivity.kt").readText().replace("\r\n", "\n")
        val picker = settings.substringAfter("private fun launchLogFolderPicker(").substringBefore("\n    }\n").replace(Regex("\\s+"), " ")
        assertTrue(picker, picker.contains("if (!FileDialogs.open(this, pickLogFolderLauncher, null)) refreshFileLoggingUi()"))
        // Every caller by file and launcher: those that act on the result, and those with nothing that waits on the dialog
        // (a button, an import, an export whose next step only the chosen file starts; the backup screen's switch is set back
        // before its dialog is offered). A new caller has to be put in one of the two.
        val call = Regex("FileDialogs\\.open\\((?:this|activity), (\\w+)")
        val used = ArrayList<String>()
        val ignored = ArrayList<String>()
        for (file in sources) {
            for (line in file.readLines()) {
                for (m in call.findAll(line)) {
                    val before = line.substring(0, m.range.first)
                    val acts = before.contains("if (!") || before.trimStart().startsWith("val opened =")
                    (if (acts) used else ignored).add("${file.name}:${m.groupValues[1]}")
                }
            }
        }
        assertEquals(
            listOf("RecoveryActivity.kt:pickContactsFile", "RecoveryActivity.kt:pickEventsFile", "SyncSettingsActivity.kt:pickLogFolderLauncher"),
            used.sorted()
        )
        assertEquals(
            listOf(
                "BackupFlowController.kt:exportLauncher", "BackupSettingsActivity.kt:pickEncryptedBackupLauncher",
                "BackupSettingsActivity.kt:pickFolderLauncher", "BackupSettingsActivity.kt:pickFolderLauncher",
                "LogViewerActivity.kt:saveLogLauncher", "LoginActivity.kt:importBackupLauncher",
                "SyncSettingsActivity.kt:importBackupLauncher", "SyncSettingsActivity.kt:importBackupLauncher"
            ),
            ignored.sorted()
        )
        val backup = File("src/main/java/me/proton/sync/settings/BackupSettingsActivity.kt").readText().replace(Regex("\\s+"), " ")
        assertTrue(backup, backup.contains("binding.switchBackupEnabled.isChecked = false promptChooseFolderFirst(); return@setOnCheckedChangeListener"))
    }

    @Test
    fun `a phone without an app for it gets a message, not a crash`() {
        val text = File("src/main/java/me/proton/sync/settings/FileDialogs.kt").readText().replace(Regex("\\s+"), " ")
        assertTrue(text, text.contains("= try { launcher.launch(input) true } catch (e: ActivityNotFoundException) {"))
        assertTrue(text, text.contains("AppDialogBuilder.showMessage(activity, R.string.error_no_files_app) false }"))
        assertEquals(1, Regex("\\.launch\\(input\\)").findAll(text).count())
    }
}
