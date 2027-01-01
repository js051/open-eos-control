package dev.openeos.control.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.composables.icons.lucide.R as LucideR
import dev.openeos.control.R
import dev.openeos.control.RecipeShareActivity
import dev.openeos.control.WorkshopShareActivity
import dev.openeos.control.setShareTargetVisible
import dev.openeos.control.data.ProductPage
import dev.openeos.control.data.RecipeReference
import dev.openeos.control.data.SelectedRecipe
import dev.openeos.control.data.WorkshopLink
import dev.openeos.control.data.WorkshopPost
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal val LocalPhotography = staticCompositionLocalOf<PhotographyWorkflow?> { null }

internal fun CameraUiState.canPresentPhotographyShare() =
    !busy && !recordingStopAvailable && pendingRecordingCommand == null && !needsShutterDisconnectWarning() && !needsLiveViewStopRecovery &&
        !recordingDisconnectWarning && !connectionTeardownPending && !awaitingPhotoReview &&
        !foregroundImportOwnerActive && mediaPreviewItem == null && activeSettingPicker == null && uiMode != UiMode.MEDIA

@Composable
internal fun RecipeAfterImport(summary: CameraImportReceiptSummary) {
    if (summary.imported + summary.duplicates == 0) return
    val flow = LocalPhotography.current ?: return
    if (!flow.canReviewRecipe) return
    val recipe = flow.recipeFor(summary) ?: return
    var confirm by remember(recipe, summary) { mutableStateOf(false) }
    TextButton(onClick = { confirm = true }, modifier = Modifier.heightIn(min = 48.dp).testTag("try-recipe")) {
        Icon(painterResource(LucideR.drawable.lucide_ic_palette), null, Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text(stringResource(R.string.workshop_try, recipe.version.name), maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
    }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text(stringResource(R.string.workshop_pinned)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    RecipeLabel(recipe.version)
                    flow.importedFilename?.let { filename ->
                        Text(stringResource(R.string.workshop_imported_filename, filename), maxLines = 2,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    }
                    Text(stringResource(R.string.workshop_try_on_photo), color = AppSubtleText)
                }
            },
            confirmButton = { ReviewRecipeAction(flow, recipe) { confirm = false } },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
internal fun PhotographyTools(
    workflow: PhotographyWorkflow,
    state: CameraUiState,
    actions: CameraActions,
    transferring: Boolean,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val chinese = LocalConfiguration.current.locales[0].language == "zh"
    val recipePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) workflow.chooseLocalRecipe(context, uri)
    }
    fun open(destination: String) {
        workflow.error = if (context.openWorkshopPage(destination)) null else R.string.workshop_error_open
    }
    val sharedLink = workflow.showSharedLink && workflow.guzzzi
    var support by rememberSaveable(sharedLink) { mutableStateOf(false) }
    fun close() {
        when {
            sharedLink -> {
                workflow.cancel()
                workflow.showSharedLink = false
            }
            support -> support = false
            else -> {
                workflow.cancel()
                onDismiss()
            }
        }
    }
    Dialog(onDismissRequest = ::close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        CompositionLocalProvider(LocalContext provides context) {
            Box(Modifier.fillMaxSize().background(AppBackground).safeDrawingPadding().imePadding(), contentAlignment = Alignment.TopCenter) {
                Column(Modifier.widthIn(max = 600.dp).fillMaxSize().padding(horizontal = 20.dp).testTag("photography-tools")) {
                    Row(Modifier.fillMaxWidth().heightIn(min = 64.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (support || sharedLink) {
                            ToolIconButton(LucideR.drawable.lucide_ic_arrow_left, stringResource(R.string.back),
                                ::close, testTag = "photography-back")
                        }
                        Text(
                            stringResource(when {
                                sharedLink -> R.string.workshop_shared_link
                                support -> R.string.workshop_services
                                else -> R.string.photography_tools
                            }),
                            style = MaterialTheme.typography.titleLarge, color = AppText, modifier = Modifier.weight(1f),
                        )
                        ToolIconButton(LucideR.drawable.lucide_ic_x, stringResource(R.string.dismiss), {
                            workflow.cancel()
                            workflow.showSharedLink = false
                            onDismiss()
                        }, testTag = "photography-close")
                    }
                    if (workflow.busy) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            LinearProgressIndicator(Modifier.weight(1f), color = AppAccent)
                            TextButton(onClick = workflow::cancel) { Text(stringResource(R.string.cancel)) }
                        }
                    }
                    workflow.error?.let { res ->
                        Text(stringResource(res), color = AppWarning, modifier = Modifier.padding(vertical = 6.dp)
                            .testTag("photography-error"))
                    }
                    if (sharedLink) {
                        Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 20.dp)) {
                            WorkshopSource(workflow, ::open)
                        }
                    } else if (support) {
                        Column(Modifier.verticalScroll(rememberScrollState())) {
                            CameraSupportContent(state)
                            HorizontalDivider(color = AppBorder)
                            for ((page, label) in serviceLabels) {
                                if (!workflow.guzzzi && page in setOf(ProductPage.DISCUSSION, ProductPage.SUBSCRIPTIONS)) continue
                                PhotographyAction(stringResource(label)) { open(page.url(chinese)) }
                            }
                        }
                    } else {
                        Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 20.dp)) {
                            ReferenceSetup(workflow, state, actions, ::close)
                            HorizontalDivider(color = AppBorder)
                            IntegrationSwitch(R.string.integrate_serein, workflow.serein, "serein-switch",
                                enabled = !transferring) { enabled ->
                                workflow.enableSerein(enabled)
                                context.setShareTargetVisible(RecipeShareActivity::class.java, enabled)
                            }
                            if (workflow.serein) {
                                val pinned = workflow.pinned
                                if (!workflow.canImport) Text(stringResource(R.string.serein_not_installed), color = AppSubtleText)
                                if (pinned != null) {
                                    PinnedRecipe(workflow, pinned, ::open)
                                }
                                if (workflow.canReviewRecipe) {
                                    val choose = if (pinned == null) R.string.workshop_choose_local else R.string.workshop_choose_another
                                    PhotographyAction(stringResource(choose), LucideR.drawable.lucide_ic_folder,
                                        enabled = !workflow.busy && !transferring && workflow.shareReview == null) {
                                        try {
                                            recipePicker.launch(arrayOf("application/json"))
                                        } catch (_: android.content.ActivityNotFoundException) {
                                            workflow.error = R.string.workshop_bad_file
                                        }
                                    }
                                } else if (workflow.canImport) {
                                    Text(stringResource(R.string.workshop_receiver), color = AppSubtleText)
                                }
                            }
                            HorizontalDivider(color = AppBorder)
                            IntegrationSwitch(R.string.integrate_guzzzi, workflow.guzzzi, "guzzzi-switch") { enabled ->
                                workflow.enableGuzzzi(enabled)
                                context.setShareTargetVisible(WorkshopShareActivity::class.java, enabled)
                            }
                            if (workflow.guzzzi) {
                                PhotographyAction(stringResource(R.string.workshop_open)) { open(ProductPage.WORKSHOP.url(chinese)) }
                                WorkshopSource(workflow, ::open)
                            }
                            HorizontalDivider(Modifier.padding(top = 12.dp), color = AppBorder)
                            PhotographyAction(stringResource(R.string.workshop_services), LucideR.drawable.lucide_ic_chevron_right) {
                                support = true
                            }
                        }
                    }
                }
            }
        }
    }
}

