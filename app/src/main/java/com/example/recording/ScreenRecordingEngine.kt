package com.example.recording

import android.content.ContentValues
import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.projection.MediaProjection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.provider.MediaStore
import android.util.DisplayMetrics
import android.util.Log
import android.view.Surface
import android.view.WindowManager
import com.example.audio.ThreeSourceAudioMixer
import com.example.data.MediaStoreRepository
import com.example.data.OrientationMode
import com.example.data.RecorderSettings
import com.example.data.VideoCodec
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

data class RecordingStopSummary(
    val savedUri: Uri?,
    val displayName: String?,
    val durationMs: Long,
    val recoveredFromInterruption: Boolean,
    val message: String
)

/**
 * Ultra-lightweight hardware-accelerated screen recording engine:
 * - Direct GPU Surface-to-Surface pipeline: VirtualDisplay (AUTO_MIRROR) -> Hardware MediaCodec input Surface
 * - Unified monotonic System.nanoTime() / 1000L PTS clock shared with ProAudioEngine for zero A/V drift
 * - Monotonic SystemClock.elapsedRealtime() live timer with exact pause/resume compensation
 * - Resilient MediaProjection.Callback: ignores transient screenshot visibility/resize callbacks;
 *   only stops when user taps Stop or system explicitly revokes MediaProjection via onStop()
 * - Real-time PowerManager.OnThermalStatusChangedListener (API 29+) dynamic bitrate scaling to prevent overheating
 */
