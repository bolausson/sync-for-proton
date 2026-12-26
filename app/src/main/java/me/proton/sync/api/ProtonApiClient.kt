package me.proton.sync.api

import me.proton.sync.api.models.*
import retrofit2.Response
import retrofit2.http.*

/**
 * Proton's REST API.
 *
 * `@Tag accountName` names the app account a call is for, so [AuthInterceptor] can attach that
 * account's token and [TokenRefreshAuthenticator] can refresh it on a 401. It is an OkHttp request
 * TAG, which lives only on the phone: it is never sent. Read it with [protonAccountName].
 *
 * Retrofit keys a @Tag by the parameter's declared type, here String, and refuses a second String
 * @Tag on one method. So no other String @Tag may be added to this interface; anything else that
 * needs a tag gets a type of its own.
 *
 * Up to 1.11.4 this was an `X-Proton-Account-Name` request header. That sent the display name the
 * user chose for the account to Proton on every request, and OkHttp refuses non-ASCII header values,
 * so an account named, say, "Büro" failed every call with IllegalArgumentException and never synced.
 */
interface ProtonApiClient {

    // Auth (v4 endpoints)
    // The sign-in screen that sends them, as a tag of its own type (never sent): a human verification answered for
    // one of these calls goes with that screen's retry only (HumanVerification.SignInOwner). Null for the debug probes.
    // The calls after the password (the second factor, and the user information, key salts and addresses a sign-in
    // reads) carry it too, and go out with the screen's own attempt (SignInOwner.session), never the account's session.
    @POST("auth/v4/info")
    suspend fun getAuthInfo(
        @Tag owner: HumanVerification.SignInOwner?,
        @Body body: Map<String, String>,
    ): Response<AuthInfoResponse>

    @POST("auth/v4")
    suspend fun authenticate(
        @Tag owner: HumanVerification.SignInOwner?,
        @Body body: SrpAuthRequest,
    ): Response<AuthResponse>

    /**
     * Revoke THIS session. Matched to Proton's own Go client (go-proton-api `AuthDelete`).
     *
     * Deliberately the singular route. `DELETE auth/v4/sessions` revokes the user's OTHER sessions,
     * which would sign them out of Proton web and every other device: emphatically not what removing
     * one account from this app should do.
     */
    @DELETE("auth/v4")
    suspend fun revokeSession(
        @Tag accountName: String,
        // Passed explicitly rather than left to the interceptor to look up. This call is made WHILE the
        // account is being removed, so by the time it runs the session it needs may already be gone from
        // the session manager. Carrying the credentials on the request makes the ordering irrelevant.
        @Header("Authorization") authorization: String,
        @Header("x-pm-uid") uid: String
    ): Response<Map<String, Any>>

    @POST("auth/v4/2fa")
    suspend fun submitTwoFactor(
        @Tag accountName: String? = null,
        @Tag owner: HumanVerification.SignInOwner? = null,
        @Body body: TwoFactorRequest
    ): Response<Map<String, Any>>

    @POST("auth/v4/refresh")
    suspend fun refreshToken(@Body body: RefreshTokenRequest): Response<RefreshTokenResponse>

    // User / keys. A sign-in's reads carry its screen (owner, see Auth above); everyone else's leave it null.
    @GET("users")
    suspend fun getUser(
        @Tag accountName: String? = null,
        @Tag owner: HumanVerification.SignInOwner? = null,
    ): Response<UserResponse>

    @GET("core/v4/keys/salts")
    suspend fun getKeySalts(
        @Tag accountName: String? = null,
        @Tag owner: HumanVerification.SignInOwner? = null,
    ): Response<KeySaltsResponse>

    @GET("addresses")
    suspend fun getAddresses(
        @Tag accountName: String? = null,
        @Tag owner: HumanVerification.SignInOwner? = null,
    ): Response<AddressesResponse>

    // Contacts
    @GET("contacts/v4")
    suspend fun getContacts(
        @Tag accountName: String,
        @Query("Page") page: Int = 0,
        @Query("PageSize") pageSize: Int = 100
    ): Response<ContactListResponse>