private val serviceLabels = listOf(
    ProductPage.PRODUCT_HELP to R.string.workshop_help,
    ProductPage.COMPATIBILITY to R.string.workshop_compatibility,
    ProductPage.DISCUSSION to R.string.workshop_discussion,
    ProductPage.ISSUES to R.string.workshop_issues,
    ProductPage.RELEASES to R.string.workshop_releases,
    ProductPage.SUBSCRIPTIONS to R.string.workshop_notify,
)

@Composable
internal fun IntegrationSwitch(label: Int, value: Boolean, tag: String, enabled: Boolean = true, onToggle: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 60.dp).testTag(tag)
            .toggleable(value, enabled = enabled, role = Role.Switch, onValueChange = onToggle),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(stringResource(label), fontWeight = FontWeight.SemiBold, color = AppText,
            modifier = Modifier.weight(1f).padding(end = 12.dp))
        Switch(checked = value, onCheckedChange = null, enabled = enabled)
    }
}

@Composable
internal fun PhotographyAction(label: String, icon: Int = LucideR.drawable.lucide_ic_external_link,
    enabled: Boolean = true, onClick: () -> Unit,
) {
    TextButton(onClick, enabled = enabled, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        contentPadding = PaddingValues(vertical = 8.dp)) {
        Text(label, modifier = Modifier.weight(1f).padding(end = 12.dp))
        Icon(painterResource(icon), contentDescription = null, modifier = Modifier.size(18.dp))
    }
}

