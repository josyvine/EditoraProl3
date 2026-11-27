package com.vineyard.editoraPRO.app.data.model

import java.util.UUID
import kotlin.math.abs

/**
 * Immutable data model representing a user-placed mask correction pin/circle.
 * Stored in AppState and consumed by MaskPatchTracker and SmartSegmenter:
 * - Dropped once at [timestampSec] on a missed finger, foot, or unwanted background sliver.
 * - Automatically tracked backward & forward across neighboring frames by MaskPatchTracker.
 */
data class MaskCorrectionPin(
    val id: String = UUID.randomUUID().toString(),
    val timestampSec: Float,
    val normX: Float,
    val normY: Float,
    val radiusNorm: Float = 0.045f,
    val mode: MaskPinMode = MaskPinMode.INCLUDE,
    val spanFrames: Int = 0, // 0 = Auto Bidirectional (~±25 frames ceiling), or 10, 15, 30
    val bodyRelOffset: Pair<Float, Float>? = null, // (dx, dy) relative to person box center / dimensions
    val sampleRgb: List<Int> = emptyList(), // [R, G, B] sampled at circle center
    val patchBytes: ByteArray? = null, // 24x24 luminance template patch for fast correlation tracking
    val patchDim: Int = 24
) {
    val isInclude: Boolean
        get() = mode == MaskPinMode.INCLUDE

    /**
     * Calculates the maximum time window (in seconds) this pin can affect.
     * For Auto (0), defaults to ±0.85s (~25 frames @ 30fps).
     */
    fun maxSpanSec(fps: Int = 30): Float {
        val safeFps = fps.coerceIn(10, 60).toFloat()
        val frames = if (spanFrames <= 0) 25 else (spanFrames / 2).coerceAtLeast(1)
        return frames / safeFps
    }

    /**
     * Fast range pre-check: determines if this pin is within temporal reach of a given timestamp [tSec].
     */
    fun isCandidateForTime(tSec: Float, fps: Int = 30): Boolean {
        val maxDelta = maxSpanSec(fps) + 0.03f
        return abs(tSec - timestampSec) <= maxDelta
    }
}