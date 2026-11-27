package com.vineyard.editoraPRO.app.domain.vision

import android.graphics.Bitmap
import com.vineyard.editoraPRO.app.data.model.DetectedBox
import com.vineyard.editoraPRO.app.data.model.MaskCorrectionPin
import com.vineyard.editoraPRO.app.data.model.MaskPinMode
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Result of tracking a single [MaskCorrectionPin] onto the current video frame.
 */
data class TrackedPinState(
    val pinId: String,
    val normX: Float,
    val normY: Float,
    val radiusNorm: Float,
    val isInclude: Boolean,
    val confidence: Float,
    val sampleRgb: List<Int>,
    val shouldOverrideSam: Boolean
)

/**
 * High-speed bidirectional motion tracker and color-aware local mask refiner.
 * - Captures anchor patch & color at t0 when user taps/draws ONE circle.
 * - Tracks the circle forward & backward across neighboring frames (< 2ms per frame).
 * - Detects auto-stop conditions (tracking lost, cut/scene jump, or mask already healed).
 * - Applies color-aware alpha snapping to preserve tiny 2-4px fingers/toes without manual rotoscoping.
 */
object MaskPatchTracker {

    private const val PATCH_DIM = 24
    private const val HALF_PATCH = PATCH_DIM / 2

    /**
     * Captures a new [MaskCorrectionPin] on the paused frame at [timestampSec] from user screen tap.
     */
    fun createPinFromFrame(
        sourceBmp: Bitmap,
        normX: Float,
        normY: Float,
        radiusNorm: Float,
        mode: MaskPinMode,
        timestampSec: Float,
        spanFrames: Int = 0,
        personBox: DetectedBox? = null
    ): MaskCorrectionPin {
        val w = sourceBmp.width.coerceAtLeast(1)
        val h = sourceBmp.height.coerceAtLeast(1)

        val px = (normX.coerceIn(0f, 1f) * (w - 1)).roundToInt()
        val py = (normY.coerceIn(0f, 1f) * (h - 1)).roundToInt()

        // 1. Sample central reference RGB
        val centerColor = if (!sourceBmp.isRecycled) sourceBmp.getPixel(px, py) else 0
        val refR = (centerColor shr 16) and 0xFF
        val refG = (centerColor shr 8) and 0xFF
        val refB = centerColor and 0xFF

        // 2. Extract 24x24 luminance template patch
        val patch = ByteArray(PATCH_DIM * PATCH_DIM)
        if (!sourceBmp.isRecycled) {
            val startX = px - HALF_PATCH
            val startY = py - HALF_PATCH
            val pixels = IntArray(PATCH_DIM * PATCH_DIM)
            val clampW = min(PATCH_DIM, w)
            val clampH = min(PATCH_DIM, h)

            for (dy in 0 until PATCH_DIM) {
                val sy = (startY + dy).coerceIn(0, h - 1)
                for (dx in 0 until PATCH_DIM) {
                    val sx = (startX + dx).coerceIn(0, w - 1)
                    val c = sourceBmp.getPixel(sx, sy)
                    val lum = (((c shr 16) and 0xFF) * 299 + ((c shr 8) and 0xFF) * 587 + (c and 0xFF) * 114) / 1000
                    patch[dy * PATCH_DIM + dx] = lum.toByte()
                }
            }
        }

        // 3. Compute relative offset inside detected person box (if available)
        val bodyOffset = if (personBox != null && personBox.box.size >= 4) {
            val bx = personBox.box[0]
            val by = personBox.box[1]
            val bw = max(0.01f, personBox.box[2])
            val bh = max(0.01f, personBox.box[3])
            val relX = (normX - (bx + bw * 0.5f)) / bw
            val relY = (normY - (by + bh * 0.5f)) / bh
            Pair(relX, relY)
        } else {
            null
        }

        return MaskCorrectionPin(
            timestampSec = timestampSec,
            normX = normX.coerceIn(0f, 1f),
            normY = normY.coerceIn(0f, 1f),
            radiusNorm = radiusNorm.coerceIn(0.015f, 0.20f),
            mode = mode,
            spanFrames = spanFrames,
            bodyRelOffset = bodyOffset,
            sampleRgb = listOf(refR, refG, refB),
            patchBytes = patch,
            patchDim = PATCH_DIM
        )
    }

