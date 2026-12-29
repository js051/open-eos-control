package dev.openeos.control.ui

import android.content.ActivityNotFoundException
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.R as LucideR
import dev.openeos.control.R
import dev.openeos.control.data.WorkshopPost

@Composable
internal fun ReferenceSetup(
    workflow: PhotographyWorkflow,
    state: CameraUiState,
    actions: CameraActions,
    close: () -> Unit,
) {
    val context = LocalContext.current
    val picker = rememberLauncherForActivityResult(PickVisualMedia()) { uri ->
        if (uri != null) workflow.chooseLocalReference(context, uri)
    }
    IntegrationSwitch(R.string.reference_title, workflow.referenceEnabled, "reference-enabled",
        onToggle = workflow::enableReference)
    if (!workflow.referenceEnabled) return
    val display = workflow.reference
    val photo = display.photo
    if (photo != null) {
        Image(remember(photo) { photo.bitmap.asImageBitmap() }, stringResource(R.string.reference_source),
            Modifier.fillMaxWidth().height(152.dp).background(Color.Black).testTag("reference-photo"),
            contentScale = ContentScale.Fit)
        photo.source?.let { source ->
            Text(stringResource(R.string.reference_credit, source.author), color = AppSubtleText)
        }
        IntegrationSwitch(R.string.reference_show, display.visible, "reference-shown") { display.visible = it }
        ReferenceModes(display)
        if (display.mode == ReferenceMode.OVERLAY) {
            ReferenceOpacity(display)
            IntegrationSwitch(R.string.reference_crop, display.crop, "reference-crop") { display.crop = it }
        }
        if (state.connected && state.uiMode == UiMode.CONTROL) {
            Button(onClick = close, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("reference-return")) {
                Text(stringResource(R.string.reference_return))
            }
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) {
            PhotographyAction(stringResource(if (photo == null) R.string.reference_pick else R.string.reference_replace),
                LucideR.drawable.lucide_ic_image, enabled = !workflow.busy) {
                try {
                    picker.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly))
                } catch (_: ActivityNotFoundException) {
                    workflow.error = R.string.reference_unreadable
                }
            }
        }
        if (photo != null) {
            ToolIconButton(
                LucideR.drawable.lucide_ic_trash_2, stringResource(R.string.reference_clear),
                { workflow.cancel(); display.display(null) }, testTag = "reference-remove",
            )
        }
    }
    if (photo == null) return
    ReferenceSettingsComparison(state, photo.info) { picker ->
        close()
        actions.openPicker(picker)
    }
}

@Composable
internal fun AuthorizedReference(workflow: PhotographyWorkflow, source: WorkshopPost) {
    if (!workflow.referenceEnabled || !source.hasPreview) return
    val context = LocalContext.current
    var permission by remember(source) { mutableStateOf(false) }
    PhotographyAction(stringResource(R.string.reference_authorize), LucideR.drawable.lucide_ic_images,
        enabled = !workflow.busy) { permission = true }
    if (permission) AlertDialog(
        onDismissRequest = { permission = false },
        title = { Text(stringResource(R.string.reference_title)) },
        text = { Text(stringResource(R.string.reference_authorize_info)) },
        dismissButton = { TextButton(onClick = { permission = false }) { Text(stringResource(R.string.cancel)) } },
        confirmButton = {
            Button(onClick = {
                permission = false
                workflow.useAuthorizedPreview(context, source)
            }) { Text(stringResource(R.string.reference_permission)) }
        },
    )
}

@Composable
private fun ReferenceSettingsComparison(
    state: CameraUiState, info: ReferenceInfo, open: (SettingPicker) -> Unit,
) {
    val live = state.connected && !state.previewMode && state.uiMode == UiMode.CONTROL
    val status = state.status.takeIf { live }
    val capabilities = state.capabilities.takeIf { live }
    val advice = remember(info, status?.exposure, status?.lens, status?.mode, capabilities) {
        referenceAdvice(info, status, capabilities)
    }
    Text(stringResource(R.string.reference_settings_title), fontWeight = FontWeight.SemiBold,
        color = AppText, modifier = Modifier.padding(vertical = 12.dp))
    if (advice.isEmpty() && info.lens == null && info.focalLengthMm == null) {
        Text(stringResource(R.string.reference_no_metadata), color = AppSubtleText)
    } else if (!live) {
        Text(stringResource(R.string.reference_preview_only), color = AppSubtleText)
    }
    if (advice.isNotEmpty()) {
        Row(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
            Spacer(Modifier.weight(0.22f))
            Text(stringResource(R.string.reference_source), Modifier.weight(0.39f), color = AppSubtleText)
            Text(stringResource(R.string.reference_current), Modifier.weight(0.39f), color = AppSubtleText)
        }
        for (row in advice) {
            val name = when (row.picker) {
                SettingPicker.ISO -> R.string.iso
                SettingPicker.APERTURE -> R.string.aperture
                SettingPicker.SHUTTER -> R.string.shutter
                else -> R.string.white_balance
            }
            @Composable fun label(value: String?): String = when {
                value == null -> stringResource(R.string.unknown)
                row.picker == SettingPicker.WHITE_BALANCE && value == "manual" -> stringResource(R.string.reference_manual_wb)
                row.picker == SettingPicker.WHITE_BALANCE -> localizedCameraValue("whitebalance", value)
                value.equals("auto", true) -> stringResource(R.string.camera_value_auto)
                else -> value
            }
            HorizontalDivider(color = AppBorder)
            Row(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                Text(stringResource(name), Modifier.weight(0.22f), color = AppSubtleText)
                Text(label(row.target), Modifier.weight(0.39f).padding(end = 8.dp), color = AppText)
                Text(label(row.current), Modifier.weight(0.39f), color = AppText)
            }
            if (row.option != null && live) {
                val message = if (row.match == ReferenceMatch.NEARBY) R.string.reference_nearest else R.string.reference_available
                PhotographyAction(stringResource(message, label(row.option)), LucideR.drawable.lucide_ic_chevron_right,
                    enabled = !state.busy && !state.recordingStopAvailable) { open(row.picker) }
            } else {
                val hint = when (row.match) {
                    ReferenceMatch.SAME -> R.string.reference_same
                    ReferenceMatch.UNAVAILABLE -> R.string.reference_unavailable
                    ReferenceMatch.MANUAL -> R.string.reference_no_wb
                    ReferenceMatch.NO_LENS -> R.string.reference_no_lens
                    ReferenceMatch.DIFFERENT_LENS -> R.string.reference_lens_diff
                    ReferenceMatch.NO_FOCAL -> R.string.reference_no_focal
                    else -> null
                }
                if (hint != null) Text(stringResource(hint), color = AppSubtleText, style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(8.dp))
            }
        }
    }
    info.focalLengthMm?.let { Text(stringResource(R.string.reference_focal, referenceNumber(it)), color = AppSubtleText) }
    info.lens?.let { Text(stringResource(R.string.reference_lens, it), color = AppSubtleText) }
    status?.lens?.takeIf { it.mounted && it.name.isNotBlank() }?.let {
        Text(stringResource(R.string.reference_camera_lens, it.name), color = AppSubtleText)
    }
    if (live) PhotographyAction(stringResource(R.string.reference_monitor), LucideR.drawable.lucide_ic_sliders_horizontal) {
        open(SettingPicker.MONITOR)
    }
}
