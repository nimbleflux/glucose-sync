package com.nimbleflux.glucosesync.wear.repository

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.util.Locale

class WatchUnitsTest {

    private lateinit var originalLocale: Locale

    /**
     * The text follows the default locale's decimal separator ("7,0" in nl_NL),
     * so pin it: these tests are about the unit conversion, not the locale.
     */
    @Before
    fun pinLocale() {
        originalLocale = Locale.getDefault()
        Locale.setDefault(Locale.US)
    }

    @After
    fun restoreLocale() {
        Locale.setDefault(originalLocale)
    }

    @Test
    fun mmol_keepsOneDecimal() {
        assertEquals("7.0", 7.0.formatInUnit("mmol/L"))
        assertEquals("5.6", 5.6.formatInUnit("mmol/L"))
    }

    @Test
    fun mgDl_isConvertedAndShownAsAWholeNumber() {
        // The reporter's reading: 126 mg/dL on the phone is 7.0 mmol/L.
        assertEquals("126", 7.0.formatInUnit("mg/dL"))
        // 100.8 mg/dL rounds up, as it does everywhere mg/dL is shown.
        assertEquals("101", 5.6.formatInUnit("mg/dL"))
        assertEquals("324", 18.0.formatInUnit("mg/dL"))
    }

    @Test
    fun toDisplayUnit_scalesMmolToMgDl() {
        assertEquals(126.0, 7.0.toDisplayUnit("mg/dL"), 0.0001)
        assertEquals(7.0, 7.0.toDisplayUnit("mmol/L"), 0.0001)
    }

    @Test
    fun mgDl_survivesTheFloatPrecisionOfPersistedReadings() {
        // Readings are persisted as Float; 5.6f comes back as 5.599999904632568.
        assertEquals("101", 5.6f.toDouble().formatInUnit("mg/dL"))
        assertEquals("5.6", 5.6f.toDouble().formatInUnit("mmol/L"))
    }

    @Test
    fun delta_isSignedInBothUnits() {
        assertEquals("+0.3", 0.3.formatDeltaInUnit("mmol/L"))
        assertEquals("-0.3", (-0.3).formatDeltaInUnit("mmol/L"))
        assertEquals("+0.0", 0.0.formatDeltaInUnit("mmol/L"))

        assertEquals("+5", 0.3.formatDeltaInUnit("mg/dL"))
        assertEquals("-5", (-0.3).formatDeltaInUnit("mg/dL"))
        assertEquals("+36", 2.0.formatDeltaInUnit("mg/dL"))
        assertEquals("-36", (-2.0).formatDeltaInUnit("mg/dL"))
    }

    @Test
    fun unknownUnit_rendersAsMmol() {
        // Anything but mg/dL is treated as mmol/L — the unit every value is in.
        assertEquals("7.0", 7.0.formatInUnit("mg/dl"))
        assertEquals(7.0, 7.0.toDisplayUnit(""), 0.0001)
    }
}
