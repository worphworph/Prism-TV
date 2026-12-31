package com.prism.music.data.podcast.sync.drive

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.prism.music.data.spotify.TokenBox
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PodcastDriveStorageTest {
    @Test fun credentialsAndRefreshArePassedThroughBoxAndStoredOutsideBackup() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        var clear: String? = null
        // This fixture checks plumbing, not real Android Keystore; production uses KeystoreBox.
        val box = object : TokenBox {
            override fun seal(plain: String): String { clear = plain; return "fixture-ciphertext" }
            override fun open(sealed: String): String? = if (sealed == "fixture-ciphertext") clear else null
        }
        val store = DriveAuthStore(app, box)
        val state = DriveLocalState(DriveClient("1-example.apps.googleusercontent.com", "fake-secret"),
            "a".repeat(32), refresh = "fake-refresh")
        store.write(state)
        val file = File(app.noBackupFilesDir, "prism-tv-podcast-drive.enc")
        assertEquals("fixture-ciphertext", file.readText())
        assertFalse(file.readText().contains("fake-secret"))
        assertFalse(file.readText().contains("fake-refresh"))
        assertEquals(state, store.read())
        store.clear()
        assertFalse(file.exists())
        assertNull(store.read())
    }
}
