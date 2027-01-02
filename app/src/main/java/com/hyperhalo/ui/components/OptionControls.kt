package com.hyperhalo.ui.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.hyperhalo.ui.theme.AppIcons
import com.hyperhalo.ui.theme.LocalReducedMotion
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

private val SegmentTrackShape = RoundedCornerShape(14.dp)
private val SegmentPillShape = RoundedCornerShape(10.dp)
private val SelectablePillShape = RoundedCornerShape(12.dp)
private val StatusBadgeShape = RoundedCornerShape(999.dp)

/**
 * Tactile Apple-style press compression spring observed on [PointerEventPass.Main] without
 * consuming touch events, so it composes cleanly alongside `.clickable` / `.selectable`
 * and cancels cleanly when a scrollable parent takes over.
 */
fun Modifier.applePressScale(
    pressedScale: Float = 0.97f,
    enabled: Boolean = true
): Modifier = composed {
    val reducedMotion = LocalReducedMotion.current
    var pressed by remember { mutableStateOf(false) }
    val activePressed = pressed && enabled && !reducedMotion
    val scaleState = animateFloatAsState(
        targetValue = if (activePressed) pressedScale else 1f,
        animationSpec = when {
            reducedMotion -> snap()
            activePressed -> tween(durationMillis = 65)
            else -> spring(dampingRatio = 0.86f, stiffness = Spring.StiffnessMedium)
        },
        label = "apple_press_scale"
    )
    this
        .graphicsLayer {
            val s = scaleState.value
            scaleX = s
            scaleY = s
        }
        .pointerInput(pressedScale, enabled, reducedMotion) {
            if (!enabled || reducedMotion) {
                pressed = false
                return@pointerInput
            }
            awaitPointerEventScope {
                while (true) {
                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Main)
                    pressed = true
                    try {
                        waitForUpOrCancellation(pass = PointerEventPass.Main)
                    } finally {
                        pressed = false
                    }
                }
            }
        }
}

