// SPDX-License-Identifier: Apache-2.0
package fi.opendefence.atak.voice.audio.playback

import android.media.AudioAttributes
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The playback AudioTrack on a real handset or emulator (the owner runs these). The JVM has no AudioTrack, so these
 * are the only tests of what PcmTrack asks of the platform. They play silence and need no permission.
 */
@RunWith(AndroidJUnit4::class)
class PcmTrackTest {
    private val pcm = PcmTrack { null }

    @Test
    @SdkSuppress(minSdkVersion = Build.VERSION_CODES.TIRAMISU) // AudioTrack.getAudioAttributes
    fun noAppMayCaptureTheVoicePlayed() {
        try {
            assertTrue(pcm.open(0, overSco = false))
            val attributes = checkNotNull(pcm.track).audioAttributes
            assertEquals(AudioAttributes.ALLOW_CAPTURE_BY_NONE, attributes.allowedCapturePolicy)
            assertEquals(AudioAttributes.USAGE_VOICE_COMMUNICATION, attributes.usage)
        } finally {
            pcm.close()
        }
    }

    @Test
    fun eachTrackHasAnAudioSessionOfItsOwn() {
        try {
            pcm.open(0, overSco = false)
            val first = checkNotNull(pcm.track).audioSessionId
            pcm.open(0, overSco = false)
            val second = checkNotNull(pcm.track).audioSessionId
            assertTrue("session $first", first > 0)
            assertNotEquals("a new track, a new session: none is shared", first, second)
        } finally {
            pcm.close()
        }
    }
}
