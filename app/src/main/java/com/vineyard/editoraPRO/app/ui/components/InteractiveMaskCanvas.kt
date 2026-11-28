package com.vineyard.editoraPRO.app.ui.components

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.vineyard.editoraPRO.app.data.model.MaskCorrectionPin
import com.vineyard.editoraPRO.app.data.model.MaskPinMode
import com.vineyard.editoraPRO.app.ui.theme.EditoraAccentCyan
import com.vineyard.editoraPRO.app.ui.theme.EditoraBorder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Interactive Jetpack Compose component for One-Tap Circle Touch-Up:
 * - Displays the paused preview frame.
 * - Supports smooth pinch-to-zoom (1x to 5x) and drag panning so users can inspect tiny fingers/toes.
 * - Captures a single tap coordinate to place a correction circle (+ Add / - Erase).
 * - Visualizes active correction pins and existing overlay markers on the canvas.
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

    val primaryColor = if (pinMode == MaskPinMode.INCLUDE) EditoraAccentCyan else Color(0xFFFF5252)

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(Color.Black)
            .border(1.dp, EditoraBorder, RoundedCornerShape(12.dp))
            .pointerInput(Unit) {
                detectTransformGestures { _, pan, zoomChange, _ ->
                    scale = (scale * zoomChange).coerceIn(1f, 5f)
                    if (scale <= 1f) {
                        offsetX = 0f
                        offsetY = 0f
                    } else {
                        val maxOffX = (size.width * (scale - 1f)) / 2f
                        val maxOffY = (size.height * (scale - 1f)) / 2f
                        offsetX = (offsetX + pan.x).coerceIn(-maxOffX, maxOffX)
                        offsetY = (offsetY + pan.y).coerceIn(-maxOffY, maxOffY)
                    }
                }
            }
            .pointerInput(scale, offsetX, offsetY) {
                detectTapGestures { tapOffset ->
                    val w = size.width.toFloat().coerceAtLeast(1f)
                    val h = size.height.toFloat().coerceAtLeast(1f)

                    // Map tap coordinate from zoomed view space back to normalized [0..1] video cover space
                    val viewCenterX = w * 0.5f + offsetX
                    val viewCenterY = h * 0.5f + offsetY
                    val localX = (tapOffset.x - viewCenterX) / scale + w * 0.5f
                    val localY = (tapOffset.y - viewCenterY) / scale + h * 0.5f

                    val normX = (localX / w).coerceIn(0f, 1f)
                    val normY = (localY / h).coerceIn(0f, 1f)
                    onTapAddPin(normX, normY)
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

                drawImageInCoverMode(
                    scope = this,
                    bitmap = imgBitmap,
                    canvasW = canvasWidth,
                    canvasH = canvasHeight,
                    scale = scale,
                    offsetX = offsetX,
                    offsetY = offsetY
                )

                // Render active correction pins that apply to this timestamp frame
                for (pin in activePins) {
                    if (pin.isCandidateForTime(currentTimeSec)) {
                        val pinCx = canvasWidth * 0.5f + offsetX + (pin.normX - 0.5f) * canvasWidth * scale
                        val pinCy = canvasHeight * 0.5f + offsetY + (pin.normY - 0.5f) * canvasHeight * scale
                        val pinR = pin.radiusNorm * canvasWidth * scale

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
    }
}

private fun drawImageInCoverMode(
    scope: DrawScope,
    bitmap: androidx.compose.ui.graphics.ImageBitmap,
    canvasW: Float,
    canvasH: Float,
    scale: Float,
    offsetX: Float,
    offsetY: Float
) {
    val imgW = bitmap.width.toFloat()
    val imgH = bitmap.height.toFloat()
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

    scope.drawImage(
        image = bitmap,
        dstOffset = androidx.compose.ui.unit.IntOffset(left.roundToInt(), top.roundToInt()),
        dstSize = androidx.compose.ui.unit.IntSize(drawW.roundToInt(), drawH.roundToInt())
    )
}

private fun roundToInt(v: Float): Int = v.roundToInt()