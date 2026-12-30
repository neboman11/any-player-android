package com.anyplayer.android.core.model

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class UrlCredentialsTest {
    @Test fun onlyHarmlessPartsOfAnAddressAreShared() {
        val cases = mapOf(
            "http://plex:32400/library/parts/7/a.mp3?X-Plex-Token=SECRET" to "http://plex:32400/library/parts/7/a.mp3",
            "http://plex/a?width=1&x-plex-token=SECRET&height=%202" to "http://plex/a?width=1&height=%202",
            "https://jf/Items/1/Images/Primary?tag=t&api_key=SECRET" to "https://jf/Items/1/Images/Primary?tag=t",
            "https://jf/a?ApiKey=SECRET&X-Emby-Token=SECRET&X-MediaBrowser-Token=SECRET&access_token=SECRET" to "https://jf/a",
            "https://user:SECRET@host:8443/a?tag=c" to "https://host:8443/a?tag=c",
            "HTTPS://user:SEC@RET@host/a" to "https://host/a",
            "https://host/a#access_token=SECRET" to "https://host/a",
            "http://plex/a?X%2DPlex%2DToken=SECRET" to "http://plex/a",
            "http://plex/photo/:/transcode?width=9&url=%2Flibrary%2Fmetadata%2F1%2Fthumb%3FX-Plex-Token%3DSECRET" to "http://plex/photo/:/transcode?width=9",
            "http://plex/a?url=%252Fb%253FX-Plex-Token%253DSECRET" to "http://plex/a",
            // Unknown names, however they are written, and secrets behind a known name.
            "https://cdn/a?token=SECRET&tag=1" to "https://cdn/a?tag=1",
            "https://cdn/a?Policy=SECRET&Signature=SECRET&Key-Pair-Id=SECRET" to "https://cdn/a",
            "https://cdn/a?SECRET" to "https://cdn/a",
            "https://cdn/a?tag=1;token=SECRET" to "https://cdn/a",
            "https://cdn/a?url=https%3A%2F%2Fme%3ASECRET%40host%2Fb" to "https://cdn/a",
            "https://cdn/a?url=https%25253A%25252F%25252Fme%25253ASECRET%252540host" to "https://cdn/a",
            // Spellings only the parser of the HTTP client understands.
            "http:me:SECRET@host/a" to "http://host/a",
            "http:/me:SECRET@host/a" to "http://host/a",
            "http:\\\\me:SECRET@host\\a" to "http://host/a",
            "http:////me:SECRET@host/a" to "http://host/a",
            " \t\nhTTp://me:SECRET@host/a\n" to "http://host/a",
            "http://me%3ASECRET@host/a" to "http://host/a",
            "http://SECRET@host" to "http://host/",
            // Cannot be cleaned, so nothing is shared.
            "https://proxy/plain/https://me:SECRET@host/a.jpg" to null,
            "https://proxy/https%3A%2F%2Fme%3ASECRET%40host%2Fa.jpg" to null,
            "https://proxy/http%3A%2F%2Fhost%2Fa%3Ftoken%3DSECRET" to null,
            "https://host/a;token=SECRET/b" to null,
            "//me:SECRET@host/a" to null,
            "http://me:SECRET@/a" to null,
            "ftp://me:SECRET@host/a" to null,
            "wss://me:SECRET@host/a" to null,
            "me:SECRET@host/a" to null,
            // Nothing to remove: the text stays as it is, byte for byte.
            "https://jf/Audio/1/universal?UserId=u&Container=opus,mp3,aac&AudioCodec=aac" to "https://jf/Audio/1/universal?UserId=u&Container=opus,mp3,aac&AudioCodec=aac",
            "https://host/me@home/a?tag=1" to "https://host/me@home/a?tag=1",
            "https://i.scdn.co/image/ab67" to "https://i.scdn.co/image/ab67",
            "HTTP://Host/What%3F.mp3" to "HTTP://Host/What%3F.mp3",
            "content://media/audio?x=a@b#c" to "content://media/audio",
            "content://12@media/audio?width=1&access_token=invented" to null,
            "content://user:invented@media/audio" to null,
            "content://media/songs/ftp%3A%2F%2Fuser%3Ainvented%40other/audio" to null,
            "file:///storage/song%20name.mp3?Signature=invented#x" to "file:///storage/song%20name.mp3",
            "file:///storage/song%20name.mp3" to "file:///storage/song%20name.mp3",
            "android.resource://com.example/raw/picture?width=2&url=x%253Ftoken%253Dinvented" to "android.resource://com.example/raw/picture?width=2",
            "data:audio/mpeg;base64,AAAA?token=invented" to null,
            "" to "",
        )
        for ((url, clean) in cases) {
            assertEquals(url, clean, withoutCredentials(url))
            if (clean != null) assertEquals("again", clean, withoutCredentials(clean))
        }
    }

    @Test fun serverAddressesAreTheServerAlone() {
        for (typed in listOf("https://plex.example:32400/base", "https://me:pw@plex.example:32400/base?X-Plex-Token=t#x", "https://plex.example:32400/base?any=thing"))
            assertEquals("https://plex.example:32400/base", serverAddress(typed))
        assertEquals("plex.local:32400", serverAddress("me:p/w@plex.local:32400".replace("/", "") + "?X-Plex-Token=t"))
        assertEquals("", serverAddress("?X-Plex-Token=t"))
        for (typed in listOf("https:me:pw@host/base", "https:\\\\me:pw@host\\base", " HTTPS://me:pw@host/base/ ", "https://me@host/base#x"))
            assertEquals(typed, "https://host/base", serverAddress(typed))
        assertEquals("cannot be read, so it cannot be cleaned", "", serverAddress("ftp://me:pw@host"))
        assertEquals("", serverAddress("https://host/https://me:pw@other"))
        assertEquals("https://host/base/", serverAddress("https://host/base/"))
    }

    @Test fun anAddressBelongsOnlyToTheServerBelowWhosePathItLies() {
        for (url in listOf("https://h/jf/a", "HTTPS://H:443/jf/a?x=1", "https://me:pw@h/jf/a", "https:\\\\h\\jf\\a"))
            assertTrue(url, isAtServer(url, "https://h/jf/"))
        for (url in listOf("https://h/other/a", "https://h/jfx/a", "https://h/jf", "http://h/jf/a", "https://h:444/jf/a", "https://h/jf/../other/a",
            "https://h/jf/%2e%2e/other/a", "https://h/jf/..%2fother/a", "https://h@evil/jf/a", "file:///jf/a", ""))
            assertFalse(url, isAtServer(url, "https://h/jf"))
        assertTrue(isSameServer("https://H:443/jf/", "https://h/jf"))
        for (other in listOf("http://h/jf", "https://h/jf2", "https://h:444/jf", "https://x/jf", "https://h")) assertFalse(other, isSameServer("https://h/jf", other))
    }

    @Test fun jsonIsCleanedInEveryAddressField() {
        val dirty = "http://u:p@h/a?X-Plex-Token=SECRET"
        val json = buildJsonObject {
            put("url", dirty); put("imageUrl", "http://proxy/http://u:p@h/SECRET"); put("title", "What? me@home")
            putJsonArray("tracks") { addJsonObject { put("image_url", dirty); put("imageUrl", dirty) }; add(JsonNull) }
        }
        val clean = json.withoutCredentials()
        assertFalse("SECRET" in clean.toString() || "u:p" in clean.toString())
        assertEquals(JsonPrimitive("What? me@home"), clean.jsonObject["title"])
        assertEquals(JsonNull, clean.jsonObject["imageUrl"])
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

    /** Any set of rules may have cleaned the received address: that of another app or version too. */
    @Test fun anAddressThatWasOnlyCleanedNeverReplacesTheLocalOne() {
        val servers = listOf("http://plex/base")
        for ((local, received) in listOf(
            "http://plex/base/i?tag=1&X-Plex-Token=t" to "http://plex/base/i?tag=1",
            "http://plex/base/i?tag=1&style=2&X-Plex-Token=t" to "http://plex/base/i",
            "http://plex/base/i?style=2&X-Plex-Token=t" to "http://plex/base/i?style=2",
            "http://me:pw@plex/base/i" to "http://plex/base/i",
            "HTTP://me:pw@PLEX:80/base/i#x" to "http://plex/base/i",
            "https://cdn/i?Signature=s&Policy=p" to "https://cdn/i",
            "http://plex/base/i?X-Plex-Token=t" to null,
            "http://plex/base/i?X-Plex-Token=t" to " ",
            "http://plex/base/i?X-Plex-Token=t" to "http://192.168.1.5:32400/i",
        )) assertEquals("$received", local, keptAddress(local, received, servers))
        for ((local, received) in listOf(
            null to "http://plex/base/i", "" to "http://plex/base/i",
            "http://plex/base/i?tag=1&X-Plex-Token=t" to "http://plex/base/i?tag=2",
            "http://plex/base/i?X-Plex-Token=t" to "http://plex/base/new",
            "http://192.168.1.5:32400/i" to "http://plex/base/i",
            "https://i.scdn.co/image/1" to "https://i.scdn.co/image/2",
        )) assertEquals("$local", received, keptAddress(local, received, servers))
    }

    @Test fun onlyAFileWithAnAddressOfItsOwnFollowsItToANewOne() {
        fun kept(source: SourceType, local: String?, received: String?) =
            Track("1", "T", "A", source = source, url = received).keepingAddressesOf(Track("1", "T", "A", source = source, url = local), listOf("http://plex")).url
        for ((local, received) in listOf(
            "https://nas/a.mp3" to "https://nas/b.mp3", "https://nas/a.mp3" to "https://new.example/a.mp3", "http://nas/a.mp3" to "https://nas/a.mp3",
            "https://listener:invented@nas/a.mp3" to "https://nas/b.mp3", "https://nas/a.mp3?signature=invented" to "https://nas/b.mp3",
            "https://nas/a.mp3?v=1" to "https://nas/a.mp3?v=2", null to "https://nas/a.mp3", "" to "https://nas/a.mp3",
        )) assertEquals("$local", received, kept(SourceType.CUSTOM, local, received))
        for ((local, received) in listOf(
            "https://listener:invented@nas/a.mp3" to "https://nas/a.mp3", "HTTPS://listener:invented@NAS:443/a.mp3#x" to "https://nas/a.mp3",
            "https://nas/a.mp3?v=1&signature=invented" to "https://nas/a.mp3?v=1", "https://nas/a.mp3?signature=invented" to "https://nas/a.mp3",
            "https://nas/a.mp3" to null, "https://nas/a.mp3" to " ",
            // The files of another device cannot be opened here.
            "https://nas/a.mp3" to "content://media/audio/7", "file:///storage/a.mp3?x=y" to "file:///storage/a.mp3", "content://media/audio/7#x" to "content://media/audio/7",
        )) assertEquals("$received", local, kept(SourceType.CUSTOM, local, received))
        for (source in listOf(SourceType.PLEX, SourceType.JELLYFIN, SourceType.SPOTIFY))
            assertEquals("looked up on the own server", "http://plex/a?X-Plex-Token=t", kept(source, "http://plex/a?X-Plex-Token=t", "http://other/b"))
    }

    @Test fun eachCopyOfASongKeepsItsOwnAddresses() {
        fun song(id: String, picture: String? = null) = Track(id, "T", "A", source = SourceType.PLEX, imageUrl = picture?.let { "http://plex/$it?X-Plex-Token=t" })
        val local = listOf(song("a", "1"), song("b", "2"), song("a", "3"), song("a", "4"))
        fun kept(vararg ids: String) = keepAddresses(ids.map { song(it) }, local, listOf("http://plex")).map { it.imageUrl?.get(12) }
        assertEquals(listOf('1', '2', '3', '4'), kept("a", "b", "a", "a"))
        assertEquals("the first copy was removed", listOf('2', '3', '4'), kept("b", "a", "a"))
        assertEquals("the last copy was removed", listOf('1', '2', '3'), kept("a", "b", "a"))
        assertEquals("another song came in between", listOf('1', '2', null, '3', '4'), kept("a", "b", "x", "a", "a"))
        assertEquals("a new copy has none to keep", listOf('1', '2', '3', '4', null), kept("a", "b", "a", "a", "a"))
        assertEquals(listOf('3', '2', '1'), keepAddresses(listOf(song("a"), song("b"), song("a")), local.take(3).reversed(), emptyList()).map { it.imageUrl?.get(12) })
    }

    @Test fun songsAreLookedUpWhenTheirAddressIsForAnotherConnection() {
        fun lookUp(source: SourceType, url: String?) = Track("1", "T", "A", source = source, url = url).needsLookup("https://h/base/", "own")
        for (url in listOf(null, "", "https://h/base/a.mp3", "https://h/base/a.mp3?X-Plex-Token=earlier", "http://lan:32400/a.mp3",
            "https://h/base/a.mp3?X-Plex-Token=%6Fther", "https://h/other/a.mp3")) assertTrue("$url", lookUp(SourceType.PLEX, url))
        for (url in listOf("https://h/base/a.mp3?X-Plex-Token=own", "https://H/base/a.mp3?x-plex-token=%6Fwn", "http://lan:32400/a.mp3?X-Plex-Token=its-own", "file:///a.mp3"))
            assertFalse(url, lookUp(SourceType.PLEX, url))
        for (url in listOf(null, "http://lan:8096/Audio/1", "https://h/other/Audio/1", "https://h/base/../other/a", "https://h/base/a?api_key=earlier"))
            assertTrue("$url", lookUp(SourceType.JELLYFIN, url))
        for (url in listOf("https://h/base/Audio/1/universal?UserId=u", "https://h/base/a?api_key=own", "http://lan:8096/a?api_key=its-own"))
            assertFalse(url, lookUp(SourceType.JELLYFIN, url))
        assertFalse(lookUp(SourceType.CUSTOM, "http://lan/a.mp3"))
    }
}
