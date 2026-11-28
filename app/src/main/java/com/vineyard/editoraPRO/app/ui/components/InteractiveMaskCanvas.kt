package com.vineyard.editoraPRO.app.ui.components

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vineyard.editoraPRO.app.data.model.MaskCorrectionPin
import com.vineyard.editoraPRO.app.data.model.MaskPinMode
import com.vineyard.editoraPRO.app.ui.theme.EditoraAccentCyan
import com.vineyard.editoraPRO.app.ui.theme.EditoraBorder
import com.vineyard.editoraPRO.app.ui.theme.EditoraSurface2
import com.vineyard.editoraPRO.app.ui.theme.EditoraTextPrimary
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Interactive Jetpack Compose component for One-Tap Circle Touch-Up:
 * - Displays the paused preview frame.
 * - Uses a unified awaitEachGesture handler so 2-finger pinch-zoom & panning never trigger phantom taps.
 * - Maps tap coordinates using exact inverse cover-rect geometry across any aspect ratio or zoom level.
 * - Visualizes active correction pins and offers a 1-tap Reset Zoom pill when zoomed in.
 */
@Composable
fun InteractiveMaskCanvas(
    previewBitmap: Bitmap?,
    pinMode: MaskPinMode,
    brushRadiusNorm: Float,
    activePins: List<MaskCorrectionPin>,
    currentTimeSec: Float,
    modifier: Modifier = Modifier,
    testTag: String = "interactive_mask_canvas",
    onTapAddPin: (normX: Float, normY: Float) -> Unit
) {
    var scale by remember { mutableFloatStateOf(1f) }
    var offsetX by remember { mutableFloatStateOf(0f) }
    var offsetY by remember { mutableFloatStateOf(0f) }
    var lastMultiTouchEndMs by remember { mutableLongStateOf(0L) }

    val latestBmp by rememberUpdatedState(previewBitmap)
    val latestOnTapAddPin by rememberUpdatedState(onTapAddPin)

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(Color.Black)
            .border(1.dp, EditoraBorder, RoundedCornerShape(12.dp))
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val downTimeMs = SystemClock.uptimeMillis()
                    val touchSlop = viewConfiguration.touchSlop
                    var maxPointers = 1
                    var totalPanDistance = 0f
                    var didTransform = false
                    var lastTapPos = down.position

                    do {
                        val event = awaitPointerEvent()
                        val pressedCount = event.changes.count { it.pressed }
                        if (event.changes.size > 1 || pressedCount > 1) {
                            maxPointers = max(maxPointers, max(event.changes.size, pressedCount))
                        }

                        val zoomChange = event.calculateZoom()
                        val panChange = event.calculatePan()
                        totalPanDistance += panChange.getDistance()

                        if (pressedCount == 1 && maxPointers == 1) {
                            event.changes.firstOrNull { it.pressed }?.let { lastTapPos = it.position }
                        }

                        val isPinching = maxPointers > 1 || abs(zoomChange - 1f) > 0.005f
                        val isZoomedPan = scale > 1.02f && totalPanDistance > touchSlop

                        if (isPinching || isZoomedPan) {
                            didTransform = true
                            val nextScale = (scale * zoomChange).coerceIn(1f, 5f)
                            scale = nextScale
                            if (nextScale <= 1.01f) {
                                scale = 1f
                                offsetX = 0f
                                offsetY = 0f
                            } else {
                                val maxOffX = (size.width * (nextScale - 1f)) / 2f
                                val maxOffY = (size.height * (nextScale - 1f)) / 2f
                                offsetX = (offsetX + panChange.x).coerceIn(-maxOffX, maxOffX)
                                offsetY = (offsetY + panChange.y).coerceIn(-maxOffY, maxOffY)
                            }
                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                        }
                    } while (event.changes.any { it.pressed })

                    val nowMs = SystemClock.uptimeMillis()
                    if (maxPointers > 1 || didTransform) {
                        lastMultiTouchEndMs = nowMs
                        return@awaitEachGesture
                    }

                    // Fire tap strictly on genuine stationary 1-finger tap (never after pinch/pan!)
                    val elapsedMs = nowMs - downTimeMs
                    val sinceMultiTouchMs = nowMs - lastMultiTouchEndMs
                    if (totalPanDistance <= touchSlop && elapsedMs < 450L && sinceMultiTouchMs > 220L) {
                        val bmp = latestBmp ?: return@awaitEachGesture
                        if (bmp.isRecycled) return@awaitEachGesture

                        val canvasW = size.width.toFloat().coerceAtLeast(1f)
                        val canvasH = size.height.toFloat().coerceAtLeast(1f)
                        val (left, top, drawW, drawH) = computeCoverRect(
                            imgW = bmp.width.toFloat().coerceAtLeast(1f),
                            imgH = bmp.height.toFloat().coerceAtLeast(1f),
                            canvasW = canvasW,
                            canvasH = canvasH,
                            scale = scale,
                            offsetX = offsetX,
                            offsetY = offsetY
                        )

                        val normX = ((lastTapPos.x - left) / max(1f, drawW)).coerceIn(0f, 1f)
                        val normY = ((lastTapPos.y - top) / max(1f, drawH)).coerceIn(0f, 1f)
                        latestOnTapAddPin(normX, normY)
                    }
                }
            }
            .testTag(testTag),
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val bmp = previewBitmap
            if (bmp != null && !bmp.isRecycled) {
                val imgBitmap = bmp.asImageBitmap()
                val canvasWidth = size.width
                val canvasHeight = size.height
                val (left, top, drawW, drawH) = computeCoverRect(
                    imgW = imgBitmap.width.toFloat().coerceAtLeast(1f),
                    imgH = imgBitmap.height.toFloat().coerceAtLeast(1f),
                    canvasW = canvasWidth,
                    canvasH = canvasHeight,
                    scale = scale,
                    offsetX = offsetX,
                    offsetY = offsetY
                )

                drawImageRect(
                    scope = this,
                    bitmap = imgBitmap,
                    left = left,
                    top = top,
                    drawW = drawW,
                    drawH = drawH
                )

                // Render active correction pins aligned identically to the cover rect
                for (pin in activePins) {
                    if (pin.isCandidateForTime(currentTimeSec)) {
                        val pinCx = left + pin.normX * drawW
                        val pinCy = top + pin.normY * drawH
                        val pinR = pin.radiusNorm * drawW

                        val pinColor = if (pin.isInclude) EditoraAccentCyan else Color(0xFFFF5252)
                        drawCircle(
                            color = pinColor.copy(alpha = 0.85f),
                            radius = pinR,
                            center = Offset(pinCx, pinCy),
                            style = Stroke(width = 2.5.dp.toPx())
                        )
                        drawCircle(
                            color = pinColor.copy(alpha = 0.22f),
                            radius = pinR,
                            center = Offset(pinCx, pinCy)
                        )
                    }
                }
            }
        }

        if (scale > 1.05f) {
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = EditoraSurface2.copy(alpha = 0.90f),
                border = androidx.compose.foundation.BorderStroke(1.dp, EditoraBorder),
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(8.dp)
                    .clickable {
                        scale = 1f
                        offsetX = 0f
                        offsetY = 0f
                    }
            ) {
                Text(
                    text = "${"%.1f".format(scale)}× • Reset",
                    color = EditoraTextPrimary,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                )
            }
        }
    }
}

