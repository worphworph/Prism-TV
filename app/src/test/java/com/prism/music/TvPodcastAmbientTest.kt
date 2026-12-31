package com.prism.music

import com.prism.music.ui.tv.AMBIENT_KEEP_PLAYER
import com.prism.music.ui.tv.ambientAllowed
import com.prism.music.ui.tv.ambientDue
import com.prism.music.ui.tv.ambientHoldBlocking
import com.prism.music.ui.tv.ambientVideoBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TvPodcastAmbientTest {
    @Test fun audioPodcastUsesTheExistingAmbientTimerEvenIfMediaVideoFlagOrOldHoldStaysSet() {
        val video = ambientVideoBlocking(videoMode = true, podcastAudioPage = true)
        assertFalse(video)
        assertFalse(ambientHoldBlocking(1, podcastAudioPage = true))
        val allowed = ambientAllowed(true, 3, false, false, video, false)
        assertTrue(ambientDue(true, allowed, 3, 180_000L))
        assertFalse(ambientDue(true, allowed, 3, 179_999L))
        assertFalse(ambientDue(false, allowed, 3, 180_000L))
    }

    @Test fun realVideoAndOtherScreenHoldsStayProtectedAndNeverRemainsNever() {
        assertTrue(ambientVideoBlocking(true, false))
        assertTrue(ambientHoldBlocking(1, false))
        assertFalse(ambientAllowed(true, 3, false, false, ambientVideoBlocking(true, false), false))
        for (minutes in listOf(0, AMBIENT_KEEP_PLAYER))
            assertFalse(ambientAllowed(true, minutes, false, false, ambientVideoBlocking(true, true), false))
        assertFalse(ambientAllowed(true, 3, false, false, false, true))
    }
}
