package dev.openeos.control.data

import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

internal fun InputStream.readWorkshopBytes(limit: Int): ByteArray {
    val buffer = ByteArray(limit + 1)
    var count = 0
    while (count <= limit) {
        val read = read(buffer, count, buffer.size - count)
        if (read < 0) break
        if (read == 0) throw IOException()
        count += read
    }
    require(count in 1..limit)
    return buffer.copyOf(count)
}

// Public GETs only, on the system default network. Never inherit the camera's routing or credentials.
internal class PublicWorkshop(createClient: () -> OkHttpClient = {
        OkHttpClient.Builder().callTimeout(10, TimeUnit.SECONDS)
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).build()
    }) {
    private val http by lazy(createClient)

    private suspend fun get(link: WorkshopLink, path: String, limit: Int, mime: String): ByteArray = coroutineScope {
        ensureActive()
        val id = requireNotNull(link.workshopPost)
        val request = Request.Builder().url("https://guzzzi.com/api/workshop/v1/posts/$id$path")
            .header("Accept", mime).header("Cache-Control", "no-cache").build()
        val call = http.newCall(request)
        val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { if (!this@coroutineScope.isActive) call.cancel() }
        }
        try {
            call.execute().use { response ->
                if (response.code in listOf(401, 403, 404, 410)) throw WorkshopUnavailable()
                val body = response.body
                if (response.code != 200 || response.header("Content-Range") != null || body == null ||
                    body.contentType()?.toString()?.substringBefore(';')?.trim() != mime ||
                    body.contentLength() > limit
                ) throw IOException()
                body.byteStream().readWorkshopBytes(limit).also {
                    if (body.contentLength() >= 0 && it.size.toLong() != body.contentLength()) throw IOException()
                }
            }
        } finally {
            watcher.cancel()
        }
    }

    suspend fun post(link: WorkshopLink) = parseWorkshopPost(link, workshopJson(get(link, "", 96 * 1024, "application/json")))

    private suspend fun confirmCurrent(source: WorkshopPost) {
        if (post(source.link) != source) throw WorkshopChanged()
    }

    suspend fun recipe(source: WorkshopPost): SelectedRecipe {
        val expected = requireNotNull(source.recipe)
        confirmCurrent(source)
        val bytes = get(source.link, "/recipe", expected.bytes, "application/json")
        val document = workshopJson(bytes)
        if (!expected.matchesDocument(document, bytes.size)) {
            if (!document.supportedRecipeFormat()) throw WorkshopUnsupportedRecipe()
            throw WorkshopChanged()
        }
        confirmCurrent(source)
        return SelectedRecipe(expected.withFileFormat(document), source, bytes)
    }

    suspend fun authorizedPreview(source: WorkshopPost): ByteArray {
        require(source.hasPreview)
        confirmCurrent(source)
        val jpeg = get(source.link, "/preview/after", 240 * 1024, "image/jpeg")
        confirmCurrent(source)
        return jpeg
    }
}

internal fun workshopJson(bytes: ByteArray): JSONObject {
    val text = bytes.decodeToString(throwOnInvalidSequence = true)
    StrictMediaJson(text).validate()
    return JSONObject(text)
}