private data class CoverRect(
    val left: Float,
    val top: Float,
    val drawW: Float,
    val drawH: Float
)

private fun computeCoverRect(
    imgW: Float,
    imgH: Float,
    canvasW: Float,
    canvasH: Float,
    scale: Float,
    offsetX: Float,
    offsetY: Float
): CoverRect {
    val imgAspect = imgW / max(1f, imgH)
    val canvasAspect = canvasW / max(1f, canvasH)

    var drawW = canvasW
    var drawH = canvasH
    if (imgAspect > canvasAspect) {
        drawH = canvasH
        drawW = drawH * imgAspect
    } else {
        drawW = canvasW
        drawH = drawW / max(0.001f, imgAspect)
    }

    drawW *= scale
    drawH *= scale

    val left = (canvasW - drawW) / 2f + offsetX
    val top = (canvasH - drawH) / 2f + offsetY
    return CoverRect(left, top, drawW, drawH)
}

private fun drawImageRect(
    scope: DrawScope,
    bitmap: androidx.compose.ui.graphics.ImageBitmap,
    left: Float,
    top: Float,
    drawW: Float,
    drawH: Float
) {
    scope.drawImage(
        image = bitmap,
        dstOffset = IntOffset(left.roundToInt(), top.roundToInt()),
        dstSize = IntSize(drawW.roundToInt(), drawH.roundToInt())
    )
}