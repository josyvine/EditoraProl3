package com.vineyard.editoraPRO.app.domain.vision

import android.graphics.Bitmap
import com.vineyard.editoraPRO.app.data.model.DetectedBox
import com.vineyard.editoraPRO.app.data.model.MaskCorrectionPin
import com.vineyard.editoraPRO.app.data.model.MaskPinMode
import kotlin.math.abs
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
 * - Extracts resolution-independent 24x24 luminance patches (covering a fixed normalized span of image width)
 *   so pins created at any preview/export resolution track identically across 480p proxy, 360p SAM, or 1080p export.
 * - Uses fast region getPixels() buffers (< 0.5ms per frame).
 * - Applies strong core + color-gated circular snapping so tiny fingers/toes fill solidly to 1.0 without spilling onto concrete/foliage.
 */
object MaskPatchTracker {

    private const val PATCH_DIM = 24
    private const val PATCH_NORM_SPAN = 0.065f // 6.5% of image width regardless of bitmap resolution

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

        // 1. Sample 3x3 average RGB around tap center to avoid 1px compression noise
        var sumR = 0
        var sumG = 0
        var sumB = 0
        var rgbCount = 0
        if (!sourceBmp.isRecycled) {
            for (dy in -1..1) {
                val sy = (py + dy).coerceIn(0, h - 1)
                for (dx in -1..1) {
                    val sx = (px + dx).coerceIn(0, w - 1)
                    val c = sourceBmp.getPixel(sx, sy)
                    sumR += (c shr 16) and 0xFF
                    sumG += (c shr 8) and 0xFF
                    sumB += c and 0xFF
                    rgbCount++
                }
            }
        }
        val refR = if (rgbCount > 0) sumR / rgbCount else 0
        val refG = if (rgbCount > 0) sumG / rgbCount else 0
        val refB = if (rgbCount > 0) sumB / rgbCount else 0

