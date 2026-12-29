package dev.openeos.control.ui

import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.openeos.control.R

@Composable
internal fun CameraImportReviewDialog(
    plan: CameraImportPlan,
    onConfirm: (Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val batch = plan.current
    val saved = batch.count { it.local != null }
    val context = LocalContext.current
    fun reviewName(photo: ImportPhoto): String {
        val position = plan.sameNamePositions[photo] ?: return photo.filename
        val folder = photo.item.folder?.label ?: context.getString(R.string.media_folder_unknown)
        val time = mediaCaptureTimeLabel(photo.item.captureTime,
            unknownTimeZoneLabel = context.getString(R.string.media_time_zone_unknown))
        return context.getString(R.string.serein_review_same_name, position, photo.filename,
            listOfNotNull(folder, time).joinToString(" · "))
    }
    var useSaved by remember(plan) { mutableStateOf(plan.useSaved) }
    val sizes = batch.map { if (useSaved || it.savedId != null) it.bytes else it.item.sizeBytes }
    val unknownBytes = sizes.any { it == null }
    val cameraReads = batch.count { it.savedId == null && (!useSaved || it.local == null) }
    val unconfirmed = batch.mapNotNull { it.format }.distinct().filter { it !in plan.receiver.editable }
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("import-review"),
        title = { Text(stringResource(if (batch.isEmpty()) R.string.serein_review_no_items else R.string.serein_review_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                plan.result?.let {
                    Text(stringResource(R.string.serein_review_status, it.imported, it.duplicates, it.failed, it.cancelled))
                }
                if (plan.batches.size > 1) {
                    Text(stringResource(R.string.serein_review_batch, plan.position + 1, plan.batches.size, batch.size))
                }
                if (plan.excluded.isNotEmpty() && plan.result == null) {
                    Text(stringResource(R.string.serein_review_excluded, plan.excluded.size), color = AppWarning)
                    Text(stringResource(R.string.serein_review_omitted,
                        plan.excluded.joinToString(limit = 3, truncated = "…", transform = ::reviewName)))
                }
                if (batch.isNotEmpty()) {
                    if (!plan.receiver.declared) Text(stringResource(R.string.serein_review_unknown))
                    else if (unconfirmed.isNotEmpty()) {
                        Text(stringResource(R.string.serein_review_edit, unconfirmed.joinToString { it.uppercase() }))
                    }
                    if (saved > 0) {
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("import-review-local")
                                .toggleable(useSaved, role = Role.Checkbox, onValueChange = { useSaved = it }),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Checkbox(checked = useSaved, onCheckedChange = null)
                            Text(stringResource(R.string.serein_review_local, saved))
                        }
                    }
                    if (plan.generation != null) Text(stringResource(R.string.serein_review_camera, cameraReads))
                    if (unknownBytes) Text(stringResource(R.string.serein_review_size_unknown))
                    else Text(stringResource(R.string.serein_review_size,
                        Formatter.formatShortFileSize(context, cameraImportBytes(sizes))))
                    batch.forEach { photo ->
                        val name = reviewName(photo)
                        Text(if (useSaved && photo.local != null) stringResource(R.string.serein_review_saved_label, name) else name)
                    }
                }
            }
        },
        confirmButton = {
            if (batch.isNotEmpty()) {
                Button(
                    onClick = { onConfirm(useSaved) },
                    enabled = !unknownBytes || plan.receiver.byteLimit == null,
                    modifier = Modifier.heightIn(min = 48.dp).testTag("import-review-confirm"),
                ) {
                    Text(stringResource(if (plan.isRetry) R.string.serein_retry_failed else R.string.serein_review_confirm, batch.size))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(if (batch.isEmpty()) R.string.done else R.string.cancel))
            }
        },
    )
}
