package com.nimbleflux.glucosesync.shared.provider.libre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Abbott's `sensor.s` flag is not a "sensor is running" signal: it comes back
 * false for connections that stream live readings, Libre 3 followers among
 * them. Gating the dashboard on it showed "No sensor data" for a working
 * sensor, so activity is derived from the readings Abbott actually returns.
 */
class LibreSensorActiveTest {

    private val nowEpochSec = System.currentTimeMillis() / 1000
    private val minutes = 60L

    /** The shape a Libre 3 follower gets back from Abbott. */
    private fun liveLibre3Connection(reading: LibreGlucoseMeasurement) = LibreConnection(
        patientId = "patient-1",
        sensor = LibreSensor(sn = "ABCDEF1234", a = 1774869105L, w = 60, pt = 4, s = false, lj = false),
        glucoseMeasurement = reading
    )

    @Test
    fun sensorActive_liveReading_flagFalse_isActive() {
        val connection = liveLibre3Connection(LibreGraphFixtures.measurement(nowEpochSec - 2 * minutes, 182))

        assertTrue(connection.sensorActive)
    }

    @Test
    fun sensorActive_liveReading_olderSensorWithoutFlag_isActive() {
        val connection = liveLibre3Connection(LibreGraphFixtures.measurement(nowEpochSec - 2 * minutes, 182))
            .copy(sensor = LibreSensor(sn = "ABCDEF1234", a = 1774869105L, w = 60, pt = 4))

        assertTrue(connection.sensorActive)
    }

    @Test
    fun sensorActive_flagTrue_isActive() {
        val connection = LibreConnection(sensor = LibreSensor(sn = "ABCDEF1234", s = true))

        assertTrue(connection.sensorActive)
    }

    @Test
    fun sensorActive_noSensorNoReading_isInactive() {
        assertFalse(LibreConnection(patientId = "patient-1").sensorActive)
    }

    @Test
    fun sensorActive_readingWithinHalfHour_isActive_beyondIt_isInactive() {
        // Abbott delivers a reading every 1-5 minutes; a Libre app in a bad
        // mood stretches that to 10-15. Half an hour covers both and still
        // calls an ended sensor (frozen at its last value) inactive.
        val halfHourAgo = nowEpochSec - 30 * minutes
        val justInside = liveLibre3Connection(LibreGraphFixtures.measurement(halfHourAgo + minutes, 182))
        val justOutside = liveLibre3Connection(LibreGraphFixtures.measurement(halfHourAgo - minutes, 182))

        assertTrue(justInside.sensorActive)
        assertFalse(justOutside.sensorActive)
    }

    @Test
    fun sensorActive_endedSensor_flagFalse_isInactive() {
        val connection = liveLibre3Connection(LibreGraphFixtures.measurement(nowEpochSec - 3 * 60 * minutes, 182))

        assertFalse(connection.sensorActive)
    }

    @Test
    fun sensorActive_zeroReading_flagFalse_isInactive() {
        val connection = liveLibre3Connection(LibreGraphFixtures.measurement(nowEpochSec - 2 * minutes, 0))

        assertFalse(connection.sensorActive)
    }

    @Test
    fun sensorActive_unparsableTimestamp_flagFalse_isActive() {
        // A timestamp we can't read is no reason to hide a reading Abbott sent.
        val reading = LibreGraphFixtures.measurement(nowEpochSec - 2 * minutes, 182)
            .copy(FactoryTimestamp = "not a date", Timestamp = "not a date either")
        val connection = liveLibre3Connection(reading)

        assertTrue(connection.sensorActive)
    }

    @Test
    fun currentReading_fallsBackToGlucoseItem_whenMeasurementMissing() {
        val reading = LibreGraphFixtures.measurement(nowEpochSec - 2 * minutes, 182)
        val connection = liveLibre3Connection(reading).copy(glucoseMeasurement = null, glucoseItem = reading)

        assertEquals(reading, connection.currentReading)
        assertTrue(connection.sensorActive)
    }

    // `Value` follows the account's unit (182 mg/dL here), so it must not be
    // shown as mmol/L.
    @Test
    fun lastGlucoseMmol_isMmol_forMgDlAccount() {
        val connection = liveLibre3Connection(LibreGraphFixtures.measurement(nowEpochSec - 2 * minutes, 182))
            .copy(uom = 1)

        assertEquals(182 / 18.0, connection.lastGlucoseMmol!!, 1e-9)
        assertEquals("mg/dL", connection.displayUnit)
    }

    @Test
    fun lastGlucoseMmol_nullWithoutReading() {
        assertNull(LibreConnection(patientId = "patient-1").lastGlucoseMmol)
    }
}