    @GET("contacts/v4/{contactId}")
    suspend fun getContact(
        @Tag accountName: String,
        @Path("contactId") contactId: String
    ): Response<ContactDetailResponse>

    @POST("contacts/v4")
    suspend fun createContacts(
        @Tag accountName: String,
        @Body body: CreateContactRequest
    ): Response<Map<String, Any>>

    @PUT("contacts/v4/{contactId}")
    suspend fun updateContact(
        @Tag accountName: String,
        @Path("contactId") contactId: String,
        @Body body: UpdateContactRequest
    ): Response<Map<String, Any>>

    @GET("core/v4/labels")
    suspend fun getContactLabels(
        @Tag accountName: String,
        @Query("Type") type: Int = 2
    ): Response<ContactLabelsResponse>

    @PUT("contacts/v4/delete")
    suspend fun deleteContacts(
        @Tag accountName: String,
        @Body body: DeleteContactsRequest
    ): Response<Map<String, Any>>

    /**
     * The bulk export at the route Proton's web client calls (WebClients api/contacts.ts queryContactExport). Called
     * through [exportContacts], which falls back to [exportContactsShortRoute] on a 404.
     */
    @GET("contacts/v4/contacts/export")
    suspend fun exportContactsRoute(
        @Tag accountName: String,
        @Query("Page") page: Int = 0,
        @Query("PageSize") pageSize: Int = 50
    ): Response<ContactExportResponse>

    /** The same export at the short route this app called until 2.2.7, which no Proton client calls (B-099). */
    @GET("contacts/v4/export")
    suspend fun exportContactsShortRoute(
        @Tag accountName: String,
        @Query("Page") page: Int = 0,
        @Query("PageSize") pageSize: Int = 50
    ): Response<ContactExportResponse>

    @POST("core/v4/labels")
    suspend fun createContactLabel(
        @Tag accountName: String,
        @Body body: CreateLabelRequest
    ): Response<Map<String, Any>>

    @PUT("core/v4/labels/{labelId}")
    suspend fun updateContactLabel(
        @Tag accountName: String,
        @Path("labelId") labelId: String,
        @Body body: UpdateLabelRequest
    ): Response<Map<String, Any>>

    @DELETE("core/v4/labels/{labelId}")
    suspend fun deleteContactLabel(
        @Tag accountName: String,
        @Path("labelId") labelId: String
    ): Response<Map<String, Any>>

    @PUT("contacts/v4/contacts/emails/label")
    suspend fun labelContactEmails(
        @Tag accountName: String,
        @Body body: LabelContactEmailsRequest
    ): Response<Map<String, Any>>

    @PUT("contacts/v4/contacts/emails/unlabel")
    suspend fun unlabelContactEmails(
        @Tag accountName: String,
        @Body body: LabelContactEmailsRequest
    ): Response<Map<String, Any>>

    // Calendar
    @GET("calendar/v1")
    suspend fun getCalendars(
        @Tag accountName: String
    ): Response<CalendarListResponse>

    /**
     * The account's calendar settings, read for DefaultCalendarID only: the calendar Proton treats as the
     * default becomes the phone's primary calendar (PrimaryCalendarChooser). The calendar sync and the account
     * card's Default calendar row read it through CalendarUserSettingsFetch.read; the row changes it with
     * [updateCalendarUserSettings] (CalendarUserSettingsFetch.write). The route Proton's Android calendar uses;
     * [getCalendarUserSettingsV1] is the fallback for when it is gone.
     */
    @GET("settings/calendar")
    suspend fun getCalendarUserSettings(
        @Tag accountName: String
    ): Response<CalendarUserSettingsResponse>

    /**
     * [getCalendarUserSettings] at the route Proton's web client moved to on 2026-12-07 (same answer). Only the
     * fallback when the older route answers 404: on 2026-12-07 the API answered this one with 400, Code 2061.
     */
    @GET("calendar/v1/user-settings")
    suspend fun getCalendarUserSettingsV1(
        @Tag accountName: String
    ): Response<CalendarUserSettingsResponse>

    /** [updateCalendarUserSettings] at the route Proton's web client moved to; the fallback on a 404 (see above). */
    @PUT("calendar/v1/user-settings")
    suspend fun updateCalendarUserSettingsV1(
        @Tag accountName: String,
        @Body body: UpdateCalendarUserSettingsRequest
    ): Response<CalendarUserSettingsResponse>

