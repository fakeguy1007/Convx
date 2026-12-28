/**
 * Convx Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.convx.music.playback.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh
import kotlin.random.Random

/** How [PanSpaceEngine] moves the music around the listener. */
enum class PanSpaceMode {
    /** Passes every sample through untouched. */
    OFF,

    /** Keeps the centre (the vocal) in front and turns only the sides. */
    CENTRE,

    /** Turns the whole mix as one ball, vocal included, at [PanSpaceEngine.rateHz]. */
    EIGHT_D,

    /** Turns two balls in opposite directions: one for the voice range, one for the rest. */
    SIXTEEN_D,
}

/**
 * Moves the music around the listener's head.
 *
 * The engine works on the mixed stereo stream, so it adds no latency and needs no stems.
 *
 * - [PanSpaceMode.CENTRE] splits each frame into mid = (L + R) / 2 and side = (L - R) / 2.
 *   The vocal/mid stays locked at the centre while the sides orbit 360° counter-clockwise.
 * - [PanSpaceMode.EIGHT_D] keeps bass (<150 Hz) at the centre and orbits the mix
 *   counter-clockwise with an extra pre-delay gap, open front pass, and back tailing halo.
 * - [PanSpaceMode.SIXTEEN_D] keeps bass (<150 Hz) at the centre, orbits the vocal band
 *   clockwise on the outer ring, orbits low-mid counter-clockwise on the inner ring,
 *   and sweeps the highs (>4.2 kHz) along an overhead arc above the head with elevation EQ,
 *   a wider pre-delay gap, and extra spacious stereo room halo.
 *
 * The left and right channels stay apart. Only the bass below [BASS_LOCK_HZ] is summed to
 * mono and kept in the centre, so the kick and the sub do not fly around. A phase-matched
 * 4th-order split takes the bass out of the moving path: the high part is inverted, so bass
 * and body add up flat across the cut frequency.
 *
 * A turn keeps the stereo image of the track. In front of the face the image is unchanged;
 * at the sides it narrows a little, so the ball holds together.
 *
 * Several cues make a move sound like it goes around the head and not along a wire:
 *
 * - Ear delay: the far ear hears the ball up to [MAX_DELAY_SECONDS] later.
 * - Head shadow: a low-pass on the far ear, so the ball gets darker as it goes behind.
 * - Room tail: a stereo Schroeder reverb (four damped combs and two all-passes per ear)
 *   that gets stronger behind the head, so the listener hears a real space.
 * - Outer-ear shaping (pinna): a presence lift near 3.2 kHz and a notch near 7.8 kHz when the
 *   ball is in front, and a darker top end when it is behind.
 * - Front lift: the ball is louder as it crosses the forehead, so it feels closer.
 *
 * Each ball owns its own ear delay, head shadow and outer-ear filters, so the two balls in
 * [PanSpaceMode.SIXTEEN_D] do not share one position.
 *
 * [amount] scales every cue: panning gains, ear delay, head shadow, outer-ear shape, front
 * lift, crossfeed and room tail all blend back to the plain stereo track together.
 *
 * The orbit speed drifts slowly at random, so the move never repeats the same pattern.
 * Peaks above 0.9 are soft-clipped, so the output stays inside 16 bits.
 *
 * The band split is a filter, not a stem separator: a snare or a bright guitar can land in
 * the voice ball. A true vocal/beat split needs separated stems.
 */
class PanSpaceEngine {

    /** Off passes audio through; every other mode needs [amount] above zero to be heard. */
    var mode: PanSpaceMode = PanSpaceMode.OFF

    /** How strong the effect is: 0 (still) to 1 (full swing). */
    var amount: Float = 0f
        set(value) {
            field = if (value.isFinite()) value.coerceIn(0f, 1f) else 0f
        }

    /** Turns per second of the main ball. */
    var rateHz: Float = DEFAULT_RATE_HZ
        set(value) {
            field = if (value.isFinite()) value.coerceIn(MIN_RATE_HZ, MAX_RATE_HZ) else DEFAULT_RATE_HZ
        }

    /** Optional stereo room reverb around the orbiting sound (off by default). */
    var reverbEnabled: Boolean = false
        set(value) {
            if (field && !value) reverb.reset()
            field = value
        }

    /**
     * How much the orbit speed may drift at random: 0 turns the drift off, 1 is the normal
     * drift. Mostly for tests that need an exact speed.
     */
    internal var wanderScale = 1f

    /** Position of the voice ball on its orbit, kept as a unit vector between blocks. */
    private var phaseReal = 1.0
    private var phaseImaginary = 0.0

    /** Position of the rest ball, which starts on the opposite side. */
    private var secondReal = -1.0
    private var secondImaginary = 0.0

    /** Position of the air/highs on their overhead arc (starts at ear level, rises over the crown). */
    private var airReal = -1.0
    private var airImaginary = 0.0
    private var elevReal = 1.0
    private var elevImaginary = 0.0

    /** Overhead elevation shaping for the 16D high band (8 kHz boost + 3 kHz dip at zenith). */
    private val overheadPeakLeft = Biquad()
    private val overheadPeakRight = Biquad()
    private val overheadDipLeft = Biquad()
    private val overheadDipRight = Biquad()
    private var overheadCounter = 0

    /** Slow random speed drift of the orbit, kept between blocks. */
    private var spin = 1f
    private var spinGoal = 1f
    private var wanderCounter = 0
    private val random = Random(System.nanoTime())

