// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.vox

import fi.opendefence.atak.voice.audio.codec.FRAME_SAMPLES
import fi.opendefence.atak.voice.audio.codec.SAMPLE_RATE_HZ
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant.VOX_SENSITIVITY_DEFAULT
import fi.opendefence.atak.voice.audio.ipc.IVoicePlant.VOX_SENSITIVITY_MAX
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The regression set's clips and their SHA-256s, the values SOURCES.md lists beside them: twelve LibriVox phrases in
 * Finnish and English from six readers, each cut by ffmpeg to the phrase and 100 ms either side.
 */
private val CLIPS =
    mapOf(
        "fi01" to "b14b079f2c1586e549daaff57cb8b542545c740909ac242db31bea23db6cb1d7", // pragma: allowlist secret
        "fi02" to "5f9d7c2e792d1a4826f4e9ae86a03d8536ef45a6da049eaf90368f8e77e34174", // pragma: allowlist secret
        "fi03" to "f4a04697601ef03444186ac80106936368d2609523d0840bc0b7b0ed5b6271c7", // pragma: allowlist secret
        "fi04" to "1848e9b5edce8bcde819962576338718461eab925106cbffe4db53470d1a0827", // pragma: allowlist secret
        "fi05" to "161d0a96700295d7e111c45f3b06a738a684b712aa4a95db935999137b9cf7b2", // pragma: allowlist secret
        "fi06" to "ea83c5b4e235ef189d211644baf35358ab68fab5b96c7abd4e81b8c169d772cd", // pragma: allowlist secret
        "en01" to "2eeef084274ae642a760440c3edad11bc3cea47a92385654fd97dc502d18b9f7", // pragma: allowlist secret
        "en02" to "af3f5b7811f7843d1ae3cfedbcc38f61ccc41b80e6da9fb93022cd561426d705", // pragma: allowlist secret
        "en03" to "d517034c74eb2f5577db5b27bc7f750d36b00317d99c87838842449f30e73dac", // pragma: allowlist secret
        "en04" to "736ead4f717d6be365e82e1b5f22406f7fc9d047f1a6a10ca67f3a0e398a48c7", // pragma: allowlist secret
        "en05" to "3b053041f30645f7a10036ddbda7513879d60074559ed30b234e8b6a03656aff", // pragma: allowlist secret
        "en06" to "d5e0838782383878c1c05ccd1184c5d558bce40e14d9216a8883c972f52f0f01", // pragma: allowlist secret
    )

/** A 10 ms block at 48 kHz, the unit of the levels and the labels. */
private const val BLOCK = SAMPLE_RATE_HZ / 100

/** The noise before each clip: the gate's warm-up and a second more, which must open nothing. */
private val LEAD = samples(2.0)

/** The mean square of a level in dBFS, where a full-scale square wave reads 0, as in the gate. */
private fun power(dbfs: Double): Double = 32768.0 * 32768.0 * 10.0.pow(dbfs / 10)

/** A test resource under vox/. */
private fun resource(name: String): ByteArray =
    VoxRegressionTest::class.java.getResourceAsStream("/vox/$name")?.use { it.readBytes() } ?: fail("no resource vox/$name")

/**
 * A clip's samples, once a small chunk walker has found it to be RIFF PCM, 16 kHz, mono, 16-bit: the chunks are walked,
 * not a 44-byte header assumed, so an extra chunk before the samples still reads.
 */
private fun pcm(
    name: String,
    bytes: ByteArray,
): ShortArray {
    val le = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

    fun id(at: Int) = String(bytes, at, 4, Charsets.US_ASCII)
    assertEquals("RIFF WAVE", "${id(0)} ${id(8)}", name)
    var format: List<Number>? = null
    var data: ShortArray? = null
    var at = 12
    while (at + 8 <= bytes.size) {
        val size = le.getInt(at + 4)
        when (id(at)) {
            "fmt " -> format = listOf(le.getShort(at + 8), le.getShort(at + 10), le.getInt(at + 12), le.getShort(at + 22))
            "data" -> data = ShortArray(size / 2) { le.getShort(at + 8 + 2 * it) }
        }
        at += 8 + size + (size and 1)
    }
    assertEquals(listOf(1, 1, 16_000, 16), format?.map { it.toInt() }, "$name: PCM, mono, 16 kHz, 16-bit")
    return data ?: fail("$name has no data chunk")
}

/** [x] at 48 kHz: three samples for each one, by linear interpolation toward the next, the last held. */
private fun upsampled(x: ShortArray): DoubleArray =
    DoubleArray(3 * x.size) {
        val i = it / 3
        val next = if (i + 1 < x.size) x[i + 1] else x[i]
        x[i] + (next - x[i]) * (it % 3) / 3.0
    }

/** The mean square of each whole 10 ms block of [y]. */
private fun blockPowers(y: DoubleArray): DoubleArray =
    DoubleArray(y.size / BLOCK) { b ->
        var sum = 0.0
        for (i in b * BLOCK until (b + 1) * BLOCK) sum += y[i] * y[i]
        sum / BLOCK
    }

/** A clip at 48 kHz, its 10 ms blocks' power after the reference high-pass, and its active level's power. */
private class Clip(
    name: String,
) {
    val speech = upsampled(pcm(name, resource("$name.wav")))
    val clean = blockPowers(speech.highPassed())

    /** The power mean of the blocks within 30 dB of the loudest. */
    val active = clean.max().let { loudest -> clean.filter { it >= loudest / 1000 }.average() }
}

