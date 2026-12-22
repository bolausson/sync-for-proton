package me.proton.sync.api

import me.proton.sync.SyncPreferences
import me.proton.sync.backup.BackupSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Human verification wiring (2.2.4) that a JVM test cannot run (Android screens, the sync adapter): who raises the CAPTCHA step for a
 * 9001 after the sign-in, who sends the solved token with which retry, and how a failed sync reports a 9001.
 */
class HumanVerificationWiringTest {

    private fun source(path: String) = File("src/main/java/me/proton/sync/$path").readText().replace("\r\n", "\n")

    private fun utils() = source("SyncUtils.kt")

    /** The body of the function [name] in [text], up to the next top-level member at the same indent. */
    private fun body(text: String, name: String): String {
        val start = text.indexOf("fun $name(")
        assertTrue("fun $name not found", start >= 0)
        val next = Regex("\n    (private |internal |override |@)*(fun|val|var|class|object|companion) ").find(text, start + 10)
        return text.substring(start, next?.range?.first ?: text.length)
    }

    /** The text of [text] between [from] and the first [to] after it. */
    private fun between(text: String, from: String, to: String): String {
        val start = text.indexOf(from)
        assertTrue("$from not found", start >= 0)
        val end = text.indexOf(to, start + from.length)
        assertTrue("$to not found after $from", end >= 0)
        return text.substring(start, end)
    }

    @Test
    fun everySignInCallRaisesTheCaptchaStepFor9001WithTheRequestThatAsked() {
        val srp = source("api/SrpAuthHandler.kt")
        val login = body(srp, "login")
        assertTrue(login.contains("checkForCaptcha(errorBody, authInfoResponse.raw().request)"))
        assertTrue(login.contains("checkForCaptcha(errorBody, authResponse.raw().request)"))
        val keys = body(srp, "fetchAndUnlockUserKeys")
        assertTrue(keys.indexOf("checkForCaptcha(errorBody, userResponse.raw().request)") in 0 until keys.indexOf("User info failed"))
        // A 9001 on the key salts or the addresses used to end in a sign-in without the keys.
        assertTrue(keys.indexOf("checkForCaptcha(errorBody, saltsResponse.raw().request)") in 0 until keys.indexOf("Failed to fetch key salts: HTTP"))
        assertTrue(keys.indexOf("checkForCaptcha(errorBody, addressesResponse.raw().request)") in 0 until keys.indexOf("Failed to fetch addresses: HTTP"))
        // Both sit in a try whose catch-all would swallow the step: it is thrown on first.
        assertEquals(2, Regex("catch \\(e: CaptchaRequiredException\\) \\{\\s*throw e").findAll(keys).count())
        assertTrue(keys.indexOf("catch (e: CaptchaRequiredException)") < keys.indexOf("Failed to fetch key salts, using auth keySalt"))
        assertTrue(keys.lastIndexOf("catch (e: CaptchaRequiredException)") < keys.indexOf("Failed to fetch/unlock address keys"))
        // The retry resumes at the request that asked: what was read before it is kept, not asked again without a token.
        assertTrue(keys.contains("val user = progress.user ?: run {"))
        assertTrue(keys.contains(".also { progress.user = it }"))
        assertTrue(keys.contains("val keptSalts = progress.salts"))
        // Kept only once the salts were read: after their request and its CAPTCHA step, never before.
        val keptAt = keys.indexOf("progress.salts = SaltSelection(keySaltForKey, allSalts, saltSource)")
        assertTrue(keptAt > keys.indexOf("apiClient.getKeySalts(session.accountName, owner)"))
        assertTrue(keptAt > keys.indexOf("catch (e: CaptchaRequiredException)"))
        // A verification Proton refuses (12087) on the retried salts or addresses ends the sign-in, not without the keys.
        assertEquals(2, Regex("ProtonApiError\\.CODE_TOKEN_INVALID").findAll(keys).count())
        for ((asked, warned) in listOf(
            "checkForCaptcha(errorBody, saltsResponse.raw().request)" to "Failed to fetch key salts: HTTP",
            "checkForCaptcha(errorBody, addressesResponse.raw().request)" to "Failed to fetch addresses: HTTP",
        )) {
            val refusedAt = keys.indexOf("ProtonApiError.CODE_TOKEN_INVALID", keys.indexOf(asked))
            assertTrue("$warned: a refused verification ends the sign-in before the fallback", refusedAt in 0 until keys.indexOf(warned))
        }
        assertTrue(keys.contains("throw refused(\"Key salts refused the verification\""))
        assertTrue(keys.contains("throw refused(\"Addresses refused the verification\""))
        val twoFactor = body(srp, "submit2fa")
        assertTrue(twoFactor.indexOf("checkForCaptcha(errorBody, response.raw().request)") in 0 until twoFactor.indexOf("2FA verification failed for"))
        assertTrue(body(srp, "checkForCaptcha").contains("CaptchaRequiredException(token, webUrl, methods, target)"))
    }

