package com.nimbleflux.glucosesync.wear.repository

/**
 * Rendering readings in the unit the phone's user picked.
 *
 * Every value the watch holds — current reading, delta, history, stats,
 * thresholds — is in mmol/L. [WatchGlucoseState.unit] is only the phone's
 * display preference, mirrored with each payload, so conversion happens
 * here, at the point of rendering, and nowhere else. Routing every surface
 * (dashboard, tile, complications, alert notification) through these
 * functions is what keeps them on one unit and one rounding.
 *
 * Top-level pure functions so they can be unit-tested, like [computeWindowStats].
 */

private const val MG_DL = "mg/dL"

/**
 * Must match the phone's conversion (GlucoseScreen, GlucoseNotificationBuilder),
 * so both devices show the same number for one reading.
 */
private const val MG_DL_PER_MMOL = 18.0

/** A reading in [unit]. */
fun Double.toDisplayUnit(unit: String): Double =
    if (unit == MG_DL) this * MG_DL_PER_MMOL else this

/** A reading in [unit], as text: one decimal in mmol/L, a whole number in mg/dL. */
fun Double.formatInUnit(unit: String): String =
    String.format(if (unit == MG_DL) "%.0f" else "%.1f", toDisplayUnit(unit))

/** A signed delta in [unit], e.g. "+0.3" in mmol/L or "+5" in mg/dL. */
fun Double.formatDeltaInUnit(unit: String): String =
    (if (this >= 0) "+" else "") + formatInUnit(unit)
