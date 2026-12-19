package com.nimbleflux.glucosesync.shared.provider.libre

import com.nimbleflux.glucosesync.shared.provider.GlucoseError
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import retrofit2.Response
import java.io.IOException

/**
 * Request handling for Abbott's API: the retry when Abbott raises its minimum
 * client version, the throttle window, and the mapping of refusals to
 * [GlucoseError]s. Tokens and signing back in stay with [LibreLinkUpProvider].
 */
internal class LibreLinkUpClient(private val state: LibreApiState) {

    /**
     * Non-null while Abbott is still refusing this account. Checked before
     * every request so the pollers wait out a lockout instead of knocking.
     */
    fun throttle(): GlucoseError.RateLimited? {
        val remainingMs = state.blockedUntilMs - System.currentTimeMillis()
        return if (remainingMs <= 0) null else GlucoseError.RateLimited((remainingMs + 999) / 1000)
    }

    /**
     * Runs [request], retrying once if Abbott rejected the client version.
     * Only fails when the call itself did (no network, unreadable reply); a
     * refusal inside the reply is for [LibreReply.failure] to report.
     */
    suspend fun send(
        api: LibreLinkUpApi,
        request: suspend (LibreLinkUpApi) -> Response<JsonElement>
    ): Result<LibreReply> {
        throttle()?.let { return Result.failure(it) }
        return try {
            var reply = LibreReply.of(request(api))
            val required = reply.minimumVersion
            if (required != null && required != state.clientVersion) {
                state.clientVersion = required
                reply = LibreReply.of(request(api))
            }
            Result.success(reply)
        } catch (e: IOException) {
            Result.failure(GlucoseError.NetworkError(e))
        } catch (e: CancellationException) {
            throw e
        } catch (e: SerializationException) {
            Result.failure(GlucoseError.ParseError(e.message ?: "Unreadable response", e))
        } catch (e: Exception) {
            Result.failure(GlucoseError.Unknown(e.message ?: "Request failed", e))
        }
    }

    /** Opens the throttle window a refusal announces, then hands it back. */
    fun recorded(error: GlucoseError): GlucoseError {
        if (error is GlucoseError.RateLimited) {
            val seconds = (error.retryAfterSeconds.takeIf { it > 0 } ?: DEFAULT_BACKOFF_SECONDS)
                .coerceAtMost(MAX_BACKOFF_SECONDS)
            state.blockedUntilMs = System.currentTimeMillis() + seconds * 1000
        }
        return error
    }

    /** Decodes the reply's payload as [T]; null when Abbott sent none. */
    fun <T> decode(reply: LibreReply, deserializer: DeserializationStrategy<T>): T? =
        reply.data?.let { LibreApiClient.json.decodeFromJsonElement(deserializer, it) }

    companion object {
        // Abbott publishes no limits. The lockouts it reports last a few
        // minutes, so wait five when it doesn't say and never more than fifteen.
        private const val DEFAULT_BACKOFF_SECONDS = 5 * 60L
        private const val MAX_BACKOFF_SECONDS = 15 * 60L
    }
}