    @Test
    fun theSignInScreenRetriesTheStepThatAskedWithItsOwnToken() {
        val login = source("account/LoginActivity.kt")
        val finish = body(login, "finishLogin")
        assertTrue(finish.contains("catch (e: SrpAuthHandler.CaptchaRequiredException)"))
        assertTrue(finish.contains("CaptchaRetry.UserInfo(loginResult, unlockPassword, progress)"))
        assertTrue(finish.contains("srpAuthHandler.fetchAndUnlockUserKeys(loginResult.session, effectivePassword, progress, steps.signInOwner)"))
        assertTrue(finish.indexOf("CaptchaRequiredException") < finish.indexOf("catch (e: Exception)"))
        assertTrue("a finished sign-in drops what is left", finish.contains("dropOwnPendings()"))
        assertTrue(body(login, "submitTwoFactor").contains("CaptchaRetry.TwoFactor("))
        val launch = body(login, "launchCaptcha")
        assertTrue(launch.contains("captchaTarget = e.target"))
        // The methods decide (B-024): the page opens only for a method it completes, embedded (VerificationMethods).
        assertTrue(launch.indexOf("VerificationMethods.decide(methods, e.webUrl, e.token)") in 0 until launch.indexOf("startActivityForResult("))
        assertTrue(launch.contains("intent.putExtra(CaptchaActivity.EXTRA_VERIFY_URL, decision.url)"))
        assertFalse("Proton's WebUrl is never opened as it came", launch.contains("EXTRA_VERIFY_URL, e.webUrl"))
        assertTrue(launch.contains("VerificationMethods.Decision.SessionApprovalOnly ->") && launch.contains("R.string.error_verification_session_approval"))
        assertTrue(launch.contains("VerificationMethods.Decision.Unsupported ->") && launch.contains("R.string.error_verification_unsupported"))
        // An answer another request of this sign-in still waits for is kept: a retry sends each with its own request.
        assertFalse(launch.contains("dropOwnPendings") || launch.contains("clearPendings"))
        // Only what stopped the page goes in brackets; a repeat within this sign-in is said to be one.
        assertTrue(launch.contains("VerificationMethods.blocking(methods, e.webUrl, e.token)"))
        assertTrue(launch.contains("intent.putExtra(CaptchaActivity.EXTRA_AGAIN, steps.ownPendings.isNotEmpty())"))
        // After the password was accepted, a verification the app cannot show starts the sign-in over.
        assertTrue(body(login, "stopVerification").contains("if (retry is CaptchaRetry.SignIn) showError(message) else resetToLogin(message)"))
        assertTrue(
            "a new sign-in starts without an earlier sign-in's answers",
            body(login, "performLogin").contains("if (!afterVerification) dropOwnPendings()"),
        )
        val result = body(login, "onActivityResult")
        // The answer's type is the method the page reported; anything else is a cancel.
        assertTrue(result.contains("VerificationMethods.acceptedTokenType(data?.getStringExtra(CaptchaActivity.RESULT_TOKEN_TYPE))"))
        assertTrue(result.contains("if (resultCode != RESULT_OK || captchaToken == null || tokenType == null) {"))
        // A result for a step this screen no longer knows (Android ended the app while the page was up): the sign-in
        // starts over and says why, before any cancel handling.
        val lost = result.indexOf("if (retry == null || target == null) {")
        assertTrue(lost in 0 until result.indexOf("if (resultCode != RESULT_OK"))
        assertTrue(between(result, "if (retry == null || target == null) {", "return").contains("resetToLogin(getString(R.string.error_signin_interrupted))"))
        assertEquals(3, Regex("HumanVerification\\.solved\\(captchaToken, tokenType, target").findAll(result).count())
        // Each answer bound to the right account: the sign-in's request has none yet (an answer bound to the username
        // would never be sent, and every sign-in verification would come back), the others the account the step works for.
        // And to the request that asked only: no answer goes with a later request (2.2.4 sent a CAPTCHA token twice).
        // The sign-in's own answer is this screen's (its tag on the sign-in calls): never sent with another screen's.
        assertTrue(result.contains("HumanVerification.solved(captchaToken, tokenType, target, accountName = null, owner = steps.signInOwner)"))
        assertTrue(body(login, "performLogin").contains("srpAuthHandler.login(username, password, steps.signInOwner)"))
        val srp = source("api/SrpAuthHandler.kt")
        assertTrue(srp.contains("apiClient.getAuthInfo(owner, ") && srp.contains("apiClient.authenticate(owner, authRequest)"))
        assertTrue(source("api/AuthInterceptor.kt").contains("originalRequest.tag(HumanVerification.SignInOwner::class.java)"))
        // The answers for the steps after the password are this screen's too: a sync of the same account (its own GET
        // addresses, say) never takes one.
        assertTrue(result.contains("HumanVerification.solved(captchaToken, tokenType, target, retry.loginResult.session.accountName, owner = steps.signInOwner)"))
        assertTrue(result.contains("HumanVerification.solved(captchaToken, tokenType, target, retry.accountName, owner = steps.signInOwner)"))
        assertFalse(source("api/HumanVerification.kt").contains("signInAccount"))
        assertTrue(result.contains("performLogin(afterVerification = true)"))
        assertTrue(result.contains("finishLogin(retry.loginResult, retry.unlockPassword, retry.progress)"))
        // After a CAPTCHA at the second factor the token waits for the current code: the old one is not sent again.
        val twoFactorRetry = result.substring(result.indexOf("is CaptchaRetry.TwoFactor -> {"))
        assertTrue(twoFactorRetry.contains("binding.inputTotp.text?.clear()"))
        assertTrue("an instruction, not an error", twoFactorRetry.contains("showInfo(getString(R.string.info_2fa_after_captcha))"))
        assertFalse(twoFactorRetry.contains("submitTwoFactor()"))
        // Every token this screen sets is its own, and only its own is dropped when it closes: a second sign-in screen
        // that only forwards to settings dropped the token another one waited with.
        assertFalse(result.contains("HumanVerification.addPending("))
        val own = body(login, "setPending")
        assertTrue(own.contains("HumanVerification.addPending(solved)") && own.contains("steps.ownPendings += solved"))
        val dropOwn = body(login, "dropOwnPendings")
        assertTrue(dropOwn.contains("HumanVerification.dropPendings(steps.ownPendings)") && dropOwn.contains("steps.ownPendings.clear()"))
        val destroy = body(login, "onDestroy")
        assertFalse(destroy.contains("dropPendings") || destroy.contains("dropOwnPendings"))
        // Dropped where the kept state is discarded, whichever instance finishes the screen (one recreated into forwarding
        // to settings too): onCleared, not onDestroy.
        assertTrue(body(source("account/LoginStepState.kt"), "onCleared").contains("HumanVerification.dropPendings(ownPendings)"))
        assertTrue(source("account/LoginStepState.kt").contains("val ownPendings: MutableList<HumanVerification.Pending> = mutableListOf()"))
        assertTrue(body(login, "showInfo").contains("R.color.sfp_text_secondary"))
        assertTrue("an error is red again after an instruction", body(login, "showError").contains("R.color.sfp_danger"))
        // A verification Proton refuses at the second factor sends the screen back to the sign-in its message asks for.
        val refusedAtCode = between(body(login, "submitTwoFactor"), "e.protonCode == ProtonApiError.CODE_TOKEN_INVALID", "} else {")
        assertTrue(refusedAtCode.contains("resetToLogin(SignInErrors.message(this@LoginActivity, e))"))
        // So does the device limit (10406): a new code cannot help.
        assertTrue(refusedAtCode.contains("e.protonCode == ProtonApiError.CODE_SESSION_LIMIT_REACHED"))
        // A CAPTCHA cancelled after the password was accepted starts over at the sign-in.
        assertTrue(between(result, "if (retry is CaptchaRetry.UserInfo)", "} else {").contains("resetToLogin("))
        assertFalse("the token that went with POST auth/v4 only is gone", login.contains("pendingCaptchaToken"))
        assertFalse(source("api/AuthInterceptor.kt").contains("pendingCaptchaToken"))
    }

