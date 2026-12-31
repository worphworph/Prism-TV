package com.prism.music

import android.app.Application
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.activity.ComponentActivity
import com.prism.music.ui.tv.TvRoute
import com.prism.music.ui.tv.TvSection
import com.prism.music.ui.tv.modules.isTvModuleEnabled
import com.prism.music.ui.tv.modules.rememberTvModuleEnabled
import com.prism.music.ui.tv.modules.setTvModuleEnabled
import com.prism.music.ui.tv.oled.TAG_TV_OLED_BACKDROP
import com.prism.music.ui.tv.oled.TV_OLED_MODULE
import com.prism.music.ui.tv.oled.TvOledBackdrop
import com.prism.music.ui.tv.oled.useTvOledBackdrop
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-xhdpi", application = Application::class)
class TvOledBackdropTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val context get() = RuntimeEnvironment.getApplication()
    private val supported = setOf(TvSection.HOME, TvSection.SEARCH, TvSection.LIBRARY, TvSection.SETTINGS, TvSection.PODCASTS)

    @After fun reset() { setTvModuleEnabled(context, TV_OLED_MODULE, false) }

    @Test fun scopeIsBrowsingPlacesIncludingPodcasts() {
        for (section in TvSection.entries) {
            assertFalse(useTvOledBackdrop(false, section, null))
            assertEquals(section in supported, useTvOledBackdrop(true, section, null))
            for (page in listOf(TvRoute.Player, TvRoute.Lyrics, TvRoute.Video, TvRoute.Sing, TvRoute.Welcome, TvRoute.HomeEditor)) {
                assertFalse(useTvOledBackdrop(true, section, page))
            }
        }
    }

    @Test fun settingDefaultsOffAndKeyIsIndependent() {
        assertFalse(isTvModuleEnabled(context, "untouched-test-module"))
        setTvModuleEnabled(context, TV_OLED_MODULE, true)
        assertTrue(isTvModuleEnabled(context, TV_OLED_MODULE))
        assertFalse(isTvModuleEnabled(context, "untouched-test-module"))
        setTvModuleEnabled(context, TV_OLED_MODULE, false)
        assertFalse(isTvModuleEnabled(context, TV_OLED_MODULE))
    }

    @Test fun blackIsOpaqueAndOriginalReturnsForNowPlayingAndDisable() {
        setTvModuleEnabled(context, TV_OLED_MODULE, false)
        var section by mutableStateOf(TvSection.HOME)
        var page by mutableStateOf<TvRoute?>(null)
        compose.setContent {
            TvOledBackdrop(rememberTvModuleEnabled(TV_OLED_MODULE), section, page) {
                Box(Modifier.fillMaxSize().background(Color.Magenta).testTag("original"))
            }
        }
        compose.onNodeWithTag("original").assertExists()
        compose.runOnIdle { setTvModuleEnabled(context, TV_OLED_MODULE, true) }
        for (spot in supported) {
            compose.runOnIdle { section = spot }
            val pixels = compose.onNodeWithTag(TAG_TV_OLED_BACKDROP).captureToImage().toPixelMap()
            assertEquals(Color.Black, pixels[pixels.width / 2, pixels.height / 2])
            compose.onNodeWithTag("original").assertDoesNotExist()
        }
        compose.runOnIdle { page = TvRoute.Player }
        compose.onNodeWithTag("original").assertExists()
        compose.onNodeWithTag(TAG_TV_OLED_BACKDROP).assertDoesNotExist()
        compose.runOnIdle { page = null }
        compose.onNodeWithTag(TAG_TV_OLED_BACKDROP).assertExists()
        compose.runOnIdle { setTvModuleEnabled(context, TV_OLED_MODULE, false) }
        compose.onNodeWithTag("original").assertExists()
        compose.onNodeWithTag(TAG_TV_OLED_BACKDROP).assertDoesNotExist()
    }
}
