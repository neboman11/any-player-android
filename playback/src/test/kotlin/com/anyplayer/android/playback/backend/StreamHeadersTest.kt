package com.anyplayer.android.playback.backend

import com.anyplayer.android.core.model.SourceType
import com.anyplayer.android.data.auth.ConnectionStore
import com.anyplayer.android.data.auth.StoredConnection
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Test

class StreamHeadersTest {
    private val store = object : ConnectionStore {
        override val connections = MutableStateFlow(mapOf(
            SourceType.JELLYFIN to StoredConnection(SourceType.JELLYFIN, "https://jf.example:8443/base", token = "FAKE-JELLYFIN-TOKEN")))
        override suspend fun awaitLoaded() = connections.value
        override suspend fun update(source: SourceType, transform: (StoredConnection?) -> StoredConnection?) = error("Not used")
    }
    private val headers = StreamHeaders(store, { "device" }, { "1.0" }, { "Pixel" })
    private fun token(url: String) = headers.forUrl(url)["X-Emby-Token"]

    /** Queues saved by older versions hold the user name and password that were typed into the server address. */
    @Test fun addressesWithAndWithoutAUserNameBelongToTheSameServer() {
        for (url in listOf("https://jf.example:8443/base/Audio/1/universal", "https://me:pw@jf.example:8443/base/Audio/1/universal", "HTTPS://JF.example:8443/base/a", "https:\\\\jf.example:8443\\base\\a"))
            assertEquals(url, "FAKE-JELLYFIN-TOKEN", token(url))
    }

    @Test fun otherServersNeverGetTheToken() {
        // The last ones are other applications on the same proxy.
        for (url in listOf("https://jf.example:8443@evil.example/a", "https://evil.example/https://jf.example:8443/a", "http://jf.example:8443/a",
            "https://jf.example/a", "https://jf.example:8443.evil.example/a", "file:///a", "not an address",
            "https://jf.example:8443/a", "https://jf.example:8443/base/../a", "https://jf.example:8443/based/a", "https://jf.example:8443/base/%2e%2e/a", "https://jf.example:8443/base/..%2Fa"))
            assertEquals(url, null, token(url))
    }
}