/**
 * VOX's gate on recorded speech (VOICE-ROADMAP M6b, the acceptance as tested): the regression set in resources/vox,
 * whose SOURCES.md gives each clip's source, reader, text and cut. Each clip is upsampled to 48 kHz, its active level
 * after the reference high-pass set to -26 or -32 dBFS (14 or 8 dB over the default start threshold), and laid over
 * seeded white, pink or brown noise at -70, -60 or -55 dBFS, under the continue threshold as any noise over the start
 * one opens the gate, after 2 s of the noise alone and with 3 s after it: 216 trials. The labels come from the clean
 * clip, so no label file exists.
 */
class VoxRegressionTest {
    @Test
    fun `the clips are the pinned ones`() {
        val sources = String(resource("SOURCES.md"), Charsets.UTF_8).lines()
        for ((name, sha256) in CLIPS) {
            val bytes = resource("$name.wav")
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            assertEquals(sha256, digest, "$name.wav")
            assertTrue(sources.any { "$name.wav" in it && sha256 in it }, "SOURCES.md lists $name.wav with its SHA-256")
            pcm(name, bytes)
        }
    }

    /**
     * The detectable onset is the first 10 ms block from which four blocks in a row of speech plus the mean noise power
     * are each 1 dB or more over the start threshold; the end is the last block whose clean level is at or over both
     * the noise and the active level less 30 dB. Nothing opens in the lead-in; at least 98 % of trials open; and each
     * that opens does so once up to 1 s after its end, decides at most 60 ms after its detectable onset where it has
     * one, and stays open from the decision through its end.
     */
    @Test
    fun `recorded speech opens once, on time, and stays open to its end`() {
        var trials = 0
        val missed = mutableListOf<String>()
        val failures = mutableListOf<String>()
        for ((c, name) in CLIPS.keys.withIndex()) {
            val clip = Clip(name)
            val size = LEAD + clip.speech.size + samples(3.0)
            for (noise in listOf(Noise.WHITE, Noise.PINK, Noise.BROWN)) {
                val unit = noise.of(0.0, size.toDouble() / SAMPLE_RATE_HZ, 100L * c + noise.ordinal)
                for (level in listOf(-26.0, -32.0)) {
                    for (under in listOf(-70.0, -60.0, -55.0)) {
                        trials++
                        val trial = "$name in $noise noise at $under dBFS, speech at $level dBFS"
                        val broken = broken(clip, unit, level, under)
                        if (broken == null) missed += trial else failures += broken.map { "$trial: $it" }
                    }
                }
            }
        }
        assertEquals(216, trials)
        assertTrue(failures.isEmpty(), failures.joinToString("\n"))
        assertTrue(missed.size <= 0.02 * trials, "${missed.size} of $trials trials never opened:\n${missed.joinToString("\n")}")
    }

    /**
     * A quiet room at the most sensitive position, with no speech: 20 s of seeded white, pink, brown or band noise at
     * -55 or -60 dBFS, the peaks the owner's AirPods logged in a quiet room (2026-10-24), opens nothing; after half a
     * second of speech-level tone over it, the gate closes again within its hold and stays closed.
     */
    @Test
    fun `a quiet room's noise opens nothing at the most sensitive position`() {
        for (noise in Noise.entries) {
            for (floor in listOf(-55.0, -60.0)) {
                val gate = VoxGate(VOX_WARM_FRAMES).apply { startAt(startFor(VOX_SENSITIVITY_MAX)) }
                assertEquals(emptyList(), gate.decide(noise.of(floor, 20.0, 7)).opens(), "$noise noise at $floor dBFS")
                val after = gate.decide(sine(1000.0, -26.0, 0.5) + noise.of(floor, 10.0, 8))
                assertEquals(listOf(1), after.opens(), "$noise noise at $floor dBFS after speech")
                assertTrue(after.drop(25 + 14).none { it }, "$noise noise at $floor dBFS holds the gate after speech")
            }
        }
    }

    /**
     * The rules one trial breaks, or null when the gate never opens: [clip] at [level] dBFS over [unit], a 0 dBFS noise,
     * brought to [under] dBFS.
     */
    private fun broken(
        clip: Clip,
        unit: DoubleArray,
        level: Double,
        under: Double,
    ): List<String>? {
        val gain = sqrt(power(level) / clip.active)
        val noise = power(under)
        val noiseGain = sqrt(noise / power(0.0))
        val x = DoubleArray(unit.size) { unit[it] * noiseGain }
        for (i in clip.speech.indices) x[LEAD + i] += gain * clip.speech[i]
        val open = VoxGate(VOX_WARM_FRAMES).decide(x)
        val s = DoubleArray(clip.clean.size) { clip.clean[it] * gain * gain }
        val detectable = power(startFor(VOX_SENSITIVITY_DEFAULT) + 1.0) // 1 dB over the default start threshold
        val onset = (0..s.size - 4).firstOrNull { b -> (b until b + 4).all { s[it] + noise >= detectable } }
        val end = LEAD + (s.indices.last { s[it] >= maxOf(noise, power(level - 30)) } + 1) * BLOCK
        val broken = mutableListOf<String>()
        if ((0 until LEAD / FRAME_SAMPLES).any { open[it] }) broken += "opened in the lead-in"
        val opens = open.opens()
        val decided = opens.firstOrNull() ?: return null
        val count = opens.count { (it + 1) * FRAME_SAMPLES <= end + SAMPLE_RATE_HZ }
        if (count != 1) broken += "opened $count times up to 1 s after its end"
        if (onset != null) {
            val ms = ((decided + 1) * FRAME_SAMPLES - LEAD - onset * BLOCK) * 1000.0 / SAMPLE_RATE_HZ
            if (ms > 60) broken += "decided $ms ms after its detectable onset"
        }
        val endFrame = (end - 1) / FRAME_SAMPLES
        if (decided > endFrame || !(decided..endFrame).all { open[it] }) broken += "not open from the decision through its end"
        return broken
    }
}
