package com.aurumtv.app.player

import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.BaseAudioProcessor
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.tanh

/**
 * Gain stage for the ExoPlayer path — Route A of `android-volume-boost` §5.
 *
 * Applies the 100–200% internal boost (linear gain 1.0–2.0, i.e. +0–6 dB)
 * to PCM samples inside the Media3 audio chain, with the skill's knee
 * limiter (linear below 0.9 full-scale, tanh rounding above it) so the
 * output never hard-clips.
 *
 * THE DEFECT THIS FILE MUST NEVER REPEAT (found by a cloud test of the
 * deleted scaffold): the old `GainAudioProcessor.queueInput` crashed
 * ExoPlayer with `IllegalArgumentException` at `ByteBuffer.put`. That
 * happens when code writes past the output buffer's limit, or puts the
 * shared empty buffer into itself. Every guard below exists to make that
 * crash structurally impossible:
 *
 * 1. EMPTY INPUT — `queueInput` returns immediately when the input has zero
 *    remaining bytes. The shared empty buffer is never put anywhere, and
 *    `replaceOutputBuffer(0)` is never even asked for.
 * 2. CAPACITY — the output buffer always comes from `replaceOutputBuffer(n)`,
 *    which guarantees capacity >= n. We write exactly `wholeBytes` bytes and
 *    never more; we never call `put(ByteBuffer)` on an unbounded source.
 * 3. LIMITS — only whole frames are processed (`wholeBytes` is rounded down
 *    to a multiple of the frame size). A trailing partial frame is dropped
 *    instead of reading past the input limit. The input position is advanced
 *    by exactly the number of bytes consumed, never to `limit()` blindly.
 * 4. END OF STREAM — this processor holds no pending output, so the default
 *    `BaseAudioProcessor.queueEndOfStream()` handling applies: nothing to
 *    flush, nothing to put. EOS never reaches `queueInput` as data.
 * 5. ENCODINGS — 16/24/32-bit PCM and float are processed; any other
 *    encoding makes `onConfigure` return `AudioFormat.NOT_SET`, so the
 *    processor stays inactive and audio passes through untouched instead of
 *    being misread as PCM (the v1.0.16 M13 lesson: 24/32-bit used to pass
 *    through un-boosted while the slider showed 200%).
 * 6. CLAMPING — every sample is clamped to its format range after gain +
 *    limiter, with 32-bit conversion done through Long so a float
 *    out-of-range value can never wrap to `Int.MIN_VALUE` via `toInt()`.
 *
 * Wiring rules from the skill (§3 H1/H2), enforced in [ExoEngine]:
 * every player build path uses the custom renderers factory that installs
 * this processor, and audio offload stays disabled, so PCM always flows
 * through this chain. A player built without this stage must never be
 * offered a boost above 100%.
 */
class GainAudioProcessor : BaseAudioProcessor() {

    /** Linear gain: 1.0 at 100%, 2.0 at 200%. Read on every buffer. */
    @Volatile
    var gain: Float = 1f

    /**
     * Debug-only RMS meter (measurement method A, skill §4.1). Off by
     * default; enable only in debug builds on a real device to prove the
     * boost (+6 dB at 200% vs 100% on a quiet test tone). Logs contain dB
     * numbers only — never user data.
     */
    @Volatile
    var debugRmsEnabled: Boolean = false

    @Volatile
    var lastInputRmsDb: Float = Float.NaN
        private set

    @Volatile
    var lastOutputRmsDb: Float = Float.NaN
        private set

    private var debugSumSqIn = 0.0
    private var debugSumSqOut = 0.0
    private var debugSampleCount = 0L

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        return when (inputAudioFormat.encoding) {
            C.ENCODING_PCM_16BIT,
            C.ENCODING_PCM_24BIT,
            C.ENCODING_PCM_32BIT,
            C.ENCODING_PCM_FLOAT -> inputAudioFormat
            // Unsupported encoding: stay inactive, pass audio through untouched.
            else -> AudioFormat.NOT_SET
        }
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val startPosition = inputBuffer.position()
        val limit = inputBuffer.limit()
        val size = limit - startPosition
        // Guard 1 — empty input (including EOS-only buffers): nothing to copy.
        if (size == 0) return

        val format = inputAudioFormat
        val bytesPerSample = bytesPerSample(format.encoding)
        // Guard: a misconfigured format must never reach the sample loop.
        if (bytesPerSample <= 0 || format.channelCount <= 0) {
            inputBuffer.position(limit)
            return
        }
        val frameSize = bytesPerSample * format.channelCount
        // Guard 3 — whole frames only; drop a trailing partial frame.
        val wholeBytes = size - (size % frameSize)
        if (wholeBytes == 0) {
            inputBuffer.position(limit)
            return
        }

        // Media3 PCM is little-endian (native order). Pin the order
        // explicitly so the sample math below can never misread a buffer.
        inputBuffer.order(java.nio.ByteOrder.LITTLE_ENDIAN)
        // Guard 2 — replaceOutputBuffer guarantees capacity >= wholeBytes,
        // so the writes below can never exceed the output limit.
        val outputBuffer = replaceOutputBuffer(wholeBytes)
        outputBuffer.order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val g = gain
        val measure = debugRmsEnabled
        var sumSqIn = 0.0
        var sumSqOut = 0.0
        var samples = 0L

