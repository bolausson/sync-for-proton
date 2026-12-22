package me.proton.sync.api

import com.google.gson.Gson
import me.proton.sync.api.models.CalendarEventSyncData
import me.proton.sync.api.models.EventNotification
import me.proton.sync.api.models.UpdateEventPersonalPartRequest
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.io.File

/**
 * The body of `PUT .../events/{id}/personal` (2.2.10, the second round's review, F2). "Use the calendar's defaults" is a
 * null `Notifications`, and Gson's default leaves a null field out: the body went as `{}` or `{"Color":...}`, which Proton's
 * clients never send (web getUpdatePersonalEventPayload writes `Notifications: null`; Proton's Android calendar's request
 * has no default for the field), and how Proton reads it was never measured. Now the field always goes, null included,
 * and `Color` is still left out when there is none, so a row without a colour never clears Proton's.
 */
class PersonalPartBodyTest {

    /** The body as the app's Retrofit sends it: GsonConverterFactory.create(), as NetworkModule builds it. */
    private fun sent(body: UpdateEventPersonalPartRequest): String {
        val retrofit = Retrofit.Builder().baseUrl("https://example.test/").addConverterFactory(GsonConverterFactory.create()).build()
        val converter = retrofit.requestBodyConverter<UpdateEventPersonalPartRequest>(
            UpdateEventPersonalPartRequest::class.java, emptyArray(), emptyArray()
        )
        val buffer = Buffer()
        converter.convert(body)!!.writeTo(buffer)
        return buffer.readUtf8()
    }

    @Test
    fun `the calendar's defaults go as an explicit null, a colour only when there is one`() {
        assertEquals("""{"Notifications":null}""", sent(UpdateEventPersonalPartRequest(notifications = null, color = null)))
        assertEquals("""{"Notifications":null,"Color":"#8080FF"}""", sent(UpdateEventPersonalPartRequest(null, "#8080FF")))
        assertEquals("""{"Notifications":[]}""", sent(UpdateEventPersonalPartRequest(emptyList(), null)))
        assertEquals(
            """{"Notifications":[{"Type":1,"Trigger":"-PT15M"},{"Type":0,"Trigger":"PT12H"}],"Color":"#3CBB3A"}""",
            sent(UpdateEventPersonalPartRequest(listOf(EventNotification(1, "-PT15M"), EventNotification(0, "PT12H")), "#3CBB3A"))
        )
        // A plain Gson writes it the same, and the writer's own setting is left as it was for the fields after it.
        assertEquals("""{"Notifications":null}""", Gson().toJson(UpdateEventPersonalPartRequest()))
    }

    @Test
    fun `other bodies keep Gson's default, leaving their null fields out`() {
        val json = Gson().toJson(CalendarEventSyncData(notifications = null, color = null))
        assertTrue(json, !json.contains("Notifications") && !json.contains("Color"))
    }

    @Test
    fun `the release build keeps the writer, which Gson finds by its annotation`() {
        val rules = File("proguard-rules.pro").readText()
        // The writer is a nested class of the model, so the models' keep rule covers it, and the annotation is kept.
        assertTrue(rules.contains("-keep class me.proton.sync.api.models.** { *; }"))
        assertTrue(rules.contains("-keepattributes *Annotation*"))
        val model = File("src/main/java/me/proton/sync/api/models/CalendarApiModels.kt").readText()
        assertTrue(model.contains("@JsonAdapter(UpdateEventPersonalPartRequest.Json::class)\ndata class UpdateEventPersonalPartRequest("))
    }
}
