package com.nimbleflux.glucosesync.shared.provider.libre

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName
import kotlinx.serialization.json.JsonElement

@Serializable
data class LibreLoginRequest(
    val email: String,
    val password: String
)

/** Payload of a sign-in. The envelope around it is read by [LibreReply]. */
@Serializable
data class LibreLoginData(
    val user: LibreUser? = null,
    val authTicket: LibreAuthTicket? = null,
    val redirect: Boolean = false,
    val region: String? = null,
    val trustedDeviceToken: String? = null
)

@Serializable
data class LibreUser(
    val id: String = "",
    val firstName: String = "",
    val lastName: String = "",
    val email: String = "",
    val country: String = "",
    val uom: Int = 0,
    val accountType: String = ""
)

@Serializable
data class LibreAuthTicket(
    val token: String = "",
    val expires: Long = 0,
    val duration: Long = 0
)

// Abbott delivers a new reading every 1-5 minutes (10-15 when the Libre app
// uploads slowly), so a current reading no older than this means the sensor
// is live. A sensor that has ended keeps reporting its last reading, so age
// is what separates live from ended.
private const val RECENT_READING_WINDOW_SEC = 30 * 60L

@Serializable
data class LibreConnection(
    @SerialName("id") val serverId: String = "",
    val patientId: String = "",
    val firstName: String = "",
    val lastName: String = "",
    val country: String = "",
    val status: Int = 0,
    val targetLow: Int = 70,
    val targetHigh: Int = 180,
    val uom: Int = 0,
    val sensor: LibreSensor? = null,
    val glucoseMeasurement: LibreGlucoseMeasurement? = null,
    val glucoseItem: LibreGlucoseMeasurement? = null,
    val created: Long = 0
) : com.nimbleflux.glucosesync.shared.provider.Connection {
    override val id: String get() = patientId
    val fullName: String get() = "$firstName $lastName".trim()
    override val displayName: String get() = fullName

    /**
     * Abbott reports the current reading twice, as `glucoseMeasurement` and
     * `glucoseItem`. Read whichever is present so a response carrying only
     * one of them still yields a value.
     */
    val currentReading: LibreGlucoseMeasurement?
        get() = glucoseMeasurement ?: glucoseItem

    /**
     * `sensor.s` is not the "sensor is running" flag it looks like: Abbott
     * sends false for plenty of connections that stream live readings, and
     * omits it entirely on older responses. Trust the flag when it is set,
     * and otherwise treat a recent non-zero reading as proof of an active
     * sensor — gating on the flag alone shows "No sensor data" for a working
     * sensor.
     */
    override val sensorActive: Boolean
        get() {
            if (sensor?.s == true) return true
            val reading = currentReading ?: return false
            if ((reading.ValueInMgPerDl ?: 0) <= 0) return false
            val readingEpochSec = LibreTimestamp.parseToEpochSeconds(reading.FactoryTimestamp ?: reading.Timestamp)
            // An unparsable timestamp is no reason to hide a reading Abbott sent.
            return readingEpochSec <= 0 ||
                System.currentTimeMillis() / 1000 - readingEpochSec <= RECENT_READING_WINDOW_SEC
        }

    // `Value` follows the account's display unit (mg/dL or mmol/L), so derive
    // mmol/L from the always-mg/dL field instead.
    override val lastGlucoseMmol: Double? get() = currentReading?.ValueInMgPerDl?.let { it / 18.0 }
    override val displayUnit: String get() = if (uom == 1) "mg/dL" else "mmol/L"
}

@Serializable
data class LibreSensor(
    val deviceId: String? = null,
    val sn: String? = null,
    val a: Long? = null,
    val w: Int? = null,
    val pt: Int? = null,
    val s: Boolean? = null,
    val lj: Boolean? = null
)

@Serializable
data class LibreGlucoseMeasurement(
    val FactoryTimestamp: String? = null,
    val Timestamp: String? = null,
    val type: Int? = null,
    val ValueInMgPerDl: Int? = null,
    val Value: Double? = null,
    val TrendArrow: Int? = null,
    val MeasurementColor: Int? = null,
    val GlucoseUnits: Int? = null,
    val isHigh: Boolean? = null,
    val isLow: Boolean? = null
)

/** Payload of the graph call: the connection as it stands, plus its history. */
@Serializable
data class LibreGraphData(
    val connection: LibreConnection? = null,
    val graphData: List<LibreGlucoseMeasurement>? = null
)
