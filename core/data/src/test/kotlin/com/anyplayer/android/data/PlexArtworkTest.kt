package com.anyplayer.android.data

import com.anyplayer.android.core.model.SourceType
import com.anyplayer.android.data.auth.StoredConnection
import com.anyplayer.android.data.providers.PlexArtwork
import com.anyplayer.android.data.providers.plexAddress
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class PlexArtworkTest {
    private val connection = StoredConnection(SourceType.PLEX, "https://me:pw@plex.example/base/?x=y", token = "own")
    private fun address(url: String) = plexAddress(url.toHttpUrl(), connection)?.toString()

    @Test fun picturesFromAnotherDeviceComeFromTheConnectedServer() {
        assertEquals("https://plex.example/base/library/metadata/7/thumb/3?X-Plex-Token=own", address("https://plex.example/base/library/metadata/7/thumb/3"))
        assertEquals("an address only the other device uses", "https://plex.example/base/library/metadata/7/thumb/3?X-Plex-Token=own",
            address("http://192.168.1.5:32400/library/metadata/7/thumb/3"))
        assertEquals("https://plex.example/base/playlists/9/composite/3?X-Plex-Token=own", address("http://192.168.1.5:32400/playlists/9/composite/3"))
        assertEquals("https://plex.example/base/library/metadata/7/thumb/3?width=9&X-Plex-Token=own", address("https://plex.example/base/library/metadata/7/thumb/3?width=9"))
    }

    @Test fun otherPicturesNeverGetTheToken() {
        for (url in listOf("https://i.scdn.co/image/ab", "https://jf/Items/7/Images/Primary?tag=1", "https://evil/library/metadata/7/thumb/3/../../x",
            // Another application on the same proxy, also below the path of Plex.
            "https://plex.example/base/photo/a?width=9", "https://plex.example/photos/cover.jpg", "https://plex.example/base/../photos/cover.jpg",
            "https://plex.example/base/library/metadata/7/thumb/3/cover.jpg", "https://plex.example/base/library%2Fmetadata%2F7%2Fthumb%2F3",
            "https://plex.example.evil/base/photo/a", "http://plex.example/base/photo/a", "https://plex.example:444/base/photo/a")) assertNull(url, address(url))
        assertNull(plexAddress("https://plex.example/base/a".toHttpUrl(), connection.copy(token = null)))
    }

    @Test fun picturesBehindAProxyAreRequestedWithItsLogin() {
        MockWebServer().use { server -> MockWebServer().use { other ->
            val picture = "/library/metadata/7/thumb/3"
            val connections = FakeConnections(StoredConnection(SourceType.PLEX, server.url("/").toString().replace("://", "://listener:invented@"), token = "own"))
            val client = PlexArtwork(OkHttpClient(), connections).client
            fun requested(url: String, at: MockWebServer = server): String? {
                at.enqueue(MockResponse())
                client.newCall(Request.Builder().url(url).build()).execute().close()
                return at.takeRequest().getHeader("Authorization")
            }
            val basic = okhttp3.Credentials.basic("listener", "invented")
            assertEquals(basic, requested(server.url(picture).toString()))
            assertEquals(basic, requested(server.url("$picture?X-Plex-Token=local").toString()))
            assertNull(requested(other.url("/cover.jpg").toString(), other))
            assertNull(requested(other.url("$picture?X-Plex-Token=its-own").toString(), other))
            server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", other.url("/elsewhere")))
            assertNull("not after a redirect", requested(server.url(picture).toString(), other))
        } }
    }

    @Test fun requestsAreSignedOnlyWhenTheyHaveNoTokenOfTheirOwn() {
        MockWebServer().use { server ->
            server.start()
            val connections = FakeConnections(StoredConnection(SourceType.PLEX, server.url("/").toString(), token = "own"))
            val client = PlexArtwork(OkHttpClient(), connections).client
            fun requested(url: String): String {
                server.enqueue(MockResponse())
                client.newCall(Request.Builder().url(url).build()).execute().close()
                return server.takeRequest().path!!
            }
            assertEquals("/library/metadata/7/thumb/3?X-Plex-Token=own", requested(server.url("/library/metadata/7/thumb/3").toString()))
            assertEquals("/library/metadata/7/thumb/3?X-Plex-Token=local", requested(server.url("/library/metadata/7/thumb/3?X-Plex-Token=local").toString()))
        }
    }
}