    /**
     * Changes the account's calendar settings. Proton takes a partial body, so only the fields sent change
     * (WebClients api/calendars.ts updateCalendarUserSettings; Proton's Android calendar SettingsApiImpl,
     * updateCalendarUserDefaultCalendarId), and it answers in the shape of [getCalendarUserSettings]. No Proton
     * client wraps it in a password or unlock step. The only caller is DefaultCalendarService.save, which sends
     * DefaultCalendarID alone.
     */
    @PUT("settings/calendar")
    suspend fun updateCalendarUserSettings(
        @Tag accountName: String,
        @Body body: UpdateCalendarUserSettingsRequest
    ): Response<CalendarUserSettingsResponse>

    /**
     * Proton's CalendarEventsQuery partitions events into 4 buckets (PartDayInsideWindow=0,
     * PartDayBeforeWindow=1, FullDayInsideWindow=2, FullDayBeforeWindow=3). Callers MUST
     * iterate Type=0..3 and merge to retrieve every event in the window — see
     * proton-calendar's getPaginatedEvents.ts. Timezone is also required.
     */
    @GET("calendar/v1/{calendarId}/events")
    suspend fun getCalendarEvents(
        @Tag accountName: String,
        @Path("calendarId") calendarId: String,
        @Query("Page") page: Int = 0,
        @Query("PageSize") pageSize: Int = 100,
        @Query("Start") start: Long? = null,
        @Query("End") end: Long? = null,
        @Query("Timezone") timezone: String? = null,
        @Query("Type") type: Int? = null,
        @Query("MetaDataOnly") metaDataOnly: Int? = null
    ): Response<CalendarEventListResponse>

    /**
     * The events of one [uid] in a calendar, a series' edited occurrences included, whole and whatever their dates: no window
     * and no Type (Proton web's getAllEventsByUID, queryEvents with GetEventByUIDArguments). Asked for a new event whose
     * create had no answer (calendar.SentCreate, 2.2.10).
     */
    @GET("calendar/v1/{calendarId}/events")
    suspend fun getCalendarEventsByUid(
        @Tag accountName: String,
        @Path("calendarId") calendarId: String,
        @Query("UID") uid: String,
        @Query("Page") page: Int,
        @Query("PageSize") pageSize: Int
    ): Response<CalendarEventListResponse>

    @GET("calendar/v1/{calendarId}/modelevents/latest")
    suspend fun getCalendarModelEventLatest(
        @Tag accountName: String,
        @Path("calendarId") calendarId: String
    ): Response<Map<String, Any>>

    /**
     * What changed in a calendar since [cursor], a counter [getCalendarModelEventLatest] or this gave: the feed Proton's web and
     * Android calendars read (calendar.CalendarChanges, 2.3.4, B-146). HTTP 400 for a cursor Proton does not know.
     */
    @GET("calendar/v1/{calendarId}/modelevents/{cursor}")
    suspend fun getCalendarModelEvents(
        @Tag accountName: String,
        @Path("calendarId") calendarId: String,
        @Path("cursor") cursor: String
    ): Response<CalendarModelEventsResponse>

    @GET("calendar/v1/{calendarId}/events/{eventId}")
    suspend fun getCalendarEvent(
        @Tag accountName: String,
        @Path("calendarId") calendarId: String,
        @Path("eventId") eventId: String
    ): Response<CalendarEventDetailResponse>

    /** The guests past an event's first page (its AttendeesInfo.MoreAttendees is 1), from [page] 1 on. */
    @GET("calendar/v1/{calendarId}/events/{eventId}/attendees")
    suspend fun getCalendarEventAttendees(
        @Tag accountName: String,
        @Path("calendarId") calendarId: String,
        @Path("eventId") eventId: String,
        @Query("Page") page: Int
    ): Response<CalendarEventAttendeesResponse>

