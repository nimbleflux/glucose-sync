package com.nimbleflux.glucosesync.shared.provider.libre

import com.nimbleflux.glucosesync.shared.data.Credentials
import com.nimbleflux.glucosesync.shared.provider.GlucoseError
import com.nimbleflux.glucosesync.shared.provider.ProviderCredentials
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Drives the provider against a stand-in for Abbott, with a fresh
 * [LibreApiState] and an in-memory session store for every test.
 */
class LibreLinkUpProviderTest {

    private lateinit var server: MockWebServer
    private lateinit var store: FakeSessionStore
    private lateinit var state: LibreApiState
    private lateinit var provider: LibreLinkUpProvider

    private val nowEpochSec = System.currentTimeMillis() / 1000
    private val minutes = 60L
    private val baseUrl get() = server.url("/").toString()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        store = FakeSessionStore()
        state = LibreApiState()
        provider = newProvider()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    /** A provider as the app builds it; the dashboard and the polling service each own one. */
    private fun newProvider(resolveRegion: (String) -> String = { baseUrl }) = LibreLinkUpProvider(
        debug = false,
        sessionStore = store,
        state = state,
        resolveRegion = resolveRegion
    )

    private fun signIn() = ProviderCredentials.UsernamePassword("max@example.com", "secret", baseUrl)

    private fun stored(token: String = "token-1", expires: Long = LibreGraphFixtures.FAR_FUTURE) = LibreStoredSession(
        token = token,
        expires = expires,
        userId = USER_ID,
        accountId = LibreCrypto.sha256Hex(USER_ID),
        regionUrl = baseUrl
    )

    /** Puts the app back where it was before the process died: signed in, patient picked. */
    private suspend fun restored(p: LibreLinkUpProvider = provider): LibreLinkUpProvider {
        store.credentials = Credentials("max@example.com", "secret", baseUrl)
        store.session = stored()
        store.patientId = PATIENT_ID
        assertTrue(p.restoreSession())
        return p
    }

    private fun enqueueLogin(token: String = "token-1") =
        server.enqueue(MockResponse().setBody(LibreGraphFixtures.loginJson(token)))

    private fun enqueueConnections() = server.enqueue(
        MockResponse().setBody(
            LibreGraphFixtures.connectionsJson(
                LibreGraphFixtures.connectionJson(currentReadingEpochSec = nowEpochSec - 2 * minutes)
            )
        )
    )

    private fun liveGraph() = LibreGraphFixtures.graphJson(
        currentReadingEpochSec = nowEpochSec - 2 * minutes,
        graphPoints = listOf(nowEpochSec - 20 * minutes to 163, nowEpochSec - 15 * minutes to 171)
    )

    private fun unauthorized() = MockResponse().setResponseCode(401)

    /** Fails the test unless the call succeeded; for calls whose value is of no further interest. */
    private fun <T> Result<T>.succeeds() {
        assertNull(exceptionOrNull())
    }

    // --- signing in -------------------------------------------------------

    @Test
    fun login_storesTheSession_andSelectsTheOnlyPatient() = runBlocking {
        enqueueLogin()
        enqueueConnections()

        val session = provider.login(signIn()).getOrThrow()

        assertEquals("Max Mustermann", session.displayName)
        assertEquals("1", session.data["connectionCount"])
        assertEquals("token-1", store.session!!.token)
        assertEquals(LibreCrypto.sha256Hex(USER_ID), store.session!!.accountId)
        assertEquals(baseUrl, store.session!!.regionUrl)
        assertEquals("secret", store.credentials!!.password)
        assertEquals(PATIENT_ID, store.patientId)
        assertTrue(provider.isPollingRateLimited())

        val signIn = server.takeRequest()
        assertEquals("/llu/auth/login", signIn.path)
        assertTrue(signIn.body.readUtf8().contains("max@example.com"))
        assertEquals("llu.android", signIn.getHeader("product"))
        assertEquals("4.16.0", signIn.getHeader("version"))
        val connections = server.takeRequest()
        assertEquals("/llu/connections", connections.path)
        assertEquals("Bearer token-1", connections.getHeader("Authorization"))
        assertEquals(LibreCrypto.sha256Hex(USER_ID), connections.getHeader("account-id"))
    }

