/*
 * Convx Project
 * Licensed under GPL-3.0
 */
package com.convx.music.playback.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin

/**
 * Automatic stereo sweep, not a head-tracked or HRTF spatial renderer.
 * Supports stereo PCM16. A fresh instance is required per playback stream.
 */
@UnstableApi
class OrbitAudioProcessor : BaseAudioProcessor() {

    data class Settings(
        val enabled: Boolean = false,
        val speedHz: Float = 0.10f,
        val depth: Float = 0.65f,
    )

    @Volatile
    var settings = Settings()

    private var phase = 0.0
    private var amount = 0.0
    private var speed = 0.10
    private var smoothing = 0.0

    override fun onConfigure(
        inputAudioFormat: AudioProcessor.AudioFormat,
    ): AudioProcessor.AudioFormat {
        return if (
            inputAudioFormat.encoding == C.ENCODING_PCM_16BIT &&
            inputAudioFormat.channelCount == 2 &&
            inputAudioFormat.sampleRate > 0
        ) inputAudioFormat else AudioProcessor.AudioFormat.NOT_SET
    }

    override fun onFlush() {
        phase = 0.0
        amount = 0.0
        speed = 0.10
        smoothing = if (inputAudioFormat.sampleRate > 0) {
            1.0 - exp(-1.0 / (0.05 * inputAudioFormat.sampleRate))
        } else {
            1.0
        }
    }

    override fun onReset() {
        phase = 0.0
        amount = 0.0
        speed = 0.10
        smoothing = 0.0
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val size = inputBuffer.remaining()
        if (size == 0) return

        val output = replaceOutputBuffer(size)
        val current = settings
        val targetAmount = if (current.enabled) {
            current.depth.takeIf { it.isFinite() }
                ?.coerceIn(0f, 1f)?.toDouble() ?: 0.0
        } else 0.0
        val targetSpeed = current.speedHz.takeIf { it.isFinite() }
            ?.coerceIn(0.02f, 0.50f)?.toDouble() ?: 0.10

        if (targetAmount == 0.0 && amount < 0.000001) {
            amount = 0.0
            output.put(inputBuffer)
            output.flip()
            return
        }

        inputBuffer.order(ByteOrder.nativeOrder())
        output.order(ByteOrder.nativeOrder())
        val phaseScale = 2.0 * PI / inputAudioFormat.sampleRate

        while (inputBuffer.remaining() >= 4) {
            val left = inputBuffer.short.toDouble()
            val right = inputBuffer.short.toDouble()

            amount += smoothing * (targetAmount - amount)
            speed += smoothing * (targetSpeed - speed)

            val pan = sin(phase) * amount
            val travel = abs(pan)

            // Convex channel blends: no added peak gain.
            // At zero depth, the original stereo samples are preserved.
            val outLeft: Double
            val outRight: Double
            if (pan >= 0.0) {
                outLeft = left * (1.0 - travel)
                outRight = right * (1.0 - 0.5 * travel) +
                    left * (0.5 * travel)
            } else {
                outLeft = left * (1.0 - 0.5 * travel) +
                    right * (0.5 * travel)
                outRight = right * (1.0 - travel)
            }

            output.putShort(toPcm16(outLeft))
            output.putShort(toPcm16(outRight))

            phase += phaseScale * speed
            if (phase >= 2.0 * PI) phase -= 2.0 * PI
        }

        output.put(inputBuffer)
        output.flip()
    }

    private fun toPcm16(value: Double): Short =
        value.coerceIn(-32768.0, 32767.0).toInt().toShort()
}
