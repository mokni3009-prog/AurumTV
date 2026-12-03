package com.aurumtv.app.player

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import java.nio.ByteBuffer
import java.util.ArrayDeque

/**
 * Frame-aligned PCM delay for ExoPlayer audio sync.
 *
 * Positive delay prepends silence and holds the same amount of real
 * audio in a FIFO. Negative delay drops that amount from the start of
 * each flushed stream, so audio starts ahead. The setting is limited
 * to ±500 ms, bounding the FIFO. Unknown/non-PCM formats stay inactive
 * rather than guessing a frame size.
 */
class AudioDelayProcessor(
    private val delayMsProvider: () -> Int,
) : BaseAudioProcessor() {

    private val queue = ArrayDeque<ByteArray>()
    private var queuedBytes = 0
    private var dropBytesRemaining = 0
    private var bytesPerFrame = 0

    override fun onConfigure(
        inputAudioFormat: AudioProcessor.AudioFormat,
    ): AudioProcessor.AudioFormat {
        // Zero delay (the default) must be a true bypass: an active
        // processor in the sink chain is a pre-load failure point
        // for every channel (field 2026-12-03).
        if (delayMsProvider().coerceIn(-500, 500) == 0) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        val bytesPerSample = when (inputAudioFormat.encoding) {
            C.ENCODING_PCM_8BIT -> 1
            C.ENCODING_PCM_16BIT -> 2
            C.ENCODING_PCM_24BIT -> 3
            C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT -> 4
            else -> return AudioProcessor.AudioFormat.NOT_SET
        }
        if (inputAudioFormat.sampleRate <= 0 ||
            inputAudioFormat.channelCount <= 0
        ) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        bytesPerFrame = bytesPerSample * inputAudioFormat.channelCount
        resetDelay(inputAudioFormat)
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val inputSize = inputBuffer.remaining()
        if (inputSize == 0) return
        val input = ByteArray(inputSize)
        inputBuffer.get(input)

        var offset = 0
        if (dropBytesRemaining > 0) {
            val dropped = minOf(dropBytesRemaining, input.size)
            dropBytesRemaining -= dropped
            offset = dropped
        }
        if (offset < input.size) {
            val kept = input.copyOfRange(offset, input.size)
            queue.addLast(kept)
            queuedBytes += kept.size
        }

        // Emit the same byte count received, frame-aligned. For a
        // positive delay the initial silence is already queued; for a
        // negative delay the queue simply has fewer bytes at first.
        val outputSize = minOf(
            inputSize - inputSize % bytesPerFrame,
            queuedBytes - queuedBytes % bytesPerFrame,
        )
        val output = replaceOutputBuffer(outputSize)
        var remaining = outputSize
        while (remaining > 0) {
            val head = queue.peekFirst() ?: break
            val take = minOf(remaining, head.size)
            output.put(head, 0, take)
            if (take == head.size) {
                queue.removeFirst()
            } else {
                queue.removeFirst()
                queue.addFirst(head.copyOfRange(take, head.size))
            }
            queuedBytes -= take
            remaining -= take
        }
        output.flip()
    }

    override fun onQueueEndOfStream() {
        if (bytesPerFrame <= 0) {
            replaceOutputBuffer(0).flip()
            return
        }
        val outputSize = queuedBytes - queuedBytes % bytesPerFrame
        val output = replaceOutputBuffer(outputSize)
        var remaining = outputSize
        while (remaining > 0) {
            val head = queue.pollFirst() ?: break
            val take = minOf(remaining, head.size)
            output.put(head, 0, take)
            queuedBytes -= take
            remaining -= take
        }
        output.flip()
    }

    override fun onFlush(streamMetadata: AudioProcessor.StreamMetadata) {
        resetDelay(inputAudioFormat)
    }

    override fun onReset() {
        queue.clear()
        queuedBytes = 0
        dropBytesRemaining = 0
        bytesPerFrame = 0
    }

    private fun resetDelay(format: AudioProcessor.AudioFormat) {
        queue.clear()
        queuedBytes = 0
        dropBytesRemaining = 0
        if (bytesPerFrame <= 0 || format.sampleRate <= 0) return
        val delayMs = delayMsProvider().coerceIn(-500, 500)
        val frames = format.sampleRate.toLong() * kotlin.math.abs(delayMs) / 1_000L
        val bytes = (frames * bytesPerFrame).toInt()
        if (delayMs > 0 && bytes > 0) {
            queue.addLast(ByteArray(bytes))
            queuedBytes = bytes
        } else if (delayMs < 0) {
            dropBytesRemaining = bytes
        }
    }
}
