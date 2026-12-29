package dev.openeos.control.data

import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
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
internal object PublicWorkshop {
    private val http by lazy {
        OkHttpClient.Builder().callTimeout(10, TimeUnit.SECONDS)
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).build()
    }

    private fun get(link: WorkshopLink, path: String, limit: Int, mime: String): ByteArray {
        val id = requireNotNull(link.workshopPost)
        val request = Request.Builder().url("https://guzzzi.com/api/workshop/v1/posts/$id$path")
            .header("Accept", mime).header("Cache-Control", "no-cache").build()
        return http.newCall(request).execute().use { response ->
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
    }

    fun post(link: WorkshopLink) = parseWorkshopPost(link, workshopJson(get(link, "", 96 * 1024, "application/json")))

    fun recipe(source: WorkshopPost): ByteArray {
        val expected = requireNotNull(source.recipe)
        val bytes = get(source.link, "/recipe", expected.bytes, "application/json")
        if (!expected.matchesDocument(workshopJson(bytes), bytes.size)) throw WorkshopChanged()
        return bytes
    }
}

internal fun workshopJson(bytes: ByteArray): JSONObject {
    val text = bytes.decodeToString(throwOnInvalidSequence = true)
    StrictMediaJson(text).validate()
    return JSONObject(text)
}
