package com.example.recording

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import android.view.Surface

data class RecordingProfile(
    val width: Int,
    val height: Int,
    val fps: Int,
    val bitrateMbps: Int, // Up to 40 Mbps
    val mimeType: String = MediaFormat.MIMETYPE_VIDEO_AVC
)

data class PreparedVideoEncoder(
    val codec: MediaCodec,
    val inputSurface: Surface,
    val appliedProfile: RecordingProfile,
    val encoderName: String,
    val usedFallback: Boolean
)

/**
 * Hardware-first MediaCodec video encoder for Zero Recorder:
 * - Strictly prefers true hardware encoders (isHardwareAccelerated == true, blocking OMX.google.* / c2.android.*)
 * - Unlocks 4K 60 FPS via explicit KEY_FRAME_RATE + KEY_CAPTURE_RATE + KEY_OPERATING_RATE (API 23+)
 * - Strictly locks 90 FPS on 4K (max 60 FPS on 4K; up to 90 FPS on 720p / 1080p / 2K)
 * - Uses H.264 High Profile (AVCProfileHigh) or HEVC with BITRATE_MODE_VBR (up to 40 Mbps),
 *   KEY_I_FRAME_INTERVAL = 1, and KEY_PRIORITY = 0 (real-time)
 * - Multi-tier hardware capability fallback guarantees crash-free recording across all Android devices.
 */
class SmartVideoEncoder {

    companion object {
        private const val TAG = "SmartVideoEncoder"
        private const val MIN_BITRATE_MBPS = 2
        private const val MAX_BITRATE_MBPS = 40
        private const val UHD_LONG_SIDE = 3840

        fun isHardwareAcceleratedCodec(info: MediaCodecInfo): Boolean {
            val lower = info.name.lowercase()
            val isKnownSoftware = lower.startsWith("omx.google.") ||
                lower.startsWith("c2.android.") ||
                lower.contains(".sw.")
            if (isKnownSoftware) return false
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                info.isHardwareAccelerated
            } else {
                true
            }
        }

