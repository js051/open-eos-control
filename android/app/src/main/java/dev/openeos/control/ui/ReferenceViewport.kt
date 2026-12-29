package dev.openeos.control.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.composables.icons.lucide.R as LucideR
import dev.openeos.control.R
import kotlin.math.roundToInt

// Keep the live subtree mounted. Its image, monitor and pointer surface share the same measured slot.
@Composable
internal fun ReferenceViewport(
    modifier: Modifier,
    display: ReferenceDisplay?,
    live: @Composable BoxScope.() -> Unit,
) {
    val comparison = display?.photo?.takeIf { display.visible && display.mode == ReferenceMode.COMPARE }
    BoxWithConstraints(modifier, contentAlignment = Alignment.Center) {
        val horizontal = maxWidth > maxHeight
        val liveSlot = when {
            comparison == null -> Modifier.fillMaxSize()
            horizontal -> Modifier.fillMaxHeight().fillMaxWidth(0.5f).align(Alignment.CenterEnd)
            else -> Modifier.fillMaxWidth().fillMaxHeight(0.5f).align(Alignment.BottomCenter)
        }
        val viewport = if (comparison != null) liveSlot.clipToBounds() else liveSlot
        Box(viewport.testTag("live-view-viewport"), contentAlignment = Alignment.Center, content = live)
        if (comparison != null) {
            val reference = if (horizontal) Modifier.fillMaxHeight().fillMaxWidth(0.5f).align(Alignment.CenterStart)
                else Modifier.fillMaxWidth().fillMaxHeight(0.5f).align(Alignment.TopCenter)
            Box(reference.clipToBounds().testTag("reference-compare")) {
                Image(
                    remember(comparison) { comparison.bitmap.asImageBitmap() }, stringResource(R.string.reference_source),
                    Modifier.fillMaxSize(), contentScale = ContentScale.Fit,
                )
                Text(stringResource(R.string.reference_source), color = Color.White, fontSize = 12.sp,
                    modifier = Modifier.padding(8.dp).background(Color.Black.copy(alpha = 0.7f), RoundedCornerShape(4.dp))
                        .padding(horizontal = 8.dp, vertical = 4.dp))
            }
        }
    }
}

@Composable
internal fun ReferenceLayer(display: ReferenceDisplay?, aspect: Float) {
    val photo = display?.photo ?: return
    if (!display.visible || display.mode != ReferenceMode.OVERLAY) return
    Image(
        remember(photo) { photo.bitmap.asImageBitmap() }, stringResource(R.string.reference_source),
        Modifier.fitLiveViewContent(aspect).clipToBounds().graphicsLayer { alpha = display.opacity }
            .testTag("reference-layer"),
        contentScale = if (display.crop) ContentScale.Crop else ContentScale.Fit,
    )
}

@Composable
internal fun ReferenceShortcuts(
    display: ReferenceDisplay,
    bottom: Dp,
    startInset: Dp,
    endInset: Dp,
    onSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var expanded by remember(display.photo) { mutableStateOf(false) }
    val compactBackground = Color.Black.copy(alpha = 0.78f)
    Column(modifier.fillMaxWidth().padding(bottom = bottom), horizontalAlignment = Alignment.CenterHorizontally) {
        if (expanded && display.visible) {
            Column(Modifier.widthIn(max = 380.dp).padding(horizontal = 12.dp)
                .background(compactBackground, RoundedCornerShape(6.dp)).padding(horizontal = 12.dp)) {
                ReferenceModes(display, onCompare = { expanded = false })
                if (display.mode == ReferenceMode.OVERLAY) ReferenceOpacity(display)
            }
        }
        BoxWithConstraints(Modifier.fillMaxWidth().padding(start = startInset, end = endInset),
            contentAlignment = Alignment.Center) {
            val available = maxWidth
            Row(Modifier.background(compactBackground, RoundedCornerShape(4.dp))) {
                ToolIconButton(
                    if (display.visible) LucideR.drawable.lucide_ic_eye_off else LucideR.drawable.lucide_ic_eye,
                    stringResource(if (display.visible) R.string.reference_hide else R.string.reference_show),
                    { expanded = false; display.visible = !display.visible }, tint = AppAccent, testTag = "reference-toggle",
                )
                if (available >= 96.dp) {
                    ToolIconButton(
                        if (expanded) LucideR.drawable.lucide_ic_x else LucideR.drawable.lucide_ic_layers,
                        stringResource(if (expanded) R.string.dismiss else R.string.reference_quick_adjust),
                        {
                            display.visible = true
                            expanded = !expanded
                        },
                        testTag = "reference-quick",
                    )
                }
                if (available >= 144.dp) {
                    ToolIconButton(LucideR.drawable.lucide_ic_sliders_horizontal, stringResource(R.string.reference_settings),
                        { expanded = false; onSettings() }, testTag = "reference-settings")
                }
            }
        }
    }
}

@Composable
internal fun ReferenceModes(display: ReferenceDisplay, onCompare: () -> Unit = {}) {
    ConnectionChoiceSegment(
        firstLabel = stringResource(R.string.reference_layer),
        secondLabel = stringResource(R.string.reference_compare),
        firstSelected = display.mode == ReferenceMode.OVERLAY,
        onFirst = { display.mode = ReferenceMode.OVERLAY; display.visible = true },
        onSecond = { display.mode = ReferenceMode.COMPARE; display.visible = true; onCompare() },
        tag = "reference-mode",
    )
}

@Composable
internal fun ReferenceOpacity(display: ReferenceDisplay) {
    val description = stringResource(R.string.reference_step)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.reference_opacity, (display.opacity * 100).roundToInt()), color = AppText,
            style = androidx.compose.material3.MaterialTheme.typography.bodySmall, modifier = Modifier.weight(0.44f))
        Slider(display.opacity, { display.opacity = it }, valueRange = 0.05f..0.95f,
            modifier = Modifier.weight(0.56f).heightIn(min = 48.dp).testTag("reference-opacity")
                .semantics { contentDescription = description })
    }
}
