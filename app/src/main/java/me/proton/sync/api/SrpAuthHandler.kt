package me.proton.sync.api

import android.content.Context
import android.util.Base64
import dagger.hilt.android.qualifiers.ApplicationContext
import me.proton.sync.LogNames
import me.proton.sync.ProtonSyncApp
import me.proton.sync.SecretFields
import me.proton.sync.SyncLog
import me.proton.sync.account.AccountSession
import me.proton.sync.api.models.Fido2Info
import me.proton.sync.api.models.KeySaltInfo
import me.proton.sync.api.models.SrpAuthRequest
import me.proton.sync.api.models.TwoFactorInfo
import me.proton.sync.api.models.TwoFactorRequest
import me.proton.sync.api.models.UserInfo
import me.proton.sync.crypto.KeyManager
import me.proton.sync.crypto.SrpCrypto
import me.proton.sync.crypto.SrpParameterCheck
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Handles SRP 6a authentication with Proton's API, including 2FA/TOTP and key unlocking.
 *
 * Flow:
 * 1. POST auth/v4/info -> get Modulus, ServerEphemeral, Salt, SRPSession, Version
 * 2. Compute SRP proofs using SrpCrypto
 * 3. POST auth/v4 -> verify server proof, get tokens
 * 4. If 2FA enabled, POST auth/v4/2fa with TOTP code
 * 5. GET users -> get encrypted private key
 * 6. Unlock user key ring for contact/calendar decryption
 */
