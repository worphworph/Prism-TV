package com.prism.music

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.platform.testTag
import com.prism.music.data.prefs.AppSettings
import com.prism.music.ui.tv.LocalTvFocusMemory
import com.prism.music.ui.tv.LocalTvScreen
import com.prism.music.ui.tv.TvFocusMemory
import com.prism.music.ui.tv.TvTheme
import com.prism.music.ui.tv.TvButton
import com.prism.music.ui.tv.tvItem
import com.prism.music.ui.tv.podcasts.PodcastPlayerLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-xhdpi")
@OptIn(ExperimentalTestApi::class)
class TvPodcastPlayerLayoutTest {
    @get:Rule val compose = createComposeRule()
    @Test fun menuIsTopRightAndFeedbackDoesNotMoveMainControls() {
        val feedback = mutableStateOf(false)
        var opened = 0
        compose.setContent {
            TvTheme(AppSettings()) {
                val memory = remember { TvFocusMemory() }
                CompositionLocalProvider(LocalTvFocusMemory provides memory, LocalTvScreen provides "podcast-player") {
                    PodcastPlayerLayout({ opened++ }, if (feedback.value) "Detected podcast markers" else null,
                        if (feedback.value) ({}) else null) {
                        Box(Modifier.fillMaxSize().testTag("main_controls"), contentAlignment = Alignment.Center) {
                            TvButton("Play", {}, Modifier.tvItem("podcast_play", entry = true))
                        }
                    }
                }
            }
        }
        fun bounds(tag: String) = compose.onNode(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val screen = bounds("tv_podcast_player/layout")
        val menu = bounds("tv_podcast_player/listening")
        val center = bounds("podcast_play")
        assertTrue(menu.center.x > screen.center.x && menu.center.y < screen.center.y)
        assertTrue(menu.top < center.top && menu.left > center.right)
        compose.onNode(hasTestTag("tv_podcast_player/listening")).requestFocus()
        compose.waitForIdle()
        val stableControls = bounds("podcast_play")
        val stableMenu = bounds("tv_podcast_player/listening")
        compose.onNode(hasTestTag("tv_podcast_player/listening")).performKeyInput { pressKey(Key.DirectionCenter) }
        compose.runOnIdle { assertEquals(1, opened); feedback.value = true }
        compose.waitForIdle()
        assertEquals(stableControls, bounds("podcast_play"))
        assertEquals(stableMenu, bounds("tv_podcast_player/listening"))
    }
}
