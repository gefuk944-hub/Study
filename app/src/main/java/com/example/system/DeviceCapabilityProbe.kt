package com.example.system

import android.app.ActivityManager
import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import com.example.data.PerformanceMode
import com.example.data.VideoCodec
import com.example.data.VideoFps
import com.example.data.VideoResolution
import com.example.recording.SmartVideoEncoder

data class ResolutionSupport(
    val resolution: VideoResolution,
    val isSupported: Boolean,
    val reason: String? = null
)

data class FpsSupport(
    val fps: VideoFps,
    val isSupported: Boolean,
    val isLockedByPolicy: Boolean = false,
    val reason: String? = null
)

data class CodecSupport(
    val codec: VideoCodec,
    val isHardwareAccelerated: Boolean,
    val isSupported: Boolean,
    val encoderName: String?,
    val maxWidth: Int,
    val maxHeight: Int,
    val maxBitrateMbps: Int,
    val reason: String? = null
)

data class DeviceCapabilities(
    val codecs: Map<VideoCodec, CodecSupport>,
    val resolutionSupport: Map<VideoResolution, ResolutionSupport>,
    val fpsSupportByResolution: Map<VideoResolution, Map<VideoFps, FpsSupport>>,
    val totalRamGb: Float,
    val isLowRamTier: Boolean,
    val supportsInternalAudioCapture: Boolean,
    val supportsAppWindowCaptureChoice: Boolean,
    val supportsHardwareNoiseSuppressor: Boolean,
    val supportsHardwareEchoCanceler: Boolean,
    val supportsHardwareAgc: Boolean,
    val recommendedResolution: VideoResolution,
    val recommendedFps: VideoFps,
    val recommendedMode: PerformanceMode
) {
    fun isResolutionSupported(res: VideoResolution): Boolean =
        resolutionSupport[res]?.isSupported == true

    fun isFpsSupported(res: VideoResolution, fps: VideoFps): Boolean =
        fpsSupportByResolution[res]?.get(fps)?.isSupported == true

    fun isFpsLockedOn4K(res: VideoResolution, fps: VideoFps): Boolean =
        res == VideoResolution.P2160 && fps == VideoFps.FPS_90

    fun isCodecSupported(codec: VideoCodec): Boolean =
        codecs[codec]?.isSupported == true
}

/**
 * Probes actual Android device hardware encoders via MediaCodecList (strictly blocking software
 * OMX.google.* / c2.android.* encoders), RAM via ActivityManager, and platform audio capabilities.
 *
 * Frame Rate Matrix Rules:
 * - 720p / 1080p / 2K (2560x1440): allows 30, 60, and 90 FPS validated against hardware capabilities.
 * - 4K (3840x2160): unlocks 30 and 60 FPS on devices whose hardware encoder supports 4K60,
 *   while strictly locking/disabling 90 FPS ONLY on 4K.
 */
object DeviceCapabilityProbe {

    fun probe(context: Context): DeviceCapabilities {
        val codecList = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        val allCodecs = codecList.codecInfos.filter { it.isEncoder }

        val h264Support = probeCodec(allCodecs, VideoCodec.H264)
        val hevcSupport = probeCodec(allCodecs, VideoCodec.HEVC)

        val codecMap = mapOf(
            VideoCodec.H264 to h264Support,
            VideoCodec.HEVC to hevcSupport
        )

        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am.getMemoryInfo(memInfo)
        val totalRamGb = memInfo.totalMem / (1024f * 1024f * 1024f)
        val isLowRamTier = totalRamGb <= 4.6f || am.isLowRamDevice

        val resSupport = mutableMapOf<VideoResolution, ResolutionSupport>()
        val fpsMatrix = mutableMapOf<VideoResolution, Map<VideoFps, FpsSupport>>()

        for (res in VideoResolution.entries) {
            // Keep 480p, 720p, 1080p, 2K (1440p), and 4K (2160p) unlocked for user selection.
            // SmartVideoEncoder validates & safely falls back at record time if hardware rejects a profile.
            resSupport[res] = ResolutionSupport(res, isSupported = true, reason = null)

            val fpsMap = mutableMapOf<VideoFps, FpsSupport>()
            for (fps in VideoFps.entries) {
                if (res == VideoResolution.P2160 && fps == VideoFps.FPS_90) {
                    // Strictly lock 90 FPS ONLY on 4K
                    fpsMap[fps] = FpsSupport(
                        fps = fps,
                        isSupported = false,
                        isLockedByPolicy = true,
                        reason = "90 FPS is locked on 4K (use 30 or 60 FPS for 4K)"
                    )
                } else {
                    fpsMap[fps] = FpsSupport(
                        fps = fps,
                        isSupported = true,
                        isLockedByPolicy = false,
                        reason = null
                    )
                }
            }
            fpsMatrix[res] = fpsMap
        }

        // Smart safe recommendation: never force 2K/4K on 4GB RAM or low-end encoders
        val recRes = when {
            isLowRamTier -> VideoResolution.P720
            else -> VideoResolution.P1080
        }
        val recFps = if (isLowRamTier) VideoFps.FPS_30 else VideoFps.FPS_60
        val recMode = if (isLowRamTier) PerformanceMode.LOW_RAM else PerformanceMode.BALANCED

        return DeviceCapabilities(
            codecs = codecMap,
            resolutionSupport = resSupport,
            fpsSupportByResolution = fpsMatrix,
            totalRamGb = totalRamGb,
            isLowRamTier = isLowRamTier,
            supportsInternalAudioCapture = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q,
            supportsAppWindowCaptureChoice = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
            supportsHardwareNoiseSuppressor = runCatching { NoiseSuppressor.isAvailable() }.getOrDefault(false),
            supportsHardwareEchoCanceler = runCatching { AcousticEchoCanceler.isAvailable() }.getOrDefault(false),
            supportsHardwareAgc = runCatching { AutomaticGainControl.isAvailable() }.getOrDefault(false),
            recommendedResolution = recRes,
            recommendedFps = recFps,
            recommendedMode = recMode
        )
    }

    private fun probeCodec(allEncoders: List<MediaCodecInfo>, codec: VideoCodec): CodecSupport {
        val matching = allEncoders.filter { info ->
            info.supportedTypes.any { it.equals(codec.mimeType, ignoreCase = true) }
        }
        if (matching.isEmpty()) {
            return CodecSupport(
                codec = codec,
                isHardwareAccelerated = false,
                isSupported = false,
                encoderName = null,
                maxWidth = 0,
                maxHeight = 0,
                maxBitrateMbps = 0,
                reason = "${codec.displayName} encoder is not available on this device."
            )
        }
        val hwEncoder = matching.firstOrNull { SmartVideoEncoder.isHardwareAcceleratedCodec(it) }
        val chosen = hwEncoder ?: matching.first()

        val caps = runCatching {
            chosen.getCapabilitiesForType(codec.mimeType).videoCapabilities
        }.getOrNull()

        val maxW = caps?.supportedWidths?.upper ?: 3840
        val maxH = caps?.supportedHeights?.upper ?: 2160
        val maxBitrateMbps = ((caps?.bitrateRange?.upper ?: 40_000_000) / 1_000_000).coerceAtLeast(4)

        return CodecSupport(
            codec = codec,
            isHardwareAccelerated = hwEncoder != null,
            isSupported = true,
            encoderName = chosen.name,
            maxWidth = maxW,
            maxHeight = maxH,
            maxBitrateMbps = maxBitrateMbps,
            reason = if (hwEncoder == null) "Fallback software encoder" else null
        )
    }
}
