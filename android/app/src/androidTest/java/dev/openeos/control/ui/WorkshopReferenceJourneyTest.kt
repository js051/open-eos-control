package dev.openeos.control.ui

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.junit4.createAndroidComposeRule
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

    @Test fun previewRequiresConsentAndVersionChangesCannotRetargetARecipeOrImport() {
        val digest = "a".repeat(64)
        val recipe = """{"format":"serein.private-style-draft","schema_version":1,"name":"Trial","portable_digest":"$digest"}""".toByteArray()
        val image = ByteArrayOutputStream().also { output ->
            Bitmap.createBitmap(40, 30, Bitmap.Config.ARGB_8888).apply {
                compress(Bitmap.CompressFormat.JPEG, 88, output)
                recycle()
            }
        }.toByteArray()
        val paths = CopyOnWriteArrayList<String>()
        val changeDuringTransfer = AtomicBoolean(false)
        val changed = AtomicBoolean(false)
        // Never open a socket, even when the request path is wrong.
        val service = PublicWorkshop {
            OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                check(request.method == "GET" && request.url.host == "guzzzi.com" && request.url.isHttps)
                check(request.url.query == null && request.header("Authorization") == null && request.header("Cookie") == null)
                val path = request.url.encodedPath.removePrefix("/api/workshop/v1/posts/Test_1")
                paths += path
                val payload = when (path) {
                    "" -> """{"post":{"id":"Test_1","status":"approved","contentId":"community:Test_1",
                        "relatedContentId":"software:serein","authorName":"Example","authorProfileId":"m_${"A".repeat(24)}",
                        "title":"Example work","updatedAt":"${if (changed.get()) "new" else "old"}",
                        "workshop":{"preview":{},"recipe":{"kind":"style","name":"Trial","digest":"$digest","bytes":${recipe.size}}}}}"""
                        .toResponseBody("application/json".toMediaType())
                    "/preview/after" -> {
                        if (changeDuringTransfer.get()) changed.set(true)
                        image.toResponseBody("image/jpeg".toMediaType())
                    }
                    "/recipe" -> recipe.toResponseBody("application/json".toMediaType())
                    else -> error("Unexpected workshop request")
                }
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(payload).build()
            }.build()
        }
        val flow = PhotographyWorkflow(compose.activity.lifecycleScope, service)
        flow.linkDraft = "https://guzzzi.com/workshop?post=Test_1&reply=original"
        val ctx = compose.activity
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) {
                PhotographyTools(flow, CameraUiState(), connectionRecoveryTestActions(), false) {}
            }
        }
        fun action(label: Int) = compose.onNodeWithText(ctx.getString(label)).performScrollTo().performClick()
        fun settle() = compose.waitUntil(8_000) { !flow.busy }
        assertTrue(paths.isEmpty())
        action(R.string.workshop_check)
        settle()
        val source = requireNotNull(flow.post)
        assertEquals(flow.linkDraft, source.link.discussion)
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
        compose.runOnIdle { flow.enableGuzzzi(false) }
        assertNull(flow.reference.photo)
        assertNull(flow.pinned)
        assertNull(flow.recipeFor(current))
        assertTrue(flow.referenceEnabled && flow.serein)
    }
}
