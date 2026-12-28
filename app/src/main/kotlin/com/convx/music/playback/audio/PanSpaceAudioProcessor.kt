/**
 * Convx Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.convx.music.playback.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Runs [PanSpaceEngine] inside ExoPlayer's PCM processor pipeline: each mode moves the music
 * around the listener's head.
 *
 * Like the widen and EQ processors it rewrites samples, so the service forces it off while
 * Bit Perfect is on. Formats other than 16-bit stereo bypass it without failing playback.
 */
@UnstableApi
class PanSpaceAudioProcessor : BaseAudioProcessor() {

    @Volatile
    var mode: PanSpaceMode = PanSpaceMode.OFF

    @Volatile
    var amount: Float = 0f

    @Volatile
    var rateHz: Float = PanSpaceEngine.DEFAULT_RATE_HZ

    @Volatile
    var reverbEnabled: Boolean = false

    private val engine = PanSpaceEngine()
    private var samples = ShortArray(0)
    private var borrowedOutput = AudioProcessor.EMPTY_BUFFER

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT ||
            inputAudioFormat.channelCount != 2 || inputAudioFormat.sampleRate <= 0
        ) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        return inputAudioFormat
    }

    override fun onFlush() {
        engine.reset()
        borrowedOutput = AudioProcessor.EMPTY_BUFFER
    }

    override fun onReset() {
        engine.reset()
        samples = ShortArray(0)
        borrowedOutput = AudioProcessor.EMPTY_BUFFER
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val byteCount = inputBuffer.remaining()
        if (byteCount == 0) return
        borrowedOutput = AudioProcessor.EMPTY_BUFFER

        engine.mode = mode
        engine.amount = amount
        engine.rateHz = rateHz
        engine.reverbEnabled = reverbEnabled
        if (!engine.isAudible() || inputAudioFormat.encoding != C.ENCODING_PCM_16BIT ||
            inputAudioFormat.channelCount != 2 || inputAudioFormat.sampleRate <= 0
        ) {
            engine.reset()
            borrowedOutput = inputBuffer.slice().order(ByteOrder.nativeOrder())
            inputBuffer.position(inputBuffer.limit())
            return
        }

        val outputBuffer = replaceOutputBuffer(byteCount).order(ByteOrder.nativeOrder())
        val frameCount = byteCount / BYTES_PER_FRAME
        val sampleCount = frameCount * CHANNELS
        if (samples.size < sampleCount) samples = ShortArray(sampleCount)
        inputBuffer.order(ByteOrder.nativeOrder())
        repeat(sampleCount) { samples[it] = inputBuffer.short }

        engine.process(samples, frameCount, inputAudioFormat.sampleRate)

        repeat(sampleCount) { outputBuffer.putShort(samples[it]) }
        outputBuffer.put(inputBuffer)
        outputBuffer.flip()
    }

    override fun getOutput(): ByteBuffer {
        val processed = super.getOutput()
        val borrowed = borrowedOutput
        borrowedOutput = AudioProcessor.EMPTY_BUFFER
        return if (borrowed.hasRemaining()) borrowed else processed
    }

    override fun isEnded(): Boolean = super.isEnded() && !borrowedOutput.hasRemaining()

    private companion object {
        const val BYTES_PER_FRAME = 4
        const val CHANNELS = 2
    }
}