@Composable
fun <T> SegmentedOptionRow(
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier
) {
    if (options.isEmpty()) return
    val haptic = LocalHapticFeedback.current
    val reducedMotion = LocalReducedMotion.current
    val layoutDirection = LocalLayoutDirection.current
    val selectedIndex = options.indexOfFirst { it.first == selected }.coerceAtLeast(0)
    val trackShape = SegmentTrackShape
    val pillShape = SegmentPillShape

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .height(40.dp)
            .clip(trackShape)
            .background(MiuixTheme.colorScheme.secondaryContainer)
            .padding(4.dp)
    ) {
        val density = LocalDensity.current
        val slotWidth = maxWidth / options.size
        val slotWidthPx = with(density) { slotWidth.toPx() }
        val targetOffsetPx = slotWidthPx * selectedIndex
        val indicatorOffsetPxState = animateFloatAsState(
            targetValue = targetOffsetPx,
            animationSpec = if (reducedMotion) {
                snap()
            } else {
                spring(
                    dampingRatio = 0.86f,
                    stiffness = 750f
                )
            },
            label = "segment_indicator_x"
        )

        // Sliding active pill indicator (draw-phase offset avoids BoxWithConstraints recomposition)
        Box(
            modifier = Modifier
                .graphicsLayer {
                    val x = indicatorOffsetPxState.value
                    translationX = if (layoutDirection == LayoutDirection.Rtl) -x else x
                }
                .width(slotWidth)
                .fillMaxHeight()
                .clip(pillShape)
                .background(MiuixTheme.colorScheme.primary)
        )

        Row(modifier = Modifier.fillMaxWidth().fillMaxHeight()) {
            options.forEach { (value, label) ->
                val isSelected = value == selected
                val textColor by animateColorAsState(
                    targetValue = if (isSelected) {
                        MiuixTheme.colorScheme.onPrimary
                    } else {
                        MiuixTheme.colorScheme.onSecondaryContainer
                    },
                    animationSpec = if (reducedMotion) snap() else tween(durationMillis = 160),
                    label = "segment_text"
                )
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .applePressScale(pressedScale = 0.97f, enabled = !isSelected)
                        .clip(pillShape)
                        .selectable(
                            selected = isSelected,
                            role = Role.Tab,
                            onClick = {
                                if (!isSelected) {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    onSelect(value)
                                }
                            }
                        )
                        .padding(horizontal = 6.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = label,
                        style = MiuixTheme.textStyles.body2,
                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                        color = textColor,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

@Composable
fun SelectablePillChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val haptic = LocalHapticFeedback.current
    val reducedMotion = LocalReducedMotion.current
    val colorSpec = if (reducedMotion) snap() else tween<androidx.compose.ui.graphics.Color>(durationMillis = 160)
    val bgColorState = animateColorAsState(
        targetValue = if (selected) {
            MiuixTheme.colorScheme.primary
        } else {
            MiuixTheme.colorScheme.secondaryContainer
        },
        animationSpec = colorSpec,
        label = "pill_bg"
    )
    val textColor by animateColorAsState(
        targetValue = if (selected) {
            MiuixTheme.colorScheme.onPrimary
        } else {
            MiuixTheme.colorScheme.onSecondaryContainer
        },
        animationSpec = colorSpec,
        label = "pill_text"
    )
    Box(
        modifier = modifier
            .height(38.dp)
            .applePressScale(0.97f)
            .clip(SelectablePillShape)
            .drawBehind { drawRect(bgColorState.value) }
            .selectable(
                selected = selected,
                role = Role.Checkbox,
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onClick()
                }
            )
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            style = MiuixTheme.textStyles.body2,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            color = textColor,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
fun StatusBadgeChip(
    label: String,
    isPositive: Boolean?,
    modifier: Modifier = Modifier
) {
    val reducedMotion = LocalReducedMotion.current
    val colorSpec = if (reducedMotion) snap() else tween<androidx.compose.ui.graphics.Color>(durationMillis = 180)
    val targetBg = when (isPositive) {
        true -> MiuixTheme.colorScheme.primaryContainer
        false -> MiuixTheme.colorScheme.errorContainer
        null -> MiuixTheme.colorScheme.secondaryContainer
    }
    val targetText = when (isPositive) {
        true -> MiuixTheme.colorScheme.onPrimaryContainer
        false -> MiuixTheme.colorScheme.onErrorContainer
        null -> MiuixTheme.colorScheme.onSecondaryContainer
    }
    val bgColorState = animateColorAsState(
        targetValue = targetBg,
        animationSpec = colorSpec,
        label = "status_badge_bg"
    )
    val textColor by animateColorAsState(
        targetValue = targetText,
        animationSpec = colorSpec,
        label = "status_badge_text"
    )
    Box(
        modifier = modifier
            .clip(StatusBadgeShape)
            .drawBehind { drawRect(bgColorState.value) }
            .padding(horizontal = 10.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center
    ) {
        AnimatedContent(
            targetState = label,
            transitionSpec = {
                if (reducedMotion) {
                    (fadeIn(snap()) togetherWith fadeOut(snap()))
                        .using(SizeTransform(clip = false) { _, _ -> snap() })
                } else {
                    (fadeIn(tween(150)) togetherWith fadeOut(tween(110)))
                        .using(SizeTransform(clip = false) { _, _ ->
                            spring(dampingRatio = 0.88f, stiffness = 700f)
                        })
                }
            },
            label = "status_badge_label"
        ) { currentLabel ->
            Text(
                text = currentLabel,
                style = MiuixTheme.textStyles.footnote1,
                fontWeight = FontWeight.Medium,
                color = textColor,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
fun SearchLeadingIcon(modifier: Modifier = Modifier) {
    Image(
        imageVector = AppIcons.Search,
        contentDescription = null,
        colorFilter = ColorFilter.tint(MiuixTheme.colorScheme.onSurfaceVariantSummary),
        modifier = modifier
            .padding(start = 12.dp)
            .size(18.dp)
    )
}

@Composable
fun SearchClearButton(
    visible: Boolean,
    onClear: () -> Unit,
    modifier: Modifier = Modifier
) {
    val haptic = LocalHapticFeedback.current
    val reducedMotion = LocalReducedMotion.current
    AnimatedVisibility(
        visible = visible,
        enter = if (reducedMotion) fadeIn(snap()) else fadeIn(tween(120)) + scaleIn(tween(140), initialScale = 0.8f),
        exit = if (reducedMotion) fadeOut(snap()) else fadeOut(tween(100)) + scaleOut(tween(110), targetScale = 0.8f),
        modifier = modifier.padding(end = 10.dp)
    ) {
        Box(
            modifier = Modifier
                .size(24.dp)
                .applePressScale(0.92f)
                .clip(CircleShape)
                .background(MiuixTheme.colorScheme.secondaryContainer)
                .clickable(
                    role = Role.Button,
                    onClickLabel = "清空搜索",
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onClear()
                    }
                ),
            contentAlignment = Alignment.Center
        ) {
            Image(
                imageVector = AppIcons.Clear,
                contentDescription = "清空搜索",
                colorFilter = ColorFilter.tint(MiuixTheme.colorScheme.onSecondaryContainer),
                modifier = Modifier.size(14.dp)
            )
        }
    }
}