@Singleton
class SrpAuthHandler @Inject constructor(
    @ApplicationContext private val context: Context,
    private val apiClient: ProtonApiClient,
    private val keyManager: KeyManager,
) {
    data class LoginResult(
        val session: AccountSession,
        val requires2FA: Boolean,
        val password: String // Kept temporarily for key derivation after 2FA
    ) {
        /** Never the password (2.2.10, found with B-023): a data class prints it; the session hides its own secrets. */
        override fun toString(): String =
            "LoginResult(session=$session, requires2FA=$requires2FA, password=${SecretFields.shown(password)})"
    }

    /**
     * Proton asked for a human verification (Code 9001) on [target], the request that got it: the sign-in screen
     * shows it when it offers a method Proton's page completes (VerificationMethods.decide) and retries its step, the
     * answer going with that request (HumanVerification.solved). The name stays from when only a CAPTCHA was answered.
     */
    class CaptchaRequiredException(
        val token: String,
        val webUrl: String,
        val methods: List<String>,
        val target: HumanVerification.Target
    ) : Exception("Human verification required")

    /**
     * Perform SRP login. Returns a LoginResult indicating whether 2FA is needed. [owner] is the sign-in screen that
     * sends it, so a human verification answered there goes with that screen's retry only (null: a debug probe).
     */
    suspend fun login(username: String, password: String, owner: HumanVerification.SignInOwner? = null): LoginResult {
        // Step 1: Get auth info
        val authInfoResponse = apiClient.getAuthInfo(owner, mapOf("Username" to username, "Intent" to "Proton"))
        if (!authInfoResponse.isSuccessful) {
            val errorBody = authInfoResponse.errorBody()?.string() ?: "no body"
            // Check for CAPTCHA requirement
            checkForCaptcha(errorBody, authInfoResponse.raw().request)
            // Code and Error only, never the body (a 9001 body carries a verification token)
            throw refused("Auth info failed", authInfoResponse.code(), errorBody, signInCall = true)
        }
        val authInfo = authInfoResponse.body() ?: run {
            SyncLog.e(TAG, "Auth info failed: HTTP ${authInfoResponse.code()} with an empty body")
            throw AuthException("Failed to get auth info: empty response body", httpStatus = authInfoResponse.code())
        }

        if (authInfo.code != 1000) {
            SyncLog.e(TAG, "Auth info failed: HTTP ${authInfoResponse.code()} (Code ${authInfo.code})")
            throw AuthException(
                "Auth info failed with code: ${authInfo.code}",
                httpStatus = authInfoResponse.code(),
                protonCode = authInfo.code
            )
        }

        // Before the salt is touched, which such an account has none of: until 2.3.2 the sign-in ended in a raw exception, or
        // as a wrong password.
        if (authInfo.version < SrpCrypto.OLDEST_AUTH_VERSION) {
            SyncLog.w(TAG, "Sign-in stopped before any proof was sent: the account's auth version is ${authInfo.version}, below ${SrpCrypto.OLDEST_AUTH_VERSION}")
            throw OldAuthVersionException(authInfo.version)
        }

        // Step 2: Compute SRP proofs (after checking that Proton signed the modulus, and since 2.2.10 go-srp's checks
        // on the modulus and the server ephemeral)
        val proofs = try {
            SrpCrypto.generateSrpProofs(
                password = password,
                salt = authInfo.salt,
                signedModulus = authInfo.modulus,
                serverEphemeral = authInfo.serverEphemeral
            )
        } catch (e: SrpCrypto.UnsignedModulusException) {
            SyncLog.e(TAG, "Sign-in stopped before any proof was sent: ${e.message}")
            throw AuthException("Modulus signature verification failed - possible MITM attack", e, untrustedServer = true)
        } catch (e: SrpParameterCheck.RefusedException) {
            // 2.2.10 (B-043): the same stop as an unsigned modulus. The server ephemeral is not signed, so a value out
            // of range says the answer may not be Proton's, and the screen says so (SignInErrors.Kind.UNTRUSTED_SERVER).
            SyncLog.e(TAG, "Sign-in stopped before any proof was sent: ${e.message}")
            throw AuthException("SRP parameters failed go-srp's checks - possible MITM attack", e, untrustedServer = true)
        }

        val clientEphemeralB64 = Base64.encodeToString(proofs.clientEphemeral, Base64.NO_WRAP)
        val clientProofB64 = Base64.encodeToString(proofs.clientProof, Base64.NO_WRAP)

        // Step 3: Authenticate
        val authRequest = SrpAuthRequest(
            username = username,
            clientEphemeral = clientEphemeralB64,
            clientProof = clientProofB64,
            srpSession = authInfo.srpSession
        )

        val authResponse = apiClient.authenticate(owner, authRequest)
        // Before the success check: a skewed clock is most interesting precisely when the
        // sign-in then goes wrong.
        logClockSkew(authResponse.headers())
        if (!authResponse.isSuccessful) {
            val errorBody = authResponse.errorBody()?.string() ?: "no body"
            checkForCaptcha(errorBody, authResponse.raw().request)
            // Code and Error only, never the body. A wrong password reads
            // "Authentication failed: HTTP 422 (Code 8002: ...)".
            throw refused("Authentication failed", authResponse.code(), errorBody, signInCall = true)
        }
        val auth = authResponse.body() ?: run {
            SyncLog.e(TAG, "Authentication failed: HTTP ${authResponse.code()} with an empty body")
            throw AuthException("Authentication failed: empty response body", httpStatus = authResponse.code())
        }

        if (auth.code != 1000) {
            SyncLog.e(TAG, "Authentication failed: HTTP ${authResponse.code()} (Code ${auth.code})")
            throw AuthException(
                "Authentication failed with code: ${auth.code}",
                httpStatus = authResponse.code(),
                protonCode = auth.code
            )
        }

        // Step 4: Verify server proof
        if (!SrpCrypto.verifyServerProof(proofs.expectedServerProof, auth.serverProof)) {
            SyncLog.e(TAG, "Server proof verification failed; sign-in stopped")
            throw AuthException("Server proof verification failed - possible MITM attack", untrustedServer = true)
        }

        // Log scope, password mode and second factor for diagnostic purposes (no secrets
        // here). The second factor matters on sight: whether an account uses one, and which,
        // changes the shape of the whole sign-in and is the first thing worth knowing when
        // someone reports being unable to get in.
        SyncLog.i(
            TAG,
            "SRP login OK for $username (passwordMode=${auth.passwordMode}, " +
                "scope=${auth.scope}, twoFactor=${describeTwoFactor(auth.twoFactor)})"
        )
        // Separate line, and only when there is something to say: the bitmask cannot
        // distinguish a hardware key from a passkey, but the account holder named each key
        // in Proton's settings, and that name is the most reliable signal available. The
        // names only with Verbose logging on (LogNames, 2.2.10), like every name people chose.
        describeFido2Keys(auth.twoFactor?.fido2)?.let { SyncLog.i(TAG, it) }

        val session = AccountSession(
            accountName = username,
            accessToken = auth.accessToken,
            refreshToken = auth.refreshToken,
            uid = auth.uid,
            keySalt = auth.keySalt,
            passwordMode = auth.passwordMode
        )

        // 2FA bitmask in `enabled`: bit 0 = TOTP, bit 1 = FIDO2.
        // We only support TOTP. If any 2FA is required but TOTP is not enabled (FIDO2-only
        // account), bail out with a typed exception so LoginActivity can show a clear message.
        // Continuing would let the API reject the auth at /auth/v4/2fa with an opaque error.
        val anyTwoFactor = auth.twoFactor != null && auth.twoFactor.enabled != 0
        val totpEnabled = auth.twoFactor?.totp == 1
        if (anyTwoFactor && !totpEnabled) {
            SyncLog.w(TAG, "Account $username uses FIDO2-only 2FA - not supported")
            // Proton created a session that nothing will use: ended, so it does not count toward the device limit.
            me.proton.sync.account.PendingSessionEnds.endRecorded(context, apiClient, session, "a sign-in stopped for its FIDO2-only second factor")
            throw Fido2OnlyException()
        }
        val requires2FA = totpEnabled

        return LoginResult(session = session, requires2FA = requires2FA, password = password)
    }

    /**
     * Read-only probe behind the srp_modulus debug command: the first step of a sign-in for
     * [username] (auth info), and the checks that [login] makes next: the modulus signature, and
     * since 2.2.10 (B-043) go-srp's checks on the modulus and the server ephemeral, timed, as the
     * place to see their cost on a phone. No proof is computed or sent. Returns a line for the log,
     * without the username.
     */
    suspend fun probeModulus(username: String): String {
        val response = apiClient.getAuthInfo(null, mapOf("Username" to username, "Intent" to "Proton"))
        val info = response.body()
        if (!response.isSuccessful || info == null || info.code != 1000) {
            // The error body is read only here, after body() came back empty.
            return "auth info failed: HTTP ${response.code()}" +
                (if (info != null) " (Code ${info.code})" else response.protonErrorSuffix())
        }
        return try {
            val modulus = SrpCrypto.readSignedModulus(info.modulus)
            val started = System.nanoTime()
            SrpCrypto.checkParameters(modulus, Base64.decode(info.serverEphemeral, Base64.DEFAULT))
            val millis = (System.nanoTime() - started) / 1_000_000
            "modulus signature verified with Proton's modulus key (${modulus.size} bytes); " +
                "go-srp's parameter checks passed in $millis ms"
        } catch (e: SrpCrypto.UnsignedModulusException) {
            "modulus REFUSED: ${e.message}"
        } catch (e: SrpParameterCheck.RefusedException) {
            "parameters REFUSED: ${e.message}"
        } catch (e: Exception) {
            // The pinned key not loading (a rotation gone wrong): keep GopenPGP's reason. Or a server ephemeral that is
            // not base64.
            "modulus check failed: ${e.javaClass.simpleName}: ${e.message}"
        }
    }

    /**
     * Submit a TOTP 2FA code. [owner] is the sign-in screen whose attempt it goes out with (HumanVerification.SignInOwner,
     * which holds [session] with its latest tokens).
     */
    suspend fun submit2fa(session: AccountSession, totpCode: String, owner: HumanVerification.SignInOwner? = null) {
        run {
            val response = apiClient.submitTwoFactor(
                accountName = session.accountName,
                owner = owner,
                body = TwoFactorRequest(twoFactorCode = totpCode)
            )

            if (!response.isSuccessful) {
                // Read the API's own verdict before giving up. Without it an HTTP status is
                // all we get, and 401 (the session was rejected) reads identically to 422
                // with Code 8002 (the code was wrong) in a support log. A field report was
                // undiagnosable for exactly this reason: its screenshot carried more
                // information than its log.
                val errorBody = response.errorBody()?.string()
                // Human verification asked for at the second factor: answered on the sign-in screen, which then asks for
                // the current code and sends it with the solved token.
                if (errorBody != null) checkForCaptcha(errorBody, response.raw().request)
                val apiError = ProtonApiError.parse(errorBody)
                val detail = ProtonApiError.describe(errorBody).ifEmpty { " (no API error body)" }
                SyncLog.w(TAG, "2FA verification failed for ${session.accountName}: HTTP ${response.code()}$detail")
                if (apiError?.first == ProtonApiError.CODE_INVALID_LOGIN) throw TwoFactorRejectedException()
                throw AuthException(
                    "2FA verification failed: HTTP ${response.code()}$detail",
                    httpStatus = response.code(),
                    protonCode = apiError?.first
                )
            }

            @Suppress("UNCHECKED_CAST")
            val body = response.body()
                ?: throw AuthException("2FA response body is null", httpStatus = response.code())
            val code = (body["Code"] as? Double)?.toInt()
            if (code != 1000) {
                SyncLog.w(TAG, "2FA rejected for ${session.accountName}: Code $code")
                if (code == ProtonApiError.CODE_INVALID_LOGIN) throw TwoFactorRejectedException()
                throw AuthException("2FA failed with code: $code", httpStatus = response.code(), protonCode = code)
            }

            // INFO, not DEBUG: this is the milestone that says the second factor was
            // accepted. At debug level it only appeared when verbose happened to be on,
            // which is exactly when a stuck sign-in report would not have it.
            SyncLog.i(TAG, "2FA verification successful for ${session.accountName}")
        }
    }

    /**
     * What a key read ([fetchAndUnlockUserKeys]) has fetched so far, kept by the sign-in screen across a human
     * verification: the retry resumes at the request that asked, as Proton's clients retry only that request, instead
     * of sending the earlier ones again without the solved token, where Proton could ask on each in turn. Memory only.
     * Plain classes, never data classes: the user information holds the encrypted keys, which a toString would print.
     */
    class KeyReadProgress {
        internal var user: UserInfo? = null
        internal var salts: SaltSelection? = null
    }

    /** Every key salt read, null when they could not be ([source] says why, for the log); what is tried: KeySaltChoice. */
    internal class SaltSelection(val allSalts: List<KeySaltInfo>?, val source: String)

    /**
     * Fetch user keys and unlock the key ring.
     * Must be called after login (and 2FA if required) completes. [progress] carries what an attempt that a human
     * verification interrupted had already read, so its retry resumes at the request that asked. [owner] is the sign-in
     * screen whose attempt the reads go out with (HumanVerification.SignInOwner), never the account's own session.
     */
    suspend fun fetchAndUnlockUserKeys(
        session: AccountSession,
        password: String,
        progress: KeyReadProgress = KeyReadProgress(),
        owner: HumanVerification.SignInOwner? = null,
    ): AccountSession {
        return run {
            // Fetch user info to get the encrypted private key. The account name rides along as a
            // request tag, which is never sent.
            val user = progress.user ?: run {
                val userResponse = apiClient.getUser(session.accountName, owner)
                if (!userResponse.isSuccessful) {
                    // Code and Error only: the raw body went into both the log and the exception text.
                    val errorBody = userResponse.errorBody()?.string()
                    // Proton can ask for human verification again here, right after a sign-in whose CAPTCHA was solved
                    // (2.2.4): the sign-in screen answers it and reads the keys again, the solved token going with this call.
                    if (errorBody != null) checkForCaptcha(errorBody, userResponse.raw().request)
                    val detail = "HTTP ${userResponse.code()}" + ProtonApiError.describe(errorBody)
                    SyncLog.e(TAG, "User info failed: $detail")
                    throw AuthException(
                        "Failed to fetch user info: $detail",
                        httpStatus = userResponse.code(),
                        protonCode = ProtonApiError.parse(errorBody)?.first
                    )
                }
                (userResponse.body()?.user ?: throw AuthException("Failed to fetch user info: empty response body"))
                    .also { progress.user = it }
            }

            // Find the user key to unlock first.
            //
            // An account with post-quantum protection enabled has TWO primary active user keys, a
            // v4 and a v6, and the order the API lists them in is not ours to control. Every other
            // active key is loaded into the ring afterwards (see below), because Proton's own
            // clients hand the whole set to OpenPGP and let it route by PKESK rather than choosing.
            //
            // Falling back across ALL active keys matters: a real account failed here because the
            // only key flagged Primary was one the crypto layer could not parse, and the previous
            // fallback then re-selected that same unparseable key instead of trying its sibling.
            val activeKeys = user.keys?.filter { it.active == 1 }.orEmpty()
            val primaryCandidates = activeKeys.filter { it.primary == 1 }.ifEmpty { activeKeys }
            val primaryKey = primaryCandidates.firstOrNull { keyManager.canParseKey(it.privateKey) }
                ?: activeKeys.firstOrNull { keyManager.canParseKey(it.privateKey) }
                ?: primaryCandidates.firstOrNull()
            if (primaryCandidates.size > 1 || activeKeys.size > 1) {
                SyncLog.i(
                    TAG,
                    "${activeKeys.size} active user keys (${primaryCandidates.size} primary) for " +
                        "${session.accountName}; unlocking ${primaryKey?.id} first"
                )
            }

            val encPrivateKey = primaryKey?.privateKey
            val primaryKeyId = primaryKey?.id

            val totalKeys = user.keys?.size ?: 0
            SyncLog.i(
                TAG,
                "User ${session.accountName}: keys=$totalKeys (active=${activeKeys.size}), " +
                    "primaryKeyId=$primaryKeyId, passwordMode=${session.passwordMode}"
            )

            // Fetch proper key salt from /core/v4/keys/salts
            var saltSource = "not-asked"
            var allSalts: List<me.proton.sync.api.models.KeySaltInfo>? = null
            val keptSalts = progress.salts
            if (keptSalts != null) {
                // Read before a human verification interrupted the key read further on: not asked again.
                allSalts = keptSalts.allSalts
                saltSource = keptSalts.source + "-kept"
            } else if (primaryKeyId != null) {
                try {
                    val saltsResponse = apiClient.getKeySalts(session.accountName, owner)
                    if (saltsResponse.isSuccessful) {
                        allSalts = saltsResponse.body()?.keySalts
                        saltSource = "read"
                    } else {
                        val errorBody = try { saltsResponse.errorBody()?.string() } catch (_: Exception) { null }
                        // A verification asked for here would otherwise end in a sign-in that "succeeds" without the
                        // keys: the sign-in screen answers it like the user information call's.
                        if (errorBody != null) checkForCaptcha(errorBody, saltsResponse.raw().request)
                        // Proton refused the verification this request carried (its retry after a CAPTCHA): the
                        // sign-in ends as one whose verification was refused, not without the keys.
                        if (ProtonApiError.parse(errorBody)?.first == ProtonApiError.CODE_TOKEN_INVALID) {
                            throw refused("Key salts refused the verification", saltsResponse.code(), errorBody)
                        }
                        SyncLog.w(TAG, "Failed to fetch key salts: HTTP ${saltsResponse.code()}${ProtonApiError.describe(errorBody)}, using auth keySalt")
                        saltSource = "http-${saltsResponse.code()}"
                    }
                } catch (e: CaptchaRequiredException) {
                    throw e
                } catch (e: AuthException) {
                    throw e // a verification page that is not Proton's, or a refused verification
                } catch (e: kotlinx.coroutines.CancellationException) {
                    // The sign-in screen closed (or was recreated): the read stops here rather than going on to unlock the
                    // keys with the auth salt (2.2.10, review finding R6-1).
                    throw e
                } catch (e: Exception) {
                    SyncLog.w(TAG, "Failed to fetch key salts, using auth keySalt", e)
                    saltSource = "exception"
                }
                progress.salts = SaltSelection(allSalts, saltSource)
            }
            // What to try on the first user key: its salt, or for a key without one the typed password itself, as Proton's
            // web does (2.2.12, B-132; KeySaltChoice).
            val saltChoices = KeySaltChoice.choices(primaryKeyId, allSalts, session.keySalt)
            SyncLog.i(
                TAG,
                "Salt selection for ${session.accountName}: salts=$saltSource (${allSalts?.size ?: 0}), " +
                    "to try: ${saltChoices.joinToString { it.source }.ifEmpty { "nothing" }}"
            )

            var updatedSession = session.copy(encPrivateKey = encPrivateKey)

            // Unlock the user's key ring if we have everything needed
            if (encPrivateKey != null && saltChoices.isNotEmpty()) {
                val mbPassword: String
                // Unlock attempt is its own try/catch — wrong-passphrase failure here is the
                // signal that cached key material is stale (password change, two-password
                // mode set up after onboarding, etc.). Wipe the cached mailboxPassword and
                // surface a typed exception so the caller can show appropriate UI.
                try {
                    val (opening, opened) = KeySaltChoice.firstThatOpens(saltChoices) { choice ->
                        keyManager.unlockUserKey(
                            accountName = session.accountName,
                            password = password,
                            keySalt = choice.salt,
                            armoredPrivateKey = encPrivateKey
                        )
                    }
                    mbPassword = opened
                    updatedSession = updatedSession.copy(keySalt = opening.salt, mailboxPassword = mbPassword)
                    SyncLog.d(TAG, "User key ring unlocked for ${session.accountName} (${opening.source})")

                    // Load EVERY other active user key into the same ring. A post-quantum account
                    // holds two primary user keys (a v4 and a v6), Proton encrypts to either, and
                    // its own clients pass the whole set to OpenPGP rather than picking one. Each
                    // key has its OWN salt, so the passphrase has to be derived per key.
                    // Best-effort: a key that will not unlock must not fail a sign-in that has
                    // already succeeded.
                    // Proton locks every user key with the one key password (its web client opens them all with the
                    // first key's), so a key without a salt entry of its own, or one its own does not open, is tried
                    // with the primary's mailbox password (2.2.9) instead of being left out of the ring.
                    for (extra in activeKeys) {
                        if (extra.id == primaryKeyId) continue
                        val extraSalt = allSalts?.firstOrNull { it.id == extra.id }?.keySalt?.takeIf { it.isNotBlank() }
                        val opened = extraSalt != null && keyManager.addUserKey(
                            accountName = session.accountName,
                            password = password,
                            keySalt = extraSalt,
                            armoredPrivateKey = extra.privateKey
                        )
                        if (!opened && !keyManager.addUserKeyWithMailboxPassword(session.accountName, mbPassword.toCharArray(), extra.privateKey)) {
                            SyncLog.w(TAG, "Additional user key ${extra.id} did not open" + if (extraSalt == null) " (no salt of its own)" else "")
                        }
                    }
                } catch (e: Exception) {
                    SyncLog.e(TAG, "Failed to unlock user key ring for ${session.accountName}: ${describeCauseChain(e)}", e)
                    // Not clearKeyMaterial: here the passphrase came from what was typed, so a failure proves the
                    // typed one wrong, not the account's stored one stale (the sync path clears that one: SyncUtils).
                    // A re-authentication with a mistyped mailbox password used to wipe the account's stored one,
                    // and an account backed out of that way could no longer unlock its keys (2.2.5).
                    throw KeyUnlockException(
                        accountName = session.accountName,
                        passwordMode = session.passwordMode,
                        cause = e
                    )
                }

                // Fetch address keys and unlock them so calendar passphrases and invitations decrypt: those are
                // encrypted to the address keys. Contacts are not: Proton encrypts and signs them with the primary user
                // key (WebClients useSaveVCardContact.tsx; corrected in 2.2.10, B-120, this said the address key).
                try {
                    val addressesResponse = apiClient.getAddresses(session.accountName, owner)
                    if (addressesResponse.isSuccessful) {
                        val addresses = addressesResponse.body()?.addresses ?: emptyList()
                        val allAddressKeys = addresses.flatMap { addr ->
                            (addr.keys ?: emptyList()).onEach { it.addressEmail = addr.email }
                        }
                        if (allAddressKeys.isNotEmpty()) {
                            keyManager.unlockAddressKeysWithMailboxPassword(session.accountName, mbPassword.toCharArray(), allAddressKeys)
                            SyncLog.d(TAG, "Address keys fetched for ${session.accountName}: ${allAddressKeys.size} address-key entries across ${addresses.size} email addresses (each entry typically expands to a primary + a subkey when KeyManager unlocks them)")
                        } else {
                            SyncLog.d(TAG, "No address keys found for ${session.accountName}")
                        }
                    } else {
                        val errorBody = try { addressesResponse.errorBody()?.string() } catch (_: Exception) { null }
                        // Without the address keys no calendar decrypts: a verification asked for here is answered on
                        // the sign-in screen too, instead of a sign-in that "succeeds" and then never syncs.
                        if (errorBody != null) checkForCaptcha(errorBody, addressesResponse.raw().request)
                        // Proton refused the verification this request carried (its retry after a CAPTCHA): the
                        // sign-in ends as one whose verification was refused, not without the address keys.
                        if (ProtonApiError.parse(errorBody)?.first == ProtonApiError.CODE_TOKEN_INVALID) {
                            throw refused("Addresses refused the verification", addressesResponse.code(), errorBody)
                        }
                        SyncLog.w(TAG, "Failed to fetch addresses: HTTP ${addressesResponse.code()}${ProtonApiError.describe(errorBody)}")
                    }
                } catch (e: CaptchaRequiredException) {
                    throw e
                } catch (e: AuthException) {
                    throw e // a verification page that is not Proton's, or a refused verification
                } catch (e: kotlinx.coroutines.CancellationException) {
                    // As for the key salts: a cancelled read stops, and the sign-in screen drops what it unlocked so far
                    // (LoginActivity.finishLogin, SignInKeyCopies.dropAfterCancelledReads).
                    throw e
                } catch (e: Exception) {
                    SyncLog.w(TAG, "Failed to fetch/unlock address keys for ${session.accountName}", e)
                }
            } else {
                SyncLog.w(TAG, "Missing key data for ${session.accountName}: " +
                    "salts=$saltSource, ways to try=${saltChoices.size}, encPrivateKey=${encPrivateKey != null}")
            }

            updatedSession
        }
    }

    /**
     * A sign-in step failed. The fields let the sign-in screen name the cause without reading
     * [message], which stays technical and is meant for the log ([me.proton.sync.account.SignInErrors]).
     *
     * [httpStatus] and [protonCode] are null when the step never got that far. [untrustedServer]
     * means a check on an answer failed, so it may not have come from Proton at all: the modulus
     * signature, since 2.2.10 (B-043) go-srp's checks on the modulus, the server ephemeral and the
     * multiplier ([me.proton.sync.crypto.SrpParameterCheck]), the server proof, or a verification URL.
     */
    class AuthException(
        message: String,
        cause: Throwable? = null,
        val httpStatus: Int? = null,
        val protonCode: Int? = null,
        val untrustedServer: Boolean = false,
        /**
         * True for the sign-in's own calls (auth info, and POST auth/v4 with the password's proof). Two of Proton's Codes
         * mean something of their own only there, with HTTP 422 (WebClients credentialsErrors.ts): 2001 (INVALID_VALUE),
         * a name it does not accept for signing in, and 2011 (NOT_ALLOWED), an account that cannot sign in here.
         */
        val signInCall: Boolean = false,
        /** Proton's own words for the refusal, made fit to show (ProtonApiError.text), or null. */
        val protonText: String? = null,
    ) : Exception(message, cause)

    /**
     * The account's password is still hashed the way of an auth version ([version]) older than this app has
     * ([SrpCrypto.OLDEST_AUTH_VERSION]). No typed password can sign it in here until Proton upgraded it, which one
     * sign-in at account.proton.me does (B-045).
     */
    class OldAuthVersionException(val version: Int) : Exception("The account's auth version $version is not supported")

    /**
     * Thrown when the account requires 2FA but only FIDO2 (security key / passkey) is
     * enabled, with no TOTP fallback. This app does not implement WebAuthn/FIDO2: third-party
     * Android clients can't run a FIDO2 ceremony against `proton.me` because Proton's
     * Digital Asset Links only authorise their own apps to claim that origin. Caller is
     * expected to surface a clear message asking the user to add a TOTP code as backup.
     */
    class Fido2OnlyException : Exception("Account uses FIDO2-only 2FA; this app supports TOTP only")

    /**
     * Proton rejected the authenticator code itself ([ProtonApiError.CODE_INVALID_LOGIN], which
     * for `/auth/v4/2fa` means a bad code).
     *
     * Typed so the sign-in screen can say "that code was not accepted, try again" instead of
     * surfacing a raw status. A user shown `2FA verification failed: HTTP 422` learns nothing
     * they can act on, and cannot tell it apart from a failure that has nothing to do with
     * what they typed.
     */
    class TwoFactorRejectedException : Exception("Two-factor code rejected by Proton")

    /**
     * Thrown when SRP login succeeded but the OpenPGP key ring could not be unlocked.
     * Most often this means the supplied passphrase is wrong for the key — either a
     * stale cached mailbox password, a remote password change, or the account uses
     * legacy two-password mode and the SRP login password is not the mailbox password.
     */
    class KeyUnlockException(
        val accountName: String,
        /** [AccountSession.passwordMode] at the time of the failure (1 or 2). */
        val passwordMode: Int,
        cause: Throwable
    ) : Exception("Failed to unlock keys for $accountName (passwordMode=$passwordMode)", cause)

    /**
     * Human-readable form of the two-factor bitmask (bit 0 = TOTP, bit 1 = FIDO2).
     *
     * Decoded rather than logged raw, because a support log should answer the question on
     * sight: `twoFactor=3` needs the encoding to hand, `TOTP+FIDO2` does not. The raw mask
     * is kept alongside so a method Proton adds later is still visible as `unknown` rather
     * than silently reading as "none".
     */
    private fun describeTwoFactor(info: TwoFactorInfo?): String {
        val mask = info?.enabled ?: 0
        if (mask == 0) return "none"
        val methods = mutableListOf<String>()
        if (mask and TWO_FACTOR_TOTP != 0) methods += "TOTP"
        if (mask and TWO_FACTOR_FIDO2 != 0) methods += "FIDO2"
        if (mask and (TWO_FACTOR_TOTP or TWO_FACTOR_FIDO2).inv() != 0) methods += "unknown"
        return "${methods.joinToString("+")} (mask=$mask)"
    }

    /**
     * Log a refused sign-in call and build its exception: the status plus Proton's Code and
     * Error, never the body (see [checkForCaptcha]: a 9001 body carries a bearer token). The Code
     * is what separates a wrong password (8002) from everything else a 422 can mean.
     */
    private fun refused(what: String, httpStatus: Int, errorBody: String?, signInCall: Boolean = false): AuthException {
        val line = "$what: HTTP $httpStatus" + ProtonApiError.describe(errorBody).ifEmpty { " (no API error body)" }
        SyncLog.e(TAG, line)
        return AuthException(
            line,
            httpStatus = httpStatus,
            protonCode = ProtonApiError.parse(errorBody)?.first,
            signInCall = signInCall,
            protonText = ProtonApiError.text(errorBody),
        )
    }

    /**
     * Compare the Proton server clock with this device and say so when they disagree.
     *
     * TOTP codes are derived from the clock, so a phone that has drifted rejects every code
     * with an error that looks nothing like "your clock is wrong". Emitting this on every
     * sign-in turns a whole class of unexplainable 2FA failure into one readable line, and it
     * costs a header we already receive.
     */
    private fun logClockSkew(headers: okhttp3.Headers) {
        val serverDate = headers.getDate("Date") ?: return
        val skewSeconds = (System.currentTimeMillis() - serverDate.time) / 1000
        if (kotlin.math.abs(skewSeconds) >= CLOCK_SKEW_WARN_SECONDS) {
            SyncLog.w(
                TAG,
                "Device clock is ${skewSeconds}s away from Proton's; authenticator codes are " +
                    "likely to be rejected until it is corrected"
            )
        } else {
            SyncLog.d(TAG, "Device clock is within ${skewSeconds}s of Proton's")
        }
    }

    /** Throws [CaptchaRequiredException] for [request] when [errorBody] is Proton's Code 9001; else returns. */
    private fun checkForCaptcha(errorBody: String, request: okhttp3.Request) {
        try {
            val json = com.google.gson.JsonParser.parseString(errorBody).asJsonObject
            val code = json.get("Code")?.asInt
            if (code == ProtonApiError.CODE_HUMAN_VERIFICATION) {
                val details = json.getAsJsonObject("Details")
                val token = details?.get("HumanVerificationToken")?.asString ?: ""
                val webUrl = details?.get("WebUrl")?.asString ?: ""
                val methods = details?.getAsJsonArray("HumanVerificationMethods")
                    ?.map { it.asString } ?: listOf("captcha")
                // Fail closed: never hand a non-Proton (or non-https) verification URL
                // to the CAPTCHA WebView. A legitimate WebUrl is always on
                // verify.proton.me; anything else means a tampered response.
                if (webUrl.isNotEmpty() && !CaptchaHostPolicy.isAllowedUrl(webUrl)) {
                    SyncLog.w(TAG, "Captcha blocked: verification URL rejected (host not allowlisted)")
                    throw AuthException(
                        "Verification page rejected: not a Proton URL. Please try again or verify via an official Proton app.",
                        untrustedServer = true
                    )
                }
                // Milestone: without this a support log jumps straight from "SRP login OK"
                // to nothing, and you cannot tell whether Proton demanded verification at
                // all. Host only, never the token: it is a bearer credential for this
                // login attempt. The path names the call that asked (no ids in these paths).
                val target = HumanVerification.targetOf(request)
                SyncLog.i(
                    TAG,
                    "Human verification required (Code 9001) on ${target.method} ${target.pathSuffix}: methods=$methods, " +
                        "host=${runCatching { android.net.Uri.parse(webUrl).host }.getOrNull() ?: "(none)"}"
                )
                throw CaptchaRequiredException(token, webUrl, methods, target)
            }
        } catch (e: CaptchaRequiredException) {
            throw e
        } catch (e: AuthException) {
            throw e
        } catch (_: Exception) {
            // Not a CAPTCHA error, ignore parse failures
        }
    }

    /**
     * Walk the `cause` chain of [t] and produce a compact string like
     * `IllegalStateException: foo <- Exception: bar <- IOException: baz`.
     * Lets the warn/error line carry the actual reason from the crypto layer without
     * relying on stack-trace gating.
     */
    private fun describeCauseChain(t: Throwable): String {
        val parts = mutableListOf<String>()
        var current: Throwable? = t
        var depth = 0
        while (current != null && depth < 6) {
            parts.add("${current.javaClass.simpleName}: ${current.message ?: "<no message>"}")
            current = current.cause
            depth++
        }
        return parts.joinToString(" <- ")
    }

    companion object {
        private const val TAG = "SrpAuthHandler"

        /** Bits of [TwoFactorInfo.enabled]. Proton may add more; see [describeTwoFactor]. */
        private const val TWO_FACTOR_TOTP = 1
        private const val TWO_FACTOR_FIDO2 = 2

        /**
         * Report clock drift beyond this. A TOTP step is 30 seconds and Proton tolerates
         * roughly one step, so warning at 20 gives notice before codes actually start failing,
         * while staying above ordinary network latency.
         */
        private const val CLOCK_SKEW_WARN_SECONDS = 20

        /**
         * Summary of the registered security keys, or null when the account has none.
         *
         * Answers the question the bitmask cannot: a YubiKey and a phone passkey both set the
         * FIDO2 bit, so `twoFactor=FIDO2` alone never says which is in play. The names come
         * from the account holder, and [RegisteredKey.attestationFormat] corroborates them
         * (`packed` typically a hardware key; most passkey providers attest with `none`, not
         * `apple` or `android-key`). Credential IDs are never logged.
         *
         * A key's name only while [named], which is while Verbose logging is on (LogNames, 2.2.10):
         * people name their keys as they like, often after themselves or their devices, and the log
         * goes into Send report. Otherwise each key is "named" or "unnamed", which keeps the count
         * and the formats, the part that tells a hardware key from a passkey without the names.
         */
        internal fun describeFido2Keys(info: Fido2Info?, named: Boolean = LogNames.shown()): String? {
            val keys = info?.registeredKeys.orEmpty()
            if (keys.isEmpty()) return null
            val described = keys.joinToString(", ") { key ->
                val given = key.name?.takeIf { it.isNotBlank() }
                val name = when {
                    given == null -> "unnamed"
                    named -> given
                    else -> "named"
                }
                val format = key.attestationFormat?.takeIf { it.isNotBlank() }
                if (format != null) "$name [$format]" else name
            }
            return "Security keys registered: ${keys.size} ($described)"
        }
    }
}