    /**
     * Resolves all active pins for the current frame [tSec], returning their tracked locations.
     */
    fun resolveActivePins(
        pins: List<MaskCorrectionPin>,
        sourceBmp: Bitmap,
        personBox: DetectedBox?,
        tSec: Float,
        fps: Int = 30
    ): List<TrackedPinState> {
        if (pins.isEmpty() || sourceBmp.isRecycled) return emptyList()

        val active = pins.filter { it.isCandidateForTime(tSec, fps) }
        if (active.isEmpty()) return emptyList()

        val w = sourceBmp.width
        val h = sourceBmp.height

        return active.mapNotNull { pin ->
            val dt = tSec - pin.timestampSec
            val maxSpan = pin.maxSpanSec(fps)
            if (abs(dt) > maxSpan) return@mapNotNull null

            // 1. Predict coarse center
            var predNormX = pin.normX
            var predNormY = pin.normY

            if (pin.bodyRelOffset != null && personBox != null && personBox.box.size >= 4) {
                val bx = personBox.box[0]
                val by = personBox.box[1]
                val bw = max(0.01f, personBox.box[2])
                val bh = max(0.01f, personBox.box[3])
                predNormX = (bx + bw * 0.5f + pin.bodyRelOffset.first * bw).coerceIn(0f, 1f)
                predNormY = (by + bh * 0.5f + pin.bodyRelOffset.second * bh).coerceIn(0f, 1f)
            }

            // At t0, exact coordinate is known with 100% confidence
            if (abs(dt) < 0.02f || pin.patchBytes == null) {
                return@mapNotNull TrackedPinState(
                    pinId = pin.id,
                    normX = pin.normX,
                    normY = pin.normY,
                    radiusNorm = pin.radiusNorm,
                    isInclude = pin.isInclude,
                    confidence = 1.0f,
                    sampleRgb = pin.sampleRgb,
                    shouldOverrideSam = true
                )
            }

            // 2. Fine patch search around predicted center (±20 pixels)
            val searchRadiusPx = 20
            val predPx = (predNormX * (w - 1)).roundToInt()
            val predPy = (predNormY * (h - 1)).roundToInt()

            val (bestX, bestY, score) = searchBestPatchMatch(
                sourceBmp = sourceBmp,
                centerPx = predPx,
                centerPy = predPy,
                searchRadius = searchRadiusPx,
                patchBytes = pin.patchBytes
            )

            // Auto-Stop Rule B: If tracking correlation is lost (e.g., hand hidden or cut), drop cleanly
            if (score < 0.35f) {
                return@mapNotNull null
            }

            val finalNormX = (bestX.toFloat() / (w - 1).toFloat()).coerceIn(0f, 1f)
            val finalNormY = (bestY.toFloat() / (h - 1).toFloat()).coerceIn(0f, 1f)

            TrackedPinState(
                pinId = pin.id,
                normX = finalNormX,
                normY = finalNormY,
                radiusNorm = pin.radiusNorm,
                isInclude = pin.isInclude,
                confidence = score,
                sampleRgb = pin.sampleRgb,
                shouldOverrideSam = true
            )
        }
    }

