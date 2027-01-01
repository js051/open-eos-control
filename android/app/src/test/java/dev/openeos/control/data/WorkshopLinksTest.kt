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
        "recipeVersion":{"contentId":"$contentId","revision":2,"versionId":"$digest","previousVersion":null}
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
        assertEquals("https://guzzzi.com/en/software/open-eos-control?platform=android#bp-validation",
            ProductPage.COMPATIBILITY.url(false))
        assertEquals("https://guzzzi.com/software/open-eos-control?platform=android", ProductPage.PRODUCT_HELP.url(true))
        assertEquals("https://guzzzi.com/feedback?product=open-eos-control&platform=android", ProductPage.FEEDBACK.url(true))
    }

    @Test fun supportDestinationsCarryOnlyTheProductAndPublicRoutingFields() {
        for (chinese in listOf(true, false)) {
            val site = if (chinese) "https://guzzzi.com" else "https://guzzzi.com/en"
            assertEquals("$site/contact?from=software%3Aopen-eos-control&intent=support",
                ProductPage.SUPPORT.url(chinese))
            assertEquals("https://guzzzi.com/feedback?product=open-eos-control&platform=android",
                ProductPage.FEEDBACK.url(chinese))
            assertEquals("$site/privacy/open-eos-control", ProductPage.PRIVACY.url(chinese))
            assertEquals("$site/privacy#account-deletion", ProductPage.ACCOUNT_DELETION.url(chinese))
            assertEquals("https://github.com/js051/open-eos-control/issues", ProductPage.ISSUES.url(chinese))
        }
    }

    @Test fun feedLinksKeepTheReplyAndOnlyVerifiedWorkshopPostsHaveAWorkshopDestination() {
        val url = "https://guzzzi.com/feed?post=Test_1&reply=R_2"
        val feed = requireNotNull(WorkshopLink.parse(url))
        assertEquals(url, feed.discussion)
        assertEquals("Test_1", feed.workshopPost)
        assertEquals(thread, parseWorkshopPost(feed, response()).workshopUrl)
        val other = response().apply { getJSONObject("post").put("relatedContentId", "software:other") }
        assertThrows(WorkshopUnavailable::class.java) { parseWorkshopPost(feed, other) }
        val profile = "https://guzzzi.com/feed?member=m_${"B".repeat(24)}&format=article"
        assertEquals(profile, WorkshopLink.parse(profile)?.original)
        assertNull(WorkshopLink.parse(profile)?.workshopPost)
        listOf("$url&post=Other", "$url#reply-other", "$url&returnTo=elsewhere",
            url.replace("Test_1", "__reserved__"), url.replace("R_2", "R%2fX"),
            profile.replace("article", "unknown"), profile.replace("feed", "workshop"),
            url.replace("guzzzi.com", "guzzzi.com.example.org")).forEach {
            assertNull(it, WorkshopLink.parse(it))
        }
    }

    private fun singleton(kind: String, bytes: Int = 123) = response().apply {
        val post = getJSONObject("post")
        post.getJSONObject("workshop").getJSONObject("recipe").put("kind", kind).put("bytes", bytes)
        post.getJSONObject("recipeVersion").put("contentId", "$kind-$digest").put("revision", 1)
    }

    @Test fun publishedSingletonsMatchTheLocalFilesRegardlessOfCurveSchemaNumber() {
        val documents = listOf(
            "style" to """{"format":"serein.private-style-draft","schema_version":1,"name":"A","portable_digest":"$digest"}""",
            "style" to """{"format":"serein.private-style-draft","schema_version":2,"name":"B",
                "payload":{"luminance_curve":[[0,0],[1000,1000]]},"portable_digest":"$digest"}""",
            "style" to """{"format":"serein.private-style-draft","schema_version":3,"name":"C",
                "payload":{"point_curves":{"red":[[0,0],[1000,1000]]}},"portable_digest":"$digest"}""",
            "jpeg-lut" to """{"format":"serein.jpeg-lut-recipe","schema_version":1,
                "payload":{"name":"D"},"recipe_sha256":"$digest"}""",
            "envelope" to """{"format":"guzzzi.workshop-recipe","schema_version":1,"version_id":"$digest",
                "content":{"content_id":"$contentId","revision":4,"presentation":{"title":{"en":"E"}}}}""",
        )
        for ((kind, json) in documents) {
            val file = json.toByteArray()
            val source = requireNotNull(parseWorkshopPost(link, singleton(kind, file.size)).recipe)
            assertEquals("$kind-$digest", source.contentId)
            assertEquals(1, source.revision)
            val local = selectedRecipe(file)
            assertEquals(local.digest, source.digest)
            assertNull(source.styleSchema)
            assertEquals(if (kind == "style") JSONObject(json).getInt("schema_version") else null, local.styleSchema)
            assertTrue(source.matchesDocument(workshopJson(file), file.size))
            assertFalse(source.matchesDocument(JSONObject(json.replace(digest, "c".repeat(64))), file.size))
        }
        val photo = response().apply {
            getJSONObject("post").remove("recipeVersion")
            getJSONObject("post").put("workshop", JSONObject("""{"preview":{}}"""))
        }
        assertTrue(parseWorkshopPost(link, photo).hasPreview)
        assertNull(parseWorkshopPost(link, photo).recipe)
        for (schema in listOf(2, 3, 4)) {
            val incomplete = """{"format":"serein.private-style-draft","schema_version":$schema,"name":"Trial",
                "payload":{},"portable_digest":"$digest"}"""
            assertThrows(IllegalArgumentException::class.java) { selectedRecipe(incomplete.toByteArray()) }
        }
    }

    @Test fun aBadIndexCannotSilentlyBecomeAnUnversionedFile() {
        for ((field, invalid) in listOf("contentId" to contentId, "contentId" to "jpeg-lut-$digest",
            "contentId" to "style-${"b".repeat(64)}", "revision" to 2, "revision" to "1",
            "previousVersion" to "b".repeat(64), "versionId" to "b".repeat(64))) {
            val post = singleton("style")
            post.getJSONObject("post").getJSONObject("recipeVersion").put(field, invalid)
            assertThrows(WorkshopChanged::class.java) { parseWorkshopPost(link, post) }
        }
        val post = singleton("style")
        val body = post.getJSONObject("post")
        body.getJSONObject("recipeVersion").remove("previousVersion")
        assertThrows(WorkshopChanged::class.java) { parseWorkshopPost(link, post) }
        body.put("recipeVersion", "invalid")
        assertThrows(WorkshopChanged::class.java) { parseWorkshopPost(link, post) }
        body.remove("recipeVersion")
        assertNull(parseWorkshopPost(link, post).recipe?.contentId)
    }

    @Test fun mismatchedEngineOrSeriesPredecessorCannotRedirectARecipe() {
        val data = response()
        val post = data.getJSONObject("post")
        val version = post.getJSONObject("recipeVersion")
        val parent = "b".repeat(64)
        version.put("previousVersion", parent)
        val ref = requireNotNull(parseWorkshopPost(link, data).recipe)
        val doc = JSONObject("""{"format":"guzzzi.workshop-recipe","schema_version":1,"version_id":"$digest",
            "content":{"content_id":"$contentId","revision":2,"previous_version":"$parent"}}""")
        assertTrue(ref.matchesDocument(doc, 123))
        assertFalse(ref.copy(engine = "unrelated").matchesDocument(doc, 123))
        doc.getJSONObject("content").put("previous_version", "c".repeat(64))
        assertFalse(ref.matchesDocument(doc, 123))
        version.put("previousVersion", digest)
        assertThrows(WorkshopChanged::class.java) { parseWorkshopPost(link, data) }
        version.put("previousVersion", parent).put("revision", 1)
        assertThrows(WorkshopChanged::class.java) { parseWorkshopPost(link, data) }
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
