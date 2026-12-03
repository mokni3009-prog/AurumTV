package com.aurumtv.app.data

/**
 * Per-playlist options (owner 2026-12-02): User-Agent and stream
 * format chosen from the playlist itself. Defaults: VLC User-Agent
 * and m3u8 stream format (owner 2026-12-03 — every player takes
 * m3u8 links from the server automatically where the format is
 * selectable). Values stay on device; never logged or reported.
 */
object PlaylistOptions {
    val FORMAT_OPTIONS = listOf("asis", "m3u8", "ts")

    const val DEFAULT_FORMAT = "m3u8"

    fun normalizeFormat(value: String?): String =
        if (value in FORMAT_OPTIONS) value!! else DEFAULT_FORMAT

    fun effectiveUserAgent(custom: String?): String =
        custom?.trim()?.takeIf { it.isNotEmpty() }
            ?: com.aurumtv.app.VlcUserAgent.value

    /**
     * Apply the playlist's stream format. "asis" returns the link
     * verbatim. m3u8/ts rewrite an existing output= parameter, else
     * swap a trailing .ts/.m3u8 extension; anything else is left
     * exactly as-is (no port imposed, nothing added).
     */
    fun applyFormat(url: String, format: String?): String {
        val f = normalizeFormat(format)
        if (f == "asis") return url
        val output = Regex("([?&]output=)[^&#]*")
        if (output.containsMatchIn(url)) {
            return output.replace(url) { it.groupValues[1] + f }
        }
        val ext = Regex("""\.(ts|m3u8)(?=[?#]|$)""", RegexOption.IGNORE_CASE)
        if (ext.containsMatchIn(url)) {
            return ext.replace(url, ".$f")
        }
        return url
    }
}
