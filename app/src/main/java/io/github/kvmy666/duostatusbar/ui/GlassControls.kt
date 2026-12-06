/*
 * The slider adapts the track/thumb composition and the damped-drag feel from the Kyant0
 * AndroidLiquidGlass catalog, Apache License 2.0:
 *   https://github.com/Kyant0/AndroidLiquidGlass (kmp branch)
 *   app/src/commonMain/kotlin/com/kyant/backdrop/catalog/components/LiquidSlider.kt
 *   app/src/commonMain/kotlin/com/kyant/backdrop/catalog/utils/DampedDragAnimation.kt
 * Copyright Kyant0
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except
 * in compliance with the License. You may obtain a copy of the License at
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Changes for this app: the Compose Material 3 slider contract (value/range/steps/enabled and
 * progress semantics), Duo design tokens, theme-aware frost, the no-backdrop Material fallback and
 * the no-shader static fallback. The catalog's `didDrag` latch (set once, never reset) is deliberately
 * not copied.
 */
package io.github.kvmy666.duostatusbar.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberCombinedBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.colorControls
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.highlight.Highlight
import com.kyant.backdrop.highlight.HighlightStyle
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * The settings switch, drawn as a small liquid-glass capsule. It uses the same Apple values as the
 * navigation material, at a thinner scale: colour filter -> blur -> lens, with a readable tint.
 *
 * A Material switch remains the fallback when no wallpaper backdrop is available (previews/tests).
 */
@Composable
fun GlassSwitch(
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit
) {
    val backdrop = LocalGlassBackdrop.current
    if (backdrop == null) {
        Switch(checked = checked, enabled = enabled, onCheckedChange = onCheckedChange)
        return
    }
    val progress by animateFloatAsState(
        targetValue = if (checked) 1f else 0f,
        animationSpec = androidx.compose.animation.core.spring(
            dampingRatio = 0.62f,
            stiffness = 420f
        ),
        label = "glass-switch"
    )
    val density = LocalDensity.current
    val trackWidth = 52.dp
    val trackHeight = 32.dp
    val knob = 24.dp
    val inset = 4.dp
    val travel = with(density) { (trackWidth - knob - inset * 2).toPx() }
    Box(
        Modifier
            .size(trackWidth, trackHeight)
            .alpha(if (enabled) 1f else 0.42f)
            .clickable(
                interactionSource = null,
                indication = null,
                enabled = enabled
            ) { onCheckedChange(!checked) }
            .semantics {
                role = Role.Switch
                toggleableState = ToggleableState(checked)
            }
    ) {
        // Track: a glass capsule with the selected state carried by a wine tint, not an opaque fill.
        // On the emulator the live blur is replaced by a static frosted gradient (same palette), so
        // the software GPU does not pay for one backdrop per switch.
        val wine = DuoColors.Wine
        val offTrack = DuoColors.SurfaceRaised
        val track = if (GlassQuality.liveControls) {
            Modifier
                .fillMaxSize()
                .drawBackdrop(
                    backdrop = backdrop,
                    shape = { CircleShape },
                    effects = {
                        colorControls(
                            brightness = if (checked) GlassTokens.BRIGHTNESS else -0.03f,
                            contrast = GlassTokens.CONTRAST,
                            // An off switch must not inherit the wine bloom behind it.
                            saturation = if (checked) GlassTokens.SATURATION else 0f
                        )
                        blur((GlassTokens.ControlBlur * GlassQuality.blurScale).toPx())
                        if (GlassQuality.lensEnabled) lens(
                            refractionHeight = 6.dp.toPx(),
                            refractionAmount = 9.dp.toPx(),
                            depthEffect = true,
                            chromaticAberration = checked
                        )
                    },
                    onDrawSurface = {
                        drawRect(
                            if (checked) {
                                wine.copy(alpha = 0.72f)
                            } else {
                                offTrack.copy(alpha = 0.90f)
                            }
                        )
                    }
                )
        } else {
            Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        listOf(
                            if (checked) wine.copy(alpha = 0.86f) else offTrack,
                            if (checked) DuoColors.WineDeep.copy(alpha = 0.92f) else DuoColors.Background
                        )
                    ),
                    CircleShape
                )
        }
        Box(
            track.border(
                1.dp,
                if (checked) DuoColors.WineMist.copy(alpha = 0.40f) else Color.White.copy(alpha = 0.14f),
                CircleShape
            )
        )
        // Knob: a bright glass bead. It is not drawn from the track backdrop (that would sample the
        // switch's own layer); a high-opacity tint reads the same at this size and avoids recursion.
        Box(
            Modifier
                .offset {
                    IntOffset(
                        with(density) { inset.toPx() }.roundToInt() +
                            (travel * progress).roundToInt(),
                        with(density) { inset.toPx() }.roundToInt()
                    )
                }
                .size(knob)
                .shadow(3.dp, CircleShape, clip = false)
                .background(
                    Brush.verticalGradient(
                        listOf(Color.White.copy(alpha = 0.98f), Color(0xFFDDE7FF))
                    ),
                    CircleShape
                )
                .border(0.5.dp, Color.White.copy(alpha = 0.9f), CircleShape)
        )
    }
}

