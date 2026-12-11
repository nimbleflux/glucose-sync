package com.nimbleflux.glucosesync.app.service

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.util.Locale

class GlucoseNotificationDisplayTest {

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
    fun mmol_showsReadingAndDeltaAsTheyAre() {
        val display = notificationDisplay(glucoseMmol = 7.0, deltaMmol = 0.3, unit = "mmol/L")
        assertEquals("7.0", display.glucoseText)
        assertEquals(" (+0.3)", display.deltaText)
        assertEquals("mmol/L", display.unit)
    }

    @Test
    fun mmol_negativeDeltaKeepsItsMinusWithoutAPlus() {
        val display = notificationDisplay(glucoseMmol = 7.0, deltaMmol = -0.3, unit = "mmol/L")
        assertEquals(" (-0.3)", display.deltaText)
    }

    @Test
    fun absentDelta_leavesTheDeltaTextEmpty() {
        val display = notificationDisplay(glucoseMmol = 7.0, deltaMmol = null, unit = "mmol/L")
        assertEquals("", display.deltaText)
    }

    @Test
    fun mgDl_convertsReadingAndDeltaAndKeepsTheUsersUnit() {
        // The reporter's reading: 7.0 mmol/L is 126 mg/dL.
        val display = notificationDisplay(glucoseMmol = 7.0, deltaMmol = 0.3, unit = "mg/dL")
        assertEquals("126.0", display.glucoseText)
        assertEquals(" (+5.4)", display.deltaText)
        assertEquals("mg/dL", display.unit)
    }

    @Test
    fun colourIsJudgedOnTheReadingNotTheUnit() {
        // The same reading must get the same colour in either unit. The mg/dL
        // branch used to divide the mmol/L reading by 18 before picking a
        // colour, which put every reading below the low band — a permanently
        // red notification for mg/dL users.
        for (g in listOf(3.0, 4.0, 5.6, 7.0, 9.5, 12.0)) {
            val inMmol = notificationDisplay(glucoseMmol = g, deltaMmol = null, unit = "mmol/L").glucoseColor
            val inMgDl = notificationDisplay(glucoseMmol = g, deltaMmol = null, unit = "mg/dL").glucoseColor
            assertEquals("g=$g", inMmol, inMgDl)
        }
        assertEquals("#66BB6A", notificationDisplay(glucoseMmol = 7.0, deltaMmol = null, unit = "mg/dL").glucoseColor)
        assertEquals("#EF5350", notificationDisplay(glucoseMmol = 3.0, deltaMmol = null, unit = "mg/dL").glucoseColor)
        assertEquals("#EF5350", notificationDisplay(glucoseMmol = 12.0, deltaMmol = null, unit = "mg/dL").glucoseColor)
    }
}
