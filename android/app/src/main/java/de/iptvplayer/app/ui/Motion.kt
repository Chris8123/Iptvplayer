package de.iptvplayer.app.ui

import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideIn
import androidx.compose.animation.slideOut
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterIsInstance

private const val ENTER_MS = 180
private const val EXIT_MS = 110
private const val SLIDE_PARTS = 24

internal fun panelEnter(x: Int = 0, y: Int = 0): EnterTransition =
    fadeIn(tween(ENTER_MS)) + slideIn(tween(ENTER_MS, easing = LinearOutSlowInEasing)) { IntOffset(x * it.width / SLIDE_PARTS, y * it.height / SLIDE_PARTS) }

internal fun panelExit(x: Int = 0, y: Int = 0): ExitTransition =
    fadeOut(tween(EXIT_MS)) + slideOut(tween(EXIT_MS, easing = FastOutLinearInEasing)) { IntOffset(x * it.width / SLIDE_PARTS, y * it.height / SLIDE_PARTS) }

@Composable
internal fun Modifier.pressScale(source: InteractionSource): Modifier {
    val scale = remember(source) { Animatable(1f) }
    LaunchedEffect(source) {
        source.interactions.filterIsInstance<PressInteraction.Press>().collectLatest {
            scale.animateTo(0.96f, tween(70))
            scale.animateTo(1f, tween(130))
        }
    }
    return graphicsLayer { scaleX = scale.value; scaleY = scale.value }
}

@Composable
internal fun Modifier.successPulse(success: Boolean, atStart: Boolean = true): Modifier {
    val glow = remember { Animatable(0f) }
    val armed = remember { mutableStateOf(atStart) }
    val color = AppColors.accent
    LaunchedEffect(success) {
        val run = success && armed.value
        armed.value = true
        if (run) glow.animateTo(1f, tween(120))
        glow.animateTo(0f, tween(420))
    }
    return graphicsLayer { scaleX = 1f + 0.03f * glow.value; scaleY = 1f + 0.03f * glow.value }
        .drawWithContent {
            drawContent()
            if (glow.value > 0f) drawRoundRect(color, cornerRadius = CornerRadius(8.dp.toPx()), alpha = glow.value, style = Stroke(3.dp.toPx()))
        }
}
