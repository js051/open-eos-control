package dev.openeos.control.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.graphics.drawable.toBitmap
import androidx.exifinterface.media.ExifInterface
import coil.imageLoader
import coil.request.CachePolicy
import coil.request.ImageRequest
import coil.request.SuccessResult
import coil.size.Precision
import dev.openeos.control.data.WorkshopPost
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal enum class ReferenceMode { OVERLAY, COMPARE }
internal data class ReferencePhoto(val bitmap: Bitmap, val info: ReferenceInfo, val source: WorkshopPost? = null)

internal class ReferenceDisplay {
    var photo by mutableStateOf<ReferencePhoto?>(null)
        private set
    var visible by mutableStateOf(false)
    var mode by mutableStateOf(ReferenceMode.OVERLAY)
    var opacity by mutableStateOf(0.4f)
    var crop by mutableStateOf(false)

    fun display(selected: ReferencePhoto?) {
        photo = selected
        visible = selected != null
        crop = false
    }
}

private const val MAX_FILE = 32 * 1024 * 1024
private const val MAX_EDGE = 1600

internal suspend fun readLocalReference(context: Context, uri: Uri): ReferencePhoto {
    require(uri.scheme == "content")
    val bytes = requireNotNull(context.contentResolver.openInputStream(uri)).use { input ->
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        while (true) {
            currentCoroutineContext().ensureActive()
            val count = input.read(buffer)
            if (count < 0) break
            require(count in 1..(MAX_FILE - output.size()))
            output.write(buffer, 0, count)
        }
        output.toByteArray()
    }
    return decodeReference(context, bytes, null)
}

internal suspend fun decodeReference(context: Context, bytes: ByteArray, source: WorkshopPost?): ReferencePhoto {
    require(bytes.size in 1..MAX_FILE)
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    require(bounds.outWidth in 1..32_768 && bounds.outHeight in 1..32_768 &&
        bounds.outWidth.toLong() * bounds.outHeight <= 128_000_000L)
    require(bounds.outMimeType in setOf("image/jpeg", "image/png", "image/webp", "image/heif", "image/heic"))
    val info = runCatching { readExposureInfo(ExifInterface(bytes.inputStream())) }.getOrNull() ?: ReferenceInfo()
    currentCoroutineContext().ensureActive()
    // Coil applies EXIF orientation once. No remote URI, persistent grant or reference-frame disk cache.
    val request = ImageRequest.Builder(context).data(bytes).size(MAX_EDGE, MAX_EDGE)
        .precision(Precision.EXACT)
        .memoryCachePolicy(CachePolicy.DISABLED).diskCachePolicy(CachePolicy.DISABLED)
        .networkCachePolicy(CachePolicy.DISABLED).allowHardware(false).build()
    val result = context.imageLoader.execute(request) as? SuccessResult ?: throw IllegalArgumentException()
    return ReferencePhoto(result.drawable.toBitmap(), info, source)
}

private fun readExposureInfo(exif: ExifInterface): ReferenceInfo {
    fun number(key: String, max: Double) = exif.getAttributeDouble(key, -1.0).takeIf { it > 0.0 && it <= max }
    return ReferenceInfo(
        iso = exif.getAttributeInt(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, -1).takeIf { it in 1..10_000_000 },
        seconds = number(ExifInterface.TAG_EXPOSURE_TIME, 86_400.0),
        aperture = number(ExifInterface.TAG_F_NUMBER, 256.0),
        autoWhiteBalance = when (exif.getAttributeInt(ExifInterface.TAG_WHITE_BALANCE, -1)) {
            0 -> true
            1 -> false
            else -> null
        },
        focalLengthMm = number(ExifInterface.TAG_FOCAL_LENGTH, 100_000.0),
        lens = exif.getAttribute(ExifInterface.TAG_LENS_MODEL)?.trim()
            ?.takeIf { it.length in 1..96 && it.none { char -> char.isISOControl() || char in '\u202a'..'\u202e' } },
    )
}
