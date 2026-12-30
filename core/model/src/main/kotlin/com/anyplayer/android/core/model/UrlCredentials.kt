package com.anyplayer.android.core.model

import java.net.URI
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Web addresses of songs, artwork and servers can hold a user name, a password or an access token. Everything
 * that leaves the device (sync, exported files, media controls) and everything read from another device goes
 * through these functions, so only addresses made for this device's own connections carry credentials.
 *
 * They read an address with the parser of the HTTP client that requests it, so both see the same address in it.
 */
private val CREDENTIAL_NAMES = setOf("x-plex-token", "x-emby-token", "x-mediabrowser-token", "api_key", "apikey", "access_token")

/** Parameters, in lower case, that tell a media server or a picture service what to send. No other is known to be harmless. */
private val HARMLESS_PARAMETERS = setOf(
    // Jellyfin streams and pictures
    "userid", "container", "audiocodec", "transcodingcontainer", "transcodingprotocol", "maxstreamingbitrate", "audiobitrate",
    "audiosamplerate", "maxaudiochannels", "static", "mediasourceid", "tag", "imageindex", "maxwidth", "maxheight", "fillwidth", "fillheight",
    // Plex streams and pictures
    "path", "mediaindex", "partindex", "protocol", "directplay", "directstream", "musicbitrate", "maxaudiobitrate", "download", "url",
    "minsize", "upscale",
    // Pictures in general
    "w", "h", "width", "height", "size", "q", "quality", "format", "fit", "crop", "v",
)
/** Without a sign for a user name, a further parameter or something still encoded. */
private val HARMLESS_VALUE = Regex("[\\p{L}\\p{N} ,._:/|+*~()-]*")
/** A user name or a parameter inside the path, as in the address of a proxy that names another address. */
private val CREDENTIAL_IN_PATH = Regex("""(?:https?:[/\\]*|[a-z][a-z0-9+.-]*:[/\\]{2,})[^/\\]*@|[?;&][^/=]*=""", RegexOption.IGNORE_CASE)
private val WEB_SCHEME = Regex("https?:", RegexOption.IGNORE_CASE)
private val LOCAL_SCHEMES = setOf("content", "file", "android.resource")
private val ENCODED = Regex("%([0-9A-Fa-f]{2})")
private const val MAX_ENCODINGS = 5

/**
 * [url] without user name, password, fragment and every parameter that is not known to be harmless; when there is
 * nothing to remove, the same text. Null when it cannot be read, or may hold a credential that cannot be removed.
 */
fun withoutCredentials(url: String): String? {
    val address = url.toHttpUrlOrNull() ?: return cleanLocalAddress(url)
    val path = decoded(address.encodedPath)
    if (path == null || ('@' in path || '=' in path) && CREDENTIAL_IN_PATH.containsMatchIn(path)) return null
    val parameters = address.encodedQuery?.split('&').orEmpty()
    val kept = parameters.filterIndexed { i, _ -> isHarmless(address.queryParameterName(i), address.queryParameterValue(i)) }
    if (kept.size == parameters.size && !address.hasUser() && address.encodedFragment == null) return url
    return address.withoutUser().fragment(null)
        .encodedQuery(kept.takeIf { it.isNotEmpty() }?.joinToString("&")).build().toString()
}

private fun cleanLocalAddress(url: String): String? {
    if (url.isBlank()) return url
    val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return null
    // Inline/opaque addresses can contain arbitrary data and have no safe split into host, path and query.
    if (uri.isOpaque || uri.scheme?.lowercase() !in LOCAL_SCHEMES) return null
    val authority = decoded(uri.rawAuthority.orEmpty()) ?: return null
    val path = decoded(uri.rawPath.orEmpty()) ?: return null
    // Never reinterpret who owns a local content URI by removing its user or authority.
    if (authority.any { it == '@' || it == '%' } || authority.isNotEmpty() && uri.host == null ||
        CREDENTIAL_IN_PATH.containsMatchIn(path)) return null
    val parameters = uri.rawQuery?.split('&').orEmpty()
    val kept = parameters.filter { parameter ->
        val name = decoded(parameter.substringBefore('=')) ?: return@filter false
        isHarmless(name, parameter.substringAfter('=', ""))
    }
    if (kept.size == parameters.size && uri.rawFragment == null) return url
    val base = url.trim().substringBefore('#').substringBefore('?')
    return if (kept.isEmpty()) base else "$base?${kept.joinToString("&")}"
}

private fun isHarmless(name: String, value: String?) =
    name.lowercase() in HARMLESS_PARAMETERS && decoded(value.orEmpty()).let { it != null && HARMLESS_VALUE.matches(it) }

/** Addresses can be nested and encoded more than once. Null when [text] still is after [MAX_ENCODINGS] rounds. */
private fun decoded(text: String): String? {
    if ('%' !in text) return text
    var current = text
    repeat(MAX_ENCODINGS) {
        val next = ENCODED.replace(current) { it.groupValues[1].toInt(16).toChar().toString() }
        if (next == current) return current
        current = next
    }
    return null
}

