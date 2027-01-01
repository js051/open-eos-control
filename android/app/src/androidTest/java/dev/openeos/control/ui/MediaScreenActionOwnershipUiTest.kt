package dev.openeos.control.ui

import android.graphics.Bitmap
import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import dev.openeos.control.R
import dev.openeos.control.data.CameraMediaFolder
import dev.openeos.control.data.CameraMediaItem
import dev.openeos.control.data.CameraFeature
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Compose callback ownership only; no physical camera, storage provider or Serein execution. */
class MediaScreenActionOwnershipUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val item = CameraMediaItem("reused-exact-id", "SYNTHETIC.JPG", "image", previewAvailable = true)
    private fun text(id: Int, vararg args: Any) = compose.activity.getString(id, *args)

    @Test fun sameNameReviewKeepsTheFailedCardAndOriginalNumberOnRetry() {
        val profile = requireNotNull(parseImportProfile("formats=jpeg;editable=jpeg;maxItems=2"))
        val originals = (1..2).map { number ->
            ImportPhoto(item.copy(id = "file-$number", storageScope = "ccapi:card$number", sizeBytes = 4L,
                folder = CameraMediaFolder("private-$number", "card$number/DCIM")))
        }
        val plan = planCameraImport(originals, profile, 1L)
        val current = mutableStateOf(plan)
        compose.setContent {
            MaterialTheme {
                CameraImportReviewDialog(current.value, onConfirm = {
                    current.value = requireNotNull(plan.after(CameraImportReceiptSummary(1, 0, 1, 0, setOf(1))))
                }, onDismiss = {})
            }
        }
        val first = text(R.string.serein_review_same_name, 1, item.name, "card1/DCIM")
        val second = text(R.string.serein_review_same_name, 2, item.name, "card2/DCIM")
        compose.onNodeWithText(first).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(second).performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("import-review-confirm").performClick()
        compose.onNodeWithText(first).assertDoesNotExist()
        compose.onNodeWithText(second).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(text(R.string.serein_retry_failed, 1)).assertIsDisplayed()
    }

    @Test fun returningToTheSameCameraKeepsTheSortedGridAndSelection() {
        val fixtures = (60 downTo 1).map { index ->
            item.copy(id = "item-$index", name = "TEST_${index.toString().padStart(3, '0')}.JPG", sizeBytes = 4L)
        }
        val item = fixtures[35]
        val initial = CameraUiState().withOfflinePreview().copy(
            previewMode = false, uiMode = UiMode.MEDIA, mediaItems = fixtures)
        val current = mutableStateOf(initial)
        val ctx = compose.activity
        val viewModel = compose.runOnIdle { ViewModelProvider(ctx)[CameraViewModel::class.java] }
        compose.setContent {
            val state = current.value
            val session = viewModel.mediaBrowseFor(state)
            val grid = key(session) { rememberLazyGridState() }
            if (state.uiMode == UiMode.MEDIA) {
                MaterialTheme { MediaScreen(state, connectionRecoveryTestActions(), session, grid) }
            }
        }
        val grid = compose.onNodeWithTag("media-gallery-grid")
        compose.onNodeWithContentDescription(ctx.getString(R.string.media_sort_current,
            ctx.getString(R.string.media_newest_first))).performClick()
        compose.onNodeWithText(ctx.getString(R.string.media_filename)).performClick()
        grid.performScrollToKey(item.id)
        val tile = compose.onNode(
            hasContentDescription(ctx.getString(R.string.select_media_item, item.name)) or
                hasContentDescription(ctx.getString(R.string.preview_media, item.name)),
        )
        tile.assertIsDisplayed().performSemanticsAction(SemanticsActions.OnLongClick)
        tile.assertIsSelected()
        compose.runOnIdle { current.value = initial.copy(uiMode = UiMode.CONTROL) }
        grid.assertDoesNotExist()
        compose.runOnIdle { current.value = initial }
        tile.assertIsDisplayed().assertIsSelected()
        compose.runOnIdle {
            val browse = viewModel.mediaBrowseFor(initial)
            assertEquals(MediaSort.NAME, browse.sort.value)
            assertEquals(setOf(item.id), browse.selectedIds.value)
            current.value = initial.copy(mediaItems = fixtures.map { if (it.id == item.id) it.copy(sizeBytes = 5L) else it })
        }
        compose.onNodeWithTag("remove-replaced-selection").assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(emptySet<String>(), viewModel.mediaBrowseFor(initial).selectedIds.value)
            current.value = initial.copy(info = requireNotNull(initial.info).copy(),
                mediaSessionGeneration = initial.mediaSessionGeneration + 1)
        }
        compose.onNodeWithContentDescription(text(R.string.media_sort_current,
            text(R.string.media_newest_first))).assertIsDisplayed()
        tile.assertDoesNotExist()
    }

    @Test fun referenceUsesOnlyTheVisiblePreviewAndAnExplicitReplacement() {
        fun photo(color: Int) = ByteArrayOutputStream().also { output ->
            Bitmap.createBitmap(40, 30, Bitmap.Config.ARGB_8888).apply {
                eraseColor(color)
                compress(Bitmap.CompressFormat.PNG, 100, output)
                recycle()
            }
        }.toByteArray()
        val red = photo(Color.RED)
        val blue = photo(Color.BLUE)
        val current = mutableStateOf(CameraUiState().withOfflinePreview().copy(
            previewMode = false, uiMode = UiMode.MEDIA, mediaItems = listOf(item),
            mediaPreviewItem = item, mediaPreviewBytes = red))
        val workflow = PhotographyWorkflow(compose.activity.lifecycleScope).apply {
            enableSerein(false)
            enableGuzzzi(false)
        }
        var returns = 0
        compose.setContent {
            CompositionLocalProvider(LocalPhotography provides workflow) {
                MaterialTheme(colorScheme = OpenEosColorScheme) {
                    MediaScreen(current.value, connectionRecoveryTestActions().copy(
                        setUiMode = { assertEquals(UiMode.CONTROL, it); returns++ },
                        downloadMedia = { error("No original needed") },
                        saveMediaToPhone = { error("No save needed") },
                        openInSerein = { error("No receiver needed") },
                    ))
                }
            }
        }
        fun awaitButton() = compose.waitUntil(8_000) {
            compose.onAllNodesWithTag("preview-reference").fetchSemanticsNodes().size == 1
        }
        val button = compose.onNodeWithTag("preview-reference")
        awaitButton()
        var delayed: (() -> Boolean)? = null
        button.performSemanticsAction(SemanticsActions.OnClick) { delayed = it }
        compose.runOnIdle { current.value = current.value.copy(mediaPreviewBytes = blue) }
        compose.runOnIdle { requireNotNull(delayed).invoke() }
        compose.runOnIdle { assertNull(workflow.reference.photo); assertEquals(0, returns) }
        awaitButton()
        button.performClick()
        compose.waitUntil(8_000) { returns == 1 }
        val first = compose.runOnIdle { requireNotNull(workflow.reference.photo) }
        assertEquals(Color.BLUE, first.bitmap.getPixel(1, 1))
        compose.runOnIdle {
            current.value = current.value.copy(mediaPreviewBytes = red,
                mediaSaveFeedback = mapOf(item.id to MediaSaveFeedback.Saved("Gallery")))
        }
        awaitButton()
        button.performClick()
        compose.onNodeWithText(text(R.string.cancel)).performClick()
        compose.runOnIdle { assertSame(first, workflow.reference.photo); assertEquals(1, returns) }
        button.performClick()
        compose.onNodeWithText(text(R.string.reference_replace)).performClick()
        compose.waitUntil(8_000) { returns == 2 }
        compose.runOnIdle {
            assertEquals(Color.RED, requireNotNull(workflow.reference.photo).bitmap.getPixel(1, 1))
            current.value = current.value.copy(mediaSaveFeedback = mapOf(item.id to MediaSaveFeedback.Queued))
        }
        button.assertDoesNotExist()
        compose.runOnIdle {
            current.value = current.value.copy(mediaSaveFeedback = emptyMap(), mediaPreviewBytes = byteArrayOf(4, 5))
        }
        val unavailable = text(R.string.media_preview_unavailable)
        compose.waitUntil(8_000) { compose.onAllNodesWithText(unavailable).fetchSemanticsNodes().isNotEmpty() }
        button.assertDoesNotExist()
        compose.runOnIdle {
            current.value = current.value.copy(mediaPreviewBytes = blue)
            workflow.enableReference(false)
        }
        button.assertDoesNotExist()
    }

    @Test fun singlePhotoSaveToFolderIsTouchableBeforeMetadataWithoutScrolling() {
        val photo = item.copy(protected = false, archived = false, sizeBytes = 12345L)
        val state = CameraUiState().withOfflinePreview().copy(
            previewMode = false, uiMode = UiMode.MEDIA, mediaItems = listOf(photo))
        val picked = mutableListOf<CameraMediaItem>()
        compose.setContent { MaterialTheme(colorScheme = OpenEosColorScheme) {
            MediaScreen(state, connectionRecoveryTestActions().copy(downloadMedia = { picked += it }))
        } }

        compose.onNodeWithContentDescription(text(R.string.media_actions, photo.name)).performClick()
        val save = compose.onNodeWithText(text(R.string.media_save_to_folder)).assertIsDisplayed()
        val format = compose.onNodeWithText(text(R.string.media_format))
        assertTrue(save.getUnclippedBoundsInRoot().bottom <= format.getUnclippedBoundsInRoot().top)
        save.performTouchInput { click() }
        compose.runOnIdle { assertEquals(listOf(photo), picked) }
    }

    @Test fun retiredSingleDetailCannotSaveLaunchDestinationPickerOrHandoff() {
        val current = mutableStateOf(CameraUiState().withOfflinePreview().copy(
            previewMode = false, uiMode = UiMode.MEDIA, mediaItems = listOf(item)))
        var effects = 0
        compose.setContent { MaterialTheme(colorScheme = OpenEosColorScheme) {
            MediaScreen(current.value, connectionRecoveryTestActions().copy(
                downloadMedia = { effects++ }, saveMediaToPhone = { effects++ }, openInSerein = { effects++ }))
        } }
        compose.onNodeWithContentDescription(text(R.string.media_actions, item.name)).performClick()
        val delayed = mutableListOf<() -> Boolean>()
        compose.onNodeWithContentDescription(text(R.string.download_media, item.name)).assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.OnClick) { delayed += it }
        compose.onNodeWithText(text(R.string.media_save_to_folder)).assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.OnClick) { delayed += it }
        compose.onNodeWithContentDescription(text(R.string.open_media_in_serein, item.name)).performScrollTo()
            .performSemanticsAction(SemanticsActions.OnClick) { delayed += it }
        compose.runOnIdle { current.value = current.value.copy(info = requireNotNull(current.value.info).copy(),
            mediaSessionGeneration = current.value.mediaSessionGeneration + 1) }
        compose.waitForIdle()
        compose.runOnIdle { delayed.forEach { it() }; assertEquals(3, delayed.size); assertEquals(0, effects) }
        // The replacement screen still dispatches its own normal action.
        compose.onNodeWithContentDescription(text(R.string.media_actions, item.name)).performClick()
        compose.onNodeWithContentDescription(text(R.string.download_media, item.name)).performScrollTo().performClick()
        compose.runOnIdle { assertEquals(1, effects) }
    }

    @Test fun retiredGalleryClickCannotOpenAReplacementCamerasReusedItem() {
        val current = mutableStateOf(CameraUiState().withOfflinePreview().copy(
            previewMode = false, uiMode = UiMode.MEDIA, mediaItems = listOf(item)))
        // Offline preview deliberately lacks real camera preview support. This fixture is
        // a connected synthetic camera, so explicitly advertise the capability under test.
        current.value = current.value.copy(capabilities = requireNotNull(current.value.capabilities).let {
            it.copy(matrix = it.matrix.copy(supported = it.matrix.supported + CameraFeature.MEDIA_PREVIEW))
        })
        var previews = 0
        compose.setContent { MaterialTheme(colorScheme = OpenEosColorScheme) {
            MediaScreen(current.value, connectionRecoveryTestActions().copy(openMediaPreview = { previews++ }))
        } }
        var delayed: (() -> Boolean)? = null
        compose.onNodeWithContentDescription(text(R.string.preview_media, item.name))
            .performSemanticsAction(SemanticsActions.OnClick) { delayed = it }
        compose.runOnIdle { current.value = current.value.copy(info = requireNotNull(current.value.info).copy(),
            mediaSessionGeneration = current.value.mediaSessionGeneration + 1) }
        compose.waitForIdle()
        compose.runOnIdle { requireNotNull(delayed).invoke(); assertEquals(0, previews) }
        compose.onNodeWithContentDescription(text(R.string.preview_media, item.name)).performClick()
        compose.runOnIdle { assertEquals(1, previews) }
    }
}