        // 2. Extract resolution-independent 24x24 luminance template patch
        val patch = ByteArray(PATCH_DIM * PATCH_DIM)
        if (!sourceBmp.isRecycled) {
            val halfSpanPx = max(6, (w * PATCH_NORM_SPAN * 0.5f).roundToInt())
            val rx0 = (px - halfSpanPx).coerceIn(0, w - 1)
            val ry0 = (py - halfSpanPx).coerceIn(0, h - 1)
            val rx1 = (px + halfSpanPx).coerceIn(rx0 + 1, w)
            val ry1 = (py + halfSpanPx).coerceIn(ry0 + 1, h)
            val rw = (rx1 - rx0).coerceAtLeast(1)
            val rh = (ry1 - ry0).coerceAtLeast(1)
            val region = IntArray(rw * rh)
            sourceBmp.getPixels(region, 0, rw, rx0, ry0, rw, rh)

            for (dy in 0 until PATCH_DIM) {
                val fy = dy.toFloat() / (PATCH_DIM - 1).toFloat()
                val sy = ((py - halfSpanPx + fy * (halfSpanPx * 2f)).roundToInt() - ry0).coerceIn(0, rh - 1)
                val rowOff = sy * rw
                for (dx in 0 until PATCH_DIM) {
                    val fx = dx.toFloat() / (PATCH_DIM - 1).toFloat()
                    val sx = ((px - halfSpanPx + fx * (halfSpanPx * 2f)).roundToInt() - rx0).coerceIn(0, rw - 1)
                    val c = region[rowOff + sx]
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

        val w = sourceBmp.width.coerceAtLeast(1)
        val h = sourceBmp.height.coerceAtLeast(1)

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

            // 2. Resolution-independent local patch search (~5.5% of image width)
            val searchRadiusPx = max(8, (w * 0.055f).roundToInt())
            val predPx = (predNormX * (w - 1)).roundToInt()
            val predPy = (predNormY * (h - 1)).roundToInt()

            val (bestX, bestY, score) = searchBestPatchMatch(
                sourceBmp = sourceBmp,
                centerPx = predPx,
                centerPy = predPy,
                searchRadius = searchRadiusPx,
                patchBytes = pin.patchBytes
            )

            // Auto-Stop Rule B: If tracking correlation drops too low (occlusion or scene cut), stop cleanly
            if (score < 0.42f) {
                return@mapNotNull null
            }

            val finalNormX = (bestX.toFloat() / max(1, w - 1).toFloat()).coerceIn(0f, 1f)
            val finalNormY = (bestY.toFloat() / max(1, h - 1).toFloat()).coerceIn(0f, 1f)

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
     * - Solid core plateau (0..55% of radius) drives matching finger/shoe pixels cleanly to 1.0 (+ Add)
     *   or unwanted background pixels cleanly to 0.0 (- Erase) without spilling onto surrounding colors.
     */
    fun applyColorAwareRefinement(
        mask: MaskResult,
        sourceBmp: Bitmap,
        trackedPins: List<TrackedPinState>
    ): MaskResult {
        if (trackedPins.isEmpty() || sourceBmp.isRecycled) return mask

        val w = mask.width
        val h = mask.height
        val outData = mask.data.copyOf()

        val bmpW = sourceBmp.width.coerceAtLeast(1)
        val bmpH = sourceBmp.height.coerceAtLeast(1)

        for (pin in trackedPins) {
            val cx = pin.normX * (w - 1)
            val cy = pin.normY * (h - 1)
            val rPx = max(3f, pin.radiusNorm * w)
            val r2 = rPx * rPx

            val minX = max(0, (cx - rPx).toInt())
            val maxX = min(w - 1, (cx + rPx).toInt())
            val minY = max(0, (cy - rPx).toInt())
            val maxY = min(h - 1, (cy + rPx).toInt())

            // Read source region pixels once for fast color gating
            val bMinX = ((minX.toFloat() / max(1, w - 1)) * (bmpW - 1)).toInt().coerceIn(0, bmpW - 1)
            val bMaxX = ((maxX.toFloat() / max(1, w - 1)) * (bmpW - 1)).toInt().coerceIn(bMinX, bmpW - 1)
            val bMinY = ((minY.toFloat() / max(1, h - 1)) * (bmpH - 1)).toInt().coerceIn(0, bmpH - 1)
            val bMaxY = ((maxY.toFloat() / max(1, h - 1)) * (bmpH - 1)).toInt().coerceIn(bMinY, bmpH - 1)
            val regW = (bMaxX - bMinX + 1).coerceAtLeast(1)
            val regH = (bMaxY - bMinY + 1).coerceAtLeast(1)
            val regionPx = IntArray(regW * regH)
            sourceBmp.getPixels(regionPx, 0, regW, bMinX, bMinY, regW, regH)

            val hasRefRgb = pin.sampleRgb.size >= 3
            val refR = if (hasRefRgb) pin.sampleRgb[0].toFloat() else 0f
            val refG = if (hasRefRgb) pin.sampleRgb[1].toFloat() else 0f
            val refB = if (hasRefRgb) pin.sampleRgb[2].toFloat() else 0f

            for (y in minY..maxY) {
                val rowOff = y * w
                val dy = y - cy
                val dy2 = dy * dy
                val bmpY = (((y.toFloat() / max(1, h - 1)) * (bmpH - 1)).roundToInt() - bMinY).coerceIn(0, regH - 1)
                val bmpRowOff = bmpY * regW

                for (x in minX..maxX) {
                    val dx = x - cx
                    val dist2 = dx * dx + dy2
                    if (dist2 <= r2) {
                        val normDist = sqrt(dist2) / rPx
                        // Solid core plateau up to 55% of radius, smooth falloff over 55%..100%
                        val spatial = if (normDist <= 0.55f) {
                            1.0f
                        } else {
                            val t = ((normDist - 0.55f) / 0.45f).coerceIn(0f, 1f)
                            1.0f - (t * t * (3f - 2f * t))
                        }

                        val colorStrength = if (hasRefRgb) {
                            val bmpX = (((x.toFloat() / max(1, w - 1)) * (bmpW - 1)).roundToInt() - bMinX).coerceIn(0, regW - 1)
                            val px = regionPx[bmpRowOff + bmpX]
                            val cr = ((px shr 16) and 0xFF).toFloat()
                            val cg = ((px shr 8) and 0xFF).toFloat()
                            val cb = (px and 0xFF).toFloat()
                            val cDist = sqrt((cr - refR) * (cr - refR) + (cg - refG) * (cg - refG) + (cb - refB) * (cb - refB))
                            when {
                                cDist <= 55f -> 1.0f
                                cDist >= 115f -> 0.0f
                                else -> {
                                    val ct = (cDist - 55f) / 60f
                                    1.0f - (ct * ct * (3f - 2f * ct))
                                }
                            }
                        } else {
                            1.0f
                        }

                        // Small bullseye boost right at exact tapped spot so direct hits always fill/erase cleanly
                        val bullseye = if (normDist <= 0.30f && colorStrength > 0.15f) 0.92f else 0f
                        val strength = max(bullseye, spatial * colorStrength) * pin.confidence.coerceIn(0.65f, 1.0f)

                        val idx = rowOff + x
                        val curVal = outData[idx]
                        if (pin.isInclude) {
                            outData[idx] = max(curVal, strength.coerceIn(0f, 1f))
                        } else {
                            outData[idx] = min(curVal, (1.0f - strength).coerceIn(0f, 1f))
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
        val w = sourceBmp.width.coerceAtLeast(1)
        val h = sourceBmp.height.coerceAtLeast(1)
        val halfSpanPx = max(6, (w * PATCH_NORM_SPAN * 0.5f).roundToInt())

        val rx0 = (centerPx - searchRadius - halfSpanPx).coerceIn(0, w - 1)
        val ry0 = (centerPy - searchRadius - halfSpanPx).coerceIn(0, h - 1)
        val rx1 = (centerPx + searchRadius + halfSpanPx).coerceIn(rx0 + 1, w)
        val ry1 = (centerPy + searchRadius + halfSpanPx).coerceIn(ry0 + 1, h)
        val rw = (rx1 - rx0).coerceAtLeast(1)
        val rh = (ry1 - ry0).coerceAtLeast(1)
        val region = IntArray(rw * rh)
        sourceBmp.getPixels(region, 0, rw, rx0, ry0, rw, rh)

        var bestX = centerPx.coerceIn(0, w - 1)
        var bestY = centerPy.coerceIn(0, h - 1)
        var minDiff = Float.MAX_VALUE

        val step = max(1, searchRadius / 10)
        val startX = (centerPx - searchRadius).coerceIn(0, w - 1)
        val endX = (centerPx + searchRadius).coerceIn(startX, w - 1)
        val startY = (centerPy - searchRadius).coerceIn(0, h - 1)
        val endY = (centerPy + searchRadius).coerceIn(startY, h - 1)

        var samplesChecked = 0
        for (dy in 0 until PATCH_DIM step 3) {
            for (dx in 0 until PATCH_DIM step 3) {
                samplesChecked++
            }
        }
        val denomSamples = max(1, samplesChecked).toFloat()

        for (cy in startY..endY step step) {
            for (cx in startX..endX step step) {
                var sad = 0f
                for (dy in 0 until PATCH_DIM step 3) {
                    val fy = dy.toFloat() / (PATCH_DIM - 1).toFloat()
                    val sy = ((cy - halfSpanPx + fy * (halfSpanPx * 2f)).roundToInt() - ry0).coerceIn(0, rh - 1)
                    val rowOff = sy * rw
                    for (dx in 0 until PATCH_DIM step 3) {
                        val fx = dx.toFloat() / (PATCH_DIM - 1).toFloat()
                        val sx = ((cx - halfSpanPx + fx * (halfSpanPx * 2f)).roundToInt() - rx0).coerceIn(0, rw - 1)
                        val c = region[rowOff + sx]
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

        val avgDiff = minDiff / denomSamples
        val confidence = (1.0f - avgDiff / 95f).coerceIn(0f, 1f)
        return MatchCandidate(bestX, bestY, confidence)
    }
}