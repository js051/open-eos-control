package dev.openeos.control.data

import org.json.JSONObject

private const val WEB = "https://guzzzi.com"
private const val PRODUCT = "open-eos-control"
private const val ID = "[a-zA-Z0-9_-]{1,80}"
private val PROFILE = Regex("m_[a-zA-Z0-9_-]{24}")
private val CONTENT_ID = Regex("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")
private val DIGEST = Regex("[0-9a-f]{64}")
private val WORK = Regex("""https://guzzzi[.]com/(workshop|community|feed)[?]post=($ID)(?:(?:&reply=|#reply-)($ID))?""")
private val MEMBER = Regex("""https://guzzzi[.]com/(workshop|community|feed)[?]member=($PROFILE)(&format=article)?""")

internal enum class ProductPage {
    WORKSHOP, PRODUCT_HELP, COMPATIBILITY, SUPPORT, FEEDBACK, PRIVACY, ACCOUNT_DELETION,
    DISCUSSION, ISSUES, RELEASES, SUBSCRIPTIONS;

    fun url(chinese: Boolean): String {
        val site = if (chinese) WEB else "$WEB/en"
        val product = "$site/software/$PRODUCT?platform=android"
        val github = "https://github.com/js051/$PRODUCT"
        return when (this) {
            WORKSHOP -> "$WEB/workshop"
            PRODUCT_HELP -> product
            COMPATIBILITY -> "$product#bp-validation"
            SUPPORT -> "$site/contact?from=software%3A$PRODUCT&intent=support"
            // The public directory has one route for both app languages.
            FEEDBACK -> "$WEB/feedback?product=$PRODUCT&platform=android"
            PRIVACY -> "$site/privacy/$PRODUCT"
            ACCOUNT_DELETION -> "$site/privacy#account-deletion"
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
    private val articles: Boolean = false,
) {
    override fun equals(other: Any?) = other is WorkshopLink && discussion == other.discussion
    override fun hashCode() = discussion.hashCode()

    val original get() = if (postId != null) "$WEB/$section?post=$postId"
        else "$WEB/$section?member=$memberId" + if (articles) "&format=article" else ""
    val discussion get() = original + (replyId?.let { "&reply=$it" } ?: "")
    val fromFeed get() = section == "feed"
    // A feed ID is only a lookup candidate. Keep the original route for replies, even after verification.
    val workshopPost get() = postId?.takeIf { section == "workshop" || fromFeed }

    companion object {
        fun parse(text: String): WorkshopLink? {
            if (text.length > 320) return null
            val value = text.trim()
            WORK.matchEntire(value)?.groupValues?.let {
                if (it.drop(2).any { id -> id.length >= 4 && id.startsWith("__") && id.endsWith("__") }) return null
                return WorkshopLink(it[1], it[2], it[3].ifEmpty { null }, null)
            }
            return MEMBER.matchEntire(value)?.groupValues?.let {
                val articles = it[3].isNotEmpty()
                if (articles && it[1] != "feed") return null
                WorkshopLink(it[1], null, null, it[2], articles)
            }
        }

        fun author(id: String?) = id?.takeIf { PROFILE.matches(it) }?.let { WorkshopLink("workshop", null, null, it) }
    }
}

internal const val RECIPE_MAX_BYTES = 256 * 1024

internal data class RecipeReference(
    val kind: String, val name: String, val digest: String, val bytes: Int,
    val contentId: String?, val revision: Int?,
    val previousVersion: String? = null, val engine: String? = null,
    val styleSchema: Int? = null,
) {
    val supported get() = kind == "style" || kind == "jpeg-lut" || kind == "envelope"

    // The published index does not identify the curve type. Only label a file we have actually read.
    fun withFileFormat(document: JSONObject) =
        if (kind == "style") copy(styleSchema = document.getInt("schema_version")) else this
}

internal class SelectedRecipe(val version: RecipeReference, val source: WorkshopPost?, val bytes: ByteArray)

internal data class WorkshopPost(
    val link: WorkshopLink,
    val author: String, val authorLink: WorkshopLink?,
    val title: String, val updatedAt: String,
    val recipe: RecipeReference?, val hasPreview: Boolean,
) {
    val workshopUrl get() = "$WEB/workshop?post=${requireNotNull(link.workshopPost)}"
}

internal class WorkshopUnavailable : Exception()
internal class WorkshopChanged : Exception()
internal class WorkshopUnsupportedRecipe : Exception()

private fun JSONObject.label(key: String, max: Int = 160): String =
    (get(key) as String).trim().also { value ->
        require(value.length in 1..max && value.none { it.isISOControl() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' })
    }

private fun JSONObject.integer(key: String, max: Int): Int =
    (get(key) as Int).also { require(it in 1..max) }

private fun JSONObject.recipeReference(version: JSONObject?): RecipeReference {
    val digest = (opt("digest") as? String)?.takeIf(DIGEST::matches) ?: throw WorkshopChanged()
    val kind = label("kind")
    val summary = RecipeReference(kind, label("name", 80), digest, integer("bytes", RECIPE_MAX_BYTES),
        null, null, engine = if (has("engine")) label("engine") else null)
    if (version == null) return summary
    val id = version.opt("contentId") as? String ?: throw WorkshopChanged()
    val revision = version.opt("revision") as? Int ?: throw WorkshopChanged()
    if (version.opt("versionId") != digest || revision !in 1..1_000_000 ||
        !version.has("previousVersion") || version.length() != 4
    ) throw WorkshopChanged()
    val previous = if (version.isNull("previousVersion")) null
        else version.opt("previousVersion") as? String ?: throw WorkshopChanged()

    // Index revision 1 is not a file schema number. Older envelopes can also be singletons.
    if (!summary.supported) throw WorkshopChanged()
    if (id == "$kind-$digest") {
        if (revision != 1 || previous != null) throw WorkshopChanged()
    } else {
        if (kind != "envelope" || !CONTENT_ID.matches(id)) throw WorkshopChanged()
        if (previous != null && (revision == 1 || !DIGEST.matches(previous) || previous == digest)) throw WorkshopChanged()
    }
    return summary.copy(contentId = id, revision = revision, previousVersion = previous)
}

internal fun parseWorkshopPost(link: WorkshopLink, response: JSONObject): WorkshopPost {
    val post = response.getJSONObject("post")
    val id = requireNotNull(link.workshopPost)
    if (post.opt("id") != id || post.opt("status") != "approved" ||
        post.opt("relatedContentId") != "software:serein" || post.opt("contentId") != "community:$id"
    ) throw WorkshopUnavailable()
    val media = post.optJSONObject("workshop")
    val summary = media?.optJSONObject("recipe")
    val version = post.optJSONObject("recipeVersion")
    if (!post.isNull("recipeVersion") && (version == null || summary == null)) throw WorkshopChanged()
    val recipe = summary?.recipeReference(version)
    return WorkshopPost(link, post.label("authorName"), WorkshopLink.author(post.optString("authorProfileId")),
        if (post.optString("title").isBlank()) "" else post.label("title"),
        post.label("updatedAt", 64), recipe, media?.optJSONObject("preview") != null)
}

// Curves stay in their original document. Serein, not the camera app, interprets the operators.
internal fun JSONObject.supportedRecipeFormat(): Boolean = when (opt("format")) {
    "serein.private-style-draft" -> {
        val payload = optJSONObject("payload")
        when (opt("schema_version")) {
            1 -> payload?.has("luminance_curve") != true && payload?.has("point_curves") != true
            2 -> payload != null && !payload.has("point_curves") &&
                (payload.optJSONArray("luminance_curve")?.length() ?: 0) in 2..16
            3 -> payload != null && !payload.has("luminance_curve") &&
                payload.optJSONObject("point_curves")?.let { curves ->
                    listOf("red", "green", "blue").any { (curves.optJSONArray(it)?.length() ?: 0) in 2..16 }
                } == true
            else -> false
        }
    }
    "serein.jpeg-lut-recipe", "guzzzi.workshop-recipe" -> opt("schema_version") == 1
    else -> false
}

// This checks transport identity, not the editing engine's interpretation or the author's rights.
internal fun RecipeReference.matchesDocument(document: JSONObject, length: Int): Boolean {
    if (length != bytes || !document.supportedRecipeFormat()) return false
    val payload = document.optJSONObject("payload")
    return when (kind) {
        "style" -> document.opt("format") == "serein.private-style-draft" &&
            document.opt("portable_digest") == digest && (engine == null || payload?.opt("engine_descriptor") == engine)
        "jpeg-lut" -> document.opt("format") == "serein.jpeg-lut-recipe" &&
            document.opt("recipe_sha256") == digest && (engine == null || payload?.opt("engine") == engine)
        "envelope" -> {
            val content = document.optJSONObject("content") ?: return false
            val series = content.opt("content_id") as? String ?: return false
            val number = content.opt("revision") as? Int ?: return false
            document.opt("format") == "guzzzi.workshop-recipe" && document.opt("version_id") == digest &&
                CONTENT_ID.matches(series) && number in 1..1_000_000 &&
                (contentId == null || contentId == "envelope-$digest" || series == contentId && number == revision) &&
                (previousVersion == null || content.opt("previous_version") == previousVersion) &&
                (engine == null || content.optJSONObject("compatibility")?.opt("engine_descriptor") == engine)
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
    require(DIGEST.matches(result.digest) && result.matchesDocument(json, bytes.size))
    return result.withFileFormat(json)
}
