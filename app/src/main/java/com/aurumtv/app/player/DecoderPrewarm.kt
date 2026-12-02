package com.aurumtv.app.player

import android.media.MediaCodecList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Decoder pre-warming (decision 30): enumerate decoder capabilities
 * once in the background so the first playback does not pay the
 * MediaCodecList scan. No user stream is opened, no codec instance
 * is held, and no content identity is read. VVC/H.266 is included
 * in the probe because its exclusion was rejected (decision 26).
 */
object DecoderPrewarm {

    private val started = AtomicBoolean(false)
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "aurum-decoder-prewarm").apply { isDaemon = true }
    }

    @Volatile
    var supportedVideoMimes: Set<String> = emptySet()
        private set

    @Volatile
    var completed: Boolean = false
        private set

    fun start() {
        if (!started.compareAndSet(false, true)) return
        executor.execute {
            try {
                val wanted = setOf(
                    "video/avc",
                    "video/hevc",
                    "video/av01",
                    "video/vvc",
                    "video/h266",
                    "video/x-vnd.on2.vp9",
                )
                val found = mutableSetOf<String>()
                for (info in MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos) {
                    if (info.isEncoder) continue
                    for (type in info.supportedTypes) {
                        val mime = type.lowercase()
                        if (mime in wanted) found += mime
                    }
                }
                supportedVideoMimes = found
            } catch (_: Throwable) {
                supportedVideoMimes = emptySet()
            } finally {
                completed = true
            }
        }
    }

    fun supportsVvc(): Boolean =
        "video/vvc" in supportedVideoMimes || "video/h266" in supportedVideoMimes
}
