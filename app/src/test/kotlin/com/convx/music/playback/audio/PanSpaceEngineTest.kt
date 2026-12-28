/**
 * Convx Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.convx.music.playback.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

class PanSpaceEngineTest {

    private fun engine(
        mode: PanSpaceMode,
        amount: Float,
        rateHz: Float = PanSpaceEngine.DEFAULT_RATE_HZ,
    ) = PanSpaceEngine().apply {
        this.mode = mode
        this.amount = amount
        this.rateHz = rateHz
        this.wanderScale = 0f
    }

    private fun stereo(frames: Int, left: (Int) -> Int, right: (Int) -> Int): ShortArray =
        ShortArray(frames * 2) { index ->
            val frame = index / 2
            (if (index % 2 == 0) left(frame) else right(frame)).toShort()
        }

    /** A centred tone: the same sample in both ears. */
    private fun centredTone(frames: Int, hz: Double, amplitude: Int = 8000): ShortArray {
        val sample = { frame: Int ->
            (sin(2.0 * PI * hz * frame / 44_100.0) * amplitude).toInt()
        }
        return stereo(frames, sample, sample)
    }

    private fun rms(pcm: ShortArray, channel: Int, from: Int, until: Int): Double {
        var sum = 0.0
        for (frame in from until until) {
            val value = pcm[frame * 2 + channel].toDouble()
            sum += value * value
        }
        return sqrt(sum / (until - from))
    }

    @Test
    fun offModeLeavesEverySampleAlone() {
        val pcm = stereo(512, { it * 40 - 8000 }, { -it * 25 + 3000 })
        val expected = pcm.copyOf()
        engine(PanSpaceMode.OFF, 1f).process(pcm, 512, 44_100)
        assertArrayEquals(expected, pcm)
    }

    @Test
    fun zeroAmountLeavesEverySampleAlone() {
        val pcm = stereo(512, { it * 40 - 8000 }, { -it * 25 + 3000 })
        val expected = pcm.copyOf()
        engine(PanSpaceMode.CENTRE, 0f).process(pcm, 512, 44_100)
        assertArrayEquals(expected, pcm)
    }

    /** A centred signal has no side, so in CENTRE mode the vocal must stay put. */
    @Test
    fun centreModeKeepsTheCentreCentred() {
        val frames = 4096
        val pcm = stereo(frames, { it * 30 - 20_000 }, { it * 30 - 20_000 })
        engine(PanSpaceMode.CENTRE, 1f, rateHz = 0.5f).process(pcm, frames, 44_100)
        repeat(frames) { frame ->
            assertEquals(
                "frame $frame drifted apart",
                pcm[frame * 2].toInt(),
                pcm[frame * 2 + 1].toInt(),
            )
        }
    }

    @Test
    fun centreModeSweepsTheSideOverTime() {
        val frames = 44_100
        val pcm = stereo(frames, { 8000 }, { -8000 })
        engine(PanSpaceMode.CENTRE, 1f, rateHz = 1f).process(pcm, frames, 44_100)
        val firstRight = pcm[(frames / 8) * 2 + 1].toInt()
        val lastRight = pcm[(frames - 1) * 2 + 1].toInt()
        assertTrue("the orbit did not move: $firstRight then $lastRight", firstRight != lastRight)
    }

    /** 8D must move the centre too: a fully centred signal ends up in one ear, then the other. */
    @Test
    fun eightDMovesACentredMixFromEarToEar() {
        val frames = 44_100
        val pcm = centredTone(frames, 1_000.0)
        engine(PanSpaceMode.EIGHT_D, 1f, rateHz = 1f).process(pcm, frames, 44_100)
        // At the start the ball is on the right; half a turn later it is on the left.
        val startLeft = rms(pcm, 0, 1_000, 3_000)
        val startRight = rms(pcm, 1, 1_000, 3_000)
        val halfLeft = rms(pcm, 0, 20_000, 22_000)
        val halfRight = rms(pcm, 1, 20_000, 22_000)
        assertTrue("start was not on the right: L=$startLeft R=$startRight", startRight > startLeft)
        assertTrue("half a turn later it was not on the left: L=$halfLeft R=$halfRight", halfLeft > halfRight)
    }

    /** The stereo image must survive the move: a wide track stays wide in front of the face. */
    @Test
    fun eightDKeepsTheStereoImageAcrossTheFront() {
        val frames = 22_050
        // The left ear is twice as loud as the right, so the ratio shows any mix to mono.
        val pcm = stereo(
            frames,
            { frame -> (sin(2.0 * PI * 1_000.0 * frame / 44_100.0) * 6_000).toInt() },
            { frame -> (sin(2.0 * PI * 1_000.0 * frame / 44_100.0) * 3_000).toInt() },
        )
        engine(PanSpaceMode.EIGHT_D, 1f, rateHz = 1f).process(pcm, frames, 44_100)
        // A quarter turn in, the ball crosses the forehead with full stereo separation.
        val left = rms(pcm, 0, 10_600, 11_500)
        val right = rms(pcm, 1, 10_600, 11_500)
        val ratio = left / right
        assertTrue(
            "the stereo image collapsed in front: L=$left R=$right",
            ratio > 1.5 && ratio < 2.6,
        )
    }

    /** A small amount must blend back to the plain track, with every cue turned down. */
    @Test
    fun lowAmountKeepsTheTrackCloseToTheOriginal() {
        val frames = 8_000
        val pcm = stereo(
            frames,
            { frame -> (sin(2.0 * PI * 1_000.0 * frame / 44_100.0) * 6_000).toInt() },
            { frame -> (sin(2.0 * PI * 1_000.0 * frame / 44_100.0) * 2_000).toInt() },
        )
        val originalLeft = rms(pcm, 0, 2_000, frames)
        val originalRight = rms(pcm, 1, 2_000, frames)
        engine(PanSpaceMode.EIGHT_D, 0.002f, rateHz = 1f).process(pcm, frames, 44_100)
        val left = rms(pcm, 0, 2_000, frames)
        val right = rms(pcm, 1, 2_000, frames)
        assertTrue("the level changed: $originalLeft -> $left", abs(left / originalLeft - 1.0) < 0.05)
        assertTrue("the right level changed: $originalRight -> $right", abs(right / originalRight - 1.0) < 0.05)
        assertTrue("the stereo image changed: L=$left R=$right", abs(left / right - 3.0) < 0.2)
    }

    /** 16D: the voice band starts on the right, the rest of the mix starts on the left. */
    @Test
    fun sixteenDStartsTheVoiceBallRightAndTheRestBallLeft() {
        val frames = 8_000
        val from = 2_000
        val until = 4_000

        val voicePcm = centredTone(frames, 2_000.0)
        engine(PanSpaceMode.SIXTEEN_D, 1f, rateHz = 1f).process(voicePcm, frames, 44_100)
        assertTrue(
            "voice band is not on the right",
            rms(voicePcm, 1, from, until) > rms(voicePcm, 0, from, until),
        )

        val restPcm = centredTone(frames, 10_000.0, amplitude = 3_000)
        engine(PanSpaceMode.SIXTEEN_D, 1f, rateHz = 1f).process(restPcm, frames, 44_100)
        assertTrue(
            "rest band is not on the left",
            rms(restPcm, 0, from, until) > rms(restPcm, 1, from, until),
        )
    }

    /** The two balls must not share one position: each one has its own ear cues. */
    @Test
    fun sixteenDGivesEachBallItsOwnPlace() {
        val frames = 4_000
        val engine = engine(PanSpaceMode.SIXTEEN_D, 1f, rateHz = 0.3f)
        val pcm = centredTone(frames, 1_000.0)
        engine.process(pcm, frames, 44_100)

        assertTrue("both balls share one spatialiser", engine.voiceSpatializer !== engine.restSpatializer)
        assertTrue(
            "both balls sit at the same side: " +
                "voice=${engine.voiceSpatializer.lastLateral} rest=${engine.restSpatializer.lastLateral}",
            abs(engine.voiceSpatializer.lastLateral - engine.restSpatializer.lastLateral) > 0.5f,
        )
        assertTrue(
            "both balls face the same way: " +
                "voice=${engine.voiceSpatializer.lastFrontBack} rest=${engine.restSpatializer.lastFrontBack}",
            abs(engine.voiceSpatializer.lastFrontBack - engine.restSpatializer.lastFrontBack) > 0.01f,
        )
    }

    /** A voice placed to one side must delay the far ear more than the near ear. */
    @Test
    fun aVoiceAtTheSideDelaysTheFarEar() {
        val voice = PanSpaceEngine.SpatialVoice()
        voice.prepare(44_100)

        val left = ArrayList<Float>()
        val right = ArrayList<Float>()
        voice.process(1f, 1f, lateral = 0.5f, frontBack = 0f, depth = 1f)
        left += voice.outLeft
        right += voice.outRight
        repeat(200) {
            voice.process(0f, 0f, lateral = 0.5f, frontBack = 0f, depth = 1f)
            left += voice.outLeft
            right += voice.outRight
        }

        // The ball is to the right, so the left ear is the far ear and hears it later.
        val leftOnset = left.indexOfFirst { abs(it) > 1e-5f }
        val rightOnset = right.indexOfFirst { abs(it) > 1e-5f }
        assertTrue("the far ear had no delay: left=$leftOnset right=$rightOnset", leftOnset > rightOnset + 8)
    }

    /** The outer ear must shape the front and the back of the same ball differently. */
    @Test
    fun theOuterEarShapesFrontAndBackDifferently() {
        fun energy(frontBack: Float, hz: Double): Double {
            val voice = PanSpaceEngine.SpatialVoice()
            voice.prepare(44_100)
            var sum = 0.0
            repeat(8_000) { frame ->
                val sample = (sin(2.0 * PI * hz * frame / 44_100.0) * 4_000).toFloat()
                voice.process(sample, sample, lateral = 0f, frontBack = frontBack, depth = 1f)
                if (frame > 4_000) {
                    sum += voice.outLeft * voice.outLeft + voice.outRight * voice.outRight
                }
            }
            return sqrt(sum)
        }

        val front = energy(1f, 3_200.0)
        val back = energy(-1f, 3_200.0)
        assertTrue("the front ball was not brighter: front=$front back=$back", front > back * 1.1)
    }

    /** The bass split must add up flat at 150 Hz, with no notch from the phase. */
    @Test
    fun theBassLockCrossoverSumsFlat() {
        val split = PanSpaceEngine.BandSplit()
        split.design(44_100, 150.0)

        listOf(60.0, 150.0, 400.0, 2_000.0).forEach { hz ->
            var input = 0.0
            var output = 0.0
            repeat(44_100) { frame ->
                val sample = sin(2.0 * PI * hz * frame / 44_100.0).toFloat()
                val sum = split.lowPart(sample) + split.highPart(sample)
                if (frame > 8_820) {
                    input += sample * sample
                    output += sum * sum
                }
            }
            val ratio = sqrt(output / input)
            assertTrue(
                "bass + body is not flat at $hz Hz: ratio=$ratio",
                ratio > 0.97 && ratio < 1.03,
            )
        }
    }

    /** 80 Hz must stay in both ears: the bass lock keeps the kick from flying around. */
    @Test
    fun sixteenDKeepsTheDeepBassCentred() {
        val frames = 16_000
        val pcm = centredTone(frames, 80.0)
        engine(PanSpaceMode.SIXTEEN_D, 1f, rateHz = 1f).process(pcm, frames, 44_100)
        val left = rms(pcm, 0, 6_000, 16_000)
        val right = rms(pcm, 1, 6_000, 16_000)
        val ratio = left / right
        assertTrue(
            "the bass moved between the ears: L=$left R=$right",
            ratio > 0.85 && ratio < 1.15,
        )
    }

    /** The same case for 8D: the low band stays put while the rest turns. */
    @Test
    fun eightDKeepsTheDeepBassCentred() {
        val frames = 16_000
        val pcm = centredTone(frames, 80.0)
        engine(PanSpaceMode.EIGHT_D, 1f, rateHz = 1f).process(pcm, frames, 44_100)
        val left = rms(pcm, 0, 6_000, 16_000)
        val right = rms(pcm, 1, 6_000, 16_000)
        val ratio = left / right
        assertTrue(
            "the bass moved between the ears: L=$left R=$right",
            ratio > 0.85 && ratio < 1.15,
        )
    }

    /** The room must still be heard after the sound stops, and it must last a while. */
    @Test
    fun roomTailOutlastsTheSound() {
        val engine = engine(PanSpaceMode.EIGHT_D, 1f, rateHz = 0.02f)
        engine.reverbEnabled = true
        val burstFrames = 4_410
        val burst = centredTone(burstFrames, 500.0)
        engine.process(burst, burstFrames, 44_100)

        val silenceFrames = 22_050
        val tail = ShortArray(silenceFrames * 2)
        engine.process(tail, silenceFrames, 44_100)
        // A real room answers after the first delay, and keeps going for a moment.
        val early = rms(tail, 0, 600, 3_000) + rms(tail, 1, 600, 3_000)
        val late = rms(tail, 0, 8_000, 12_000) + rms(tail, 1, 8_000, 12_000)
        assertTrue("no room tail came back: $early", early > 0.0)
        assertTrue("the tail died at once: early=$early late=$late", late > early * 0.05)
    }

    /** The two balls must travel in opposite directions. */
    @Test
    fun sixteenDBallsTurnInOppositeDirections() {
        val frames = 44_100
        val engine = engine(PanSpaceMode.SIXTEEN_D, 1f, rateHz = 1f)

        val voicePcm = centredTone(frames, 2_000.0)
        engine.process(voicePcm, frames, 44_100)
        val voiceEarly = rms(voicePcm, 1, 1_000, 3_000) - rms(voicePcm, 0, 1_000, 3_000)
        val voiceLate = rms(voicePcm, 1, 20_000, 22_000) - rms(voicePcm, 0, 20_000, 22_000)

        val bassEngine = engine(PanSpaceMode.SIXTEEN_D, 1f, rateHz = 1f)
        val bassPcm = centredTone(frames, 10_000.0, amplitude = 3_000)
        bassEngine.process(bassPcm, frames, 44_100)
        val bassEarly = rms(bassPcm, 1, 1_000, 3_000) - rms(bassPcm, 0, 1_000, 3_000)
        val bassLate = rms(bassPcm, 1, 20_000, 22_000) - rms(bassPcm, 0, 20_000, 22_000)

        assertTrue("voice ball did not move right to left: $voiceEarly then $voiceLate", voiceEarly > 0.0 && voiceLate < voiceEarly)
        assertTrue("rest ball did not start left: $bassEarly", bassEarly < 0.0)
        assertTrue("rest ball did not move: $bassEarly then $bassLate", bassLate != bassEarly)
    }

    /** A ball in front must sound brighter than the same ball behind the head. */
    @Test
    fun theFrontPassSoundsBrighterThanTheBackPass() {
        val frames = 44_100
        val engine = engine(PanSpaceMode.EIGHT_D, 1f, rateHz = 1f)
        val pcm = centredTone(frames, 3_200.0, amplitude = 6_000)
        engine.process(pcm, frames, 44_100)
        val front = rms(pcm, 0, 10_500, 11_500) + rms(pcm, 1, 10_500, 11_500)
        val back = rms(pcm, 0, 32_500, 33_500) + rms(pcm, 1, 32_500, 33_500)
        assertTrue("the front pass was not brighter: front=$front back=$back", front > back * 1.2)
    }

    /** The ball must feel closer in front of the face than behind the head. */
    @Test
    fun theFrontPassIsLouderThanTheBackPass() {
        val frames = 44_100
        val engine = engine(PanSpaceMode.EIGHT_D, 1f, rateHz = 1f)
        val pcm = centredTone(frames, 1_000.0, amplitude = 6_000)
        engine.process(pcm, frames, 44_100)
        val front = rms(pcm, 0, 10_500, 11_500) + rms(pcm, 1, 10_500, 11_500)
        val back = rms(pcm, 0, 32_500, 33_500) + rms(pcm, 1, 32_500, 33_500)
        assertTrue("the front pass was not louder: front=$front back=$back", front > back * 1.1)
    }

    @Test
    fun everyModeStaysInside16Bits() {
        val modes = listOf(PanSpaceMode.CENTRE, PanSpaceMode.EIGHT_D, PanSpaceMode.SIXTEEN_D)
        modes.forEach { mode ->
            val frames = 4_096
            val pcm = stereo(frames, { 32767 }, { -32768 })
            engine(mode, 1f, rateHz = 2f).process(pcm, frames, 44_100)
            repeat(frames * 2) { index ->
                assertTrue("$mode overflowed at $index", pcm[index] in Short.MIN_VALUE..Short.MAX_VALUE)
            }
        }
    }
}
