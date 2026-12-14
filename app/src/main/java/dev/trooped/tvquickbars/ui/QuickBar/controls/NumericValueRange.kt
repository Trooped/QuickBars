package dev.trooped.tvquickbars.ui.QuickBar.controls

import java.math.BigDecimal
import java.math.RoundingMode

internal class NumericValueRange private constructor(
    val min: BigDecimal,
    val max: BigDecimal,
    val step: BigDecimal
) {
    fun accepts(value: BigDecimal): Boolean =
        value in min..max && (value.compareTo(max) == 0 || (value - min).remainder(step).signum() == 0)

    fun previous(value: BigDecimal): BigDecimal? = move(value, -1, RoundingMode.CEILING)

    fun next(value: BigDecimal): BigDecimal? = move(value, 1, RoundingMode.FLOOR)

    fun snapToStep(value: BigDecimal): BigDecimal {
        if (value.compareTo(max) == 0) return value
        val index = (value - min).divide(step, 0, RoundingMode.HALF_UP)
        val nearest = min + index * step
        // Home Assistant reports binary floats. Allow a few ULPs without swallowing real steps.
        val tolerance = (Math.ulp(value.toDouble()).toBigDecimal() * 4.toBigDecimal())
            .coerceAtMost(step.movePointLeft(6))
        return if (nearest in min..max && (value - nearest).abs() <= tolerance) {
            nearest.stripTrailingZeros()
        } else {
            value
        }
    }

    private fun move(value: BigDecimal, direction: Int, rounding: RoundingMode): BigDecimal? {
        val current = snapToStep(value)
        val index = (current - min).divide(step, 0, rounding)
        val candidate = (min + (index + direction.toBigDecimal()) * step).coerceIn(min, max)
        return candidate.takeIf { it.compareTo(current) == direction }
    }

    companion object {
        fun from(min: String, max: String, step: String): NumericValueRange? {
            val lower = min.toEntityDecimal() ?: return null
            val upper = max.toEntityDecimal() ?: return null
            val increment = step.toEntityDecimal() ?: return null
            if (lower > upper || increment.signum() <= 0) return null
            return NumericValueRange(lower, upper, increment)
        }
    }
}

internal fun String.toEntityDecimal(): BigDecimal? {
    val value = trim().toBigDecimalOrNull() ?: return null
    val asDouble = value.toDouble()
    return value.takeIf { asDouble.isFinite() && (asDouble != 0.0 || value.signum() == 0) }
        ?.stripTrailingZeros()
}
