package dev.lelonio.square.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaBrowseTreeIdTest {

    @Test
    fun encodeAndDecodeHandlesSlashesInParentAndLocalContentUris() {
        val cases = listOf(
            "spotify:playlist:37i9dQZF1DXcBWIGoYBM5M" to "spotify:track:4cOdK2wGLETKBW3PvgPWqT",
            "ytmusic:playlist:PL123" to "ytmusic:track:dQw4w9WgXcQ",
            "subsonic:playlist:42" to "subsonic:track:9981",
            "sq/recent" to "ytmusic:track:abc123",
            "sq/q/rock/pop hits" to "spotify:track:xyz",
            "local:album:AC/DC" to "local:track:content://media/external/audio/media/42",
        )

        for ((parentId, trackUri) in cases) {
            val encoded = MediaBrowseTree.encodeBrowseTrackId(parentId, trackUri)
            val decoded = MediaBrowseTree.decodeBrowseTrackId(encoded)
            assertEquals(parentId to trackUri, decoded)
        }
    }

    @Test
    fun decodeRejectsContainersAndMalformedIds() {
        assertNull(MediaBrowseTree.decodeBrowseTrackId("spotify:playlist:123"))
        assertNull(MediaBrowseTree.decodeBrowseTrackId("sq/t/"))
        assertNull(MediaBrowseTree.decodeBrowseTrackId("sq/t/onlyparent"))
        assertNull(MediaBrowseTree.decodeBrowseTrackId("sq/t//track"))
        assertNull(MediaBrowseTree.decodeBrowseTrackId("sq/t/parent/"))
    }

    @Test
    fun identifiesPlayableContainersVsTracks() {
        assertTrue(MediaBrowseTree.isPlayableContainerId("sq/recent"))
        assertTrue(MediaBrowseTree.isPlayableContainerId("spotify:playlist:123"))
        assertTrue(MediaBrowseTree.isPlayableContainerId("ytmusic:playlist:PL123"))
        assertTrue(MediaBrowseTree.isPlayableContainerId("subsonic:playlist:42"))
        assertTrue(MediaBrowseTree.isPlayableContainerId("local:album:AC/DC"))

        assertFalse(MediaBrowseTree.isPlayableContainerId("spotify:track:123"))
        assertFalse(MediaBrowseTree.isPlayableContainerId("spotify:episode:123"))
        assertFalse(MediaBrowseTree.isPlayableContainerId("ytmusic:track:123"))
        assertFalse(MediaBrowseTree.isPlayableContainerId("ytmusic:video:123"))
        assertFalse(MediaBrowseTree.isPlayableContainerId("subsonic:track:123"))
        assertFalse(MediaBrowseTree.isPlayableContainerId("local:track:content://media/external/audio/media/42"))
        assertFalse(MediaBrowseTree.isPlayableContainerId("sq/playlists"))
    }

    @Test
    fun classifiesPlayerFamiliesByUriPrefix() {
        assertEquals("local", MediaBrowseTree.playerFamilyOf("local:track:1"))
        assertEquals("local", MediaBrowseTree.playerFamilyOf("subsonic:track:1"))
        assertEquals("youtube", MediaBrowseTree.playerFamilyOf("ytmusic:track:1"))
        assertEquals("spotify", MediaBrowseTree.playerFamilyOf("spotify:track:1"))
        assertEquals("", MediaBrowseTree.playerFamilyOf("unknown:1"))
    }
}
