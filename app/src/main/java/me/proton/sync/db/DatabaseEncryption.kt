package me.proton.sync.db

import android.accounts.AccountManager
import android.content.Context
import android.content.SharedPreferences
import android.provider.Settings
import android.util.Base64
import me.proton.sync.BuildConfig
import me.proton.sync.ProtonSyncApp
import me.proton.sync.SyncLog
import me.proton.sync.crypto.SecureStorage
import me.proton.sync.recovery.DataRecovery
import java.io.File
import java.security.SecureRandom
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException

/**
 * Encrypts the sync database at rest, and moves an existing plaintext one across.
 *
 * The database is a sync ledger rather than a copy of the user's content, but "ledger" undersells
 * what it holds: every contact's display name in the clear, every calendar's name, and the exact
 * start time of every event, one row per event. No event titles, descriptions, locations or
 * attendees are stored, yet a thousand timestamps and their UIDs still describe a person's life in
 * some detail, and a UID alone can give the game away: an airline booking's UID can read
 * `1-1234567890@reservation.example.com`.
 *
 * Android's own protections were already doing most of the work. App-private files are unreadable
 * by other apps, `android:allowBackup="false"` blocks extraction over adb, and file-based
 * encryption covers the disk while the device is locked. What none of that covers is a rooted or
 * already-unlocked device, which is exactly the situation a privacy-focused user is most likely to
 * be worried about, so the file is now encrypted in its own right.
 *
 * The passphrase is 32 random bytes held through [SecureStorage], so at rest it is sealed by an
 * AES-256-GCM key inside the Android Keystore, hardware-backed where the device offers it. That
 * key is deliberately not bound to user authentication, so changing or removing the lockscreen
 * does not invalidate it and lock the user out of their own sync state.
 *
 * That key never leaves its phone, so on another phone a copy of these files is a database nobody can
 * open. Up to 2.2.9 Android made that copy whenever a new phone was set up from the old one, and the
 * app stopped at every start there. Since 2.2.10 no file goes along (res/xml/data_extraction_rules.xml),
 * and [prepare] starts a new database where such a copy already is, or where a tool with access of its
 * own still makes one ([ownPassphrase]).
 *
 * A phone can also lose the key of its own database, and its Keystore can fail for a while. Up to 2.2.9
 * the app stopped at every start then too, with no message. Since 2.2.10 [prepare] leaves the database as it
 * is and says why it stays closed ([Prepared.closed]); the app starts in the recovery state
 * (recovery.DataRecovery), and only the user's word starts a new one ([startOverForUser]).
 */
object DatabaseEncryption {

    private const val TAG = "DatabaseEncryption"
    const val DB_NAME = "proton_sync.db"
    private const val PREFS = "db_encryption"
    private const val KEY_PASSPHRASE = "db_passphrase"

    /**
     * The start of the phone (its count of them, [bootCount]) at which the Keystore first failed: to read the passphrase,
     * without a word that the key is gone, or to seal a new one ([noteFailure]). Absent once the passphrase opens.
     */
    private const val KEY_FAILS_SINCE_BOOT = "keystore_fails_since_boot"

    /** Debug builds only (the data-key verb): what fails ([setDebugFault]); absent: nothing does. */
    private const val KEY_DEBUG_FAULT = "debug_data_key"
    private const val TMP_NAME = "proton_sync_enc.tmp"

    /** How long [ownPassphrase] waits before its second read: longer than the 50 ms Android itself gives a lost Keystore. */
    private const val READ_AGAIN_AFTER_MS = 250L

