package me.proton.sync.account

import me.proton.sync.api.HumanVerification
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Proton sessions a sign-in screen creates and replaces (2.2.5). The screen holds its attempt itself, in its sign-in
 * tag (HumanVerification.SignInOwner), until the sign-in finishes: SignInSessions has no way into the app's session
 * store (its constructor takes the tag and the revoke and record functions only), and the sign-in's calls take the
 * attempt from the tag (HumanVerificationTest, AccountNameTagTest; HumanVerificationWiringTest pins that the sign-in path
 * never writes to the store). A finished sign-in ends the session the account had stored; an attempt that does not
 * finish is let go and ended. Never the final session. Made-up sessions; what an account stored is a map (read for the
 * session a finish replaces), the revocations a list.
 */
class SignInSessionsTest {

    /** AccountManager: what an account has stored (the final sign-in writes it, never an attempt). */
    private val stored = HashMap<String, AccountSession>()

    private val revoked = mutableListOf<AccountSession>()
    private val records = mutableSetOf<String>()
    private var nextRecord = 0

    /** Whether an end on Proton settles (the record goes) or fails (no network: the record stays for a later try). */
    private var endsSettle = true

    /** The typed names whose key copies an abandoned attempt asked to drop (SignInKeyCopies.drop decides about each). */
    private val forgotten = mutableListOf<String>()

    private fun screen(owner: HumanVerification.SignInOwner = HumanVerification.SignInOwner()) = SignInSessions(
        owner = owner,
        revoke = { session, _, record -> revoked += session; if (record != null && endsSettle) records -= record },
        remember = { "record-${nextRecord++}".also { records += it } },
        unremember = { records -= it },
        forgetKeys = { forgotten += it },
    )

    private fun session(name: String, uid: String, access: String = "access-$uid", mailboxPassword: String? = null) =
        AccountSession(name, accessToken = access, refreshToken = "refresh-$uid", uid = uid, mailboxPassword = mailboxPassword)

    /** An existing, unlocked account [name] with its stored session [uid]. */
    private fun account(name: String, uid: String) = session(name, uid, mailboxPassword = "unlocked").also { stored[name] = it }

    /**
     * What onReauthComplete / onLoginComplete do: read the stored session and record it, store the attempt with its keys,
     * finish.
     */
    private fun finishInto(sessions: SignInSessions, name: String, attempt: AccountSession) {
        val previous = stored[name] // getPersistedSession, read before the final one is stored
        val previousRecord = sessions.recordReplaced(previous)
        val final = attempt.copy(accountName = name, mailboxPassword = "unlocked")
        stored[name] = final
        sessions.finish(final, previous, previousRecord)
    }

    @Test
    fun anAttemptLivesInItsScreensTagAndIsEndedOnceWhenBackedOutOf() {
        // The owner's device test (2026-12-06): a re-authentication backed out of at the second factor left the card
        // saying "authentication required". The attempt (no keys unlocked yet) had been held in the session store under
        // the account's name, and the card read it when the settings screen came back before the attempt was dropped.
        account(A, "old")
        val owner = HumanVerification.SignInOwner()
        val sessions = screen(owner)
        val attempt = session(A, "attempt")
        sessions.hold(attempt)
        assertSame("the sign-in's own calls go out with the attempt", attempt, owner.session)
        assertTrue(sessions.holding)
        assertTrue("nothing ended while it runs", revoked.isEmpty())
        assertEquals("one record for the next start", 1, records.size)
        sessions.abandon("backed out at the second factor")
        assertNull(owner.session)
        assertEquals(listOf("attempt"), revoked.map { it.uid })
        assertTrue(records.isEmpty())
        sessions.abandon("backed out again")
        assertEquals("a second abandon ends nothing more", 1, revoked.size)
    }

    @Test
    fun aFinishedReAuthenticationEndsTheAccountsStoredSessionAndNeverTheNewOne() {
        account(A, "old")
        val owner = HumanVerification.SignInOwner()
        val sessions = screen(owner)
        val attempt = session(A, "new")
        sessions.hold(attempt)
        finishInto(sessions, A, attempt)
        assertEquals(listOf("old"), revoked.map { it.uid })
        assertNull("the screen lets the attempt go", owner.session)
        assertFalse(sessions.holding)
        assertTrue("no record left for the next start", records.isEmpty())
    }

