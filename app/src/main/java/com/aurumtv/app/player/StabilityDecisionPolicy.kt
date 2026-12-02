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
        isTerminalLoadError(exceptionClass, dataType, PlaybackMimeKind.HLS)

    /**
     * Progressive (UNKNOWN) container parse failure is deterministic:
     * re-opening the same live endpoint three more times only burns
     * provider connections (field: ParserException count=4, no frame).
     * HLS/DASH media-segment parse errors keep bounded L1 retry.
     */
    fun isTerminalLoadError(
        exceptionClass: String,
        dataType: Int,
        mimeKind: PlaybackMimeKind,
    ): Boolean =
        exceptionClass == "UnrecognizedInputFormatException" ||
            exceptionClass == "PlaylistParserException" ||
            (exceptionClass == "ParserException" &&
                (dataType != 1 || mimeKind == PlaybackMimeKind.UNKNOWN))

    /**
     * Decoder-rendition cap decision. A cap only helps an adaptive
     * (HLS/DASH) stream whose known size exceeds the cap; on a
     * progressive single-rendition container or with unknown format
     * (codec unknown, 0x0) it is a no-op that costs a re-open.
     * Returns the (width,height) cap or null for no fallback retry.
     */
    fun decoderFallbackCap(
        mimeKind: PlaybackMimeKind,
        width: Int,
        height: Int,
        step: Int,
    ): Pair<Int, Int>? {
        if (mimeKind == PlaybackMimeKind.UNKNOWN) return null
        if (width <= 0 || height <= 0) return null
        val cap = when (step) {
            0 -> 1920 to 1080
            1 -> 1280 to 720
            else -> return null
        }
        return if (width > cap.first || height > cap.second) cap else null
    }

    enum class VlcLiveEof { RECOVER_ONCE, SOURCE_DEAD, ENDED }

    /** Live EOF: one in-engine recovery (mirror EXO clean-EOF), then dead. */
    fun vlcLiveEof(isLive: Boolean, eofRecoveries: Int): VlcLiveEof = when {
        !isLive -> VlcLiveEof.ENDED
        eofRecoveries < 1 -> VlcLiveEof.RECOVER_ONCE
        else -> VlcLiveEof.SOURCE_DEAD
    }

    /** Full attempt chain for giveup reporting: "EXO:Decoder>VLC:SourceDead". */
    fun formatGiveUpChain(attempts: List<Pair<String, String>>): String =
        attempts.joinToString(">") { (engine, error) -> "$engine:$error" }
            .ifEmpty { "none" }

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
