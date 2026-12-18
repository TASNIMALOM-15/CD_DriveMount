/*
 * SmartLiquidTopBlur — the top edge of the screen: content that scrolls up under the status bar
 * is blurred and fades out (progressive blur, iOS 26 style). Samples [LocalAppBackdrop], so it
 * must sit OUTSIDE the layerBackdrop box, above the content. It draws only; touches pass through.
 */
package com.drivemount.app.ui.smartliquid

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.statusBars
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.drivemount.app.ui.glass.backdrop.drawBackdrop
import com.drivemount.app.ui.glass.backdrop.effects.blur
import com.drivemount.app.ui.glass.isGlassSupported

private const val TOP_BLUR_SCALE = 0.5f

@Composable
fun SmartLiquidTopBlur(
    modifier: Modifier = Modifier,
    extra: Dp = 18.dp,
    blurRadius: Dp = 16.dp,
) {
    if (!isGlassSupported()) return
    val backdrop = LocalAppBackdrop.current
    val bg = MaterialTheme.colorScheme.background
    val height = WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + extra
    val blurPx = with(LocalDensity.current) { blurRadius.toPx() } * TOP_BLUR_SCALE
    Box(
        modifier
            .fillMaxWidth()
            .height(height)
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            // Mask: fully visible at the very top, fading to nothing at the bottom edge.
            .drawWithContent {
                drawContent()
                drawRect(
                    brush = Brush.verticalGradient(
                        0f to Color.Black,
                        0.55f to Color.Black.copy(alpha = 0.85f),
                        1f to Color.Transparent,
                    ),
                    blendMode = BlendMode.DstIn,
                )
            }
            .drawBackdrop(
                backdrop = backdrop,
                shape = { RectangleShape },
                effects = { blur(blurPx) },
                highlight = null,
                shadow = null,
                onDrawSurface = { drawRect(color = bg.copy(alpha = 0.30f), size = size) },
                backdropScale = TOP_BLUR_SCALE,
            ),
    )
}
