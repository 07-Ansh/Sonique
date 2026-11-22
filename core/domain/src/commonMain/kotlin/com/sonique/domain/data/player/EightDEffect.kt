package com.sonique.domain.data.player

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt

enum class EightDDirection(val sign: Int) {
    LEFT_TO_RIGHT(1),
    RIGHT_TO_LEFT(-1),
    ;

    companion object {
        fun fromStored(value: String): EightDDirection = entries.firstOrNull { it.name == value } ?: LEFT_TO_RIGHT
    }
}

/**
 * Seconds per complete LFO cycle, not an intensity level.
 *
 * Bounds, step, and default period (10s):
 * MIN = 3.0s, MAX = 30.0s, STEP = 0.5s.
 */
data class EightDEffect(
    val direction: EightDDirection = EightDDirection.LEFT_TO_RIGHT,
    val periodSeconds: Float = DEFAULT_PERIOD_SECONDS,
) {
    val radiansPerSecond: Double
        get() = direction.sign * 2 * PI / normalizePeriod(periodSeconds)

    fun normalized(): EightDEffect = copy(periodSeconds = normalizePeriod(periodSeconds))

    companion object {
        const val MIN_PERIOD_SECONDS = 3f
        const val MAX_PERIOD_SECONDS = 30f
        const val PERIOD_STEP_SECONDS = 0.5f
        const val DEFAULT_PERIOD_SECONDS = 10f

        /** Duration in ms for smooth crossfade transitions when toggling effect on/off. */
        const val TRANSITION_MS = 50L

        fun normalizePeriod(value: Float): Float {
            if (!value.isFinite()) return DEFAULT_PERIOD_SECONDS
            val clamped = value.coerceIn(MIN_PERIOD_SECONDS, MAX_PERIOD_SECONDS)
            return (clamped / PERIOD_STEP_SECONDS).roundToInt() * PERIOD_STEP_SECONDS
        }
    }
}

/**
 * The spherical-head model of Brown & Duda, "A Structural Model for Binaural Sound Synthesis",
 * IEEE Trans. Speech Audio Process. 6(5), 1998, p. 477, equations (2)-(5). Constants:
 * Head radius a = 8.75 cm, c = 343 m/s, α_min = 0.1, θ_min = 150°.
 *
 * Azimuth: 0 = straight ahead, +π/2 = right, ±π = behind, -π/2 = left.
 */
object EightDHead {
    const val HEAD_RADIUS_M = 0.0875
    const val RADIUS_METERS = HEAD_RADIUS_M
    const val SPEED_OF_SOUND_M_S = 343.0
    const val SPEED_OF_SOUND_METERS_PER_SECOND = SPEED_OF_SOUND_M_S
    const val ALPHA_MIN = 0.1
    const val THETA_MIN_RADIANS = 150.0 * PI / 180.0

    /** 2·ω0 with ω0 = c/a (equations 3 and 4), in rad/s: zero of the ear's shadow sits at β/α. */
    const val SHADOW_BETA_RADIANS_PER_SECOND = 2 * SPEED_OF_SOUND_M_S / HEAD_RADIUS_M
    const val BETA_ZERO_RAD_S = SHADOW_BETA_RADIANS_PER_SECOND

    /** Longest delay [earDelaySeconds] returns: (a/c)(1 + π/2), 0.656 ms for an adult head. */
    const val MAX_DELAY_SECONDS = HEAD_RADIUS_M / SPEED_OF_SOUND_M_S * (1 + PI / 2)

    enum class Ear(internal val axis: Double) { LEFT(-PI / 2), RIGHT(PI / 2) }

    /** Angle of incidence θ for [ear], between the ear's axis and the source, in 0..π. */
    fun incidence(
        azimuth: Double,
        ear: Ear,
    ): Double {
        val u = azimuth - ear.axis + PI
        return abs(u - 2 * PI * floor(u / (2 * PI)) - PI)
    }

    /** Equation (5): where the head-shadow zero sits; 2 at the ear (+6 dB highs), 0.1 at 150°. */
    fun alpha(theta: Double): Double = (1 + ALPHA_MIN / 2) + (1 - ALPHA_MIN / 2) * cos(theta / THETA_MIN_RADIANS * PI)

    /**
     * α of the brighter of the two ears when one ear sits at [theta]; the other is at π − θ.
     */
    fun brighterAlpha(theta: Double): Double = max(alpha(theta), alpha(PI - theta))

    /**
     * High-frequency gain of [EightDHeadShadow] at [theta]: α relative to the brighter ear.
     */
    fun shadowGain(theta: Double): Double = alpha(theta) / brighterAlpha(theta)

    /** Pole of [EightDHeadShadow] at [theta] in rad/s, β over the brighter ear's α; equal for both ears. */
    fun shadowPole(theta: Double): Double = SHADOW_BETA_RADIANS_PER_SECOND / brighterAlpha(theta)

    /**
     * Equation (2), Woodworth's delay relative to the head's centre, shifted by a/c.
     */
    fun earDelaySeconds(theta: Double): Double {
        val r = HEAD_RADIUS_M / SPEED_OF_SOUND_M_S
        val relative = if (theta < PI / 2) -r * cos(theta) else r * (theta - PI / 2)
        return relative + r
    }
}

/**
 * Bilinear transform head shadow filter: H(s) = (g·s + p)/(s + p).
 * Unity at DC and g at Nyquist, so lows reach both ears unchanged while highs follow the head's shadow.
 */
class EightDHeadShadow {
    private var k = 0.0
    private var x1 = 0.0
    private var y1 = 0.0

    fun setSampleRate(sampleRate: Int) {
        k = 2.0 * sampleRate.coerceAtLeast(1)
    }

    fun process(
        x: Double,
        gain: Double,
        pole: Double,
    ): Double {
        val norm = 1 / (pole + k)
        val y = ((pole + gain * k) * x + (pole - gain * k) * x1 - (pole - k) * y1) * norm
        x1 = x
        y1 = y
        return y
    }

    fun reset() {
        x1 = 0.0
        y1 = 0.0
    }
}
