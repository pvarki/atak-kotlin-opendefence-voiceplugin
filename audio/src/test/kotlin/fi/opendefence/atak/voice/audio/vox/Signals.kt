// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.vox

import fi.opendefence.atak.voice.audio.codec.FRAME_SAMPLES
import fi.opendefence.atak.voice.audio.codec.SAMPLE_RATE_HZ
import java.util.Random
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** A sample stream, one sample a call: a fun interface, so no sample is boxed. */
internal fun interface Gen {
    fun next(): Double
}

/** The samples in [seconds] at 48 kHz. */
internal fun samples(seconds: Double): Int = (seconds * SAMPLE_RATE_HZ).roundToInt()

/** The RMS of a signal at [dbfs], where a full-scale square wave reads 0 dBFS, as in the gate. */
private fun rms(dbfs: Double): Double = 32768 * 10.0.pow(dbfs / 20)

private enum class Pass { HIGH, LOW, BAND }

/**
 * [src] through an RBJ (Audio EQ Cookbook) biquad at [hz], in transposed direct form II: the tests' own filters, written
 * apart from the gate's. Butterworth unless [q] says otherwise; the band-pass peaks at 0 dB.
 */
private fun filter(
    src: Gen,
    pass: Pass,
    hz: Double,
    q: Double = 1 / sqrt(2.0),
): Gen {
    val w = 2 * PI * hz / SAMPLE_RATE_HZ
    val c = cos(w)
    val alpha = sin(w) / (2 * q)
    val a0 = 1 + alpha
    val (b0, b1, b2) =
        when (pass) {
            Pass.HIGH -> listOf((1 + c) / 2, -(1 + c), (1 + c) / 2)
            Pass.LOW -> listOf((1 - c) / 2, 1 - c, (1 - c) / 2)
            Pass.BAND -> listOf(alpha, 0.0, -alpha)
        }.map { it / a0 }
    val a1 = -2 * c / a0
    val a2 = (1 - alpha) / a0
    var z1 = 0.0
    var z2 = 0.0
    return Gen {
        val x = src.next()
        val y = b0 * x + z1
        z1 = b1 * x - a1 * y + z2
        z2 = b2 * x - a2 * y
        y
    }
}

/** This signal through the reference 150 Hz high-pass, from rest: what the gate hears of it. */
internal fun DoubleArray.highPassed(): DoubleArray {
    var i = 0
    val g = filter({ this[i++] }, Pass.HIGH, 150.0)
    return DoubleArray(size) { g.next() }
}

/** Paul Kellet's refined pink filter over [white]. */
private fun pink(white: Gen): Gen {
    val b = DoubleArray(7)
    return Gen {
        val w = white.next()
        b[0] = 0.99886 * b[0] + w * 0.0555179
        b[1] = 0.99332 * b[1] + w * 0.0750759
        b[2] = 0.96900 * b[2] + w * 0.1538520
        b[3] = 0.86650 * b[3] + w * 0.3104856
        b[4] = 0.55000 * b[4] + w * 0.5329522
        b[5] = -0.7616 * b[5] - w * 0.0168980
        val out = b.sum() + w * 0.5362
        b[6] = w * 0.115926
        out
    }
}

/** A leaky integrator over [white]: -6 dB an octave above 8 Hz. */
private fun brown(white: Gen): Gen {
    var s = 0.0
    return Gen {
        s = 0.999 * s + white.next()
        s
    }
}

/** One period of 50 Hz mains hum, 960 samples: harmonics 1 to 7, the k-th at 1/k. */
private val HUM_PERIOD = DoubleArray(SAMPLE_RATE_HZ / 50) { i -> (1..7).sumOf { k -> sin(2 * PI * 50 * k * i / SAMPLE_RATE_HZ) / k } }

/** [HUM_PERIOD] over [white] 39 dB down. */
private fun hum(white: Gen): Gen {
    var i = 0
    return Gen { HUM_PERIOD[i++ % HUM_PERIOD.size] + 0.01 * white.next() }
}

/**
 * The stationary noises the gate is tested on, each from a seeded [Random]. [of] sets a noise's level by its RMS after
 * the reference 150 Hz high-pass, so brown noise and the drone are as loud as the gate hears them.
 */
internal enum class Noise {
    /** Gaussian white noise, java.util.Random's. */
    WHITE,

    /** Pink noise, -3 dB an octave. */
    PINK,

    /** Brown noise, -6 dB an octave: rumble. */
    BROWN,

    /** The 300 to 3400 Hz telephone band: a narrowband headset's hiss. */
    BAND,

