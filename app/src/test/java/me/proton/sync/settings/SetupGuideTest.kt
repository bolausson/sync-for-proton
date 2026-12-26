package me.proton.sync.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The setup guide after a new account's sign-in and from "App & data" (B-145, 2.3.3). */
class SetupGuideTest {

    private fun source(path: String) = File("src/main/java/me/proton/sync/$path").readText().replace("\r\n", "\n")

    @Test
    fun `the steps follow each other, and Back leaves the first`() {
        assertEquals(listOf(GuideStep.WHAT, GuideStep.BACKGROUND, GuideStep.APPS), generateSequence(GuideStep.WHAT) { it.next() }.toList())
        assertNull(GuideStep.APPS.next())
        assertNull(GuideStep.WHAT.previous())
        assertEquals(GuideStep.BACKGROUND, GuideStep.APPS.previous())
    }

    @Test
    fun `it switches on what was picked, and never anything off`() {
        assertFalse(GuideChoice("a", "contacts", on = false).switchesOn)
        assertTrue(GuideChoice("a", "contacts", on = false, picked = true).switchesOn)
        assertFalse(GuideChoice("a", "contacts", on = true).switchesOn)
        val code = source("settings/SetupGuideActivity.kt")
        assertFalse(code.contains("setSyncAutomatically"))
        assertEquals(2, Regex("AccountProvisioner\\.enableSyncFor\\(").findAll(code).count())
        // Only from the first step's button: neither Skip nor Back starts anything.
        assertEquals(2, Regex("switchOn\\(\\)").findAll(code).count())
        assertTrue(code.contains("if (step == GuideStep.WHAT) switchOn()"))
    }

    @Test
    fun `a rotation keeps the picks, and an account that syncs meanwhile stays on`() {
        val read = listOf(GuideChoice("a:b", "contacts", on = false), GuideChoice("a:b", "calendar", on = true), GuideChoice("c", "contacts", on = false))
        val picked = GuideChoice.restored(read, listOf("contacts:a:b"))
        assertEquals(listOf(true, true, false), picked.map { it.picked })
        assertEquals(listOf(true, false, false), picked.map { it.switchesOn })
        // The first opening has nothing kept.
        assertEquals(read, GuideChoice.restored(read, null))
    }

    @Test
    fun `it opens after a new account's sign-in only, and again from App and data`() {
        val login = source("account/LoginActivity.kt")
        assertTrue(login.contains("if (isNewAccount) me.proton.sync.settings.SetupGuideActivity.intent(this, displayName)\n            else settingsUnderneath()"))
        // A new account still starts with nothing switched on: the guide's first step is the choice.
        assertTrue(login.contains("requestInitialSync = !isNewAccount,\n            enableSync = false,"))
        val settings = source("settings/SyncSettingsActivity.kt")
        assertTrue(settings.contains("binding.rowSetupGuide.setOnClickListener { startActivity(SetupGuideActivity.intent(this, null).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)) }"))
        // The battery question and the other start-up dialogs do not follow the guide at once.
        assertTrue(settings.contains("batteryDialogShown = if (openedForNewEventHold || signsIn || fromGuide) false else requestBatteryOptimizationIfNeeded()"))
    }

    /** Review of B-145: Skip on the first step left the battery question out, and a rotation after the guide brought it back. */
    @Test
    fun `the settings leave the battery question out only where the guide showed it, and a rotation keeps that`() {
        val guide = source("settings/SetupGuideActivity.kt")
        assertTrue(guide.contains("if (step == GuideStep.BACKGROUND) batterySeen = true"))
        assertTrue(guide.contains(".putExtra(EXTRA_FROM_GUIDE, batterySeen)"))
        assertTrue(guide.contains("outState.putBoolean(KEY_BATTERY_SEEN, batterySeen)"))
        // A settings screen of its own after a sign-in, whose start asks what the guide did not; the old one is not kept under it.
        assertTrue(guide.contains(".addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)\n"))
        val settings = source("settings/SyncSettingsActivity.kt")
        assertTrue(settings.contains("fromGuide = if (savedInstanceState != null) savedInstanceState.getBoolean(KEY_FROM_GUIDE, false)"))
        assertTrue(settings.contains("outState.putBoolean(KEY_FROM_GUIDE, fromGuide && isChangingConfigurations)"))
        // The button under the accounts says "another" again once there is one.
        assertTrue(settings.contains("binding.btnAddAccount.setText(if (accounts.isEmpty()) R.string.btn_sign_in_with_proton else R.string.btn_add_another_account)"))
    }

