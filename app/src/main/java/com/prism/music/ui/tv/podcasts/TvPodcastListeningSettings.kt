package com.prism.music.ui.tv.podcasts

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import com.prism.music.AppContainer
import com.prism.music.data.podcast.enhancements.PodcastEnhancementPrefs
import com.prism.music.data.podcast.enhancements.PodcastSkipPhase
import com.prism.music.data.podcast.enhancements.PodcastSkipSnapshot
import com.prism.music.ui.theme.PrismIcons
import com.prism.music.ui.tv.TvAction
import com.prism.music.ui.tv.TvSetting
import com.prism.music.ui.tv.TvSettingAction
import com.prism.music.ui.tv.TvSettingRow
import com.prism.music.ui.tv.modules.rememberTvModuleEnabled
import com.prism.music.ui.tv.modules.setTvModuleEnabled
import java.util.Locale

private fun pl(en: String, polish: String): String =
    if ((com.prism.music.Strings.resources?.configuration?.locales?.get(0) ?: Locale.getDefault()).language == "pl") polish else en

/** Both the main Podcast settings and the player's small menu are the same four live switches. */
@Composable
internal fun rememberTvPodcastListeningRows(c: AppContainer): List<TvSettingRow> {
    val context = LocalContext.current
    val settings by c.settings.flow.collectAsState()
    val voice = rememberTvModuleEnabled(PodcastEnhancementPrefs.VOICE)
    val ads = rememberTvModuleEnabled(PodcastEnhancementPrefs.ADS)
    val edges = rememberTvModuleEnabled(PodcastEnhancementPrefs.EDGES)
    fun row(title: String, enabled: Boolean, info: String, set: (Boolean) -> Unit) =
        TvSettingRow(TvSetting(title, on = enabled, info = info), TvSettingAction.Flip(set, enabled))
    return listOf(
        row(pl("Skip silence", "Pomijaj ciszę"), settings.sound.skipSilenceEpisodes,
            pl("Uses Prism's original podcast silence skipper; does not change music.", "Oryginalne pomijanie ciszy w podcastach, bez zmiany muzyki."), { c.settings.setSkipSilenceEpisodes(it) }),
        row(pl("Boost voices", "Wzmocnij głos"), voice,
            pl("Adds up to +7 dB with Prism's PCM peak limiter. Not used for music, lossless/direct output or synced playback.",
                "Do +7 dB z limiterem PCM Prisma. Nie działa na muzykę, tryb bezstratny/bezpośredni ani odtwarzanie synchronizowane.")) {
            setTvModuleEnabled(context, PodcastEnhancementPrefs.VOICE, it)
        },
        row(pl("Skip ads", "Pomijaj reklamy"), ads,
            pl("Uses timed RSS chapters or explicit transcript evidence, and proven repeat matches in already downloaded episodes. Some podcasts have no data.",
                "Korzysta z rozdziałów RSS, znaczników w transkrypcji i potwierdzonych powtórzeń pobranych odcinków. Nie każdy podcast udostępnia dane.")) {
            setTvModuleEnabled(context, PodcastEnhancementPrefs.ADS, it)
        },
        row(pl("Skip intro / outro", "Pomijaj intro i outro"), edges,
            pl("Uses explicit chapter markers and repeated clips learned from multiple downloaded episodes. Analysis runs only paused, never downloads audio.",
                "Korzysta ze znaczników rozdziałów i wspólnych fragmentów pobranych odcinków. Analiza tylko podczas pauzy, bez pobierania audio.")) {
            setTvModuleEnabled(context, PodcastEnhancementPrefs.EDGES, it)
        },
    )
}

internal fun tvPodcastListeningActions(rows: List<TvSettingRow>): List<TvAction> = rows.mapNotNull { row ->
    val toggle = row.action as? TvSettingAction.Flip ?: return@mapNotNull null
    TvAction(row.setting.title + if (toggle.now) pl(" · On", " · Włączone") else pl(" · Off", " · Wyłączone"),
        PrismIcons.Check.takeIf { toggle.now }) { toggle.set(!toggle.now) }
}

internal fun tvPodcastSkipHint(status: PodcastSkipSnapshot): String? = when (status.phase) {
    PodcastSkipPhase.OFF -> null
    PodcastSkipPhase.CHECKING -> pl("Checking podcast markers…", "Sprawdzanie znaczników podcastu…")
    PodcastSkipPhase.NO_DATA -> pl("No verified skip markers found; plays normally.", "Brak potwierdzonych znaczników do pominięcia; zwykłe odtwarzanie.")
    PodcastSkipPhase.AVAILABLE -> pl("Detected markers: ads ${status.ads}, intro/outro ${status.edges}", "Wykryte znaczniki: reklamy ${status.ads}, intro/outro ${status.edges}") + if (status.edgesOnly) pl(" · edge clips only", " · tylko początek i koniec") else ""
    PodcastSkipPhase.NEED_DOWNLOAD -> pl("Local matching needs completed episode downloads; no audio downloaded automatically.", "Dopasowanie lokalne wymaga pobranych odcinków; audio nie jest pobierane automatycznie.")
    PodcastSkipPhase.VIDEO_UNSUPPORTED -> pl("Skipping paused for video: its edit may differ.", "Pomijanie wstrzymane dla wideo: wersja może być inna.")
    PodcastSkipPhase.PAUSE_TO_ANALYZE -> pl("Pause playback to check already downloaded episodes.", "Wstrzymaj odtwarzanie, aby sprawdzić pobrane odcinki.")
    PodcastSkipPhase.PAUSED_REMOTE -> pl("Skipping paused for synced / cast playback.", "Pomijanie wstrzymane przy odtwarzaniu synchronizowanym / cast.")
}
internal fun tvPodcastUndoLabel() = pl("Undo skip", "Cofnij pominięcie")
