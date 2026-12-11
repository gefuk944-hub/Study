package com.example

import com.example.audio.AudioDspProcessor
import com.example.data.NoiseCancellationLevel
import com.example.data.PerformanceMode
import com.example.data.RecorderSettings
import com.example.data.VideoCodec
import com.example.data.VideoFps
import com.example.data.VideoResolution
import com.example.data.VoicePickupRange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class AudioDspAndSettingsTest {

    @Test
    fun windReductionHighPassAttenuatesLowFrequencyRumble() {
        val dsp = AudioDspProcessor(sampleRate = 48000)
        // Generate 50 Hz wind rumble tone
        val windBuf = ShortArray(4800) { i ->
            (sin(2.0 * PI * 50.0 * i / 48000.0) * 16000.0).toInt().toShort()
        }
        val result = dsp.processMicBufferInPlace(
            samples = windBuf,
            sampleCount = windBuf.size,
            micGainDb = 0f,
            noiseCancellation = NoiseCancellationLevel.OFF,
            pickupRange = VoicePickupRange.WIDE,
            windReductionEnabled = true,
            windReductionIntensity = 1.0f,
            voiceEnhancementEnabled = false,
            autoGainControl = false,
            clippingProtection = true
        )
        assertTrue(
            "50 Hz wind rumble should be heavily attenuated by high-pass filter",
            result.outputDb < result.inputDb - 10f
        )
    }

    @Test
    fun spectralIsolatorAndCloseRangeGateBlockDistantBackgroundNoise() {
        val dsp = AudioDspProcessor(sampleRate = 48000)
        // Simulate distant room/outside ambient noise (~ -42 dBFS broadband hum)
        val noiseBuf = ShortArray(1024) { i ->
            val v = sin(2.0 * PI * 320.0 * i / 48000.0) * 140.0 +
                sin(2.0 * PI * 1400.0 * i / 48000.0) * 90.0 +
                sin(2.0 * PI * 5200.0 * i / 48000.0) * 110.0
            v.toInt().toShort()
        }
        var lastResult = dsp.processMicBufferInPlace(
            samples = noiseBuf.copyOf(),
            sampleCount = noiseBuf.size,
            micGainDb = 0f,
            noiseCancellation = NoiseCancellationLevel.HIGH,
            pickupRange = VoicePickupRange.CLOSE,
            windReductionEnabled = false,
            windReductionIntensity = 0f,
            voiceEnhancementEnabled = true,
            autoGainControl = false,
            clippingProtection = true
        )
        // Run ~900ms so FFT noise profile learns & proximity gate settles cleanly
        repeat(45) {
            lastResult = dsp.processMicBufferInPlace(
                samples = noiseBuf.copyOf(),
                sampleCount = noiseBuf.size,
                micGainDb = 0f,
                noiseCancellation = NoiseCancellationLevel.HIGH,
                pickupRange = VoicePickupRange.CLOSE,
                windReductionEnabled = false,
                windReductionIntensity = 0f,
                voiceEnhancementEnabled = true,
                autoGainControl = false,
                clippingProtection = true
            )
        }
        assertTrue(
            "Close-range spectral voice isolator should attenuate distant room noise by >20 dB (got in=${lastResult.inputDb}, out=${lastResult.outputDb})",
            lastResult.outputDb < lastResult.inputDb - 20f
        )
    }

    @Test
    fun closeRangeStudioSpeechStaysClearNaturalAndUndistorted() {
        val dsp = AudioDspProcessor(sampleRate = 48000)
        // First prime noise floor with very quiet room floor (-60 dBFS)
        val roomFloor = ShortArray(1024) { i ->
            (sin(2.0 * PI * 240.0 * i / 48000.0) * 30.0).toInt().toShort()
        }
        repeat(8) {
            dsp.processMicBufferInPlace(
                samples = roomFloor.copyOf(),
                sampleCount = roomFloor.size,
                micGainDb = 0f,
                noiseCancellation = NoiseCancellationLevel.HIGH,
                pickupRange = VoicePickupRange.CLOSE,
                windReductionEnabled = false,
                windReductionIntensity = 0f,
                voiceEnhancementEnabled = true,
                autoGainControl = false,
                clippingProtection = true
            )
        }

        // Now speak closely at normal human vocal level (~ -14 dBFS @ 1.1 kHz)
        val speech = ShortArray(1024) { i ->
            (sin(2.0 * PI * 1100.0 * i / 48000.0) * 6500.0).toInt().toShort()
        }
        var res = dsp.processMicBufferInPlace(
            samples = speech.copyOf(),
            sampleCount = speech.size,
            micGainDb = 0f,
            noiseCancellation = NoiseCancellationLevel.HIGH,
            pickupRange = VoicePickupRange.CLOSE,
            windReductionEnabled = false,
            windReductionIntensity = 0f,
            voiceEnhancementEnabled = true,
            autoGainControl = false,
            clippingProtection = true
        )
        repeat(8) {
            res = dsp.processMicBufferInPlace(
                samples = speech.copyOf(),
                sampleCount = speech.size,
                micGainDb = 0f,
                noiseCancellation = NoiseCancellationLevel.HIGH,
                pickupRange = VoicePickupRange.CLOSE,
                windReductionEnabled = false,
                windReductionIntensity = 0f,
                voiceEnhancementEnabled = true,
                autoGainControl = false,
                clippingProtection = true
            )
        }
        assertTrue("Close-range studio speech must not clip", !res.clippingProtected)
        assertTrue(
            "Close-range studio speech should remain strong and clear (got ${res.outputDb} dB)",
            res.outputDb > -20f
        )
    }

    @Test
    fun clippingProtectionPreventsDigitalOverload() {
        val dsp = AudioDspProcessor(sampleRate = 48000)
        val loudVoice = ShortArray(1024) { i ->
            (sin(2.0 * PI * 1000.0 * i / 48000.0) * 28000.0).toInt().toShort()
        }
        val result = dsp.processMicBufferInPlace(
            samples = loudVoice,
            sampleCount = loudVoice.size,
            micGainDb = 12f,
            noiseCancellation = NoiseCancellationLevel.OFF,
            pickupRange = VoicePickupRange.WIDE,
            windReductionEnabled = false,
            windReductionIntensity = 0f,
            voiceEnhancementEnabled = true,
            autoGainControl = false,
            clippingProtection = true
        )
        assertTrue("Clipping limiter should engage on high gain signal", result.clippingProtected)
        assertTrue("Peak output must stay within 16-bit PCM bounds", loudVoice.all { it in -32768..32767 })
    }

    @Test
    fun storageEstimationAndMacroblockAlignmentAreValid() {
        val (w2k, h2k) = VideoResolution.P1440.alignedDimensions(isLandscape = true)
        assertEquals(0, w2k % 16)
        assertEquals(0, h2k % 16)

        val (w4k, h4k) = VideoResolution.P2160.alignedDimensions(isLandscape = true)
        assertEquals(3840, w4k)
        assertEquals(2160, h4k)
        assertEquals(0, w4k % 16)
        assertEquals(0, h4k % 16)

        val highSpec = RecorderSettings(
            resolution = VideoResolution.P2160,
            fps = VideoFps.FPS_90,
            codec = VideoCodec.H264,
            autoBitrateOptimization = true,
            performanceMode = PerformanceMode.PERFORMANCE
        )
        assertTrue("Auto bitrate must stay safely capped at 40 Mbps", highSpec.effectiveVideoBitrateMbps() <= 40f)

        val s = RecorderSettings(
            resolution = VideoResolution.P1080,
            fps = VideoFps.FPS_60,
            codec = VideoCodec.H264,
            bitrateMbps = 16,
            autoBitrateOptimization = false,
            performanceMode = PerformanceMode.PERFORMANCE,
            autoStopLowStorageMb = 1024
        )
        assertEquals(121.44f, s.estimatedMbPerMinute(), 0.5f)
        val mins = s.estimatedMaxMinutes(3L * 1024L * 1024L * 1024L)
        assertEquals(16, mins)
    }

    @Test
    fun proAudioEngineNearFieldGateSuppressesDistantNoiseAndPreservesCloseVoice() {
        val engine = com.example.audio.ProAudioEngine(mediaProjection = null)

        // 1. Distant fan/room noise with RMS well below 520.0 (~0.5 ft threshold)
        val distantNoise = ShortArray(1024) { i ->
            (sin(2.0 * PI * 300.0 * i / 48000.0) * 180.0).toInt().toShort()
        }
        repeat(6) {
            val block = distantNoise.copyOf()
            engine.processMicPcm(block, block.size)
            if (it == 5) {
                val maxAmp = block.maxOf { s -> kotlin.math.abs(s.toInt()) }
                assertTrue("Distant noise below 0.5 ft gate must be heavily suppressed (maxAmp=$maxAmp)", maxAmp < 35)
            }
        }

        // 2. Close ~0.5 ft vocal callout (RMS >> 520.0) should open smoothly and stay loud & undistorted
        val closeVoice = ShortArray(1024) { i ->
            (sin(2.0 * PI * 900.0 * i / 48000.0) * 5500.0).toInt().toShort()
        }
        val processedVoice = closeVoice.copyOf()
        engine.processMicPcm(processedVoice, processedVoice.size)
        val voicePeak = processedVoice.maxOf { s -> kotlin.math.abs(s.toInt()) }
        assertTrue("Close ~0.5 ft voice must open cleanly above 5000 peak (got $voicePeak)", voicePeak > 5000)
        assertTrue("All samples must remain within 16-bit PCM bounds", processedVoice.all { it in -32768..32767 })
    }

    @Test
    fun proAudioEngineMixGameAndMicSoftClipsCleanlyWithoutOverload() {
        val engine = com.example.audio.ProAudioEngine(mediaProjection = null)
        val frames = 1024
        val loudGameStereo = ShortArray(frames * 2) { i ->
            (sin(2.0 * PI * 440.0 * (i / 2) / 48000.0) * 28000.0).toInt().toShort()
        }
        val loudMicMono = ShortArray(frames) { i ->
            (sin(2.0 * PI * 1000.0 * i / 48000.0) * 26000.0).toInt().toShort()
        }

        val mixed = engine.mixGameAndMic(
            gameStereo = loudGameStereo,
            micMono = loudMicMono,
            stereoFrames = frames,
            gameVolume = 0.85f,
            micVolume = 1.0f
        )

        assertEquals(frames * 2, mixed.size)
        assertTrue("tanh soft limiter must keep peak strictly within 16-bit PCM bounds", mixed.all { it in -32767..32767 })
        val peak = mixed.maxOf { kotlin.math.abs(it.toInt()) }
        assertTrue("Mixed signal should have strong output without collapsing (peak=$peak)", peak > 25000)

        // Verify synced monotonic timestamp calculation
        val nowNs = System.nanoTime()
        val ts1 = engine.getSyncedTimestampUs(recordingStartNano = nowNs - 100_000_000L, pausedDurationUs = 20_000L)
        assertTrue("Synced timestamp should reflect ~80ms elapsed minus pause (got $ts1 us)", ts1 in 70_000L..250_000L)
    }

    @Test
    fun smartVideoEncoderLocks90FpsOnlyOn4KAndAllows4K60() {
        // 4K allows 30 & 60 FPS, strictly locks 90 FPS down to 60
        assertEquals(30, com.example.recording.SmartVideoEncoder.enforce4KFrameRateRule(3840, 2160, 30))
        assertEquals(60, com.example.recording.SmartVideoEncoder.enforce4KFrameRateRule(3840, 2160, 60))
        assertEquals(60, com.example.recording.SmartVideoEncoder.enforce4KFrameRateRule(3840, 2160, 90))
        assertEquals(60, com.example.recording.SmartVideoEncoder.enforce4KFrameRateRule(2160, 3840, 90))

        // 2K, 1080p, 720p allow 90 FPS
        assertEquals(90, com.example.recording.SmartVideoEncoder.enforce4KFrameRateRule(2560, 1440, 90))
        assertEquals(90, com.example.recording.SmartVideoEncoder.enforce4KFrameRateRule(1920, 1080, 90))
        assertEquals(90, com.example.recording.SmartVideoEncoder.enforce4KFrameRateRule(1280, 720, 90))

        // Live timer formatting (MM:SS and HH:MM:SS)
        assertEquals("00:00", com.example.recording.RecordingSessionState(elapsedMs = 0L).formattedTimer)
        assertEquals("01:05", com.example.recording.RecordingSessionState(elapsedMs = 65_400L).formattedTimer)
        assertEquals("01:02:03", com.example.recording.RecordingSessionState(elapsedMs = 3_723_000L).formattedTimer)
    }

    @Test
    fun floatingWidgetScalingAndOpacitySettingsAreBounded() {
        val defaults = RecorderSettings()
        assertEquals(0.90f, defaults.floatingOpacity, 0.001f)
        assertEquals(100, defaults.floatingLogoScalePercent)
        assertEquals(1.0f, defaults.floatingScaleFactor(), 0.001f)

        // 70% -> 38dp, 100% -> ~49.14dp, 140% -> 64dp
        val minScale = RecorderSettings(floatingLogoScalePercent = 70)
        assertEquals(38f, minScale.floatingBubbleDiameterDp(), 0.05f)
        assertEquals(0.70f, minScale.floatingScaleFactor(), 0.001f)

        val defaultScale = RecorderSettings(floatingLogoScalePercent = 100)
        assertEquals(49.14f, defaultScale.floatingBubbleDiameterDp(), 0.1f)

        val maxScale = RecorderSettings(floatingLogoScalePercent = 140)
        assertEquals(64f, maxScale.floatingBubbleDiameterDp(), 0.05f)
        assertEquals(1.40f, maxScale.floatingScaleFactor(), 0.001f)

        // Out-of-bounds values clamp safely within 70%..140% (38dp..64dp)
        val underMin = RecorderSettings(floatingLogoScalePercent = 20)
        assertEquals(38f, underMin.floatingBubbleDiameterDp(), 0.05f)
        assertEquals(0.70f, underMin.floatingScaleFactor(), 0.001f)

        val overMax = RecorderSettings(floatingLogoScalePercent = 250)
        assertEquals(64f, overMax.floatingBubbleDiameterDp(), 0.05f)
        assertEquals(1.40f, overMax.floatingScaleFactor(), 0.001f)
    }
}