    @Test
    fun aRenamedOrRemovedAccountLeavesNoStaleSignInNotification() {
        val app = source("ProtonSyncApp.kt")
        val rename = body(app, "renameParentAccount")
        val movedAt = rename.indexOf("renameAccountInPrefs(oldParent.name, desired)")
        // Whichever "sign in again" notification is up moves to the new name: its reason is remembered while it is up.
        assertTrue(rename.indexOf("SyncPreferences.reLoginReasonKey(desired)") > movedAt)
        // Only while it is actually up: a reason left behind by a notification that went is not posted again.
        val moved = between(rename, "if (reason != null && isReLoginNotificationShowing(this, oldParent.name)) {", "}")
        assertTrue(moved.contains("cancelReLoginNotification(this, oldParent.name)"))
        assertTrue("moved silently, not a new alert", moved.contains("notifyReLoginRequired(this, desired, reason, silent = true)"))
        assertTrue(body(app, "notifyReLoginRequired").contains(".setSilent(silent)"))
        assertTrue(body(app, "notifyReLoginRequired").contains("putString(SyncPreferences.reLoginReasonKey(accountName), reason.name)"))
        assertTrue(body(app, "cancelReLoginNotification").contains(".remove(SyncPreferences.reLoginReasonKey(accountName))"))
        assertTrue(body(app, "cancelReLoginNotification").contains(".remove(SyncPreferences.verificationPostedAtKey(accountName))"))
        assertTrue(body(app, "notifyReLoginRequired").contains("putLong(SyncPreferences.verificationPostedAtKey(accountName), System.currentTimeMillis())"))
        assertTrue(body(app, "isReLoginNotificationShowing").contains("activeNotifications?.any { it.id == id }"))
        assertTrue(SyncPreferences.ACCOUNT_SCOPED_PREFIXES.contains("verification_posted_at_"))
        assertFalse(BackupSettings.isExportable(SyncPreferences.verificationPostedAtKey("a@example.com")))
        assertTrue(SyncPreferences.ACCOUNT_SCOPED_PREFIXES.contains("relogin_reason_"))
        assertFalse(BackupSettings.isExportable(SyncPreferences.reLoginReasonKey("a@example.com")))
        assertEquals("never outside that check", 1, Regex(Regex.escape("cancelReLoginNotification(this, oldParent.name")).findAll(rename).count())
        assertTrue(body(app, "forgetRemovedAccounts").contains("cancelReLoginNotification(this, name)"))
        // A sign-in through the provisioner (an existing account signing in again) clears it all, as a re-authentication.
        val provision = source("backup/AccountProvisioner.kt")
        for (call in listOf("SyncUtils.clearVerificationFailures(context, name)", "me.proton.sync.api.HumanVerification.clear(name)",
            "ProtonSyncApp.cancelReLoginNotification(context, name)")) assertTrue("$call missing from the provisioner", provision.contains(call))
        // A type switched off (on the card or in Android's settings) never runs clean again: its record does not count.
        val has = body(utils(), "hasVerificationFailure")
        assertTrue(has.contains("isTypeSwitchedOn(context, accountName, it)"))
        val on = body(utils(), "isTypeSwitchedOn")
        assertTrue(on.contains("ProtonSyncApp.ACCOUNT_TYPE_ADDRESS_BOOK") && on.contains("SyncConstants.AUTHORITY_CONTACTS"))
        assertTrue(on.contains("ProtonSyncApp.ACCOUNT_TYPE") && on.contains("SyncConstants.AUTHORITY_CALENDAR"))
        // Switched off, a type no longer counts: when it was the only failing one, the verification notification and the
        // pause come down, never another reason's notification (which shares its id).
        val switch = body(source("settings/SyncSettingsActivity.kt"), "setSyncEnabled")
        assertTrue(switch.contains("if (!enabled) SyncUtils.takeDownVerificationIfNoneLeft(this, parentAccountName, \"SyncSettings\")"))
        val takeDown = body(utils(), "takeDownVerificationIfNoneLeft")
        assertTrue(takeDown.indexOf("synchronized(VERIFICATION_LOCK) {") in 0 until takeDown.indexOf("hasVerificationFailure(context, accountName)"))
        assertTrue(takeDown.indexOf("ProtonSyncApp.AuthFailReason.VERIFICATION_REQUIRED.name") in 0 until takeDown.indexOf("clearSyncPause(context, accountName)"))
        assertTrue(takeDown.contains("ProtonSyncApp.cancelReLoginNotification(context, accountName)"))
        // A pause never outlasts its length, and a clock set back never holds a re-post back.
        assertTrue(body(utils(), "isSyncPaused").contains("pauseActive(until, System.currentTimeMillis())"))
        assertTrue(body(utils(), "shouldPostVerificationNotice").contains("repostDue(last, System.currentTimeMillis())"))
    }

    @Test
    fun aSignInClearsTheVerificationStateOfTheAccount() {
        val reauth = body(source("account/LoginActivity.kt"), "onReauthComplete")
        for (call in listOf(
            "SyncUtils.clearSyncPause(this, existingAccountName)",
            "HumanVerification.clear(existingAccountName)",
            "SyncUtils.clearVerificationFailures(this, existingAccountName)",
            "ProtonSyncApp.cancelReLoginNotification(this, existingAccountName)",
        )) {
            assertTrue("$call missing from onReauthComplete", reauth.contains(call))
        }
    }

    @Test
    fun aFailedSyncOfAnAccountProtonAsksToVerifyLeadsToTheSignInScreen() {
        val post = body(source("SyncUtils.kt"), "savePostSyncResult")
        val check = post.indexOf("HumanVerification.isRequired(parentAccountName, sinceMs = syncStartedMs)")
        assertTrue(check >= 0 && check < post.indexOf("isAuthFailure(err)"))
        // Not only a thrown error: the contacts and calendar fetches record a refused call and return (device test, 2.2.4).
        assertTrue(post.contains("val verificationRequired = sessionStillCurrent && (err != null || syncResult.hasError()) &&"))
        // Up to the next branch: a refused session's (2.2.10, B-023), before the thrown errors'.
        val branch = between(post, "if (verificationRequired) {", "} else if (sessionRefused) {")
        assertTrue(post.indexOf("} else if (sessionRefused) {") < post.indexOf("} else if (err != null) {"))
        for (call in listOf(
            "syncResult.stats.numAuthExceptions++",
            "pauseSyncAfterAuthFailure(context, parentAccountName)",
            "SyncNotificationHelper.clearFailure(context, parentAccountName, syncType)",
            "AuthFailReason.VERIFICATION_REQUIRED",
            "noteVerificationFailure(context, parentAccountName, syncType)",
        )) {
            assertTrue("$call missing from the verification branch", branch.contains(call))
        }
        // A hard error only: an IO count left in makes Android retry the run with its user-sync extras, past the pause.
        // Not for a full re-sync's forced run: Android's retry of it carries the force flag and finishes the re-sync.
        val zeroed = branch.indexOf("if (forcedResync == null) syncResult.stats.numIoExceptions = 0")
        assertTrue(zeroed >= 0 && zeroed < branch.indexOf("syncResult.stats.numAuthExceptions++"))
        // Posted when no "sign in again" notification is up, and once it has gone, again at most every 30 minutes:
        // decided on what is showing, never on the records (they outlive a notification that has gone).
        assertTrue(between(branch, "if (shouldPostVerificationNotice(context, parentAccountName)) {", "}").contains("notifyReLoginRequired("))
        val should = body(utils(), "shouldPostVerificationNotice")
        assertTrue(should.indexOf("ProtonSyncApp.isReLoginNotificationShowing(context, accountName)") in 0 until should.indexOf("repostDue(last, System.currentTimeMillis())"))
        assertTrue(body(utils(), "repostDue").contains("SyncPreferences.VERIFICATION_REPOST_MS"))
        assertFalse(should.contains("hasVerificationFailure"))
        // Serialised with a take-down (contacts and calendar end in parallel): record, pause and notification in one block.
        val locked = branch.substring(branch.indexOf("synchronized(VERIFICATION_LOCK) {").also { assertTrue(it >= 0) })
        for (call in listOf("noteVerificationFailure(", "pauseSyncAfterAuthFailure(", "notifyReLoginRequired(")) {
            assertTrue("$call under the lock", locked.contains(call))
        }
        // The record first: a clean run of the other type never takes the notification down between the two.
        assertTrue(branch.indexOf("noteVerificationFailure(context, parentAccountName, syncType)") < branch.indexOf("notifyReLoginRequired("))
        assertTrue(branch.indexOf("noteVerificationFailure(context, parentAccountName, syncType)") < branch.indexOf("pauseSyncAfterAuthFailure("))
        assertTrue(post.contains("verificationRequired -> HumanVerification.SYNC_FAILURE_REASON"))
        assertTrue(post.contains("if (!verificationRequired) SyncNotificationHelper.notifyFailure("))
        val success = between(post, "prefs.edit().putLong(SyncPreferences.lastSyncKey(", "// Says which it was.")
        // Down only once no sync type of the account is left failing for a verification (records stored per type, so a
        // later process knows too). The mark itself ages out: the other type's run alongside may have got a 9001.
        // Not while the account was asked during this clean run (the other type, alongside): the record stays.
        val askedAt = success.indexOf("if (!HumanVerification.isRequired(parentAccountName, sinceMs = syncStartedMs)) {")
        assertTrue(askedAt >= 0 && askedAt < success.indexOf("dropVerificationFailure(context, parentAccountName, syncType, tag)"))
        assertFalse("a clean sync never clears the mark", success.contains("HumanVerification.clear("))
        val clearOne = body(utils(), "clearVerificationFailure")
        assertTrue("taken once", clearOne.indexOf("prefs.edit().remove(key).apply()") in 0 until clearOne.indexOf("return !hasVerificationFailure(context, accountName)"))
        val drop = body(utils(), "dropVerificationFailure")
        assertTrue(drop.indexOf("clearVerificationFailure(context, accountName, syncType)") in 0 until drop.indexOf("return takeDownVerificationIfNoneLeft(context, accountName, tag)"))
        val app = source("ProtonSyncApp.kt")
        assertTrue(app.contains("R.string.notification_verification_title to R.string.notification_verification_message"))
        // A repeat failure updates the notification without another sound or heads-up.
        assertTrue(body(app, "notifyReLoginRequired").contains(".setOnlyAlertOnce(true)"))
    }

