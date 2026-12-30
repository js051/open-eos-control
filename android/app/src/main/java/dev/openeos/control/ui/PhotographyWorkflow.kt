package dev.openeos.control.ui

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import dev.openeos.control.PhotographyShare
import dev.openeos.control.R
import dev.openeos.control.data.PublicWorkshop
import dev.openeos.control.data.RECIPE_MAX_BYTES
import dev.openeos.control.data.SelectedRecipe
import dev.openeos.control.data.WorkshopChanged
import dev.openeos.control.data.WorkshopLink
import dev.openeos.control.data.WorkshopPost
import dev.openeos.control.data.WorkshopUnavailable
import dev.openeos.control.data.WorkshopUnsupportedRecipe
import dev.openeos.control.data.readWorkshopBytes
import dev.openeos.control.data.selectedRecipe
import dev.openeos.control.importing.CameraImportAndroidIntentV1
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal sealed interface ShareReview {
    class ReplaceLink(val link: WorkshopLink) : ShareReview
    class Recipe(val proposed: SelectedRecipe, val replacing: SelectedRecipe? = null) : ShareReview
    data object Reading : ShareReview
    data object Unreadable : ShareReview
}

// Only switches persist. Neither the original URLs nor recipe or camera data become preferences.
internal class PhotographyWorkflow(
    private val scope: CoroutineScope,
    private val workshop: PublicWorkshop = PublicWorkshop(),
) {
    private var prefs: SharedPreferences? = null
    var serein by mutableStateOf(true)
        private set
    var canImport by mutableStateOf(false)
        private set
    var canReviewRecipe by mutableStateOf(false)
        private set
    var guzzzi by mutableStateOf(true)
        private set
    var referenceEnabled by mutableStateOf(true)
        private set
    val reference = ReferenceDisplay()
    var post by mutableStateOf<WorkshopPost?>(null)
        private set
    var linkDraft by mutableStateOf("")
    var showSharedLink by mutableStateOf(false)
    var shareReview by mutableStateOf<ShareReview?>(null)
        private set
    private var readingShare: Job? = null
    var pinned by mutableStateOf<SelectedRecipe?>(null)
        private set
    var error by mutableStateOf<Int?>(null)
    var busy by mutableStateOf(false)
        private set
    private var task: Job? = null
    private var sentToken: Long? = null
    private var sentRecipe: SelectedRecipe? = null
    var importedFilename by mutableStateOf<String?>(null)
        private set
    private var confirmed by mutableStateOf<CameraImportReceiptSummary?>(null, androidx.compose.runtime.referentialEqualityPolicy())

    fun sending(token: Long) {
        sentToken = token
        sentRecipe = pinned
        importedFilename = null
        confirmed = null
    }

    fun result(token: Long, summary: CameraImportReceiptSummary?, singleFilename: String?) {
        if (sentToken != token) return
        sentToken = null
        if (summary != null && summary.completed > 0 && sentRecipe != null && pinned === sentRecipe) {
            confirmed = summary
            // Duplicate originals may already have a different name in the receiving library.
            importedFilename = singleFilename?.takeIf { summary.imported == 1 }
        }
        sentRecipe = null
    }

    fun recipeFor(summary: CameraImportReceiptSummary) = pinned?.takeIf { confirmed === summary && serein }

    fun load(preferences: SharedPreferences) {
        prefs = preferences
        serein = preferences.getBoolean("integration_serein", true)
        guzzzi = preferences.getBoolean("integration_guzzzi", true)
        referenceEnabled = preferences.getBoolean("integration_reference", true)
    }

    suspend fun refreshReceivers(context: Context, importPackage: String) {
        if (!serein) return
        val (imports, recipes) = withContext(Dispatchers.IO) {
            val imports = runCatching { SereinImportIntents.isAvailable(context, importPackage) }.getOrDefault(false)
            val uri = Uri.parse("content://${context.packageName}.camera_import/workshop_recipe/probe.json")
            val recipes = runCatching {
                val target = recipeReviewIntent(uri).resolveActivityInfo(context.packageManager, PackageManager.MATCH_DEFAULT_ONLY)
                target != null && target.exported && target.enabled &&
                    target.packageName == CameraImportAndroidIntentV1.OPEN_NEGATIVE_PACKAGE
            }.getOrDefault(false)
            imports to recipes
        }
        canImport = serein && imports
        canReviewRecipe = serein && recipes
    }

    fun enableSerein(value: Boolean) {
        if (!value) {
            if (shareReview !is ShareReview.ReplaceLink) dismissShare()
            forgetRecipe()
            canImport = false
            canReviewRecipe = false
        }
        serein = value
        prefs?.edit()?.putBoolean("integration_serein", value)?.apply()
    }

    fun enableGuzzzi(value: Boolean) {
        if (!value) {
            if (shareReview is ShareReview.ReplaceLink || (shareReview as? ShareReview.Recipe)?.proposed?.source != null) {
                dismissShare()
            }
            showSharedLink = false
            forgetPost()
            linkDraft = ""
            if (reference.photo?.source != null) reference.display(null)
            if (pinned?.source != null) forgetRecipe()
        }
        guzzzi = value
        prefs?.edit()?.putBoolean("integration_guzzzi", value)?.apply()
    }

    fun enableReference(value: Boolean) {
        if (!value) {
            cancel()
            reference.display(null)
        }
        referenceEnabled = value
        prefs?.edit()?.putBoolean("integration_reference", value)?.apply()
    }

    fun chooseLocalReference(context: Context, uri: Uri) {
        if (!referenceEnabled) return
        val app = context.applicationContext
        read(R.string.reference_unreadable, { readLocalReference(app, uri) }, reference::display)
    }

    fun useAuthorizedPreview(context: Context, source: WorkshopPost) {
        if (!referenceEnabled || !guzzzi || post !== source || !source.hasPreview) return
        val app = context.applicationContext
        read(R.string.workshop_unavailable, {
            decodeReference(app, workshop.authorizedPreview(source), source)
        }, reference::display)
    }

    fun forgetPost() {
        cancel()
        post = null
    }

    fun forgetRecipe() {
        cancel()
        if ((shareReview as? ShareReview.Recipe)?.replacing != null) dismissShare()
        setRecipe(null)
    }

    private fun considerSelection(recipe: SelectedRecipe) {
        val current = pinned
        if (current == null) setRecipe(recipe) else shareReview = ShareReview.Recipe(recipe, replacing = current)
    }

    private fun setRecipe(recipe: SelectedRecipe?) {
        pinned = recipe
        sentToken = null
        sentRecipe = null
        importedFilename = null
        confirmed = null
    }

    fun cancel() {
        task?.cancel()
        busy = false
        error = null
    }

    private fun <T> read(invalid: Int, work: suspend () -> T, apply: (T) -> Unit) {
        cancel()
        busy = true
        task = scope.launch {
            try {
                val result = withContext(Dispatchers.IO) { work() }
                ensureActive()
                apply(result)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                ensureActive()
                error = when (failure) {
                    is WorkshopUnavailable -> R.string.workshop_unavailable
                    is WorkshopChanged -> R.string.workshop_changed
                    is WorkshopUnsupportedRecipe -> R.string.workshop_version_unsupported
                    is IOException -> if (invalid == R.string.workshop_bad_file || invalid == R.string.reference_unreadable)
                        invalid else R.string.workshop_offline
                    else -> invalid
                }
            } finally {
                if (coroutineContext[Job]?.isActive == true) busy = false
            }
        }
    }

    fun finishRecipeReview(context: Context, lease: String?) {
        if (lease == null || runCatching { UUID.fromString(lease).toString() }.getOrNull() != lease) return
        val file = File(context.cacheDir, "workshop-recipe/$lease.json")
        scope.launch(Dispatchers.IO) { file.delete() }
    }

    fun check(link: WorkshopLink) {
        if (!guzzzi || link.workshopPost == null) return
        post = null
        read(R.string.workshop_unavailable, { workshop.post(link) }) { post = it }
    }

    fun chooseRecipe(source: WorkshopPost) {
        if (!serein || !guzzzi || post !== source || source.recipe?.supported != true || busy || shareReview != null) return
        read(R.string.workshop_changed, { workshop.recipe(source) }, ::considerSelection)
    }

    fun chooseLocalRecipe(context: Context, uri: Uri) {
        if (!serein || busy || shareReview != null) return
        val app = context.applicationContext
        val chinese = context.isChinese()
        read(R.string.workshop_bad_file, { app.localRecipe(uri, chinese) }, ::considerSelection)
    }

    // A new share must not cancel a user-initiated read or replace an unanswered proposal.
    fun receiveShare(context: Context, share: PhotographyShare): Boolean {
        if (busy || shareReview != null) return false
        when (share) {
            is PhotographyShare.Link -> {
                if (!guzzzi) return false
                if (linkDraft.isNotBlank() && WorkshopLink.parse(linkDraft) != share.link) {
                    shareReview = ShareReview.ReplaceLink(share.link)
                } else {
                    revealLink(share.link)
                }
            }
            is PhotographyShare.Recipe -> {
                if (!serein) return false
                val app = context.applicationContext
                val chinese = context.isChinese()
                shareReview = ShareReview.Reading
                readingShare = scope.launch {
                    try {
                        val result = withContext(Dispatchers.IO) { app.localRecipe(share.uri, chinese) }
                        ensureActive()
                        shareReview = ShareReview.Recipe(result)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        ensureActive()
                        shareReview = ShareReview.Unreadable
                    }
                }
            }
        }
        return true
    }

    fun dismissShare() {
        readingShare?.cancel()
        readingShare = null
        shareReview = null
    }

    fun acceptShare(review: ShareReview) {
        if (review !== shareReview || busy) return
        when (review) {
            is ShareReview.ReplaceLink -> if (guzzzi) revealLink(review.link)
            is ShareReview.Recipe -> {
                if (!serein || review.replacing != null && pinned !== review.replacing) return
                if (pinned?.bytes?.contentEquals(review.proposed.bytes) != true) setRecipe(review.proposed)
            }
            else -> return
        }
        dismissShare()
    }

    private fun revealLink(link: WorkshopLink) {
        if (post?.link != link) forgetPost()
        linkDraft = link.discussion
        showSharedLink = true
    }
}