    private var smoothedLeft = 1f
    private var smoothedRight = 1f
    private var smoothingStarted = false

    /** Phase-matched 4th-order splits, one pair of channels per cut frequency. */
    private val bassLeft = BandSplit()
    private val bassRight = BandSplit()
    private val lowLeft = BandSplit()
    private val lowRight = BandSplit()
    private val voiceLeft = BandSplit()
    private val voiceRight = BandSplit()
    private val airLeft = BandSplit()
    private val airRight = BandSplit()

    /** One spatialiser for each ball, so each ball keeps its own ear cues. */
    internal val voiceSpatializer = SpatialVoice()
    internal val restSpatializer = SpatialVoice()
    internal val airSpatializer = SpatialVoice()

    /** The shared room tail, fed by the moved sound. */
    private val reverb = Reverb()

    private var preparedRate = 0

    /** True when the current settings can change the sound. */
    fun isAudible(): Boolean = mode != PanSpaceMode.OFF && amount > 0f

    fun reset() {
        phaseReal = 1.0
        phaseImaginary = 0.0
        secondReal = -1.0
        secondImaginary = 0.0
        airReal = -1.0
        airImaginary = 0.0
        elevReal = 1.0
        elevImaginary = 0.0
        overheadPeakLeft.reset()
        overheadPeakRight.reset()
        overheadDipLeft.reset()
        overheadDipRight.reset()
        overheadCounter = 0
        smoothedLeft = 1f
        smoothedRight = 1f
        smoothingStarted = false
        bassLeft.reset()
        bassRight.reset()
        lowLeft.reset()
        lowRight.reset()
        voiceLeft.reset()
        voiceRight.reset()
        airLeft.reset()
        airRight.reset()
        voiceSpatializer.reset()
        restSpatializer.reset()
        airSpatializer.reset()
        reverb.reset()
        spin = 1f
        spinGoal = 1f
        wanderCounter = 0
    }

    /** Processes [frames] interleaved stereo frames of [pcm] in place. */
    fun process(pcm: ShortArray, frames: Int, sampleRate: Int) {
        if (frames <= 0 || pcm.size < frames * 2) return
        val depth = amount
        if (mode == PanSpaceMode.OFF || depth <= 0f || sampleRate <= 0) {
            if (smoothingStarted) reset()
            return
        }
        prepare(sampleRate)
        when (mode) {
            PanSpaceMode.CENTRE -> centre(pcm, frames, sampleRate, depth)
            PanSpaceMode.EIGHT_D -> eightD(pcm, frames, sampleRate, depth)
            PanSpaceMode.SIXTEEN_D -> sixteenD(pcm, frames, sampleRate, depth)
            PanSpaceMode.OFF -> Unit
        }
    }

    /** Builds the filters, the voices and the room for [sampleRate]. */
    private fun prepare(sampleRate: Int) {
        if (preparedRate == sampleRate) return
        preparedRate = sampleRate
        bassLeft.design(sampleRate, BASS_LOCK_HZ)
        bassRight.design(sampleRate, BASS_LOCK_HZ)
        lowLeft.design(sampleRate, VOICE_LOW_HZ)
        lowRight.design(sampleRate, VOICE_LOW_HZ)
        voiceLeft.design(sampleRate, VOICE_HIGH_HZ)
        voiceRight.design(sampleRate, VOICE_HIGH_HZ)
        airLeft.design(sampleRate, AIR_SPLIT_HZ)
        airRight.design(sampleRate, AIR_SPLIT_HZ)
        voiceSpatializer.prepare(sampleRate)
        restSpatializer.prepare(sampleRate)
        airSpatializer.prepare(sampleRate)
        reverb.prepare(sampleRate)
        reset()
    }

    /** A slow random drift of the orbit speed, so a turn never repeats the last one. */
    private fun spinFactor(frames: Int): Float {
        if (wanderScale <= 0f) return 1f
        wanderCounter += frames
        val period = (preparedRate * WANDER_SECONDS).toInt()
        if (period > 0 && wanderCounter >= period) {
            wanderCounter = 0
            spinGoal = 1f + (random.nextFloat() * 2f - 1f) * RATE_WANDER * wanderScale
        }
        spin += (spinGoal - spin) * WANDER_GLIDE
        return spin
    }

    /** Vocal/mid stays locked at the centre; the sides orbit 360° counter-clockwise. */
    private fun centre(pcm: ShortArray, frames: Int, sampleRate: Int, depth: Float) {
        val angleStep = 2.0 * PI * rateHz * spinFactor(frames) / sampleRate
        val stepCos = cos(angleStep)
        val stepSin = sin(angleStep)
        reverb.setPreDelayMs(sampleRate, GAP_MS_8D)

        var index = 0
        repeat(frames) {
            val nextReal = phaseReal * stepCos - phaseImaginary * stepSin
            phaseImaginary = phaseReal * stepSin + phaseImaginary * stepCos
            phaseReal = nextReal

            val left = pcm[index] / PCM_SCALE
            val right = pcm[index + 1] / PCM_SCALE
            val mid = (left + right) * 0.5f
            val side = (left - right) * 0.5f
            // Keep the vocal anchored and clear; boost the side channel so the orbiting
            // instruments stand out clearly from Off without dimming the vocal like 8D.
            val focusedMid = mid * (1f + CENTRE_MID_LIFT * depth)
            val boostedSide = side * (1f + CENTRE_SIDE_BOOST * depth)

            val lateral = phaseReal.toFloat()
            val frontBack = phaseImaginary.toFloat()
            voiceSpatializer.process(boostedSide, -boostedSide, lateral, frontBack, depth)
            val wetLeft: Float
            val wetRight: Float
            if (reverbEnabled) {
                val wet = CENTRE_WET * depth
                reverb.process(voiceSpatializer.outLeft * wet, voiceSpatializer.outRight * wet)
                wetLeft = reverb.wetLeft
                wetRight = reverb.wetRight
            } else {
                wetLeft = 0f
                wetRight = 0f
            }

            pcm[index] = toPcm16(focusedMid + voiceSpatializer.outLeft + wetLeft)
            pcm[index + 1] = toPcm16(focusedMid + voiceSpatializer.outRight + wetRight)
            index += 2
        }
    }