    /**
     * Returns the total count of events in a calendar — no date window required.
     * Used by the hybrid fetch dispatcher to decide between chunked /events
     * (good for dense calendars) and /events/ids + per-event GETs (good for
     * sparse calendars). Response: `{"Code": 1000, "Total": N}`.
     */
    @GET("calendar/v1/{calendarId}/events/count")
    suspend fun getCalendarEventsCount(
        @Tag accountName: String,
        @Path("calendarId") calendarId: String
    ): Response<Map<String, Any>>

    /**
     * Returns event IDs for a calendar, paginated by `AfterID` cursor — no date
     * window. Server cap on `Limit` is 100. Response: `{"Code":1000,"IDs":[...]}`.
     */
    @GET("calendar/v1/{calendarId}/events/ids")
    suspend fun getCalendarEventIds(
        @Tag accountName: String,
        @Path("calendarId") calendarId: String,
        @Query("Limit") limit: Int = 100,
        @Query("AfterID") afterId: String? = null
    ): Response<Map<String, Any>>

    @GET("calendar/v1/{calendarId}/bootstrap")
    suspend fun getCalendarBootstrap(
        @Tag accountName: String,
        @Path("calendarId") calendarId: String
    ): Response<Map<String, Any>>

    @GET("calendar/v1/{calendarId}/keys")
    suspend fun getCalendarKeys(
        @Tag accountName: String,
        @Path("calendarId") calendarId: String
    ): Response<CalendarKeyResponse>

    @GET("calendar/v1/{calendarId}/passphrase")
    suspend fun getCalendarPassphrase(
        @Tag accountName: String,
        @Path("calendarId") calendarId: String
    ): Response<CalendarPassphraseResponse>

    /**
     * An invitation from another Proton account taken over into the calendar (2.2.11; WebClients upgradeP2PInvite): the event's key
     * wrapped to the calendar's key. Before it Proton refuses this member's personal part. Answers `{Code, Event}`.
     */
    @PUT("calendar/v1/{calendarId}/events/{eventId}/upgrade")
    suspend fun upgradeEvent(
        @Tag accountName: String,
        @Path("calendarId") calendarId: String,
        @Path("eventId") eventId: String,
        @Body body: me.proton.sync.api.models.UpgradeEventRequest
    ): Response<Map<String, Any>>

    @PUT("calendar/v1/{calendarId}/events/{eventId}/attendees/{attendeeId}")
    suspend fun updateAttendeeStatus(
        @Tag accountName: String,
        @Path("calendarId") calendarId: String,
        @Path("eventId") eventId: String,
        @Path("attendeeId") attendeeId: String,
        @Body body: okhttp3.RequestBody
    ): Response<Map<String, Any>>

    /**
     * A guest's deletion of a single edit ([eventId]) of a repeating event it was invited to, as Proton web sends it
     * (2.2.10, calendar.GuestExclusions; WebClients attendeeDeleteSingleEdit): the body's `CalendarEventContent` is the
     * series' signed calendar card with the occurrence excluded. Proton deletes the single edit and keeps the exclusion in
     * the guest's copy of the series, which it answers with (`{Code, Event}`).
     */
    @PUT("calendar/v1/{calendarId}/events/{eventId}/attendee_delete_single_edit")
    suspend fun attendeeDeleteSingleEdit(
        @Tag accountName: String,
        @Path("calendarId") calendarId: String,
        @Path("eventId") eventId: String,
        @Body body: okhttp3.RequestBody
    ): Response<Map<String, Any>>

    /**
     * This calendar's default reminders, used by every event that has no `Notifications` of its
     * own, which is most of them. Without these the phone shows no reminders on events where
     * Proton's own UI shows the calendar defaults.
     */
    @GET("calendar/v1/{calendarId}/settings")
    suspend fun getCalendarSettings(
        @Tag accountName: String,
        @Path("calendarId") calendarId: String
    ): Response<CalendarSettingsResponse>