    /** Review of B-145: the last step told everybody, also who had picked nothing, that the data was on the phone. */
    @Test
    fun `with nothing picked the guide ends, and the last step names only what syncs`() {
        val none = listOf(GuideChoice("a", "contacts", on = false), GuideChoice("a", "calendar", on = false))
        assertFalse(none.goesOn())
        assertTrue(none.map { it.copy(picked = it.type == "calendar") }.goesOn())
        assertTrue(listOf(GuideChoice("a", "contacts", on = true)).goesOn())
        val guide = source("settings/SetupGuideActivity.kt")
        assertTrue(guide.contains("if (!choices.goesOn()) return leave()"))
        for ((card, type) in listOf("guideAppsContacts" to "CONTACTS", "guideAppsCalendar" to "CALENDAR")) {
            assertTrue(guide.contains("binding.$card.visibility = if (shows(SyncPermissions.$type)) View.VISIBLE else View.GONE"))
        }
        // The Proton Calendar app is a matter of the calendar, and nothing shows what Android does not let the app at.
        assertTrue(guide.contains("binding.guideAppsProton.visibility = if (shows(SyncPermissions.CALENDAR)) View.VISIBLE else View.GONE"))
        assertTrue(guide.contains("choices.any { it.on && it.type == type } && SyncPermissions.allowed(this, type)"))
        val english = File("src/main/res/values/strings.xml").readText()
        assertFalse(english.substringAfter("name=\"guide_apps_body\">").substringBefore("</string>").contains("are stored on this phone"))
        // With contacts alone picked, "contacts and events" is wrong.
        assertFalse(english.substringAfter("name=\"guide_apps_body\">").substringBefore("</string>").contains("events"))
        // The settings button is on this very step, so "on the next screen" would send the user on.
        assertFalse(english.substringAfter("name=\"guide_battery_body\">").substringBefore("</string>").contains("next screen"))
    }

    /** Review of B-145: after a rotation a refused permission was asked for again, and a second tap switched on without it. */
    @Test
    fun `Android's permission question comes once, and nothing is switched on while it waits`() {
        val guide = source("settings/SetupGuideActivity.kt")
        assertTrue(guide.contains("outState.putBoolean(KEY_ACCESS_ASKED, accessAsked)"))
        val next = guide.substringAfter("private fun next() {").substringBefore("\n    }")
        assertTrue(next, next.indexOf("if (accessPending) return") in 0 until next.indexOf("switchOn()"))
        assertTrue(guide.contains("if (grantResults.isEmpty()) accessAsked = false else if (step == GuideStep.WHAT) next()"))
    }

    /** Review of B-143: texts of before the pages named "Settings", "this screen" and the account's card. */
    @Test
    fun `texts name the page a setting is on`() {
        for (folder in File("src/main/res").listFiles { f -> f.name == "values" || f.name.startsWith("values-") }!!) {
            val main = File(folder, "strings.xml").takeIf { it.exists() }?.readText() ?: continue
            fun text(file: String, name: String) = file.substringAfter("name=\"$name\">", "").substringBefore("</string>")
            val section = text(main, "sfp_section_app")
            if (section.isEmpty()) continue
            assertTrue(folder.name, text(main, "tz_outdated_body").contains(section))
            val direct = File("src/direct/res/${folder.name}/strings.xml").readText()
            assertTrue(folder.name, text(direct, "spp_subscribe_dialog_message").contains(section))
        }
    }

    /** Release review of 2.3.3: a double tap on "Start syncing" went past the battery step, which then counted as seen. */
    @Test
    fun `a double tap goes one step on`() {
        val guide = source("settings/SetupGuideActivity.kt")
        val next = guide.substringAfter("private fun next() {").substringBefore("\n    }")
        assertTrue(next, next.contains("secondTap.pageChanged()\n        draw()"))
    }

    /** Recheck of 2.3.3: with the permission refused the last step still promised a first sync. */
    @Test
    fun `the last step says what Android does not allow`() {
        val guide = source("settings/SetupGuideActivity.kt")
        assertTrue(guide.contains("binding.textGuideNoAccess.visibility = if (missing.isNotEmpty()) View.VISIBLE else View.GONE"))
        assertTrue(guide.contains("binding.textGuideApps.visibility = if (allowed) View.VISIBLE else View.GONE"))
        assertTrue(guide.contains("val waits = !subscriptionManager.isSyncAllowed() && allowed"))
    }
}
