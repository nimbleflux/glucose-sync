package com.nimbleflux.glucosesync.shared.provider.libre

import android.content.Context
import com.nimbleflux.glucosesync.shared.data.CredentialStore
import com.nimbleflux.glucosesync.shared.data.Credentials
import com.nimbleflux.glucosesync.shared.domain.GlucoseHistoryPoint
import com.nimbleflux.glucosesync.shared.domain.GlucoseSnapshot
import com.nimbleflux.glucosesync.shared.domain.TrendArrow
import com.nimbleflux.glucosesync.shared.provider.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonElement
import retrofit2.Response

class LibreLinkUpProvider internal constructor(
    private val debug: Boolean,
    private val sessionStore: LibreSessionStore,
    private val state: LibreApiState,
    /** Region code to API base URL; a test points this at its own server. */
    private val resolveRegion: (String) -> String
) : GlucoseProvider {

    constructor(context: Context, debug: Boolean = false) : this(
        debug = debug,
        sessionStore = CredentialLibreSessionStore(CredentialStore(context)),
        state = LibreApiClient.state,
        resolveRegion = LibreRegions::urlForCode
    )

    override val id = "libre_linkup"
    override val displayName = "LibreLinkUp"
    override val authType = AuthType.USERNAME_PASSWORD
    override val realtimeFlow: SharedFlow<GlucoseSnapshot>? = null
    override fun supportsHistory(): Boolean = true
    override fun supportsConnections(): Boolean = true
    override fun supportsPump(): Boolean = false
    override fun supportsDelta(): Boolean = false

    // Abbott locks an account that asks for data too often, so the dashboard
    // refreshes at the polling interval rather than the default 60 s.
    override fun isPollingRateLimited(): Boolean = true

    private val client = LibreLinkUpClient(state)

    private var token: String = ""
    private var tokenExpires: Long = 0
    private var userId: String = ""
    private var accountId: String = ""
    private var regionUrl: String = ""
    private var patientId: String = ""
    private var authenticatedApi: LibreLinkUpApi? = null

    override suspend fun login(credentials: ProviderCredentials): Result<ProviderSession> {
        val creds = credentials as? ProviderCredentials.UsernamePassword
            ?: return Result.failure(IllegalArgumentException("LibreLinkUp requires email/password"))

        regionUrl = creds.baseUrl
        // An explicit sign-in is the one way out of a rejected-credentials state.
        state.credentialsRejected = false

        return try {
            val user = signIn(creds.username, creds.password, creds.baseUrl).getOrElse { return Result.failure(it) }

            val connections = fetchConnections()
            val displayName = if (connections.size == 1) connections[0].fullName else user.firstName

            if (connections.size == 1) {
                selectPatient(connections.first().patientId)
            }

            Result.success(
                ProviderSession(
                    providerId = id,
                    displayName = displayName,
                    data = mapOf(
                        "userId" to userId,
                        "connectionCount" to connections.size.toString()
                    )
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: GlucoseError) {
            Result.failure(e)
        } catch (e: Exception) {
            Result.failure(GlucoseError.Unknown(e.message ?: "Login failed", e))
        }
    }

    /**
     * Signs in against [baseUrl], following Abbott's region redirect — an
     * account lives in one region and the first reply says which — and stores
     * the session.
     */
    private suspend fun signIn(email: String, password: String, baseUrl: String): Result<LibreUser> {
        var url = baseUrl
        repeat(1 + MAX_REGION_REDIRECTS) {
            val api = LibreApiClient.createUnauthenticated(url, debug, state)
            val reply = client.send(api) { it.login(LibreLoginRequest(email, password)) }
                .getOrElse { return Result.failure(it) }
            reply.failure()?.let { return Result.failure(client.recorded(it)) }

            val data = decode(reply, LibreLoginData.serializer())
                ?: return Result.failure(GlucoseError.ParseError("Empty login response"))

            val correctUrl = if (data.redirect && data.region != null) resolveRegion(data.region) else null
            if (correctUrl != null && correctUrl != url) {
                url = correctUrl
                return@repeat
            }

            val user = data.user ?: return Result.failure(GlucoseError.ParseError("No user data in response"))
            val authTicket = data.authTicket ?: return Result.failure(GlucoseError.ParseError("No auth ticket in response"))

            regionUrl = url
            storeSession(user, authTicket, Credentials(email, password, url))
            return Result.success(user)
        }
        return Result.failure(GlucoseError.ParseError("Too many region redirects"))
    }

    private suspend fun storeSession(user: LibreUser, authTicket: LibreAuthTicket, credentials: Credentials) {
        val session = LibreStoredSession(
            token = authTicket.token,
            expires = authTicket.expires,
            userId = user.id,
            accountId = LibreCrypto.sha256Hex(user.id),
            regionUrl = regionUrl
        )
        adoptSession(session)
        sessionStore.saveCredentials(credentials)
        sessionStore.saveSession(session)
    }

    private fun adoptSession(session: LibreStoredSession) {
        token = session.token
        tokenExpires = session.expires
        userId = session.userId
        accountId = session.accountId
        regionUrl = session.regionUrl
        authenticatedApi = LibreApiClient.createAuthenticated(regionUrl, token, accountId, debug, state)
    }

    override suspend fun getConnections(): List<Connection> = try {
        fetchConnections()
    } catch (e: CancellationException) {
        throw e
    } catch (e: GlucoseError) {
        // The login screen asks again right after signing in; a refusal it
        // swallows would surface as "no patients found" instead of the reason.
        throw e
    } catch (_: Exception) {
        emptyList()
    }

    internal suspend fun fetchConnections(): List<LibreConnection> {
        val reply = authenticated { it.getConnections() }.getOrElse { throw it }
        reply.failure()?.let { throw client.recorded(it) }
        return decode(reply, ListSerializer(LibreConnection.serializer())) ?: emptyList()
    }

    override suspend fun selectPatient(id: String) {
        patientId = id
        sessionStore.savePatientId(id)
    }

    override suspend fun restoreSession(): Boolean {
        adoptSession(sessionStore.session() ?: return false)
        patientId = sessionStore.patientId() ?: ""

        if (isTokenExpired()) return renewSession().isSuccess

        if (patientId.isBlank()) {
            // Nothing to fetch against until a patient is picked; pick it when
            // there is only one.
            try {
                fetchConnections().singleOrNull()?.let { selectPatient(it.patientId) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: GlucoseError) {
                // Restoring still worked; the first fetch reports what went wrong.
            }
        }
        return true
    }

    override suspend fun fetchGlucose(): Result<GlucoseSnapshot> {
        val pid = patientId.ifBlank { return Result.failure(GlucoseError.NoPatientSelected) }

        return try {
            val reply = authenticated { it.getGraph(pid) }.getOrElse { return Result.failure(it) }
            reply.failure()?.let { return Result.failure(client.recorded(it)) }

            val data = decode(reply, LibreGraphData.serializer()) ?: return Result.failure(GlucoseError.NoData)
            Result.success(buildSnapshot(data))
        } catch (e: CancellationException) {
            throw e
        } catch (e: GlucoseError) {
            Result.failure(e)
        } catch (e: Exception) {
            Result.failure(GlucoseError.Unknown(e.message ?: "Fetch failed", e))
        }
    }

    /**
     * Runs an authenticated call, renewing the session once when the token has
     * lapsed by date or Abbott rejects it. Abbott also invalidates tokens
     * server-side (a sign-in elsewhere, changed terms), which the expiry date
     * can't predict.
     */
    private suspend fun authenticated(call: suspend (LibreLinkUpApi) -> Response<JsonElement>): Result<LibreReply> {
        if (state.credentialsRejected) return Result.failure(GlucoseError.SessionExpired)
        if (isTokenExpired()) renewSession().getOrElse { return Result.failure(it) }

        val api = authenticatedApi ?: return Result.failure(GlucoseError.NotLoggedIn)
        var reply = client.send(api, call).getOrElse { return Result.failure(it) }
        if (reply.httpCode == 401) {
            renewSession().getOrElse { return Result.failure(it) }
            val renewedApi = authenticatedApi ?: return Result.failure(GlucoseError.NotLoggedIn)
            reply = client.send(renewedApi, call).getOrElse { return Result.failure(it) }
        }
        return Result.success(reply)
    }

    /**
     * Replaces a lapsed or rejected token. Sign-ins are serialised across the
     * provider instances the app keeps (dashboard and polling service), and an
     * instance that lost the race adopts the token the winner stored — so a
     * token Abbott invalidated costs one sign-in however many pollers saw it.
     */
    private suspend fun renewSession(): Result<Unit> {
        if (state.credentialsRejected) return Result.failure(GlucoseError.SessionExpired)
        val creds = sessionStore.credentials() ?: return Result.failure(GlucoseError.SessionExpired)

        return state.signInMutex.withLock {
            val stored = sessionStore.session()
            if (stored != null && stored.token != token && !isExpired(stored.expires)) {
                adoptSession(stored)
                return Result.success(Unit)
            }
            if (state.autoSignInOnCooldown()) {
                return Result.failure(state.lastAutoSignInFailure ?: GlucoseError.SessionExpired)
            }

            val failure = signIn(creds.username, creds.password, creds.baseUrl).exceptionOrNull()
            if (failure == null) return Result.success(Unit)

            state.lastAutoSignInAttemptAtMs = System.currentTimeMillis()
            val reported = when (failure) {
                // A wrong password or pending terms won't fix themselves: stop
                // asking, and tell the user to sign in again.
                is GlucoseError.InvalidCredentials, is GlucoseError.TermsNotAccepted -> {
                    state.credentialsRejected = true
                    GlucoseError.SessionExpired
                }
                is GlucoseError -> failure
                else -> GlucoseError.Unknown(failure.message ?: "Sign-in failed", failure)
            }
            state.lastAutoSignInFailure = reported
            return Result.failure(reported)
        }
    }

    private fun isTokenExpired(): Boolean = isExpired(tokenExpires)

    private fun isExpired(expiresEpochSec: Long): Boolean =
        expiresEpochSec > 0 && System.currentTimeMillis() / 1000 > expiresEpochSec

    private fun <T> decode(reply: LibreReply, deserializer: DeserializationStrategy<T>): T? =
        try {
            client.decode(reply, deserializer)
        } catch (e: SerializationException) {
            throw GlucoseError.ParseError(e.message ?: "Unreadable response", e)
        }

    suspend fun reAuthenticate(): Boolean = renewSession().isSuccess

    override fun logout() {
        token = ""
        tokenExpires = 0
        userId = ""
        accountId = ""
        patientId = ""
        authenticatedApi = null
        // The throttle window and the rejected-credentials latch belong to the
        // account being left behind, not to the app.
        state.blockedUntilMs = 0L
        state.credentialsRejected = false
    }

    /**
     * Maps one graph response to a snapshot. Kept apart from [fetchGlucose]
     * so it can be exercised with recorded Abbott payloads without a session.
     */
    internal fun buildSnapshot(data: LibreGraphData): GlucoseSnapshot {
        val connection = data.connection
        val graphData = data.graphData ?: emptyList()

        val latestMeasurement = connection?.currentReading
        val glucoseMmol = latestMeasurement?.ValueInMgPerDl?.let { it / 18.0 }
        val timestamp = LibreTimestamp.parseToEpochSeconds(latestMeasurement?.FactoryTimestamp ?: latestMeasurement?.Timestamp)
        val sensorActive = connection?.sensorActive ?: false
        val trend = mapTrend(latestMeasurement?.TrendArrow)

        val history = graphData.mapNotNull { point ->
            val ts = LibreTimestamp.parseToEpochSeconds(point.FactoryTimestamp ?: point.Timestamp)
            val mg = point.ValueInMgPerDl ?: return@mapNotNull null
            if (ts > 0) GlucoseHistoryPoint(ts, mg / 18.0) else null
        }.distinctBy { it.timestamp }.sortedBy { it.timestamp }

        return GlucoseSnapshot(
            glucose = glucoseMmol,
            timestamp = if (timestamp > 0) timestamp else System.currentTimeMillis() / 1000,
            trend = trend,
            unit = "mmol/L",
            sensorActive = sensorActive,
            history = history
        )
    }

    internal fun mapTrend(arrow: Int?): TrendArrow = when (arrow) {
        // LibreLinkUp trend arrow scale (per Abbott's API; low value = falling,
        // high value = rising — the reverse of Dexcom). Verified against the
        // reference nightscout-librelink-up mapTrendArrow():
        //   1 = SingleDown     2 = FortyFiveDown   3 = Flat
        //   4 = FortyFiveUp    5 = SingleUp        0/else = unknown
        1 -> TrendArrow.FALLING_RAPIDLY
        2 -> TrendArrow.FALLING
        3 -> TrendArrow.STABLE
        4 -> TrendArrow.RISING
        5 -> TrendArrow.RISING_RAPIDLY
        else -> TrendArrow.UNKNOWN
    }

    companion object {
        /** Abbott bounces an account to its home region once; a second bounce is a loop. */
        private const val MAX_REGION_REDIRECTS = 1
    }
}