    @Test
    fun login_followsTheRegionRedirect_andRemembersTheHomeRegion() = runBlocking {
        val home = server.url("/home/").toString()
        provider = newProvider(resolveRegion = { home })
        server.enqueue(MockResponse().setBody(LibreGraphFixtures.redirectJson("de")))
        enqueueLogin()
        enqueueConnections()

        provider.login(signIn()).succeeds()

        assertEquals("/llu/auth/login", server.takeRequest().path)
        assertEquals("/home/llu/auth/login", server.takeRequest().path)
        assertEquals("/home/llu/connections", server.takeRequest().path)
        assertEquals(home, store.credentials!!.baseUrl)
        assertEquals(home, store.session!!.regionUrl)
    }

    /** Abbott only redirects to another region; one that points back here carries no session to use. */
    @Test
    fun login_redirectedBackToWhereItAsked_isReported_withoutAskingAgain() = runBlocking {
        server.enqueue(MockResponse().setBody(LibreGraphFixtures.redirectJson("de")))

        val error = provider.login(signIn()).exceptionOrNull()

        assertTrue(error is GlucoseError.ParseError)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun login_wrongPassword_isInvalidCredentials_andAsksNoFurther() = runBlocking {
        server.enqueue(MockResponse().setBody(LibreGraphFixtures.WRONG_PASSWORD_JSON))

        val error = provider.login(signIn()).exceptionOrNull()

        assertTrue(error is GlucoseError.InvalidCredentials)
        assertEquals(1, server.requestCount)
        assertNull(store.session)
    }

    @Test
    fun login_pendingTerms_isTermsNotAccepted() = runBlocking {
        server.enqueue(MockResponse().setBody(LibreGraphFixtures.TERMS_JSON))

        assertTrue(provider.login(signIn()).exceptionOrNull() is GlucoseError.TermsNotAccepted)
    }

    @Test
    fun login_lockedAccount_isRateLimited_andHoldsOffFurtherAttempts() = runBlocking {
        server.enqueue(MockResponse().setBody(LibreGraphFixtures.lockedJson(lockoutSeconds = 300)))

        val error = provider.login(signIn()).exceptionOrNull() as GlucoseError.RateLimited

        assertEquals(300L, error.retryAfterSeconds)
        assertTrue(provider.login(signIn()).exceptionOrNull() is GlucoseError.RateLimited)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun login_versionRejected_adoptsTheRequiredVersion_andRetries() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(403).setBody(LibreGraphFixtures.minimumVersionJson("4.17.0")))
        enqueueLogin()
        enqueueConnections()

        provider.login(signIn()).succeeds()

        assertEquals("4.16.0", server.takeRequest().getHeader("version"))
        assertEquals("4.17.0", server.takeRequest().getHeader("version"))
        assertEquals("4.17.0", server.takeRequest().getHeader("version"))
    }

    @Test
    fun login_connectionsRefused_reportsTheRefusal() = runBlocking {
        enqueueLogin()
        server.enqueue(MockResponse().setBody(LibreGraphFixtures.lockedJson()))

        assertTrue(provider.login(signIn()).exceptionOrNull() is GlucoseError.RateLimited)
    }

    // --- reading glucose --------------------------------------------------

    /** The shape a Libre 3 follower gets: live readings, `sensor.s` false. */
    @Test
    fun fetchGlucose_liveSensorFlagFalse_yieldsTheReadingAndHistory() = runBlocking {
        restored()
        server.enqueue(MockResponse().setBody(liveGraph()))

        val snapshot = provider.fetchGlucose().getOrThrow()

        assertTrue(snapshot.sensorActive)
        assertEquals(182 / 18.0, snapshot.glucose!!, 1e-9)
        assertEquals(2, snapshot.history.size)
        val request = server.takeRequest()
        assertEquals("/llu/connections/$PATIENT_ID/graph", request.path)
        assertEquals("Bearer token-1", request.getHeader("Authorization"))
    }

