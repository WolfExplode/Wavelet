package tonearm

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

val BANDS = listOf(31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000)
const val EQ_RANGE = 12f

data class EqSettings(
    val on: Boolean = false,
    val preamp: Float = 0f,
    val gains: List<Float> = List(BANDS.size) { 0f },
    val bass: Float = 0f,
    val treble: Float = 0f,
)

/** One second-order filter (Audio EQ Cookbook), normalised so a0 = 1. */
class Biquad(b0: Double, b1: Double, b2: Double, a0: Double, a1: Double, a2: Double) {
    val b0 = b0 / a0; val b1 = b1 / a0; val b2 = b2 / a0; val a1 = a1 / a0; val a2 = a2 / a0

    fun gainDb(freq: Double, rate: Int): Double {
        val w = 2 * PI * freq / rate
        fun mag(c0: Double, c1: Double, c2: Double) =
            hypot(c0 + c1 * cos(w) + c2 * cos(2 * w), c1 * sin(w) + c2 * sin(2 * w))
        return 20 * log10(mag(b0, b1, b2) / mag(1.0, a1, a2))
    }

    companion object {
        fun peak(freq: Double, db: Double, rate: Int, q: Double = 1.41): Biquad {
            val a = 10.0.pow(db / 40); val w = 2 * PI * freq / rate; val al = sin(w) / (2 * q); val c = cos(w)
            return Biquad(1 + al * a, -2 * c, 1 - al * a, 1 + al / a, -2 * c, 1 - al / a)
        }

        fun shelf(freq: Double, db: Double, rate: Int, high: Boolean): Biquad {
            val a = 10.0.pow(db / 40); val w = 2 * PI * freq / rate; val c = cos(w) * if (high) -1 else 1
            val k = 2 * sqrt(a) * sin(w) / 2 * sqrt(2.0)
            val s = if (high) -1 else 1
            return Biquad(
                a * ((a + 1) - (a - 1) * c + k), s * 2 * a * ((a - 1) - (a + 1) * c), a * ((a + 1) - (a - 1) * c - k),
                (a + 1) + (a - 1) * c + k, s * -2 * ((a - 1) + (a + 1) * c), (a + 1) + (a - 1) * c - k,
            )
        }
    }
}

fun EqSettings.filters(rate: Int): List<Biquad> = buildList {
    BANDS.forEachIndexed { i, f -> if (gains[i] != 0f && f < rate * 0.45) add(Biquad.peak(f.toDouble(), gains[i].toDouble(), rate)) }
    if (bass != 0f) add(Biquad.shelf(100.0, bass.toDouble(), rate, false))
    if (treble != 0f && rate > 20000) add(Biquad.shelf(8000.0, treble.toDouble(), rate, true))
}

/** Runs the filters over interleaved samples (-1..1) and holds peaks at full scale instead of clipping them. */
class Equalizer(private val rate: Int, private val channels: Int) {
    private var settings = EqSettings()
    private var filters = emptyList<Biquad>()
    private var z = emptyArray<DoubleArray>()
    private var pre = 1.0
    private var held = 1.0
    private val release = exp(-1.0 / (0.15 * rate))

    fun use(s: EqSettings) {
        if (s == settings) return
        val next = s.filters(rate)
        if (next.size != filters.size) z = Array(next.size) { DoubleArray(channels * 2) }
        filters = next
        pre = 10.0.pow(s.preamp / 20.0)
        settings = s
    }

    fun frame(x: DoubleArray) {
        if (!settings.on) return
        var top = 0.0
        for (c in 0 until channels) {
            var v = x[c] * pre
            for (i in filters.indices) {
                val f = filters[i]; val s = z[i]
                val y = f.b0 * v + s[c * 2]
                s[c * 2] = f.b1 * v - f.a1 * y + s[c * 2 + 1]
                s[c * 2 + 1] = f.b2 * v - f.a2 * y
                v = y
            }
            x[c] = v
            top = max(top, abs(v))
        }
        held = max(top, 1 + (held - 1) * release).coerceAtLeast(1.0)
        for (c in 0 until channels) x[c] /= held
    }
}
