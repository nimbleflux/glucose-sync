package com.nimbleflux.glucosesync.shared.provider.libre

import com.nimbleflux.glucosesync.shared.domain.TrendArrow
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LibreGraphSnapshotTest {

    private val provider = LibreLinkUpProvider(android.app.Application())
    private val nowEpochSec = System.currentTimeMillis() / 1000
    private val minutes = 60L

    /** The `data` of a graph envelope, which is what [LibreLinkUpClient.decode] hands the provider. */
    private fun graphData(jsonText: String): LibreGraphData {
        val envelope = LibreApiClient.json.parseToJsonElement(jsonText) as JsonObject
        return LibreApiClient.json.decodeFromJsonElement(LibreGraphData.serializer(), envelope["data"]!!)
    }

    /** What a Libre 3 follower gets back: live readings, `sensor.s` false. */
    @Test
    fun buildSnapshot_liveSensorFlagFalse_yieldsActiveReadingAndHistory() {
        val snapshot = provider.buildSnapshot(
            graphData(
                LibreGraphFixtures.graphJson(
                    currentReadingEpochSec = nowEpochSec - 2 * minutes,
                    graphPoints = listOf(
                        nowEpochSec - 20 * minutes to 163,
                        nowEpochSec - 15 * minutes to 171,
                        nowEpochSec - 10 * minutes to 179
                    )
                )
            )
        )

        assertTrue(snapshot.sensorActive)
        assertEquals(182 / 18.0, snapshot.glucose!!, 1e-9)
        assertEquals(nowEpochSec - 2 * minutes, snapshot.timestamp)
        assertEquals(TrendArrow.STABLE, snapshot.trend)
        assertEquals("mmol/L", snapshot.unit)
        assertEquals(
            listOf(163 / 18.0, 171 / 18.0, 179 / 18.0),
            snapshot.history.map { it.glucoseMmol }
        )
        assertEquals(
            listOf(nowEpochSec - 20 * minutes, nowEpochSec - 15 * minutes, nowEpochSec - 10 * minutes),
            snapshot.history.map { it.timestamp }
        )
    }

    @Test
    fun buildSnapshot_endedSensor_isInactive_butKeepsLastReading() {
        val snapshot = provider.buildSnapshot(
            graphData(LibreGraphFixtures.graphJson(currentReadingEpochSec = nowEpochSec - 3 * 60 * minutes))
        )

        assertFalse(snapshot.sensorActive)
        assertEquals(182 / 18.0, snapshot.glucose!!, 1e-9)
        assertEquals(nowEpochSec - 3 * 60 * minutes, snapshot.timestamp)
    }
}