    @Test
    fun aReplacedSessionWhoseEndFailsIsRecordedForTheNextStart() {
        // A re-authentication finishing just as the connection drops: the replaced session's end is tried again at the
        // next start (PendingSessionEnds), as an unfinished attempt's is, instead of staying valid until it expires.
        account(A, "old")
        val sessions = screen()
        val attempt = session(A, "new")
        sessions.hold(attempt)
        endsSettle = false
        finishInto(sessions, A, attempt)
        assertEquals(listOf("old"), revoked.map { it.uid })
        assertEquals("the attempt's record went with the finish; the replaced session's stays", 1, records.size)
    }

    @Test
    fun theReplacedSessionIsRecordedBeforeTheFinalOneIsStored() {
        // A process that ends between the store and the finish leaves the replaced session's end to the next start.
        account(A, "old")
        val sessions = screen()
        sessions.hold(session(A, "new"))
        val previousRecord = sessions.recordReplaced(stored[A])
        assertEquals("the attempt's record and the replaced session's", 2, records.size)
        // The app ends here: the next start ends "old" (no account stores it any more) or drops it (still stored).
        assertTrue(previousRecord != null && previousRecord in records)
        assertTrue("nothing ended yet", revoked.isEmpty())
    }

    @Test
    fun aReplacedSessionThatIsTheFinalOneLeavesNoRecord() {
        val sessions = screen()
        val final = session(A, "same")
        sessions.hold(final)
        val previousRecord = sessions.recordReplaced(final)
        sessions.finish(final, final, previousRecord)
        assertTrue(revoked.isEmpty())
        assertTrue(records.isEmpty())
    }

    @Test
    fun anAttemptCutShortByTheAppEndingIsRecorded() {
        account(A, "old")
        screen().hold(session(A, "attempt"))
        // Android ends the app here: the screen and its tag are gone with the process, the record stays.
        assertEquals("a record for the next start to end the attempt's session", 1, records.size)
        assertTrue(revoked.isEmpty())
    }

    @Test
    fun aFailedEndKeepsTheAttemptsRecordForALaterTry() {
        account(A, "old")
        val sessions = screen()
        sessions.hold(session(A, "attempt"))
        endsSettle = false // no network
        sessions.abandon("closed")
        assertEquals("kept: the next start tries again", 1, records.size)
        endsSettle = true
        val again = screen()
        val next = session(A, "next")
        again.hold(next)
        finishInto(again, A, next)
        assertEquals("a finished attempt's record goes at once; the failed one's stays", 1, records.size)
    }

    @Test
    fun twoScreensForOneAccountEachEndOnlyTheirOwnAttempt() {
        // Screen 1 from Android's Settings, screen 2 from the notification, both past the password.
        account(A, "u1")
        val owner1 = HumanVerification.SignInOwner()
        val owner2 = HumanVerification.SignInOwner()
        val first = screen(owner1)
        val second = screen(owner2)
        first.hold(session(A, "u2"))
        second.hold(session(A, "u3"))
        assertEquals("each screen's calls go out with its own attempt", "u2", owner1.session!!.uid)
        assertEquals("u3", owner2.session!!.uid)
        first.abandon("backed out")
        assertEquals("u3", owner2.session!!.uid)
        second.abandon("backed out")
        assertEquals("never the account's own session", listOf("u2", "u3"), revoked.map { it.uid })
    }

    @Test
    fun twoScreensWhereTheSecondFinishesEndTheAccountsOwnAndTheFirstAttempt() {
        account(A, "u1")
        val owner1 = HumanVerification.SignInOwner()
        val owner2 = HumanVerification.SignInOwner()
        val first = screen(owner1)
        val second = screen(owner2)
        first.hold(session(A, "u2"))
        val attempt = session(A, "u3")
        second.hold(attempt)
        finishInto(second, A, attempt)
        assertEquals("the other screen's attempt is untouched by this finish", "u2", owner1.session!!.uid)
        first.abandon("closed")
        assertEquals(listOf("u1", "u2"), revoked.map { it.uid })
    }

    @Test
    fun aLaterAttemptEndsTheEarlierOne() {
        account(A, "old")
        val owner = HumanVerification.SignInOwner()
        val sessions = screen(owner)
        sessions.hold(session(A, "first"))
        val second = session(A, "second")
        sessions.hold(second)
        assertEquals(listOf("first"), revoked.map { it.uid })
        assertEquals("one record: the earlier one's went with its end", 1, records.size)
        finishInto(sessions, A, second)
        assertEquals(listOf("first", "old"), revoked.map { it.uid })
        assertTrue(records.isEmpty())
    }

