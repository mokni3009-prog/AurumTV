package com.aurumtv.app.report

import java.util.regex.Pattern

/**
 * CrashScrubber — report scrubbing for AURUM TV.
 *
 * Authority: `local-database` §9 + `continuous-crash-catcher` §10.
 * Rule 12-d (privacy, absolute): user data NEVER leaves the device.
 * A report may contain only: app version, device model, Android version,
 * error type, stack trace, numbers-only memory snapshot, and the `phase`
 * field (one of 16 allow-listed values). Nothing else.
 *
 * Scrub-or-drop: [scrub] redacts every match, then re-scans; if ANY
 * user-data pattern is still present the result is null and the caller
 * MUST drop the report (never send it). A regex cannot recognise an
 * arbitrary playlist/channel name ("My Playlist") — that kind of text is
 * kept out AT THE SOURCE: report builders only ever put platform
 * exception types/messages and technical extras in a payload, never a
 * title, URL or file name. This scrubber is the second line of defence,
 * not the first.
 *
 * Allow-list: the app's own package (`com.aurumtv.app`) and its own hosts
 * (GitHub API, DoH providers, `example.com`, the crash-reporter worker
 * host once configured) stay readable — redacting them would only hide
 * which of our servers failed.
 */
object CrashScrubber {

    const val REDACTED = "[redacted]"

    /** The app's own package — never redacted. */
    const val OWN_PACKAGE = "com.aurumtv.app"

    /** Own hosts that stay readable in a report (never user data). */
    val OWN_HOSTS = setOf(
        "api.github.com",
        "github.com",
        "example.com",
        "dns.google",
        "cloudflare-dns.com",
        "one.one.one.one"
    )

    // Matches a full URL (any scheme) — the single most dangerous pattern.
    private val URL = Pattern.compile(
        "(?i)\\b(?:https?|rtsp|rtmp|ftp|file|content)://[^\\s\"'<>]+"
    )
    // MAC addresses in all 3 forms: AA:BB:CC:DD:EE:FF, AA-BB-..., AABBCCDDEEFF.
    private val MAC_COLON = Pattern.compile(
        "(?i)\\b(?:[0-9A-F]{2}:){5}[0-9A-F]{2}\\b"
    )
    private val MAC_DASH = Pattern.compile(
        "(?i)\\b(?:[0-9A-F]{2}-){5}[0-9A-F]{2}\\b"
    )
    private val MAC_BARE = Pattern.compile(
        "(?i)(?<![0-9A-F])[0-9A-F]{12}(?![0-9A-F])"
    )
    private val IPV4 = Pattern.compile(
        "\\b(?:(?:25[0-5]|2[0-4][0-9]|[01]?[0-9][0-9]?)\\.){3}" +
            "(?:25[0-5]|2[0-4][0-9]|[01]?[0-9][0-9]?)\\b"
    )
    private val IPV6 = Pattern.compile(
        "\\b(?:[0-9A-Fa-f]{0,4}:){2,7}[0-9A-Fa-f]{0,4}\\b"
    )
    // Absolute file paths (Unix + Windows) — a path can contain a user name.
    private val FILE_PATH = Pattern.compile(
        "(?i)(?:/[A-Za-z0-9_.-]+){2,}|[A-Za-z]:\\\\[^\\s\"'<>]+"
    )
    // Credential parameters and basic-auth in a URL.
    private val CREDENTIAL_PARAM = Pattern.compile(
        "(?i)([?&](?:password|passwd|pwd|token|auth|api[_-]?key|secret|mac|username|user)=)[^&\\s\"']*"
    )
    private val BASIC_AUTH = Pattern.compile(
        "(?i)(://)[^\\s\"'<>/:]+:[^\\s\"'<>@]+@"
    )
    // Playlist tokens and media file names.
    private val PLAYLIST_TOKEN = Pattern.compile(
        "(?i)[^\\s\"'<>]*\\.m3u8?\\b"
    )
    private val MEDIA_FILENAME = Pattern.compile(
        "(?i)[^\\s\"'<>]+\\.(?:mp4|mkv|avi|mp3|flac|ts|mov|webm|aac|opus)\\b"
    )
    // Bare domains (host-like tokens) — but NOT our own hosts (allow-list).
    private val BARE_DOMAIN = Pattern.compile(
        "(?i)\\b(?:[a-z0-9-]+\\.)+(?:com|net|org|io|tv|me|xyz|top|club|live|stream|m3u|cc)\\b"
    )
    private val EMAIL = Pattern.compile(
        "(?i)\\b[A-Z0-9._%+-]+@[A-Z0-9.-]+\\.[A-Z]{2,}\\b"
    )
    // Xtream-style path segments (provider paths that can carry credentials).
    private val XTREAM_PATH = Pattern.compile(
        "(?i)/(?:get\\.php|player_api\\.php|xmltv\\.php|live|movie|series)/[^\\s\"'<>]*"
    )
    // The parental code itself must never appear (defence in depth — the
    // code is never put in a payload, but a 4-digit code in a stack
    // argument would look like any other number, so this pattern only
    // fires on an explicit label).
    private val PARENTAL_LABEL = Pattern.compile(
        "(?i)(parental[_\\s-]?code|code[_\\s-]?parental)\\s*[:=]\\s*\\S+"
    )

