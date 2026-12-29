package dev.openeos.control.ui

import dev.openeos.control.data.CameraCapabilities
import dev.openeos.control.data.CameraFeature
import dev.openeos.control.data.CameraStatus
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ln

internal data class ReferenceInfo(
    val iso: Int? = null, val seconds: Double? = null, val aperture: Double? = null,
    val autoWhiteBalance: Boolean? = null, val focalLengthMm: Double? = null, val lens: String? = null,
)

internal enum class ReferenceMatch { SAME, SELECTABLE, NEARBY, UNAVAILABLE, MANUAL, NO_LENS, DIFFERENT_LENS, NO_FOCAL, UNKNOWN }

internal data class ReferenceAdvice(
    val picker: SettingPicker,
    val target: String,
    val current: String?,
    val match: ReferenceMatch,
    val option: String? = null,
)

internal fun referenceNumber(value: Double): String =
    String.format(Locale.ROOT, "%.2f", value).trimEnd('0').trimEnd('.')

private fun numericSetting(value: String, shutter: Boolean): Double? {
    val input = value.trim().lowercase(Locale.ROOT).removePrefix("iso").removePrefix("f/")
        .removePrefix("f").removeSuffix("s").removeSuffix("\"").trim()
    val fraction = input.split('/')
    val result = if (shutter && fraction.size == 2) {
        (fraction[0].toDoubleOrNull() ?: return null) / (fraction[1].toDoubleOrNull() ?: return null)
    } else input.toDoubleOrNull()
    return result?.takeIf { it.isFinite() && it > 0 }
}

// Compare multiplicative exposure steps in stops; only suggest a literal option the camera supplied.
internal fun referenceAdvice(info: ReferenceInfo, status: CameraStatus?, capabilities: CameraCapabilities?): List<ReferenceAdvice> {
    val live = status?.takeIf { it.connected }
    val actual = live?.exposure
    val exposure = capabilities?.takeIf { it.matrix.supports(CameraFeature.EXPOSURE_CONTROL) }
    return buildList {
        fun numeric(picker: SettingPicker, target: Double, current: String?, choices: List<String>?) {
            if (target <= 0.0 || !target.isFinite()) return
            val shutter = picker == SettingPicker.SHUTTER
            val label = if (shutter && target <= 0.5) "1/" + referenceNumber(1.0 / target) else referenceNumber(target)
            fun distance(value: String) = numericSetting(value, shutter)?.let { abs(ln(it / target)) }
            val nearest = choices.orEmpty().mapNotNull { candidate -> distance(candidate)?.let { candidate to it } }.minByOrNull { it.second }
            val match = when {
                live == null -> ReferenceMatch.UNKNOWN
                picker == SettingPicker.APERTURE && live.lens?.mounted == false -> ReferenceMatch.NO_LENS
                picker == SettingPicker.APERTURE && info.lens != null && !live.lens?.name.isNullOrBlank() &&
                    !info.lens.equals(live.lens?.name, true) -> ReferenceMatch.DIFFERENT_LENS
                current != null && (distance(current) ?: Double.MAX_VALUE) < 0.015 -> ReferenceMatch.SAME
                picker == SettingPicker.APERTURE && info.focalLengthMm == null -> ReferenceMatch.NO_FOCAL
                picker == SettingPicker.APERTURE && (live.lens == null || info.lens != null && live.lens.name.isBlank()) ->
                    ReferenceMatch.UNAVAILABLE
                nearest == null -> ReferenceMatch.UNAVAILABLE
                nearest.second < 0.015 -> ReferenceMatch.SELECTABLE
                nearest.second <= ln(2.0) / (if (picker == SettingPicker.APERTURE) 2 else 1) -> ReferenceMatch.NEARBY
                else -> ReferenceMatch.UNAVAILABLE
            }
            add(ReferenceAdvice(picker, label, current, match, nearest?.first?.takeIf {
                match == ReferenceMatch.SELECTABLE || match == ReferenceMatch.NEARBY
            }))
        }
        info.iso?.let { numeric(SettingPicker.ISO, it.toDouble(), actual?.iso, exposure?.iso) }
        info.seconds?.let { numeric(SettingPicker.SHUTTER, it, actual?.shutter, exposure?.shutter) }
        info.aperture?.let { numeric(SettingPicker.APERTURE, it, actual?.aperture, exposure?.aperture) }
        info.autoWhiteBalance?.let { automatic ->
            val choice = capabilities?.takeIf { it.matrix.supports(CameraFeature.WHITE_BALANCE_CONTROL) }?.whiteBalance?.firstOrNull { it.equals("auto", true) }
            val match = when {
                !automatic -> ReferenceMatch.MANUAL
                actual == null -> ReferenceMatch.UNKNOWN
                actual.whiteBalance.equals("auto", true) -> ReferenceMatch.SAME
                choice == null -> ReferenceMatch.UNAVAILABLE
                else -> ReferenceMatch.SELECTABLE
            }
            add(ReferenceAdvice(SettingPicker.WHITE_BALANCE, if (automatic) "auto" else "manual",
                actual?.whiteBalance, match, choice.takeIf { match == ReferenceMatch.SELECTABLE }))
        }
    }
}