private fun HttpUrl.hasUser() = encodedUsername.isNotEmpty() || encodedPassword.isNotEmpty()
private fun HttpUrl.withoutUser() = newBuilder().username("").password("")

/**
 * The address of a server alone, as a user may have typed it, also without "https://": no user name, password, query
 * or fragment. Empty when it cannot be read.
 */
fun serverAddress(url: String): String {
    val typed = url.trim()
    val hasScheme = WEB_SCHEME.matchesAt(typed, 0)
    if (!hasScheme && "://" in typed) return ""
    val address = (if (hasScheme) typed else "https://$typed").toHttpUrlOrNull() ?: return ""
    if (decoded(address.encodedPath)?.let(CREDENTIAL_IN_PATH::containsMatchIn) != false) return ""
    if (!address.hasUser() && address.encodedQuery == null && address.encodedFragment == null) return typed
    val clean = address.withoutUser().query(null).fragment(null).build().toString().trimEnd('/')
    return if (hasScheme) clean else clean.removePrefix("https://")
}

/** [serverAddress], but with the user name and password, which a proxy in front of the server can ask for ([loginFor]). */
fun serverAddressWithLogin(url: String): String {
    val clean = serverAddress(url)
    if (clean.isEmpty()) return ""
    val typed = url.trim().let { if (WEB_SCHEME.matchesAt(it, 0)) it else "https://$it" }.toHttpUrlOrNull()
    if (typed?.hasUser() != true) return clean
    return typed.newBuilder().query(null).fragment(null).build().toString().trimEnd('/')
}

/**
 * The `Authorization` header with the user name and password in the address of [server], as HTTP Basic. Null when it
 * has none or [url] leads elsewhere.
 */
fun loginFor(url: String, server: String): String? {
    if ('@' !in server) return null
    val address = server.toHttpUrlOrNull()?.takeIf { it.hasUser() && isAtServer(url, server) } ?: return null
    return Credentials.basic(address.username, address.password, Charsets.UTF_8)
}

/** Whether [url] leads to the server at [server]. Another path on the same host can belong to another service. */
fun isAtServer(url: String, server: String): Boolean {
    val address = url.toHttpUrlOrNull() ?: return false
    val base = serverAddress(server).toHttpUrlOrNull() ?: return false
    val path = address.encodedPath
    return address.scheme == base.scheme && address.host == base.host && address.port == base.port &&
        path.startsWith(base.encodedPath.trimEnd('/') + "/") && !ENCODED_SEPARATOR.containsMatchIn(path)
}
/** A proxy may read these as a separator, and so find another service in the path than its text shows. */
private val ENCODED_SEPARATOR = Regex("%2f|%5c", RegexOption.IGNORE_CASE)

/** Whether [url] and [other] name the same server, however they are spelled. */
fun isSameServer(url: String, other: String): Boolean {
    val a = serverAddress(url).trimEnd('/').toHttpUrlOrNull()
    val b = serverAddress(other).trimEnd('/').toHttpUrlOrNull()
    return if (a == null || b == null) url == other else a == b
}

/** The access token of a media server that [url] itself carries. */
fun tokenIn(url: String): String? {
    val address = url.toHttpUrlOrNull() ?: return null
    return (0 until address.querySize).firstOrNull { address.queryParameterName(it).lowercase() in CREDENTIAL_NAMES }
        ?.let { address.queryParameterValue(it).orEmpty() }?.takeIf(String::isNotEmpty)
}
fun hasToken(url: String): Boolean = tokenIn(url) != null

fun Track.withoutCredentials(): Track {
    val cleanUrl = url?.let(::withoutCredentials)
    val cleanImage = imageUrl?.let(::withoutCredentials)
    return if (cleanUrl == url && cleanImage == imageUrl) this else copy(url = cleanUrl, imageUrl = cleanImage)
}

fun PlaylistTrack.withoutCredentials(): PlaylistTrack = copy(url = url?.let(::withoutCredentials), imageUrl = imageUrl?.let(::withoutCredentials))

fun CustomPlaylist.withoutCredentials(): CustomPlaylist = copy(imageUrl = imageUrl?.let(::withoutCredentials))

fun PlaybackStatus.withoutCredentials(): PlaybackStatus = copy(currentTrack = currentTrack?.withoutCredentials(),
    queue = queue.map { it.withoutCredentials() }, orderedQueue = orderedQueue.map { it.withoutCredentials() })

/** The same data with every address in it cleaned. */
fun JsonElement.withoutCredentials(): JsonElement = when (this) {
    is JsonObject -> JsonObject(mapValues { (key, value) ->
        if (key in ADDRESS_FIELDS && value is JsonPrimitive && value.isString) withoutCredentials(value.content)?.let(::JsonPrimitive) ?: JsonNull
        else value.withoutCredentials()
    })
    is JsonArray -> JsonArray(map { it.withoutCredentials() })
    else -> this
}
private val ADDRESS_FIELDS = setOf("url", "image_url", "imageUrl")

