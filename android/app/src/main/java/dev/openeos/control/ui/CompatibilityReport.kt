package dev.openeos.control.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.composables.icons.lucide.R as LucideR
import dev.openeos.control.R
import dev.openeos.control.data.CameraTransport
import dev.openeos.control.data.ProductPage

internal fun CompatibilityDraft.shareIntent() = Intent(Intent.ACTION_SEND).apply {
    type = "text/plain"
    putExtra(Intent.EXTRA_SUBJECT, title)
    putExtra(Intent.EXTRA_TEXT, body)
}

@Composable
private fun CompatibilityDraft.summaryLabel(): String {
    val route = when (transport) {
        CameraTransport.CCAPI_NETWORK -> stringResource(R.string.ccapi)
        CameraTransport.USB_PTP -> stringResource(R.string.usb_ptp)
        CameraTransport.DESKTOP_BRIDGE -> stringResource(R.string.desktop_bridge)
        null -> null
    }
    return listOfNotNull(model ?: stringResource(session.label), route).joinToString(" · ")
}

@Composable
internal fun CompatibilityReportAction(state: CameraUiState, iconOnly: Boolean = false) {
    var open by remember { mutableStateOf(false) }
    if (iconOnly) {
        ToolIconButton(LucideR.drawable.lucide_ic_circle_question_mark, stringResource(R.string.support_and_privacy),
            { open = true }, testTag = "camera-support")
    } else {
        PhotographyAction(stringResource(R.string.compat_report), LucideR.drawable.lucide_ic_bug) { open = true }
    }
    if (!open) return

    Dialog(onDismissRequest = { open = false }) {
        Surface(color = AppSurface, shape = RoundedCornerShape(8.dp)) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.support_and_privacy), Modifier.weight(1f), color = AppText,
                        style = MaterialTheme.typography.titleMedium)
                    ToolIconButton(LucideR.drawable.lucide_ic_x, stringResource(R.string.cancel), { open = false })
                }
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    CameraSupportContent(state)
                }
            }
        }
    }
}

@Composable
private fun SupportLink(page: ProductPage, label: Int) {
    val context = LocalContext.current
    val url = page.url(chinese = LocalConfiguration.current.locales[0].language == "zh")
    var failed by remember(url) { mutableStateOf(false) }
    PhotographyAction(stringResource(label)) { failed = !context.openWorkshopPage(url) }
    if (failed) {
        Text(stringResource(R.string.support_no_browser), color = AppWarning)
        SelectionContainer { Text(url, color = AppText, style = MaterialTheme.typography.bodySmall) }
    }
}

@Composable
internal fun CameraSupportContent(state: CameraUiState) {
    SupportLink(ProductPage.SUPPORT, R.string.support_private)
    SelectionContainer {
        Text(stringResource(R.string.support_email), color = AppText, modifier = Modifier.padding(bottom = 8.dp))
    }
    SupportLink(ProductPage.FEEDBACK, R.string.workshop_feedback)
    SupportLink(ProductPage.PRIVACY, R.string.support_privacy)
    SupportLink(ProductPage.ACCOUNT_DELETION, R.string.support_account_deletion)
    HorizontalDivider(color = AppBorder)

    // Freeze only the allowlisted values for this visit, not the camera session or preview.
    val context = LocalContext.current
    val drafts = remember { state.compatibilityDrafts(context.diagnosticAppVersion()) }
    var topic by remember { mutableStateOf(state.initialCompatibilityTopic()) }
    var expanded by remember { mutableStateOf(false) }
    var showDetails by remember(topic) { mutableStateOf(false) }
    var shareFailed by remember(topic) { mutableStateOf(false) }
    val draft = drafts.getValue(topic)
    Column(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(draft.summaryLabel(), color = AppText, style = MaterialTheme.typography.titleSmall)
        Text(stringResource(R.string.compat_preview), color = AppSubtleText)
        Box {
            OutlinedButton(
                onClick = { expanded = true },
                shape = RoundedCornerShape(6.dp),
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("report-topic"),
            ) {
                Text(stringResource(topic.label), Modifier.weight(1f), color = AppText)
                Icon(painterResource(LucideR.drawable.lucide_ic_chevron_down), null)
            }
            DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
                CompatibilityTopic.entries.forEach { item ->
                    DropdownMenuItem(text = { Text(stringResource(item.label)) }, onClick = {
                        topic = item
                        expanded = false
                    })
                }
            }
        }
        PhotographyAction(
            stringResource(if (showDetails) R.string.compat_hide_details else R.string.compat_show_details),
            if (showDetails) LucideR.drawable.lucide_ic_chevron_up else LucideR.drawable.lucide_ic_chevron_down,
        ) { showDetails = !showDetails }
        if (showDetails) {
            Text(draft.title, color = AppText, style = MaterialTheme.typography.titleSmall)
            SelectionContainer {
                Text(draft.body, Modifier.fillMaxWidth().background(AppSurfaceHigh, RoundedCornerShape(6.dp))
                    .padding(10.dp).testTag("report-preview"), color = AppText,
                    style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
            }
            if (shareFailed) Text(stringResource(R.string.compat_unavailable), color = AppWarning)
            PhotographyAction(stringResource(R.string.compat_share), LucideR.drawable.lucide_ic_send) {
                shareFailed = try {
                    context.startActivity(Intent.createChooser(draft.shareIntent(), null))
                    false
                } catch (_: ActivityNotFoundException) {
                    true
                } catch (_: SecurityException) {
                    true
                }
            }
        }
    }
}