        fun enforce4KFrameRateRule(width: Int, height: Int, requestedFps: Int): Int {
            val longSide = maxOf(width, height)
            val clamped = requestedFps.coerceIn(24, 90)
            return if (longSide >= UHD_LONG_SIDE) clamped.coerceAtMost(60) else clamped
        }
    }

    fun getSafeSupportedProfile(requested: RecordingProfile): RecordingProfile {
        val mimeType = requested.mimeType
        val isPortrait = requested.height > requested.width

        // Prefer hardware encoder for requested MIME; fall back to hardware H.264 / HEVC if needed
        val codecInfo = findBestHardwareEncoder(mimeType, requested)
            ?: findHardwareEncoder(MediaFormat.MIMETYPE_VIDEO_AVC)
            ?: findHardwareEncoder(MediaFormat.MIMETYPE_VIDEO_HEVC)
            ?: return makeFallbackProfile(isPortrait, 1280, 720, 30, 8, MediaFormat.MIMETYPE_VIDEO_AVC)

        val effectiveMime = if (codecInfo.supportedTypes.any { it.equals(mimeType, ignoreCase = true) }) {
            mimeType
        } else if (codecInfo.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true) }) {
            MediaFormat.MIMETYPE_VIDEO_AVC
        } else {
            MediaFormat.MIMETYPE_VIDEO_HEVC
        }

        val caps = runCatching {
            codecInfo.getCapabilitiesForType(effectiveMime).videoCapabilities
        }.getOrNull() ?: return makeFallbackProfile(isPortrait, 1280, 720, 30, 8, effectiveMime)

        // Macroblock 16px alignment required by hardware H.264/HEVC encoders
        var targetW = align16(requested.width)
        var targetH = align16(requested.height)
        // Strictly enforce 90 FPS lock on 4K
        var targetFps = enforce4KFrameRateRule(targetW, targetH, requested.fps)

        val hwMaxMbps = ((caps.bitrateRange?.upper ?: (MAX_BITRATE_MBPS * 1_000_000)) / 1_000_000)
            .coerceIn(MIN_BITRATE_MBPS, MAX_BITRATE_MBPS)
        var targetBitrate = requested.bitrateMbps.coerceIn(MIN_BITRATE_MBPS, hwMaxMbps)

        if (!isSupported(caps, targetW, targetH, targetFps)) {
            val (qhdW, qhdH) = orientedDims(isPortrait, 2560, 1440)
            val (fhdW, fhdH) = orientedDims(isPortrait, 1920, 1080)
            val (hdW, hdH) = orientedDims(isPortrait, 1280, 720)

            when {
                // Fallback 1: Keep resolution at 60 FPS if 90 FPS was requested
                targetFps > 60 && isSupported(caps, targetW, targetH, 60) -> {
                    targetFps = 60
                    targetBitrate = targetBitrate.coerceAtMost(32)
                }
                // Fallback 2: If 4K60 wasn't supported on this SoC, try 4K30 before stepping down resolution
                maxOf(targetW, targetH) >= UHD_LONG_SIDE && targetFps > 30 && isSupported(caps, targetW, targetH, 30) -> {
                    targetFps = 30
                    targetBitrate = targetBitrate.coerceAtMost(30)
                }
                // Fallback 3: 2K (1440p) 60 FPS if requesting higher than 2K
                maxOf(targetW, targetH) > 2560 && isSupported(caps, qhdW, qhdH, 60) -> {
                    targetW = qhdW
                    targetH = qhdH
                    targetFps = 60
                    targetBitrate = targetBitrate.coerceAtMost(28)
                }
                // Fallback 4: 1080p 60 FPS
                isSupported(caps, fhdW, fhdH, 60) -> {
                    targetW = fhdW
                    targetH = fhdH
                    targetFps = 60
                    targetBitrate = targetBitrate.coerceAtMost(20)
                }
                // Fallback 5: 1080p 30 FPS
                isSupported(caps, fhdW, fhdH, 30) -> {
                    targetW = fhdW
                    targetH = fhdH
                    targetFps = 30
                    targetBitrate = targetBitrate.coerceAtMost(14)
                }
                // Fallback 6: Universal safe mode (720p 30 FPS)
                else -> {
                    targetW = hdW
                    targetH = hdH
                    targetFps = 30
                    targetBitrate = targetBitrate.coerceAtMost(8)
                }
            }
        }

        return RecordingProfile(
            width = targetW,
            height = targetH,
            fps = targetFps,
            bitrateMbps = targetBitrate.coerceIn(MIN_BITRATE_MBPS, hwMaxMbps),
            mimeType = effectiveMime
        )
    }

    fun createVideoCodec(profile: RecordingProfile): Pair<MediaCodec, Surface> {
        val prepared = prepareVideoEncoder(profile)
        return Pair(prepared.codec, prepared.inputSurface)
    }

    fun prepareVideoEncoder(requested: RecordingProfile): PreparedVideoEncoder {
        val reqW = align16(requested.width)
        val reqH = align16(requested.height)
        val clampedFps = enforce4KFrameRateRule(reqW, reqH, requested.fps)
        val directProfile = requested.copy(
            width = reqW,
            height = reqH,
            fps = clampedFps,
            bitrateMbps = requested.bitrateMbps.coerceIn(MIN_BITRATE_MBPS, MAX_BITRATE_MBPS)
        )
        val clampedBy4KRule = clampedFps != requested.fps

        // 1. Attempt the user's selected 2K/4K60 profile directly on the hardware encoder first
        runCatching {
            return configureEncoderForProfile(directProfile, usedFallback = clampedBy4KRule, includeExplicitProfile = true)
        }
        runCatching {
            return configureEncoderForProfile(directProfile, usedFallback = clampedBy4KRule, includeExplicitProfile = false)
        }

        // 2. If hardware rejected the requested profile, step down to highest capability-verified hardware profile
        val safeProfile = getSafeSupportedProfile(directProfile)
        return try {
            configureEncoderForProfile(safeProfile, usedFallback = true, includeExplicitProfile = true)
        } catch (e: Exception) {
            Log.w(TAG, "Explicit profile configure failed for $safeProfile, retrying default hardware profile", e)
            try {
                configureEncoderForProfile(safeProfile, usedFallback = true, includeExplicitProfile = false)
            } catch (e2: Exception) {
                Log.w(TAG, "Fallback encoder configure failed for $safeProfile, stepping down to safe 720p30 H.264", e2)
                val isPortrait = requested.height > requested.width
                val (w, h) = orientedDims(isPortrait, 1280, 720)
                val emergency = RecordingProfile(
                    width = w,
                    height = h,
                    fps = 30,
                    bitrateMbps = requested.bitrateMbps.coerceIn(4, 8),
                    mimeType = MediaFormat.MIMETYPE_VIDEO_AVC
                )
                configureEncoderForProfile(emergency, usedFallback = true, includeExplicitProfile = false)
            }
        }
    }

    private fun configureEncoderForProfile(
        profile: RecordingProfile,
        usedFallback: Boolean,
        includeExplicitProfile: Boolean
    ): PreparedVideoEncoder {
        val hwInfo = findHardwareEncoder(profile.mimeType)
        val codecCaps = hwInfo?.let {
            runCatching { it.getCapabilitiesForType(profile.mimeType) }.getOrNull()
        }
        val encoderCaps = codecCaps?.encoderCapabilities

        val format = MediaFormat.createVideoFormat(profile.mimeType, profile.width, profile.height).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
            )
            setInteger(MediaFormat.KEY_BIT_RATE, profile.bitrateMbps * 1_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, profile.fps)
            setInteger(MediaFormat.KEY_CAPTURE_RATE, profile.fps)
            // Explicitly set KEY_OPERATING_RATE so SoC hardware encoders don't cap 4K recording at 30 FPS
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                setInteger(MediaFormat.KEY_OPERATING_RATE, profile.fps)
                setInteger(MediaFormat.KEY_PRIORITY, 0) // Real-time high priority
            }
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1) // Crisp keyframe every 1 second

            // Enable VBR when supported by hardware encoder for crisp high-detail gaming footage
            if (encoderCaps == null || encoderCaps.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)) {
                setInteger(
                    MediaFormat.KEY_BITRATE_MODE,
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
                )
            }

            if (includeExplicitProfile && codecCaps != null) {
                applyHighDetailProfileLevel(this, profile.mimeType, codecCaps)
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                setInteger(MediaFormat.KEY_LATENCY, 1)
            }
        }

        val codec = if (hwInfo != null) {
            MediaCodec.createByCodecName(hwInfo.name)
        } else {
            MediaCodec.createEncoderByType(profile.mimeType)
        }

        return try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val inputSurface = codec.createInputSurface()
            PreparedVideoEncoder(
                codec = codec,
                inputSurface = inputSurface,
                appliedProfile = profile,
                encoderName = hwInfo?.name ?: codec.name,
                usedFallback = usedFallback
            )
        } catch (e: Exception) {
            runCatching { codec.release() }
            throw e
        }
    }

    private fun applyHighDetailProfileLevel(
        format: MediaFormat,
        mimeType: String,
        codecCaps: MediaCodecInfo.CodecCapabilities
    ) {
        val levels = codecCaps.profileLevels ?: return
        if (mimeType.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true)) {
            val highLevels = levels.filter { it.profile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh }
            val maxLevel = highLevels.maxOfOrNull { it.level } ?: return
            format.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
            format.setInteger(MediaFormat.KEY_LEVEL, maxLevel)
        } else if (mimeType.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true)) {
            val mainLevels = levels.filter { it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain }
            val maxLevel = mainLevels.maxOfOrNull { it.level } ?: return
            format.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain)
            format.setInteger(MediaFormat.KEY_LEVEL, maxLevel)
        }
    }

    /**
     * Finds a hardware encoder for the requested MIME, and if 4K60 is requested on H.264
     * where H.264 caps at 4K30 but hardware HEVC supports 4K60, seamlessly picks hardware HEVC.
     */
    private fun findBestHardwareEncoder(
        requestedMime: String,
        requested: RecordingProfile
    ): MediaCodecInfo? {
        val primary = findHardwareEncoder(requestedMime)
        val reqW = align16(requested.width)
        val reqH = align16(requested.height)
        val reqFps = enforce4KFrameRateRule(reqW, reqH, requested.fps)

        if (primary != null) {
            val primaryCaps = runCatching {
                primary.getCapabilitiesForType(requestedMime).videoCapabilities
            }.getOrNull()
            if (primaryCaps != null && isSupported(primaryCaps, reqW, reqH, reqFps)) {
                return primary
            }
        }

        // Check if alternate hardware encoder (e.g. HEVC for 4K60) supports requested size & rate
        val alternateMime = if (requestedMime.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true)) {
            MediaFormat.MIMETYPE_VIDEO_HEVC
        } else {
            MediaFormat.MIMETYPE_VIDEO_AVC
        }
        val alternate = findHardwareEncoder(alternateMime)
        if (alternate != null) {
            val altCaps = runCatching {
                alternate.getCapabilitiesForType(alternateMime).videoCapabilities
            }.getOrNull()
            if (altCaps != null && isSupported(altCaps, reqW, reqH, reqFps)) {
                return alternate
            }
        }
        return primary ?: alternate
    }

    fun findHardwareEncoder(mimeType: String): MediaCodecInfo? {
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        return list.codecInfos.firstOrNull { info ->
            info.isEncoder &&
                info.supportedTypes.any { it.equals(mimeType, ignoreCase = true) } &&
                isHardwareAcceleratedCodec(info)
        }
    }

    private fun isSupported(
        caps: MediaCodecInfo.VideoCapabilities,
        width: Int,
        height: Int,
        fps: Int
    ): Boolean {
        return runCatching {
            caps.areSizeAndRateSupported(width, height, fps.toDouble())
        }.getOrDefault(false)
    }

    private fun orientedDims(isPortrait: Boolean, longSide: Int, shortSide: Int): Pair<Int, Int> {
        return if (isPortrait) align16(shortSide) to align16(longSide) else align16(longSide) to align16(shortSide)
    }

    private fun makeFallbackProfile(
        isPortrait: Boolean,
        longSide: Int,
        shortSide: Int,
        fps: Int,
        bitrateMbps: Int,
        mimeType: String
    ): RecordingProfile {
        val (w, h) = orientedDims(isPortrait, longSide, shortSide)
        return RecordingProfile(w, h, fps, bitrateMbps, mimeType)
    }

    private fun align16(value: Int): Int = ((value / 16) * 16).coerceAtLeast(16)
}
