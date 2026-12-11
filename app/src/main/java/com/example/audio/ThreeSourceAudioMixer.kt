package com.example.audio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Process
import android.util.Log
import androidx.core.content.ContextCompat
import com.example.data.NoiseCancellationLevel
import com.example.data.RecorderSettings
import com.example.data.VoicePickupRange
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

enum class AudioSourceRuntimeStatus(val label: String) {
    ACTIVE("Active"),
    COMBINED_WITH_GAME("Game + Team Active"),
    MUTED("Muted"),
    DISABLED("Off"),
    NO_SIGNAL_OR_BLOCKED("Waiting / Silent"),
    UNSUPPORTED_ANDROID_VERSION("Requires Android 10+"),
    PERMISSION_MISSING("Permission Required")
}

data class LiveAudioTelemetry(
    val gameLevel: Float = 0f,
    val micLevel: Float = 0f,
    val teamLevel: Float = 0f,
    val gameStatus: AudioSourceRuntimeStatus = AudioSourceRuntimeStatus.DISABLED,
    val micStatus: AudioSourceRuntimeStatus = AudioSourceRuntimeStatus.DISABLED,
    val teamStatus: AudioSourceRuntimeStatus = AudioSourceRuntimeStatus.DISABLED,
    val teamVoiceNote: String = ""
)

/**
 * Lock-free-style synchronized PCM ring buffer used ONLY for the secondary Game Audio stream
 * when the mixer loop is hardware-clocked directly by the Microphone AudioRecord.
 */
private class GamePcmRingBuffer(private val capacityShorts: Int) {
    private val ring = ShortArray(capacityShorts)
    private var writePos = 0
    private var readPos = 0
    private var count = 0

    @Synchronized
    fun write(data: ShortArray, length: Int) {
        if (length <= 0) return
        if (length >= capacityShorts) {
            System.arraycopy(data, length - capacityShorts, ring, 0, capacityShorts)
            readPos = 0
            writePos = 0
            count = capacityShorts
            return
        }
        val overflow = (count + length) - capacityShorts
        if (overflow > 0) {
            readPos = (readPos + overflow) % capacityShorts
            count -= overflow
        }
        var remaining = length
        var srcIdx = 0
        while (remaining > 0) {
            val chunk = minOf(remaining, capacityShorts - writePos)
            System.arraycopy(data, srcIdx, ring, writePos, chunk)
            writePos = (writePos + chunk) % capacityShorts
            srcIdx += chunk
            remaining -= chunk
        }
        count += length
    }

    @Synchronized
    fun readExactOrZero(dest: ShortArray, length: Int): Boolean {
        if (count < length) {
            dest.fill(0, 0, length)
            return false
        }
        var remaining = length
        var dstIdx = 0
        while (remaining > 0) {
            val chunk = minOf(remaining, capacityShorts - readPos)
            System.arraycopy(ring, readPos, dest, dstIdx, chunk)
            readPos = (readPos + chunk) % capacityShorts
            dstIdx += chunk
            remaining -= chunk
        }
        count -= length
        return true
    }

    @Synchronized
    fun clear() {
        writePos = 0
        readPos = 0
        count = 0
    }
}

/**
 * Hardware-Clocked ProAudioEngine Mixer for Zero Recorder.
 *
 * Pipeline:
 * 1. ProAudioEngine hardware setup: Android 10+ Stereo Game + Teammates capture +
 *    Near-Field Microphone with Hardware NoiseSuppressor & AcousticEchoCanceler.
 * 2. Hardware-clocked blocking read in exact 1024-sample AAC-LC blocks (zero jitter / underrun).
 * 3. Studio Vocal Chain: AudioDspProcessor (110 Hz HPF + 512-pt FFT SpectralVoiceIsolator +
 *    Anti-Heavy 260 Hz Cut + 3.5 kHz Clarity EQ) -> ProAudioEngine.processMicPcm (~0.5 ft smooth
 *    near-field gate + tanh soft limiter).
 * 4. ProAudioEngine.mixGameAndMic: Clean Stereo Game + Mono Mic mix with tanh soft-clip headroom.
 * 5. ProAudioEngine.getSyncedTimestampUs: Monotonic System.nanoTime() video-clock synchronization
 *    with drift correction and pause/resume continuity.
 */
