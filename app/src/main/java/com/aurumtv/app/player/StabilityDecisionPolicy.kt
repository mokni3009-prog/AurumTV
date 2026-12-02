package com.aurumtv.app.player

/**
 * Pure policy for owner stability decisions that touch protocol
 * routing, scheduling and TV tunnelling. No URL is stored or logged;
 * only its scheme/extension shape is inspected.
 */
internal object StabilityDecisionPolicy {

    enum class Protocol {
        HTTP, RTSP, MMS, RTMP, SRT, WEBRTC, MOQ, HESP, OTHER,
    }

    fun protocolOf(url: String): Protocol {
        val scheme = url.trimStart().lowercase().substringBefore("://", "")
        return when (scheme) {
            "http", "https" -> Protocol.HTTP
            "rtsp", "rtsps" -> Protocol.RTSP
            "mms", "mmsh" -> Protocol.MMS
            "rtmp", "rtmps", "rtmpe", "rtmpt" -> Protocol.RTMP
            "srt" -> Protocol.SRT
            "webrtc", "whip", "whep" -> Protocol.WEBRTC
            "moq", "moqt" -> Protocol.MOQ
            "hesp" -> Protocol.HESP
            else -> Protocol.OTHER
        }
    }

    /**
     * Protocols ExoPlayer cannot be trusted to open first. VLC gets
     * the first attempt in AUTO; ExoPlayer remains the fallback and
     * pinned engine modes are never rerouted by the coordinator.
     * WebRTC is retained as a partial feature but is not attempted
     * direct in this build: ICE/STUN can reveal IP candidates, so it
     * waits for the owner's intermediary/VPN/proxy choice.
     * MoQ/HESP are honest attempts only — neither bundled engine
     * guarantees them, so failure must surface normally.
     */
    fun isVlcFirst(url: String): Boolean = when (protocolOf(url)) {
        Protocol.RTSP, Protocol.MMS, Protocol.RTMP, Protocol.SRT,
        Protocol.MOQ, Protocol.HESP -> true
        Protocol.WEBRTC, Protocol.HTTP, Protocol.OTHER -> false
    }

    /**
     * A manifest/container parse failure will not heal by reloading
     * the same bytes under the same interpretation. Stop L1 at once
     * so reinterpretation/engine switch happens promptly instead of
     * burning the first-frame deadline. Segment media parse errors
     * keep bounded L1 retry (a later segment may be valid).
     * dataType uses Media3 C.DATA_TYPE_* values (MEDIA = 1).
     */
    fun isTerminalLoadError(exceptionClass: String, dataType: Int): Boolean =
        exceptionClass == "UnrecognizedInputFormatException" ||
            exceptionClass == "PlaylistParserException" ||
            (exceptionClass == "ParserException" && dataType != 1)

    /**
     * Video tunnelling (decision 27) only on TV and only when it
     * cannot bypass the gain stage or selected subtitles. Audio
     * boost always wins (decision 2 / 2026-12-02 conflict ruling).
     */
    fun tunnellingAllowed(
        isTelevision: Boolean,
        gainPercent: Int,
        subtitlesSelected: Boolean,
    ): Boolean = isTelevision && gainPercent <= 100 && !subtitlesSelected

    /**
     * Dynamic/disjoint scheduling policy (decisions 31/32): keep the
     * live edge supplied first, then fill disjoint gaps only when
     * the buffer is healthy and the network is unmetered. This is a
     * policy input to load control, not a claim that Media3 exposes
     * a disjoint-stream scheduler.
     */
    fun disjointFillAllowed(
        bufferedMs: Long,
        metered: Boolean,
        lowMemory: Boolean,
    ): Boolean = bufferedMs >= 8_000L && !metered && !lowMemory

    /**
     * First-frame deadline: base 10 s live / 15 s VOD. Extend in
     * 5 s steps only while download/buffer/position progress was
     * observed recently, bounded at 20 s live / 30 s VOD so a slow
     * but progressing source is not killed and a dead one is not
     * waited on indefinitely.
     */
    fun firstFrameDeadlineMs(
        isLive: Boolean,
        elapsedMs: Long,
        lastProgressElapsedMs: Long,
    ): Long {
        val base = if (isLive) 10_000L else 15_000L
        val max = if (isLive) 20_000L else 30_000L
        if (elapsedMs < base) return base
        val progressing = lastProgressElapsedMs >= 0L &&
            elapsedMs - lastProgressElapsedMs <= 5_000L
        return if (progressing) minOf(max, elapsedMs + 5_000L) else elapsedMs
    }

    /** VVC/H.266 is never filtered out (decision 26). */
    fun isVvcMime(mimeType: String?): Boolean {
        val mime = mimeType?.lowercase().orEmpty()
        return mime == "video/vvc" || mime == "video/h266" ||
            mime.contains("vvc1") || mime.contains("h266")
    }
}
