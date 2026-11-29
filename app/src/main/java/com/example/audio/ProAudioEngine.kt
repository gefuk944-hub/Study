package com.example.audio

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.media.projection.MediaProjection
import android.os.Build
import com.example.data.VoicePickupRange
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * ProAudioEngine for Zero Recorder:
 * - Zero-delay Android 10+ Stereo Internal Game + Teammates Audio capture (48 kHz)
 * - Near-field (~0.5 ft / 15 cm) Microphone capture with Hardware NoiseSuppressor & AcousticEchoCanceler
 * - Smooth per-sample near-field RMS noise gate + tanh soft limiter (eliminates distant fan/crowd noise and harsh "ghichpi" clipping)
 * - Clean Stereo Game + Mono Mic mixer with tanh soft-clip headroom protection
 * - Monotonic System.nanoTime() video-synced timestamping for zero A/V drift
 */
class ProAudioEngine(
    private val mediaProjection: MediaProjection? = null
) {
    companion object {
        const val SAMPLE_RATE = 48000
        const val CHANNEL_CONFIG_GAME = AudioFormat.CHANNEL_IN_STEREO
        const val CHANNEL_CONFIG_MIC = AudioFormat.CHANNEL_IN_MONO
        const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
        const val NEAR_FIELD_THRESHOLD_CLOSE = 520.0   // ~0.5 ft (15 cm) mouth-to-mic focus
        const val NEAR_FIELD_THRESHOLD_NORMAL = 300.0  // standard handheld gaming distance
        const val NEAR_FIELD_THRESHOLD_WIDE = 130.0    // relaxed pickup

        fun thresholdForPickupRange(range: VoicePickupRange): Double = when (range) {
            VoicePickupRange.CLOSE -> NEAR_FIELD_THRESHOLD_CLOSE
            VoicePickupRange.NORMAL -> NEAR_FIELD_THRESHOLD_NORMAL
            VoicePickupRange.WIDE -> NEAR_FIELD_THRESHOLD_WIDE
        }
    }

    private var gameRecord: AudioRecord? = null
    private var micRecord: AudioRecord? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var echoCanceler: AcousticEchoCanceler? = null

    val gameAudioRecord: AudioRecord? get() = gameRecord
    val micAudioRecord: AudioRecord? get() = micRecord

    var hasHardwareNs: Boolean = false
        private set
    var hasHardwareAec: Boolean = false
        private set
    var capturesVoiceChatUsage: Boolean = false
        private set
    var gameCaptureModeNote: String = ""
        private set

    // Envelope variable for smooth ~0.5 ft near-field noise gate (prevents choppy words)
    private var gateGain = 0.0f

    @SuppressLint("MissingPermission")
    fun setupAudioRecords(
        recordGameAudio: Boolean,
        recordMic: Boolean,
        micAudioSource: Int = MediaRecorder.AudioSource.VOICE_COMMUNICATION,
        enableHardwareNs: Boolean = true,
        enableHardwareAec: Boolean = true
    ) {
        release()

        // 1. Internal Game & Teammates Audio (Android 10+ Zero-Delay Stereo Capture)
        if (recordGameAudio && mediaProjection != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val minGameBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                CHANNEL_CONFIG_GAME,
                AUDIO_FORMAT
            ).coerceAtLeast(1024 * 2 * 4)

            val stereoFormat = AudioFormat.Builder()
                .setEncoding(AUDIO_FORMAT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(CHANNEL_CONFIG_GAME)
                .build()

            // First try unified Game + Media + Teammates Voice Chat capture
            val unifiedConfig = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .addMatchingUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .addMatchingUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING)
                .build()

            var builtGame = tryCreatePlaybackRecord(stereoFormat, minGameBuf * 3, unifiedConfig)
            if (builtGame != null) {
                gameRecord = builtGame
                capturesVoiceChatUsage = true
                gameCaptureModeNote = "Capturing Game Audio + Teammate Voice Chat together in 48 kHz Stereo."
            } else {
                // Fallback matching core USAGE_GAME + USAGE_MEDIA if OEM restricts voice-call capture
                val standardConfig = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .build()
                builtGame = tryCreatePlaybackRecord(stereoFormat, minGameBuf * 3, standardConfig)
                if (builtGame != null) {
                    gameRecord = builtGame
                    capturesVoiceChatUsage = false
                    gameCaptureModeNote = "Internal 48 kHz Stereo Game Audio active (OEM restricts OS call-voice capture)."
                } else {
                    capturesVoiceChatUsage = false
                    gameCaptureModeNote = "Could not initialize internal audio capture on this device."
                }
            }
        }

        // 2. Near-Field Mic Setup (~0.5 ft Voice Focus + Hardware DSP)
        if (recordMic) {
            val minMicBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                CHANNEL_CONFIG_MIC,
                AUDIO_FORMAT
            ).coerceAtLeast(1024 * 4)

            val primaryMic = tryCreateMicRecord(micAudioSource, minMicBuf * 4)
            micRecord = primaryMic ?: if (micAudioSource != MediaRecorder.AudioSource.MIC) {
                tryCreateMicRecord(MediaRecorder.AudioSource.MIC, minMicBuf * 4)
            } else {
                null
            }

            micRecord?.audioSessionId?.let { sessionId ->
                if (enableHardwareNs && NoiseSuppressor.isAvailable()) {
                    noiseSuppressor = runCatching {
                        NoiseSuppressor.create(sessionId)?.apply { enabled = true }
                    }.getOrNull()
                    hasHardwareNs = noiseSuppressor?.enabled == true
                }
                if (enableHardwareAec && AcousticEchoCanceler.isAvailable()) {
                    echoCanceler = runCatching {
                        AcousticEchoCanceler.create(sessionId)?.apply { enabled = true }
                    }.getOrNull()
                    hasHardwareAec = echoCanceler?.enabled == true
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun tryCreatePlaybackRecord(
        format: AudioFormat,
        bufferSizeBytes: Int,
        config: AudioPlaybackCaptureConfiguration
    ): AudioRecord? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val rec = runCatching {
            AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufferSizeBytes)
                .setAudioPlaybackCaptureConfig(config)
                .build()
        }.getOrNull()
        return if (rec != null && rec.state == AudioRecord.STATE_INITIALIZED) {
            rec
        } else {
            runCatching { rec?.release() }
            null
        }
    }

    @SuppressLint("MissingPermission")
    private fun tryCreateMicRecord(source: Int, bufferSizeBytes: Int): AudioRecord? {
        val rec = runCatching {
            AudioRecord(
                source,
                SAMPLE_RATE,
                CHANNEL_CONFIG_MIC,
                AUDIO_FORMAT,
                bufferSizeBytes
            )
        }.getOrNull()
        return if (rec != null && rec.state == AudioRecord.STATE_INITIALIZED) {
            rec
        } else {
            runCatching { rec?.release() }
            null
        }
    }

    fun resetGate() {
        gateGain = 0.0f
    }

    /**
     * Near-field (~0.5 ft / 15 cm) smooth RMS noise gate + soft limiter.
     * Suppresses distant noise (fan/crowd/outside sounds) while keeping close speech natural
     * and preventing harsh digital clipping ("ghichpi") during loud callouts.
     */
    fun processMicPcm(
        micSamples: ShortArray,
        count: Int,
        nearFieldThreshold: Double = NEAR_FIELD_THRESHOLD_CLOSE,
        applyNearFieldGate: Boolean = true,
        vocalBoost: Float = 1.25f,
        applySoftLimiter: Boolean = true
    ) {
        if (count <= 0) return

        var sumSquares = 0.0
        for (i in 0 until count) {
            val s = micSamples[i].toDouble()
            sumSquares += s * s
        }
        val rms = sqrt(sumSquares / count.coerceAtLeast(1))

        val targetGain = if (!applyNearFieldGate || rms >= nearFieldThreshold) 1.0f else 0.04f

        for (i in 0 until count) {
            // Smooth attack/release so words never get cut abruptly
            val coeff = if (targetGain > gateGain) 0.15f else 0.002f
            gateGain += coeff * (targetGain - gateGain)

            val effectiveGain = if (applyNearFieldGate) gateGain * vocalBoost else vocalBoost
            val gated = micSamples[i] * effectiveGain

            val sampleOut = if (applySoftLimiter) {
                // Soft limiter (tanh) prevents harsh digital clipping ("ghichpi")
                (tanh(gated / 32768.0) * 32767.0).toInt()
            } else {
                gated.toInt()
            }
            micSamples[i] = sampleOut.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
    }

    /**
     * Mixes Stereo Game Audio + Mono Mic Audio cleanly without distortion.
     * Uses tanh soft-clip protection so loud gunfire + vocal callouts stay crystal clear.
     */
    fun mixGameAndMic(
        gameStereo: ShortArray,
        micMono: ShortArray,
        stereoFrames: Int,
        gameVolume: Float = 0.85f,
        micVolume: Float = 1.0f,
        applySoftLimiter: Boolean = true,
        outBuffer: ShortArray? = null
    ): ShortArray {
        val requiredShorts = stereoFrames * 2
        val out = if (outBuffer != null && outBuffer.size >= requiredShorts) {
            outBuffer
        } else {
            ShortArray(requiredShorts)
        }
        for (i in 0 until stereoFrames) {
            val micVal = if (i < micMono.size) micMono[i] * micVolume else 0f
            val leftRaw = gameStereo[i * 2] * gameVolume + micVal
            val rightRaw = gameStereo[i * 2 + 1] * gameVolume + micVal

            val outL = if (applySoftLimiter) {
                (tanh(leftRaw / 32768.0) * 32767.0).toInt()
            } else {
                leftRaw.toInt()
            }
            val outR = if (applySoftLimiter) {
                (tanh(rightRaw / 32768.0) * 32767.0).toInt()
            } else {
                rightRaw.toInt()
            }

            out[i * 2] = outL.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            out[i * 2 + 1] = outR.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        return out
    }

    /**
     * Monotonic timestamp clocked with System.nanoTime() / 1000L — matching VirtualDisplay
     * video frames so Audio & Video stay locked with zero sync delay (including after Pause/Resume).
     */
    fun getSyncedTimestampUs(
        recordingStartNano: Long = 0L,
        pausedDurationUs: Long = 0L
    ): Long {
        val nowUs = System.nanoTime() / 1000L
        if (recordingStartNano <= 0L) return nowUs
        val startUs = recordingStartNano / 1000L
        return (nowUs - startUs - pausedDurationUs).coerceAtLeast(0L)
    }

    fun release() {
        runCatching { noiseSuppressor?.release() }; noiseSuppressor = null; hasHardwareNs = false
        runCatching { echoCanceler?.release() }; echoCanceler = null; hasHardwareAec = false
        runCatching { gameRecord?.stop() }
        runCatching { gameRecord?.release() }; gameRecord = null
        runCatching { micRecord?.stop() }
        runCatching { micRecord?.release() }; micRecord = null
    }
}
