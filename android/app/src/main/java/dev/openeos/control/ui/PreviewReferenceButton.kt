package dev.openeos.control.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.R as LucideR
import dev.openeos.control.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Scoped to the current viewer, not the longer-lived camera or workshop transfer. */
@Composable
internal fun PreviewReferenceButton(
    workflow: PhotographyWorkflow,
    preview: ByteArray,
    compact: Boolean,
    onReady: (ReferencePhoto) -> Unit,
) {
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var decoding by remember { mutableStateOf(false) }
    var replace by remember { mutableStateOf<ReferencePhoto?>(null) }
    var failed by remember { mutableStateOf(false) }
    fun load(expected: ReferencePhoto?) {
        if (decoding || workflow.reference.photo !== expected) return
        decoding = true
        scope.launch {
            try {
                val photo = withContext(Dispatchers.Default) { decodeReference(app, preview, null) }
                if (workflow.referenceEnabled && !workflow.busy && workflow.reference.photo === expected) onReady(photo)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failed = true
            } finally {
                decoding = false
            }
        }
    }

    val label = stringResource(R.string.reference_from_preview)
    val icon = LucideR.drawable.lucide_ic_layers
    val choose = {
        val current = workflow.reference.photo
        if (current == null) load(null) else replace = current
    }
    if (decoding) {
        Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = AppAccent)
        }
    } else if (compact) {
        ToolIconButton(icon, label, choose, tint = AppAccent, testTag = "preview-reference")
    } else {
        TextButton(onClick = choose, modifier = Modifier.heightIn(min = 48.dp).testTag("preview-reference")) {
            Icon(painterResource(icon), null, Modifier.size(18.dp))
            Text(label, Modifier.padding(start = 8.dp))
        }
    }
    replace?.let { previous ->
        AlertDialog(
            onDismissRequest = { replace = null },
            text = { Text(stringResource(R.string.reference_confirm_preview)) },
            dismissButton = {
                TextButton(onClick = { replace = null }) { Text(stringResource(R.string.cancel)) }
            },
            confirmButton = {
                TextButton(onClick = { replace = null; load(previous) }) { Text(stringResource(R.string.reference_replace)) }
            },
        )
    }
    if (failed) {
        AlertDialog(
            onDismissRequest = { failed = false },
            text = { Text(stringResource(R.string.reference_preview_failed)) },
            confirmButton = { TextButton(onClick = { failed = false }) { Text(stringResource(R.string.done)) } },
        )
    }
}