@Composable
private fun WorkshopSource(workflow: PhotographyWorkflow, open: (String) -> Unit) {
    val input = workflow.linkDraft
    val link = remember(input) { WorkshopLink.parse(input) }
    val focus = LocalFocusManager.current
    OutlinedTextField(
        value = input,
        onValueChange = {
            workflow.forgetPost()
            workflow.linkDraft = it.take(321)
        },
        label = { Text(stringResource(R.string.workshop_link)) },
        maxLines = 5,
        enabled = !workflow.busy,
        modifier = Modifier.fillMaxWidth().testTag("workshop-link"),
        trailingIcon = if (input.isNotEmpty()) {
            {
                ToolIconButton(LucideR.drawable.lucide_ic_x, stringResource(R.string.workshop_forget), {
                    workflow.forgetPost()
                    workflow.linkDraft = ""
                    workflow.showSharedLink = false
                })
            }
        } else null,
    )
    if (input.isBlank()) return
    if (link == null) {
        Text(stringResource(R.string.workshop_bad_link), color = AppWarning)
        return
    }
    if (link.workshopPost != null) {
        val check = if (link.fromFeed) R.string.workshop_check_feed else R.string.workshop_check
        PhotographyAction(stringResource(check), LucideR.drawable.lucide_ic_search, enabled = !workflow.busy) {
            focus.clearFocus()
            workflow.check(link)
        }
    }
    val post = workflow.post?.takeIf { it.link.discussion == link.discussion }
    if (post != null) {
        if (post.title.isNotEmpty()) Text(post.title, fontWeight = FontWeight.SemiBold, color = AppText)
        val author = post.authorLink
        if (author == null) Text(post.author, color = AppSubtleText)
        else PhotographyAction(stringResource(R.string.workshop_author, post.author)) { open(author.original) }
        AuthorizedReference(workflow, post)
        if (workflow.serein) WorkshopRecipe(workflow, post)
    }
    val label = when {
        link.postId == null -> R.string.workshop_profile
        link.fromFeed && post == null -> R.string.workshop_open_feed
        else -> R.string.workshop_origin
    }
    PhotographyAction(stringResource(label)) { open(post?.workshopUrl ?: link.original) }
    if (link.replyId != null) {
        PhotographyAction(stringResource(R.string.workshop_thread)) { open(link.discussion) }
    } else if (link.fromFeed && post != null) {
        PhotographyAction(stringResource(R.string.workshop_open_feed)) { open(link.original) }
    }
}

@Composable
private fun WorkshopRecipe(flow: PhotographyWorkflow, post: WorkshopPost) {
    val recipe = post.recipe ?: return
    val current = flow.pinned
    val selected = current?.source == post
    if (selected) Text(stringResource(R.string.workshop_pinned), color = AppAccent)
    RecipeLabel(if (selected) requireNotNull(current).version else recipe)
    if (!recipe.supported) {
        Text(stringResource(R.string.workshop_version_unsupported), color = AppSubtleText)
        return
    }
    if (!flow.canReviewRecipe) {
        if (flow.showSharedLink) Text(stringResource(R.string.workshop_receiver), color = AppSubtleText)
        return
    }
    if (selected) {
        if (flow.showSharedLink) ReviewRecipeAction(flow, requireNotNull(current))
        return
    }
    val label = if (current == null) R.string.workshop_pin else R.string.workshop_compare
    PhotographyAction(stringResource(label), LucideR.drawable.lucide_ic_pin, enabled = !flow.busy && flow.shareReview == null) {
        flow.chooseRecipe(post)
    }
}

@Composable
private fun RecipeComparison(current: RecipeReference?, proposed: RecipeReference) {
    if (current != null) {
        Text(stringResource(R.string.workshop_pinned), color = AppSubtleText)
        RecipeLabel(current)
        HorizontalDivider(color = AppBorder)
        Text(stringResource(R.string.workshop_new_recipe), color = AppSubtleText)
    }
    RecipeLabel(proposed)
}