        when (format.encoding) {
            C.ENCODING_PCM_16BIT -> {
                val frames = wholeBytes / frameSize
                repeat(frames * format.channelCount) {
                    val s = inputBuffer.short
                    val x = s / 32768f
                    val y = applyGainAndLimit(x, g)
                    outputBuffer.putShort(
                        (y * 32767f).toInt().coerceIn(-32768, 32767).toShort(),
                    )
                    if (measure) {
                        sumSqIn += x * x
                        sumSqOut += y * y
                        samples++
                    }
                }
            }
            C.ENCODING_PCM_24BIT -> {
                val frames = wholeBytes / frameSize
                repeat(frames * format.channelCount) {
                    val b0 = inputBuffer.get().toInt() and 0xFF
                    val b1 = inputBuffer.get().toInt() and 0xFF
                    val b2 = inputBuffer.get().toInt() and 0xFF
                    val raw = b0 or (b1 shl 8) or (b2 shl 16)
                    val signed = if (raw and 0x800000 != 0) raw - 0x1000000 else raw
                    val x = signed / 8388608f
                    val y = applyGainAndLimit(x, g)
                    val v = (y * 8388607f).toInt().coerceIn(-8388608, 8388607)
                    outputBuffer.put((v and 0xFF).toByte())
                    outputBuffer.put((v shr 8 and 0xFF).toByte())
                    outputBuffer.put((v shr 16 and 0xFF).toByte())
                    if (measure) {
                        sumSqIn += x * x
                        sumSqOut += y * y
                        samples++
                    }
                }
            }
            C.ENCODING_PCM_32BIT -> {
                val frames = wholeBytes / frameSize
                repeat(frames * format.channelCount) {
                    val s = inputBuffer.int
                    val x = s / 2147483648f
                    val y = applyGainAndLimit(x, g)
                    // Guard 6 — via Long: a float >= 2^31 must never wrap.
                    val v = (y.toDouble() * 2147483647.0).toLong()
                        .coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong())
                        .toInt()
                    outputBuffer.putInt(v)
                    if (measure) {
                        sumSqIn += x * x
                        sumSqOut += y * y
                        samples++
                    }
                }
            }
            C.ENCODING_PCM_FLOAT -> {
                val frames = wholeBytes / frameSize
                repeat(frames * format.channelCount) {
                    val x = inputBuffer.float
                    val y = applyGainAndLimit(x, g)
                    outputBuffer.putFloat(y)
                    if (measure) {
                        sumSqIn += x * x
                        sumSqOut += y * y
                        samples++
                    }
                }
            }
            else -> {
                // Unreachable: onConfigure rejected other encodings. Drop
                // rather than misread the bytes as PCM. flip() with
                // position 0 yields an empty output — the sink reads nothing.
                inputBuffer.position(startPosition + wholeBytes)
                outputBuffer.flip()
                return
            }
        }

        // Advance the input by exactly the bytes consumed — never past limit.
        inputBuffer.position(startPosition + wholeBytes)
        outputBuffer.flip()

        if (measure && samples > 0) {
            debugSumSqIn += sumSqIn
            debugSumSqOut += sumSqOut
            debugSampleCount += samples
            maybeReportRms()
        }
    }

    override fun onFlush() {
        debugSumSqIn = 0.0
        debugSumSqOut = 0.0
        debugSampleCount = 0L
    }

    override fun onReset() {
        onFlush()
    }

    private fun bytesPerSample(encoding: Int): Int = when (encoding) {
        C.ENCODING_PCM_16BIT -> 2
        C.ENCODING_PCM_24BIT -> 3
        C.ENCODING_PCM_32BIT -> 4
        C.ENCODING_PCM_FLOAT -> 4
        else -> 0
    }

    /**
     * Gain + knee limiter (skill §2.1): everything below 0.9 full-scale
     * passes linearly, so a 200% boost is a real +6 dB on the bulk of the
     * signal; only the excess above 0.9 is rounded off with tanh, so the
     * output never hard-clips. Result is always in [-1, 1].
     */
    private fun applyGainAndLimit(x: Float, g: Float): Float {
        var y = x * g
        val ax = abs(y)
        if (ax > 0.9f) {
            val sign = if (y < 0f) -1f else 1f
            y = sign * (0.9f + 0.1f * tanh((ax - 0.9f) / 0.1f))
        }
        return y.coerceIn(-1f, 1f)
    }

    private fun maybeReportRms() {
        // Report roughly once per second of audio (48 kHz stereo ≈ 96k samples).
        if (debugSampleCount < 96_000) return
        val n = debugSampleCount.toDouble()
        lastInputRmsDb = (10 * kotlin.math.log10((debugSumSqIn / n).coerceAtLeast(1e-12))).toFloat()
        lastOutputRmsDb = (10 * kotlin.math.log10((debugSumSqOut / n).coerceAtLeast(1e-12))).toFloat()
        Log.d(TAG, "gain=$gain inputRms=${"%.1f".format(lastInputRmsDb)} dB " +
            "outputRms=${"%.1f".format(lastOutputRmsDb)} dB")
        debugSumSqIn = 0.0
        debugSumSqOut = 0.0
        debugSampleCount = 0L
    }

    companion object {
        private const val TAG = "GainAudioProcessor"
    }
}