/**
 * This song as received from another device, but with the addresses [local] already has for it: received ones
 * never hold a token, so they must not replace one that works here. Only a file that no server is asked for can have
 * moved, which its new address tells; it comes without the login of the old one. [servers]: see [keptAddress].
 */
fun Track.keepingAddressesOf(local: Track?, servers: Collection<String>): Track = if (local == null) this else copy(
    url = if (hasMovedFrom(local)) url else local.url?.takeIf(String::isNotBlank) ?: url,
    imageUrl = keptAddress(local.imageUrl, imageUrl, servers),
)

/**
 * [received], unless [local] is the better address on this device: the received one is missing or [local] without
 * its credentials, or only [local] leads to one of the [servers] this device is connected to.
 */
fun keptAddress(local: String?, received: String?, servers: Collection<String>): String? = when {
    local.isNullOrBlank() -> received
    received.isNullOrBlank() || isCleaned(local, received) -> local
    servers.any { isAtServer(local, it) } && servers.none { isAtServer(received, it) } -> local
    else -> received
}

/** Whether this song, as received from another device, has an address of its own that is a new one for [local]. */
fun Track.hasMovedFrom(local: Track): Boolean = source == SourceType.CUSTOM && isNewAddress(local.url.orEmpty(), url)

/** Whether [received] is a web address other than [local]. Files of another device cannot be opened here. */
private fun isNewAddress(local: String, received: String?) = received?.toHttpUrlOrNull() != null && !isCleaned(local, received)

/** Whether [received] can be [local] after someone removed credentials from it, by whatever rules. */
private fun isCleaned(local: String, received: String): Boolean {
    if (local == received) return true
    val from = local.toHttpUrlOrNull() ?: return false
    val to = received.toHttpUrlOrNull() ?: return false
    fun HttpUrl.bare() = withoutUser().query(null).fragment(null).build()
    if (from.bare() != to.bare()) return false
    val known = from.encodedQuery?.split('&').orEmpty() + from.encodedFragment?.let { listOf(it) }.orEmpty()
    return to.encodedQuery?.split('&').orEmpty().all { it in known }
}

/**
 * The received [songs] with their addresses, each entry with those of the same entry in [local]. Entries are compared
 * from both ends, and what lies between copy by copy, as a song can be there more than once with different addresses.
 */
fun keepAddresses(songs: List<Track>, local: List<Track>, servers: Collection<String>): List<Track> {
    val same = { a: Int, b: Int -> songs[a].songKey() == local[b].songKey() }
    val shorter = minOf(songs.size, local.size)
    var start = 0
    while (start < shorter && same(start, start)) start++
    var end = 0
    while (end < shorter - start && same(songs.lastIndex - end, local.lastIndex - end)) end++
    val between = HashMap<SongKey, ArrayDeque<Track>>()
    for (i in start until local.size - end) between.getOrPut(local[i].songKey(), ::ArrayDeque).addLast(local[i])
    return songs.mapIndexed { i, song ->
        val known = when {
            i < start -> local[i]
            i >= songs.size - end -> local[local.size - (songs.size - i)]
            else -> between[song.songKey()]?.removeFirstOrNull()
        }
        song.keepingAddressesOf(known, servers)
    }
}

/** Plex or Jellyfin songs whose stream address has to be asked from their server, as they have none that works anywhere. */
fun Track.needsLookup(): Boolean = when (source) {
    SourceType.JELLYFIN -> url.isNullOrBlank()
    // Another device's address comes without its token.
    SourceType.PLEX -> url.let { it.isNullOrBlank() || it.toHttpUrlOrNull() != null && !hasToken(it) }
    else -> false
}

/**
 * [needsLookup] on a device connected to [server] with [token]: also when the address leads to another server without
 * a sign-in of its own, or to this one with the sign-in of an earlier connection.
 */
fun Track.needsLookup(server: String, token: String): Boolean {
    if (source != SourceType.JELLYFIN && source != SourceType.PLEX) return false
    // Most songs of a long queue have an address made for this connection, which needs no parser.
    val made = url?.startsWith(server.trimEnd('/') + "/") == true && url.none { it == '%' || it == '\\' } && ".." !in url
    if (made && if (source == SourceType.PLEX) url.endsWith("?X-Plex-Token=$token") && url.indexOf('?') == url.length - token.length - 14
        else CREDENTIAL_NAMES.none { url.contains(it, ignoreCase = true) }) return false
    if (needsLookup()) return true
    val address = url?.takeIf { it.toHttpUrlOrNull() != null } ?: return false
    val own = tokenIn(address)
    return if (isAtServer(address, server)) own != null && own != token else own == null
}