    @Test
    fun fetchGlucose_onlyGlucoseItem_stillYieldsTheReading() = runBlocking {
        restored()
        server.enqueue(
            MockResponse().setBody(
                LibreGraphFixtures.graphJson(currentReadingEpochSec = nowEpochSec - 2 * minutes, withGlucoseMeasurement = false)
            )
        )

        assertTrue(provider.fetchGlucose().getOrThrow().sensorActive)
    }

    @Test
    fun fetchGlucose_endedSensor_isInactive() = runBlocking {
        restored()
        server.enqueue(
            MockResponse().setBody(
                LibreGraphFixtures.graphJson(currentReadingEpochSec = nowEpochSec - 3 * 60 * minutes)
            )
        )

        assertFalse(provider.fetchGlucose().getOrThrow().sensorActive)
    }

    @Test
    fun fetchGlucose_tokenRejected_signsInAgain_andRetries() = runBlocking {
        restored()
        server.enqueue(unauthorized())
        enqueueLogin(token = "token-2")
        server.enqueue(MockResponse().setBody(liveGraph()))

        provider.fetchGlucose().succeeds()

        assertEquals("/llu/connections/$PATIENT_ID/graph", server.takeRequest().path)
        assertEquals("/llu/auth/login", server.takeRequest().path)
        val retried = server.takeRequest()
        assertEquals("Bearer token-2", retried.getHeader("Authorization"))
        assertEquals("token-2", store.session!!.token)
    }

    /** Both pollers see the same rejected token; Abbott must not see two sign-ins. */
    @Test
    fun fetchGlucose_tokenRejectedOnBothPollers_costsASingleSignIn() = runBlocking {
        val dashboard = restored()
        val service = restored(newProvider())
        server.enqueue(unauthorized())
        enqueueLogin(token = "token-2")
        server.enqueue(MockResponse().setBody(liveGraph()))
        server.enqueue(unauthorized())
        server.enqueue(MockResponse().setBody(liveGraph()))

        dashboard.fetchGlucose().succeeds()
        service.fetchGlucose().succeeds()

        val requests = (1..5).map { server.takeRequest() }
        assertEquals(1, requests.count { it.path == "/llu/auth/login" })
        assertEquals("Bearer token-2", requests.last().getHeader("Authorization"))
    }

    @Test
    fun fetchGlucose_signInRejected_stopsAskingUntilTheUserSignsIn() = runBlocking {
        restored()
        server.enqueue(unauthorized())
        server.enqueue(MockResponse().setBody(LibreGraphFixtures.WRONG_PASSWORD_JSON))

        // Abbott locks an account after a few refused sign-ins.
        val error = provider.fetchGlucose().exceptionOrNull()
        assertTrue(error is GlucoseError.SessionExpired)

        val other = newProvider()
        restored(other)
        assertTrue(provider.fetchGlucose().exceptionOrNull() is GlucoseError.SessionExpired)
        assertTrue(other.fetchGlucose().exceptionOrNull() is GlucoseError.SessionExpired)
        assertFalse(provider.reAuthenticate())
        assertEquals(2, server.requestCount)

        // Signing in is the way out.
        enqueueLogin(token = "token-2")
        enqueueConnections()
        server.enqueue(MockResponse().setBody(liveGraph()))
        provider.login(signIn()).succeeds()
        provider.fetchGlucose().succeeds()
        assertEquals("token-2", store.session!!.token)
    }

    @Test
    fun fetchGlucose_lockedAccount_holdsOffEveryPollerForTheLockout() = runBlocking {
        restored()
        val other = restored(newProvider())
        server.enqueue(MockResponse().setBody(LibreGraphFixtures.lockedJson(lockoutSeconds = 120)))

        val error = provider.fetchGlucose().exceptionOrNull() as GlucoseError.RateLimited

        assertEquals(120L, error.retryAfterSeconds)
        assertTrue(provider.fetchGlucose().isFailure)
        assertTrue(other.fetchGlucose().isFailure)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun fetchGlucose_http429_honoursRetryAfter() = runBlocking {
        restored()
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "60"))

        val error = provider.fetchGlucose().exceptionOrNull() as GlucoseError.RateLimited

