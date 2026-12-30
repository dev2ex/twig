package com.twig.app

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PlaylistSnapshotTest {
    @Test fun `reads reuse saved tracks and follow restored preferences`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefs = app.getSharedPreferences("twig_playlists", 0)
        prefs.edit().clear().apply()
        try {
            val song = PlaylistTrack("local", "/song.mp3")
            assertFalse(PlaylistStore.isFav(app, song.id))
            assertFalse(prefs.contains("list"))
            val tracks = mutableListOf(song)
            val id = PlaylistStore.create(app, "Songs", tracks).id
            val original = prefs.getString("list", null)
            tracks.clear()
            val saved = PlaylistStore.get(app, id)!!
            assertEquals(listOf(song), saved.tracks)
            assertSame(saved, PlaylistStore.get(app, id))
            PlaylistStore.toggleFav(app, song)
            assertTrue(PlaylistStore.isFav(app, song.id))
            prefs.edit().putString("list", original).apply()
            assertFalse(PlaylistStore.isFav(app, song.id))
            assertEquals(saved, PlaylistStore.get(app, id))
        } finally {
            prefs.edit().clear().apply()
        }
    }
}
