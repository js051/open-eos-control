package dev.openeos.control.data

import org.json.JSONObject

private const val WEB = "https://guzzzi.com"
private const val PRODUCT = "open-eos-control"
private const val ID = "[a-zA-Z0-9_-]{1,80}"
private val PROFILE = Regex("m_[a-zA-Z0-9_-]{24}")
private val CONTENT_ID = Regex("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")
private val WORK = Regex("""https://guzzzi[.]com/(workshop|community)[?]post=($ID)(?:(?:&reply=|#reply-)($ID))?""")
private val MEMBER = Regex("""https://guzzzi[.]com/(workshop|community)[?]member=($PROFILE)""")

internal enum class ProductPage {
    WORKSHOP, PRODUCT_HELP, COMPATIBILITY, FEEDBACK, DISCUSSION, ISSUES, RELEASES, SUBSCRIPTIONS;

    fun url(chinese: Boolean): String {
        val product = WEB + (if (chinese) "" else "/en") + "/software/$PRODUCT"
        val github = "https://github.com/js051/$PRODUCT"
        return when (this) {
            WORKSHOP -> "$WEB/workshop"
            PRODUCT_HELP -> product
            COMPATIBILITY -> "$product#bp-validation"
            FEEDBACK -> "$WEB/feedback?product=$PRODUCT"
            DISCUSSION -> "$WEB/community?content=software%3A$PRODUCT"
            ISSUES -> "$github/issues"
            RELEASES -> "$github/releases"
            SUBSCRIPTIONS -> "$WEB/account?section=subscriptions&product=$PRODUCT&locale=" +
                (if (chinese) "zh-Hant" else "en") + "&surface=formal"
        }
    }
}

// Rebuild the destination from the public identity, never forward arbitrary shared text or query strings.
internal class WorkshopLink private constructor(
    private val section: String, val postId: String?, val replyId: String?, private val memberId: String?,
) {
    override fun equals(other: Any?) = other is WorkshopLink && discussion == other.discussion
    override fun hashCode() = discussion.hashCode()

    val original get() = if (postId != null) "$WEB/$section?post=$postId" else "$WEB/$section?member=$memberId"
    val discussion get() = original + (replyId?.let { "&reply=$it" } ?: "")
    val workshopPost get() = postId?.takeIf { section == "workshop" }

    companion object {
        fun parse(text: String): WorkshopLink? {
            if (text.length > 320) return null
            val value = text.trim()
            WORK.matchEntire(value)?.groupValues?.let {
                return WorkshopLink(it[1], it[2], it[3].ifEmpty { null }, null)
            }
            return MEMBER.matchEntire(value)?.groupValues?.let { WorkshopLink(it[1], null, null, it[2]) }
        }

        fun author(id: String?) = id?.takeIf { PROFILE.matches(it) }?.let { WorkshopLink("workshop", null, null, it) }
    }
}

internal const val RECIPE_MAX_BYTES = 256 * 1024

internal data class RecipeReference(
    val kind: String, val name: String, val digest: String, val bytes: Int,
    val contentId: String?, val revision: Int?,
)

internal data class WorkshopPost(
    val link: WorkshopLink,
    val author: String, val authorLink: WorkshopLink?,
    val title: String, val updatedAt: String,
    val recipe: RecipeReference?, val hasPreview: Boolean,
)

internal class WorkshopUnavailable : Exception()
internal class WorkshopChanged : Exception()

private fun JSONObject.label(key: String, max: Int = 160): String =
    (get(key) as String).trim().also { value ->
        require(value.length in 1..max && value.none { it.isISOControl() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' })
    }

private fun JSONObject.integer(key: String, max: Int): Int =
    (get(key) as Int).also { require(it in 1..max) }

internal fun parseWorkshopPost(link: WorkshopLink, response: JSONObject): WorkshopPost {
    val post = response.getJSONObject("post")
    val id = requireNotNull(link.workshopPost)
    if (post.opt("id") != id || post.opt("status") != "approved" ||
        post.opt("relatedContentId") != "software:serein" || post.opt("contentId") != "community:$id"
    ) throw WorkshopUnavailable()
    val media = post.optJSONObject("workshop")
    val recipe = media?.optJSONObject("recipe")?.let { summary ->
        val digest = summary.label("digest").also { require(it.matches(Regex("[0-9a-f]{64}"))) }
        val kind = summary.label("kind")
        val version = post.optJSONObject("recipeVersion")
        if (version != null && (kind != "envelope" || version.opt("versionId") != digest)) throw WorkshopChanged()
        val contentId = version?.label("contentId")?.also { require(CONTENT_ID.matches(it)) }
        RecipeReference(kind, summary.label("name", 80), digest, summary.integer("bytes", RECIPE_MAX_BYTES),
            contentId, version?.integer("revision", 1_000_000))
    }
    return WorkshopPost(link, post.label("authorName"), WorkshopLink.author(post.optString("authorProfileId")),
        if (post.optString("title").isBlank()) "" else post.label("title"),
        post.label("updatedAt", 64), recipe, media?.optJSONObject("preview") != null)
}

// This checks transport identity, not the editing engine's interpretation or the author's rights.
internal fun RecipeReference.matchesDocument(document: JSONObject, length: Int): Boolean {
    if (length != bytes) return false
    return when (kind) {
        "style" -> document.opt("format") == "serein.private-style-draft" &&
            document.opt("schema_version") == 1 && document.opt("portable_digest") == digest
        "jpeg-lut" -> document.opt("format") == "serein.jpeg-lut-recipe" &&
            document.opt("schema_version") == 1 && document.opt("recipe_sha256") == digest
        "envelope" -> {
            val content = document.optJSONObject("content") ?: return false
            document.opt("format") == "guzzzi.workshop-recipe" && document.opt("schema_version") == 1 &&
                document.opt("version_id") == digest &&
                (contentId == null || content.opt("content_id") == contentId && content.opt("revision") == revision)
        }
        else -> false
    }
}

internal fun selectedRecipe(bytes: ByteArray, chinese: Boolean = false): RecipeReference {
    require(bytes.size in 1..RECIPE_MAX_BYTES)
    val json = workshopJson(bytes)
    val result = when (json.opt("format")) {
        "serein.private-style-draft" -> RecipeReference("style", json.label("name", 80),
            json.label("portable_digest"), bytes.size, null, null)
        "serein.jpeg-lut-recipe" -> RecipeReference("jpeg-lut", json.getJSONObject("payload").label("name", 80),
            json.label("recipe_sha256"), bytes.size, null, null)
        "guzzzi.workshop-recipe" -> {
            val content = json.getJSONObject("content")
            val titles = content.getJSONObject("presentation").getJSONObject("title")
            RecipeReference("envelope", titles.label(if (chinese) "zh-TW" else "en", 80),
                json.label("version_id"), bytes.size, content.label("content_id").also { require(CONTENT_ID.matches(it)) },
                content.integer("revision", 1_000_000))
        }
        else -> throw IllegalArgumentException()
    }
    require(result.digest.matches(Regex("[0-9a-f]{64}")) && result.matchesDocument(json, bytes.size))
    return result
}