    /** An 80 Hz-wide band at 1 kHz: a whine. */
    NARROW,

    /** 50 Hz mains hum up to its 7th harmonic. */
    HUM,

    /** The 80 to 250 Hz band: an engine's drone. */
    DRONE,
    ;

    private fun gen(r: Random): Gen {
        val white = Gen { r.nextGaussian() }
        return when (this) {
            WHITE -> white
            PINK -> pink(white)
            BROWN -> brown(white)
            BAND -> filter(filter(white, Pass.HIGH, 300.0), Pass.LOW, 3400.0)
            NARROW -> filter(white, Pass.BAND, 1000.0, q = 1000.0 / 80)
            HUM -> hum(white)
            DRONE -> filter(filter(white, Pass.HIGH, 80.0), Pass.LOW, 250.0)
        }
    }

    /** The gain that puts this noise at 0 dBFS after the reference high-pass, measured once on 10 s of its own. */
    private val unit: Double by lazy {
        val g = filter(gen(Random(-1)), Pass.HIGH, 150.0)
        repeat(samples(0.1)) { g.next() } // the filters' start
        val n = samples(10.0)
        var sum = 0.0
        repeat(n) {
            val y = g.next()
            sum += y * y
        }
        rms(0.0) / sqrt(sum / n)
    }

    /** [seconds] of this noise from [seed], at [dbfs] after the reference high-pass. */
    fun of(
        dbfs: Double,
        seconds: Double,
        seed: Long,
    ): DoubleArray {
        val g = gen(Random(seed))
        val a = unit * 10.0.pow(dbfs / 20)
        return DoubleArray(samples(seconds)) { a * g.next() }
    }
}

/** [seconds] of a [hz] sine from phase 0, at a raw RMS of [dbfs]. */
internal fun sine(
    hz: Double,
    dbfs: Double,
    seconds: Double,
): DoubleArray {
    val a = sqrt(2.0) * rms(dbfs)
    return DoubleArray(samples(seconds)) { a * sin(2 * PI * hz * it / SAMPLE_RATE_HZ) }
}

/** A Hann-windowed burst of white noise [ms] long, whose RMS over its length is [dbfs]: a click. */
internal fun hannBurst(
    ms: Int,
    dbfs: Double,
    seed: Long,
): DoubleArray {
    val x = Noise.WHITE.of(dbfs, ms / 1000.0, seed)
    // The window's sin² has a mean square of 3/8.
    return DoubleArray(x.size) { x[it] * sqrt(8.0 / 3) * sin(PI * (it + 0.5) / x.size).pow(2) }
}

/** This signal under a gain of [db] dB at each second from its start: a ramp, a fade or a step. */
internal inline fun DoubleArray.gain(db: (seconds: Double) -> Double): DoubleArray =
    DoubleArray(size) { this[it] * 10.0.pow(db(it.toDouble() / SAMPLE_RATE_HZ) / 20) }

/** This signal with [part] added from sample [at], as far as it reaches. */
internal fun DoubleArray.mix(
    part: DoubleArray,
    at: Int,
): DoubleArray = copyOf().also { for (i in 0 until minOf(part.size, size - at)) it[at + i] += part[i] }

/** This signal with [part] in place of its own samples from [at], as far as it reaches. */
internal fun DoubleArray.put(
    part: DoubleArray,
    at: Int,
): DoubleArray = copyOf().also { part.copyInto(it, at, 0, minOf(part.size, size - at)) }

/** [x] in the record's 960-sample frames, each sample rounded and clipped to 16 bits; a last part frame is dropped. */
internal fun frames(x: DoubleArray): List<ShortArray> =
    List(x.size / FRAME_SAMPLES) { f ->
        ShortArray(FRAME_SAMPLES) { x[f * FRAME_SAMPLES + it].coerceIn(-32768.0, 32767.0).roundToInt().toShort() }
    }

/** The gate's answer after each frame of [x], the frames for which [busy] answers true busy. */
internal fun VoxGate.decide(
    x: DoubleArray,
    busy: (frame: Int) -> Boolean = { false },
): BooleanArray = frames(x).mapIndexed { i, f -> frame(f, busy(i)) }.toBooleanArray()

/** The frames after which the gate opened, from closed before the first one. */
internal fun BooleanArray.opens(): List<Int> = indices.filter { this[it] && (it == 0 || !this[it - 1]) }

/** The frames after which the gate closed. */
internal fun BooleanArray.closes(): List<Int> = indices.filter { it > 0 && !this[it] && this[it - 1] }