    @Test
    fun aFullResyncKeepsAndroidsRetryOfItsForcedRunWhileItsRecordIsOpen() {
        // A verification failure is a hard error only for an ordinary run. A full re-sync's forced run keeps its soft error
        // while the re-sync's record is open (B-092, 2.2.10), so Android's retry of it finishes the job once Proton stops
        // asking, as in 2.2.3; so does the re-authentication's own ordinary sync, and any later sync, under that record.
        // The rules come from the record, entry by entry: no stored marker turns a run into a forced one, and the flag
        // decides no rule in either adapter.
        val of = body(utils(), "forcedResyncOf")
        assertTrue(of.contains("EXTRA_FORCE_REMOTE_TO_LOCAL") && of.contains("EXTRA_FORCE_LOCAL_TO_REMOTE"))
        assertFalse(of.contains("PreferenceManager"))
        for ((adapter, type) in listOf(
            "calendar/CalendarSyncAdapter.kt" to "FullResyncRecord.TYPE_CALENDAR",
            "contacts/ContactsSyncAdapter.kt" to "FullResyncRecord.TYPE_CONTACTS",
        )) {
            val perform = body(source(adapter), "doPerformSync")
            assertTrue(perform.contains("val triggerType = SyncTriggerType.fromExtras(extras)"))
            val atStart = perform.indexOf("val resyncAtStart = FullResyncRuns.idAtStart(context, ")
            assertTrue(adapter, atStart >= 0 && perform.indexOf("$type, TAG)", atStart) > atStart)
            // Read once the preflight let the run go on, before the run itself.
            assertTrue(adapter, atStart > perform.indexOf("is SyncUtils.PreflightResult.Proceed -> pf.session.uid"))
            assertTrue(adapter, atStart < perform.indexOf("val err = SyncUtils.runUninterruptible {"))
            assertTrue(perform.contains("val forcedResync = if (resyncAtStart != null) SyncUtils.forcedResyncOf(extras) else null"))
            assertTrue(perform.contains("forcedResync = forcedResync,"))
            assertTrue(perform.contains("resyncRecordId = resyncAtStart,"))
            assertFalse(adapter, source(adapter).contains("SyncTriggerType.ManualForce"))
            assertFalse(adapter, source(adapter).contains("clearDirtyAfterForcedDownload"))
        }
        for (gone in listOf("markForcedResyncRequested", "forcedResyncRequested", "settleForcedResync", "forcedResyncPendingKey")) {
            for (file in listOf("SyncUtils.kt", "SyncPreferences.kt", "SyncScheduling.kt", "account/LoginActivity.kt", "settings/SyncSettingsActivity.kt")) {
                assertFalse("$gone in $file", source(file).contains(gone))
            }
        }
        // The re-authentication still asks for an ordinary sync, never the forced one: the record finishes the job.
        val reauth = body(source("account/LoginActivity.kt"), "onReauthComplete")
        assertTrue(reauth.contains("val syncExtras = SyncScheduling.userSyncExtras(this, existingAccountName)"))
        assertFalse(reauth.contains("forcedResyncExtras") || reauth.contains("EXTRA_FORCE_"))
        // A clean run ends the record it started under, in the success branch only, by its id.
        val post = body(utils(), "savePostSyncResult")
        val success = between(post, "prefs.edit().putLong(SyncPreferences.lastSyncKey(", "// Says which it was.")
        assertTrue(success.contains("FullResyncRuns.endAfterCleanRun(context, parentAccountName, syncType, resyncRecordId, syncStartedMs, tag, resyncPreparedLeft)"))
        assertEquals(1, Regex("FullResyncRuns\\.endAfterCleanRun\\(").findAll(post).count())
    }

    @Test
    fun theProgressNotificationIsDecidedUnderItsLock() {
        // Both sync types refused at once (Proton asking on every call) end within a millisecond: a post made outside
        // the lock landed after the take-down and left a "syncing" notification up after both had finished.
        val helper = source("SyncNotificationHelper.kt")
        assertEquals("posted only through refreshProgressNotification", 2, Regex("postProgressNotification\\(").findAll(helper).count())
        assertTrue(body(helper, "refreshProgressNotification").contains("postProgressNotification(context, accountName, active)"))
        for (name in listOf("showOngoing", "clearOngoing", "updateProgress", "cancelOngoingForAccount")) {
            val fn = body(helper, name)
            val lock = fn.indexOf("synchronized(activeSyncLock) {")
            val refresh = fn.indexOf("refreshProgressNotification(context, accountName)")
            assertTrue("$name refreshes under the lock", lock >= 0 && refresh > lock)
            assertFalse("$name posts or cancels only through the refresh", fn.contains(".cancel(progressNotificationId("))
        }
    }

