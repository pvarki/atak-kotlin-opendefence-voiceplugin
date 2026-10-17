// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.playback

import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The playback AudioTrack on a real handset or emulator (the owner runs these). The JVM has no AudioTrack, so these
 * are the only tests of what PcmTrack asks of the platform. They play silence and need no permission.
 */
@RunWith(AndroidJUnit4::class)
class PcmTrackTest {
    private var captureSession = 0
    private val pcm = PcmTrack(captureSession = { captureSession }, preferred = { null })

    @Test
    @SdkSuppress(minSdkVersion = Build.VERSION_CODES.TIRAMISU) // AudioTrack.getAudioAttributes
    fun noAppMayCaptureTheVoicePlayed() {
        try {
            assertNotNull(pcm.open(overSco = false))
            val attributes = checkNotNull(pcm.track).audioAttributes
            assertEquals(AudioAttributes.ALLOW_CAPTURE_BY_NONE, attributes.allowedCapturePolicy)
            assertEquals(AudioAttributes.USAGE_VOICE_COMMUNICATION, attributes.usage)
        } finally {
            pcm.close()
        }
    }

    @Test
    @SdkSuppress(minSdkVersion = Build.VERSION_CODES.TIRAMISU) // AudioTrack.getAudioAttributes
    fun onTheSpeakerTheFastTrackPlaysGameUsageAtLowLatencyAndNoAppMayCaptureIt() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val audio = context.getSystemService(AudioManager::class.java)
        val speaker = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).first { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
        val onSpeaker = PcmTrack(captureSession = { 0 }, preferred = { speaker })
        try {
            assertNotNull(onSpeaker.open(overSco = false))
            val t = checkNotNull(onSpeaker.track)
            assertTrue(onSpeaker.fast)
            assertEquals(AudioAttributes.ALLOW_CAPTURE_BY_NONE, t.audioAttributes.allowedCapturePolicy)
            assertEquals(AudioAttributes.USAGE_GAME, t.audioAttributes.usage)
            if (context.packageManager.hasSystemFeature(PackageManager.FEATURE_AUDIO_LOW_LATENCY)) {
                assertEquals(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY, t.performanceMode)
            }
            onSpeaker.open(overSco = true)
            assertFalse("over SCO it is the call track", onSpeaker.fast)
            assertEquals(AudioAttributes.USAGE_VOICE_COMMUNICATION, checkNotNull(onSpeaker.track).audioAttributes.usage)
        } finally {
            onSpeaker.close()
        }
    }

    @Test
    fun withoutACaptureEachTrackHasAnAudioSessionOfItsOwn() {
        try {
            pcm.open(overSco = false)
            val first = checkNotNull(pcm.track).audioSessionId
            pcm.open(overSco = false)
            val second = checkNotNull(pcm.track).audioSessionId
            assertTrue("session $first", first > 0)
            assertNotEquals("a new track, a new session: none is shared", first, second)
            assertTrue(pcm.joined())
        } finally {
            pcm.close()
        }
    }

    @Test
    fun aTrackBuiltDuringACaptureJoinsItsSession() {
        val audio = InstrumentationRegistry.getInstrumentation().targetContext.getSystemService(AudioManager::class.java)
        try {
            pcm.open(overSco = false)
            captureSession = audio.generateAudioSessionId() // stands for the live record's
            assertFalse("the open track is outside the capture's session", pcm.joined())
            pcm.open(overSco = false)
            assertEquals(captureSession, checkNotNull(pcm.track).audioSessionId)
            assertTrue(pcm.joined())
        } finally {
            pcm.close()
        }
    }

    @Test
    fun aCallTrackBuiltAheadOfACaptureIsNotTheOneThatStartsDuringIt() {
        val audio = InstrumentationRegistry.getInstrumentation().targetContext.getSystemService(AudioManager::class.java)
        try {
            pcm.prepare() // a key-up's or a cold burst's track, before the press
            val ahead = checkNotNull(pcm.ready)
            captureSession = audio.generateAudioSessionId() // the press's record began meanwhile
            assertNotNull(pcm.open(overSco = false))
            assertNotEquals(ahead, pcm.track)
            assertEquals(captureSession, checkNotNull(pcm.track).audioSessionId)
            assertEquals("released", AudioTrack.STATE_UNINITIALIZED, ahead.state)
        } finally {
            pcm.close()
        }
    }

    @Test
    fun theTrackBuiltAheadIsTheOneThatStartsAndCloseReleasesOneNeverStarted() {
        try {
            pcm.prepare()
            val built = checkNotNull(pcm.ready)
            assertEquals(AudioTrack.PLAYSTATE_STOPPED, built.playState)
            assertNotNull(pcm.open(overSco = false))
            assertSame(built, pcm.track)
            assertEquals(AudioTrack.PLAYSTATE_PLAYING, built.playState)
            assertNull(pcm.ready)
            pcm.prepare()
            val unused = checkNotNull(pcm.ready)
            pcm.close()
            assertNull(pcm.ready)
            assertEquals(AudioTrack.STATE_UNINITIALIZED, unused.state)
        } finally {
            pcm.close()
        }
    }

    @Test
    fun aBlockingWriteIsPacedByTheDevice() {
        try {
            val out = checkNotNull(pcm.open(overSco = false))
            assertTrue(out.resize(OUT_START_FRAMES) > 0)
            val silence = ShortArray(PULL_SAMPLES)
            val started = System.nanoTime()
            repeat(WRITES) { assertEquals(PULL_SAMPLES, out.write(silence)) }
            val tookMs = (System.nanoTime() - started) / 1_000_000
            // All but the effective buffer had to wait for the device to play it.
            assertTrue("$WRITES writes of 10 ms took $tookMs ms", tookMs >= WRITES * 10 / 2)
            assertTrue("${out.pendingMs()} ms queued", out.pendingMs() <= TRACK_CAPACITY_FRAMES / PULL_SAMPLES * 10L)
        } finally {
            pcm.close()
        }
    }

    private companion object {
        const val WRITES = 100
    }
}
