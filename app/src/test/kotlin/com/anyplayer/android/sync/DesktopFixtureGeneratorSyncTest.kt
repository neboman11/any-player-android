package com.anyplayer.android.sync

import com.anyplayer.android.core.model.AppJson
import com.anyplayer.android.core.model.SourceType
import com.anyplayer.android.core.model.Track
import com.anyplayer.android.data.settings.SyncPreferences
import java.io.File
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/**
 * Golden vectors shared with the desktop (Rust) port, which holds the same files; `src/test/resources` has this
 * app's copy. Set `ANYPLAYER_FIXTURE_OUT` (env or system property) to
 * write `sync_signatures.json` and `queue_state.json` into that directory; otherwise the vectors are only self-checked.
 */
class DesktopFixtureGeneratorSyncTest {
    private fun track(id: String, source: SourceType = SourceType.SPOTIFY, title: String = "Title $id", album: String? = null, url: String? = null) =
        Track(id = id, title = title, artist = "Artist", album = album, source = source, url = url)

    private data class AppCase(
        val name: String, val current: Track?, val queue: List<Track>, val shuffle: Boolean?, val repeat: String,
        val links: List<Int> = emptyList(), val currentIndex: Int? = null,
    )

    private val appCases = listOf(
        AppCase("empty", null, emptyList(), null, "off"),
        AppCase("empty_shuffle_false", null, emptyList(), false, "off"),
        AppCase("simple", track("a"), listOf(track("a"), track("b", SourceType.JELLYFIN)), true, "all"),
        AppCase("current_missing_from_queue", track("z", SourceType.PLEX), listOf(track("a"), track("b")), false, "one"),
        AppCase("current_same_id_other_source", track("a", SourceType.CUSTOM), listOf(track("a")), false, "off"),
        AppCase("duplicates", track("a"), listOf(track("a"), track("a"), track("b"), track("a")), null, "all"),
        AppCase("no_current", null, listOf(track("x", SourceType.CUSTOM, url = "https://h/x.mp3"), track("y", SourceType.PLEX)), true, "off"),
        AppCase("unicode_ids", track("é🎵"), listOf(track("é🎵", title = "Café ☕"), track("曲-東京", SourceType.JELLYFIN), track("q\"uo\\te\n\t\u0001")), true, "one"),
        AppCase("metadata_ignored", track("a", album = "Album", title = "Other"), listOf(track("a")), false, "off"),
        AppCase("linked_queue", track("a"), listOf(track("a"), track("b")), false, "off", listOf(0)),
        AppCase("linked_queue_current_prepended", track("z"), listOf(track("a"), track("b")), false, "off", listOf(0)),
        AppCase("repeated_current_first_copy", track("a"), listOf(track("a"), track("b"), track("a")), false, "off", currentIndex = 0),
        AppCase("repeated_current_last_copy", track("a"), listOf(track("a"), track("b"), track("a")), false, "off", currentIndex = 2),
        AppCase("repeated_current_linked", track("a"), listOf(track("a"), track("b"), track("a")), true, "one", listOf(1), 2),
    )

    private class QueueCase(val name: String, val fields: String, val links: Set<Int>?, val index: Int? = null)

    private fun item(id: String, source: String = "jellyfin") = """{"id":"$id","title":"Title","artist":"Artist","source":"$source"}"""
    private fun link(index: String, first: String, second: String, firstSource: String = "\"jellyfin\"", secondSource: String = "\"jellyfin\"") =
        """{"index":$index,"first_source":$firstSource,"first_track_id":$first,"second_source":$secondSource,"second_track_id":$second}"""
    private fun queue(current: String, vararg tracks: String) = """"current_track":$current,"queue":[${tracks.joinToString(",")}]"""
    private val abc = queue(item("a"), item("a"), item("b"), item("c"))
    private val aba = queue(item("a"), item("a"), item("b"), item("a"))
    private val ab = link("0", "\"a\"", "\"b\"")
    private val bc = link("1", "\"b\"", "\"c\"")
    private val spotifyId = "4uLU6hMCjMI75M1A2tKUQC"

