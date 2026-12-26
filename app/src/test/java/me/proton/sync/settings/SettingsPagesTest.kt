package me.proton.sync.settings

import me.proton.sync.billing.SubscriptionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** The pages over the settings overview, and the counts on it (B-143, 2.3.3). */
class SettingsPagesTest {

    private val anna = "anna@example.com"

    @Test
    fun `Back goes from a page inside an account to the account, then to the overview`() {
        for (kind in listOf(PageKind.CONTACTS, PageKind.CALENDAR, PageKind.EMAILS)) {
            val account = SettingsPage(kind, anna).parent()
            assertEquals(SettingsPage(PageKind.ACCOUNT, anna), account)
            assertNull(account!!.parent())
        }
        assertNull(SettingsPage(PageKind.SUBSCRIPTION).parent())
        assertNull(SettingsPage(PageKind.APP).parent())
    }

    @Test
    fun `an account's page has an account, the app's pages have none`() {
        assertThrows(IllegalArgumentException::class.java) { SettingsPage(PageKind.CONTACTS) }
        assertThrows(IllegalArgumentException::class.java) { SettingsPage(PageKind.APP, anna) }
    }

    @Test
    fun `every page comes back from the saved state, whatever the account is called`() {
        for (kind in PageKind.entries) for (name in listOf(anna, "a|b", "Work, home", "|")) {
            val page = SettingsPage(kind, name.takeIf { kind.ofAccount })
            assertEquals(page, SettingsPage.decode(page.encode()))
        }
        for (other in listOf(null, "", "GONE|x", "APP|x", "ACCOUNT|", "ACCOUNT")) assertNull(other, SettingsPage.decode(other))
    }

    @Test
    fun `a page goes with its account, and follows its new name`() {
        val page = SettingsPage(PageKind.CALENDAR, anna)
        assertEquals(page, SettingsPage.shown(page, listOf("x", anna)))
        assertNull(SettingsPage.shown(page, listOf("x")))
        assertNull(SettingsPage.shown(null, listOf(anna)))
        // Without any account the first-run screen shows, not a page of the app.
        assertNull(SettingsPage.shown(SettingsPage(PageKind.APP), emptyList()))
        assertEquals(SettingsPage(PageKind.APP), SettingsPage.shown(SettingsPage(PageKind.APP), listOf(anna)))
        assertEquals(SettingsPage(PageKind.CALENDAR, "Anna"), page.renamed(anna, "Anna"))
        assertEquals(page, page.renamed("x", "Anna"))
    }

    @Test
    fun `each account counts its own contacts and events, and the total is all of them`() {
        val owners = listOf(AccountCounts.Owner(anna, "$anna (book)"), AccountCounts.Owner("studio", "studio"), AccountCounts.Owner("empty", "empty"))
        val counts = AccountCounts.of(
            contactOwners = List(3) { "$anna (book)" } + List(2) { "studio" } + "gone",
            calendars = mapOf(1L to anna, 2L to anna, 3L to "studio"),
            eventCalendars = listOf(1, 1, 2, 3, 99),
            accounts = owners,
        )
        assertEquals(AccountCounts(3, 3), counts[anna])
        assertEquals(AccountCounts(2, 1), counts["studio"])
        assertEquals(AccountCounts(0, 0), counts["empty"])
        assertEquals(AccountCounts(5, 4), AccountCounts.total(counts.values))
    }

    @Test
    fun `a count the phone does not give stays unknown instead of 0`() {
        val owner = listOf(AccountCounts.Owner(anna, anna))
        assertEquals(AccountCounts(null, 1), AccountCounts.of(null, mapOf(1L to anna), listOf(1L), owner)[anna])
        assertEquals(AccountCounts(1, null), AccountCounts.of(listOf(anna), emptyMap(), null, owner)[anna])
        assertEquals(AccountCounts(null, 3), AccountCounts.total(listOf(AccountCounts(null, 1), AccountCounts(4, 2))))
    }

    @Test
    fun `the subscription card stands on the overview only while it needs the user`() {
        assertFalse(subscriptionNeedsUser(SubscriptionState.Trial(1, "monthly")))
        assertFalse(subscriptionNeedsUser(SubscriptionState.Active(1, "yearly")))
        assertTrue(subscriptionNeedsUser(SubscriptionState.Active(1, "yearly", paymentFailed = true)))
        assertTrue(subscriptionNeedsUser(SubscriptionState.Grace(1, "yearly")))
        assertTrue(subscriptionNeedsUser(SubscriptionState.NoSubscription))
        assertTrue(subscriptionNeedsUser(SubscriptionState.Unknown))
    }

    /** Until 2.3.2 the status said "Everything's synced" while an account had to sign in again and synced nothing. */
    @Test
    fun `the status asks for attention while an account with sync on needs signing in, or its latest sync failed`() {
        fun state(on: Boolean = true, signIn: Boolean = false, synced: Long = 5, failed: Long = 0) =
            AccountState(signInNeeded = signIn, types = listOf(TypeState(on, synced, failed), TypeState(false, 0, 9)))
        assertFalse(needsAttention(listOf(state())))
        assertTrue(needsAttention(listOf(state(), state(signIn = true))))
        assertTrue(needsAttention(listOf(state(failed = 6))))
        // A failure older than the last success is history, and a type that is off neither syncs nor fails.
        assertFalse(needsAttention(listOf(state(failed = 4))))
        assertFalse(needsAttention(listOf(state(on = false, signIn = true, failed = 6))))
    }