        assertEquals(60L, error.retryAfterSeconds)
    }

    @Test
    fun fetchGlucose_noNetwork_isNetworkError() = runBlocking {
        val dead = MockWebServer()
        dead.start()
        val deadUrl = dead.url("/").toString()
        dead.shutdown()
        store.credentials = Credentials("max@example.com", "secret", baseUrl)
        store.session = stored().copy(regionUrl = deadUrl)
        store.patientId = PATIENT_ID
        assertTrue(provider.restoreSession())

        assertTrue(provider.fetchGlucose().exceptionOrNull() is GlucoseError.NetworkError)
    }

    @Test
    fun getConnections_refused_reportsIt_ratherThanNoPatients() = runBlocking {
        restored()
        server.enqueue(MockResponse().setBody(LibreGraphFixtures.lockedJson()))

        val error = runCatching { provider.getConnections() }.exceptionOrNull()

        assertTrue(error is GlucoseError.RateLimited)
    }

    @Test
    fun logout_clearsTheThrottleWindowOfTheAccountLeftBehind() = runBlocking {
        server.enqueue(MockResponse().setBody(LibreGraphFixtures.lockedJson()))
        provider.login(signIn())
        provider.logout()
        enqueueLogin()
        enqueueConnections()

        provider.login(signIn()).succeeds()

        assertEquals(3, server.requestCount)
    }

    // --- coming back ------------------------------------------------------

    @Test
    fun restoreSession_liveToken_makesNoRequest() = runBlocking {
        restored()

        assertEquals(0, server.requestCount)
    }

    @Test
    fun restoreSession_expiredToken_signsInAgain_withoutListingConnections() = runBlocking {
        store.credentials = Credentials("max@example.com", "secret", baseUrl)
        store.session = stored(expires = nowEpochSec - 60)
        store.patientId = PATIENT_ID
        enqueueLogin(token = "token-2")

        assertTrue(provider.restoreSession())

        assertEquals("/llu/auth/login", server.takeRequest().path)
        assertEquals(1, server.requestCount)
        assertEquals("token-2", store.session!!.token)
    }

    @Test
    fun restoreSession_expiredTokenSignInRejected_isFalse() = runBlocking {
        store.credentials = Credentials("max@example.com", "secret", baseUrl)
        store.session = stored(expires = nowEpochSec - 60)
        server.enqueue(MockResponse().setBody(LibreGraphFixtures.WRONG_PASSWORD_JSON))

        assertFalse(provider.restoreSession())
    }

    @Test
    fun restoreSession_withoutAPatient_picksTheOnlyConnection() = runBlocking {
        store.credentials = Credentials("max@example.com", "secret", baseUrl)
        store.session = stored()
        enqueueConnections()

        assertTrue(provider.restoreSession())

        assertEquals(PATIENT_ID, store.patientId)
    }

    @Test
    fun restoreSession_severalPatientsUnpicked_leavesTheChoiceOpen() = runBlocking {
        store.credentials = Credentials("max@example.com", "secret", baseUrl)
        store.session = stored()
        server.enqueue(
            MockResponse().setBody(
                LibreGraphFixtures.connectionsJson(
                    LibreGraphFixtures.connectionJson(currentReadingEpochSec = nowEpochSec - 2 * minutes),
                    LibreGraphFixtures.connectionJson(patientId = "patient-2", currentReadingEpochSec = nowEpochSec - 2 * minutes)
                )
            )
        )

        assertTrue(provider.restoreSession())
        assertNull(store.patientId)
        assertTrue(provider.fetchGlucose().exceptionOrNull() is GlucoseError.NoPatientSelected)
    }

    private companion object {
        const val USER_ID = LibreGraphFixtures.USER_ID
        const val PATIENT_ID = LibreGraphFixtures.PATIENT_ID
    }
}

private class FakeSessionStore : LibreSessionStore {
    var credentials: Credentials? = null
    var session: LibreStoredSession? = null
    var patientId: String? = null

    override suspend fun credentials(): Credentials? = credentials
    override suspend fun saveCredentials(credentials: Credentials) {
        this.credentials = credentials
    }

    override suspend fun session(): LibreStoredSession? = session
    override suspend fun saveSession(session: LibreStoredSession) {
        this.session = session
    }

    override suspend fun patientId(): String? = patientId
    override suspend fun savePatientId(patientId: String) {
        this.patientId = patientId
    }
}
