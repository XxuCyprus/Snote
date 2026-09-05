package com.snote.app.ui.anim

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.IntOffset
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 全局统一动画规范 — 所有页面转场、弹窗、按压反馈共用同一套弹簧参数，
 * 保证"从哪来到哪去"的动效在手感上完全一致（非线性、连贯、自然）。
 *
 * 约定：
 *  - 由 FAB 触发的内容弹窗      → Overlay 弹簧，从 FAB 位置放大进入
 *  - 居中的编辑/确认/删除弹窗    → Center 弹簧，0.85 → 1.0 中央缩放
 *  - 页面前进/后退               → Nav 弹簧，右侧进出 + 视差
 *  - 一切可点击卡片/图标         → pressScale 按压缩放
 */

/** FAB-origin 弹窗进入（快速弹出，轻微回弹） */
val OverlayEnterSpec = spring<Float>(dampingRatio = 0.6f, stiffness = 450f)

/** FAB-origin 弹窗退出（干净利落地收回） */
val OverlayExitSpec = spring<Float>(dampingRatio = 0.8f, stiffness = 420f)

/** 居中弹窗进入（中央弹性放大） */
val CenterEnterSpec = spring<Float>(dampingRatio = 0.5f, stiffness = 380f)

/** 居中弹窗退出（更快收敛，不拖泥带水） */
val CenterExitSpec = spring<Float>(dampingRatio = 0.8f, stiffness = 450f)

/** 页面转场滑动（接近临界阻尼：快而不过冲，落地即稳） */
val NavSlideSpec = spring<IntOffset>(dampingRatio = 0.95f, stiffness = 380f)

/** 页面转场淡入淡出 */
val NavFadeSpec = spring<Float>(dampingRatio = 1f, stiffness = 380f)

/** 按压缩放（按下即缩、松手即弹回） */
val PressSpec = spring<Float>(dampingRatio = 0.55f, stiffness = 800f)

/** 抽屉侧滑 */
val DrawerSpec = spring<Float>(dampingRatio = 0.6f, stiffness = 300f)

/** 列表卡片入场（逐个错开的弹性浮现） */
val CardEnterSpec = spring<Float>(dampingRatio = 0.75f, stiffness = 350f)

/**
 * 按压缩放修饰符 — 配合 clickable 的 interactionSource 使用。
 * 按下缩小到 [pressedScale]，松手以弹簧曲线弹回，替代旧的 delay 复位方案。
 */
fun Modifier.pressScale(
    interactionSource: MutableInteractionSource,
    pressedScale: Float = 0.94f
): Modifier = composed {
    val pressed = interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed.value) pressedScale else 1f,
        animationSpec = PressSpec,
        label = "pressScale"
    )
    graphicsLayer {
        scaleX = scale
        scaleY = scale
    }
}

/** 逐个错开启动一组入场动画（并行播放，用于卡片 stagger） */
suspend fun staggerIn(
    animatables: List<Animatable<Float, *>>,
    staggerMillis: Long = 70L
) {
    coroutineScope {
        animatables.forEachIndexed { index, animatable ->
            launch {
                delay(index * staggerMillis)
                animatable.animateTo(1f, CardEnterSpec)
            }
        }
    }
}