    /** Bass locked at centre; mix orbits counter-clockwise with pre-delay gap and back tail. */
    private fun eightD(pcm: ShortArray, frames: Int, sampleRate: Int, depth: Float) {
        reverb.setPreDelayMs(sampleRate, GAP_MS_8D)
        val angleStep = 2.0 * PI * rateHz * spinFactor(frames) / sampleRate
        val stepCos = cos(angleStep)
        val stepSin = sin(angleStep)
        var index = 0
        repeat(frames) {
            val nextReal = phaseReal * stepCos - phaseImaginary * stepSin
            phaseImaginary = phaseReal * stepSin + phaseImaginary * stepCos
            phaseReal = nextReal

            val left = pcm[index] / PCM_SCALE
            val right = pcm[index + 1] / PCM_SCALE
            // The bass keeps its place in the centre; the body stays in stereo.
            val lowBandLeft = bassLeft.lowPart(left)
            val lowBandRight = bassRight.lowPart(right)
            val bass = (lowBandLeft + lowBandRight) * 0.5f
            val bodyLeft = bassLeft.highPart(left)
            val bodyRight = bassRight.highPart(right)

            voiceSpatializer.process(
                bodyLeft,
                bodyRight,
                phaseReal.toFloat(),
                phaseImaginary.toFloat(),
                depth,
            )

            val dryLeft = voiceSpatializer.outLeft
            val dryRight = voiceSpatializer.outRight
            val wetLeft: Float
            val wetRight: Float
            if (reverbEnabled) {
                val wet = roomWetGain(phaseImaginary.toFloat()) * depth
                reverb.process((dryLeft + bass) * wet, (dryRight + bass) * wet)
                wetLeft = reverb.wetLeft
                wetRight = reverb.wetRight
            } else {
                wetLeft = 0f
                wetRight = 0f
            }

            pcm[index] = toPcm16(dryLeft + bass + wetLeft)
            pcm[index + 1] = toPcm16(dryRight + bass + wetRight)
            index += 2
        }
    }

