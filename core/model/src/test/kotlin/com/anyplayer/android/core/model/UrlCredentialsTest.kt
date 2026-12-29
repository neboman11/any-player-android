package com.anyplayer.android.core.model

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class UrlCredentialsTest {
    @Test fun credentialsAreRemovedAndNothingElse() {
        val cases = mapOf(
            "http://plex:32400/library/parts/7/a.mp3?X-Plex-Token=SECRET" to "http://plex:32400/library/parts/7/a.mp3",
            "http://plex/a?x=1&x-plex-token=SECRET&y=%20z" to "http://plex/a?x=1&y=%20z",
            "https://jf/Items/1/Images/Primary?tag=t&api_key=SECRET" to "https://jf/Items/1/Images/Primary?tag=t",
            "https://jf/a?ApiKey=SECRET&X-Emby-Token=SECRET&X-MediaBrowser-Token=SECRET&access_token=SECRET" to "https://jf/a",
            "https://user:SECRET@host:8443/a?b=c" to "https://host:8443/a?b=c",
            "HTTPS://user:SEC@RET@host/a" to "HTTPS://host/a",
            "https://host/a#access_token=SECRET" to "https://host/a",
            "http://plex/a?X%2DPlex%2DToken=SECRET" to "http://plex/a",
            "http://plex/photo/:/transcode?width=9&url=%2Flibrary%2Fmetadata%2F1%2Fthumb%3FX-Plex-Token%3DSECRET" to "http://plex/photo/:/transcode?width=9",
            "http://plex/a?url=%252Fb%253FX-Plex-Token%253DSECRET" to "http://plex/a",
            // No credentials: the text stays as it is, byte for byte.
            "https://jf/Audio/1/universal?UserId=u&Container=opus,mp3,aac&AudioCodec=aac" to "https://jf/Audio/1/universal?UserId=u&Container=opus,mp3,aac&AudioCodec=aac",
            "https://host/me@home/a?mail=a@b" to "https://host/me@home/a?mail=a@b",
            "https://i.scdn.co/image/ab67" to "https://i.scdn.co/image/ab67",
            "https://h/a?q=api_keys&token_type=1" to "https://h/a?q=api_keys&token_type=1",
            "content://media/audio?x=a@b#c" to "content://media/audio?x=a@b#c",
            "" to "",
        )
        for ((url, clean) in cases) {
            assertEquals(clean, withoutCredentials(url))
            assertEquals("again", clean, withoutCredentials(clean))
            assertFalse("SECRET" in withoutCredentials(url))
        }
    }

    @Test fun serverAddressesAreTheServerAlone() {
        for (typed in listOf("https://plex.example:32400/base", "https://me:pw@plex.example:32400/base?X-Plex-Token=t#x", "https://plex.example:32400/base?any=thing"))
            assertEquals("https://plex.example:32400/base", serverAddress(typed))
        assertEquals("plex.local:32400", serverAddress("me:p/w@plex.local:32400".replace("/", "") + "?X-Plex-Token=t"))
        assertEquals("", serverAddress("?X-Plex-Token=t"))
    }

    @Test fun jsonIsCleanedInEveryAddressField() {
        val dirty = "http://u:p@h/a?X-Plex-Token=SECRET"
        val json = buildJsonObject {
            put("url", dirty); put("title", "What? me@home")
            putJsonArray("tracks") { addJsonObject { put("image_url", dirty); put("imageUrl", dirty) }; add(JsonNull) }
        }
        val clean = json.withoutCredentials()
        assertFalse("SECRET" in clean.toString() || "u:p" in clean.toString())
        assertEquals(JsonPrimitive("What? me@home"), clean.jsonObject["title"])
    }

    @Test fun plexSongsNeedALookupUnlessTheirAddressWorksHere() {
        fun song(source: SourceType, url: String?) = Track("1", "T", "A", source = source, url = url)
        for (url in listOf(null, "", " ")) for (source in listOf(SourceType.PLEX, SourceType.JELLYFIN)) assertTrue(song(source, url).needsLookup())
        assertTrue(song(SourceType.PLEX, "http://plex/a.mp3").needsLookup())
        assertFalse(song(SourceType.PLEX, "http://plex/a.mp3?X-Plex-Token=t").needsLookup())
        assertFalse("a file on this device", song(SourceType.PLEX, "file:///a.mp3").needsLookup())
        assertFalse("signed in with a header", song(SourceType.JELLYFIN, "http://jf/a.mp3").needsLookup())
        assertFalse(song(SourceType.CUSTOM, null).needsLookup())
    }
}