    /** Patterns re-checked after redaction: if any still matches, drop. */
    private val RESIDUAL_CHECKS = listOf(URL, MAC_COLON, MAC_DASH, IPV4, EMAIL, XTREAM_PATH)

    /**
     * Scrubs [input]. Returns the clean text, or null when the text cannot
     * be cleaned (scrub-or-drop: the caller must drop the whole report).
     * Null input stays null. The app's own package name is preserved.
     */
    fun scrub(input: String?): String? {
        if (input == null) return null
        var out = input
        out = BASIC_AUTH.matcher(out).replaceAll("\$1$REDACTED@")
        out = CREDENTIAL_PARAM.matcher(out).replaceAll("\$1$REDACTED")
        out = PARENTAL_LABEL.matcher(out).replaceAll("\$1$REDACTED")
        out = URL.matcher(out).replaceAll(REDACTED)
        out = XTREAM_PATH.matcher(out).replaceAll(REDACTED)
        out = PLAYLIST_TOKEN.matcher(out).replaceAll(REDACTED)
        out = MEDIA_FILENAME.matcher(out).replaceAll(REDACTED)
        out = MAC_COLON.matcher(out).replaceAll(REDACTED)
        out = MAC_DASH.matcher(out).replaceAll(REDACTED)
        out = MAC_BARE.matcher(out).replaceAll(REDACTED)
        out = IPV6.matcher(out).replaceAll(REDACTED)
        out = IPV4.matcher(out).replaceAll(REDACTED)
        out = EMAIL.matcher(out).replaceAll(REDACTED)
        out = FILE_PATH.matcher(out).replaceAll(REDACTED)
        out = scrubBareDomains(out)
        // Re-scan: anything surviving means the report cannot be cleaned.
        for (pattern in RESIDUAL_CHECKS) {
            if (pattern.matcher(out).find()) return null
        }
        // The app's own package stays readable (allow-list); a bare domain
        // that survived above is already gone. Keep the text bounded.
        return out.take(8192)
    }

    /** Redacts bare domains except the allow-listed own hosts. */
    private fun scrubBareDomains(input: String): String {
        val matcher = BARE_DOMAIN.matcher(input)
        val sb = StringBuffer()
        while (matcher.find()) {
            val hit = matcher.group()
            if (OWN_HOSTS.any { hit.equals(it, ignoreCase = true) || hit.endsWith(".$it", ignoreCase = true) }) {
                matcher.appendReplacement(sb, hit)
            } else {
                matcher.appendReplacement(sb, REDACTED)
            }
        }
        matcher.appendTail(sb)
        return sb.toString()
    }

    /**
     * Scrubs a whole report payload (already-built JSON string).
     * Returns the clean JSON, or null when it cannot be cleaned — the
     * caller must drop the report. The app's own package name stays
     * readable (it is never a user-data pattern: the bare-domain rule
     * does not match it, and it is on the allow-list).
     */
    fun scrubReport(json: String?): String? {
        if (json == null) return null
        return scrub(json)
    }

    /** True when [text] contains any user-data pattern (adversarial check). */
    fun containsUserData(text: String?): Boolean {
        if (text.isNullOrEmpty()) return false
        return RESIDUAL_CHECKS.any { it.matcher(text).find() } ||
            MAC_BARE.matcher(text).find() ||
            IPV6.matcher(text).find() ||
            PLAYLIST_TOKEN.matcher(text).find() ||
            MEDIA_FILENAME.matcher(text).find()
    }
}
