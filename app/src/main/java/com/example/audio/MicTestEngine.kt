package com.example.audio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import androidx.core.content.ContextCompat
import com.example.data.NoiseCancellationLevel
import com.example.data.RecorderSettings
import com.example.data.VoicePickupRange
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

enum class MicTestPhase {
    IDLE,
    LIVE_MONITORING,
    RECORDING_SAMPLE,
    PLAYING_SAMPLE
}

data class MicTestUiState(
    val phase: MicTestPhase = MicTestPhase.IDLE,
    val inputLevel: Float = 0f,
    val outputLevel: Float = 0f,
    val outputDb: Float = -96f,
    val noiseFloorDb: Float = -96f,
    val gainReductionDb: Float = 0f,
    val clippingProtected: Boolean = false,
    val sampleProgress: Float = 0f,
    val hasRecordedSample: Boolean = false,
    val errorMessage: String? = null
)

/**
 * Real pre-recording studio microphone monitor and 5-second voice test engine.
 * Runs the exact same ProAudioEngine (Hardware NS/AEC + ~0.5 ft near-field gate + tanh soft limiter)
 * and 48 kHz SpectralVoiceIsolator + Anti-Heavy Studio EQ chain used in live gameplay recordings.
 */
class MicTestEngine(private val context: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(MicTestUiState())
    val state: StateFlow<MicTestUiState> = _state.asStateFlow()

    @Volatile
    private var latestSettings: RecorderSettings = RecorderSettings()

    @Volatile
    private var captureSampleRequested = false

    private var monitorJob: Job? = null
    private var playbackJob: Job? = null
    private var recordedSamplePcm: ShortArray? = null

    fun updateSettings(settings: RecorderSettings) {
        latestSettings = settings
    }

    fun startMonitoring(recordFiveSecondSample: Boolean = false) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            _state.value = _state.value.copy(
                phase = MicTestPhase.IDLE,
                errorMessage = "Microphone permission is required for live monitoring and voice test."
            )
            return
        }

        stopAll()
        captureSampleRequested = recordFiveSecondSample

        monitorJob = scope.launch {
            val sampleRate = ProAudioEngine.SAMPLE_RATE
            val proEngine = ProAudioEngine(mediaProjection = null)

            try {
                val initSettings = latestSettings
                proEngine.setupAudioRecords(
                    recordGameAudio = false,
                    recordMic = true,
                    micAudioSource = initSettings.micSource.androidSource,
                    enableHardwareNs = initSettings.noiseCancellation != NoiseCancellationLevel.OFF,
                    enableHardwareAec = initSettings.echoReduction || initSettings.gameAudioEnabled
                )

                val audioRecord = proEngine.micAudioRecord
                if (audioRecord == null || audioRecord.state != AudioRecord.STATE_INITIALIZED) {
                    _state.value = _state.value.copy(
                        phase = MicTestPhase.IDLE,
                        errorMessage = "Could not initialize microphone hardware with selected audio source."
                    )
                    return@launch
                }

                audioRecord.startRecording()

                val dsp = AudioDspProcessor(sampleRate)
                val frameSamples = 1024
                val buffer = ShortArray(frameSamples)
                val targetSampleCount = sampleRate * 5
                val capturedShorts = if (captureSampleRequested) ShortArray(targetSampleCount) else null
                var capturedCursor = 0

                _state.value = _state.value.copy(
                    phase = if (captureSampleRequested) MicTestPhase.RECORDING_SAMPLE else MicTestPhase.LIVE_MONITORING,
                    sampleProgress = 0f,
                    errorMessage = null
                )

                while (isActive) {
                    var filled = 0
                    while (filled < frameSamples && isActive) {
                        val n = audioRecord.read(buffer, filled, frameSamples - filled, AudioRecord.READ_BLOCKING)
                        if (n <= 0) break
                        filled += n
                    }
                    if (filled < frameSamples) continue

                    val s = latestSettings
                    val meter = dsp.processMicBufferInPlace(
                        samples = buffer,
                        sampleCount = frameSamples,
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
                    proEngine.processMicPcm(
                        micSamples = buffer,
                        count = frameSamples,
                        nearFieldThreshold = ProAudioEngine.thresholdForPickupRange(s.voicePickupRange),
                        applyNearFieldGate = applyNearFieldGate,
                        vocalBoost = if (s.voiceEnhancementEnabled) 1.12f else 1.0f,
                        applySoftLimiter = s.clippingProtection
                    )

                    val volumeFactor = if (s.micMuted || !s.micEnabled) 0f else s.micVolume
                    if (volumeFactor != 1.0f) {
                        for (i in 0 until frameSamples) {
                            buffer[i] = (buffer[i] * volumeFactor).toInt().coerceIn(-32768, 32767).toShort()
                        }
                    }

                    val postGateLevel = if (volumeFactor == 0f) {
                        0f
                    } else {
                        AudioDspProcessor.computeBufferRmsNormalized(buffer, frameSamples)
                    }

                    if (capturedShorts != null) {
                        val copyLen = minOf(frameSamples, targetSampleCount - capturedCursor)
                        if (copyLen > 0) {
                            System.arraycopy(buffer, 0, capturedShorts, capturedCursor, copyLen)
                            capturedCursor += copyLen
                        }
                        val progress = capturedCursor.toFloat() / targetSampleCount.toFloat()
                        _state.value = _state.value.copy(
                            inputLevel = meter.inputLevelNormalized,
                            outputLevel = postGateLevel,
                            outputDb = if (volumeFactor == 0f) -96f else meter.outputDb,
                            noiseFloorDb = meter.noiseFloorDb,
                            gainReductionDb = meter.gainReductionDb,
                            clippingProtected = meter.clippingProtected,
                            sampleProgress = progress
                        )
                        if (capturedCursor >= targetSampleCount) {
                            recordedSamplePcm = capturedShorts
                            break
                        }
                    } else {
                        _state.value = _state.value.copy(
                            inputLevel = meter.inputLevelNormalized,
                            outputLevel = postGateLevel,
                            outputDb = if (volumeFactor == 0f) -96f else meter.outputDb,
                            noiseFloorDb = meter.noiseFloorDb,
                            gainReductionDb = meter.gainReductionDb,
                            clippingProtected = meter.clippingProtected
                        )
                    }
                }
            } catch (e: Exception) {
                _state.value = _state.value.copy(
                    phase = MicTestPhase.IDLE,
                    errorMessage = e.localizedMessage ?: "Microphone test failed."
                )
            } finally {
                proEngine.release()
            }

            if (captureSampleRequested && recordedSamplePcm != null) {
                _state.value = _state.value.copy(
                    hasRecordedSample = true,
                    sampleProgress = 1f
                )
                playRecordedSampleInternal()
            } else if (_state.value.phase != MicTestPhase.PLAYING_SAMPLE) {
                _state.value = _state.value.copy(
                    phase = MicTestPhase.IDLE,
                    inputLevel = 0f,
                    outputLevel = 0f
                )
            }
        }
    }

    fun playRecordedSample() {
        val sample = recordedSamplePcm ?: return
        stopAll()
        playbackJob = scope.launch {
            playRecordedSampleInternal(sample)
        }
    }

    private fun playRecordedSampleInternal(overrideSample: ShortArray? = null) {
        val pcm = overrideSample ?: recordedSamplePcm ?: return
        val sampleRate = 48000
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)

        var track: AudioTrack? = null
        try {
            track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()

            track.play()
            _state.value = _state.value.copy(
                phase = MicTestPhase.PLAYING_SAMPLE,
                sampleProgress = 0f,
                hasRecordedSample = true
            )

            val chunkSize = 1024
            var offset = 0
            while (offset < pcm.size && !Thread.currentThread().isInterrupted) {
                val len = minOf(chunkSize, pcm.size - offset)
                val written = track.write(pcm, offset, len)
                if (written <= 0) break
                val level = AudioDspProcessor.computeBufferRmsNormalized(
                    pcm.copyOfRange(offset, offset + len),
                    len
                )
                offset += written
                _state.value = _state.value.copy(
                    outputLevel = level,
                    sampleProgress = offset.toFloat() / pcm.size.toFloat()
                )
            }
        } catch (e: Exception) {
            _state.value = _state.value.copy(errorMessage = e.localizedMessage)
        } finally {
            runCatching { track?.stop() }
            runCatching { track?.release() }
            _state.value = _state.value.copy(
                phase = MicTestPhase.IDLE,
                inputLevel = 0f,
                outputLevel = 0f,
                sampleProgress = 0f
            )
        }
    }

    fun stopAll() {
        monitorJob?.cancel()
        monitorJob = null
        playbackJob?.cancel()
        playbackJob = null
        _state.value = _state.value.copy(
            phase = MicTestPhase.IDLE,
            inputLevel = 0f,
            outputLevel = 0f,
            sampleProgress = 0f
        )
    }
}