    /**
     * 16D mode (matches hand-drawn layout): bass locked at centre; vocal orbits clockwise
     * on the outer ring; low-mid (inner) and highs (middle) orbit anti-clockwise together,
     * backed by a wider pre-delay gap and extra spacious stereo room halo.
     */
    private fun sixteenD(pcm: ShortArray, frames: Int, sampleRate: Int, depth: Float) {
        reverb.setPreDelayMs(sampleRate, GAP_MS_16D)
        val spinNow = spinFactor(frames)
        // Negative angle = clockwise (top-down view); positive angle = anti-clockwise.
        val stepVocalCw = -2.0 * PI * rateHz * SIXTEEN_D_RATE_RATIO * spinNow / sampleRate
        val stepMusicCcw = 2.0 * PI * rateHz * MUSIC_RING_RATIO * spinNow / sampleRate
        val stepOverhead = 2.0 * PI * rateHz * OVERHEAD_RATE_RATIO * spinNow / sampleRate
        val cosV = cos(stepVocalCw)
        val sinV = sin(stepVocalCw)
        val cosM = cos(stepMusicCcw)
        val sinM = sin(stepMusicCcw)
        val cosO = cos(stepOverhead)
        val sinO = sin(stepOverhead)

        var index = 0
        repeat(frames) {
            var next = phaseReal * cosV - phaseImaginary * sinV
            phaseImaginary = phaseReal * sinV + phaseImaginary * cosV
            phaseReal = next
            next = secondReal * cosM - secondImaginary * sinM
            secondImaginary = secondReal * sinM + secondImaginary * cosM
            secondReal = next
            airReal = secondReal
            airImaginary = secondImaginary
            next = elevReal * cosO - elevImaginary * sinO
            elevImaginary = elevReal * sinO + elevImaginary * cosO
            elevReal = next

            val left = pcm[index] / PCM_SCALE
            val right = pcm[index + 1] / PCM_SCALE
            val lowBandLeft = bassLeft.lowPart(left)
            val lowBandRight = bassRight.lowPart(right)
            val bass = (lowBandLeft + lowBandRight) * 0.5f
            val bodyLeft = bassLeft.highPart(left)
            val bodyRight = bassRight.highPart(right)

            // 220 Hz: low-mid (inner ring, CCW), above goes to vocal/highs split.
            val lowMidLeft = lowLeft.lowPart(bodyLeft)
            val lowMidRight = lowRight.lowPart(bodyRight)
            val upperLeft = lowLeft.highPart(bodyLeft)
            val upperRight = lowRight.highPart(bodyRight)
            // 4200 Hz: vocal (outer ring, CW) and highs (middle ring, CCW).
            val voiceLeftBand = voiceLeft.lowPart(upperLeft)
            val voiceRightBand = voiceRight.lowPart(upperRight)
            val highsLeft = voiceLeft.highPart(upperLeft)
            val highsRight = voiceRight.highPart(upperRight)

            // Outer ring: Vocal (clockwise, widest swing)
            voiceSpatializer.process(
                voiceLeftBand,
                voiceRightBand,
                phaseReal.toFloat(),
                phaseImaginary.toFloat(),
                depth * VOCAL_DEPTH_SCALE,
            )
            // Inner ring: Low-mid (anti-clockwise, tightest swing)
            restSpatializer.process(
                lowMidLeft,
                lowMidRight,
                secondReal.toFloat(),
                secondImaginary.toFloat(),
                depth * LOW_DEPTH_SCALE,
            )
            // Overhead arc: elevation 0 (ear level) to 1 (directly above the crown).
            val elevation = ((elevImaginary.toFloat() + 1f) * 0.5f).coerceIn(0f, 1f)
            val overheadLateral = airReal.toFloat() * (1f - OVERHEAD_ZENITH_NARROW * elevation * depth)
            val overheadDepth = depth * HIGH_DEPTH_SCALE
            if (overheadCounter <= 0) {
                val peakDb = OVERHEAD_PEAK_DB * elevation * depth
                val dipDb = OVERHEAD_DIP_DB * elevation * depth
                overheadPeakLeft.setPeaking(sampleRate, OVERHEAD_PEAK_HZ, OVERHEAD_PEAK_Q, peakDb)
                overheadDipLeft.setPeaking(sampleRate, OVERHEAD_DIP_HZ, OVERHEAD_DIP_Q, dipDb)
                overheadPeakRight.copyCoefficientsFrom(overheadPeakLeft)
                overheadDipRight.copyCoefficientsFrom(overheadDipLeft)
                overheadCounter = OVERHEAD_UPDATE_FRAMES
            }
            overheadCounter--
            val liftedHighsLeft = overheadDipLeft.process(overheadPeakLeft.process(highsLeft))
            val liftedHighsRight = overheadDipRight.process(overheadPeakRight.process(highsRight))
            airSpatializer.process(
                liftedHighsLeft,
                liftedHighsRight,
                overheadLateral,
                airImaginary.toFloat(),
                overheadDepth,
            )
            val overheadGain = 1f + OVERHEAD_LIFT * elevation * depth

            val dryLeft = voiceSpatializer.outLeft +
                restSpatializer.outLeft +
                airSpatializer.outLeft * overheadGain
            val dryRight = voiceSpatializer.outRight +
                restSpatializer.outRight +
                airSpatializer.outRight * overheadGain
            val wetLeft: Float
            val wetRight: Float
            if (reverbEnabled) {
                val wet = roomWetGain(phaseImaginary.toFloat()) * depth * SIXTEEN_D_WET_BOOST
                reverb.process((dryLeft + bass) * wet, (dryRight + bass) * wet)
                wetLeft = reverb.wetLeft
                wetRight = reverb.wetRight
            } else {
                wetLeft = 0f
                wetRight = 0f
            }

            pcm[index] = toPcm16(dryLeft + bass + wetLeft)
            pcm[index + 1] = toPcm16(dryRight + bass + wetRight)
            index += 2
        }
    }

    /** Room level between the face (+1) and behind the head (-1). */
    private fun roomWetGain(frontBack: Float): Float =
        ROOM_WET_FRONT + (ROOM_WET_BACK - ROOM_WET_FRONT) * (1f - frontBack) * 0.5f

    /** Softens peaks above 0.9 so a wide swing cannot hard-clip. */
    private fun softClip(x: Float): Float {
        val threshold = 0.9f
        return when {
            x > threshold -> threshold + (1 - threshold) * tanh((x - threshold) / (1 - threshold))
            x < -threshold -> -(threshold + (1 - threshold) * tanh((-x - threshold) / (1 - threshold)))
            else -> x
        }
    }

    private fun toPcm16(sample: Float): Short =
        (softClip(sample) * PCM_SCALE).coerceIn(-32768f, 32767f).toInt().toShort()

    /**
     * One source on its orbit: the stereo rotation, the ear delay, the head shadow, the
     * outer-ear filters, the front lift and the front crossfeed. Everything scales with
     * [process]'s depth value, so a low amount blends back to the plain track.
     */
    internal class SpatialVoice {
        private var sampleRate = 0
        private var maxDelaySamples = 0f
        private var nearAlpha = 0f
        private var farAlpha = 0f

        /** Past samples of each ear, for the ear delay. */
        private var bufferLeft = FloatArray(0)
        private var bufferRight = FloatArray(0)
        private var mask = 0
        private var index = 0

        /** Far-ear low-pass states, one per ear. */
        private var shadowLeft = 0f
        private var shadowRight = 0f

        /** Outer-ear shaping: presence, notch and air, one set per ear. */
        private val presenceLeft = Biquad()
        private val presenceRight = Biquad()
        private val notchLeft = Biquad()
        private val notchRight = Biquad()
        private val airLeft = Biquad()
        private val airRight = Biquad()
        private var pinnaCounter = 0