    @Test
    fun theSignInScreenKeepsItsStepThroughARecreation() {
        // Rotation, resize and unfolding: the sign-in and CAPTCHA screens handle them, so nothing is recreated.
        val manifest = File("src/main/AndroidManifest.xml").readText()
        val handled = "android:configChanges=\"orientation|screenSize|smallestScreenSize|screenLayout|keyboard|keyboardHidden|navigation\""
        for (screen in listOf(".account.LoginActivity", ".account.CaptchaActivity")) {
            val entry = manifest.substring(manifest.indexOf("android:name=\"$screen\""), manifest.indexOf(">", manifest.indexOf("android:name=\"$screen\"")))
            assertTrue("$screen handles rotation and resize", entry.contains(handled))
            for (left in listOf("uiMode", "locale", "fontScale", "density")) assertFalse("$screen: $left recreates it", entry.contains(left))
        }
        // The others (dark mode, font size, language) recreate it: its progress lives in a ViewModel and is shown again.
        val state = source("account/LoginStepState.kt")
        assertTrue(state.contains("internal class LoginStepState : ViewModel()"))
        val login = source("account/LoginActivity.kt")
        assertTrue(login.contains("private val steps: LoginStepState by viewModels()"))
        for (field in listOf("pendingLoginResult", "pendingMailboxPasswordResult", "captchaRetry", "captchaTarget")) {
            assertTrue("$field kept in the ViewModel", login.contains("get() = steps.$field") && login.contains("set(value) { steps.$field = value }"))
            assertTrue(state.contains("var $field:"))
        }
        assertTrue(body(login, "onCreate").contains("restoreStep()"))
        val restore = body(login, "restoreStep")
        assertTrue(restore.indexOf("showMailboxPasswordInput()") in 0 until restore.indexOf("show2FAInput()"))
        // Recreated while the second factor was being sent: the request was cancelled, Proton may have taken it, so the
        // screen starts over instead of offering the code step again on a session past its second factor.
        assertTrue(restore.indexOf("steps.secondFactorInFlight ->") in 0 until restore.indexOf("show2FAInput()"))
        assertTrue(restore.contains("resetToLogin(null)"))
        val twoFactor = body(login, "submitTwoFactor")
        assertTrue(twoFactor.indexOf("steps.secondFactorInFlight = true") in 0 until twoFactor.indexOf("srpAuthHandler.submit2fa("))
        assertTrue("left set when a recreation cancelled it", twoFactor.contains("if (isActive) steps.secondFactorInFlight = false"))
        assertTrue(state.contains("var secondFactorInFlight: Boolean = false"))
        assertFalse("never in saved state: the sign-in result holds the password", login.contains("onSaveInstanceState"))
    }

    @Test
    fun bothAdaptersPassTheirStartBeforeAnyRequest() {
        for (adapter in listOf("calendar/CalendarSyncAdapter.kt", "contacts/ContactsSyncAdapter.kt")) {
            val perform = body(source(adapter), "doPerformSync")
            val start = perform.indexOf("val syncStartedMs = System.currentTimeMillis()")
            assertTrue("$adapter: no start", start >= 0)
            assertTrue("$adapter: the start after the preflight's requests", start < perform.indexOf("runSyncPreflight("))
            assertTrue("$adapter: not passed", perform.contains("syncStartedMs = syncStartedMs,"))
        }
    }

    @Test
    fun theVerificationScreenTakesEveryAnswerThePageGivesThroughProtonsContract() {
        val screen = source("account/CaptchaActivity.kt")
        // Proton's contract for an app that holds the page (B-024): an AndroidInterface whose dispatch takes each message.
        assertTrue(screen.contains("webView.addJavascriptInterface(PageBridge(), \"AndroidInterface\")"))
        assertTrue(screen.indexOf("addJavascriptInterface(") < screen.indexOf("webView.loadUrl(shownUrl)"))
        assertTrue(screen.contains("@JavascriptInterface") && screen.contains("fun dispatch(message: String?)"))
        assertTrue(screen.contains("runOnUiThread { onPageMessage(message) }"))
        for (gone in listOf("ProtonCaptcha", "pm_captcha", "evaluateJavascript", "onCaptchaSolved")) {
            assertFalse("$gone is back in CaptchaActivity", screen.contains(gone))
        }
        val handle = body(screen, "onPageMessage")
        // Only while the main frame is the page the screen opened.
        assertTrue(handle.indexOf("VerificationMethods.isVerifyPage(webView?.url, loadedHost)") in 0 until handle.indexOf("VerificationPageMessage.parse(json)"))
        assertTrue(handle.contains("result.putExtra(RESULT_TOKEN_TYPE, message.type)"))
        // Never the answer or Proton's text in the log: an email or SMS answer holds the address or phone number.
        for (line in Regex("SyncLog\\.[a-z]\\(TAG, [^\n]*").findAll(screen).map { it.value }) {
            assertFalse(line, line.contains("message.token") || line.contains("message.text") || line.contains("\$json"))
        }
        // The page in the app's language and theme; the debug fixture never loads Proton's page.
        assertTrue(screen.contains("VerificationMethods.withPageLook("))
        assertTrue(between(screen, "if (fixture) {", "} else {").contains("handler.postDelayed(::playFixtureStep, FIXTURE_STEP_MS)"))
        assertTrue(screen.contains("class CaptchaActivity : AppCompatActivity()"))
        assertTrue(screen.contains("const val RESULT_TOKEN_TYPE = \"token_type\""))
    }