    /** Review of B-143: after a rename the status said "0 contacts, 0 events", or left the renamed account out. */
    @Test
    fun `a total waits for every account, and none is not zero`() {
        assertEquals(AccountCounts(null, null), AccountCounts.total(emptyList()))
        assertEquals(AccountCounts(null, null), AccountCounts.total(listOf(AccountCounts(12, 5), null)))
        assertEquals(AccountCounts(null, 94), AccountCounts.total(listOf(AccountCounts(null, 89), AccountCounts(12, 5))))
        assertEquals(AccountCounts(140, 94), AccountCounts.total(listOf(AccountCounts(128, 89), AccountCounts(12, 5))))
        // Counted once the cards stand: the first lines of buildAccountCards have none.
        val build = screen().substringAfter("private fun buildAccountCards() {").substringBefore("\n    }\n")
        assertTrue(build.indexOf("updateHeroStats()") > build.indexOf("renderPage()"))
    }

    /** Review of B-143: the new row started a full re-sync into a running sync, which could put items on Proton twice. */
    @Test
    fun `no full re-sync starts while the account syncs, from any place`() {
        val screen = screen()
        for ((dialog, end) in listOf("private fun showFullResyncDialog(" to "\n    }\n", "private fun showForceResyncAllDialog(" to "\n    }\n")) {
            val body = screen.substringAfter(dialog).substringBefore(end)
            // Before the question, and again on each of its two buttons.
            assertEquals(dialog, 3, Regex("refusesResync\\(").findAll(body).count())
            for (direction in listOf("RemoteToLocal", "LocalToRemote")) {
                val button = body.substringBefore("performFullResync$direction(").substringAfterLast("Button(getString(")
                assertTrue("$dialog $direction", button.contains("if (refusesResync("))
            }
        }
        assertTrue(screen.contains("val resyncEnabled = cardEnabled && !signInNeeded(handle.parentAccount)"))
        assertTrue(screen.contains("handle.binding.rowFullResync.isEnabled = resyncEnabled"))
        // What refuses it: another one being prepared, an account that must sign in again (nothing could come down), a sync.
        val refuses = screen.substringAfter("private fun refusesResync(").substringBefore("\n    }\n")
        for (why in listOf("in fullResyncInFlightAccounts", "signInNeeded(account)", "syncUnderWay(account, abAccount)")) assertTrue(why, refuses.contains(why))
        // Those that must sign in again are left out of a re-sync of all accounts.
        assertTrue(screen.contains("val accounts = all.filterNot(::signInNeeded).ifEmpty { all.toList() }"))
    }

    /** Release review of 2.3.3: the second tap of a double tap on an account pressed the calendar switch of the page that opened. */
    @Test
    fun `the second tap of a double tap presses nothing on the page that opened`() {
        assertTrue(SecondTap.isSecondTap(after = 100, distance = 10f, timeout = 300, slop = 200))
        assertFalse("later", SecondTap.isSecondTap(after = 400, distance = 10f, timeout = 300, slop = 200))
        assertFalse("elsewhere", SecondTap.isSecondTap(after = 100, distance = 500f, timeout = 300, slop = 200))
        val screen = screen()
        for (change in listOf("private fun showPage(", "private fun leavePage(")) {
            assertTrue(change, screen.substringAfter(change).substringBefore("\n    }\n").contains("secondTap.pageChanged()"))
        }
        val guide = java.io.File("src/main/java/me/proton/sync/settings/SetupGuideActivity.kt").readText()
        for (source in listOf(screen, guide)) assertTrue(source.contains("= secondTap.swallows(ev) || super.dispatchTouchEvent(ev)"))
    }

    /** Recheck of 2.3.3: a sync waiting behind another account's was not taken for one, so a full re-sync was offered. */
    @Test
    fun `a sync asked for waits until its type has a result, a minute at the most`() {
        assertTrue(stillAskedFor(asked = 1_000, now = 50_000, lastResult = 0))
        assertFalse("ended", stillAskedFor(asked = 1_000, now = 50_000, lastResult = 20_000))
        assertTrue("an older result", stillAskedFor(asked = 1_000, now = 50_000, lastResult = 900))
        assertFalse("never refused for good", stillAskedFor(asked = 1_000, now = 70_000, lastResult = 0))
        val screen = screen()
        // Every request of the screen's own, each type for itself: "Sync now", one type, and both directions of a re-sync.
        assertEquals(5, Regex("[^n] markUserRequestedSync\\(").findAll(screen).count())
        for (type in listOf("calendar", "contacts")) assertTrue(type, screen.contains("userRequested.remove(handle.parentAccount.name to \"$type\")"))
        assertFalse(screen.contains("ContentResolver.isSyncPending("))
        assertTrue("not into a preparation", screen.contains("val accounts = all.filter { it.name !in fullResyncInFlightAccounts }"))
    }

    @Test
    fun `a type that never synced has no tick`() {
        assertTrue(screen().contains("fun synced(millis: Long, formatIdx: Int) = (if (millis > 0L) \"\\u2713 \" else \"\")"))
    }

    private fun screen() = java.io.File("src/main/java/me/proton/sync/settings/SyncSettingsActivity.kt").readText().replace("\r\n", "\n")
}