/** Capsule shared by the track and the thumb. */
private val LiquidSliderCapsule = RoundedCornerShape(percent = 50)

private val LiquidSliderThumbWidth = 40.dp
private val LiquidSliderThumbHeight = 24.dp
private val LiquidSliderTrackHeight = 10.dp

/** Which path the slider takes. Pure so the fallback chain is unit-testable. */
internal enum class LiquidSliderRender { Material, StaticGlass, LiveGlass }

internal fun liquidSliderRender(hasBackdrop: Boolean, liveControls: Boolean): LiquidSliderRender =
    when {
        !hasBackdrop -> LiquidSliderRender.Material
        !liveControls -> LiquidSliderRender.StaticGlass
        else -> LiquidSliderRender.LiveGlass
    }

/**
 * The filled-track colour: one flat burgundy, the exact token of the toggle's checked track.
 *
 * The checked Material3 track is `primary`; the theme sets `primary = DuoColors.Wine`
 * (DuoTheme.kt:16-17) and `DuoColors.Wine = Color(0xFF7B1E3A)` (DuoDesign.kt:23). The glass switch
 * uses the same token, so every slider fill matches it. Solid by design — the previous Wine ->
 * WineBright -> WineMist gradient is gone.
 */
internal val SliderFillColor: Color = DuoColors.Wine

/** The filled-track brush. Solid, so every slider draws the same colour end to end. */
internal fun sliderFillBrush(): Brush = SolidColor(SliderFillColor)

/**
 * The settings slider: a liquid-glass track and a capsule thumb.
 *
 * Adapted from the Kyant0 AndroidLiquidGlass catalog (see the file header). The thumb samples the
 * track recording as well as the wallpaper, so its lens bends the wine fill it slides over. At rest
 * the thumb is static frost + rim + shadow; blur, lens and the directional highlight exist only while
 * pressed or dragged, so an idle settings page pays for no shader pass.
 *
 * Fallbacks are real paths, not dead branches:
 *  - no [LocalGlassBackdrop] -> the Material [Slider] (previews, tests, unusual hosts);
 *  - [GlassQuality.liveControls] false -> the same capsules and colours without a shader.
 *
 * Semantics keep [ProgressBarRangeInfo] and, when enabled, [setProgress]. The Material fallback keeps
 * its own. [contentDescription] is the label supplied by the caller.
 */
@Composable
fun LiquidGlassSlider(
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    steps: Int = 0,
    enabled: Boolean = true,
    contentDescription: String? = null,
    onValueChange: (Float) -> Unit
) {
    val backdrop = LocalGlassBackdrop.current
    val render = liquidSliderRender(backdrop != null, GlassQuality.liveControls)
    when (render) {
        LiquidSliderRender.Material -> {
            val accessibility = if (contentDescription == null) {
                Modifier
            } else {
                Modifier.semantics { this.contentDescription = contentDescription }
            }
            Slider(
                value = value,
                onValueChange = onValueChange,
                valueRange = range,
                steps = steps,
                enabled = enabled,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .then(accessibility)
            )
        }
        LiquidSliderRender.StaticGlass,
        LiquidSliderRender.LiveGlass -> GlassSliderBody(
            backdrop = backdrop!!,
            live = render == LiquidSliderRender.LiveGlass,
            value = value,
            range = range,
            steps = steps,
            enabled = enabled,
            description = contentDescription,
            onValueChange = onValueChange
        )
    }
}

