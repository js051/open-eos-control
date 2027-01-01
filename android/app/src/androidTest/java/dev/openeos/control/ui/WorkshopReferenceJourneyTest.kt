package dev.openeos.control.ui

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.lifecycleScope
import dev.openeos.control.R
import dev.openeos.control.data.PublicWorkshop
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class WorkshopReferenceJourneyTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun supportAndPrivacyDoNotRequireEitherIntegration() {
        val ctx = compose.activity
        val flow = PhotographyWorkflow(ctx.lifecycleScope).apply {
            enableSerein(false)
            enableGuzzzi(false)
        }
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) {
                PhotographyTools(flow, CameraUiState(), connectionRecoveryTestActions(), false) {}
            }
        }
        fun item(label: Int) = compose.onNodeWithText(ctx.getString(label))
        item(R.string.workshop_open).assertDoesNotExist()
        item(R.string.workshop_services).performScrollTo().performClick()
        item(R.string.support_private).performScrollTo().assertIsDisplayed()
        item(R.string.workshop_feedback).performScrollTo().assertIsDisplayed()
        item(R.string.support_privacy).performScrollTo().assertIsDisplayed()
        item(R.string.workshop_discussion).assertDoesNotExist()
        item(R.string.workshop_notify).assertDoesNotExist()
        compose.onNodeWithTag("photography-back").performClick()
        item(R.string.workshop_services).performScrollTo().assertIsDisplayed()
        compose.runOnIdle { assertFalse(flow.serein || flow.guzzzi) }
    }

    @Test fun previewRequiresConsentAndVersionChangesCannotRetargetARecipeOrImport() {
        val digest = "a".repeat(64)
        val recipe = """{"format":"serein.private-style-draft","schema_version":2,"name":"Trial",
            "payload":{"engine_descriptor":"test-jpeg","luminance_curve":[[0,0],[1000,1000]]},"portable_digest":"$digest"}""".toByteArray()
        val nextDigest = "b".repeat(64)
        val nextRecipe = recipe.decodeToString().replace(digest, nextDigest).toByteArray()
        val image = ByteArrayOutputStream().also { output ->
            Bitmap.createBitmap(40, 30, Bitmap.Config.ARGB_8888).apply {
                compress(Bitmap.CompressFormat.JPEG, 88, output)
                recycle()
            }
        }.toByteArray()
        val paths = CopyOnWriteArrayList<String>()
        val changeDuringTransfer = AtomicBoolean(false)
        val changed = AtomicBoolean(false)
        val staleDownload = AtomicBoolean(false)
        // Never open a socket, even when the request path is wrong.
        val service = PublicWorkshop {
            OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                check(request.method == "GET" && request.url.host == "guzzzi.com" && request.url.isHttps)
                check(request.url.query == null && request.header("Authorization") == null && request.header("Cookie") == null)
                val path = request.url.encodedPath.removePrefix("/api/workshop/v1/posts/Test_1")
                paths += path
                val currentDigest = if (changed.get()) nextDigest else digest
                val payload = when (path) {
                    "" -> """{"post":{"id":"Test_1","status":"approved","contentId":"community:Test_1",
                        "relatedContentId":"software:serein","authorName":"Example","authorProfileId":"m_${"A".repeat(24)}",
                        "title":"Example work","updatedAt":"${if (changed.get()) "new" else "old"}",
                        "recipeVersion":{"contentId":"style-$currentDigest","revision":1,"versionId":"$currentDigest","previousVersion":null},
                        "workshop":{"preview":{},"recipe":{"kind":"style","engine":"test-jpeg","name":"Trial",
                        "digest":"$currentDigest","bytes":${recipe.size}}}}}"""
                        .toResponseBody("application/json".toMediaType())
                    "/preview/after" -> {
                        if (changeDuringTransfer.get()) changed.set(true)
                        image.toResponseBody("image/jpeg".toMediaType())
                    }
                    "/recipe" -> (if (changed.get() && !staleDownload.get()) nextRecipe else recipe)
                        .toResponseBody("application/json".toMediaType())
                    else -> error("Unexpected workshop request")
                }
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(payload).build()
            }.build()
        }
        val flow = PhotographyWorkflow(compose.activity.lifecycleScope, service)
        flow.linkDraft = "https://guzzzi.com/feed?post=Test_1&reply=original"
        val ctx = compose.activity
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) {
                PhotographyTools(flow, CameraUiState(), connectionRecoveryTestActions(), false) {}
            }
        }
        fun action(label: Int) = compose.onNodeWithText(ctx.getString(label)).performScrollTo().performClick()
        fun settle() = compose.waitUntil(8_000) { !flow.busy }
        assertTrue(paths.isEmpty())
        action(R.string.workshop_check_feed)
        settle()
        val source = requireNotNull(flow.post)
        assertEquals(flow.linkDraft, source.link.discussion)
        assertEquals("https://guzzzi.com/workshop?post=Test_1", source.workshopUrl)
        action(R.string.reference_authorize)
        compose.onNodeWithText(ctx.getString(R.string.cancel)).performClick()
        compose.waitForIdle()
        assertEquals(listOf(""), paths.toList())
        assertNull(flow.reference.photo)
        action(R.string.reference_authorize)
        compose.onNodeWithText(ctx.getString(R.string.reference_permission)).performClick()
        settle()
        assertEquals(listOf("", "", "/preview/after", ""), paths.toList())
        val first = requireNotNull(flow.reference.photo)
        assertSame(source, first.source)
        val earlier = CameraImportReceiptSummary(1, 0, 0, 0)
        compose.runOnIdle {
            flow.sending(1)
            flow.result(1, earlier, "A.JPG")
            flow.chooseRecipe(source)
        }
        settle()
        val pin = requireNotNull(flow.pinned)
        assertArrayEquals(recipe, pin.bytes)
        assertEquals(2, pin.version.styleSchema)
        assertEquals(1, pin.version.revision)
        assertNull(flow.recipeFor(earlier))
        val current = earlier.copy()
        compose.runOnIdle {
            flow.sending(2)
            flow.result(1, earlier, "A.JPG")
            flow.result(2, current, "B.JPG")
            assertSame(pin, flow.recipeFor(current))
            assertNull(flow.recipeFor(earlier))
            assertEquals("B.JPG", flow.importedFilename)
            changeDuringTransfer.set(true)
            flow.useAuthorizedPreview(ctx, source)
        }
        settle()
        assertEquals(R.string.workshop_changed, flow.error)
        assertSame(first, flow.reference.photo)
        assertSame(pin, flow.recipeFor(current))
        action(R.string.workshop_check_feed)
        settle()
        val next = requireNotNull(flow.post)
        compose.runOnIdle {
            assertEquals(nextDigest, next.recipe?.digest)
            staleDownload.set(true)
            flow.chooseRecipe(next)
        }
        settle()
        assertEquals(R.string.workshop_changed, flow.error)
        assertNull(flow.shareReview)
        assertSame(pin, flow.recipeFor(current))
        compose.runOnIdle {
            staleDownload.set(false)
            flow.chooseRecipe(next)
        }
        settle()
        compose.runOnIdle {
            val comparison = flow.shareReview as ShareReview.Recipe
            assertSame(pin, comparison.replacing)
            assertSame(pin, flow.recipeFor(current))
            assertArrayEquals(nextRecipe, comparison.proposed.bytes)
            flow.acceptShare(comparison)
        }
        assertArrayEquals(nextRecipe, flow.pinned?.bytes)
        assertNull(flow.recipeFor(current))
        assertNull(flow.importedFilename)
        assertSame(first, flow.reference.photo)
        compose.runOnIdle { flow.enableGuzzzi(false) }
        assertNull(flow.reference.photo)
        assertNull(flow.pinned)
        assertNull(flow.recipeFor(current))
        assertTrue(flow.referenceEnabled && flow.serein)
    }
}
