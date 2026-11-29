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
 * Smart hardware-first MediaCodec video encoder with automatic capability verification
 * and safe multi-tier fallback (up to 4K / 2K, 90 FPS, 40 Mbps VBR, 1s keyframes, real-time priority).
 */
class SmartVideoEncoder {

    companion object {
        private const val TAG = "SmartVideoEncoder"
        private const val MIN_BITRATE_MBPS = 2
        private const val MAX_BITRATE_MBPS = 40
    }

    fun getSafeSupportedProfile(requested: RecordingProfile): RecordingProfile {
        val mimeType = requested.mimeType
        val isPortrait = requested.height > requested.width
        val codecInfo = findHardwareEncoder(mimeType)
            ?: findHardwareEncoder(MediaFormat.MIMETYPE_VIDEO_AVC)
            ?: return makeFallbackProfile(isPortrait, 1280, 720, 30, 8, MediaFormat.MIMETYPE_VIDEO_AVC)

        val effectiveMime = if (codecInfo.supportedTypes.any { it.equals(mimeType, ignoreCase = true) }) {
            mimeType
        } else {
            MediaFormat.MIMETYPE_VIDEO_AVC
        }
        val caps = runCatching {
            codecInfo.getCapabilitiesForType(effectiveMime).videoCapabilities
        }.getOrNull() ?: return makeFallbackProfile(isPortrait, 1280, 720, 30, 8, effectiveMime)

        // Macroblock 16px alignment required by hardware H.264/HEVC encoders
        var targetW = align16(requested.width)
        var targetH = align16(requested.height)
        var targetFps = requested.fps.coerceIn(24, 90)
        val hwMaxMbps = ((caps.bitrateRange?.upper ?: (MAX_BITRATE_MBPS * 1_000_000)) / 1_000_000)
            .coerceIn(MIN_BITRATE_MBPS, MAX_BITRATE_MBPS)
        var targetBitrate = requested.bitrateMbps.coerceIn(MIN_BITRATE_MBPS, hwMaxMbps)

        if (!isSupported(caps, targetW, targetH, targetFps)) {
            // Fallback 1: Keep resolution at 60 FPS if 90 FPS was requested
            if (targetFps > 60 && isSupported(caps, targetW, targetH, 60)) {
                targetFps = 60
                targetBitrate = targetBitrate.coerceAtMost(32)
            } else {
                // Fallback 2: 1080p 60 FPS (respecting portrait or landscape)
                val (fhdW, fhdH) = orientedDims(isPortrait, 1920, 1080)
                if (isSupported(caps, fhdW, fhdH, 60)) {
                    targetW = fhdW
                    targetH = fhdH
                    targetFps = 60
                    targetBitrate = targetBitrate.coerceAtMost(20)
                } else if (isSupported(caps, fhdW, fhdH, 30)) {
                    // Fallback 3: 1080p 30 FPS
                    targetW = fhdW
                    targetH = fhdH
                    targetFps = 30
                    targetBitrate = targetBitrate.coerceAtMost(14)
                } else {
                    // Fallback 4: Universal safe mode (720p 30 FPS)
                    val (hdW, hdH) = orientedDims(isPortrait, 1280, 720)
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
        val safeProfile = getSafeSupportedProfile(requested)
        val usedProfileFallback = safeProfile.width != align16(requested.width) ||
            safeProfile.height != align16(requested.height) ||
            safeProfile.fps != requested.fps ||
            safeProfile.mimeType != requested.mimeType

        return try {
            configureEncoderForProfile(safeProfile, usedProfileFallback)
        } catch (e: Exception) {
            Log.w(TAG, "Primary encoder configure failed for $safeProfile, retrying safe 1080p/720p H.264", e)
            val isPortrait = requested.height > requested.width
            val (w, h) = orientedDims(isPortrait, 1280, 720)
            val emergency = RecordingProfile(
                width = w,
                height = h,
                fps = 30,
                bitrateMbps = requested.bitrateMbps.coerceIn(4, 8),
                mimeType = MediaFormat.MIMETYPE_VIDEO_AVC
            )
            configureEncoderForProfile(emergency, usedFallback = true)
        }
    }

    private fun configureEncoderForProfile(
        profile: RecordingProfile,
        usedFallback: Boolean
    ): PreparedVideoEncoder {
        val hwInfo = findHardwareEncoder(profile.mimeType)
        val encoderCaps = hwInfo?.let {
            runCatching { it.getCapabilitiesForType(profile.mimeType).encoderCapabilities }.getOrNull()
        }

        val format = MediaFormat.createVideoFormat(profile.mimeType, profile.width, profile.height).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
            )
            setInteger(MediaFormat.KEY_BIT_RATE, profile.bitrateMbps * 1_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, profile.fps)
            setInteger(MediaFormat.KEY_CAPTURE_RATE, profile.fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1) // Crisp keyframe every 1 second

            // Enable VBR when supported by hardware encoder for crisp high-motion gameplay
            if (encoderCaps == null || encoderCaps.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)) {
                setInteger(
                    MediaFormat.KEY_BITRATE_MODE,
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
                )
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                setInteger(MediaFormat.KEY_PRIORITY, 0) // Real-time high priority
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

    fun findHardwareEncoder(mimeType: String): MediaCodecInfo? {
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        return list.codecInfos.firstOrNull { info ->
            info.isEncoder &&
                info.supportedTypes.any { it.equals(mimeType, ignoreCase = true) } &&
                isHardwareAcceleratedCodec(info)
        }
    }

    private fun isHardwareAcceleratedCodec(info: MediaCodecInfo): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            info.isHardwareAccelerated
        } else {
            val lower = info.name.lowercase()
            !lower.startsWith("omx.google.") && !lower.startsWith("c2.android.")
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
