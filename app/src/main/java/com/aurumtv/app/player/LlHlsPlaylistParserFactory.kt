package com.aurumtv.app.player

import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.hls.playlist.DefaultHlsPlaylistParserFactory
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParserFactory
import androidx.media3.exoplayer.upstream.ParsingLoadable
import java.io.ByteArrayInputStream
import java.io.InputStream
import com.aurumtv.app.report.LiveStabilityProbe

/**
 * Owner LL-HLS decisions (2026-12-02): blocking playlist reload YES,
 * delta playlist updates YES, partial segments NO.
 *
 * Media3 supports blocking reload + delta updates natively when the
 * server advertises them in EXT-X-SERVER-CONTROL (CAN-BLOCK-RELOAD /
 * CAN-SKIP-UNTIL); a server that does not advertise them simply gets
 * normal playlist reloads — the required fallback. There is no
 * Media3 switch to refuse partial segments, so this parser factory
 * strips EXT-X-PART / EXT-X-PART-INF / non-key EXT-X-PRELOAD-HINT
 * (and the PART-HOLD-BACK attribute) before Media3 parses, while
 * keeping SERVER-CONTROL, EXT-X-SKIP and the owner-approved
 * EXT-X-PRELOAD-HINT:TYPE=KEY key prefetch hint intact.
 */
@UnstableApi
class LlHlsPlaylistParserFactory : HlsPlaylistParserFactory {

    private val delegate = DefaultHlsPlaylistParserFactory()

    override fun createPlaylistParser(): ParsingLoadable.Parser<HlsPlaylist> =
        FilteringParser(delegate.createPlaylistParser())

    override fun createPlaylistParser(
        multivariantPlaylist: HlsMultivariantPlaylist,
        previousMediaPlaylist: HlsMediaPlaylist?,
    ): ParsingLoadable.Parser<HlsPlaylist> =
        FilteringParser(
            delegate.createPlaylistParser(multivariantPlaylist, previousMediaPlaylist),
        )

    private class FilteringParser(
        private val delegate: ParsingLoadable.Parser<HlsPlaylist>,
    ) : ParsingLoadable.Parser<HlsPlaylist> {
        override fun parse(uri: Uri, inputStream: InputStream): HlsPlaylist {
            // Bounded read + prefix fail-fast: a misrouted live TS
            // body never EOFs, so an unbounded readBytes() buffers
            // forever and reinterpretation never starts inside the
            // first-frame deadline (field 2026-12-02).
            val bytes = readBounded(inputStream, MAX_PLAYLIST_BYTES)
            val text = bytes.toString(Charsets.UTF_8)
            if (!isHlsPlaylistText(text)) {
                throw androidx.media3.common.ParserException
                    .createForMalformedManifest("not an HLS playlist", null)
            }
            val filtered = filterLlHlsPlaylist(text)
            // Generic tag-shape monitoring only; no playlist content,
            // URI or name is reported.
            runCatching {
                LiveStabilityProbe.onHlsFeatures(
                    com.aurumtv.app.report.ErrorReporter.appContext()
                        ?: return@runCatching,
                    StabilityMissingPolicy.detectHlsFeatures(text),
                    "EXO",
                )
            }
            return delegate.parse(
                uri,
                ByteArrayInputStream(filtered.toByteArray(Charsets.UTF_8)),
            )
        }
    }

    companion object {
        const val MAX_PLAYLIST_BYTES: Int = 2 * 1024 * 1024

        /** Read at most [maxBytes]; a longer body is not a playlist. */
        fun readBounded(input: InputStream, maxBytes: Int): ByteArray {
            val buffer = ByteArray(maxBytes + 1)
            var total = 0
            while (total < buffer.size) {
                val read = input.read(buffer, total, buffer.size - total)
                if (read < 0) break
                total += read
                // Fail fast once the prefix proves non-playlist, so a
                // flowing binary body is abandoned in milliseconds.
                if (total >= 64 &&
                    !isHlsPlaylistText(
                        String(buffer, 0, total, Charsets.UTF_8),
                    )
                ) {
                    return buffer.copyOf(total)
                }
            }
            return buffer.copyOf(total)
        }

        /** HLS playlists start with #EXTM3U (BOM/blank lines allowed). */
        fun isHlsPlaylistText(text: String): Boolean =
            text.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
                .startsWith("#EXTM3U")

        /** Pure filter, unit-tested. Keeps blocking/delta, drops parts. */
        fun filterLlHlsPlaylist(text: String): String =
            text.lineSequence()
                .filterNot { line ->
                    val trimmed = line.trimStart()
                    trimmed.startsWith("#EXT-X-PART:") ||
                        trimmed.startsWith("#EXT-X-PART-INF:") ||
                        (trimmed.startsWith("#EXT-X-PRELOAD-HINT:") &&
                            !Regex("""TYPE=KEY\b""").containsMatchIn(trimmed))
                }
                .map { line ->
                    if (line.trimStart().startsWith("#EXT-X-SERVER-CONTROL:")) {
                        line.replace(Regex(""",?PART-HOLD-BACK=[^,]*"""), "")
                            .replace("#EXT-X-SERVER-CONTROL:,", "#EXT-X-SERVER-CONTROL:")
                    } else {
                        line
                    }
                }
                .joinToString("\n")
    }
}
