package me.proton.sync.api

import me.proton.sync.SyncLog
import me.proton.sync.api.models.ContactExportResponse
import retrofit2.Response

/**
 * One page of the bulk contact export: `contacts/v4/contacts/export`, the route Proton's web client calls, or the short
 * `contacts/v4/export` this app called before (same answer) when the server answers 404 there (B-099).
 */
suspend fun ProtonApiClient.exportContacts(
    accountName: String,
    page: Int = 0,
    pageSize: Int = 50
): Response<ContactExportResponse> =
    exportContactsRoute(accountName, page, pageSize).let {
        if (it.code() != 404) it else {
            SyncLog.w("ContactExport", "contacts/v4/contacts/export answered 404; using contacts/v4/export")
            exportContactsShortRoute(accountName, page, pageSize)
        }
    }
