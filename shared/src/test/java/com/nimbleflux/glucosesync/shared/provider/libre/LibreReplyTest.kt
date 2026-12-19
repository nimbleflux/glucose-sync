package com.nimbleflux.glucosesync.shared.provider.libre

import com.nimbleflux.glucosesync.shared.provider.GlucoseError
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LibreReplyTest {

    private fun reply(httpCode: Int, body: String?, retryAfter: String? = null): LibreReply {
        val envelope = body?.let {
            runCatching { LibreApiClient.json.parseToJsonElement(it) as? JsonObject }.getOrNull()
        }
        return LibreReply(httpCode, envelope, retryAfter)
    }

    @Test
    fun success_isOk_andCarriesThePayload() {
        val reply = reply(200, """{ "status": 0, "data": { "token": "t" } }""")

        assertTrue(reply.isOk)
        assertNull(reply.failure())
        assertEquals(0, reply.status)
        assertEquals("t", (reply.data as JsonObject)["token"]!!.jsonPrimitive.content)
    }

    /** Abbott locks an account with an HTTP 200, not an error status. */
    @Test
    fun lockedAccount_inHttp200_isRateLimited_forTheLockoutItReports() {
        val error = reply(200, LibreGraphFixtures.lockedJson(lockoutSeconds = 300)).failure()

        assertTrue(error is GlucoseError.RateLimited)
        assertEquals(300L, (error as GlucoseError.RateLimited).retryAfterSeconds)
    }

    @Test
    fun http429_honoursRetryAfter_elseSaysNothing() {
        val withHeader = reply(429, "", retryAfter = "120").failure() as GlucoseError.RateLimited
        val bare = reply(429, null).failure() as GlucoseError.RateLimited

        assertEquals(120L, withHeader.retryAfterSeconds)
        assertEquals(0L, bare.retryAfterSeconds)
    }

    @Test
    fun rejectedToken_isSessionExpired_evenWithoutAJsonBody() {
        assertTrue(reply(401, null).failure() is GlucoseError.SessionExpired)
        assertTrue(reply(401, "<html>Unauthorized</html>").failure() is GlucoseError.SessionExpired)
    }

    @Test
    fun pendingTerms_isTermsNotAccepted() {
        assertTrue(reply(200, LibreGraphFixtures.TERMS_JSON).failure() is GlucoseError.TermsNotAccepted)
    }

    @Test
    fun wrongPassword_isInvalidCredentials() {
        assertTrue(reply(200, LibreGraphFixtures.WRONG_PASSWORD_JSON).failure() is GlucoseError.InvalidCredentials)
    }

    @Test
    fun tooOldClient_namesTheRequiredVersion_andSurfacesAsServerError() {
        val reply = reply(403, LibreGraphFixtures.minimumVersionJson("4.17.0"))

        assertEquals("4.17.0", reply.minimumVersion)
        val error = reply.failure() as GlucoseError.ServerError
        assertEquals(LibreReply.STATUS_MINIMUM_VERSION, error.code)
    }

    @Test
    fun minimumVersion_isOnlyReadFromAVersionRefusal() {
        val reply = reply(200, """{ "status": 0, "data": { "minimumVersion": "9.9.9" } }""")

        assertNull(reply.minimumVersion)
        assertNull(reply.failure())
    }

    @Test
    fun httpError_withAbbottsMessage_passesItOn() {
        val error = reply(200, """{ "status": 500, "error": { "message": "boom" } }""").failure()

        assertEquals(500, (error as GlucoseError.ServerError).code)
        assertEquals("boom", error.message)
    }

    @Test
    fun httpError_withoutJson_givesTheStatusCode() {
        val error = reply(502, "<html>Bad gateway</html>").failure()

        assertEquals(502, (error as GlucoseError.ServerError).code)
        assertEquals("LibreLinkUp request failed (HTTP 502)", error.message)
    }

    @Test
    fun http200_withoutAnEnvelope_isNotSuccess() {
        val error = reply(200, null).failure()

        assertEquals(200, (error as GlucoseError.ServerError).code)
        assertEquals("LibreLinkUp request failed (HTTP 200)", error.message)
    }
}