private fun Context.isChinese() = resources.configuration.locales[0].language == "zh"

private fun Context.localRecipe(uri: Uri, chinese: Boolean): SelectedRecipe {
    require(uri.scheme == "content")
    val bytes = requireNotNull(contentResolver.openInputStream(uri)).use { it.readWorkshopBytes(RECIPE_MAX_BYTES) }
    return SelectedRecipe(selectedRecipe(bytes, chinese), null, bytes)
}

internal fun Context.openWorkshopPage(destination: String): Boolean {
    val uri = Uri.parse(destination)
    if (uri.scheme != "https" || uri.authority !in setOf("guzzzi.com", "github.com")) return false
    return try {
        startActivity(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE))
        true
    } catch (_: android.content.ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }
}

// Camera Import remains a separate strict intent. Only Serein may review the user-selected JSON.
private fun recipeReviewIntent(uri: Uri) = Intent(Intent.ACTION_VIEW)
    .setPackage(CameraImportAndroidIntentV1.OPEN_NEGATIVE_PACKAGE)
    .setDataAndType(uri, "application/json")
    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)

internal suspend fun Context.prepareRecipeReview(recipe: SelectedRecipe, lease: String): Intent =
    withContext(Dispatchers.IO) {
        require(UUID.fromString(lease).toString() == lease)
        val directory = File(cacheDir, "workshop-recipe")
        check(directory.isDirectory || directory.mkdirs())
        val expiry = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
        directory.listFiles()?.filter { it.isFile && it.lastModified() < expiry }?.forEach { it.delete() }
        val file = File(directory, "$lease.json")
        file.writeBytes(recipe.bytes)
        val uri = FileProvider.getUriForFile(this@prepareRecipeReview, "$packageName.camera_import", file)
        recipeReviewIntent(uri)
    }