        /** Dry result of the last [process] call. */
        var outLeft = 0f
            private set
        var outRight = 0f
            private set

        /** Where the last call put this ball: side -1..1, and front +1..-1 back. */
        var lastLateral = 0f
            private set
        var lastFrontBack = 0f
            private set

        fun prepare(sampleRate: Int) {
            this.sampleRate = sampleRate
            val rate = sampleRate.toDouble()
            maxDelaySamples = (MAX_DELAY_SECONDS * rate).toFloat()
            val nearHz = min(SHADOW_NEAR_HZ, rate * 0.45)
            nearAlpha = (1.0 - exp(-2.0 * PI * nearHz / rate)).toFloat()
            farAlpha = (1.0 - exp(-2.0 * PI * SHADOW_FAR_HZ / rate)).toFloat()
            var size = MIN_HISTORY
            val needed = maxDelaySamples.toInt() + 2
            while (size < needed) size = size shl 1
            if (bufferLeft.size != size) {
                bufferLeft = FloatArray(size)
                bufferRight = FloatArray(size)
            }
            mask = size - 1
            reset()
        }

        fun reset() {
            shadowLeft = 0f
            shadowRight = 0f
            index = 0
            pinnaCounter = 0
            presenceLeft.reset()
            presenceRight.reset()
            notchLeft.reset()
            notchRight.reset()
            airLeft.reset()
            airRight.reset()
            if (bufferLeft.isNotEmpty()) {
                bufferLeft.fill(0f)
                bufferRight.fill(0f)
            }
            outLeft = 0f
            outRight = 0f
            lastLateral = 0f
            lastFrontBack = 0f
        }

        /** Ear delay in samples at full [depth], for tests and tuning. */
        fun delaySamples(depth: Float): Float = maxDelaySamples * depth

        /**
         * Moves one stereo pair to the place of the ball and writes the result to
         * [outLeft] and [outRight].
         */
        fun process(
            inLeft: Float,
            inRight: Float,
            lateral: Float,
            frontBack: Float,
            depth: Float,
        ) {
            lastLateral = lateral
            lastFrontBack = frontBack
            if (sampleRate <= 0) {
                outLeft = inLeft
                outRight = inRight
                return
            }

            // Keep the two channels apart: only the side is scaled, never summed away.
            val mid = (inLeft + inRight) * 0.5f
            val side = (inLeft - inRight) * 0.5f
            val leftGain = 1f + depth * (equalPowerLeft(lateral) - 1f)
            val rightGain = 1f + depth * (equalPowerRight(lateral) - 1f)
            val width = 1f - depth * WIDTH_NARROW * abs(lateral)
            val pannedLeft = (mid + side * width) * leftGain
            val pannedRight = (mid - side * width) * rightGain

            bufferLeft[index] = pannedLeft
            bufferRight[index] = pannedRight

            val delay = maxDelaySamples * depth
            val delayedLeft = readHistory(bufferLeft, (lateral + 1f) * 0.5f * delay)
            val delayedRight = readHistory(bufferRight, (1f - lateral) * 0.5f * delay)

            // The near ear keeps the full range, the far ear gets darker.
            // Open both ears on the front pass so transients stay crisp and forward.
            val frontOpen = if (frontBack > 0f) frontBack * 0.5f else 0f
            val nearLeft = ((1f - lateral) * 0.5f + frontOpen).coerceIn(0f, 1f)
            val nearRight = ((1f + lateral) * 0.5f + frontOpen).coerceIn(0f, 1f)
            val nearMixLeft = farAlpha + (nearAlpha - farAlpha) * nearLeft
            val nearMixRight = farAlpha + (nearAlpha - farAlpha) * nearRight
            val alphaLeft = 1f + depth * (nearMixLeft - 1f)
            val alphaRight = 1f + depth * (nearMixRight - 1f)
            shadowLeft += alphaLeft * (delayedLeft - shadowLeft)
            shadowRight += alphaRight * (delayedRight - shadowRight)

            // The outer ear adds a front/back cue. The filters update in small steps, so the
            // change is smooth and costs little.
            if (pinnaCounter <= 0) {
                designPinna(frontBack, depth)
                pinnaCounter = PINNA_UPDATE_FRAMES
            }
            pinnaCounter--
            val shapedLeft = airLeft.process(notchLeft.process(presenceLeft.process(shadowLeft)))
            val shapedRight = airRight.process(notchRight.process(presenceRight.process(shadowRight)))

            // Ahead of the face the ball feels closer; behind the head it feels farther.
            val proximity = 1f + depth * PROXIMITY_LIFT * frontBack
            val crossfeed = if (frontBack > 0f) depth * FRONT_CROSSFEED * frontBack else 0f

            index = (index + 1) and mask
            outLeft = (shapedLeft + shapedRight * crossfeed) * proximity
            outRight = (shapedRight + shapedLeft * crossfeed) * proximity
        }