    @Test
    fun theSignInLeavesNoProtonSessionBehind() {
        val login = source("account/LoginActivity.kt")
        // The sign-in's session is held by its screen only (SignInOwner.session): the account's session, in memory and
        // stored, is untouched until it finishes, so nothing else (the settings card, a sync, a backup) ever takes the
        // attempt for the account's own (the owner's device test, 2026-12-06: "authentication required" on the card).
        val perform = body(login, "performLogin")
        assertTrue(perform.contains("holdSession(result.session)"))
        assertFalse(perform.contains("sessionManager.storeSession("))
        assertTrue(body(login, "holdSession").contains("if (sessions != null) sessions.hold(session) else steps.signInOwner.hold(session)"))
        val state = source("account/LoginStepState.kt")
        assertTrue(state.contains("owner = signInOwner,"))
        assertFalse("no attempt is ever written to the account's record", state.contains("storeSession"))
        assertFalse("nor put in the app's session store", state.contains("sessionManager"))
        val store = source("account/AccountSessionManager.kt")
        assertFalse(store.contains("fun holdInMemory(") || store.contains("fun getLatestSession("))
        assertFalse(login.contains("holdInMemory") || login.contains("getLatestSession"))
        // Every call of the sign-in after the password carries its screen, and goes out with the screen's attempt; the
        // interceptor never falls back to the account's session for one.
        assertTrue(body(login, "submitTwoFactor").contains("srpAuthHandler.submit2fa(loginResult.session, totpCode, steps.signInOwner)"))
        val srpCalls = source("api/SrpAuthHandler.kt")
        assertTrue(body(srpCalls, "submit2fa").contains("owner = owner,"))
        for (call in listOf("apiClient.getUser(session.accountName, owner)", "apiClient.getKeySalts(session.accountName, owner)", "apiClient.getAddresses(session.accountName, owner)")) {
            assertTrue(call, body(srpCalls, "fetchAndUnlockUserKeys").contains(call))
        }
        val api = source("api/ProtonApiClient.kt")
        for (fn in listOf("submitTwoFactor", "getUser", "getKeySalts", "getAddresses")) {
            assertTrue("$fn carries the screen", between(api, "suspend fun $fn(", "): Response<").contains("@Tag owner: HumanVerification.SignInOwner? = null"))
        }
        assertTrue(source("api/AuthInterceptor.kt").contains("val session = HumanVerification.sessionOf(signInOwner, accountName, sessionFor)"))
        // A sign-in's own session is never refreshed (a refresh racing the screen letting it go left it valid on Proton
        // with tokens nobody held): its 401 goes to the sign-in, which starts over and ends it.
        val refresh = source("api/TokenRefreshAuthenticator.kt")
        assertTrue(refresh.indexOf("if (response.request.tag(HumanVerification.SignInOwner::class.java) != null) {") in 0 until refresh.indexOf("synchronized(lock)"))
        assertFalse(refresh.contains("updateTokens(latestSession.uid,") || source("api/HumanVerification.kt").contains("fun updateTokens("))
        assertTrue(refresh.contains("val latestSession = sessionManager.getSession(accountName) ?: return null"))
        // An account's session a re-authentication replaced while it was refreshed is ended with its new tokens, not
        // left valid with tokens nobody keeps, and the request goes on with the account's own session (a 401 there read
        // as "sign in again" right after the re-authentication).
        val replaced = between(refresh, "if (!sessionManager.updateTokens(accountName, latestSession.uid, newTokens.accessToken, newTokens.refreshToken)) {", "return retryWithCurrentSession(response, accountName, latestSession.uid)")
        assertTrue(replaced.indexOf("if (!SessionRevoker.endNowBlocking(latestSession.uid, newTokens.accessToken)) {") in 0 until replaced.indexOf("PendingSessionEnds.remember("))
        // A failed refresh too goes on with a session a re-authentication stored meanwhile, rather than failing as expired.
        assertEquals(2, Regex(Regex.escape("return retryWithCurrentSession(response, accountName, latestSession.uid)")).findAll(refresh).count())
        assertTrue(body(refresh, "retryWithCurrentSession").contains("?.takeIf { it.uid != replacedUid && it.uid.isNotEmpty() && it.accessToken.isNotEmpty() } ?: return null"))
        assertTrue(body(source("api/SessionRevoker.kt"), "endNowBlocking").contains("val done = response.isSuccessful || response.code == 401"))
        // The sync preflight's own refresh of a replaced session ends it the same way.
        assertTrue(between(source("SyncUtils.kt"), "val outcome = TokenRefresher.refresh(session.uid, session.refreshToken)", "session = sessionManager.signedInSession(parentAccount.name)").contains("me.proton.sync.api.SessionRevoker.endNowBlocking(session.uid, refreshed.accessToken)"))
        // One lock for every check-then-write of the store, and an unknown session id never counts as replaced.
        val storeText = source("account/AccountSessionManager.kt")
        assertTrue(body(storeText, "storeSession").contains("synchronized(writeLock) {"))
        assertTrue(storeText.contains("fun updateTokens(accountName: String, uid: String, accessToken: String, refreshToken: String): Boolean = synchronized(writeLock) {"))
        assertTrue(storeText.contains("fun clearKeyMaterial(accountName: String, uid: String): Boolean = synchronized(writeLock) {"))
        assertTrue(body(storeText, "isAccountsSession").contains("if (uid.isEmpty()) return@synchronized true"))
        // A sync whose session a re-authentication replaced meanwhile neither pauses the account nor asks it to sign in.
        val post = body(source("SyncUtils.kt"), "savePostSyncResult")
        assertTrue(post.contains("sessionStillCurrent: Boolean = true,"))
        assertTrue(post.contains("val verificationRequired = sessionStillCurrent && (err != null || syncResult.hasError()) &&"))
        assertTrue(post.indexOf("if (isAuthFailure(err) && !sessionStillCurrent) {") in 0 until post.indexOf("pauseSyncAfterAuthFailure(context, parentAccountName)\n                val reason"))
        // And its failure is not recorded either ("session expired, sign in again" right after the sign-in), nor a sync time.
        assertTrue(post.indexOf("if (replacedRun) {") in 0 until post.indexOf("} else if (syncFailed) {"))
        assertTrue(post.contains("val syncFailed = runFailed && sessionStillCurrent"))
        for ((adapter, name) in listOf("calendar/CalendarSyncAdapter.kt" to "account.name", "contacts/ContactsSyncAdapter.kt" to "parentAccountName")) {
            val text = source(adapter)
            assertTrue(adapter, text.contains("is SyncUtils.PreflightResult.Proceed -> pf.session.uid"))
            assertTrue(adapter, text.contains("sessionStillCurrent = sessionManager.isAccountsSession($name, syncSessionUid),"))
        }
        val noToken = between(source("SyncUtils.kt"), "if (session.accessToken.isEmpty()) {", "return PreflightResult.Abort")
        assertTrue(noToken.contains("if (!sessionManager.isAccountsSession(parentAccount.name, session.uid)) {"))
        assertFalse("not paused for a replaced session", noToken.contains("pauseSyncAfterAuthFailure"))
        assertTrue(state.contains("remember = { PendingSessionEnds.remember(appContext, it) }"))
        // A refresh lands only on the copies of the session it refreshed: never a replaced session's tokens next to the
        // account's new session id. It says whether any copy took them (false: nobody keeps that session any more).
        val update = body(source("account/AccountSessionManager.kt"), "updateTokens")
        assertTrue(update.contains("fun updateTokens(accountName: String, uid: String, accessToken: String, refreshToken: String): Boolean"))
        assertTrue(between(update, "sessions.computeIfPresent(accountName) { _, existing ->", "val account").contains("if (existing.uid == uid) {"))
        assertTrue(update.indexOf("if (!storedUid.isNullOrEmpty() && storedUid != uid) return@synchronized taken") in 0 until update.indexOf("accountManager.setAuthToken("))
        assertTrue(source("SyncUtils.kt").contains("sessionManager.updateTokens(parentAccount.name, session.uid, refreshed.accessToken, refreshed.refreshToken)"))
        // The final session is the attempt with its keys (never refreshed, so its tokens are the ones Proton gave it).
        assertTrue(body(login, "onReauthComplete").contains("val updatedSession = session.copy(accountName = existingAccountName)"))
        assertTrue(body(login, "onLoginComplete").contains("val displaySession = session.copy(accountName = displayName)"))
        // The sign-in path never touches the app's session store before it finishes: the attempt stays in the screen.
        for (fn in listOf("performLogin", "submitTwoFactor", "finishLogin", "submitMailboxPassword", "holdSession", "resetToLogin")) {
            assertFalse("$fn uses the session store", body(login, fn).contains("sessionManager."))
        }
        // The tag, not an account name, says whose call it is: a sync of the account still marks while its sign-in runs.
        assertFalse(login.contains("interactiveAccount") || source("api/AuthInterceptor.kt").contains("interactiveAccount") || source("api/HumanVerification.kt").contains("interactiveAccount"))
        // Two screens never share an attempt any more, so none can replace another's: no "replaced" step is left.
        assertFalse(login.contains("stillHeld") || login.contains("error_signin_replaced"))
        // Removal and export read the account's own stored session, with the in-memory tokens of that same session only.
        // The button and Android's own removal (B-022, 2.2.10) share RemovedAccountSession.end.
        assertTrue(body(source("settings/SyncSettingsActivity.kt"), "revokeProtonSession").contains("RemovedAccountSession.end(applicationContext, accountName)"))
        assertTrue(body(source("account/RemovedAccountSession.kt"), "end").contains("deps.sessionManager().getAccountsOwnSession(accountName)"))
        assertTrue(source("backup/ExportManager.kt").contains("sessionManager.getAccountsOwnSession(account.name)"))
        // An attempt that goes back to the first step, or a screen that closes, is dropped and ended.
        assertTrue(body(login, "resetToLogin").contains("steps.signInSessions?.abandon("))
        assertTrue(body(state, "onCleared").contains("signInSessions?.abandon("))
        // A finished sign-in ends what the account had STORED, read past the in-memory copy before it is replaced.
        val reauth = body(login, "onReauthComplete")
        val read = reauth.indexOf("val previous = sessionManager.getPersistedSession(existingAccountName)")
        val storedAt = reauth.indexOf("sessionManager.storeSession(account, updatedSession)")
        assertTrue(read >= 0 && read < reauth.indexOf("val previousRecord = steps.signInSessions?.recordReplaced(previous)"))
        assertTrue(reauth.indexOf("val previousRecord = steps.signInSessions?.recordReplaced(previous)") < storedAt)
        assertTrue(reauth.indexOf("steps.signInSessions?.finish(updatedSession, previous, previousRecord)") > storedAt)
        // The pause and the "sign in again" notification are cleared only once the new session is stored.
        for (clear in listOf("SyncUtils.clearSyncPause(this, existingAccountName)", "ProtonSyncApp.cancelReLoginNotification(this, existingAccountName)")) {
            assertTrue(clear, reauth.indexOf(clear) > storedAt)
        }
        val complete = body(login, "onLoginComplete")
        val readNew = complete.indexOf("val previous = if (isNewAccount) null else sessionManager.getPersistedSession(displayName)")
        assertTrue(readNew >= 0 && readNew < complete.indexOf("AccountProvisioner.provision("))
        assertTrue(complete.indexOf("val previousRecord = steps.signInSessions?.recordReplaced(previous)") in readNew until complete.indexOf("AccountProvisioner.provision("))
        assertTrue(complete.indexOf("steps.signInSessions?.finish(displaySession, previous, previousRecord)") > readNew)
        assertTrue(body(login, "onCreate").indexOf("steps.attach(applicationContext, apiClient, keyManager)") in 0 until body(login, "onCreate").indexOf("binding = ActivityLoginBinding.inflate"))
        // A session Proton created that nothing will use is ended: a cancelled sign-in's, a FIDO2-only account's.
        assertTrue(perform.substring(perform.lastIndexOf("} finally {")).contains("created.getAndSet(null)?.let {"))
        val srp = source("api/SrpAuthHandler.kt")
        val fido = srp.indexOf("PendingSessionEnds.endRecorded(context, apiClient, session, \"a sign-in stopped for its FIDO2-only second factor\")")
        assertTrue(fido >= 0 && fido < srp.indexOf("throw Fido2OnlyException()"))
        assertFalse("the sign-in never clears the account's stored key material", srp.contains("clearKeyMaterial("))
        // A sync whose unlock failed clears the key material of its own session only, never a session a re-authentication
        // stored meanwhile, and then neither pauses nor asks to sign in again.
        val clear = body(source("account/AccountSessionManager.kt"), "clearKeyMaterial")
        assertTrue(clear.contains("fun clearKeyMaterial(accountName: String, uid: String): Boolean"))
        assertTrue(clear.contains("if (existing.uid == uid) existing.copy(mailboxPassword = null) else existing"))
        assertTrue(clear.indexOf("if (!storedUid.isNullOrEmpty() && storedUid != uid) {") in 0 until clear.indexOf("accountManager.setUserData(account, KEY_MAILBOX_PASSWORD, null)"))
        // After the quiet stop of an account signed out meanwhile (2.2.10, B-120 review, SignedInUnlockTest).
        val preflight = between(
            source("SyncUtils.kt").substringAfter("} catch (e: KeysNotUnlockedException) {"),
            "SyncLog.w(tag, \"\$syncTypeLabel sync aborted for \${parentAccount.name}: \${e.message}\")",
            "return PreflightResult.Abort"
        )
        // The session the failure names: the one the unlock read under its lock (2.2.10, B-120 review F2).
        assertTrue(preflight.indexOf("if (sessionManager.clearKeyMaterial(parentAccount.name, e.sessionUid ?: session.uid)) {") in 0 until preflight.indexOf("pauseSyncAfterAuthFailure("))
        // Sessions of attempts a process that ended left behind are ended at the next start, never one an account stores,
        // a record kept until its end is settled and tried at most a few starts, dropped at once on disk.
        assertTrue(source("ProtonSyncApp.kt").contains("me.proton.sync.account.PendingSessionEnds.endLeftovers(this, deps.apiClient(), storedUids)"))
        val ends = source("account/PendingSessionEnds.kt")
        assertTrue(body(ends, "endLeftovers").indexOf("if (session.uid in storedUids) {") in 0 until body(ends, "endLeftovers").indexOf("end(context, api, id, session,"))
        // A removed account's record (2.2.10, B-022) says so in the log; any other is a sign-in's.
        assertTrue(body(ends, "endLeftovers").contains("end(context, api, id, session, if (record.removal) \"a removed account's session\" else \"a session a sign-in left behind\")"))
        // A record takes the new tokens as soon as an end refreshes the session, and goes once the end is settled.
        val endBody = body(ends, "end")
        assertTrue(endBody.contains("if (id != null) update(context, id, session.copy(accessToken = tokens.accessToken, refreshToken = tokens.refreshToken))"))
        assertTrue(endBody.contains("if (id != null && outcome.settled) forget(context, id)"))
        assertTrue(body(ends, "update").contains("val record = decode(stored) ?: return"))
        assertTrue(body(ends, "update").contains("write(context, id, session, record.tries, record.removal)"))
        assertTrue(body(ends, "endRecorded").contains("end(context, api, remember(context, session, removal), session, why, onOutcome)"))
        assertTrue(body(ends, "forget").contains(".commit()"))
        assertTrue(state.contains("revoke = { session, why, record -> PendingSessionEnds.end(appContext, api, record, session, why) },"))
        // The session a finished sign-in replaced is recorded before the final one is stored, and ended after it.
        assertTrue(body(source("account/SignInSessions.kt"), "finish").contains("revoke(previousOfFinal, \"the session this sign-in replaced\", previousRecord ?: remember(previousOfFinal))"))
        // Every other end of a session the app no longer uses is recorded until settled too.
        assertTrue(perform.contains("PendingSessionEnds.endRecorded(applicationContext, apiClient, it, \"a sign-in the screen's recreation cancelled\")"))
        assertTrue(body(source("account/RemovedAccountSession.kt"), "end").contains("PendingSessionEnds.endRecorded(app, deps.apiClient(), session,"))
        // Only an attempt the screen still holds is finished: a let-go one is never stored nor its account's session ended.
        for (fn in listOf("onReauthComplete", "onLoginComplete")) {
            val f = body(login, fn)
            assertTrue(fn, f.indexOf("if (steps.signInOwner.session?.uid != session.uid) {") in 0 until f.indexOf("steps.signInSessions?.finish("))
        }
        // No account rename can rewrite a record's key (renamedAccountKey moves only keys of an account's own prefixes).
        for (name in listOf("end", "attempt", "attempt_end", "signin", "signinAttemptEnd")) {
            assertEquals(name, null, SyncPreferences.renamedAccountKey(me.proton.sync.account.PendingSessionEnds.PREFIX + "1b4e28ba-2fa1-11d2-883f-0016d3cca427", name, "x"))
        }
        // Ended with its own credentials only, through the one revoker, which never refreshes through the store.
        val revoker = source("api/SessionRevoker.kt")
        assertFalse("never the session store", revoker.contains("sessionManager") || revoker.contains("AccountSessionManager"))
        assertTrue(revoker.contains("api.revokeSession(session.accountName, \"Bearer \$token\", session.uid)"))
        assertTrue(body(source("account/RemovedAccountSession.kt"), "end").contains("PendingSessionEnds.endRecorded("))
        // Ending a session the app no longer uses never marks the account for a verification (B-089 asks on every call).
        assertTrue(source("api/AuthInterceptor.kt").contains("noteVerificationRequired(response, isAuthEndpoint || carriesOwnAuth || signInOwner != null,"))
        // A 401 on auth/v4 is never refreshed with the account's current token (that would end the new session).
        assertTrue(source("api/TokenRefreshAuthenticator.kt").contains("\"/auth/v4\","))
        // The attempts' records are never exported with the settings.
        assertFalse(BackupSettings.isExportable(me.proton.sync.account.PendingSessionEnds.PREFIX + "x"))
    }

