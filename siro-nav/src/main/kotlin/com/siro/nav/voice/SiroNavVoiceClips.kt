/**
 * وظيفة الملف: اختيار معرّف المقطع الصوتي لمناورة تدخل نفقاً أو جسراً (نفس منطق حزمة siro_nav بفلاتر).
 * الحزمة لا تحمل ملفات الصوت؛ المعرّفات هي أسماء الملفات (بلا .mp3) في حزم siro_nav الصوتية.
 */
package com.siro.nav.voice

object SiroNavVoiceClips {

    /**
     * Clip for a maneuver that leads into a tunnel or bridge, or null when none applies.
     * [envNext] is `tunnel` or `bridge`; [envVariant] is `kobri` for Egypt and Saudi Arabia.
     */
    fun envClipId(
        envNext: String,
        envVariant: String? = null,
        maneuverSign: Int,
        distanceMeters: Double
    ): String? {
        val tunnel = envNext == "tunnel"
        val kobri = !tunnel && envVariant == "kobri"
        val noun = if (tunnel) "enter_tunnel" else if (kobri) "take_kobri" else "take_bridge"
        if (distanceMeters <= 35.0) {
            return when (maneuverSign) {
                -7 -> "${noun}_keep_left"
                7 -> "${noun}_keep_right"
                -1 -> "${noun}_slight_left"
                1 -> "${noun}_slight_right"
                else -> "${noun}_now"
            }
        }
        val bin = when {
            distanceMeters <= 125.0 -> "100m"
            distanceMeters <= 250.0 -> "200m"
            distanceMeters <= 400.0 -> "300m"
            distanceMeters <= 700.0 -> "500m"
            else -> null
        }
        return bin?.let { "after_${it}_$noun" }
    }

    /** "ثم ..." clip for a tunnel/bridge maneuver that follows right after another one. */
    fun thenEnvClipId(envNext: String, envVariant: String? = null): String =
        if (envNext == "tunnel") "then_enter_tunnel"
        else if (envVariant == "kobri") "then_take_kobri"
        else "then_take_bridge"

    private val turnRight = setOf(2, 3)
    private val turnLeft = setOf(-2, -3)
    private val uTurn = setOf(8, -8, -98)

    /** Immediate ("now") clip for a maneuver; null for "continue" (0) and via points (5). */
    fun immediateClipId(maneuverSign: Int, exitNumber: Int? = null): String? = when (maneuverSign) {
        2 -> "turn_right_now"
        -2 -> "turn_left_now"
        1 -> "slight_right_now"
        -1 -> "slight_left_now"
        3 -> "sharp_right_now"
        -3 -> "sharp_left_now"
        7 -> "keep_right"
        -7 -> "keep_left"
        8, -8, -98 -> "u_turn_now"
        4 -> "arrived_successfully"
        6 -> if (exitNumber != null && exitNumber in 1..6) "roundabout_exit_$exitNumber" else "enter_roundabout_now"
        -6 -> "leave_roundabout"
        else -> null
    }

    private class Bin(val max: Double, val name: String, val turns: Boolean, val roundabout: Boolean, val uturn: Boolean)

    private val bins = listOf(
        Bin(60.0, "50m", true, true, false),
        Bin(125.0, "100m", true, false, true),
        Bin(175.0, "150m", true, false, false),
        Bin(225.0, "200m", true, false, false),
        Bin(275.0, "250m", true, false, false),
        Bin(350.0, "300m", true, true, false),
        Bin(450.0, "400m", true, true, false),
        Bin(600.0, "500m", true, true, false),
        Bin(850.0, "750m", true, false, false),
        Bin(1200.0, "1km", true, false, false)
    )

    /**
     * Pre-recorded clip for a maneuver at a distance, mirroring siro_nav's NavVoiceEngine.
     * [priority] 0 means "now". Pass [envNext]/[envVariant] for a maneuver that enters a tunnel/bridge.
     * Returns null when nothing should be spoken yet.
     */
    fun resolveClipId(
        maneuverSign: Int,
        distanceMeters: Double,
        priority: Int = 2,
        exitNumber: Int? = null,
        envNext: String? = null,
        envVariant: String? = null
    ): String? {
        if (envNext != null) {
            envClipId(envNext, envVariant, maneuverSign, distanceMeters)?.let { return it }
        }
        if (distanceMeters <= 35.0 || priority == 0) return immediateClipId(maneuverSign, exitNumber)
        val bin = bins.firstOrNull { distanceMeters <= it.max } ?: return null
        return when {
            bin.turns && maneuverSign in turnRight -> "after_${bin.name}_turn_right"
            bin.turns && maneuverSign in turnLeft -> "after_${bin.name}_turn_left"
            bin.roundabout && maneuverSign == 6 -> "after_${bin.name}_roundabout"
            bin.uturn && maneuverSign in uTurn -> "after_${bin.name}_u_turn"
            else -> null
        }
    }

    /** "ثم ..." clip for a maneuver following right after another one (falls back to the "now" clip). */
    fun chainClipId(
        maneuverSign: Int,
        exitNumber: Int? = null,
        envNext: String? = null,
        envVariant: String? = null,
        hasClip: (String) -> Boolean
    ): String? {
        if (envNext != null) {
            val envThen = thenEnvClipId(envNext, envVariant)
            if (hasClip(envThen)) return envThen
        }
        val then = when (maneuverSign) {
            2 -> "then_turn_right"
            -2 -> "then_turn_left"
            1 -> "then_slight_right"
            -1 -> "then_slight_left"
            3 -> "then_sharp_right"
            -3 -> "then_sharp_left"
            7 -> "then_keep_right"
            -7 -> "then_keep_left"
            8, -8, -98 -> "then_u_turn"
            6 -> if (exitNumber != null && exitNumber in 1..6) return "roundabout_exit_$exitNumber" else "then_enter_roundabout"
            else -> null
        }
        if (then != null && hasClip(then)) return then
        return immediateClipId(maneuverSign, exitNumber)
    }
}
