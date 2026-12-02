package com.aurumtv.app.report

import android.content.Context
import kotlin.math.abs

/**
 * Image-quality audit monitor (specs 176-195, owner order
 * 2026-12-02). Classification is honest: native engine/device
 * behaviour is PARTIAL until phone proof. Final owner ruling:
 * libplacebo shaders, AI upscale, MEMC and two-mode LL-HLS use
 * native fallback only.
 * Reports carry generic spec ID/status/engine/time only.
 */
object ImageQualityMonitor {

    enum class AuditStatus { PRESENT, PARTIAL, MISSING, CONFLICTING }

    val AUDIT: Map<Int, AuditStatus> = mapOf(
        176 to AuditStatus.PARTIAL, // HDR capability: native + monitor
        177 to AuditStatus.PARTIAL, // HDR10+/DV metadata passthrough native
        178 to AuditStatus.PARTIAL, // DV P5/P7/P8 as HDR, no DV licence
        179 to AuditStatus.PARTIAL, // frame-rate matching display mode
        180 to AuditStatus.PARTIAL, // HDR->SDR native tone mapping
        181 to AuditStatus.PARTIAL, // deinterlace VLC yadif, Exo native
        182 to AuditStatus.PARTIAL, // maximum quality forced highest
        183 to AuditStatus.PARTIAL, // HLG passthrough native
        184 to AuditStatus.PARTIAL, // HDMI mode switch, QMS device dependent
        185 to AuditStatus.PARTIAL, // native scaling, no Lanczos claim
        186 to AuditStatus.PARTIAL, // libplacebo: native fallback only
        187 to AuditStatus.PARTIAL, // GPU SurfaceView path
        188 to AuditStatus.PARTIAL, // 10-bit native, debanding not explicit
        189 to AuditStatus.PARTIAL, // black level / colour space native
        190 to AuditStatus.PARTIAL, // per-title ladder/VMAF server-side
        191 to AuditStatus.PARTIAL, // AV1 film grain decoder native
        192 to AuditStatus.PARTIAL, // LL-HLS: native fallback only
        193 to AuditStatus.PARTIAL, // adaptive tone mapping device dependent
        194 to AuditStatus.PARTIAL, // AI upscale: native fallback only
        195 to AuditStatus.PARTIAL, // MEMC: native fallback only
    )

    private val reported = HashSet<String>()

    /** Generic format signal; no title/URL/name ever leaves. */
    @Synchronized
    fun onVideoFormat(
        context: Context,
        engine: String,
        width: Int,
        height: Int,
        frameRate: Float,
        colorTransfer: Int,
    ) {
        val hdr = colorTransfer in setOf(6, 7) // ST2084 / HLG transfer
        // A valid decoded format is proof of life, not an error.
        if (width > 0 && height > 0) return
        val fingerprint = "$engine|$width|$height|${frameRate.toInt()}|$hdr"
        if (!reported.add(fingerprint)) return
        ErrorReporter.reportTechnical(
            context, ErrorReporter.TYPE_PLAYBACK_ERROR,
            "playback", "image-quality-format",
            mapOf(
                "featureId" to "quality-01",
                "engine" to engine,
                "width" to width.toString(),
                "height" to height.toString(),
                "frameRate" to frameRate.toInt().toString(),
                "hdrTransfer" to hdr.toString(),
                "eventTimeMs" to System.currentTimeMillis().toString(),
            ),
            attachScreenshot = false,
        )
    }

    data class DisplayModeChoice(
        val width: Int,
        val height: Int,
        val refreshRate: Float,
    )

    /**
     * Frame-rate matching choice: same resolution first, then the
     * refresh rate closest to an integer multiple of stream fps.
     * AURUM TV is force-landscape: only landscape modes are ever
     * chosen (a portrait mode such as 720x1600 must never win over
     * its 1600x720 landscape twin); -1 when no landscape mode exists.
     */
    fun chooseDisplayModeIndex(
        modes: List<DisplayModeChoice>,
        currentWidth: Int,
        currentHeight: Int,
        streamFrameRate: Float,
    ): Int {
        if (modes.isEmpty() || streamFrameRate <= 0f) return -1
        val targetWidth = maxOf(currentWidth, currentHeight)
        val targetHeight = minOf(currentWidth, currentHeight)
        return modes.indices
            .filter { modes[it].width > modes[it].height }
            .minByOrNull { index ->
                val mode = modes[index]
                val resolutionPenalty =
                    if (mode.width == targetWidth && mode.height == targetHeight) {
                        0f
                    } else {
                        1_000f + abs(mode.width - targetWidth) / 100f
                    }
                val multiple = maxOf(1f, kotlin.math.round(mode.refreshRate / streamFrameRate))
                resolutionPenalty + abs(mode.refreshRate - streamFrameRate * multiple)
            } ?: -1
    }

    /**
     * Full HD rendering mode: exact 1920x1080 first (highest
     * refresh), else the largest landscape mode at or below Full HD
     * area, else the smallest landscape mode above it. Portrait
     * modes are never chosen; -1 when no landscape mode exists.
     */
    fun chooseFullHdModeIndex(modes: List<DisplayModeChoice>): Int {
        val landscape = modes.indices.filter { modes[it].width > modes[it].height }
        if (landscape.isEmpty()) return -1
        val exact = landscape.filter {
            modes[it].width == 1920 && modes[it].height == 1080
        }
        if (exact.isNotEmpty()) {
            return exact.maxByOrNull { modes[it].refreshRate } ?: -1
        }
        val targetArea = 1920L * 1080L
        fun area(index: Int): Long =
            modes[index].width.toLong() * modes[index].height
        val atOrBelow = landscape.filter { area(it) <= targetArea }
        return if (atOrBelow.isNotEmpty()) {
            atOrBelow.maxWithOrNull(
                compareBy({ area(it) }, { modes[it].refreshRate }),
            ) ?: -1
        } else {
            landscape.minByOrNull { area(it) } ?: -1
        }
    }
}
