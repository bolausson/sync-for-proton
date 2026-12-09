package me.proton.sync.api

import com.google.gson.Gson
import me.proton.sync.api.models.AuthResponse
import me.proton.sync.api.models.RefreshTokenResponse
import org.junit.Assert.assertEquals
import org.junit.Test

/** B-099: the session id is read as "UID", the key every Proton client reads, and still as the older "Uid". Made-up values. */
class AuthUidSpellingTest {

    private val gson = Gson()

    @Test
    fun `the refresh answer's session id is read in either spelling`() {
        for (key in listOf("UID", "Uid")) {
            val json = """{"Code":1000,"AccessToken":"a","RefreshToken":"r","TokenType":"Bearer","$key":"session-1","Scope":"full"}"""
            assertEquals(key, "session-1", gson.fromJson(json, RefreshTokenResponse::class.java).uid)
        }
        val both = """{"Code":1000,"AccessToken":"a","RefreshToken":"r","TokenType":"Bearer","Uid":"session-1","UID":"session-1","Scope":"full"}"""
        assertEquals("session-1", gson.fromJson(both, RefreshTokenResponse::class.java).uid)
    }

    @Test
    fun `the sign-in answer's session id is read in either spelling`() {
        for (key in listOf("UID", "Uid")) {
            val json = """{"Code":1000,"AccessToken":"a","RefreshToken":"r","TokenType":"Bearer","$key":"session-2","Scope":"full",""" +
                """"ServerProof":"p","PasswordMode":1,"KeySalt":null}"""
            assertEquals(key, "session-2", gson.fromJson(json, AuthResponse::class.java).uid)
        }
    }
}
