package com.nimbleflux.glucosesync.shared.provider.libre

import com.nimbleflux.glucosesync.shared.data.CredentialStore
import com.nimbleflux.glucosesync.shared.data.Credentials

/** A sign-in as it is persisted: enough to call Abbott again without the password. */
internal data class LibreStoredSession(
    val token: String,
    /** Epoch seconds; 0 when Abbott didn't say. */
    val expires: Long,
    val userId: String,
    val accountId: String,
    val regionUrl: String
)

/** Everything the provider persists between runs, so its session logic can run against a fake in tests. */
internal interface LibreSessionStore {
    suspend fun credentials(): Credentials?
    suspend fun saveCredentials(credentials: Credentials)

    /** Null until the first sign-in, or when the stored session is incomplete. */
    suspend fun session(): LibreStoredSession?
    suspend fun saveSession(session: LibreStoredSession)

    suspend fun patientId(): String?
    suspend fun savePatientId(patientId: String)
}

/** Keeps everything in [CredentialStore], the encrypted preferences all providers share. */
internal class CredentialLibreSessionStore(private val credentialStore: CredentialStore) : LibreSessionStore {
    override suspend fun credentials(): Credentials? = credentialStore.getCredentials()
    override suspend fun saveCredentials(credentials: Credentials) = credentialStore.saveCredentials(credentials)

    override suspend fun session(): LibreStoredSession? {
        val token = credentialStore.getLibreToken() ?: return null
        return LibreStoredSession(
            token = token,
            expires = credentialStore.getLibreTokenExpires(),
            userId = credentialStore.getLibreUserId() ?: return null,
            accountId = credentialStore.getLibreAccountId() ?: return null,
            regionUrl = credentialStore.getLibreRegion() ?: return null
        )
    }

    override suspend fun saveSession(session: LibreStoredSession) = credentialStore.saveLibreSession(
        session.token, session.expires, session.userId, session.accountId, session.regionUrl
    )

    override suspend fun patientId(): String? = credentialStore.getLibrePatientId()
    override suspend fun savePatientId(patientId: String) = credentialStore.saveLibrePatient(patientId)
}