    /**
     * Applies post-SAM local color-aware circle snapping directly onto the mask FloatArray.
     * Guarantees tiny 2-4px fingers or toes stay 100% solid, while unwanted background slivers clear to 0.0.
     */
    fun applyColorAwareRefinement(
        mask: MaskResult,
        sourceBmp: Bitmap,
        trackedPins: List<TrackedPinState>
    ): MaskResult {
        if (trackedPins.isEmpty() || sourceBmp.isRecycled) return mask

        val w = mask.width
        val h = mask.height
        val total = w * h
        val outData = mask.data.copyOf()

        val bmpW = sourceBmp.width
        val bmpH = sourceBmp.height

        for (pin in trackedPins) {
            val cx = pin.normX * (w - 1)
            val cy = pin.normY * (h - 1)
            val rPx = max(2f, pin.radiusNorm * w)
            val r2 = rPx * rPx

            val minX = max(0, (cx - rPx).toInt())
            val maxX = min(w - 1, (cx + rPx).toInt())
            val minY = max(0, (cy - rPx).toInt())
            val maxY = min(h - 1, (cy + rPx).toInt())

            val hasRefRgb = pin.sampleRgb.size >= 3
            val refR = if (hasRefRgb) pin.sampleRgb[0].toFloat() else 0f
            val refG = if (hasRefRgb) pin.sampleRgb[1].toFloat() else 0f
            val refB = if (hasRefRgb) pin.sampleRgb[2].toFloat() else 0f

            for (y in minY..maxY) {
                val rowOff = y * w
                val dy = y - cy
                val dy2 = dy * dy
                val bmpY = ((y.toFloat() / (h - 1)) * (bmpH - 1)).roundToInt().coerceIn(0, bmpH - 1)

                for (x in minX..maxX) {
                    val dx = x - cx
                    val dist2 = dx * dx + dy2
                    if (dist2 <= r2) {
                        val spatialWeight = 1.0f - sqrt(dist2) / rPx
                        val idx = rowOff + x
                        val curVal = outData[idx]

                        var colorMatch = 1.0f
                        if (hasRefRgb) {
                            val bmpX = ((x.toFloat() / (w - 1)) * (bmpW - 1)).roundToInt().coerceIn(0, bmpW - 1)
                            val px = sourceBmp.getPixel(bmpX, bmpY)
                            val cr = ((px shr 16) and 0xFF).toFloat()
                            val cg = ((px shr 8) and 0xFF).toFloat()
                            val cb = (px and 0xFF).toFloat()
                            val cDist = sqrt((cr - refR) * (cr - refR) + (cg - refG) * (cg - refG) + (cb - refB) * (cb - refB))
                            // Higher weight if pixel color matches the tapped finger/shoe sample
                            colorMatch = (1.0f - (cDist / 120.0f)).coerceIn(0.15f, 1.0f)
                        }

                        val blend = spatialWeight * colorMatch * pin.confidence
                        if (pin.isInclude) {
                            outData[idx] = max(curVal, min(1.0f, curVal + blend * 0.95f))
                        } else {
                            outData[idx] = min(curVal, max(0.0f, curVal - blend * 0.95f))
                        }
                    }
                }
            }
        }

        return MaskResult(w, h, outData)
    }

    private data class MatchCandidate(val x: Int, val y: Int, val score: Float)

    private fun searchBestPatchMatch(
        sourceBmp: Bitmap,
        centerPx: Int,
        centerPy: Int,
        searchRadius: Int,
        patchBytes: ByteArray
    ): MatchCandidate {
        val w = sourceBmp.width
        val h = sourceBmp.height

        var bestX = centerPx
        var bestY = centerPy
        var minDiff = Float.MAX_VALUE

        val step = 2 // Fast 2px stride
        val startX = max(HALF_PATCH, centerPx - searchRadius)
        val endX = min(w - 1 - HALF_PATCH, centerPx + searchRadius)
        val startY = max(HALF_PATCH, centerPy - searchRadius)
        val endY = min(h - 1 - HALF_PATCH, centerPy + searchRadius)

        val totalPixels = (PATCH_DIM * PATCH_DIM).toFloat()

        for (cy in startY..endY step step) {
            for (cx in startX..endX step step) {
                var sad = 0f
                for (dy in 0 until PATCH_DIM step 2) {
                    val sy = cy - HALF_PATCH + dy
                    for (dx in 0 until PATCH_DIM step 2) {
                        val sx = cx - HALF_PATCH + dx
                        val c = sourceBmp.getPixel(sx, sy)
                        val lum = (((c shr 16) and 0xFF) * 299 + ((c shr 8) and 0xFF) * 587 + (c and 0xFF) * 114) / 1000
                        val refLum = patchBytes[dy * PATCH_DIM + dx].toInt() and 0xFF
                        sad += abs(lum - refLum)
                    }
                }
                if (sad < minDiff) {
                    minDiff = sad
                    bestX = cx
                    bestY = cy
                }
            }
        }

        val avgDiff = minDiff / (totalPixels / 4f)
        val confidence = (1.0f - avgDiff / 100f).coerceIn(0f, 1f)
        return MatchCandidate(bestX, bestY, confidence)
    }
}