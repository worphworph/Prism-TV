package com.prism.music.data.podcast.sync

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.prism.music.data.EpisodeProgress
import com.prism.music.data.model.Song
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PodcastSyncProgressTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()

    @Test fun importedProgressSurvivesReloadAndCannotBeRewoundBySync() {
        val progress = EpisodeProgress(context)
        val show = Song("rss:show:episode", "Episode", isEpisode = true)
        assertTrue(progress.mergeFromSync(show, 50_000, 120_000, 5_000, false))
        assertEquals(50_000L, progress.positionOf(show.id))
        assertEquals(5_000L, progress.syncSnapshot()[show.id]?.updatedAt)
        assertFalse(progress.mergeFromSync(show, 40_000, 120_000, 6_000, false))
        assertFalse(progress.mergeFromSync(show, 90_000, 150_000, 7_000, false))
        assertEquals(50_000L, EpisodeProgress(context).positionOf(show.id))
        assertTrue(progress.mergeFromSync(show, 120_000, 120_000, 9_000, true))
        assertFalse(progress.mergeFromSync(show, 50_000, 120_000, 10_000, false))
        assertTrue(show.id in EpisodeProgress(context).played.value)
        assertEquals(9_000L, progress.syncSnapshot()[show.id]?.updatedAt)
    }

    @Test fun syncDoesNotEvictResumeEntriesOrChangeYoutubeProgress() {
        val progress = EpisodeProgress(context)
        val youtube = Song("yt", "YT podcast", isEpisode = true)
        assertFalse(progress.mergeFromSync(youtube, 40_000, 100_000, 5_000, false))
        for (n in 0 until 50) {
            assertTrue(progress.mergeFromSync(Song("rss:show:$n", "ep", isEpisode = true),
                40_000, 120_000, 5_000L + n, false))
        }
        assertFalse(progress.mergeFromSync(Song("rss:show:51", "Other", isEpisode = true),
            60_000, 120_000, 6_000, false))
        assertEquals(50, progress.inProgress.value.size)
        assertTrue(progress.inProgress.value.any { it.song.id == "rss:show:0" })
    }
}
