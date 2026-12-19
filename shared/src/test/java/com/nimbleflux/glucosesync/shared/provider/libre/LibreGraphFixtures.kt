package com.nimbleflux.glucosesync.shared.provider.libre

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Builders for LibreLinkUp payloads shaped like Abbott's real replies
 * (German account, Libre 3 follower). Identifiers are made up.
 */
internal object LibreGraphFixtures {

    const val USER_ID = "7ad66b40-ba9b-401e-9845-4f49f998cf16"
    const val PATIENT_ID = "2c7d1e3f-4a5b-4c6d-8e7f-90a1b2c3d4e5"

    /** 2100-01-01: Abbott's tickets last about 180 days, so this one is live. */
    const val FAR_FUTURE = 4_102_444_800L

    /** Formats epoch seconds the way Abbott does: UTC, US layout, no padding. */
    fun lluTimestamp(epochSec: Long): String =
        SimpleDateFormat("M/d/yyyy h:mm:ss a", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
            .format(Date(epochSec * 1000))

    fun measurement(epochSec: Long, mgDl: Int, trend: Int = 3) = LibreGlucoseMeasurement(
        FactoryTimestamp = lluTimestamp(epochSec),
        Timestamp = lluTimestamp(epochSec + 3 * 3600),
        type = 1,
        ValueInMgPerDl = mgDl,
        TrendArrow = trend,
        MeasurementColor = 2,
        GlucoseUnits = 1,
        Value = mgDl.toDouble()
    )

    private fun measurementJson(epochSec: Long, mgDl: Int, trend: Int = 3): String = """
        {
          "FactoryTimestamp": "${lluTimestamp(epochSec)}",
          "Timestamp": "${lluTimestamp(epochSec + 3 * 3600)}",
          "type": 1,
          "ValueInMgPerDl": $mgDl,
          "TrendArrow": $trend,
          "TrendMessage": null,
          "MeasurementColor": 2,
          "GlucoseUnits": 1,
          "Value": $mgDl,
          "isHigh": false,
          "isLow": false
        }
    """.trimIndent()

    private fun graphPointJson(epochSec: Long, mgDl: Int): String = """
        {
          "FactoryTimestamp": "${lluTimestamp(epochSec)}",
          "Timestamp": "${lluTimestamp(epochSec + 3 * 3600)}",
          "type": 0,
          "ValueInMgPerDl": $mgDl,
          "MeasurementColor": 1,
          "GlucoseUnits": 1,
          "Value": $mgDl,
          "isHigh": false,
          "isLow": false
        }
    """.trimIndent()

    /** Older API versions omit `s` and `lj` entirely — pass null for that shape. */
    private fun sensorJson(started: Boolean?): String {
        val flags = when (started) {
            null -> ""
            else -> """, "s": $started, "lj": false"""
        }
        return """{"deviceId": "device-1", "sn": "ABCDEF1234", "a": 1774869105, "w": 60, "pt": 4$flags}"""
    }

    /** One patient as Abbott describes it in the connections and graph replies. */
    fun connectionJson(
        patientId: String = PATIENT_ID,
        sensorStarted: Boolean? = false,
        currentReadingEpochSec: Long,
        currentMgDl: Int = 182,
        withGlucoseMeasurement: Boolean = true
    ): String {
        val current = measurementJson(currentReadingEpochSec, currentMgDl)
        val measurement = if (withGlucoseMeasurement) """
            "glucoseMeasurement": $current,""".trimIndent() else ""
        return """
        {
          "id": "5b0e4f0a-9f6f-4c3f-b1c4-6d2a7f8e9a01",
          "patientId": "$patientId",
          "country": "DE",
          "status": 2,
          "firstName": "Max",
          "lastName": "Mustermann",
          "targetLow": 70,
          "targetHigh": 180,
          "uom": 1,
          "sensor": ${sensorJson(sensorStarted)},
          "alarmRules": {
            "c": true,
            "h": { "on": true, "th": 250, "thmm": 13.9, "d": 1440, "f": 0.1 },
            "f": { "th": 55, "thmm": 3, "d": 30, "tl": 10, "tlmm": 0.6 },
            "l": { "on": true, "th": 70, "thmm": 3.9, "d": 1440, "tl": 10, "tlmm": 0.6 },
            "nd": { "i": 20, "r": 5, "l": 6 },
            "p": 5,
            "r": 5,
            "std": {}
          },
        $measurement
          "glucoseItem": $current,
          "glucoseAlarm": null,
          "patientDevice": { "did": "device-1", "dtid": 40068, "v": "3.6.6.12977", "ll": 70, "hl": 160, "u": 1727323770, "fixedLowAlarmValues": { "mgdl": 60, "mmoll": 3.3 }, "alarms": true, "fixedLowThreshold": 70 },
          "created": 1759268311
        }
        """.trimIndent()
    }

    /** A `/llu/connections` body listing [connections]. */
    fun connectionsJson(vararg connections: String): String = """
        {
          "status": 0,
          "data": [
        ${connections.joinToString(",\n")}
          ],
          "ticket": { "token": "ticket-token", "expires": 1790579713, "duration": 15552000000 }
        }
    """.trimIndent()

    /**
     * A `/llu/connections/{id}/graph` body. `graphPoints` are epoch-seconds to
     * mg/dL pairs; the graph trails the current reading, as Abbott serves it.
     */
    fun graphJson(
        currentReadingEpochSec: Long,
        currentMgDl: Int = 182,
        sensorStarted: Boolean? = false,
        withGlucoseMeasurement: Boolean = true,
        graphPoints: List<Pair<Long, Int>> = emptyList()
    ): String {
        val points = graphPoints.joinToString(",\n") { (ts, mg) -> graphPointJson(ts, mg) }
        return """
        {
          "status": 0,
          "data": {
            "connection": ${connectionJson(sensorStarted = sensorStarted, currentReadingEpochSec = currentReadingEpochSec, currentMgDl = currentMgDl, withGlucoseMeasurement = withGlucoseMeasurement)},
            "activeSensors": [
              { "sensor": ${sensorJson(sensorStarted)}, "device": { "did": "device-1", "dtid": 40068 } }
            ],
            "graphData": [
        $points
            ],
            "ticket": { "token": "ticket-token", "expires": 1790579713, "duration": 15552000000 }
          }
        }
        """.trimIndent()
    }

    /** A sign-in reply. `uom` is quoted because Abbott sends it that way. */
    fun loginJson(token: String = "token-1"): String = """
        {
          "status": 0,
          "data": {
            "user": {
              "id": "$USER_ID",
              "firstName": "Max",
              "lastName": "Mustermann",
              "email": "max@example.com",
              "country": "DE",
              "uiLanguage": "de-DE",
              "accountType": "pat",
              "uom": "1",
              "system": { "messages": { "lluGettingStartedBanner": 1631719564 } },
              "details": {},
              "twoFactor": { "primaryMethod": "phone", "primaryValue": "+49 123456789", "secondaryMethod": "email", "secondaryValue": "max@example.com" },
              "created": 1621354475,
              "lastLogin": 1672418837,
              "programs": {},
              "dateOfBirth": 567043200,
              "practices": {},
              "devices": {},
              "consents": { "realWorldEvidence": { "policyAccept": 1621620631, "touAccept": 0, "history": [] } }
            },
            "messages": { "unread": 0 },
            "notifications": { "unresolved": 0 },
            "authTicket": { "token": "$token", "expires": $FAR_FUTURE, "duration": 15552000000 },
            "invitations": null,
            "trustedDeviceToken": ""
          }
        }
    """.trimIndent()

    /** The account lives elsewhere; Abbott's first reply only says where. */
    fun redirectJson(region: String): String = """
        { "status": 0, "data": { "redirect": true, "region": "$region" } }
    """.trimIndent()

    /** An account locked for asking too often — an HTTP 200, not an error status. */
    fun lockedJson(lockoutSeconds: Long = 300): String = """
        { "status": 429, "data": { "code": 60, "data": { "failures": 3, "interval": 60, "lockout": $lockoutSeconds }, "message": "locked" } }
    """.trimIndent()

    const val WRONG_PASSWORD_JSON =
        """{ "status": 2, "error": { "message": "incorrect username/password" } }"""

    /** Terms of use must be re-accepted before the account can be used. */
    const val TERMS_JSON = """
        {
          "status": 4,
          "data": {
            "step": { "type": "tou", "componentName": "AcceptDocument", "props": { "reaccept": true, "titleKey": "Common.termsOfUse", "type": "tou" } },
            "user": { "accountType": "pat", "country": "CH", "uiLanguage": "en-US" },
            "authTicket": { "token": "short-lived", "expires": 1719337966, "duration": 3600000 }
          }
        }
    """.trimIndent()

    /** Abbott's answer to a client older than it accepts; sent with HTTP 403. */
    fun minimumVersionJson(version: String): String =
        """{ "data": { "minimumVersion": "$version" }, "status": 920 }"""
}