    /** Every SQLite file begins with this; an encrypted one does not, which is how we tell. */
    private val SQLITE_MAGIC = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)

    /**
     * What [prepare] did: the database opens with [passphrase], unencrypted where that is null; or, with [closed], it does
     * not open at this start and was not touched, and the reason says whether a later start may open it.
     */
    class Prepared(val passphrase: ByteArray?, val closed: DataRecovery.Reason? = null)

    /**
     * Makes sure the database on disk is encrypted, converting a plaintext one if it finds it.
     *
     * @return the passphrase to open it with, or none if it must be opened unencrypted. That happens
     *   only when this could not deliver encryption safely AND the file on disk is still
     *   plaintext: the native library is missing, or a conversion failed. Refusing to open a
     *   perfectly good plaintext database would leave the user with an app that cannot sync at all,
     *   and would risk far more than it protects, because the mapping rows in here are what stop a
     *   resync deleting and recreating the entire address book.
     *
     *   A file that is ALREADY encrypted is never handed over without its passphrase. Plain SQLite does
     *   not degrade gracefully on it, it presents as corruption, and Room may then delete the very ledger
     *   this is trying to protect. When its passphrase cannot be had, the file stays as it is and
     *   [Prepared.closed] says why ([reasonOf]; through 2.2.9 this threw, which stopped the app at every
     *   start with no message): a missing ABI or a Keystore that stopped answering is recoverable, and a
     *   deleted ledger is not. Only a copy of another phone's ledger is given up without asking, for a new
     *   one ([ownPassphrase]); the user's own is given up on the user's word ([startOverForUser]).
     */
    fun prepare(context: Context): Prepared {
        val dbFile = context.getDatabasePath(DB_NAME)
        // Whether the file on disk is ALREADY encrypted has to be settled before anything else,
        // because it changes what a failure below is allowed to do. No passphrase tells AppModule
        // to open with plain framework SQLite, which is right for a plaintext file and catastrophic
        // for an encrypted one: Room cannot read it, and its corruption handling can take the whole
        // sync ledger with it. Every early return under this line was reached before the file was
        // ever looked at, so an unreadable passphrase or a missing native library did exactly that.
        val alreadyEncrypted = dbFile.exists() && !isPlaintext(dbFile)

        if (!loadNativeLibrary(context)) {
            if (alreadyEncrypted) return staysClosed(DataRecovery.Reason.INCOMPLETE, "SQLCipher is unavailable on this device")
            return Prepared(null)
        }
        val accounts = AccountsHere(context, alreadyEncrypted)
        val passphrase = try {
            ownPassphrase(read = { getOrCreatePassphrase(context, alreadyEncrypted) }, accounts = accounts::count)
                ?: startOver(context, alreadyEncrypted, "another phone's (its key is not here, nor is an account)")
        } catch (e: Exception) {
            if (alreadyEncrypted) return staysClosed(reason(context, e, accounts.counted, atStart = true), "its passphrase could not be read (${e.javaClass.simpleName})")
            SyncLog.e(TAG, "Could not obtain a database passphrase; continuing unencrypted", e)
            return Prepared(null)
        }

        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .let { if (it.contains(KEY_FAILS_SINCE_BOOT)) it.edit().remove(KEY_FAILS_SINCE_BOOT).apply() }

        if (!dbFile.exists() && !adoptLeftCopy(dbFile, passphrase)) {
            SyncLog.i(TAG, "New database; it will be created encrypted")
            me.proton.sync.recovery.StartOver.markNewDatabase(context)
            return Prepared(passphrase)
        }
        me.proton.sync.recovery.StartOver.markIfOwed(context)
        if (!alreadyEncrypted && !isPlaintext(dbFile)) return Prepared(passphrase)
        if (alreadyEncrypted) return Prepared(passphrase)

        SyncLog.i(TAG, "Found a plaintext sync database; converting it to an encrypted one")
        return if (convertInPlace(context, dbFile, passphrase)) {
            SyncLog.i(TAG, "Sync database is now encrypted at rest")
            Prepared(passphrase)
        } else {
            // Left exactly as it was. The next launch tries again, and in the meantime the app
            // keeps working on the plaintext file rather than presenting an empty database, which
            // the orphan sweep would read as "every local contact has lost its mapping".
            SyncLog.e(TAG, "Conversion failed; leaving the database unencrypted and retrying next launch")
            Prepared(null)
        }
    }

    /** The encrypted file is left as it is: opening it as plaintext would risk destroying it. */
    private fun staysClosed(reason: DataRecovery.Reason, why: String): Prepared {
        SyncLog.e(TAG, "The sync database is encrypted and $why, so it stays closed at this start: $reason")
        return Prepared(null, reason)
    }

    /**
     * Whether the next start of the app would still leave the database closed, and why; null when it would open it, or
     * start a new one by itself. The read [prepare] makes, made again, with nothing changed: for "Try again" on the
     * recovery screen, for the syncs that find the recovery state, and right before the user's start-over.
     */
    fun lookAgain(context: Context): DataRecovery.Reason? {
        val dbFile = context.getDatabasePath(DB_NAME)
        if (!dbFile.exists() || isPlaintext(dbFile)) return null
        if (!loadNativeLibrary(context)) return DataRecovery.Reason.INCOMPLETE
        val accounts = AccountsHere(context, alreadyEncrypted = true)
        return try {
            ownPassphrase(read = { getOrCreatePassphrase(context, alreadyEncrypted = true) }, accounts = accounts::count)
            null
        } catch (e: Exception) {
            reason(context, e, accounts.counted, atStart = false)
        }
    }

    /**
     * [reasonOf], but a Keystore that failed through a restart of the phone counts as a lost key too ([failedThroughRestart]):
     * a system update can leave a key the Keystore still lists and never uses again. "Restart your phone" helped nothing then,
     * so the user gets to decide. A start of the app writes down when it began ([atStart]); a look changes nothing.
     */
    private fun reason(context: Context, e: Exception, accounts: Int?, atStart: Boolean): DataRecovery.Reason {
        if (e is AEADBadTagException) return reasonOf(e, accounts)
        if (failsForGood(context)) return DataRecovery.Reason.LOST
        if (atStart) noteFailure(context)
        return reasonOf(e, accounts)
    }

    /** Whether the Keystore has failed since before the phone was last restarted, at every start of the app ([noteFailure]). */
    fun failsForGood(context: Context): Boolean = failedThroughRestart(
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_FAILS_SINCE_BOOT, -1), bootCount(context)
    )

    /**
     * Writes down that the Keystore fails at this start of the phone, unless it did at an earlier one already: at a start of
     * the app whose passphrase it does not read, and where it seals nothing for a start-over. With the key gone for good it
     * is the latter alone that says so, as no read fails for the Keystore's sake then.
     */
    fun noteFailure(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val boot = bootCount(context)
        if (boot >= 0 && !prefs.contains(KEY_FAILS_SINCE_BOOT)) prefs.edit().putInt(KEY_FAILS_SINCE_BOOT, boot).commit()
    }

    /** Whether a failure first seen at the phone's start number [first] is one of an earlier start than [boot]; -1: not known. */
    internal fun failedThroughRestart(first: Int, boot: Int): Boolean = first in 0 until boot

    /** How often the phone was started, as Android counts it, or -1. */
    fun bootCount(context: Context): Int = try {
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
    } catch (e: Exception) {
        -1
    }

    /**
     * Why an encrypted database stays closed whose passphrase could not be read, from what the second read of
     * [ownPassphrase] threw ([e]) and the accounts it counted ([accounts], null when Android could not tell, or when it was
     * not asked). LOST only when the key is not on this phone and an account of the app is: then nothing opens the file any
     * more, and the user is asked. A Keystore that failed, or an Android that cannot say whether an account is here, may
     * answer at the next start ([reason] has the one that does not). Pure, for the tests.
     */
    internal fun reasonOf(e: Exception, accounts: Int?): DataRecovery.Reason =
        if (e is AEADBadTagException && accounts != null) DataRecovery.Reason.LOST else DataRecovery.Reason.NOT_ANSWERING

    /**
     * The app's accounts on the phone, for [ownPassphrase], and what it was told. None for a file that is not encrypted,
     * or not there: a passphrase that opens nothing is replaced whoever is signed in (2.2.10: a start-over cut short after
     * the file went; until then the app went on without encryption, at that start and every later one).
     */
    private class AccountsHere(private val context: Context, private val alreadyEncrypted: Boolean) {
        var counted: Int? = null
            private set

        fun count(): Int? = (if (alreadyEncrypted) accountsHere(context) else 0).also { counted = it }
    }

    /** True when the file still carries SQLite's plaintext header. */
    private fun isPlaintext(dbFile: File): Boolean = try {
        val head = ByteArray(SQLITE_MAGIC.size)
        dbFile.inputStream().use { it.read(head) }
        head.contentEquals(SQLITE_MAGIC)
    } catch (e: Exception) {
        SyncLog.w(TAG, "Could not read the database header: ${e.message}")
        false
    }

    /**
     * Puts the checked copy into place that a version before 2.2.11 left beside no database, ended between deleting the old file and
     * renaming it ([convertInPlace]; B-127). Only one that opens with [passphrase] and has its schema version, which goes in last.
     */
    private fun adoptLeftCopy(dbFile: File, passphrase: ByteArray): Boolean {
        val tmp = File(dbFile.parentFile, TMP_NAME)
        if (!tmp.exists()) return false
        val complete = try {
            net.zetetic.database.sqlcipher.SQLiteDatabase.openDatabase(
                tmp.absolutePath, passphrase.copyOf(), null, net.zetetic.database.sqlcipher.SQLiteDatabase.OPEN_READWRITE, null,
            ).use { it.version > 0 && tableCounts(it).isNotEmpty() }
        } catch (e: Exception) {
            false
        }
        val adopted = complete && tmp.renameTo(dbFile)
        SyncLog.w(TAG, "No sync database, but an encrypted copy of one: " + if (adopted) "put into place" else "it cannot be used")
        return adopted
    }

    /**
     * Copies every table into a new encrypted file, then puts it in place of the old one.
     *
     * Copying the schema and rows does not carry the schema version (`PRAGMA user_version`), and
     * Room reads that first: left at zero it would take a fully migrated database for a brand new
     * one, run every migration from scratch and fail on the first `ALTER TABLE` for a column that
     * is already there. So it is carried over explicitly.
     */
    private fun convertInPlace(context: Context, dbFile: File, passphrase: ByteArray): Boolean {
        val tmp = File(dbFile.parentFile, TMP_NAME)
        listOf(tmp, File(tmp.absolutePath + "-wal"), File(tmp.absolutePath + "-shm"))
            .forEach { if (it.exists()) it.delete() }

        var plain: net.zetetic.database.sqlcipher.SQLiteDatabase? = null
        var enc: net.zetetic.database.sqlcipher.SQLiteDatabase? = null
        try {
            // The overload that takes no key issues no PRAGMA key, which is what lets SQLCipher
            // read a file that is still plain SQLite.
            plain = net.zetetic.database.sqlcipher.SQLiteDatabase.openDatabase(
                dbFile.absolutePath,
                null as net.zetetic.database.sqlcipher.SQLiteDatabase.CursorFactory?,
                net.zetetic.database.sqlcipher.SQLiteDatabase.OPEN_READWRITE,
            )
            val version = plain.version
            val expected = tableCounts(plain)

            enc = net.zetetic.database.sqlcipher.SQLiteDatabase.openOrCreateDatabase(
                tmp.absolutePath, passphrase.copyOf(), null, null,
            )

            // Deliberately NOT sqlcipher_export via ATTACH. SQLCipher hands each rawExecSQL a
            // connection from a pool, and an attached schema belongs to the one connection that
            // attached it, so the ATTACH was silently lost and the export wrote nothing at all:
            // no file, no error. Copying explicitly is a few more lines and every step of it can
            // be checked.
            val schema = mutableListOf<Pair<String, String>>()
            plain.rawQuery(
                "SELECT type, sql FROM sqlite_master WHERE sql IS NOT NULL AND name NOT LIKE 'sqlite_%'",
                null,
            ).use { c -> while (c.moveToNext()) schema.add(c.getString(0) to c.getString(1)) }
            // Tables before the indices and triggers that reference them.
            for ((type, sql) in schema.sortedBy { if (it.first == "table") 0 else 1 }) {
                enc.execSQL(sql)
            }

            enc.beginTransaction()
            try {
                for (table in expected.keys) copyTable(plain, enc, table)
                enc.setTransactionSuccessful()
            } finally {
                enc.endTransaction()
            }
            enc.version = version
            val actual = tableCounts(enc)
            enc.close()
            enc = null
            plain.close()
            plain = null

            val mismatch = expected.filter { (name, n) -> actual[name] != n }
            if (mismatch.isNotEmpty()) {
                SyncLog.e(TAG, "Encrypted copy is incomplete ($mismatch); keeping the original")
                tmp.delete()
                return false
            }
            if (!stampAndVerify(tmp, passphrase, version, expected)) {
                tmp.delete()
                return false
            }

            // The write-ahead log belongs to the file being replaced. Leaving it would let SQLite
            // replay plaintext pages over the new file, and it is also a copy of the very data
            // this is meant to stop leaving on disk.
            File(dbFile.absolutePath + "-wal").delete()
            File(dbFile.absolutePath + "-shm").delete()
            // Over the old file in one step (2.2.11, B-127): deleted first, an app ended in between was left with no database, and
            // the next start made an empty one beside the complete copy.
            if (!tmp.renameTo(dbFile)) {
                SyncLog.e(TAG, "Could not move the encrypted database into place; keeping the plaintext one")
                tmp.delete()
                return false
            }
            SyncLog.i(TAG, "Converted $actual to an encrypted database at schema $version")
            return true
        } catch (e: Exception) {
            SyncLog.e(TAG, "Converting the database to an encrypted one failed", e)
            try { enc?.close() } catch (_: Exception) {}
            try { plain?.close() } catch (_: Exception) {}
            tmp.delete()
            return false
        }
    }

    /** Copies one table row by row, carrying each value at whatever type SQLite reports. */
    private fun copyTable(
        from: net.zetetic.database.sqlcipher.SQLiteDatabase,
        to: net.zetetic.database.sqlcipher.SQLiteDatabase,
        table: String,
    ) {
        from.rawQuery("SELECT * FROM `$table`", null).use { c ->
            while (c.moveToNext()) {
                val values = android.content.ContentValues()
                for (i in 0 until c.columnCount) {
                    val name = c.getColumnName(i)
                    when (c.getType(i)) {
                        android.database.Cursor.FIELD_TYPE_NULL -> values.putNull(name)
                        android.database.Cursor.FIELD_TYPE_INTEGER -> values.put(name, c.getLong(i))
                        android.database.Cursor.FIELD_TYPE_FLOAT -> values.put(name, c.getDouble(i))
                        android.database.Cursor.FIELD_TYPE_BLOB -> values.put(name, c.getBlob(i))
                        else -> values.put(name, c.getString(i))
                    }
                }
                to.insertOrThrow(table, null, values)
            }
        }
    }

    /** Row counts per table, so the copy can be proved complete before the original is removed. */
    private fun tableCounts(db: net.zetetic.database.sqlcipher.SQLiteDatabase): Map<String, Long> {
        val counts = LinkedHashMap<String, Long>()
        val names = mutableListOf<String>()
        db.rawQuery(
            "SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'", null
        ).use { c -> while (c.moveToNext()) names.add(c.getString(0)) }
        for (name in names) {
            db.rawQuery("SELECT COUNT(*) FROM `$name`", null).use { c ->
                if (c.moveToFirst()) counts[name] = c.getLong(0)
            }
        }
        return counts
    }

    /**
     * Writes the schema version onto the new file and checks it holds everything the old one did.
     *
     * The copy carries tables and rows but not `PRAGMA user_version`, and Room reads that
     * before anything else: left at zero it would take a fully migrated database for a new one,
     * run every migration from the beginning and fail on the first `ALTER TABLE` for a column that
     * already exists.
     */
    private fun stampAndVerify(
        tmp: File,
        passphrase: ByteArray,
        version: Int,
        expected: Map<String, Long>,
    ): Boolean {
        var enc: net.zetetic.database.sqlcipher.SQLiteDatabase? = null
        return try {
            enc = net.zetetic.database.sqlcipher.SQLiteDatabase.openDatabase(
                tmp.absolutePath, passphrase.copyOf(), null,
                net.zetetic.database.sqlcipher.SQLiteDatabase.OPEN_READWRITE, null,
            )
            enc.version = version
            val actual = tableCounts(enc)
            val mismatch = expected.filter { (name, n) -> actual[name] != n }
            if (mismatch.isNotEmpty()) {
                SyncLog.e(TAG, "Encrypted copy is incomplete ($mismatch); keeping the original")
                return false
            }
            SyncLog.i(TAG, "Encrypted copy verified at schema $version: $actual")
            true
        } catch (e: Exception) {
            SyncLog.e(TAG, "Could not read back the encrypted copy; keeping the original", e)
            false
        } finally {
            try { enc?.close() } catch (_: Exception) {}
        }
    }

    /**
     * The stored passphrase, created on first use.
     *
     * Base64 of 32 random bytes, so it is 256 bits of entropy in an alphabet that never needs
     * escaping. [SecureStorage] seals it with the Keystore; if the Keystore is unavailable it
     * falls back to Base64 obfuscation and says so, which is weaker but still better than the
     * plaintext database this replaces.
     */
    private fun getOrCreatePassphrase(context: Context, alreadyEncrypted: Boolean): ByteArray {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        debugFault(prefs)?.let { throw it }
        prefs.getString(KEY_PASSPHRASE, null)?.let { stored ->
            // decryptOrThrow, never decrypt. The lenient reader answers a Keystore failure by
            // handing back the raw ciphertext mangled through UTF-8, with no exception and no log.
            // For most values that is a bad guess; for this one it is fatal, because convertInPlace
            // would encrypt with the guess, verify with the same guess so every check passes, and
            // then delete the only readable copy. A passphrase that cannot be read back is a
            // reason to leave the database alone.
            val recovered = try {
                SecureStorage.decryptOrThrow(stored)
            } catch (e: Exception) {
                SyncLog.w(TAG, "The stored database passphrase could not be decrypted (${e.javaClass.simpleName})")
                throw e
            }
            check(recovered.isNotEmpty()) { "Stored database passphrase could not be decrypted" }
            return recovered.toByteArray(Charsets.US_ASCII)
        }
        // Never a new one for a file that is encrypted already (2.2.10): it opens nothing there, SQLCipher takes the file for a
        // damaged one, and Room's answer to that is to delete it. The one that opened it is gone, as with a lost key.
        if (alreadyEncrypted) throw AEADBadTagException("no database passphrase is stored")
        val raw = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val generated = Base64.encodeToString(raw, Base64.NO_WRAP or Base64.NO_PADDING)
        // One that is not stored (a full storage) is not used either (2.2.10): the database this start made with it could never
        // be opened again. Without one the database stays plaintext until a later start can store it.
        check(prefs.edit().putString(KEY_PASSPHRASE, SecureStorage.encrypt(generated)).commit()) { "The database passphrase could not be stored" }
        SyncLog.i(TAG, "Generated a database passphrase")
        return generated.toByteArray(Charsets.US_ASCII)
    }

    /**
     * The passphrase [read] gives, or null when what is stored is another phone's, and the encrypted database with it
     * ([startOver]). One that could not be read is read once more, [READ_AGAIN_AFTER_MS] later: the Keystore may have failed
     * for a moment. That second read decides, and both of these have to hold, so that no ledger in use is ever given up:
     *  - It ends in an AEADBadTagException: the key that sealed the passphrase is not on this phone
     *    (SecureStorage.decryptOrThrow), or no passphrase is stored for the encrypted file ([getOrCreatePassphrase]), so
     *    nothing opens that database any more, whatever else may be wrong at this start. A Keystore that fails ends in
     *    another exception, and may answer at the next start.
     *  - The phone has no account of this app ([accounts], null when Android cannot tell). Android copies none to a new
     *    phone, and without one every row of the ledger belongs to an account that is not here, which the start would
     *    remove anyway (ProtonSyncApp). With one the app starts over only on the user's word ([startOverForUser]): its
     *    ledger is what stops a sync from deleting and recreating the address book.
     * Otherwise it throws what the second read threw, which [reasonOf] reads. [sleep] stands in for the thread in a JVM test.
     */
    internal fun ownPassphrase(
        read: () -> ByteArray,
        accounts: () -> Int?,
        sleep: (Long) -> Unit = { Thread.sleep(it) },
    ): ByteArray? = try {
        read()
    } catch (_: Exception) {
        sleep(READ_AGAIN_AFTER_MS)
        try {
            read()
        } catch (e: Exception) {
            if (e is AEADBadTagException && accounts() == 0) null else throw e
        }
    }

    /** How many accounts of this app, of both types, are on the phone, or null when Android cannot tell. */
    fun accountsHere(context: Context): Int? = try {
        val manager = AccountManager.get(context)
        val types = listOf(ProtonSyncApp.ACCOUNT_TYPE, ProtonSyncApp.ACCOUNT_TYPE_ADDRESS_BOOK)
        // While Android does not know the app's account types, it answers with an empty list as well.
        if (manager.authenticatorTypes.map { it.type }.containsAll(types)) types.sumOf { manager.getAccountsByType(it).size }
        else null
    } catch (e: Exception) {
        SyncLog.w(TAG, "Could not count the app's accounts: ${e.javaClass.simpleName}")
        null
    }

    /**
     * A new passphrase in place of one that opens nothing here ([ownPassphrase], [startOverForUser]), and a new database in
     * place of the encrypted one that only the old one opened. The file goes first: with only its passphrase gone, the file
     * would be one nothing opens, and the next start would ask the user again. A process that ends in between is no matter:
     * without the file, the next start replaces the passphrase by itself ([AccountsHere]). A plaintext file opens without
     * any passphrase, so it stays, and [prepare] encrypts it. [whose]: whose database it is, for the log.
     *
     * Not while the Keystore seals nothing: it may work again after a restart of the phone. Where it has failed through one
     * ([failsForGood]) the new passphrase is kept without it (SecureStorage.encrypt), as a fresh install on such a phone keeps
     * it, or nothing but Android's "Clear storage" would lead out of the recovery screen there.
     */
    private fun startOver(context: Context, alreadyEncrypted: Boolean, whose: String): ByteArray {
        if (alreadyEncrypted) {
            check(keystoreSeals(context) || failsForGood(context)) { "A sync database that does not open is not replaced while the Keystore seals nothing." }
            SyncLog.w(TAG, "The sync database is $whose; starting a new one")
            context.deleteDatabase(DB_NAME)
            check(!context.getDatabasePath(DB_NAME).exists()) { "A sync database that does not open could not be removed." }
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(KEY_PASSPHRASE).remove(KEY_DEBUG_FAULT).remove(KEY_FAILS_SINCE_BOOT).commit()
        return getOrCreatePassphrase(context, alreadyEncrypted = false)
    }

    /**
     * Whether the Keystore seals a value now, as it has to for the new passphrase of a start-over, asked before anything
     * goes: before Android 12, one that does not answer can look like one without the key.
     */
    fun keystoreSeals(context: Context): Boolean =
        !debugFaultIs(context, "dead") && SecureStorage.isHardwareEncrypted(SecureStorage.encrypt(DB_NAME))

    /**
     * The user's own start-over (recovery.StartOver, "Sign in again" on the recovery screen): the database nothing opens any
     * more and its passphrase go, for the next start to begin with new ones. Throws when they could not be replaced; the
     * app is then where it was, or the next start finishes it ([startOver]).
     */
    fun startOverForUser(context: Context) {
        startOver(context, alreadyEncrypted = true, whose = "one whose key this phone has lost, and the user starts over")
    }

    /**
     * Debug builds only, the data-key verb (tools/debug/sync-debug.sh): from the next start on it is as if the key was gone
     * ("lost"), the Keystore failed to read the passphrase ("silent") and to seal anything too ("dead"), or this copy of the
     * app lacked SQLCipher ("incomplete"); null ends it. The passphrase, its key and the database stay as they are, until a
     * start-over replaces them.
     */
    fun setDebugFault(context: Context, fault: String?) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .apply { if (fault == null) remove(KEY_DEBUG_FAULT) else putString(KEY_DEBUG_FAULT, fault) }.commit()
    }

    private fun debugFault(prefs: SharedPreferences): Exception? = if (!BuildConfig.DEBUG) null else {
        when (prefs.getString(KEY_DEBUG_FAULT, null)) {
            "lost" -> AEADBadTagException("the data-key verb: lost")
            "silent", "dead" -> UnrecoverableKeyException("the data-key verb")
            else -> null
        }
    }

    private fun debugFaultIs(context: Context, fault: String): Boolean =
        BuildConfig.DEBUG && context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_DEBUG_FAULT, null) == fault

    private fun loadNativeLibrary(context: Context): Boolean = !debugFaultIs(context, "incomplete") && loadNativeLibrary()

    private fun loadNativeLibrary(): Boolean = try {
        System.loadLibrary("sqlcipher")
        true
    } catch (e: Throwable) {
        // An ABI this build does not carry. Syncing unencrypted is a real loss of protection, but
        // it is a loss the user can still recover from; refusing to open the database is not.
        SyncLog.e(TAG, "SQLCipher native library unavailable; the database stays unencrypted", e)
        false
    }
}
