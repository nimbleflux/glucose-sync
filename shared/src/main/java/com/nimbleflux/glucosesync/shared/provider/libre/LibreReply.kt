package com.nimbleflux.glucosesync.shared.provider.libre

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import com.nimbleflux.glucosesync.shared.provider.GlucoseError
import retrofit2.Response

/**
 * One reply from Abbott. Every endpoint wraps its payload in an envelope, and
 * a refusal arrives in an HTTP 200 body as often as in the status line — a
 * locked account is `status: 429` inside a 200. Reading the envelope first
 * lets every call tell success from refusal the same way, whatever shape the
 * payload has.
 */
internal class LibreReply(
    val httpCode: Int,
    private val envelope: JsonObject?,
    /** The Retry-After header verbatim; null when absent. */
    private val retryAfterHeader: String? = null
) {
    /** Abbott's own status; 0 means success. Null when the body isn't a JSON object. */
    val status: Int? get() = envelope.int("status")

    /** The envelope's `data`: the payload on success, refusal details otherwise. */
    val data: JsonElement? get() = envelope?.get("data")

    /**
     * How long Abbott asked us to wait: the lockout it reports — nested two
     * `data` levels down — else Retry-After.
     */
    val retryAfterSeconds: Long?
        get() = envelope.obj("data").obj("data").int("lockout")?.toLong()
            ?: retryAfterHeader?.toLongOrNull()

    /** The lowest client version Abbott still accepts, when it has just rejected ours. */
    val minimumVersion: String?
        get() = if (status == STATUS_MINIMUM_VERSION) envelope.obj("data").string("minimumVersion") else null

    private val message: String?
        get() = envelope.obj("error").string("message") ?: envelope.string("message")

    val isOk: Boolean get() = httpCode in 200..299 && status == 0

    /** The refusal as a typed error, or null when [isOk]. */
    fun failure(): GlucoseError? {
        if (isOk) return null
        return when {
            status == STATUS_MINIMUM_VERSION -> GlucoseError.ServerError(
                STATUS_MINIMUM_VERSION,
                "LibreLinkUp requires app version ${minimumVersion ?: "unknown"} or newer"
            )
            httpCode == 429 || status == 429 -> GlucoseError.RateLimited(retryAfterSeconds ?: 0)
            httpCode == 401 -> GlucoseError.SessionExpired
            status == 4 -> GlucoseError.TermsNotAccepted
            status == 2 -> GlucoseError.InvalidCredentials
            else -> GlucoseError.ServerError(
                status ?: httpCode,
                message ?: "LibreLinkUp request failed (HTTP $httpCode)"
            )
        }
    }

    companion object {
        /** Abbott's status for "your client is too old". */
        const val STATUS_MINIMUM_VERSION = 920

        fun of(response: Response<JsonElement>): LibreReply {
            val body = if (response.isSuccessful) {
                response.body() as? JsonObject
            } else {
                response.errorBody()?.string()?.let(::parse)
            }
            return LibreReply(response.code(), body, response.headers()["Retry-After"])
        }

        /** Tolerates the non-JSON bodies a proxy or firewall may answer with. */
        private fun parse(text: String): JsonObject? =
            runCatching { LibreApiClient.json.parseToJsonElement(text) as? JsonObject }.getOrNull()

        private fun JsonObject?.obj(key: String): JsonObject? = this?.get(key) as? JsonObject

        private fun JsonObject?.int(key: String): Int? = (this?.get(key) as? JsonPrimitive)?.intOrNull

        private fun JsonObject?.string(key: String): String? =
            (this?.get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
    }
}