        /** Updates the outer-ear filters for a ball between front (+1) and back (-1). */
        private fun designPinna(frontBack: Float, depth: Float) {
            if (sampleRate <= 0) return
            val presenceDb = (PRESENCE_BASE_DB + PRESENCE_SPAN_DB * frontBack) * depth
            val notchDb = if (frontBack > 0f) NOTCH_DB * frontBack * depth else 0f
            val airDb = if (frontBack >= 0f) {
                AIR_FRONT_DB * frontBack * depth
            } else {
                AIR_BACK_DB * frontBack * depth
            }
            presenceLeft.setPeaking(sampleRate, PRESENCE_HZ, PRESENCE_Q, presenceDb)
            notchLeft.setPeaking(sampleRate, NOTCH_HZ, NOTCH_Q, notchDb)
            airLeft.setPeaking(sampleRate, AIR_HZ, AIR_Q, airDb)
            presenceRight.copyCoefficientsFrom(presenceLeft)
            notchRight.copyCoefficientsFrom(notchLeft)
            airRight.copyCoefficientsFrom(airLeft)
        }

        /** Reads [delay] frames back, with a linear blend between two samples. */
        private fun readHistory(buffer: FloatArray, delay: Float): Float {
            if (buffer.isEmpty()) return 0f
            val safe = delay.coerceIn(0f, (buffer.size - 2).toFloat())
            val whole = safe.toInt()
            val fraction = safe - whole
            val first = buffer[(index - whole) and mask]
            val second = buffer[(index - whole - 1) and mask]
            return first + (second - first) * fraction
        }

        /** Constant-power gain for the left ear at lateral position -1 (left) to 1 (right). */
        private fun equalPowerLeft(lateral: Float): Float {
            val angle = (lateral + 1f) * QUARTER_PI
            return cos(angle.toDouble()).toFloat() * SQRT_TWO
        }

        /** Constant-power gain for the right ear at lateral position -1 (left) to 1 (right). */
        private fun equalPowerRight(lateral: Float): Float {
            val angle = (lateral + 1f) * QUARTER_PI
            return sin(angle.toDouble()).toFloat() * SQRT_TWO
        }

        private companion object {
            private const val QUARTER_PI = (PI / 4.0).toFloat()
            private val SQRT_TWO = sqrt(2.0).toFloat()
            /** Longest ear delay: about the time sound needs to cross the head. */
            const val MAX_DELAY_SECONDS = 0.00050
            const val SHADOW_NEAR_HZ = 18_000.0
            const val SHADOW_FAR_HZ = 1_800.0
            /** Gentle make-up gain in front so the open front pass stays natural. */
            const val PROXIMITY_LIFT = 0.08f
            /** Light bleed to the other ear in front without collapsing stereo width. */
            const val FRONT_CROSSFEED = 0.04f
            /** How much the stereo image narrows at the sides (0 = never, 1 = mono). */
            const val WIDTH_NARROW = 0.20f
            /** Subtle outer-ear shaping so the front stays open and clean. */
            const val PRESENCE_HZ = 3_200f
            const val PRESENCE_Q = 1.2f
            const val PRESENCE_BASE_DB = 0.0f
            const val PRESENCE_SPAN_DB = 1.0f
            const val NOTCH_HZ = 7_800f
            const val NOTCH_Q = 3.2f
            const val NOTCH_DB = 0.0f
            const val AIR_HZ = 10_500f
            const val AIR_Q = 0.9f
            const val AIR_FRONT_DB = 0.5f
            const val AIR_BACK_DB = 1.5f
            /** Samples between outer-ear filter updates. */
            const val PINNA_UPDATE_FRAMES = 32
            const val MIN_HISTORY = 256
        }
    }

    /**
     * A 4th-order split whose two halves add up flat, with no phase dip at the cut.
     *
     * Two cascaded Butterworth sections make a 4th-order Linkwitz-Riley (LR4) response. The
     * two halves of an LR4 are 6 dB down and in phase at the cut, so they add to a flat
     * level. That is the rule for LR4. A polarity flip on the high half is the rule for a
     * 2nd-order LR split, and here it would cancel the two halves into a deep notch at the
     * cut frequency. So [highPart] keeps its polarity, and low + high is flat.
     */
    internal class BandSplit {
        private val low = Crossover()
        private val high = Crossover()

        fun design(sampleRate: Int, hz: Double) {
            low.design(sampleRate, hz, low = true)
            high.design(sampleRate, hz, low = false)
        }

        fun lowPart(sample: Float): Float = low.process(sample)

        /** High half, same polarity, so low + high is flat at the cut. */
        fun highPart(sample: Float): Float = high.process(sample)

        fun reset() {
            low.reset()
            high.reset()
        }
    }

    /** Two Butterworth sections of the same kind, so the two halves have the same shape. */
    internal class Crossover {
        private val first = Biquad()
        private val second = Biquad()

        fun design(sampleRate: Int, hz: Double, low: Boolean) {
            first.design(sampleRate, hz, low)
            second.design(sampleRate, hz, low)
        }

        fun process(sample: Float): Float = second.process(first.process(sample))

        fun reset() {
            first.reset()
            second.reset()
        }
    }

    /** One second-order section, direct form II transposed. */
    internal class Biquad {
        private var b0 = 1f
        private var b1 = 0f
        private var b2 = 0f
        private var a1 = 0f
        private var a2 = 0f
        private var s1 = 0f
        private var s2 = 0f

