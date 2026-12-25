package me.proton.sync.backup

import kotlinx.coroutines.runBlocking
import me.proton.sync.account.AccountSessionManager
import me.proton.sync.api.ProtonApiClient
import me.proton.sync.crypto.CalendarDecryptor
import me.proton.sync.crypto.ContactDecryptor
import me.proton.sync.crypto.KeyManager
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.ResponseBody.Companion.toResponseBody
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.io.File
import java.io.OutputStream
import java.util.Base64
import java.util.Random

/** A large backup, made in a JVM of its own with a small heap ([BackupMemoryTest]). Made-up data only. */
object BackupHeapProbe {
    private const val ACCOUNT = "user@example.test"

    fun api(contacts: Int, photoBytes: Int, events: Int, asked: (String) -> Unit = {}): ProtonApiClient {
        val eventIds = (1..events).map { "ev%06d".format(it) }
        val people = (1..contacts).map { "co%06d".format(it) }
        val at = eventIds.withIndex().associate { it.value to it.index }
        fun event(id: String): String {
            val n = at.getValue(id)
            val text = "Made-up description of event $n. ".repeat(12)
            return """{"Code":1000,"Event":{"ID":"$id","CalendarID":"cal","CreateTime":1,"LastEditTime":1,"StartTime":1767225600,"EndTime":1767229200,"FullDay":0,"UID":"$id@example.test","IsOrganizer":1,
            "SharedEvents":[{"Type":0,"Data":"BEGIN:VCALENDAR\r\nBEGIN:VEVENT\r\nUID:$id@example.test\r\nDTSTAMP:20260101T000000Z\r\nDTSTART;TZID=Europe/Berlin:20260101T000000\r\nDTEND;TZID=Europe/Berlin:20260101T010000\r\nSUMMARY:Event $n\r\nLOCATION:Room $n\r\nDESCRIPTION:$text\r\nEND:VEVENT\r\nEND:VCALENDAR"}],"CalendarEvents":[],"Notifications":[{"Type":1,"Trigger":"-PT15M"}]}}"""
        }
        fun contact(id: String): String {
            val photo = if (photoBytes == 0) "" else "PHOTO:data:image/jpeg;base64," + Base64.getEncoder().encodeToString(ByteArray(photoBytes).also { Random(id.hashCode().toLong()).nextBytes(it); it[0] = -1; it[1] = -40 }) + "\\r\\n"
            return """{"ID":"$id","Name":"n","UID":"u","Cards":[{"Type":0,"Data":"BEGIN:VCARD\r\nVERSION:4.0\r\nFN:Person $id\r\nEMAIL:$id@example.test\r\nTEL:+12025550100\r\n${photo}NOTE:Made-up note\r\nEND:VCARD"}]}"""
        }
        val wire = Interceptor { chain ->
            val url = chain.request().url
            val path = url.encodedPath
            asked(path)
            val page = url.queryParameter("Page")?.toInt() ?: 0
            val body = when {
                path.endsWith("/calendar/v1") -> """{"Code":1000,"Calendars":[{"ID":"cal","Name":"Private","Type":0,"Display":1,"Flags":0,"Members":[]}]}"""
                path.endsWith("/keys") -> """{"Code":1000,"Keys":[{"ID":"k","CalendarID":"cal","PrivateKey":"made-up","PassphraseID":"p","Flags":3}]}"""
                path.endsWith("/passphrase") -> """{"Code":1000,"Passphrase":{"ID":"p","Flags":1,"MemberPassphrases":[]}}"""
                path.endsWith("/events/ids") -> {
                    val from = url.queryParameter("AfterID")?.let { at.getValue(it) + 1 } ?: 0
                    """{"Code":1000,"IDs":[${eventIds.subList(from, minOf(from + 100, events)).joinToString(",") { "\"$it\"" }}]}"""
                }
                path.contains("/events/") -> event(path.substringAfterLast('/'))
                path.endsWith("/contacts/v4") -> """{"Code":1000,"Total":${people.size},"Contacts":[${people.drop(page * 100).take(100).joinToString(",") { """{"ID":"$it","Name":"n","UID":"u"}""" }}]}"""
                path.endsWith("/export") -> """{"Code":1000,"Contacts":[${people.drop(page * 50).take(50).joinToString(",") { contact(it) }}]}"""
                else -> """{"Code":1000,"Contact":${contact(path.substringAfterLast('/'))}}"""
            }
            okhttp3.Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("m").body(body.toResponseBody("application/json".toMediaType())).build()
        }
        return Retrofit.Builder().baseUrl("https://mail-api.proton.me/").client(OkHttpClient.Builder().addInterceptor(wire).build())
            .addConverterFactory(GsonConverterFactory.create()).build().create(ProtonApiClient::class.java)
    }

    fun keys(): KeyManager {
        val type = Class.forName("sun.misc.Unsafe")
        val unsafe = type.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        return KeyManager(AccountSessionManager(type.getMethod("allocateInstance", Class::class.java).invoke(unsafe, android.accounts.AccountManager::class.java) as android.accounts.AccountManager))
    }

    /** contacts <n> <photo bytes> | calendars <n> | archive <MB>, in the folder given last. */
    @JvmStatic
    fun main(args: Array<String>) {
        val n = args[1].toInt()
        val patience = BackupPatience(now = { 0 }, pause = { })
        val said = try {
            BackupSpool(File(args.last())).use { spool ->
                when (args[0]) {
                    "contacts" -> {
                        val part = spool.part()
                        val r = runBlocking { ContactsBackupBuilder(api(n, args[2].toInt(), 0), ContactDecryptor(keys()), patience).buildVcf(ACCOUNT, part) }
                        "OK ${r.count} ${size(part)}"
                    }
                    "calendars" -> {
                        val r = runBlocking { CalendarBackupBuilder(api(0, 0, n), CalendarDecryptor(keys()), { true }, patience = patience).buildAll(ACCOUNT, spool) }
                        "OK ${r.calendars.single().eventCount} ${size(r.calendars.single().ics)}"
                    }
                    // There and back: what a run does with its files, and "Decrypt a backup" with the archive.
                    else -> {
                        val part = spool.part()
                        val chunk = ByteArray(1 shl 20).also { Random(1).nextBytes(it) }
                        part.write().use { out -> repeat(n) { out.write(chunk) } }
                        val archive = spool.part()
                        val zip = spool.part()
                        BackupArchiveCrypto.encrypt(mapOf("user@example.test/contacts.vcf" to part), "made-up".toCharArray(), archive, MadeUpPassword)
                        archive.open().use { BackupArchiveCrypto.decrypt(it, "made-up".toCharArray(), zip, MadeUpPassword) }
                        var bytes = 0L
                        BackupArchiveCrypto.unzip(zip) { _, content -> bytes += Counting().also { content.copyTo(it) }.bytes }
                        "OK $n $bytes"
                    }
                }
            }
        } catch (e: OutOfMemoryError) {
            "OOM"
        }
        println(said)
        System.exit(0)
    }

    private fun size(part: BackupPart): Long = Counting().also { part.copyTo(it) }.bytes

    private class Counting : OutputStream() {
        var bytes = 0L
        override fun write(b: Int) { bytes++ }
        override fun write(b: ByteArray, off: Int, len: Int) { bytes += len }
    }
}
