package com.prism.music

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import com.prism.music.data.prefs.AppSettings
import com.prism.music.ui.tv.TvNavFrame
import com.prism.music.ui.tv.TvSection
import com.prism.music.ui.tv.TvTheme
import com.prism.music.ui.tv.tvSectionWhenAvailable
import com.prism.music.ui.tv.tvSections
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-xhdpi", application = Application::class)
class TvPodcastModuleGateTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun originalSectionsAreUnchangedWhenDisabled() {
        assertEquals(listOf(TvSection.HOME, TvSection.SEARCH, TvSection.LIBRARY, TvSection.SETTINGS), tvSections(false))
        assertTrue(TvSection.PODCASTS in tvSections(true))
        assertFalse(TvSection.PODCASTS in tvSections(false))
        assertEquals(TvSection.HOME, tvSectionWhenAvailable(TvSection.PODCASTS, false))
        assertEquals(TvSection.PODCASTS, tvSectionWhenAvailable(TvSection.PODCASTS, true))
    }

    @Test fun railReactsToFeatureSwitchWithoutRestart() {
        var enabled by mutableStateOf(false)
        compose.setContent {
            TvTheme(AppSettings()) {
                TvNavFrame(TvSection.HOME, {}, focusNav = true, podcastsEnabled = enabled) { Box(Modifier.fillMaxSize()) }
            }
        }
        compose.onNodeWithTag("tv_nav/PODCASTS").assertDoesNotExist()
        compose.runOnIdle { enabled = true }
        compose.onNodeWithTag("tv_nav/PODCASTS").assertExists()
        compose.runOnIdle { enabled = false }
        compose.onNodeWithTag("tv_nav/PODCASTS").assertDoesNotExist()
    }
}
