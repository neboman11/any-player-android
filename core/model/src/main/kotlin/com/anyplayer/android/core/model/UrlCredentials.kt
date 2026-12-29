package com.anyplayer.android.core.model

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Web addresses of songs, artwork and servers can hold a user name, a password or an access token. Everything
 * that leaves the device (sync, exported files, media controls) and everything read from another device goes
 * through these functions, so only addresses made for this device's own connections carry credentials.
 */
private val CREDENTIAL_NAMES = setOf("x-plex-token", "x-emby-token", "x-mediabrowser-token", "api_key", "apikey", "access_token")
private val WEB_ADDRESS = Regex("""^\s*https?:[/\\]*""", RegexOption.IGNORE_CASE)
private val ENCODED = Regex("%([0-9A-Fa-f]{2})")

/** [url] without user name, password, fragment and access tokens; every other character stays as it is. */
fun withoutCredentials(url: String): String {
    if (url.indexOf('?') < 0 && url.indexOf('@') < 0 && url.indexOf('#') < 0) return url
    val scheme = WEB_ADDRESS.find(url)?.value ?: return url
    val address = withoutUser(url.substring(scheme.length)).substringBefore('#')
    val query = address.indexOf('?')
    if (query < 0) return scheme + address
    val kept = address.substring(query + 1).split('&').filterNot(::holdsCredentials)
    return scheme + address.substring(0, query) + if (kept.isEmpty()) "" else kept.joinToString("&", "?")
}

/** The address of a server alone, as a user may have typed it: no user name, password, query or fragment. */
fun serverAddress(url: String): String {
    val scheme = WEB_ADDRESS.find(url)?.value.orEmpty()
    return scheme + withoutUser(url.substring(scheme.length)).substringBefore('?').substringBefore('#')
}

/** [address] starts with the host, or with a user name and password in front of it. */
private fun withoutUser(address: String): String {
    val end = address.indexOfAny(charArrayOf('/', '\\', '?', '#')).let { if (it < 0) address.length else it }
    return address.substring(0, end).substringAfterLast('@') + address.substring(end)
}

/** Whether [url] itself carries an access token. */
fun hasToken(url: String): Boolean = '?' in url && url.substringAfter('?').substringBefore('#').split('&').any(::holdsCredentials)

/** A parameter that is a token, or an address inside an address that holds one. */
private fun holdsCredentials(parameter: String): Boolean {
    var text = parameter
    // Addresses can be nested and encoded more than once.
    repeat(4) {
        if (CREDENTIAL_NAMES.any { name -> namesParameter(text, name) }) return true
        val decoded = ENCODED.replace(text) { it.groupValues[1].toInt(16).toChar().toString() }
        if (decoded == text) return false
        text = decoded
    }
    return false
}

private fun namesParameter(text: String, name: String): Boolean {
    var at = text.indexOf(name, ignoreCase = true)
    while (at >= 0) {
        val end = at + name.length
        if ((at == 0 || text[at - 1] in "?&") && (end == text.length || text[end] == '=')) return true
        at = text.indexOf(name, at + 1, ignoreCase = true)
    }
    return false
}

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
        if (key in ADDRESS_FIELDS && value is JsonPrimitive && value.isString) JsonPrimitive(withoutCredentials(value.content))
        else value.withoutCredentials()
    })
    is JsonArray -> JsonArray(map { it.withoutCredentials() })
    else -> this
}
private val ADDRESS_FIELDS = setOf("url", "image_url", "imageUrl")

/**
 * This song as received from another device, but with the addresses [local] already has for it: received ones
 * never hold a token, so they must not replace one that works here.
 */
fun Track.keepingAddressesOf(local: Track?): Track = if (local == null) this else copy(
    url = local.url?.takeIf(String::isNotBlank) ?: url,
    imageUrl = keptAddress(local.imageUrl, imageUrl) ?: local.imageUrl,
)

/** [local] when [received] is the same address without its credentials, else [received]. */
fun keptAddress(local: String?, received: String?): String? =
    if (local != null && received != null && withoutCredentials(local) == received) local else received

/** Plex or Jellyfin songs whose stream address has to be asked from their server, as they have none that works here. */
fun Track.needsLookup(): Boolean = when (source) {
    SourceType.JELLYFIN -> url.isNullOrBlank()
    // Another device's address comes without its token.
    SourceType.PLEX -> url.let { it.isNullOrBlank() || WEB_ADDRESS.containsMatchIn(it) && !hasToken(it) }
    else -> false
}