    @Test
    fun theSameAttemptHeldAgainKeepsItsOneRecord() {
        val owner = HumanVerification.SignInOwner()
        val sessions = screen(owner)
        sessions.hold(session(A, "attempt", access = "first"))
        sessions.hold(session(A, "attempt", access = "again"))
        assertTrue(revoked.isEmpty())
        assertEquals(1, records.size)
        assertEquals("again", owner.session!!.accessToken)
    }

    @Test
    fun aNewAccountsAbandonedAttemptLeavesNothingBehind() {
        val owner = HumanVerification.SignInOwner()
        val sessions = screen(owner)
        sessions.hold(session(A, "attempt"))
        sessions.abandon("closed")
        assertNull(owner.session)
        assertEquals(listOf("attempt"), revoked.map { it.uid })
    }

    @Test
    fun aNewAccountsFinishedSignInEndsNothing() {
        val owner = HumanVerification.SignInOwner()
        val sessions = screen(owner)
        val attempt = session(A, "new")
        sessions.hold(attempt)
        sessions.finish(attempt, previousOfFinal = null) // onLoginComplete: a new account has no stored session
        assertTrue(revoked.isEmpty())
        assertNull(owner.session)
    }

    @Test
    fun aReAuthenticationIntoAnAccountOfAnotherNameEndsThatAccountsStoredSession() {
        // Typed A, which is account B's sign-in: B's stored session is ended.
        account(B, "b-old")
        val sessions = screen()
        val attempt = session(A, "new")
        sessions.hold(attempt)
        finishInto(sessions, B, attempt)
        assertEquals(listOf("b-old"), revoked.map { it.uid })
    }

    @Test
    fun theFinalSessionIsNeverEndedWhateverIsPassed() {
        val sessions = screen()
        val final = session(A, "same")
        sessions.hold(final)
        sessions.finish(final, previousOfFinal = final)
        sessions.finish(final, previousOfFinal = session(A, ""))
        assertTrue(revoked.isEmpty())
        assertFalse(sessions.holding)
    }

    @Test
    fun anAbandonedAttemptAsksToDropTheKeysItsReadsLeftUnderItsTypedName() {
        // 2.2.10, from the sign-out review: a sign-in abandoned after its keys were read left them in memory under the typed
        // name until the next change of the accounts. SignInKeyCopies.drop then decides (never an account's own keys).
        account(B, "b-old")
        val sessions = screen()
        sessions.hold(session("bare-name", "attempt"))
        sessions.abandon("closed")
        assertEquals(listOf("bare-name"), forgotten)
        sessions.abandon("closed again")
        assertEquals("nothing held, nothing asked", listOf("bare-name"), forgotten)
        // A later attempt on the same screen lets the earlier one go, with its copy, before its own key reads.
        val again = screen()
        again.hold(session("first-name", "first"))
        again.hold(session("second-name", "second"))
        assertEquals(listOf("bare-name", "first-name"), forgotten)
        // The same attempt held again is no abandon.
        again.hold(session("second-name", "second", access = "again"))
        assertEquals(listOf("bare-name", "first-name"), forgotten)
    }

    @Test
    fun aFinishedSignInLeavesItsKeysToTheScreenWhichDropsTheCopyAfterTheStore() {
        // onLoginComplete and onReauthComplete drop a copy themselves once the final session is stored (SignInKeyCopiesTest):
        // the finish itself asks for nothing.
        account(B, "b-old")
        val sessions = screen()
        val attempt = session(A, "new")
        sessions.hold(attempt)
        finishInto(sessions, B, attempt)
        assertTrue(forgotten.isEmpty())
        sessions.abandon("after the finish")
        assertTrue("a finished attempt is no longer held", forgotten.isEmpty())
    }

    @Test
    fun anEndThatThrowsStillDropsTheCopy() {
        val owner = HumanVerification.SignInOwner()
        val sessions = SignInSessions(
            owner = owner,
            revoke = { _, _, _ -> throw IllegalStateException("made-up") },
            forgetKeys = { forgotten += it },
        )
        sessions.hold(session(A, "attempt"))
        val thrown = runCatching { sessions.abandon("closed") }.exceptionOrNull()
        assertTrue(thrown is IllegalStateException)
        assertEquals(listOf(A), forgotten)
        assertNull(owner.session)
    }

    @Test
    fun theScreensTagNeverPrintsTheAttempt() {
        val owner = HumanVerification.SignInOwner()
        owner.hold(session(A, "secret-uid", access = "secret-token"))
        assertEquals("SignInOwner", owner.toString())
    }

    companion object {
        private const val A = "a@example.com"
        private const val B = "work"
    }
}