    @Test
    fun theVerificationScreenHandlesARestartAnErrorAndARepeat() {
        val screen = source("account/CaptchaActivity.kt")
        val create = body(screen, "onCreate")
        // Restored in a new process: the step to retry is gone, so it closes before any page loads.
        val restarted = create.indexOf("val restarted = savedInstanceState != null && !createdInThisProcess")
        assertTrue(restarted in 0 until create.indexOf("WebView(this)"))
        assertTrue(between(create, "if (restarted) {", "return").contains("setResult(RESULT_CANCELED)"))
        // The page could not go on: a notice that stays, with Retry, which reloads it.
        assertTrue(body(screen, "onPageMessage").contains("showRetryNotice()"))
        val retry = body(screen, "showRetryNotice")
        assertTrue(retry.contains("Snackbar.LENGTH_INDEFINITE") && retry.contains("R.string.btn_retry") && retry.contains("webView?.reload()"))
        // A repeat within this sign-in says so; the page's language without script or regional preferences.
        assertTrue(create.contains("intent.getBooleanExtra(EXTRA_AGAIN, false)") && create.contains("R.string.info_verification_again"))
        assertTrue(create.contains("VerificationMethods.pageLanguageTag(resources.configuration.locales[0])"))
        // The fixture closes the screens it opened before its canned answers stop.
        val fixture = source("settings/SignInFixtureDebug.kt")
        val closeAt = fixture.indexOf("listOfNotNull(verification, screen).filter { !it.isFinishing && !it.isDestroyed }.forEach { it.finish() }")
        assertTrue(closeAt >= 0 && closeAt < fixture.indexOf("disarm(script, page)", closeAt))
    }

