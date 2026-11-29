package com.ormo.manager.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.ormo.manager.R
import com.ormo.manager.ui.theme.OrmoColors
import com.ormo.manager.ui.theme.OrmoType
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

private const val SWIPE_SETTLE_MILLIS = 200

/** 폭의 30%를 넘기지 않아도 이보다 빠르게 왼쪽으로 밀면 닫는다. */
private const val FLING_DP_PER_SECOND = 800

private const val MOVE_MILLIS = 250
private const val FADE_OUT_MILLIS = 200

/**
 * 여러 알림이 쌓인 곳의 한 칸. 아래 알림이 사라지면 250ms 동안 내려오고,
 * 시간이 정해진 알림([timeoutMillis])은 그 뒤 200ms 동안 흐려진 다음 [onTimeout]을 부른다.
 */
@Composable
fun SnackSlot(timeoutMillis: Long?, onTimeout: () -> Unit, content: @Composable () -> Unit) {
    val scope = rememberCoroutineScope()
    val shift = remember { Animatable(0f) }
    val lastY = remember { floatArrayOf(Float.NaN) }
    val alpha = remember { Animatable(1f) }
    val currentTimeout by rememberUpdatedState(onTimeout)
    if (timeoutMillis != null) {
        LaunchedEffect(Unit) {
            delay(timeoutMillis)
            alpha.animateTo(0f, tween(FADE_OUT_MILLIS, easing = FastOutLinearInEasing))
            currentTimeout()
        }
    }
    Box(
        Modifier
            .onPlaced {
                val y = it.positionInRoot().y
                val before = lastY[0]
                lastY[0] = y
                if (!before.isNaN() && before != y) {
                    // 옮겨진 만큼 되돌려 놓고 새 자리까지 움직인다.
                    scope.launch(start = CoroutineStart.UNDISPATCHED) {
                        shift.snapTo(shift.value + before - y)
                        shift.animateTo(0f, tween(MOVE_MILLIS, easing = LinearOutSlowInEasing))
                    }
                }
            }
            .offset { IntOffset(0, shift.value.roundToInt()) }
            .graphicsLayer { this.alpha = alpha.value },
    ) {
        content()
    }
}

/** 스낵바 앞 아이콘 */
enum class SnackIcon { POSITIVE, CRITICAL, BELL, NONE }

/**
 * Figma Snackbar: 어두운 알약 모양, 왼쪽 아이콘 + 문구 + (선택) 버튼.
 * 아래 16에서 떠오르며 나타나고, 왼쪽으로 폭의 30% 넘게 또는 빠르게 밀면 닫힌다.
 *
 * @param ringCount [SnackIcon.BELL]일 때, 값이 바뀔 때마다(알림음이 울릴 때마다) 종이 흔들린다.
 */
@Composable
fun OrmoSnackbar(
    message: String,
    icon: SnackIcon,
    onDismiss: () -> Unit,
    actionText: String? = null,
    onAction: () -> Unit = {},
    ringCount: Int = 0,
    /** false면 밀어도 닫히지 않는다. */
    swipeable: Boolean = true,
) {
    val offset = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    val currentDismiss by rememberUpdatedState(onDismiss)
    val appear = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        appear.animateTo(1f, tween(250, delayMillis = 100, easing = LinearOutSlowInEasing))
    }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier
            .offset { IntOffset(offset.value.roundToInt(), 0) }
            .graphicsLayer {
                alpha = appear.value
                translationY = (1f - appear.value) * 16.dp.toPx()
            }
            .pointerInput(swipeable) {
                if (!swipeable) return@pointerInput
                // 알림이 손가락과 함께 움직이므로 속도는 끈 거리를 더해 잰다.
                val velocity = VelocityTracker()
                var dragged = 0f
                fun settle(close: Boolean) {
                    scope.launch {
                        // 닫을 때는 왼쪽 밖(화면 여백 24까지)으로 내보낸 뒤 없앤다.
                        val target = if (close) -(size.width + 24.dp.toPx()) else 0f
                        offset.animateTo(target, tween(SWIPE_SETTLE_MILLIS))
                        if (close) currentDismiss()
                    }
                }
                detectHorizontalDragGestures(
                    onDragStart = {
                        velocity.resetTracking()
                        dragged = 0f
                    },
                    onDragEnd = {
                        val fast = velocity.calculateVelocity().x < -FLING_DP_PER_SECOND.dp.toPx()
                        settle(close = fast || -offset.value > size.width * 0.3f)
                    },
                    onDragCancel = { settle(close = false) },
                ) { change, amount ->
                    dragged += amount
                    velocity.addPosition(change.uptimeMillis, Offset(dragged, 0f))
                    scope.launch { offset.snapTo((offset.value + amount).coerceAtMost(0f)) }
                }
            }
            .height(if (actionText == null) 48.dp else 52.dp)
            .background(OrmoColors.FillNeutral, CircleShape)
            .padding(
                start = if (icon == SnackIcon.NONE) 20.dp else 16.dp,
                end = if (actionText == null) 20.dp else 12.dp,
            ),
    ) {
        if (icon != SnackIcon.NONE) Box(contentAlignment = Alignment.Center, modifier = Modifier.size(24.dp)) {
            if (icon == SnackIcon.BELL) {
                Bell(ringCount)
            } else {
                Box(
                    Modifier
                        .size(14.dp)
                        .background(Color.White, CircleShape),
                )
                Icon(
                    painter = painterResource(
                        if (icon == SnackIcon.CRITICAL) R.drawable.ic_alert else R.drawable.ic_check_circle,
                    ),
                    contentDescription = null,
                    tint = if (icon == SnackIcon.CRITICAL) OrmoColors.TextDanger else Color.Unspecified,
                    modifier = Modifier.size(22.dp),
                )
            }
        }
        Text(message, style = OrmoType.BodyMdSemibold, color = OrmoColors.TextOnFill)
        if (actionText != null) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .clip(CircleShape)
                    .background(OrmoColors.SnackbarAction)
                    .clickable(role = Role.Button, onClick = onAction)
                    .padding(horizontal = 12.dp, vertical = 4.dp),
            ) {
                Text(actionText, style = OrmoType.BodySmSemibold, color = OrmoColors.TextOnFill)
            }
        }
    }
}

/** 종 흔들림: 0 → −14° → 14° → −8° → 0 (80ms씩), 1초 뒤 한 번 더 */
@Composable
private fun Bell(ringCount: Int) {
    val angle = remember { Animatable(0f) }
    LaunchedEffect(ringCount) {
        repeat(2) { round ->
            if (round == 1) delay(1_000L)
            for (target in listOf(-14f, 14f, -8f, 0f)) {
                angle.animateTo(target, tween(80, easing = LinearEasing))
            }
        }
    }
    Image(
        painter = painterResource(R.drawable.ic_bell_ring),
        contentDescription = null,
        modifier = Modifier.graphicsLayer { rotationZ = angle.value },
    )
}