@Composable
private fun GlassSliderBody(
    backdrop: Backdrop,
    live: Boolean,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    steps: Int,
    enabled: Boolean,
    description: String?,
    onValueChange: (Float) -> Unit
) {
    // A pointer gesture keeps the lambda captured when its coroutine started, and the slider is
    // reused by every preview surface with identical keys, so the raw parameter would stay bound to
    // the surface that was selected first. Read the latest callback at gesture time instead.
    val currentOnValueChange by rememberUpdatedState(onValueChange)
    val density = LocalDensity.current
    val thumbPx = with(density) { LiquidSliderThumbWidth.toPx() }
    val span = (range.endInclusive - range.start).takeIf { it > 0f } ?: 1f
    val fraction = ((value - range.start) / span).coerceIn(0f, 1f)
    val trackBackdrop = rememberLayerBackdrop()
    // The thumb samples the finished track, never the layout that contains the thumb.
    val thumbBackdrop = rememberCombinedBackdrop(backdrop, trackBackdrop)
    val scope = rememberCoroutineScope()
    val pressSpec = spring<Float>(dampingRatio = 0.7f, stiffness = 500f)
    val settleSpec = spring<Float>(
        dampingRatio = 1f,
        stiffness = 1000f,
        visibilityThreshold = 0.0005f
    )

    var dragging by remember { mutableStateOf(false) }
    var tapAnimating by remember { mutableStateOf(false) }
    var dragRaw by remember { mutableFloatStateOf(fraction) }
    var displayFraction by remember { mutableFloatStateOf(fraction) }
    val tapFraction = remember { Animatable(fraction) }
    val press = remember { Animatable(0f) }
    var jelly by remember { mutableFloatStateOf(0f) }
    val velocityTracker = remember { VelocityTracker() }
    val tapJob = remember { mutableStateOf<Job?>(null) }

    val dark = glassNavigationDark()
    val trackFrost = if (dark) Color.White.copy(alpha = 0.10f) else Color.Black.copy(alpha = 0.06f)
    val trackRim = if (dark) Color.White.copy(alpha = 0.18f) else Color.Black.copy(alpha = 0.10f)
    val thumbRim = if (dark) Color.White.copy(alpha = 0.60f) else Color.White.copy(alpha = 0.90f)
    val rimAlpha =
        if (dark) GlassTokens.NavigationRimAlphaDark else GlassTokens.NavigationRimAlphaLight
    val accent = sliderFillBrush()

    // Derived so the press spring invalidates the draw lambdas every frame without recomposing the
    // whole slider; only the idle/moving edge recomposes.
    val moving by remember { derivedStateOf { dragging || press.value > 0.01f } }
    val shown = (if (tapAnimating) tapFraction.value else displayFraction).coerceIn(0f, 1f)

    LaunchedEffect(value, dragging, tapAnimating) {
        if (!dragging && !tapAnimating) {
            dragRaw = fraction
            displayFraction = fraction
        }
    }

    fun snapFraction(raw: Float): Float {
        val coerced = raw.coerceIn(0f, 1f)
        return if (steps > 0) {
            val divisions = steps + 1
            (coerced * divisions).roundToInt().toFloat() / divisions
        } else {
            coerced
        }
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp)
            .alpha(if (enabled) 1f else 0.42f)
            .semantics {
                if (description != null) contentDescription = description
                progressBarRangeInfo = ProgressBarRangeInfo(value, range, steps)
                if (enabled) {
                    setProgress { target ->
                        currentOnValueChange(target.coerceIn(range.start, range.endInclusive))
                        true
                    }
                } else {
                    disabled()
                }
            }
    ) {
        val trackWidth = with(density) { maxWidth.toPx() }
        val travel = (trackWidth - thumbPx).coerceAtLeast(1f)
        val filledWidth = travel * shown

        // Two capsules: the frosted inactive track and the wine fill. The recording lets the thumb
        // sample the finished track, so its lens bends both the frost and the fill. Like the catalog,
        // the track is a static tint (no shader); only the thumb ever runs the live effect chain.
        Box(
            Modifier
                .fillMaxWidth()
                .height(LiquidSliderTrackHeight)
                .align(Alignment.CenterStart)
                .layerBackdrop(trackBackdrop)
        ) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            listOf(
                                trackFrost.copy(alpha = (trackFrost.alpha + 0.04f).coerceAtMost(1f)),
                                trackFrost
                            )
                        ),
                        LiquidSliderCapsule
                    )
                    .border(0.75.dp, trackRim, LiquidSliderCapsule)
            )
            if (shown > 0.001f) {
                Box(
                    Modifier
                        .fillMaxHeight()
                        .fillMaxWidth(shown)
                        .clip(LiquidSliderCapsule)
                        .background(accent)
                        .border(0.5.dp, Color.White.copy(alpha = 0.16f), LiquidSliderCapsule)
                )
            }
        }

        val thumb = Modifier
            .offset { IntOffset(filledWidth.roundToInt(), 0) }
            .size(LiquidSliderThumbWidth, LiquidSliderThumbHeight)
            .align(Alignment.CenterStart)
            .shadow(4.dp, LiquidSliderCapsule, clip = false)
            .graphicsLayer {
                val pressScale = 1f + press.value * 0.5f
                val jellyX = ((jelly / 10f) * 0.75f).coerceIn(-0.2f, 0.2f)
                val jellyY = ((jelly / 10f) * 0.25f).coerceIn(-0.2f, 0.2f)
                scaleX = pressScale / (1f - jellyX)
                scaleY = pressScale * (1f - jellyY)
            }
        val thumbSurface = if (live) {
            thumb.drawBackdrop(
                backdrop = thumbBackdrop,
                shape = { LiquidSliderCapsule },
                effects = {
                    if (moving) {
                        colorControls(brightness = 0.08f, contrast = 1.08f, saturation = 1.2f)
                        blur(8.dp.toPx() * (1f - press.value).coerceIn(0f, 1f))
                        if (GlassQuality.lensEnabled) lens(
                            refractionHeight = 10.dp.toPx() * press.value,
                            refractionAmount = 14.dp.toPx() * press.value,
                            depthEffect = true,
                            chromaticAberration = true
                        )
                    }
                },
                highlight = if (moving) {
                    {
                        Highlight(
                            width = 0.75.dp,
                            blurRadius = 0.4.dp,
                            alpha = rimAlpha * press.value,
                            style = HighlightStyle.Default(0.5f, 45f, 1f)
                        )
                    }
                } else {
                    null
                },
                shadow = null,
                onDrawSurface = {
                    drawRect(Color.White.copy(alpha = if (moving) 0.24f else 0.72f))
                }
            ).border(
                0.75.dp,
                thumbRim.copy(alpha = if (moving) 0.24f else 0.60f),
                LiquidSliderCapsule
            )
        } else {
            thumb
                .background(
                    Brush.verticalGradient(
                        listOf(Color.White.copy(alpha = 0.95f), Color.White.copy(alpha = 0.72f))
                    ),
                    LiquidSliderCapsule
                )
                .border(1.dp, Color.White.copy(alpha = 0.90f), LiquidSliderCapsule)
        }
        Box(thumbSurface)

        // Transparent full-size hit target for tap/drag gestures.
        Box(
            Modifier
                .matchParentSize()
                .pointerInput(enabled, range, steps, thumbPx, trackWidth) {
                    if (!enabled) return@pointerInput
                    coroutineScope {
                        launch {
                            detectTapGestures { offset ->
                                val newValue = sliderValueAt(
                                    offset.x,
                                    trackWidth.roundToInt(),
                                    thumbPx,
                                    range.start,
                                    range.endInclusive,
                                    steps
                                )
                                val target =
                                    ((newValue - range.start) / span).coerceIn(0f, 1f)
                                currentOnValueChange(newValue)
                                tapJob.value?.cancel()
                                val from = if (tapAnimating) tapFraction.value else displayFraction
                                tapJob.value = scope.launch {
                                    tapFraction.snapTo(from)
                                    tapAnimating = true
                                    launch { press.animateTo(1f, pressSpec) }
                                    tapFraction.animateTo(target, settleSpec)
                                    press.animateTo(0f, pressSpec)
                                    dragRaw = target
                                    displayFraction = target
                                    tapAnimating = false
                                }
                            }
                        }
                        launch {
                            detectHorizontalDragGestures(
                                onDragStart = { offset ->
                                    tapJob.value?.cancel()
                                    tapJob.value = null
                                    tapAnimating = false
                                    dragging = true
                                    velocityTracker.resetTracking()
                                    dragRaw = (offset.x / travel).coerceIn(0f, 1f)
                                    displayFraction = snapFraction(dragRaw)
                                    currentOnValueChange(range.start + displayFraction * span)
                                    scope.launch { press.animateTo(1f, pressSpec) }
                                },
                                onHorizontalDrag = { change, dragAmount ->
                                    change.consume()
                                    velocityTracker.addPosition(change.uptimeMillis, change.position)
                                    dragRaw = (dragRaw + dragAmount / travel).coerceIn(0f, 1f)
                                    displayFraction = snapFraction(dragRaw)
                                    currentOnValueChange(range.start + displayFraction * span)
                                    jelly = velocityTracker.calculateVelocity().x / travel
                                },
                                onDragEnd = {
                                    dragging = false
                                    jelly = 0f
                                    velocityTracker.resetTracking()
                                    scope.launch { press.animateTo(0f, pressSpec) }
                                },
                                onDragCancel = {
                                    dragging = false
                                    jelly = 0f
                                    velocityTracker.resetTracking()
                                    scope.launch { press.animateTo(0f, pressSpec) }
                                }
                            )
                        }
                    }
                }
        )
    }
}

/** Pure mapping from a pointer x (in the slider's outer box) to a slider value. */
internal fun sliderValueAt(
    xPx: Float,
    widthPx: Int,
    thumbPx: Float,
    rangeStart: Float,
    rangeEnd: Float,
    steps: Int
): Float {
    val span = (rangeEnd - rangeStart).takeIf { it > 0f } ?: 1f
    val travel = (widthPx - thumbPx).coerceAtLeast(1f)
    val raw = (xPx / travel).coerceIn(0f, 1f)
    val snapped = if (steps > 0) {
        val divisions = steps + 1
        (raw * divisions).roundToInt().toFloat() / divisions
    } else {
        raw
    }
    return rangeStart + snapped * span
}
