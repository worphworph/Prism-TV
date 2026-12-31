package com.prism.music.ui.tv.oled

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import com.prism.music.ui.tv.TvAura
import com.prism.music.ui.tv.TvRoute
import com.prism.music.ui.tv.TvSection

const val TV_OLED_MODULE = "oled"
const val TAG_TV_OLED_BACKDROP = "tv_oled_backdrop"

internal fun useTvOledBackdrop(enabled: Boolean, section: TvSection, page: TvRoute?): Boolean =
    enabled && page == null &&
        (section == TvSection.HOME || section == TvSection.SEARCH ||
            section == TvSection.LIBRARY || section == TvSection.SETTINGS || section == TvSection.PODCASTS)

/**
 * Replace the browsing pages' background, including the podcast module's own detail screens. Do not create a hidden
 * Aura when black is selected, since it may load/blur artwork. All routes on the TV page stack (including Now Playing, lyrics, video and Sing) keep the original.
 */
@Composable
internal fun TvOledBackdrop(
    enabled: Boolean,
    section: TvSection,
    page: TvRoute?,
    original: @Composable () -> Unit = { TvAura() },
) {
    if (useTvOledBackdrop(enabled, section, page)) {
        Box(Modifier.fillMaxSize().background(Color.Black).testTag(TAG_TV_OLED_BACKDROP))
    } else {
        original()
    }
}
