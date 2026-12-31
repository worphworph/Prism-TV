package com.prism.music.data.podcast.sync.drive

import android.app.Application
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.prism.music.data.spotify.TokenBox
import com.prism.music.ui.tv.podcasts.driveBrowserIntent
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PodcastDriveStorageTest {
    @Test fun sealedRefreshIsPassedThroughBoxAndStoredOutsideBackup() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        var clear: String? = null
        // This fixture checks plumbing, not real Android Keystore; production uses KeystoreBox.
        val box = object : TokenBox {
            override fun seal(plain: String): String { clear = plain; return "fixture-ciphertext" }
            override fun open(sealed: String): String? = if (sealed == "fixture-ciphertext") clear else null
        }
        val store = DriveAuthStore(app, box)
        val wrapped = "v1." + "a".repeat(16) + "." + "b".repeat(28)
        val state = DriveLocalState("a".repeat(32), authVersion = WEB_AUTH_VERSION, refresh = wrapped)
        store.write(state)
        val file = File(app.noBackupFilesDir, "prism-tv-podcast-drive.enc")
        assertEquals("fixture-ciphertext", file.readText())
        assertFalse(file.readText().contains(wrapped))
        assertEquals(state, store.read())
        store.clear()
        assertFalse(file.exists())
        assertNull(store.read())
    }
    @Test fun legacyJsonClientAndGrantAreDiscardedWithoutChangingWriter() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val writer = "b".repeat(32)
        var clear = """{"client":{"id":"1-example.apps.googleusercontent.com","secret":"old-secret"},"writer":"$writer","refresh":"old-token","pendingFileId":"old-file","seenRemote":["https://example.org/feed"],"lastSyncAt":123}"""
        val box = object : TokenBox {
            override fun seal(plain: String): String { clear = plain; return "fixture-ciphertext" }
            override fun open(sealed: String): String? = if (sealed == "fixture-ciphertext") clear else null
        }
        val file = File(app.noBackupFilesDir, "prism-tv-podcast-drive.enc")
        file.writeText("fixture-ciphertext")
        val store = DriveAuthStore(app, box)
        val changed = store.read()
        assertEquals(writer, changed?.writer)
        assertEquals(WEB_AUTH_VERSION, changed?.authVersion)
        assertNull(changed?.refresh)
        assertNull(changed?.pendingFileId)
        assertTrue(changed?.seenRemote?.isEmpty() == true)
        assertFalse(clear.contains("old-secret"))
        assertFalse(clear.contains("old-token"))
        assertEquals(changed, store.read())
        store.clear()
    }

    @Test fun browserEntryUsesExternalBrowsableIntentAndNoCredentials() {
        val session = "x".repeat(43)
        val url = "$DRIVE_AUTH_ORIGIN/oauth/authorize?session=$session"
        val intent = driveBrowserIntent(url)
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertTrue(intent.hasCategory(Intent.CATEGORY_BROWSABLE))
        assertEquals(url, intent.dataString)
        assertNull(intent.extras)
        assertNull(intent.component)
        assertThrows(IllegalArgumentException::class.java) {
            driveBrowserIntent("https://evil.example/oauth/authorize?session=$session")
        }
    }

}
