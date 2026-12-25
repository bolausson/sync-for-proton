package me.proton.sync.calendar

import android.accounts.Account
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import me.proton.sync.SyncLog
import me.proton.sync.api.GuestKeyChoice
import me.proton.sync.api.ProtonApiClient
import me.proton.sync.backup.BackupDependenciesEntryPoint

/**
 * Debug builds only: the guest-keys verb (SyncSettingsActivity.handleDebugCommand, debug_command guest_keys; 2.2.10,
 * review finding INV-6). Read-only: what an invitation and a shared event of the account would be encrypted to for one
 * guest address. Logs under "DebugCommand" both keys/all answers as GuestKeyChoice reads them (each key's version, flags
 * and primary mark, never a key), then GuestKeyLookup's own lines and the version of the key each use gets. With older,
 * keys/all fails for this report alone ([withoutKeysAll]), so the older key route answers as GuestKeyLookup's fallback
 * asks it. GET requests only: nothing is sent or written. The address is on the adb command line, which adbd logs: test
 * addresses only.
 */
internal object GuestKeyDebug {
    private const val TAG = "DebugCommand"

    /** Reads the address and older from [intent] (extras "address" and "older", removed) and reports off the main thread. */
    fun start(context: Context, scope: CoroutineScope, account: Account, intent: Intent) {
        val address = intent.getStringExtra("address").orEmpty().trim()
        val older = intent.getBooleanExtra("older", false)
        intent.removeExtra("address")
        intent.removeExtra("older")
        if (!address.contains('@')) {
            SyncLog.w(TAG, "guest_keys ignored: no address")
            return
        }
        val appContext = context.applicationContext
        scope.launch(Dispatchers.IO) {
            try {
                log(appContext, account, address, older)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                SyncLog.w(TAG, "guest_keys failed: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    private suspend fun log(context: Context, account: Account, address: String, older: Boolean) {
        val deps = dagger.hilt.android.EntryPointAccessors.fromApplication(context, BackupDependenciesEntryPoint::class.java)
        val keyManager = deps.keyManager()
        val api = if (older) withoutKeysAll(deps.apiClient()) else deps.apiClient()
        val lookup = GuestKeyLookup(api, keyManager, account.name, TAG)
        if (older) {
            SyncLog.i(TAG, "guest_keys: $address: keys/all made to fail for this report, so the older key route answers")
        } else {
            for (internalOnly in listOf(false, true)) {
                val answer = lookup.allKeys(address, internalOnly)
                SyncLog.i(TAG, "guest_keys: $address, keys/all InternalOnly=${if (internalOnly) 1 else 0}: ${describe(answer, internalOnly)}")
            }
        }
        val mail = lookup.forMail(address)
        val event = lookup.forSharedEvent(address)
        SyncLog.i(TAG, "guest_keys: $address: invitation " +
            when (mail) {
                is GuestKeyLookup.Guest.HasKey -> "end-to-end encrypted to their v${keyManager.keyVersion(mail.armored)} key"
                GuestKeyLookup.Guest.Outside -> "unencrypted, as to an outside guest"
                is GuestKeyLookup.Guest.Unknown -> "waits, as Proton could not be asked (${mail.reason})"
                is GuestKeyLookup.Guest.Unreachable -> "none, the guest cannot be reached (${mail.reason})"
            } + "; copy of a shared event " +
            (event.key?.let { "wrapped to their v${keyManager.keyVersion(it)} key" } ?: "none ($event)"))
    }

    /** One answer as GuestKeyChoice reads it, and who it makes the guest. */
    private fun describe(answer: GuestKeyLookup.Answer, internalOnly: Boolean): String = when (answer) {
        is GuestKeyLookup.Answer.Failed -> "failed (${answer.reason})"
        GuestKeyLookup.Answer.Outside -> "outside Proton"
        is GuestKeyLookup.Answer.Refused -> "nothing can go to it (${answer.reason})"
        is GuestKeyLookup.Answer.Keys -> {
            val all = answer.all
            val guest = if (internalOnly) GuestKeyChoice.forSharedEvent(all) else GuestKeyChoice.forMail(all)
            val order = GuestKeyChoice.candidates(guest.keys, preferV6 = !internalOnly)
            "Address ${keys(all.address)}, CatchAll ${keys(all.catchAll)}, Unverified Proton ${keys(all.unverified)} " +
                "and ${all.outsideKeys} published outside Proton, ProtonMX ${all.protonMx}, ${all.unreadable} unreadable; " +
                "read ${if (internalOnly) "for a shared event (the second question, which a sync asks only about a Proton " +
                    "address with end-to-end encryption off for mail)" else "for email"} as ${guest.kind}" +
                (if (guest.catchAll) " (catch-all)" else "") +
                (if (guest.kind == GuestKeyChoice.Kind.PROTON) ", usable keys best first: ${keys(order)}" else "")
        }
    }

    private fun keys(list: List<GuestKeyChoice.ApiKey>): String =
        if (list.isEmpty()) "[]" else list.joinToString(prefix = "[", postfix = "]") {
            "v${it.version} flags ${it.flags}" + if (it.primary) " primary" else ""
        }

    /**
     * [api] with keys/all failing at once, as a route that went away would, and every other call passed on: the older
     * key route answers, as GuestKeyLookup's fallback asks it. For this report only; a sync never gets it. Internal for
     * its test (GuestKeyLookupWireTest).
     */
    internal fun withoutKeysAll(api: ProtonApiClient): ProtonApiClient = java.lang.reflect.Proxy.newProxyInstance(
        ProtonApiClient::class.java.classLoader, arrayOf(ProtonApiClient::class.java)
    ) { _, method, args ->
        if (method.name == "getAllPublicKeys") throw IllegalStateException("keys/all made to fail by the guest-keys verb")
        try {
            method.invoke(api, *(args ?: emptyArray()))
        } catch (e: java.lang.reflect.InvocationTargetException) {
            throw e.targetException
        }
    } as ProtonApiClient
}