    @Test
    fun theSignInFixturesStaticsAreSetByTheFixtureOnly() {
        val sources = File("src/main/java").walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        for ((field, allowed) in listOf(
            "debugSignInScript =" to setOf("SignInFixtureDebug.kt", "AuthInterceptor.kt"),
            "debugPageScript =" to setOf("SignInFixtureDebug.kt", "CaptchaActivity.kt"),
        )) {
            val writers = sources.filter { it.readText().contains(field) }.map { it.name }.toSet()
            assertTrue("$field written in $writers", writers.isNotEmpty() && allowed.containsAll(writers))
        }
        // AuthInterceptor and CaptchaActivity only clear them.
        assertFalse(source("api/AuthInterceptor.kt").contains(Regex("debugSignInScript = (?!null)")))
        assertFalse(source("account/CaptchaActivity.kt").contains(Regex("debugPageScript = (?!null)")))
        // The handler hands the verb to the fixture, as for the other sign-in fixtures.
        assertTrue(source("settings/SyncSettingsActivity.kt").contains("SignInFixtureDebug.run(this, binding.btnAddAccount, intent)"))
    }

    @Test
    fun theVerificationTextsAreTranslatedEverywhere() {
        val dirs = File("src/main/res").listFiles { f -> f.isDirectory && Regex("values(-[a-z]{2})?").matches(f.name) }!!
        assertEquals(25, dirs.size)
        val unescapedApostrophe = Regex("(?<!\\\\)'")
        val dashes = Regex("[\u2013\u2014]")
        for (dir in dirs) {
            val xml = File(dir, "strings.xml").readText()
            fun text(key: String) = Regex("<string name=\"$key\">(.*?)</string>").find(xml)?.groupValues?.get(1)
            val title = text("notification_verification_title")
            assertTrue("${dir.name}: title missing", title != null && title.startsWith("Sync for Proton"))
            assertEquals("${dir.name}: one %s in the message", 1, Regex("%s").findAll(text("notification_verification_message") ?: "").count())
            for (key in listOf(
                "notification_verification_message", "error_verification_required", "info_2fa_after_captcha", "error_captcha_cancelled",
                "error_login_session_limit", "error_verification_session_approval", "error_verification_unsupported",
                "error_verification_result_unusable", "error_login_username_refused", "error_verification_page_failed",
                "info_verification_again", "error_signin_interrupted", "btn_retry",
            )) {
                val t = text(key)
                assertTrue("${dir.name}: $key missing", !t.isNullOrBlank())
                assertFalse("${dir.name}: an unescaped apostrophe in $key", unescapedApostrophe.containsMatchIn(t!!))
                assertFalse("${dir.name}: a dash in $key", dashes.containsMatchIn(t))
                if (key != "notification_verification_message") assertFalse("${dir.name}: a placeholder in $key", t.contains("%"))
                assertTrue("${dir.name}: $key names the app or Proton", key in setOf("error_captcha_cancelled", "info_2fa_after_captcha", "btn_retry", "error_signin_interrupted") || t.contains("Proton"))
            }
        }
        // Not a CAPTCHA only any more: the screen after it and its cancel name no method.
        val english = File("src/main/res/values/strings.xml").readText()
        for (key in listOf("info_2fa_after_captcha", "error_captcha_cancelled")) {
            assertFalse(key, Regex("<string name=\"$key\">[^<]*CAPTCHA").containsMatchIn(english))
        }
    }
}
