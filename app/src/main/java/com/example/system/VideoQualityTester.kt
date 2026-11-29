package com.example.system

import android.graphics.Color
import android.graphics.Paint
import android.media.MediaCodec
import android.view.Surface
import com.example.data.RecorderSettings
import com.example.recording.RecordingProfile
import com.example.recording.SmartVideoEncoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

data class VideoQualityTestResult(
    val passed: Boolean,
    val encoderName: String,
    val resolutionLabel: String,
    val targetFps: Int,
    val achievedFps: Float,
    val avgFrameEncodeMs: Float,
    val summary: String
)

/**
 * Runs a real hardware MediaCodec encoding benchmark using SmartVideoEncoder
 * (VBR, 1s keyframes, real-time priority) to verify smooth real-time encoding before gaming.
 */
object VideoQualityTester {

    suspend fun runBenchmark(settings: RecorderSettings): VideoQualityTestResult =
        withContext(Dispatchers.Default) {
            val (reqWidth, reqHeight) = settings.resolution.alignedDimensions(isLandscape = true)
            val reqFps = settings.fps.value
            val reqBitrateMbps = settings.effectiveVideoBitrateMbps().roundToInt().coerceIn(2, 40)

            var codec: MediaCodec? = null
            var inputSurface: Surface? = null

            try {
                val smartEncoder = SmartVideoEncoder()
                val prepared = smartEncoder.prepareVideoEncoder(
                    RecordingProfile(
                        width = reqWidth,
                        height = reqHeight,
                        fps = reqFps,
                        bitrateMbps = reqBitrateMbps,
                        mimeType = settings.codec.mimeType
                    )
                )
                codec = prepared.codec
                inputSurface = prepared.inputSurface
                val applied = prepared.appliedProfile
                val width = applied.width
                val height = applied.height
                val targetFps = applied.fps
                val codecName = prepared.encoderName

                codec.start()

                val testFrames = (targetFps * 1.2f).roundToInt().coerceIn(24, 96)
                val paint = Paint().apply { isAntiAlias = false }
                val bufferInfo = MediaCodec.BufferInfo()

                val startNs = System.nanoTime()
                var encodedPackets = 0

                for (frameIdx in 0 until testFrames) {
                    val canvas = inputSurface.lockHardwareCanvas()
                    try {
                        canvas.drawColor(Color.rgb(12, 16, 28))
                        paint.color = Color.rgb(59, 130, 246)
                        val x = ((frameIdx * 37) % width).toFloat()
                        canvas.drawRect(x, 0f, (x + 120f).coerceAtMost(width.toFloat()), height.toFloat(), paint)
                    } finally {
                        inputSurface.unlockCanvasAndPost(canvas)
                    }

                    while (true) {
                        val outIdx = codec.dequeueOutputBuffer(bufferInfo, 2_000L)
                        if (outIdx >= 0) {
                            if (bufferInfo.size > 0) encodedPackets++
                            codec.releaseOutputBuffer(outIdx, false)
                        } else {
                            break
                        }
                    }
                }

                codec.signalEndOfInputStream()
                val drainDeadline = System.nanoTime() + 500_000_000L
                while (System.nanoTime() < drainDeadline) {
                    val outIdx = codec.dequeueOutputBuffer(bufferInfo, 10_000L)
                    if (outIdx >= 0) {
                        if (bufferInfo.size > 0) encodedPackets++
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                    } else if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        break
                    }
                }

                val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000f).coerceAtLeast(1f)
                val achievedFps = (testFrames * 1000f) / elapsedMs
                val avgEncodeMs = elapsedMs / testFrames
                val stable = achievedFps >= targetFps * 0.85f && encodedPackets > 0

                val fallbackNote = if (prepared.usedFallback) {
                    " Auto-adjusted to safe hardware profile (${width}×${height} @ ${targetFps} FPS, ${applied.bitrateMbps} Mbps)."
                } else ""

                val verdict = if (stable) {
                    "Smooth VBR hardware encoding confirmed (${achievedFps.roundToInt()} FPS, ${"%.1f".format(avgEncodeMs)} ms/frame).$fallbackNote"
                } else {
                    "Encoder reached ${achievedFps.roundToInt()} FPS at ${width}×${height}. Consider lowering resolution or enabling Adaptive FPS.$fallbackNote"
                }

                VideoQualityTestResult(
                    passed = stable,
                    encoderName = codecName,
                    resolutionLabel = "${width}×${height}",
                    targetFps = targetFps,
                    achievedFps = achievedFps,
                    avgFrameEncodeMs = avgEncodeMs,
                    summary = verdict
                )
            } catch (e: Exception) {
                VideoQualityTestResult(
                    passed = false,
                    encoderName = settings.codec.displayName,
                    resolutionLabel = "${reqWidth}×${reqHeight}",
                    targetFps = reqFps,
                    achievedFps = 0f,
                    avgFrameEncodeMs = 0f,
                    summary = "Hardware test failed: ${e.localizedMessage ?: "Unsupported encoder configuration."}"
                )
            } finally {
                runCatching { inputSurface?.release() }
                runCatching { codec?.stop() }
                runCatching { codec?.release() }
            }
        }
}
