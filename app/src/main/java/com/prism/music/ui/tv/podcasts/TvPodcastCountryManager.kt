package com.prism.music.ui.tv.podcasts

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.prism.music.R
import com.prism.music.data.podcast.TvPodcastCountrySelection
import com.prism.music.data.podcast.searchableTvPodcastCountries
import com.prism.music.data.podcast.tvPodcastCountryName
import com.prism.music.tr
import com.prism.music.ui.tv.LocalTvFocusMemory
import com.prism.music.ui.tv.LocalTvScreen
import com.prism.music.ui.tv.TvButton
import com.prism.music.ui.tv.rememberedFocus
import com.prism.music.ui.tv.tvItem
import java.util.Locale

private const val TAG = "tv_podcasts/countries"

internal fun podcastRegionSummary(regions: List<String>): String =
    if (regions.isEmpty()) "" else " · " + regions.take(3).joinToString(" · ") +
        (if (regions.size > 3) " +${regions.size - 3}" else "")

/** Checkboxes only change which saved countries are queried; editing is a separate action. */
@Composable
internal fun TvPodcastCountrySelector(selection: TvPodcastCountrySelection, onToggle: (String) -> Unit, onManage: () -> Unit) {
    val locale = Locale.getDefault()
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Hint(pod("Podcast catalogue countries", "Kraje katalogu podcastów"))
        TvButton(pod("Edit country list", "Edytuj listę krajów"), onManage, Modifier.tvItem("$TAG/manage"))
        if (selection.countries.isNotEmpty()) {
            LazyRow(Modifier.rememberedFocus(), contentPadding = PaddingValues(4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(selection.countries, key = { it }) { code ->
                    val checked = code in selection.checked
                    TvButton((if (checked) "☑  " else "☐  ") + tvPodcastCountryName(code, locale), { onToggle(code) },
                        Modifier.tvItem("tv_podcasts/country/$code").semantics {
                            role = Role.Checkbox
                            toggleableState = if (checked) ToggleableState.On else ToggleableState.Off
                        }, primary = checked)
                }
            }
        }
        if (selection.active.isEmpty()) Hint(pod(
            "Check a country to discover or search public podcasts. YouTube Music still works.",
            "Zaznacz kraj, aby odkrywać lub wyszukiwać podcasty publiczne. YouTube Music nadal działa."))
        else Hint(pod(
            "Only checked countries are searched. Countries are not exact language filters.",
            "Wyszukiwane są tylko zaznaczone kraje. Kraj nie jest ścisłym filtrem języka."))
    }
}

/** An independent TV page for adding, deleting and arranging the list, not for checking it. */
@Composable
internal fun TvPodcastCountryManager(
    selection: TvPodcastCountrySelection, onChange: (TvPodcastCountrySelection) -> Unit, onClose: () -> Unit, screenKey: String,
) {
    val memory = LocalTvFocusMemory.current
    val locale = Locale.getDefault()
    var adding by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    fun closePicker() { adding = false; query = ""; memory.opening(screenKey) }
    BackHandler(adding) { closePicker() }

    CompositionLocalProvider(LocalTvScreen provides if (adding) "$screenKey/add" else screenKey) {
        if (adding) {
            val matches = remember(selection.countries, query, locale) {
                searchableTvPodcastCountries(selection.countries, query, locale)
            }
            LazyColumn(Modifier.fillMaxSize().testTag("$TAG/add/page"), contentPadding = PaddingValues(30.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                item("back") { TvButton(tr(R.string.cancel), ::closePicker, Modifier.tvItem("$TAG/add/back", entry = true)) }
                item("heading") { Heading(pod("Add a country", "Dodaj kraj")) }
                item("search") { PodcastInput(query, pod("Search country name or code", "Szukaj nazwy lub kodu kraju"), "countries/add/search", { query = it }) }
                if (matches.isEmpty()) item("empty") { Hint(tr(R.string.no_results)) }
                items(matches, key = { it }) { code ->
                    TvButton("${tvPodcastCountryName(code, locale)} ($code)", {
                        onChange(selection.add(code))
                        closePicker()
                    }, Modifier.fillMaxWidth().tvItem("$TAG/add/$code"))
                }
            }
        } else {
            LazyColumn(Modifier.fillMaxSize().testTag("$TAG/page"), contentPadding = PaddingValues(30.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                item("back") { TvButton(pod("Done", "Gotowe"), onClose, Modifier.tvItem("$TAG/back", entry = true)) }
                item("heading") { Heading(pod("Your country list", "Twoja lista krajów")) }
                item("actions") {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        TvButton(pod("Add country", "Dodaj kraj"), {
                            adding = true; query = ""; memory.opening("$screenKey/add")
                        }, Modifier.tvItem("$TAG/add"), primary = true)
                        if (selection.countries.size > 1)
                            TvButton(pod("Sort A–Z", "Sortuj A–Z"), { onChange(selection.sort(locale)) }, Modifier.tvItem("$TAG/sort"))
                    }
                }
                item("hint") {
                    Hint(pod("Add, remove or arrange countries here. Check or uncheck them in Discover and Search.",
                        "Tutaj dodawaj, usuwaj i ustawiaj kolejność krajów. Zaznaczaj je osobno w Odkrywaj i Szukaj."))
                }
                items(selection.countries, key = { it }) { code ->
                    val index = selection.countries.indexOf(code)
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(tvPodcastCountryName(code, locale), Modifier.weight(1f),
                            style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                        if (index > 0) TvButton(pod("Up", "W górę"), { onChange(selection.move(code, -1)) }, Modifier.tvItem("$TAG/up/$code"))
                        if (index < selection.countries.lastIndex)
                            TvButton(pod("Down", "W dół"), { onChange(selection.move(code, 1)) }, Modifier.tvItem("$TAG/down/$code"))
                        TvButton(pod("Remove", "Usuń"), { onChange(selection.remove(code)) }, Modifier.tvItem("$TAG/remove/$code"))
                    }
                }
            }
        }
    }
}


/** Same country store and editor from Settings; selection and editing are still independent. */
@Composable
internal fun TvPodcastCountrySettings(onClose: () -> Unit) {
    val (selection, update) = rememberPodcastCountrySelection()
    var editing by rememberSaveable { mutableStateOf(false) }
    val memory = LocalTvFocusMemory.current
    val key = LocalTvScreen.current
    fun closeEditor() { editing = false; memory.opening(key) }
    BackHandler { if (editing) closeEditor() else onClose() }
    val oled = com.prism.music.ui.tv.modules.rememberTvModuleEnabled(com.prism.music.ui.tv.oled.TV_OLED_MODULE)
    Column(Modifier.fillMaxSize().background(if (oled) androidx.compose.ui.graphics.Color.Black else MaterialTheme.colorScheme.surface),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (editing) {
            TvPodcastCountryManager(selection, update, ::closeEditor, "$key/manage")
        } else {
            LazyColumn(contentPadding = PaddingValues(30.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                item("back") { TvButton(pod("Done", "Gotowe"), onClose, Modifier.tvItem("podcast_settings/countries/back", entry = true)) }
                item("selector") { TvPodcastCountrySelector(selection, { update(selection.toggle(it)) }) {
                    editing = true; memory.opening("$key/manage")
                } }
            }
        }
    }
}