@Composable
internal fun SharedPhotographyReview(flow: PhotographyWorkflow, review: ShareReview, onClose: (useLink: Boolean) -> Unit) {
    val proposed = (review as? ShareReview.Recipe)?.proposed
    val current = flow.pinned
    val same = remember(proposed, current) {
        proposed != null && current != null && current.bytes.contentEquals(proposed.bytes)
    }
    fun close() {
        flow.dismissShare()
        onClose(false)
    }
    AlertDialog(
        modifier = Modifier.testTag("photography-share-review"),
        onDismissRequest = ::close,
        title = {
            Text(stringResource(when {
                review is ShareReview.ReplaceLink -> R.string.workshop_replace_link
                same -> R.string.workshop_recipe_selected
                current != null && proposed != null -> R.string.workshop_replace_recipe
                else -> R.string.workshop_shared_recipe
            }))
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when (review) {
                    ShareReview.Reading -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    ShareReview.Unreadable -> Text(stringResource(R.string.workshop_bad_file))
                    is ShareReview.ReplaceLink -> {
                        Text(stringResource(R.string.workshop_current_link), color = AppSubtleText)
                        Text(flow.linkDraft)
                        HorizontalDivider(color = AppBorder)
                        Text(stringResource(R.string.workshop_shared_link), color = AppSubtleText)
                        Text(review.link.discussion)
                    }
                    is ShareReview.Recipe -> RecipeComparison(current?.version?.takeUnless { same }, review.proposed.version)
                }
            }
        },
        confirmButton = {
            if (same || review == ShareReview.Unreadable) {
                TextButton(onClick = ::close) { Text(stringResource(R.string.done)) }
            } else if (review != ShareReview.Reading) {
                TextButton(enabled = !flow.busy, onClick = {
                    flow.acceptShare(review)
                    onClose(review is ShareReview.ReplaceLink)
                }, modifier = Modifier.testTag("photography-share-confirm")) {
                    Text(stringResource(when {
                        review is ShareReview.ReplaceLink -> R.string.workshop_use_link
                        current != null -> R.string.workshop_use_new_recipe
                        else -> R.string.workshop_keep_recipe
                    }))
                }
            }
        },
        dismissButton = {
            if (!same && review != ShareReview.Unreadable) {
                TextButton(onClick = ::close) { Text(stringResource(R.string.cancel)) }
            }
        },
    )
}

@Composable
private fun RecipeLabel(version: RecipeReference) {
    val short = version.digest.take(12)
    val identity = version.revision?.let { stringResource(R.string.workshop_version, it, short) } ?: short
    Text(version.name, color = AppText, fontWeight = FontWeight.SemiBold)
    val detail = when (version.styleSchema) {
        2 -> stringResource(R.string.workshop_luminance, identity)
        3 -> stringResource(R.string.workshop_point_curves, identity)
        else -> identity
    }
    Text(detail, color = AppSubtleText, style = MaterialTheme.typography.bodySmall)
    if (version.kind == "jpeg-lut") Text(stringResource(R.string.workshop_missing_lut), color = AppWarning)
}

@Composable
private fun PinnedRecipe(flow: PhotographyWorkflow, recipe: SelectedRecipe, open: (String) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.workshop_pinned), color = AppSubtleText, modifier = Modifier.weight(1f))
        ToolIconButton(LucideR.drawable.lucide_ic_x, stringResource(R.string.workshop_forget_recipe), flow::forgetRecipe)
    }
    RecipeLabel(recipe.version)
    if (flow.guzzzi && recipe.source != null) {
        val source = recipe.source
        PhotographyAction(stringResource(R.string.workshop_origin)) { open(source.workshopUrl) }
        if (source.link.replyId != null) {
            PhotographyAction(stringResource(R.string.workshop_thread)) { open(source.link.discussion) }
        } else if (source.link.fromFeed) {
            PhotographyAction(stringResource(R.string.workshop_open_feed)) { open(source.link.original) }
        }
    }
    if (flow.canReviewRecipe) ReviewRecipeAction(flow, recipe)
}

@Composable
internal fun ReviewRecipeAction(flow: PhotographyWorkflow, recipe: SelectedRecipe, onReturn: () -> Unit = {}) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var lease by rememberSaveable { mutableStateOf<String?>(null) }
    val opening = lease != null
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        flow.finishRecipeReview(context, lease)
        lease = null
        onReturn()
    }
    var failed by remember(recipe) { mutableStateOf(false) }
    PhotographyAction(stringResource(if (opening) R.string.workshop_recipe_busy else R.string.workshop_open_recipe),
        LucideR.drawable.lucide_ic_palette, enabled = !opening) {
        if (!flow.serein || flow.pinned !== recipe || lease != null) return@PhotographyAction
        val id = java.util.UUID.randomUUID().toString()
        lease = id
        failed = false
        scope.launch {
            var sent = false
            try {
                val intent = context.prepareRecipeReview(recipe, id)
                if (flow.pinned === recipe && flow.serein) {
                    launcher.launch(intent)
                    sent = true
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failed = true
            } finally {
                if (!sent) {
                    flow.finishRecipeReview(context, id)
                    lease = null
                }
            }
        }
    }
    if (failed) Text(stringResource(R.string.workshop_receiver), color = AppWarning)
}