    /** `queue_links` and `current_queue_index` as received; both apps must read them alike. */
    private val queueCases = buildList {
        add(QueueCase("no_links_field", abc, null))
        add(QueueCase("null_links", """$abc,"queue_links":null""", null))
        add(QueueCase("links_no_array", """$abc,"queue_links":{}""", null))
        add(QueueCase("empty_links", """$abc,"queue_links":[]""", emptySet()))
        add(QueueCase("links_unsorted_and_repeated", """$abc,"queue_links":[$bc,$ab,$bc]""", setOf(0, 1)))
        add(QueueCase("links_of_other_songs", """$abc,"queue_links":[${link("0", "\"b\"", "\"a\"")},${link("1", "\"a\"", "\"b\"")},$bc]""", setOf(1)))
        add(QueueCase("link_of_another_source", """$abc,"queue_links":[${link("0", "\"a\"", "\"b\"", secondSource = "\"plex\"")}]""", emptySet()))
        add(QueueCase("link_source_in_capitals", """$abc,"queue_links":[${link("0", "\"a\"", "\"b\"", firstSource = "\"JELLYFIN\"")}]""", emptySet()))
        add(QueueCase("links_out_of_range", """$abc,"queue_links":[${link("2", "\"c\"", "\"a\"")},${link("7", "\"a\"", "\"b\"")},${link("-1", "\"a\"", "\"b\"")}]""", emptySet()))
        add(QueueCase("links_no_objects", """$abc,"queue_links":[null,1,"x",[],{},$ab]""", setOf(0)))
        for ((name, index) in listOf("quoted" to "\"0\"", "fraction" to "0.0", "exponent" to "0e0", "negative_zero" to "-0", "null" to "null",
            "boolean" to "false", "beyond_int" to "4294967296")) {
            add(QueueCase("link_index_$name", """$abc,"queue_links":[${link(index, "\"a\"", "\"b\"")}]""", emptySet()))
        }
        val numbered = queue(item("7"), item("7"), item("true"), item("null"))
        add(QueueCase("text_ids", """$numbered,"queue_links":[${link("0", "\"7\"", "\"true\"")},${link("1", "\"true\"", "\"null\"")}]""", setOf(0, 1)))
        add(QueueCase("ids_no_text", """$numbered,"queue_links":[${link("0", "7", "\"true\"")},${link("0", "\"7\"", "true")},${link("1", "\"true\"", "null")}]""", emptySet()))
        add(QueueCase("spotify_uri_in_queue", queue(item("b"), item("spotify:track:$spotifyId", "spotify"), item("b")) +
            ""","queue_links":[${link("0", "\"$spotifyId\"", "\"b\"", firstSource = "\"spotify\"")}]""", setOf(0)))
        add(QueueCase("spotify_uri_in_link", queue(item("b"), item(spotifyId, "spotify"), item("b")) +
            ""","queue_links":[${link("0", "\"spotify:track:$spotifyId\"", "\"b\"", firstSource = "\"spotify\"")}]""", emptySet()))
        add(QueueCase("links_with_current_outside_queue", queue(item("z"), item("a"), item("b"), item("c")) +
            ""","queue_links":[$ab,$bc],"current_queue_index":0""", setOf(0, 1)))
        add(QueueCase("index_of_first_copy", """$aba,"current_queue_index":0""", null, 0))
        add(QueueCase("index_of_last_copy", """$aba,"queue_links":[${link("1", "\"b\"", "\"a\"")}],"current_queue_index":2""", setOf(1), 2))
        add(QueueCase("index_of_another_song", """$aba,"current_queue_index":1""", null))
        add(QueueCase("index_of_a_single_copy", """$abc,"current_queue_index":0""", null))
        add(QueueCase("index_with_same_id_of_other_source", queue(item("a"), item("a", "plex"), item("a")) + ""","current_queue_index":1""", null))
        add(QueueCase("index_without_current", """"queue":[${item("a")},${item("a")}],"current_queue_index":1""", null))
        for ((name, index) in listOf("missing_copy" to "3", "negative" to "-1", "quoted" to "\"2\"", "fraction" to "2.0", "exponent" to "2e0",
            "null" to "null", "beyond_int" to "4294967298")) {
            add(QueueCase("index_$name", """$aba,"current_queue_index":$index""", null))
        }
    }