class ScreenRecordingEngine(
    private val context: Context,
    private val mediaProjection: MediaProjection,
    private val initialSettings: RecorderSettings,
    private val onStoppedUnexpectedly: (RecordingStopSummary) -> Unit
) {
    companion object {
        private const val TAG = "ScreenRecordingEngine"
    }

    @Volatile
    private var settings: RecorderSettings = initialSettings

    private val isRunning = AtomicBoolean(false)
    private val isPaused = AtomicBoolean(false)

    private var videoEncoder: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var audioMixer: ThreeSourceAudioMixer? = null
    private var mediaMuxer: MediaMuxer? = null

    private var outputUri: Uri? = null
    private var outputFileName: String? = null
    private var legacyFile: File? = null
    private var outputPfd: ParcelFileDescriptor? = null

    private val muxerLock = Any()
    private var videoTrackIndex = -1
    private var audioTrackIndex = -1
    private var expectsAudioTrack = false
    private var muxerStarted = false

    // Monotonic hardware clocks:
    // 1) System.nanoTime() for microsecond A/V MediaMuxer presentation timestamps
    private val recordingStartNano = AtomicLong(0L)
    private val pauseStartNano = AtomicLong(0L)
    private val totalPausedUs = AtomicLong(0L)

    // 2) SystemClock.elapsedRealtime() for real live UI/notification/floating timer (never faked)
    private val recordingStartElapsedMs = AtomicLong(0L)
    private val pauseStartElapsedMs = AtomicLong(0L)
    private val totalPausedMs = AtomicLong(0L)

    private val bytesWritten = AtomicLong(0L)
    private var videoFramesEncoded = 0L
    private var lastVideoPtsUs = -1L
    private var lastAudioPtsUs = -1L

    private val smartVideoEncoder = SmartVideoEncoder()
    private var baseBitrateBps = 0
    private var currentBitrateBps = 0
    private var currentWidth = 1280
    private var currentHeight = 720
    private var activeTargetFps = 30
    private var videoDrainThread: Thread? = null

    // Reusable Bundle to avoid allocations when updating bitrate dynamically
    private val bitrateParamsBundle = Bundle(1)

    // API 29+ PowerManager thermal listener to prevent overheating during long gaming sessions
    private var powerManager: PowerManager? = null
    private var thermalStatusListener: PowerManager.OnThermalStatusChangedListener? = null

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
            // Do NOT stop recording! System screenshots (Power+Vol / gestures) and overlays
            // briefly trigger visibility changes on Android 14+. Keep capture running smoothly.
            Log.d(TAG, "Captured content visibility changed: isVisible=$isVisible (recording continues)")
        }

        override fun onCapturedContentResize(width: Int, height: Int) {
            // Do NOT abort active recording on transient display/screenshot overlay resize events.
            Log.d(TAG, "Captured content resized: ${width}x${height} (recording continues)")
        }

        override fun onStop() {
            Log.w(TAG, "MediaProjection revoked by system — finalizing recording safely")
            if (isRunning.get()) {
                val summary = stop(recoveredFromInterruption = true)
                onStoppedUnexpectedly(summary)
            }
        }
    }

    fun start(): Boolean {
        if (isRunning.getAndSet(true)) return true

        val s = settings
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val isLandscape = resolveIsLandscape(wm, s.orientationMode)
        val (reqW, reqH) = s.resolution.alignedDimensions(isLandscape)
        val reqBitrateMbps = s.effectiveVideoBitrateMbps().roundToInt().coerceIn(2, 40)

        try {
            mediaProjection.registerCallback(projectionCallback, Handler(Looper.getMainLooper()))

            if (!prepareMediaStoreMuxer(s.fileNamePrefix)) {
                cleanupResources()
                isRunning.set(false)
                return false
            }

            val requestedProfile = RecordingProfile(
                width = reqW,
                height = reqH,
                fps = s.fps.value,
                bitrateMbps = reqBitrateMbps,
                mimeType = s.codec.mimeType
            )
            val prepared = smartVideoEncoder.prepareVideoEncoder(requestedProfile)
            prepared.codec.start()

            videoEncoder = prepared.codec
            inputSurface = prepared.inputSurface
            val applied = prepared.appliedProfile
            currentWidth = applied.width
            currentHeight = applied.height
            activeTargetFps = applied.fps
            baseBitrateBps = applied.bitrateMbps * 1_000_000
            currentBitrateBps = baseBitrateBps

            val densityDpi = context.resources.displayMetrics.densityDpi
            // Direct GPU Surface-to-Surface capture with AUTO_MIRROR (zero CPU bitmap copies)
            virtualDisplay = mediaProjection.createVirtualDisplay(
                "ZeroRecorder-Display",
                applied.width,
                applied.height,
                densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                inputSurface,
                null,
                null
            )

            // Initialize synchronized monotonic clocks
            recordingStartNano.set(System.nanoTime())
            pauseStartNano.set(0L)
            totalPausedUs.set(0L)

            recordingStartElapsedMs.set(SystemClock.elapsedRealtime())
            pauseStartElapsedMs.set(0L)
            totalPausedMs.set(0L)

            attachThermalStatusListener()

            // Initialize unified audio mixer (Game + Teammates + ProAudioEngine Near-Field Mic)
            val wantsAnyAudio = s.gameAudioEnabled || s.micEnabled || s.teamVoiceEnabled
            if (wantsAnyAudio) {
                val mixer = ThreeSourceAudioMixer(
                    context = context,
                    mediaProjection = mediaProjection,
                    initialSettings = s,
                    onEncodedAudioReady = { buf, info -> writeMuxerSample(isVideo = false, buf, info) },
                    onAudioFormatChanged = { format -> onTrackFormatReady(isVideo = false, format) },
                    onTelemetryUpdate = { telemetry ->
                        RecordingEngineController.updateAudioTelemetry(telemetry)
                    }
                )
                val audioStarted = mixer.start(
                    recordingStartNanoProvider = { recordingStartNano.get() },
                    pausedDurationUsProvider = { totalPausedUs.get() }
                )
                if (audioStarted) {
                    audioMixer = mixer
                    expectsAudioTrack = true
                } else {
                    expectsAudioTrack = false
                }
            }

            videoDrainThread = Thread({ drainVideoLoop() }, "ZeroRec-VideoEncoder").apply {
                priority = Thread.MAX_PRIORITY
                start()
            }

            val appliedCodecLabel = if (applied.mimeType == VideoCodec.HEVC.mimeType) "HEVC" else "H.264"
            RecordingEngineController.update {
                it.copy(
                    phase = RecordingPhase.RECORDING,
                    elapsedMs = 0L,
                    resolutionLabel = "${applied.width}×${applied.height}",
                    activeFps = applied.fps,
                    targetFps = applied.fps,
                    activeBitrateMbps = applied.bitrateMbps.toFloat(),
                    codecLabel = appliedCodecLabel,
                    micMuted = s.micMuted,
                    captureModeLabel = "Full Display",
                    statusBannerMessage = if (prepared.usedFallback) {
                        "Encoder auto-adjusted to ${applied.width}×${applied.height} @ ${applied.fps} FPS for smooth capture."
                    } else it.statusBannerMessage
                )
            }
            return true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start screen recording engine", e)
            cleanupResources()
            isRunning.set(false)
            return false
        }
    }

    private fun attachThermalStatusListener() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        powerManager = pm
        val listener = PowerManager.OnThermalStatusChangedListener { status ->
            if (!isRunning.get() || !settings.adaptiveBitrate) return@OnThermalStatusChangedListener
            val scale = when (status) {
                PowerManager.THERMAL_STATUS_NONE,
                PowerManager.THERMAL_STATUS_LIGHT -> 1.0f
                PowerManager.THERMAL_STATUS_MODERATE -> 0.80f
                PowerManager.THERMAL_STATUS_SEVERE -> 0.62f
                PowerManager.THERMAL_STATUS_CRITICAL,
                PowerManager.THERMAL_STATUS_EMERGENCY,
                PowerManager.THERMAL_STATUS_SHUTDOWN -> 0.48f
                else -> 1.0f
            }
            applyAdaptiveBitrateScale(scale)
            if (status >= PowerManager.THERMAL_STATUS_SEVERE) {
                RecordingEngineController.update {
                    it.copy(
                        thermalWarningMessage = "Thermal protection active: bitrate scaled to ${(scale * 100).roundToInt()}% to prevent overheating."
                    )
                }
            } else if (status <= PowerManager.THERMAL_STATUS_LIGHT) {
                RecordingEngineController.clearThermalWarning()
            }
        }
        thermalStatusListener = listener
        runCatching { pm.addThermalStatusListener(listener) }
    }

    fun updateLiveSettings(newSettings: RecorderSettings) {
        settings = newSettings
        audioMixer?.updateSettings(newSettings)
        RecordingEngineController.update { it.copy(micMuted = newSettings.micMuted) }
    }

    fun pause() {
        if (!isRunning.get() || isPaused.getAndSet(true)) return
        pauseStartNano.set(System.nanoTime())
        pauseStartElapsedMs.set(SystemClock.elapsedRealtime())
        audioMixer?.setPaused(true)
        RecordingEngineController.update {
            it.copy(
                phase = RecordingPhase.PAUSED,
                elapsedMs = getCurrentElapsedMs()
            )
        }
    }

    fun resume() {
        if (!isRunning.get() || !isPaused.getAndSet(false)) return
        val pauseStartNs = pauseStartNano.getAndSet(0L)
        if (pauseStartNs > 0L) {
            val pausedDeltaUs = (System.nanoTime() - pauseStartNs) / 1000L
            totalPausedUs.addAndGet(pausedDeltaUs.coerceAtLeast(0L))
        }
        val pauseStartMs = pauseStartElapsedMs.getAndSet(0L)
        if (pauseStartMs > 0L) {
            val pausedDeltaMs = (SystemClock.elapsedRealtime() - pauseStartMs).coerceAtLeast(0L)
            totalPausedMs.addAndGet(pausedDeltaMs)
        }
        audioMixer?.setPaused(false)
        RecordingEngineController.update {
            it.copy(
                phase = RecordingPhase.RECORDING,
                elapsedMs = getCurrentElapsedMs()
            )
        }
    }

    /**
     * Dynamically scales hardware encoder KEY_VIDEO_BITRATE relative to baseBitrateBps
     * when PowerManager thermal status rises or cools down.
     */
    fun applyAdaptiveBitrateScale(scale: Float) {
        if (!isRunning.get() || !settings.adaptiveBitrate) return
        val codec = videoEncoder ?: return
        val referenceBps = if (baseBitrateBps > 0) baseBitrateBps else currentBitrateBps
        val targetBps = (referenceBps * scale.coerceIn(0.45f, 1.0f))
            .roundToInt()
            .coerceIn(2_000_000, 40_000_000)
        if (targetBps != currentBitrateBps) {
            runCatching {
                synchronized(bitrateParamsBundle) {
                    bitrateParamsBundle.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, targetBps)
                    codec.setParameters(bitrateParamsBundle)
                }
                currentBitrateBps = targetBps
                RecordingEngineController.update {
                    it.copy(activeBitrateMbps = targetBps / 1_000_000f)
                }
            }
        }
    }

    /**
     * Strict monotonic elapsed duration derived purely from SystemClock.elapsedRealtime():
     * elapsedMs = SystemClock.elapsedRealtime() - recordingStartElapsedMs - totalPausedMs
     */
    fun getCurrentElapsedMs(): Long {
        val startMs = recordingStartElapsedMs.get()
        if (startMs == 0L) return 0L
        val nowMs = if (isPaused.get() && pauseStartElapsedMs.get() > 0L) {
            pauseStartElapsedMs.get()
        } else {
            SystemClock.elapsedRealtime()
        }
        return (nowMs - startMs - totalPausedMs.get()).coerceAtLeast(0L)
    }

    fun getEstimatedBytesWritten(): Long = bytesWritten.get()

    fun getMediaProjection(): MediaProjection = mediaProjection

    fun stop(recoveredFromInterruption: Boolean = false): RecordingStopSummary {
        if (!isRunning.getAndSet(false)) {
            return RecordingStopSummary(outputUri, outputFileName, 0L, recoveredFromInterruption, "Recording already stopped.")
        }

        val finalDurationMs = getCurrentElapsedMs()
        RecordingEngineController.update { it.copy(phase = RecordingPhase.FINALIZING) }

        // Stop audio mixer first
        runCatching { audioMixer?.stop() }
        audioMixer = null

        // Signal video EOS and wait cleanly for video encoder drain
        runCatching { videoEncoder?.signalEndOfInputStream() }
        runCatching { videoDrainThread?.join(2000) }
        videoDrainThread = null

        // Stop muxer safely — recovers partial footage even if interrupted
        var muxerOk = false
        synchronized(muxerLock) {
            if (muxerStarted) {
                muxerOk = runCatching {
                    mediaMuxer?.stop()
                    true
                }.getOrDefault(false)
                muxerStarted = false
            }
        }

        val savedUri = outputUri
        val savedName = outputFileName

        cleanupResources()

        if (muxerOk && savedUri != null) {
            finalizeMediaStoreEntry(savedUri, isSuccess = true)
            val msg = if (recoveredFromInterruption) {
                "Recording interrupted — safely recovered to Movies/ZeroRecorder/$savedName"
            } else {
                "Saved to Gallery: Movies/ZeroRecorder/$savedName"
            }
            return RecordingStopSummary(savedUri, savedName, finalDurationMs, recoveredFromInterruption, msg)
        } else {
            if (savedUri != null) finalizeMediaStoreEntry(savedUri, isSuccess = false)
            legacyFile?.delete()
            return RecordingStopSummary(
                null,
                null,
                finalDurationMs,
                recoveredFromInterruption,
                "Recording stopped before enough frames were captured."
            )
        }
    }

    private fun prepareMediaStoreMuxer(prefix: String): Boolean {
        val cleanPrefix = prefix.replace(Regex("[^a-zA-Z0-9_-]"), "").ifBlank { "ZeroRec" }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = "${cleanPrefix}_${stamp}.mp4"
        outputFileName = fileName

        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, "${MediaStoreRepository.VIDEO_FOLDER}/")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                val uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                    ?: return false
                outputUri = uri
                val pfd = context.contentResolver.openFileDescriptor(uri, "rw") ?: return false
                outputPfd = pfd
                mediaMuxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            } else {
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
                    "ZeroRecorder"
                ).apply { mkdirs() }
                val file = File(dir, fileName)
                legacyFile = file
                outputUri = Uri.fromFile(file)
                mediaMuxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to prepare MediaStore muxer", e)
            false
        }
    }

    private fun drainVideoLoop() {
        val codec = videoEncoder ?: return
        // Single pre-allocated BufferInfo reused for the entire recording (zero GC inside loop)
        val bufferInfo = MediaCodec.BufferInfo()
        var fpsWindowStartNs = System.nanoTime()
        var fpsWindowFrames = 0

        try {
            while (true) {
                val outIndex = codec.dequeueOutputBuffer(bufferInfo, 10_000L)
                when {
                    outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (!isRunning.get()) break
                    }
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        onTrackFormatReady(isVideo = true, codec.outputFormat)
                    }
                    outIndex >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIndex)
                        val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        val isEos = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0

                        if (outBuf != null && bufferInfo.size > 0 && !isConfig && !isPaused.get()) {
                            // Unified monotonic clock (System.nanoTime() / 1000L) shared with AAC audio
                            val nowNs = System.nanoTime()
                            val rawElapsedUs = (nowNs - recordingStartNano.get()) / 1000L -
                                totalPausedUs.get()
                            val adjustedPtsUs = if (lastVideoPtsUs >= 0L) {
                                maxOf(rawElapsedUs, lastVideoPtsUs + 1000L)
                            } else {
                                rawElapsedUs.coerceAtLeast(0L)
                            }
                            bufferInfo.presentationTimeUs = adjustedPtsUs.coerceAtLeast(0L)
                            lastVideoPtsUs = bufferInfo.presentationTimeUs

                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            writeMuxerSample(isVideo = true, outBuf, bufferInfo)

                            videoFramesEncoded++
                            fpsWindowFrames++
                            val deltaNs = nowNs - fpsWindowStartNs
                            if (deltaNs >= 1_000_000_000L) {
                                val measuredFps = ((fpsWindowFrames * 1_000_000_000L) / deltaNs).toInt()
                                    .coerceIn(1, activeTargetFps)
                                RecordingEngineController.update {
                                    it.copy(
                                        activeFps = measuredFps,
                                        estimatedCurrentBytes = bytesWritten.get()
                                    )
                                }
                                fpsWindowStartNs = nowNs
                                fpsWindowFrames = 0
                            }
                        }

                        codec.releaseOutputBuffer(outIndex, false)
                        if (isEos) break
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Video encoder drain loop error", e)
        }
    }

    private fun onTrackFormatReady(isVideo: Boolean, format: MediaFormat) {
        synchronized(muxerLock) {
            val muxer = mediaMuxer ?: return
            if (muxerStarted) return
            if (isVideo && videoTrackIndex == -1) {
                videoTrackIndex = muxer.addTrack(format)
            } else if (!isVideo && audioTrackIndex == -1) {
                audioTrackIndex = muxer.addTrack(format)
            }
            val ready = videoTrackIndex >= 0 && (!expectsAudioTrack || audioTrackIndex >= 0)
            if (ready) {
                muxer.start()
                muxerStarted = true
            }
        }
    }

    private fun writeMuxerSample(isVideo: Boolean, buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
        synchronized(muxerLock) {
            if (!muxerStarted) return
            val muxer = mediaMuxer ?: return
            val trackIdx = if (isVideo) videoTrackIndex else audioTrackIndex
            if (trackIdx < 0) return

            if (!isVideo) {
                if (lastAudioPtsUs >= 0L && info.presentationTimeUs <= lastAudioPtsUs) {
                    info.presentationTimeUs = lastAudioPtsUs + 1L
                }
                lastAudioPtsUs = info.presentationTimeUs
            }

            runCatching {
                muxer.writeSampleData(trackIdx, buffer, info)
                bytesWritten.addAndGet(info.size.toLong())
            }.onFailure {
                Log.w(TAG, "Skipped muxer frame (${if (isVideo) "video" else "audio"}): ${it.message}")
            }
        }
    }

    private fun finalizeMediaStoreEntry(uri: Uri, isSuccess: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (isSuccess) {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.IS_PENDING, 0)
                }
                runCatching { context.contentResolver.update(uri, values, null, null) }
            } else {
                runCatching { context.contentResolver.delete(uri, null, null) }
            }
        }
    }

    private fun resolveIsLandscape(wm: WindowManager, mode: OrientationMode): Boolean {
        return when (mode) {
            OrientationMode.LANDSCAPE -> true
            OrientationMode.PORTRAIT -> false
            OrientationMode.AUTO -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val b = wm.currentWindowMetrics.bounds
                    b.width() >= b.height()
                } else {
                    val dm = DisplayMetrics()
                    @Suppress("DEPRECATION")
                    wm.defaultDisplay.getRealMetrics(dm)
                    dm.widthPixels >= dm.heightPixels
                }
            }
        }
    }

    private fun cleanupResources() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val pm = powerManager
            val listener = thermalStatusListener
            if (pm != null && listener != null) {
                runCatching { pm.removeThermalStatusListener(listener) }
            }
            thermalStatusListener = null
            powerManager = null
        }
        runCatching { mediaProjection.unregisterCallback(projectionCallback) }
        runCatching { virtualDisplay?.release() }; virtualDisplay = null
        runCatching { inputSurface?.release() }; inputSurface = null
        runCatching { videoEncoder?.stop() }
        runCatching { videoEncoder?.release() }; videoEncoder = null
        synchronized(muxerLock) {
            runCatching { mediaMuxer?.release() }
            mediaMuxer = null
            muxerStarted = false
            videoTrackIndex = -1
            audioTrackIndex = -1
        }
        runCatching { outputPfd?.close() }; outputPfd = null
        runCatching { mediaProjection.stop() }
    }
}
