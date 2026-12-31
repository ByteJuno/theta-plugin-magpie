package io.github.bytejuno.theta.plugin.magpie.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.FlowRowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.bytejuno.thetacore.sdk.ui.ThetaUi

// Keep a single back handler and scroll owner. An outgoing form must not handle taps.
@Composable
internal fun <T> PluginPage(route: T, content: @Composable (T) -> Unit) {
    val hyper = ThetaUi.tokens.isHyper
    val progress = remember { Animatable(1f) }
    val previous = remember { androidx.compose.runtime.mutableStateOf(route) }
    LaunchedEffect(route) {
        if (previous.value != route) {
            previous.value = route
            progress.snapTo(0f)
            progress.animateTo(1f, tween(if (hyper) 180 else 160))
        }
    }
    key(route) {
        Box(Modifier.graphicsLayer {
            alpha = 0.65f + 0.35f * progress.value
            translationY = 6.dp.toPx() * (1f - progress.value)
        }) {
            content(route)
        }
    }
}

@Composable
internal fun PluginActions(content: @Composable FlowRowScope.() -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            maxItemsInEachRow = if (maxWidth >= 288.dp * LocalDensity.current.fontScale) 2 else 1,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            content = content,
        )
    }
}

internal enum class GatewayIcon(val path: String) {
    MODELS("M2 7 L12 2 L22 7 L12 12 Z M2 12 L12 17 L22 12 M2 17 L12 22 L22 17"),
    WEB("M4 4 H20 Q22 4 22 6 V18 Q22 20 20 20 H4 Q2 20 2 18 V6 Q2 4 4 4 Z M2 9 H22 M6 6.5 H7"),
    LINK("M10 13 Q12 16 16 13 L20 9 Q24 5 19 2 Q16 1 13 5 L12 6 M14 11 Q11 8 8 11 L4 15 Q0 19 5 22 Q8 23 11 19 L12 18"),
    CONFIG("M3 7 H8 M12 7 H21 M3 17 H13 M17 17 H21 M8 4 V10 H12 V4 Z M13 14 V20 H17 V14 Z"),
    LOGS("M5 3 H19 V21 H5 Z M9 8 H15 M9 12 H15 M9 16 H13"),
    REFRESH("M20 6 V11 H15 M20 11 A8 8 0 1 0 19 16"),
    COPY("M9 9 H21 V21 H9 Z M5 15 H3 V3 H15 V5"),
    NEXT("M9 5 L16 12 L9 19"),
}

@Composable
internal fun PluginGlyph(icon: GatewayIcon, tint: Color = ThetaUi.tokens.primary, size: Dp = 22.dp) {
    val path = remember(icon) { PathParser().parsePathString(icon.path).toPath() }
    Canvas(Modifier.size(size)) {
        scale(this.size.width / 24f, pivot = Offset.Zero) {
            drawPath(path, tint, style = Stroke(width = 1.8f, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}