    private val playlistCases: List<Pair<String, String?>> = listOf(
        "null" to null,
        "not_array" to """{"x":1}""",
        "empty" to "[]",
        "single" to """[{"playlist":{"id":"p1","name":"One","description":null,"image_url":null,"created_at":1700000000,"updated_at":1700000001,"track_count":1,"playlist_type":"standard","is_distinct":false},"tracks":[{"id":1,"playlist_id":"p1","track_source":"spotify","track_id":"abc","position":0,"added_at":1700000000,"title":"T","artist":"A","album":null,"duration_ms":null,"image_url":null}],"union_sources":[]}]""",
        "unsorted_positions_and_row_ids" to """[{"playlist":{"id":"p2","name":"Two"},"tracks":[{"id":7,"position":2,"track_id":"c"},{"id":3,"position":0,"track_id":"a"},{"id":99,"position":1,"track_id":"b"}],"union_sources":[{"id":5,"position":1,"source_playlist_id":"s2","source_type":"plex"},{"id":4,"position":0,"source_playlist_id":"s1","source_type":"custom"}]},{"playlist":{"id":"p1","name":"First"}}]""",
        "missing_tracks_and_non_objects" to """[{"playlist":{"id":"b"}},5,"x",null,{"playlist":{"id":"a"},"tracks":[1,{"position":0,"k":null}],"extra":{"z":1,"a":[{"y":null,"b":2}]}}]""",
        "unicode_and_escapes" to """[{"playlist":{"id":"ü","name":"Café 🎶 東京","description":"q\"uote\\back\nnl\u0001"},"tracks":[{"position":0,"title":"é","artist":"😀"}]}]""",
        "missing_playlist_id" to """[{"playlist":{"name":"no id"}},{"playlist":{"id":"a"}}]""",
        "numbers" to """[{"playlist":{"id":"n","n1":1.0,"n2":1e3,"n3":-0,"n4":12345678901234}}]""",
        "unsorted_pairs" to """[{"playlist":{"id":"p"},"pairs":[{"first_source":"plex","first_track_id":"","second_source":"spotify","second_track_id":"c"},{"first_source":"plex","first_track_id":"𐀀","second_source":"spotify","second_track_id":"b"}]}]""",
        "empty_pairs" to """[{"playlist":{"id":"p"},"pairs":[]}]""",
    )

    private val settingsCases: List<Pair<String, String>> = listOf(
        "both_false" to settingsJson(false, false).toString(),
        "both_true" to settingsJson(true, true).toString(),
        "enabled_only" to settingsJson(true, false).toString(),
        "unsorted_with_nulls" to """{"z":null,"b":true,"a":{"y":1,"x":null},"c":[{"k":null,"j":"é"}]}""",
        "empty" to "{}",
        "unicode" to """{"name":"東京 🎵","q":"a\"b\\c\n"}""",
    )

    private val targetCases = listOf(
        "" to "",
        "sync.example.com" to "secret",
        "https://sync.example.com/" to "Bearer secret",
        "  http://host:8080///  " to "  bearer   tok en  ",
        "HTTPS://Upper.example" to "BEARER\ttoken",
        "https://sync.example.com/base/path/" to "",
        "sync.example.com" to "Bearer",
        "ünï.example/路径" to "tök€n",
    )

    private fun parse(text: String?): JsonElement? = text?.let(AppJson::parseToJsonElement)

