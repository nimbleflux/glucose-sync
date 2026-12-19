package com.nimbleflux.glucosesync.shared.provider.libre

import kotlinx.serialization.json.JsonElement
import retrofit2.Response
import retrofit2.http.*

/**
 * Every call returns the raw envelope rather than a typed body: Abbott
 * reports refusals in an HTTP 200 body as often as in the status line, so
 * [LibreReply] reads the envelope first and the payload is decoded after.
 */
interface LibreLinkUpApi {

    @POST("llu/auth/login")
    @Headers("Content-Type: application/json;charset=UTF-8")
    suspend fun login(@Body request: LibreLoginRequest): Response<JsonElement>

    @GET("llu/connections")
    suspend fun getConnections(): Response<JsonElement>

    @GET("llu/connections/{patientId}/graph")
    suspend fun getGraph(@Path("patientId") patientId: String): Response<JsonElement>
}
