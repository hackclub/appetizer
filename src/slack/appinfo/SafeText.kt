package com.fantamomo.slack.approver.slack.appinfo

import java.net.URI

// Everything shown in the app info modal comes from users (app names, descriptions, urls, ...) or from undocumented
// Slack endpoints. Slack rejects the WHOLE view if a single element is invalid (e.g. a link with a broken url or a
// user element with something that is not a user id), so all of it goes through these helpers first.

private val USER_ID = Regex("^[UW][A-Z0-9]{2,30}$")
private val CHANNEL_ID = Regex("^[CGD][A-Z0-9]{2,30}$")
private val APP_ID = Regex("^A[A-Z0-9]{2,30}$")

// zero width characters, bidi overrides and other invisible characters, used to fake names (e.g. "Slack​bot")
private val INVISIBLE = Regex("[\\u00AD\\u180E\\u200B-\\u200F\\u202A-\\u202E\\u2060-\\u2064\\u2066-\\u206F\\uFEFF]")
private val CONTROL = Regex("[\\p{Cc}&&[^\\n]]")
private val WHITESPACE = Regex("\\s+")

internal fun isUserId(value: String?): Boolean = value != null && USER_ID.matches(value)
internal fun isChannelId(value: String?): Boolean = value != null && CHANNEL_ID.matches(value)
internal fun isAppId(value: String?): Boolean = value != null && APP_ID.matches(value)

// true if the text contains invisible characters (which are a strong hint that someone tries to fake a name)
internal fun hasInvisibleCharacters(text: String): Boolean = INVISIBLE.containsMatchIn(text)

// a single line of text without control or invisible characters, null if nothing is left
internal fun cleanLine(text: String?, maxLength: Int = 150): String? {
    if (text == null) return null
    return text
        .replace(INVISIBLE, "")
        .replace(CONTROL, " ")
        .replace(WHITESPACE, " ")
        .trim()
        .take(maxLength)
        .trim()
        .ifEmpty { null }
}

// multi line text (descriptions, messages), keeps line breaks but removes everything else that could break the view
internal fun cleanText(text: String?, maxLength: Int = 500): String? {
    if (text == null) return null
    val cleaned = text
        .replace("\r\n", "\n")
        .replace(INVISIBLE, "")
        .replace(CONTROL, " ")
        .replace(Regex("\n{3,}"), "\n\n")
        .trim()
    if (cleaned.isEmpty()) return null
    return if (cleaned.length > maxLength) cleaned.take(maxLength - 1).trimEnd() + "…" else cleaned
}

// returns the url if Slack accepts it in a link element (http/https with a host), otherwise null
internal fun safeUrl(url: String?): String? {
    val trimmed = url?.trim() ?: return null
    if (trimmed.isEmpty() || trimmed.length > 2000) return null
    if (trimmed.any { it.isWhitespace() || it.isISOControl() }) return null
    return try {
        val uri = URI(trimmed)
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") return null
        if (uri.host.isNullOrBlank()) return null
        trimmed
    } catch (_: Exception) {
        null
    }
}

// the host of a url (lowercase, without port and trailing dot), null if it has none
internal fun urlHost(url: String): String? {
    val host = try {
        URI(url.trim()).host
    } catch (_: Exception) {
        null
    } ?: url.substringAfter("://", "").substringBefore('/').substringBefore('?').substringBefore('#')
        .substringAfterLast('@').substringBefore(':')
    return host.lowercase().trimEnd('.').ifBlank { null }
}

// a plausible unix timestamp in seconds (some slack apis return milliseconds), null if the value makes no sense
internal fun plausibleEpochSeconds(value: Long?): Long? {
    if (value == null || value <= 0) return null
    val seconds = if (value > 100_000_000_000L) value / 1000 else value
    // between 2013 (slack apps did not exist before) and the end of the 32 bit range (the date element uses an int)
    return seconds.takeIf { it in 1_356_998_400L..Int.MAX_VALUE.toLong() }
}
