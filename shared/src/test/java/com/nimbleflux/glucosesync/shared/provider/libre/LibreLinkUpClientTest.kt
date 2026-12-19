package com.nimbleflux.glucosesync.shared.provider.libre

import com.nimbleflux.glucosesync.shared.provider.GlucoseError
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class LibreLinkUpClientTest {

    private lateinit var server: MockWebServer
    private lateinit var api: LibreLinkUpApi
    private lateinit var state: LibreApiState
    private lateinit var client: LibreLinkUpClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        state = LibreApiState()
        api = LibreApiClient.createUnauthenticated(server.url("/").toString(), state = state)
        client = LibreLinkUpClient(state)
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun send_noNetwork_isNetworkError() = runBlocking {
        val dead = MockWebServer()
        dead.start()
        val deadUrl = dead.url("/").toString()
        dead.shutdown()
        val unreachable = LibreApiClient.createUnauthenticated(deadUrl, state = state)

        val error = client.send(unreachable) { it.getConnections() }.exceptionOrNull()

        assertTrue(error is GlucoseError.NetworkError)
    }

    @Test
    fun send_versionRejected_adoptsTheRequiredVersion_andRetries() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(403).setBody(LibreGraphFixtures.minimumVersionJson("4.17.0")))
        server.enqueue(MockResponse().setBody(LibreGraphFixtures.connectionsJson()))

        val reply = client.send(api) { it.getConnections() }.getOrThrow()

        assertTrue(reply.isOk)
        assertEquals("4.16.0", server.takeRequest().getHeader("version"))
        assertEquals("4.17.0", server.takeRequest().getHeader("version"))
        assertEquals("4.17.0", state.clientVersion)
    }

    @Test
    fun send_versionStillRejectedAfterAdopting_asksOnlyTwice() = runBlocking {
        val refused = MockResponse().setResponseCode(403).setBody(LibreGraphFixtures.minimumVersionJson("4.17.0"))
        server.enqueue(refused)
        server.enqueue(refused)

        val reply = client.send(api) { it.getConnections() }.getOrThrow()

        val error = reply.failure() as GlucoseError.ServerError
        assertEquals(LibreReply.STATUS_MINIMUM_VERSION, error.code)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun recorded_lockoutOpensTheWindow_andHoldsEveryRequest() = runBlocking {
        server.enqueue(MockResponse().setBody(LibreGraphFixtures.lockedJson(lockoutSeconds = 120)))

        val reply = client.send(api) { it.getConnections() }.getOrThrow()
        client.recorded(reply.failure()!!)
        assertSecondsRemaining(120)

        val held = client.send(api) { it.getConnections() }.exceptionOrNull()

        assertTrue(held is GlucoseError.RateLimited)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun recorded_withoutALockout_waitsFiveMinutes_neverMoreThanFifteen() {
        client.recorded(GlucoseError.RateLimited(0))
        assertSecondsRemaining(300)

        client.recorded(GlucoseError.RateLimited(99_999))
        assertSecondsRemaining(900)
    }

    @Test
    fun decode_payloadMissing_isNull() {
        val reply = LibreReply(200, LibreApiClient.json.parseToJsonElement("""{ "status": 0 }""") as JsonObject)

        assertNull(client.decode(reply, LibreLoginData.serializer()))
    }

    private fun assertSecondsRemaining(expected: Long) {
        val remaining = (state.blockedUntilMs - System.currentTimeMillis() + 999) / 1000
        assertTrue("expected about $expected s left, was $remaining", remaining in (expected - 2)..expected)
    }
}