    @Test fun `sync signature vectors`() {
        val appState = appCases.map { c ->
            buildJsonObject {
                put("name", c.name)
                put("current", c.current?.let { AppJson.encodeToJsonElement(Track.serializer(), it) } ?: JsonNull)
                put("queue", JsonArray(c.queue.map { AppJson.encodeToJsonElement(Track.serializer(), it) }))
                put("shuffle", c.shuffle)
                put("repeat", c.repeat)
                if (c.links.isNotEmpty()) putJsonArray("links") { c.links.forEach { add(it) } }
                c.currentIndex?.let { put("current_index", it) }
                put("expected", appStateSignature(c.current, c.queue, c.shuffle, c.repeat, c.links, c.currentIndex))
            }
        }
        val playlists = playlistCases.map { (name, input) ->
            buildJsonObject {
                put("name", name); put("input_text", input); put("input", parse(input) ?: JsonNull)
                put("expected", playlistsSignature(parse(input)))
            }
        }
        val settings = settingsCases.map { (name, input) ->
            buildJsonObject {
                put("name", name); put("input_text", input); put("input", parse(input)!!)
                put("expected", settingsSignature(parse(input)!!))
            }
        }
        val targets = targetCases.map { (url, token) ->
            buildJsonObject {
                put("server_target", url); put("auth_token", token)
                put("expected", syncBaseTarget(SyncPreferences(serverTarget = url, authToken = token)))
            }
        }

        // Self-consistency: normalizations the desktop must reproduce.
        assertEquals(appStateSignature(null, emptyList(), null, "off"), appState[0]["expected"]!!.jsonPrimitive.content)
        assertNotEquals(appState[0]["expected"], appState[1]["expected"])
        assertEquals(playlistsSignature(null), playlistsSignature(parse("[]")))
        assertEquals(syncBaseTarget(SyncPreferences("https://sync.example.com/", "Bearer secret")),
            syncBaseTarget(SyncPreferences("sync.example.com", "secret")))
        assertEquals(settingsSignature(parse("""{"b":1,"a":null}""")!!), settingsSignature(parse("""{"b":1}""")!!))

        val root = buildJsonObject {
            put("app_state", JsonArray(appState)); put("playlists", JsonArray(playlists))
            put("settings", JsonArray(settings)); put("base_target", JsonArray(targets))
        }
        golden("sync_signatures.json", root)
    }

    @Test fun `queue state vectors`() {
        val cases = queueCases.map { c ->
            val text = """{"shuffle":false,"repeat_mode":"off",${c.fields}}"""
            val data = parse(text)!!.jsonObject
            val tracks = data["queue"]!!.jsonArray.map { AppJson.decodeFromJsonElement(Track.serializer(), it) }
            val current = data["current_track"]?.let { AppJson.decodeFromJsonElement(Track.serializer(), it) }
            assertEquals(c.name, c.links, decodeQueueLinks(data, tracks))
            assertEquals(c.name, c.index, decodeCurrentIndex(data, tracks, current))
            buildJsonObject {
                put("name", c.name); put("app_state_text", text)
                put("links", c.links?.let { links -> JsonArray(links.map(::JsonPrimitive)) } ?: JsonNull)
                put("current_index", c.index)
                val signature = remoteSignature(data)
                assertEquals(c.name, appStateSignature(current, tracks, false, "off", c.links.orEmpty().toList(), c.index), signature)
                put("signature", signature)
            }
        }
        assertEquals("names are unique", cases.size, queueCases.distinctBy { it.name }.size)
        val root = buildJsonObject { put("cases", JsonArray(cases)) }
        golden("queue_state.json", root)
    }

    /** Writes [root] when a directory is given, and compares it with the committed file. */
    private fun golden(name: String, root: JsonElement) {
        val text = Json { prettyPrint = true }.encodeToString(JsonElement.serializer(), root) + "\n"
        fixtureOut()?.let { File(it, name).writeText(text) }
        assertEquals(name, checkNotNull(javaClass.getResource("/$name")).readText(), text)
    }

    private fun fixtureOut(): File? = (System.getProperty("ANYPLAYER_FIXTURE_OUT") ?: System.getenv("ANYPLAYER_FIXTURE_OUT"))
        ?.takeIf { it.isNotBlank() }?.let(::File)?.also { it.mkdirs() }
}
