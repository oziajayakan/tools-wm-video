package com.example.ui.components

import android.graphics.Bitmap
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CompareArrows
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.model.DetectedRegion
import com.example.model.ViewportMode
import kotlin.math.min
import kotlin.math.roundToInt

@Composable
fun InteractiveFrameCanvas(
    beforeBitmap: Bitmap,
    afterBitmap: Bitmap?,
    regions: List<DetectedRegion>,
    selectedRegionId: String?,
    viewportMode: ViewportMode,
    splitFraction: Float,
    isAnalyzing: Boolean,
    onSplitChange: (Float) -> Unit,
    onSelectRegion: (String?) -> Unit,
    onMoveSelectedRegion: (Float, Float) -> Unit,
    modifier: Modifier = Modifier
) {
    val primaryColor = MaterialTheme.colorScheme.primary
    val amberColor = MaterialTheme.colorScheme.secondary
    val emeraldColor = MaterialTheme.colorScheme.tertiary
    val surfaceColor = MaterialTheme.colorScheme.surfaceContainerLowest
    val borderColor = MaterialTheme.colorScheme.outline
    val compareHandleCd = stringResource(R.string.cd_compare_handle)
    val frameCd = stringResource(R.string.cd_video_frame)

    val infiniteTransition = rememberInfiniteTransition(label = "ai_scanner")
    val scanProgress by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1900, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "scan_line"
    )

    val density = LocalDensity.current
    val resolvedAfter = afterBitmap ?: beforeBitmap

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.large)
            .background(surfaceColor)
            .border(1.dp, borderColor, MaterialTheme.shapes.large)
            .testTag("video_preview_canvas")
            .semantics { contentDescription = frameCd },
        contentAlignment = Alignment.Center
    ) {
        val boxW = constraints.maxWidth.toFloat().coerceAtLeast(1f)
        val boxH = constraints.maxHeight.toFloat().coerceAtLeast(1f)
        val imgRatio = beforeBitmap.width.toFloat() / beforeBitmap.height.toFloat().coerceAtLeast(1f)
        val boxRatio = boxW / boxH
        val drawW = if (imgRatio > boxRatio) boxW else boxH * imgRatio
        val drawH = if (imgRatio > boxRatio) boxW / imgRatio else boxH
        val offsetX = (boxW - drawW) / 2f
        val offsetY = (boxH - drawH) / 2f

        // Base bitmap layer
        when (viewportMode) {
            ViewportMode.BEFORE -> {
                Image(
                    bitmap = beforeBitmap.asImageBitmap(),
                    contentDescription = frameCd,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize()
                )
            }
            ViewportMode.AFTER, ViewportMode.DETECT -> {
                Image(
                    bitmap = resolvedAfter.asImageBitmap(),
                    contentDescription = frameCd,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize()
                )
            }
            ViewportMode.SPLIT -> {
                // Full AFTER underneath
                Image(
                    bitmap = resolvedAfter.asImageBitmap(),
                    contentDescription = frameCd,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize()
                )
                // BEFORE clipped cleanly to left side of splitFraction
                Image(
                    bitmap = beforeBitmap.asImageBitmap(),
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxSize()
                        .drawWithContent {
                            clipRect(right = size.width * splitFraction) {
                                this@drawWithContent.drawContent()
                            }
                        }
                )
            }
        }

        // AI detection bounding box overlay (shown in DETECT mode or lightly in AFTER if analyzing)
        if (viewportMode == ViewportMode.DETECT && regions.isNotEmpty()) {
            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(regions, selectedRegionId, drawW, drawH, offsetX, offsetY) {
                        detectTapGestures { tap ->
                            val hit = regions.lastOrNull { reg ->
                                val l = offsetX + (reg.left / 1000f) * drawW
                                val t = offsetY + (reg.top / 1000f) * drawH
                                val r = offsetX + (reg.right / 1000f) * drawW
                                val b = offsetY + (reg.bottom / 1000f) * drawH
                                tap.x in l..r && tap.y in t..b
                            }
                            onSelectRegion(hit?.id)
                        }
                    }
                    .pointerInput(selectedRegionId, drawW, drawH) {
                        if (selectedRegionId != null) {
                            detectDragGestures { change, dragAmount ->
                                change.consume()
                                onMoveSelectedRegion(
                                    dragAmount.x / drawW.coerceAtLeast(1f),
                                    dragAmount.y / drawH.coerceAtLeast(1f)
                                )
                            }
                        }
                    }
            ) {
                for (reg in regions) {
                    val l = offsetX + (reg.left / 1000f) * drawW
                    val t = offsetY + (reg.top / 1000f) * drawH
                    val r = offsetX + (reg.right / 1000f) * drawW
                    val b = offsetY + (reg.bottom / 1000f) * drawH
                    val rectW = (r - l).coerceAtLeast(12f)
                    val rectH = (b - t).coerceAtLeast(12f)
                    val isSelected = reg.id == selectedRegionId
                    val boxColor = when {
                        !reg.enabled -> Color.Gray.copy(alpha = 0.5f)
                        isSelected -> primaryColor
                        else -> amberColor
                    }

                    // Soft tint fill
                    drawRoundRect(
                        color = boxColor.copy(alpha = if (isSelected) 0.16f else 0.08f),
                        topLeft = Offset(l, t),
                        size = Size(rectW, rectH),
                        cornerRadius = CornerRadius(12f, 12f)
                    )
                    // Dashed frame
                    drawRoundRect(
                        color = boxColor,
                        topLeft = Offset(l, t),
                        size = Size(rectW, rectH),
                        cornerRadius = CornerRadius(12f, 12f),
                        style = Stroke(
                            width = if (isSelected) 4f else 2.5f,
                            pathEffect = if (reg.enabled) null else PathEffect.dashPathEffect(floatArrayOf(10f, 10f))
                        )
                    )
                    // Precision studio corner brackets
                    val corner = min(rectW, rectH) * 0.2f
                    val strokeW = if (isSelected) 6f else 4f
                    drawLine(boxColor, Offset(l, t), Offset(l + corner, t), strokeW)
                    drawLine(boxColor, Offset(l, t), Offset(l, t + corner), strokeW)
                    drawLine(boxColor, Offset(r, t), Offset(r - corner, t), strokeW)
                    drawLine(boxColor, Offset(r, t), Offset(r, t + corner), strokeW)
                    drawLine(boxColor, Offset(l, b), Offset(l + corner, b), strokeW)
                    drawLine(boxColor, Offset(l, b), Offset(l, b - corner), strokeW)
                    drawLine(boxColor, Offset(r, b), Offset(r - corner, b), strokeW)
                    drawLine(boxColor, Offset(r, b), Offset(r, b - corner), strokeW)
                }
            }
        }

        // Animated AI laser scan beam when analyzing
        if (isAnalyzing) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val yPos = size.height * scanProgress
                drawRect(
                    brush = Brush.verticalGradient(
                        colors = listOf(
                            Color.Transparent,
                            primaryColor.copy(alpha = 0.25f),
                            primaryColor.copy(alpha = 0.0f)
                        ),
                        startY = (yPos - 120f).coerceAtLeast(0f),
                        endY = (yPos + 120f).coerceAtMost(size.height)
                    )
                )
                drawLine(
                    color = primaryColor,
                    start = Offset(0f, yPos),
                    end = Offset(size.width, yPos),
                    strokeWidth = 5f
                )
            }
        }

        // Interactive Split wipe line and draggable handle
        if (viewportMode == ViewportMode.SPLIT) {
            val lineXPx = boxW * splitFraction
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(boxW) {
                        detectDragGestures { change, _ ->
                            change.consume()
                            val next = (change.position.x / boxW).coerceIn(0.05f, 0.95f)
                            onSplitChange(next)
                        }
                    }
            ) {
                Box(
                    modifier = Modifier
                        .offset { IntOffset((lineXPx - with(density) { 1.dp.toPx() }).roundToInt(), 0) }
                        .width(2.dp)
                        .fillMaxHeight()
                        .background(primaryColor)
                )
                Surface(
                    shape = CircleShape,
                    color = surfaceColor.copy(alpha = 0.92f),
                    shadowElevation = 6.dp,
                    modifier = Modifier
                        .offset {
                            IntOffset(
                                (lineXPx - with(density) { 24.dp.toPx() }).roundToInt(),
                                (boxH / 2f - with(density) { 24.dp.toPx() }).roundToInt()
                            )
                        }
                        .size(48.dp)
                        .border(1.5.dp, primaryColor, CircleShape)
                        .semantics { contentDescription = compareHandleCd }
                        .testTag("split_compare_handle")
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Filled.CompareArrows,
                            contentDescription = null,
                            tint = primaryColor,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                }
            }
        }

        // Corner status badges (BEFORE / AFTER)
        Row(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .padding(10.dp),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            if (viewportMode == ViewportMode.SPLIT || viewportMode == ViewportMode.BEFORE) {
                CanvasBadge(
                    text = stringResource(R.string.compare_label_before),
                    dotColor = amberColor
                )
            } else {
                Box(Modifier.width(1.dp))
            }
            if (viewportMode == ViewportMode.SPLIT || viewportMode == ViewportMode.AFTER || viewportMode == ViewportMode.DETECT) {
                CanvasBadge(
                    text = if (viewportMode == ViewportMode.DETECT) {
                        "${regions.count { it.enabled }} AREA"
                    } else {
                        stringResource(R.string.compare_label_after)
                    },
                    dotColor = if (viewportMode == ViewportMode.DETECT) primaryColor else emeraldColor
                )
            }
        }
    }
}

@Composable
private fun CanvasBadge(text: String, dotColor: Color) {
    Surface(
        shape = RoundedCornerShape(50),
        color = Color.Black.copy(alpha = 0.68f),
        modifier = Modifier.border(0.75.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(50))
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(dotColor)
            )
            Text(
                text = text,
                style = MaterialTheme.typography.labelSmall,
                color = Color.White
            )
        }
    }
}