        fun design(sampleRate: Int, hz: Double, low: Boolean) {
            val frequency = hz.coerceAtMost(sampleRate * 0.45)
            val omega = 2.0 * PI * frequency / sampleRate
            val sine = sin(omega)
            val cosine = cos(omega)
            val alpha = sine / (2.0 * BUTTERWORTH_Q)
            val a0 = 1.0 + alpha
            if (low) {
                b0 = ((1.0 - cosine) * 0.5 / a0).toFloat()
                b1 = ((1.0 - cosine) / a0).toFloat()
                b2 = b0
            } else {
                b0 = ((1.0 + cosine) * 0.5 / a0).toFloat()
                b1 = (-(1.0 + cosine) / a0).toFloat()
                b2 = b0
            }
            a1 = (-2.0 * cosine / a0).toFloat()
            a2 = ((1.0 - alpha) / a0).toFloat()
            reset()
        }

        /** Sets a peaking filter without touching the samples already in the filter. */
        fun setPeaking(sampleRate: Int, hz: Float, q: Float, gainDb: Float) {
            val frequency = hz.coerceAtMost(sampleRate * 0.45f)
            val amplitude = 10.0.pow(gainDb / 40.0)
            val omega = 2.0 * PI * frequency / sampleRate
            val alpha = sin(omega) / (2.0 * q)
            val cosine = cos(omega)
            val a0 = 1.0 + alpha / amplitude
            b0 = ((1.0 + alpha * amplitude) / a0).toFloat()
            b1 = (-2.0 * cosine / a0).toFloat()
            b2 = ((1.0 - alpha * amplitude) / a0).toFloat()
            a1 = (-2.0 * cosine / a0).toFloat()
            a2 = ((1.0 - alpha / amplitude) / a0).toFloat()
        }

        /** Copies the shape of [other] and keeps this filter's own samples. */
        fun copyCoefficientsFrom(other: Biquad) {
            b0 = other.b0
            b1 = other.b1
            b2 = other.b2
            a1 = other.a1
            a2 = other.a2
        }

        fun process(sample: Float): Float {
            val out = b0 * sample + s1
            s1 = b1 * sample - a1 * out + s2
            s2 = b2 * sample - a2 * out
            return out
        }

        fun reset() {
            s1 = 0f
            s2 = 0f
        }

        private companion object {
            const val BUTTERWORTH_Q = 0.7071067811865476
        }
    }

    /**
     * A small stereo Schroeder reverb: four damped combs and two all-passes per ear, with
     * delay lengths from 23 ms to 47 ms, so the tail sounds like a room and not like a comb.
     */
    private class Reverb {
        private val combLeft = Array(COMB_MS_LEFT.size) { Comb() }
        private val combRight = Array(COMB_MS_RIGHT.size) { Comb() }
        private val allpassLeft = Array(ALLPASS_MS_LEFT.size) { Allpass() }
        private val allpassRight = Array(ALLPASS_MS_RIGHT.size) { Allpass() }
        private var preDelayLeft = FloatArray(0)
        private var preDelayRight = FloatArray(0)
        private var preDelayIndex = 0
        private var preDelaySamples = 0

        var wetLeft = 0f
            private set
        var wetRight = 0f
            private set

        fun prepare(sampleRate: Int) {
            val damping = exp(-2.0 * PI * DAMP_HZ / sampleRate).toFloat()
            COMB_MS_LEFT.forEachIndexed { i, ms -> combLeft[i].prepare(sampleRate, ms, damping) }
            COMB_MS_RIGHT.forEachIndexed { i, ms -> combRight[i].prepare(sampleRate, ms, damping) }
            ALLPASS_MS_LEFT.forEachIndexed { i, ms -> allpassLeft[i].prepare(sampleRate, ms) }
            ALLPASS_MS_RIGHT.forEachIndexed { i, ms -> allpassRight[i].prepare(sampleRate, ms) }
            val maxPreDelay = ((MAX_PRE_DELAY_MS * 0.001f) * sampleRate).toInt().coerceAtLeast(1)
            preDelayLeft = FloatArray(maxPreDelay + 1)
            preDelayRight = FloatArray(maxPreDelay + 1)
            reset()
        }

        fun setPreDelayMs(sampleRate: Int, ms: Float) {
            if (preDelayLeft.isEmpty()) return
            preDelaySamples = ((ms * 0.001f) * sampleRate).toInt().coerceIn(0, preDelayLeft.size - 1)
        }

        fun reset() {
            combLeft.forEach { it.reset() }
            combRight.forEach { it.reset() }
            allpassLeft.forEach { it.reset() }
            allpassRight.forEach { it.reset() }
            if (preDelayLeft.isNotEmpty()) {
                preDelayLeft.fill(0f)
                preDelayRight.fill(0f)
            }
            preDelayIndex = 0
            wetLeft = 0f
            wetRight = 0f
        }

        fun process(inputLeft: Float, inputRight: Float) {
            val delayedLeft: Float
            val delayedRight: Float
            if (preDelaySamples > 0 && preDelayLeft.isNotEmpty()) {
                val size = preDelayLeft.size
                val readIndex = (preDelayIndex - preDelaySamples + size) % size
                delayedLeft = preDelayLeft[readIndex]
                delayedRight = preDelayRight[readIndex]
                preDelayLeft[preDelayIndex] = inputLeft
                preDelayRight[preDelayIndex] = inputRight
                preDelayIndex = (preDelayIndex + 1) % size
            } else {
                delayedLeft = inputLeft
                delayedRight = inputRight
            }
            var left = 0f
            for (comb in combLeft) left += comb.process(delayedLeft)
            var right = 0f
            for (comb in combRight) right += comb.process(delayedRight)
            left *= COMB_MIX
            right *= COMB_MIX
            for (allpass in allpassLeft) left = allpass.process(left)
            for (allpass in allpassRight) right = allpass.process(right)
            // A little of each ear reaches the other, so the tail is wide but not hollow.
            wetLeft = (left * (1f - CROSS) + right * CROSS) * OUTPUT
            wetRight = (right * (1f - CROSS) + left * CROSS) * OUTPUT
        }

