package com.nimbleflux.glucosesync.shared.provider.libre

import com.nimbleflux.glucosesync.shared.provider.GlucoseError
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.json.Json
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import okhttp3.MediaType.Companion.toMediaType
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Client version sent in the `version` header. Abbott answers anything below
 * its current floor with HTTP 403 and names the required version in the body
 * ({"status":920,"data":{"minimumVersion":"4.16.0"}}), which the client adopts
 * on the spot — so a raised floor needs no new release. This stays at the
 * lowest version Abbott is known to accept: other clients report that
 * presenting as 5.x brings 1-hour tokens and a mandatory terms step.
 */
internal const val LIBRE_CLIENT_VERSION = "4.16.0"

private const val USER_AGENT =
    "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

/**
 * State every LibreLinkUp client in the process shares. The dashboard and the
 * polling service each own a provider, but Abbott sees — and throttles — one
 * account, so the client version, the throttle window and sign-ins have to
 * be agreed across them. Tests create a fresh one per case.
 */
internal class LibreApiState {
    /** Read per request, so a version adopted mid-session applies without rebuilding a client. */
    @Volatile var clientVersion: String = LIBRE_CLIENT_VERSION

    /** Epoch ms until which Abbott refused to serve this account. */
    @Volatile var blockedUntilMs: Long = 0L

    /** Serialises sign-ins across provider instances. */
    val signInMutex = Mutex()

    /** Epoch ms of the last automatic sign-in Abbott did not accept. */
    @Volatile var lastAutoSignInAttemptAtMs: Long = 0L

    /** What that attempt came back with, replayed to callers while it is on cooldown. */
    @Volatile var lastAutoSignInFailure: GlucoseError? = null

    /**
     * True for a minute after a failed automatic sign-in. Long enough that a
     * token Abbott rejected on every poller costs a single retry.
     */
    fun autoSignInOnCooldown(): Boolean =
        System.currentTimeMillis() < lastAutoSignInAttemptAtMs + AUTO_SIGN_IN_COOLDOWN_MS

    /**
     * Set when Abbott rejected the stored credentials outright. Automatic
     * sign-ins stop until the user signs in again: retrying a wrong password
     * on every poll is what gets an account locked.
     */
    @Volatile var credentialsRejected: Boolean = false
}

private const val AUTO_SIGN_IN_COOLDOWN_MS = 60_000L

/**
 * Adds the headers Abbott's apps send. The client version is read per request
 * so a version adopted mid-session applies without rebuilding the client.
 */
private class LibreHeadersInterceptor(
    private val state: LibreApiState,
    private val token: String? = null,
    private val accountId: String? = null,
    /** Sign-in posts JSON; the authenticated calls are plain GETs. */
    private val jsonBody: Boolean = false
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): okhttp3.Response {
        val request = chain.request().newBuilder()
            .header("product", "llu.android")
            .header("version", state.clientVersion)
            .header("User-Agent", USER_AGENT)
            .apply {
                if (jsonBody) header("Content-Type", "application/json;charset=UTF-8")
                if (token != null) header("Authorization", "Bearer $token")
                if (accountId != null) header("account-id", accountId)
            }
            .build()
        return chain.proceed(request)
    }
}

object LibreRegions {
    data class Region(val code: String, val displayName: String, val url: String)

    val all = listOf(
        Region("default", "Default (api.libreview.io)", "https://api.libreview.io"),
        Region("eu", "Europe (EU)", "https://api-eu.libreview.io"),
        Region("eu2", "Europe 2 (EU2)", "https://api-eu2.libreview.io"),
        Region("us", "United States", "https://api-us.libreview.io"),
        Region("de", "Germany (DE)", "https://api-de.libreview.io"),
        Region("fr", "France (FR)", "https://api-fr.libreview.io"),
        Region("jp", "Japan (JP)", "https://api-jp.libreview.io"),
        Region("ap", "Asia Pacific (AP)", "https://api-ap.libreview.io"),
        Region("au", "Australia (AU)", "https://api-au.libreview.io"),
        Region("ae", "Middle East (AE)", "https://api-ae.libreview.io"),
        Region("ca", "Canada (CA)", "https://api-ca.libreview.io"),
        Region("la", "Latin America (LA)", "https://api-la.libreview.io"),
        Region("ru", "Russia (RU)", "https://api.libreview.ru"),
        Region("cn", "China (CN)", "https://api-cn.myfreestyle.cn")
    )

    fun urlForCode(code: String): String {
        return all.find { it.code == code }?.url ?: all.first().url
    }

    fun codeForUrl(url: String): String {
        return all.find { it.url == url }?.code ?: "default"
    }
}

object LibreCrypto {
    fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val hash = digest.digest(input.toByteArray(Charsets.UTF_8))
        return hash.joinToString("") { "%02x".format(it) }
    }
}

object LibreApiClient {

    val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    /** The one [LibreApiState] the app's providers share. */
    internal val state = LibreApiState()

    internal fun createUnauthenticated(baseUrl: String, debug: Boolean = false, state: LibreApiState = this.state): LibreLinkUpApi {
        return create(baseUrl, debug, LibreHeadersInterceptor(state, jsonBody = true))
    }

    internal fun createAuthenticated(
        baseUrl: String,
        token: String,
        accountId: String,
        debug: Boolean = false,
        state: LibreApiState = this.state
    ): LibreLinkUpApi {
        return create(baseUrl, debug, LibreHeadersInterceptor(state, token, accountId))
    }

    private fun create(baseUrl: String, debug: Boolean, headers: LibreHeadersInterceptor): LibreLinkUpApi {
        val client = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .addInterceptor(headers)
            .addInterceptor(HttpLoggingInterceptor().apply {
                level = if (debug) HttpLoggingInterceptor.Level.BODY else HttpLoggingInterceptor.Level.NONE
            })
            .build()

        return Retrofit.Builder()
            .baseUrl(baseUrl.trimEnd('/') + "/")
            .client(client)
            .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
            .build()
            .create(LibreLinkUpApi::class.java)
    }
}
