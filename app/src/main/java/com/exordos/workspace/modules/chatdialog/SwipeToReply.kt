package com.exordos.workspace.modules.chatdialog

import android.widget.TextView
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.exordos.workspace.R
import com.exordos.workspace.ui.theme.LocalWorkspaceColorsPalette
import kotlin.math.abs
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

private val replyThreshold = 50.dp
private val maxReplyDrag = 80.dp

@Composable
internal fun SwipeToReply(
    enabled: Boolean,
    onReply: () -> Unit,
    content: @Composable () -> Unit,
) {
    if (!enabled) {
        content()
        return
    }

    val reply by rememberUpdatedState(onReply)
    val haptics = LocalHapticFeedback.current
    val view = LocalView.current
    val colors = LocalWorkspaceColorsPalette.current
    var distance by remember { mutableFloatStateOf(0f) }
    Box(
        Modifier.fillMaxWidth().clipToBounds().pointerInput(haptics, view) {
            val threshold = replyThreshold.toPx()
            val limit = maxReplyDrag.toPx()
            val slop = viewConfiguration.touchSlop
            coroutineScope {
                var returnAnimation: Job? = null
                awaitEachGesture {
                    // Claim horizontal drags before native Markdown views handle the move.
                    // Leave the down event available for taps and long presses.
                    val pass = PointerEventPass.Initial
                    val down = awaitFirstDown(pass = pass)
                    val focusedText = view.findFocus() as? TextView
                    if (focusedText?.isTextSelectable == true && focusedText.hasSelection()) {
                        return@awaitEachGesture
                    }
                    var drag = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                        var start: PointerInputChange? = null
                        while (true) {
                            val change = awaitPointerEvent(pass).changes.singleOrNull() ?: break
                            if (!change.pressed || change.isConsumed) break
                            val delta = change.position - down.position
                            if (-delta.x > slop && -delta.x > 3 * abs(delta.y)) {
                                start = change
                                break
                            }
                            if (delta.x > slop || abs(delta.y) > slop) break
                        }
                        start
                    } ?: return@awaitEachGesture

                    returnAnimation?.cancel()
                    val initialDistance = distance
                    var armed = false
                    var released = false
                    while (!drag.isConsumed) {
                        val travel = down.position.x - drag.position.x
                        val reachedThreshold = travel >= threshold
                        if (!drag.pressed) {
                            drag.consume()
                            released = reachedThreshold
                            break
                        }
                        if (reachedThreshold && !armed) {
                            haptics.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
                        }
                        armed = reachedThreshold
                        distance = (initialDistance + travel).coerceIn(0f, limit)
                        drag.consume()
                        drag = awaitPointerEvent(pass).changes.singleOrNull() ?: break
                    }
                    val endDistance = distance
                    returnAnimation = launch {
                        animate(endDistance, 0f, animationSpec = tween(180)) { value, _ ->
                            distance = value
                        }
                    }
                    if (released) reply()
                }
            }
        },
    ) {
        Box(
            Modifier.align(AbsoluteAlignment.CenterRight)
                .size(32.dp)
                .graphicsLayer { alpha = (distance / replyThreshold.toPx()).coerceIn(0f, 1f) }
                .background(colors.cardBackgroundBase, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painterResource(R.drawable.ic_quote),
                contentDescription = null,
                tint = colors.textHeaders,
                modifier = Modifier.size(22.dp),
            )
        }
        Box(Modifier.graphicsLayer { translationX = -distance }) { content() }
    }
}
