package dev.openeos.control.data

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class WorkshopLinksTest {
    private val thread = "https://guzzzi.com/workshop?post=Test_1"
    private val link = requireNotNull(WorkshopLink.parse("$thread#reply-A_1"))
    private val digest = "a".repeat(64)
    private val contentId = "00000000-0000-0000-0000-000000000001"
    private fun response() = JSONObject("""{"post":{
        "id":"Test_1","contentId":"community:Test_1","status":"approved",
        "relatedContentId":"software:serein","title":"","updatedAt":"test-time",
        "authorName":"Example","authorProfileId":"m_${"A".repeat(24)}",
        "workshop":{"recipe":{"kind":"envelope","name":"Trial","digest":"$digest","bytes":123}},
        "recipeVersion":{"contentId":"$contentId","revision":2,"versionId":"$digest"}
    }}""")

    @Test fun canonicalRoutesPreserveTheThreadAndNeverForwardUnrelatedArguments() {
        assertEquals(thread, link.original)
        assertEquals("$thread&reply=A_1", link.discussion)
        assertEquals("https://guzzzi.com/workshop?member=m_${"A".repeat(24)}",
            parseWorkshopPost(link, response()).authorLink?.original)
        assertNull(WorkshopLink.parse("$thread&reply=B&reply=C"))
        assertNull(WorkshopLink.parse("$thread&post=Other"))
        assertNull(WorkshopLink.parse("$thread/../Other"))
        assertNull(WorkshopLink.parse("$thread?next=elsewhere"))
        assertNull(WorkshopLink.parse(thread.replace("guzzzi.com", "guzzzi.com.example.org")))
        assertNull(WorkshopLink.parse(thread.replace("https:", "http:")))
        assertNull(WorkshopLink.parse(thread.replace("workshop", "community"))?.workshopPost)
        assertTrue(ProductPage.SUBSCRIPTIONS.url(true).contains("locale=zh-Hant"))
        assertTrue(ProductPage.COMPATIBILITY.url(false).endsWith("/en/software/open-eos-control#bp-validation"))
    }

    @Test fun changedOrWithdrawnPostsCannotBeUsedAsTheOriginal() {
        listOf("status" to "withdrawn", "id" to "Other", "relatedContentId" to "Other").forEach { (key, value) ->
            val data = response()
            data.getJSONObject("post").put(key, value)
            assertThrows(WorkshopUnavailable::class.java) { parseWorkshopPost(link, data) }
        }
        val changed = response()
        changed.getJSONObject("post").getJSONObject("recipeVersion").put("versionId", "b".repeat(64))
        assertThrows(WorkshopChanged::class.java) { parseWorkshopPost(link, changed) }
    }

    @Test fun versionLengthAndIdentityAreIndependentGuards() {
        val expected = requireNotNull(parseWorkshopPost(link, response()).recipe)
        val doc = JSONObject("""{"format":"guzzzi.workshop-recipe","schema_version":1,
            "version_id":"$digest","content":{"content_id":"$contentId","revision":2}}""")
        assertTrue(expected.matchesDocument(doc, 123))
        assertFalse(expected.matchesDocument(doc, 122))
        assertFalse(expected.copy(digest = "b".repeat(64)).matchesDocument(doc, 123))
        assertFalse(expected.copy(revision = 3).matchesDocument(doc, 123))
        assertFalse(expected.copy(contentId = "other").matchesDocument(doc, 123))
    }

    @Test fun sharedEnvelopeRetainsTheRevisionAndRejectsAmbiguousIdentity() {
        val envelope = """{"format":"guzzzi.workshop-recipe","schema_version":1,
            "version_id":"$digest","content":{"content_id":"$contentId","revision":2,
            "presentation":{"title":{"en":"Morning","zh-TW":"清晨"}}}}"""
        val bytes = envelope.toByteArray()
        val result = RecipeReference("envelope", "Morning", digest, bytes.size, contentId, 2)
        assertEquals(result, selectedRecipe(bytes))
        assertEquals(result.copy(name = "清晨"), selectedRecipe(bytes, chinese = true))
        listOf(envelope.replace(contentId, "unrelated"), envelope.replace(digest, "invalid"),
            envelope.replace("\"revision\":2", "\"revision\":0")).forEach {
            assertThrows(IllegalArgumentException::class.java) { selectedRecipe(it.toByteArray()) }
        }
    }

    @Test fun localDocumentsRequireOneBoundedUnambiguousVersion() {
        val bytes = """{"format":"serein.private-style-draft","name":"Trial","schema_version":1,
          "portable_digest":"$digest"}""".toByteArray()
        assertEquals(digest, selectedRecipe(bytes).digest)
        assertThrows(IllegalStateException::class.java) { workshopJson("""{"k":1,"k":2}""".toByteArray()) }
        assertThrows(IllegalArgumentException::class.java) { bytes.inputStream().readWorkshopBytes(bytes.size - 1) }
        assertThrows(IllegalArgumentException::class.java) { selectedRecipe("""{"format":"other"}""".toByteArray()) }
    }
}