class ThreeSourceAudioMixer(
    private val context: Context,
    private val mediaProjection: MediaProjection?,
    private val initialSettings: RecorderSettings,
    private val onEncodedAudioReady: (ByteBuffer, MediaCodec.BufferInfo) -> Unit,
    private val onAudioFormatChanged: (MediaFormat) -> Unit,
    private val onTelemetryUpdate: (LiveAudioTelemetry) -> Unit
) {
    companion object {
        private const val TAG = "ZeroProAudioMixer"
        const val SAMPLE_RATE = ProAudioEngine.SAMPLE_RATE
        const val CHANNEL_COUNT = 2
        const val BITRATE = 192_000
        private const val AAC_FRAME_SAMPLES = 1024
        private const val STEREO_FRAME_SHORTS = AAC_FRAME_SAMPLES * CHANNEL_COUNT
        private const val AAC_FRAME_DURATION_US = (AAC_FRAME_SAMPLES * 1_000_000L) / SAMPLE_RATE
    }

    @Volatile
    private var settings: RecorderSettings = initialSettings

    @Volatile
    private var isPaused: Boolean = false

    private val isRunning = AtomicBoolean(false)
    private val proAudioEngine = ProAudioEngine(mediaProjection)

    private var gameCaptureThread: Thread? = null
    private var mixerThread: Thread? = null
    private var audioEncoder: MediaCodec? = null

    private val gameRing = GamePcmRingBuffer(STEREO_FRAME_SHORTS * 10)

    // Pre-allocated reusable buffers for zero GC allocations inside the real-time audio loop
    private val gameCaptureBuf = ShortArray(STEREO_FRAME_SHORTS)
    private val gameMixBuf = ShortArray(STEREO_FRAME_SHORTS)
    private val micMixBuf = ShortArray(AAC_FRAME_SAMPLES)
    private val mixedShortsBuf = ShortArray(STEREO_FRAME_SHORTS)
    private val mixedBytesBuf = ByteArray(STEREO_FRAME_SHORTS * 2)
    private val encoderBufferInfo = MediaCodec.BufferInfo()
    private val outputCopyInfo = MediaCodec.BufferInfo()

    @Volatile private var gameStatus = AudioSourceRuntimeStatus.DISABLED
    @Volatile private var micStatus = AudioSourceRuntimeStatus.DISABLED
    @Volatile private var teamVoiceNote = ""

    fun updateSettings(newSettings: RecorderSettings) {
        settings = newSettings
    }

    fun setPaused(paused: Boolean) {
        isPaused = paused
        if (paused) gameRing.clear()
    }

    fun hasAnyActiveSource(): Boolean =
        proAudioEngine.gameAudioRecord != null || proAudioEngine.micAudioRecord != null

    fun start(
        recordingStartNanoProvider: () -> Long,
        pausedDurationUsProvider: () -> Long
    ): Boolean {
        if (isRunning.getAndSet(true)) return true

        val hasMicPerm = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        val s = settings
        val canCaptureGame = s.gameAudioEnabled &&
            hasMicPerm &&
            mediaProjection != null &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        val canCaptureMic = s.micEnabled && hasMicPerm

        val enableHwNs = s.noiseCancellation != NoiseCancellationLevel.OFF
        val enableHwAec = s.echoReduction || s.gameAudioEnabled

        proAudioEngine.setupAudioRecords(
            recordGameAudio = canCaptureGame,
            recordMic = canCaptureMic,
            micAudioSource = s.micSource.androidSource,
            enableHardwareNs = enableHwNs,
            enableHardwareAec = enableHwAec
        )

        updateInitialStatuses(hasMicPerm, s)

        if (!hasAnyActiveSource()) {
            Log.w(TAG, "No audio sources available; continuing video-only")
            emitTelemetry(0f, 0f)
            isRunning.set(false)
            return false
        }

        if (!setupAacEncoder()) {
            releaseAll()
            isRunning.set(false)
            return false
        }

        emitTelemetry(0f, 0f)

        val activeGame = proAudioEngine.gameAudioRecord
        val activeMic = proAudioEngine.micAudioRecord

        // When both Mic and Game are active, Game runs on its own urgent blocking producer thread
        // while Mixer clocks directly from Mic's hardware AudioRecord.read() (zero voice glitches).
        if (activeMic != null && activeGame != null) {
            gameCaptureThread = Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                runCatching { activeGame.startRecording() }
                while (isRunning.get()) {
                    val read = activeGame.read(gameCaptureBuf, 0, gameCaptureBuf.size, AudioRecord.READ_BLOCKING)
                    if (read > 0 && !isPaused) {
                        gameRing.write(gameCaptureBuf, read)
                    } else if (read < 0) {
                        break
                    }
                }
            }, "ZeroRec-GameAudioIn").apply { start() }
        }

        mixerThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            runHardwareClockedMixLoop(recordingStartNanoProvider, pausedDurationUsProvider)
        }, "ZeroRec-ProAudioMixer").apply { start() }

        return true
    }

    private fun updateInitialStatuses(hasMicPerm: Boolean, s: RecorderSettings) {
        if (!s.gameAudioEnabled) {
            gameStatus = AudioSourceRuntimeStatus.DISABLED
            teamVoiceNote = "Game & Teammates audio is turned off."
        } else if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            gameStatus = AudioSourceRuntimeStatus.UNSUPPORTED_ANDROID_VERSION
            teamVoiceNote = "Internal Game & Teammate audio requires Android 10 (API 29) or newer."
        } else if (!hasMicPerm) {
            gameStatus = AudioSourceRuntimeStatus.PERMISSION_MISSING
            teamVoiceNote = "Android requires Microphone permission for internal Game Audio capture."
        } else if (proAudioEngine.gameAudioRecord != null) {
            gameStatus = when {
                s.gameAudioMuted -> AudioSourceRuntimeStatus.MUTED
                proAudioEngine.capturesVoiceChatUsage -> AudioSourceRuntimeStatus.COMBINED_WITH_GAME
                else -> AudioSourceRuntimeStatus.ACTIVE
            }
            teamVoiceNote = proAudioEngine.gameCaptureModeNote
        } else {
            gameStatus = AudioSourceRuntimeStatus.NO_SIGNAL_OR_BLOCKED
            teamVoiceNote = proAudioEngine.gameCaptureModeNote.ifBlank {
                "Could not initialize internal audio capture on this device."
            }
        }

        micStatus = when {
            !s.micEnabled -> AudioSourceRuntimeStatus.DISABLED
            !hasMicPerm -> AudioSourceRuntimeStatus.PERMISSION_MISSING
            proAudioEngine.micAudioRecord == null -> AudioSourceRuntimeStatus.NO_SIGNAL_OR_BLOCKED
            s.micMuted -> AudioSourceRuntimeStatus.MUTED
            else -> AudioSourceRuntimeStatus.ACTIVE
        }
    }

    private fun setupAacEncoder(): Boolean {
        return try {
            val format = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC,
                SAMPLE_RATE,
                CHANNEL_COUNT
            ).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, BITRATE)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, STEREO_FRAME_SHORTS * 4)
            }
            val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            audioEncoder = codec
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize AAC encoder", e)
            false
        }
    }

    private fun runHardwareClockedMixLoop(
        recordingStartNanoProvider: () -> Long,
        pausedDurationUsProvider: () -> Long
    ) {
        val gameBuf = gameMixBuf
        val micBuf = micMixBuf
        val mixedShorts = mixedShortsBuf
        val mixedBytes = mixedBytesBuf

        val dsp = AudioDspProcessor(SAMPLE_RATE)
        val bufferInfo = encoderBufferInfo

        val activeMic = proAudioEngine.micAudioRecord
        val activeGame = proAudioEngine.gameAudioRecord

        if (activeMic != null) {
            runCatching { activeMic.startRecording() }
        } else if (activeGame != null) {
            runCatching { activeGame.startRecording() }
        }

        var audioBasePtsUs = -1L
        var framesSinceAnchor = 0L
        var lastAudioPtsUs = -1L
        var wasPaused = false
        var telemetryTick = 0
        var smoothDuckGain = 1.0f

        try {
            while (isRunning.get()) {
                var micHasFrame = false
                var gameHasFrame = false

                // Master hardware clock: read exact 1024-sample block directly from primary AudioRecord
                if (activeMic != null) {
                    val read = readFullyBlocking(activeMic, micBuf, AAC_FRAME_SAMPLES)
                    if (read <= 0) break
                    micHasFrame = true
                    if (activeGame != null) {
                        gameHasFrame = gameRing.readExactOrZero(gameBuf, STEREO_FRAME_SHORTS)
                    } else {
                        gameBuf.fill(0)
                    }
                } else if (activeGame != null) {
                    val read = readFullyBlocking(activeGame, gameBuf, STEREO_FRAME_SHORTS)
                    if (read <= 0) break
                    gameHasFrame = true
                    micBuf.fill(0)
                } else {
                    break
                }

                if (isPaused) {
                    wasPaused = true
                    if (telemetryTick++ % 5 == 0) emitTelemetry(0f, 0f)
                    continue
                }

                val s = settings

                // 1. Studio Mic Chain: AudioDspProcessor (HPF + Spectral FFT + Anti-Mud Clarity EQ)
                //    followed by ProAudioEngine.processMicPcm (~0.5 ft smooth near-field gate + tanh limiter)
                val micActive = micHasFrame && s.micEnabled && !s.micMuted
                val micOutLevel = if (micActive) {
                    dsp.processMicBufferInPlace(
                        samples = micBuf,
                        sampleCount = AAC_FRAME_SAMPLES,
                        micGainDb = s.micGainDb,
                        noiseCancellation = s.noiseCancellation,
                        windReductionEnabled = s.windReductionEnabled,
                        windReductionIntensity = s.windReductionIntensity,
                        voiceEnhancementEnabled = s.voiceEnhancementEnabled,
                        autoGainControl = s.autoGainControl,
                        clippingProtection = s.clippingProtection,
                        pickupRange = s.voicePickupRange
                    )

                    val applyNearFieldGate =
                        !(s.noiseCancellation == NoiseCancellationLevel.OFF &&
                            s.voicePickupRange == VoicePickupRange.WIDE)
                    proAudioEngine.processMicPcm(
                        micSamples = micBuf,
                        count = AAC_FRAME_SAMPLES,
                        nearFieldThreshold = ProAudioEngine.thresholdForPickupRange(s.voicePickupRange),
                        applyNearFieldGate = applyNearFieldGate,
                        vocalBoost = if (s.voiceEnhancementEnabled) 1.12f else 1.0f,
                        applySoftLimiter = s.clippingProtection
                    )

                    AudioDspProcessor.computeBufferRmsNormalized(micBuf, AAC_FRAME_SAMPLES)
                } else {
                    micBuf.fill(0)
                    proAudioEngine.resetGate()
                    0f
                }

                // 2. Measure untouched Game & Teammates Stereo RMS
                val gameActive = gameHasFrame && s.gameAudioEnabled && !s.gameAudioMuted
                val gameLevel = if (gameActive) {
                    AudioDspProcessor.computeBufferRmsNormalized(gameBuf, STEREO_FRAME_SHORTS)
                } else 0f

                if (activeMic != null) {
                    micStatus = if (s.micMuted || !s.micEnabled) {
                        AudioSourceRuntimeStatus.MUTED
                    } else {
                        AudioSourceRuntimeStatus.ACTIVE
                    }
                }
                if (activeGame != null) {
                    gameStatus = when {
                        s.gameAudioMuted || !s.gameAudioEnabled -> AudioSourceRuntimeStatus.MUTED
                        proAudioEngine.capturesVoiceChatUsage -> AudioSourceRuntimeStatus.COMBINED_WITH_GAME
                        else -> AudioSourceRuntimeStatus.ACTIVE
                    }
                }

                // 3. Smart Voice Balance: smoothly duck game audio slightly while user speaks
                val userSpeaking = micOutLevel > 0.16f
                val targetDuck = if (s.smartVoiceBalance && userSpeaking) 0.72f else 1.0f
                val duckCoeff = if (targetDuck < smoothDuckGain) 0.22f else 0.045f
                smoothDuckGain += duckCoeff * (targetDuck - smoothDuckGain)

                val gameGain = if (gameActive) s.gameAudioVolume * smoothDuckGain else 0f
                val micGain = if (micActive) s.micVolume else 0f

                // 4. ProAudioEngine Stereo Game + Mono Mic Mix with tanh soft-clip protection
                proAudioEngine.mixGameAndMic(
                    gameStereo = gameBuf,
                    micMono = micBuf,
                    stereoFrames = AAC_FRAME_SAMPLES,
                    gameVolume = gameGain,
                    micVolume = micGain,
                    applySoftLimiter = s.clippingProtection,
                    outBuffer = mixedShorts
                )

                for (i in 0 until STEREO_FRAME_SHORTS) {
                    val sample = mixedShorts[i].toInt()
                    val bIdx = i * 2
                    mixedBytes[bIdx] = (sample and 0xFF).toByte()
                    mixedBytes[bIdx + 1] = ((sample ushr 8) and 0xFF).toByte()
                }

                // 5. Video-clocked synced PTS via ProAudioEngine.getSyncedTimestampUs
                val startNano = recordingStartNanoProvider()
                val pausedUs = pausedDurationUsProvider()
                val wallSyncedUs = proAudioEngine.getSyncedTimestampUs(startNano, pausedUs)

                if (audioBasePtsUs < 0L || wasPaused) {
                    audioBasePtsUs = if (lastAudioPtsUs >= 0L) {
                        maxOf(wallSyncedUs, lastAudioPtsUs + AAC_FRAME_DURATION_US)
                    } else {
                        wallSyncedUs
                    }
                    framesSinceAnchor = 0L
                    wasPaused = false
                }

                var candidatePtsUs =
                    audioBasePtsUs + (framesSinceAnchor * AAC_FRAME_SAMPLES * 1_000_000L) / SAMPLE_RATE
                // Re-anchor smoothly only if drift exceeds 65ms (e.g. OS scheduling hiccup)
                if (abs(wallSyncedUs - candidatePtsUs) > 65_000L) {
                    audioBasePtsUs = maxOf(wallSyncedUs, lastAudioPtsUs + AAC_FRAME_DURATION_US)
                    framesSinceAnchor = 0L
                    candidatePtsUs = audioBasePtsUs
                }
                val ptsUs = if (lastAudioPtsUs >= 0L) {
                    maxOf(candidatePtsUs, lastAudioPtsUs + 1000L)
                } else {
                    candidatePtsUs.coerceAtLeast(0L)
                }
                lastAudioPtsUs = ptsUs
                framesSinceAnchor++

                val codec = audioEncoder ?: break
                val inputIndex = codec.dequeueInputBuffer(15_000L)
                if (inputIndex >= 0) {
                    val inputBuffer = codec.getInputBuffer(inputIndex)
                    inputBuffer?.clear()
                    inputBuffer?.put(mixedBytes)
                    codec.queueInputBuffer(inputIndex, 0, mixedBytes.size, ptsUs, 0)
                }

                drainEncoder(codec, bufferInfo, endOfStream = false)

                if (telemetryTick++ % 8 == 0) {
                    emitTelemetry(gameLevel = gameLevel, micLevel = micOutLevel)
                }
            }

            audioEncoder?.let { codec ->
                val inIdx = codec.dequeueInputBuffer(15_000L)
                if (inIdx >= 0) {
                    val eosPtsUs = (lastAudioPtsUs + AAC_FRAME_DURATION_US).coerceAtLeast(0L)
                    codec.queueInputBuffer(inIdx, 0, 0, eosPtsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                }
                drainEncoder(codec, bufferInfo, endOfStream = true)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error in ProAudioEngine hardware-clocked audio loop", e)
        } finally {
            releaseAll()
            emitTelemetry(0f, 0f)
        }
    }

    private fun readFullyBlocking(rec: AudioRecord, dest: ShortArray, targetShorts: Int): Int {
        var filled = 0
        while (filled < targetShorts && isRunning.get()) {
            val n = rec.read(dest, filled, targetShorts - filled, AudioRecord.READ_BLOCKING)
            if (n <= 0) return n
            filled += n
        }
        return filled
    }

    private fun drainEncoder(codec: MediaCodec, bufferInfo: MediaCodec.BufferInfo, endOfStream: Boolean) {
        val timeoutUs = if (endOfStream) 15_000L else 0L
        while (true) {
            val outIndex = codec.dequeueOutputBuffer(bufferInfo, timeoutUs)
            when {
                outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream) break
                }
                outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    onAudioFormatChanged(codec.outputFormat)
                }
                outIndex >= 0 -> {
                    val outBuf = codec.getOutputBuffer(outIndex)
                    if (outBuf != null && bufferInfo.size > 0 &&
                        (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                    ) {
                        outBuf.position(bufferInfo.offset)
                        outBuf.limit(bufferInfo.offset + bufferInfo.size)
                        outputCopyInfo.set(
                            bufferInfo.offset,
                            bufferInfo.size,
                            bufferInfo.presentationTimeUs,
                            bufferInfo.flags
                        )
                        onEncodedAudioReady(outBuf, outputCopyInfo)
                    }
                    codec.releaseOutputBuffer(outIndex, false)
                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                }
            }
        }
    }

    private fun emitTelemetry(gameLevel: Float, micLevel: Float) {
        onTelemetryUpdate(
            LiveAudioTelemetry(
                gameLevel = gameLevel,
                micLevel = micLevel,
                teamLevel = gameLevel,
                gameStatus = gameStatus,
                micStatus = micStatus,
                teamStatus = gameStatus,
                teamVoiceNote = teamVoiceNote
            )
        )
    }

    fun stop() {
        isRunning.set(false)
        runCatching { proAudioEngine.gameAudioRecord?.stop() }
        runCatching { proAudioEngine.micAudioRecord?.stop() }
        runCatching { gameCaptureThread?.join(800) }
        runCatching { mixerThread?.join(1500) }
        gameCaptureThread = null
        mixerThread = null
        releaseAll()
    }

    private fun releaseAll() {
        proAudioEngine.release()
        runCatching { audioEncoder?.stop() }
        runCatching { audioEncoder?.release() }
        audioEncoder = null
        gameRing.clear()
    }
}