        private companion object {
            private const val FEEDBACK = 0.83f
            const val DAMP_HZ = 4_200.0
            const val COMB_MIX = 0.25f
            const val CROSS = 0.22f
            const val OUTPUT = 0.40f
            const val MAX_PRE_DELAY_MS = 30f
            val COMB_MS_LEFT = floatArrayOf(23.7f, 29.1f, 34.3f, 41.1f)
            val COMB_MS_RIGHT = floatArrayOf(25.3f, 31.1f, 36.7f, 43.9f)
            val ALLPASS_MS_LEFT = floatArrayOf(5.0f, 1.7f)
            val ALLPASS_MS_RIGHT = floatArrayOf(5.7f, 2.3f)
        }

        /** One damped comb: a short delay with feedback and a high-frequency loss. */
        private class Comb {
            private var buffer = FloatArray(0)
            private var index = 0
            private var damp = 0.5f
            private var store = 0f

            fun prepare(sampleRate: Int, ms: Float, damping: Float) {
                buffer = FloatArray(((ms * 0.001f) * sampleRate).toInt().coerceAtLeast(1))
                damp = damping
                reset()
            }

            fun reset() {
                if (buffer.isNotEmpty()) buffer.fill(0f)
                index = 0
                store = 0f
            }

            fun process(input: Float): Float {
                val output = buffer[index]
                store = output * (1f - damp) + store * damp
                buffer[index] = input + store * FEEDBACK
                index++
                if (index >= buffer.size) index = 0
                return output
            }

            private companion object {
                const val FEEDBACK = 0.83f
            }
        }

        /** One all-pass diffuser, so the tail has no ringing pattern. */
        private class Allpass {
            private var buffer = FloatArray(0)
            private var index = 0

            fun prepare(sampleRate: Int, ms: Float) {
                buffer = FloatArray(((ms * 0.001f) * sampleRate).toInt().coerceAtLeast(1))
                reset()
            }

            fun reset() {
                if (buffer.isNotEmpty()) buffer.fill(0f)
                index = 0
            }

            fun process(input: Float): Float {
                val stored = buffer[index]
                val output = stored - input
                buffer[index] = input + stored * GAIN
                index++
                if (index >= buffer.size) index = 0
                return output
            }

            private companion object {
                const val GAIN = 0.5f
            }
        }
    }

    companion object {
        const val DEFAULT_RATE_HZ = 0.10f
        const val MIN_RATE_HZ = 0.02f
        const val MAX_RATE_HZ = 2f
        private const val PCM_SCALE = 32768f
        /** 16D ring speeds: outer vocal CW, inner/middle low-mid & highs CCW. */
        private const val SIXTEEN_D_RATE_RATIO = 1.2f
        private const val MUSIC_RING_RATIO = 0.75f
        /** Speed of the overhead elevation arc for the 16D highs band. */
        private const val OVERHEAD_RATE_RATIO = 0.55f
        /** Ring widths (16D): vocal outer (100%), highs overhead (75%), low-mid inner (45%). */
        private const val VOCAL_DEPTH_SCALE = 1.0f
        private const val HIGH_DEPTH_SCALE = 0.75f
        private const val LOW_DEPTH_SCALE = 0.45f
        /** Overhead elevation cues (Blauert 8 kHz boost, 3 kHz ear-level dip, zenith narrowing). */
        private const val OVERHEAD_PEAK_HZ = 8_000f
        private const val OVERHEAD_PEAK_Q = 1.8f
        private const val OVERHEAD_PEAK_DB = 6.5f
        private const val OVERHEAD_DIP_HZ = 3_000f
        private const val OVERHEAD_DIP_Q = 1.2f
        private const val OVERHEAD_DIP_DB = -3.5f
        private const val OVERHEAD_ZENITH_NARROW = 0.65f
        private const val OVERHEAD_LIFT = 0.12f
        private const val OVERHEAD_UPDATE_FRAMES = 32
        /** Pre-delay gap between the listener and the room halo (externalization). */
        private const val GAP_MS_8D = 12f
        private const val GAP_MS_16D = 18f
        /** Room halo levels. */
        private const val CENTRE_MID_LIFT = 0.08f
        private const val CENTRE_SIDE_BOOST = 1.0f
        private const val CENTRE_WET = 0.18f
        private const val ROOM_WET_FRONT = 0.10f
        private const val ROOM_WET_BACK = 0.28f
        private const val SIXTEEN_D_WET_BOOST = 1.75f
        private const val VOICE_LOW_HZ = 220.0
        private const val VOICE_HIGH_HZ = 4_200.0
        private const val AIR_SPLIT_HZ = 6_500.0
        /** Below this the sound stays in the centre, so the kick and the sub do not fly around. */
        private const val BASS_LOCK_HZ = 150.0
        /** Gentle random drift of the orbit speed. */
        private const val RATE_WANDER = 0.04f
        private const val WANDER_SECONDS = 0.9f
        private const val WANDER_GLIDE = 0.08f
    }
}
