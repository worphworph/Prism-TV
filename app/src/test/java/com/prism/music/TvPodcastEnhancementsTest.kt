package com.prism.music

import com.prism.music.data.podcast.RssFeed
import com.prism.music.data.podcast.enhancements.LearnedClip
import com.prism.music.data.podcast.enhancements.PodcastChapter
import com.prism.music.data.podcast.enhancements.PodcastCue
import com.prism.music.data.podcast.enhancements.PodcastEnhancementPrefs
import com.prism.music.data.podcast.enhancements.PodcastSkipKind
import com.prism.music.data.podcast.enhancements.PodcastSkipLedger
import com.prism.music.data.podcast.enhancements.PodcastSkipMetadata
import com.prism.music.data.podcast.enhancements.PodcastSkipRange
import com.prism.music.data.podcast.enhancements.learnedPodcastRanges
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class TvPodcastEnhancementsTest {
    @Test fun voiceBoostNeverAppliesToMusicOrDisabledModule() {
        assertEquals(7f, PodcastEnhancementPrefs.voiceGain(true, true), .0001f)
        assertEquals(0f, PodcastEnhancementPrefs.voiceGain(false, true), .0001f)
        assertEquals(0f, PodcastEnhancementPrefs.voiceGain(true, false), .0001f)
    }

    @Test fun feedOnlyRetainsGuardedChapterAndTimedTranscriptLinks() {
        val xml = """<rss xmlns:podcast="https://podcastindex.org/namespace/1.0">
          <channel><title>Radio</title><item><title>Programme</title>
          <guid>one</guid><enclosure url="https://audio.example.org/ep.mp3" type="audio/mpeg"/>
          <podcast:chapters url="https://audio.example.org/chapters.json" type="application/json"/>
          <podcast:transcript url="http://192.168.1.1/bad.vtt" type="text/vtt"/>
          <podcast:transcript url="https://audio.example.org/cues.vtt" type="text/vtt"/>
          </item></channel></rss>"""
        val p = RssFeed.parse(xml.byteInputStream(), "https://audio.example.org/feed".toHttpUrl()).items.single()
        assertEquals("https://audio.example.org/chapters.json", p.chaptersUrl)
        assertEquals("https://audio.example.org/cues.vtt", p.transcriptUrl)
    }

    @Test fun chaptersAreExplicitAndBoundToDuration() {
        val rows = listOf(PodcastChapter(0,"Intro"), PodcastChapter(20_000,"Show"),
            PodcastChapter(40_000,"Reklama"), PodcastChapter(60_000,"Advertising in politics"),
            PodcastChapter(100_000,"Outro"))
        val found = PodcastSkipMetadata.chapters(rows, 120_000)
        assertEquals(listOf(PodcastSkipKind.INTRO, PodcastSkipKind.AD, PodcastSkipKind.OUTRO), found.map { it.kind })
        assertTrue(found.all { it.validFor(120_000) })
        assertTrue(found.none { it.validFor(128_000) })
        assertEquals(60_000L, found[1].end)
    }

    @Test fun transcriptRequiresClearSponsorPromoAndReturnInPolishAndEnglish() {
        val pl = listOf(PodcastCue(5_000, 10_000,"Partnerem odcinka jest przykład"),
            PodcastCue(10_000, 20_000,"Użyj kodu promocyjnego"),
            PodcastCue(22_000, 28_000,"Wracamy do rozmowy"))
        val en = listOf(PodcastCue(5_000, 10_000,"This episode is sponsored by Example"),
            PodcastCue(10_000, 20_000,"Use code TRY"),
            PodcastCue(22_000, 28_000,"Back to the show now"))
        assertEquals(1, PodcastSkipMetadata.transcript(pl, 120_000).size)
        assertEquals(1, PodcastSkipMetadata.transcript(en, 120_000).size)
        assertTrue(PodcastSkipMetadata.transcript(pl.dropLast(1), 120_000).isEmpty())
        assertTrue(PodcastSkipMetadata.transcript(pl.filterIndexed { i, _ -> i != 1 }, 120_000).isEmpty())
    }

    @Test fun manualSeekingAndUndoNeverCauseAnAutomaticSeekLoop() {
        val range = PodcastSkipRange(10_000, 30_000, PodcastSkipKind.AD, "chapter", 100_000)
        val ledger = PodcastSkipLedger()
        ledger.episode("a")
        assertEquals(range, ledger.next(12_000, 100_000, listOf(range), ads=true, edges=false))
        ledger.skipped(range)
        assertNull(ledger.next(12_000,100_000,listOf(range),true,false))
        assertEquals(10_000L, ledger.undo())
        assertNull(ledger.next(10_000,100_000,listOf(range),true,false))
        ledger.episode("b")
        ledger.manualSeek(12_000,listOf(range))
        assertNull(ledger.next(15_000,100_000,listOf(range),true,false))
        ledger.episode("c")
        assertNull(ledger.next(15_000,110_000,listOf(range),true,false))
        assertNull(ledger.next(15_000,100_000,listOf(range),false,false))
    }

    @Test fun crossShowFingerprintNeedsIndependentEvidenceAndEdgesCanBeLearned() {
        val adA = LearnedClip(180_000,205_000,PodcastSkipKind.AD,"otherA")
        val adB = LearnedClip(181_000,205_000,PodcastSkipKind.AD,"otherB")
        val intro = LearnedClip(10_000,28_000,PodcastSkipKind.INTRO,"sameShow")
        assertTrue(learnedPodcastRanges(listOf(adA),600_000).isEmpty())
        assertTrue(learnedPodcastRanges(listOf(adA,adA),600_000).isEmpty())
        val found = learnedPodcastRanges(listOf(adA,adB,intro),600_000)
        assertTrue(found.any { it.kind == PodcastSkipKind.AD && it.start >= adA.start + 500 })
        assertTrue(found.any { it.kind == PodcastSkipKind.INTRO })
        assertTrue(found.all { it.validFor(600_000) })
    }
}