    /**
     * Update only THIS member's personal part of an event: their reminders and their per-event
     * colour. Both are per-member data and neither is inside the encrypted iCal.
     *
     * This is deliberately separate from the events/sync payload below. A sync update carries the
     * attendee list, and a member who is not the organiser is not allowed to touch that, so Proton
     * rejects the whole thing with code 2011 "Not allowed to update attendee list". Routing
     * personal data here means a guest on a shared calendar can still set their own reminder or
     * colour on an event they cannot otherwise modify. Mirrors Proton's own client, which calls
     * PUT .../events/{id}/personal with exactly {Notifications, Color}
     * (android-calendar 2.33.0, CalendarsApiImpl.updateEventPersonalPart).
     */
    @PUT("calendar/v1/{calendarId}/events/{eventId}/personal")
    suspend fun updateEventPersonalPart(
        @Tag accountName: String,
        @Path("calendarId") calendarId: String,
        @Path("eventId") eventId: String,
        @Body body: UpdateEventPersonalPartRequest
    ): Response<Map<String, Any>>

    @PUT("calendar/v1/{calendarId}/events/sync")
    suspend fun syncCalendarEvents(
        @Tag accountName: String,
        @Path("calendarId") calendarId: String,
        @Body body: CalendarEventSyncRequest
    ): Response<Map<String, Any>>

    /** [syncCalendarEvents] for a new event, which goes out once ([SendOnce]; calendar.SentCreate, 2.2.10). */
    @PUT("calendar/v1/{calendarId}/events/sync")
    suspend fun createCalendarEvent(
        @Tag accountName: String,
        @Path("calendarId") calendarId: String,
        @Body body: CalendarEventSyncRequest,
        @Tag once: SendOnce
    ): Response<Map<String, Any>>

    // Mail — calendar invitation sending via draft+send flow
    @POST("mail/v4/messages")
    suspend fun createDraft(
        @Tag accountName: String,
        @Body body: okhttp3.RequestBody
    ): Response<Map<String, Any>>

    /** One message, asked whether it was sent (DraftSending). */
    @GET("mail/v4/messages/{id}")
    suspend fun getMessage(@Tag accountName: String, @Path("id") id: String): Response<Map<String, Any>>

    @POST("mail/v4/messages/{draftId}")
    suspend fun sendDraft(
        @Tag accountName: String,
        @Path("draftId") draftId: String,
        @Body body: okhttp3.RequestBody
    ): Response<Map<String, Any>>

    @Multipart
    @POST("mail/v4/attachments")
    suspend fun uploadAttachment(
        @Tag accountName: String,
        @Part("MessageID") messageId: okhttp3.RequestBody,
        @Part("Filename") filename: okhttp3.RequestBody,
        @Part("MIMEType") mimeType: okhttp3.RequestBody,
        @Part("ContentID") contentId: okhttp3.RequestBody,
        @Part keyPackets: okhttp3.MultipartBody.Part,
        @Part dataPacket: okhttp3.MultipartBody.Part,
        @Part signature: okhttp3.MultipartBody.Part
    ): Response<Map<String, Any>>

    @HTTP(method = "PUT", path = "mail/v4/messages/delete", hasBody = true)
    suspend fun deleteMessages(
        @Tag accountName: String,
        @Body body: okhttp3.RequestBody
    ): Response<Map<String, Any>>

    /**
     * A guest's public keys as Proton's web asks for them (2.2.10, review finding INV-6; WebClients getAllPublicKeys in
     * getAndVerifyApiKeys): `Address.Keys` (PublicKey, Flags, Source, Primary), `CatchAll`, `Unverified` and `ProtonMX`,
     * read by GuestKeyChoice for invitations and shared events. [internalOnly] 1 asks for Proton's own keys only, as the
     * web asks again about a Proton address with end-to-end encryption off for mail. Not to be confused with
     * calendar/v1/{calendarID}/keys/all, a calendar's keys for reactivation, which is admin-only.
     */
    @GET("core/v4/keys/all")
    suspend fun getAllPublicKeys(
        @Tag accountName: String,
        @Query("Email") email: String,
        @Query("InternalOnly") internalOnly: Int
    ): Response<Map<String, Any>>

    // The older public key route (the unprefixed alias of core/v4/keys). Up to 2.2.9 the only one the app asked; since
    // 2.2.10 asked only when keys/all fails (calendar.GuestKeyLookup). Proton Mail Bridge (go-proton-api GetPublicKeys)
    // still calls it.
    @GET("keys")
    suspend fun getPublicKeys(
        @Tag accountName: String,
        @Query("Email") email: String
    ): Response<Map<String, Any>>
}
