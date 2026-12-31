package com.prism.music.data.podcast.enhancements

import android.content.Context
import android.content.SharedPreferences
import com.prism.music.data.model.Song

/** Independent TV-only switches; never sent to the music engine or upstream sync. */
internal object PodcastEnhancementPrefs {
    const val FILE = "prism-tv-modules"
    const val MODULE = "podcasts"
    const val VOICE = "podcast_voice_boost"
    const val ADS = "podcast_skip_ads"
    const val EDGES = "podcast_skip_edges"

    fun prefs(context: Context): SharedPreferences = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    fun enabled(context: Context, key: String): Boolean {
        val p = prefs(context)
        return p.getBoolean(MODULE, false) && p.getBoolean(key, false)
    }
    fun voiceGain(context: Context, song: Song?): Float =
        voiceGain(song?.isEpisode == true, enabled(context, VOICE))
    internal fun voiceGain(episode: Boolean, enabled: Boolean) = if (episode && enabled) 7f else 0f
}
