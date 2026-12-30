package dev.openeos.control.ui

import android.content.ClipData
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.text.SpannableString
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import dev.openeos.control.PhotographyShare
import dev.openeos.control.R
import dev.openeos.control.data.WorkshopLink
import dev.openeos.control.parsePhotographyShare
import dev.openeos.control.readRoutedShare
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class PhotographyShareTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val original = "https://guzzzi.com/workshop?post=First&reply=Thread"

    @Test fun onlyOneExternallyGrantedReadOnlyFileOrUnambiguousTextIsAccepted() {
        val uri = Uri.parse("content://synthetic.recipe.share/recipe.json")
        val ctx = object : ContextWrapper(compose.activity) {
            override fun checkUriPermission(target: Uri, pid: Int, uid: Int, mode: Int): Int =
                if (target == uri && mode == Intent.FLAG_GRANT_READ_URI_PERMISSION) PackageManager.PERMISSION_GRANTED
                else PackageManager.PERMISSION_DENIED
        }
        fun file(target: Uri = uri) = Intent(Intent.ACTION_SEND).apply {
            type = "application/json"
            putExtra(Intent.EXTRA_STREAM, target)
            clipData = ClipData.newRawUri("recipe", target)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        assertEquals(uri, (ctx.parsePhotographyShare(file(), true) as PhotographyShare.Recipe).uri)
        val other = Uri.parse("content://synthetic.recipe.share/other")
        listOf(
            file(other), file(Uri.parse("file:///recipe.json")), file().setFlags(0),
            file().addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION),
            file().addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION),
            file().addFlags(Intent.FLAG_GRANT_PREFIX_URI_PERMISSION),
            file().setAction(Intent.ACTION_SEND_MULTIPLE), file().setType("image/jpeg"),
            file().putExtra(Intent.EXTRA_TEXT, original),
            file().apply { clipData = ClipData.newRawUri("other", other) },
            file().apply { clipData!!.addItem(ClipData.Item(other)) },
            file().apply { clipData = ClipData.newIntent("nested", Intent(Intent.ACTION_VIEW)) },
        ).forEach { assertNull(ctx.parsePhotographyShare(it, true)) }
        val routed = Intent("dev.openeos.control.REVIEW_RECIPE").setDataAndType(other, "application/json")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        assertNull(ctx.readRoutedShare(routed))
        val text = Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, SpannableString(original))
        assertEquals(original, (ctx.parsePhotographyShare(text, false) as PhotographyShare.Link).link.discussion)
        text.clipData = ClipData.newPlainText("link", original.replace("First", "Second"))
        assertNull(ctx.parsePhotographyShare(text, false))
        text.clipData = ClipData.newRawUri("file", uri)
        assertNull(ctx.parsePhotographyShare(text, false))
    }

    @Test fun cancellingAnotherShareKeepsTheSameDiscussionOnScreen() {
        val ctx = compose.activity
        val model = compose.runOnIdle { ViewModelProvider(ctx)[CameraViewModel::class.java] }
        val incoming = mutableStateOf<PhotographyShare?>(null)
        compose.setContent {
            OpenEosControlApp(model, incomingShare = incoming.value, onShareHandled = { incoming.value = null })
        }
        compose.runOnIdle {
            model.photography.load(ctx.getSharedPreferences("synthetic-photography-share", Context.MODE_PRIVATE))
        }
        fun offer(url: String) {
            compose.runOnIdle { incoming.value = PhotographyShare.Link(requireNotNull(WorkshopLink.parse(url))) }
            compose.waitForIdle()
        }
        val second = original.replace("First", "Second")
        offer(original)
        compose.onNodeWithTag("workshop-link").assertIsDisplayed().assertTextContains(original)
        offer(second)
        compose.onNodeWithTag("photography-share-review").assertIsDisplayed()
        compose.onNodeWithText(ctx.getString(R.string.cancel)).performClick()
        compose.onNodeWithTag("workshop-link").assertIsDisplayed().assertTextContains(original)
        offer(second)
        compose.onNodeWithTag("photography-share-confirm").performClick()
        compose.onNodeWithTag("workshop-link").assertIsDisplayed().assertTextContains(second)
        assertNull(model.photography.post)
        assertNull(model.photography.reference.photo)
    }

    @Test fun changingRecipeNeedsConfirmationAndCannotRetargetAnEarlierReceipt() {
        val ctx = compose.activity
        val flow = PhotographyWorkflow(ctx.lifecycleScope)
        flow.enableGuzzzi(false)
        val dir = File(ctx.cacheDir, "workshop-recipe").apply { mkdirs() }
        val file = File.createTempFile("synthetic-", ".json", dir)
        // Only the in-process proposal uses our private fixture. The exported gateway must refuse it.
        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".camera_import", file)
        val self = Intent(Intent.ACTION_SEND).setType("application/json").putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        assertNull(ctx.parsePhotographyShare(self, true))
        fun offer(body: String): ShareReview {
            file.writeText(body)
            compose.runOnIdle {
                assertTrue(flow.receiveShare(ctx, PhotographyShare.Recipe(uri)))
                assertFalse(flow.receiveShare(ctx, PhotographyShare.Recipe(uri)))
            }
            compose.waitUntil(5_000) { flow.shareReview != ShareReview.Reading }
            return requireNotNull(flow.shareReview)
        }
        val first = """{"format":"serein.private-style-draft","schema_version":1,
            "name":"Study","portable_digest":"${"a".repeat(64)}"}"""
        val next = first.replace("a".repeat(64), "b".repeat(64))
        val receipt = CameraImportReceiptSummary(1, 0, 0, 0)
        try {
            val originalShare = offer(first)
            compose.runOnIdle {
                assertNull(flow.pinned)
                flow.acceptShare(originalShare)
                flow.sending(1)
                flow.result(1, receipt, "Synthetic.JPG")
            }
            val pinned = requireNotNull(flow.recipeFor(receipt))
            val duplicate = offer(first)
            compose.runOnIdle { flow.acceptShare(duplicate) }
            assertSame(pinned, flow.recipeFor(receipt))
            assertSame(ShareReview.Unreadable, offer("{}"))
            compose.runOnIdle { flow.dismissShare() }
            file.writeText(next)
            compose.runOnIdle { flow.chooseLocalRecipe(ctx, uri) }
            compose.waitUntil(5_000) { !flow.busy }
            compose.runOnIdle {
                val local = flow.shareReview as ShareReview.Recipe
                assertSame(pinned, local.replacing)
                assertArrayEquals(next.toByteArray(), local.proposed.bytes)
                flow.dismissShare()
                assertSame(pinned, flow.recipeFor(receipt))
            }
            val cancelled = offer(next)
            compose.runOnIdle { flow.dismissShare() }
            val replacement = offer(next)
            compose.runOnIdle {
                flow.acceptShare(cancelled)
                assertSame(pinned, flow.recipeFor(receipt))
                assertSame(replacement, flow.shareReview)
                flow.acceptShare(replacement)
                assertNull(flow.recipeFor(receipt))
                assertNull(flow.importedFilename)
                assertArrayEquals(next.toByteArray(), flow.pinned?.bytes)
                flow.enableSerein(false)
                assertFalse(flow.receiveShare(ctx, PhotographyShare.Recipe(uri)))
                assertNull(flow.pinned)
            }
        } finally {
            file.delete()
        }
    }
}
