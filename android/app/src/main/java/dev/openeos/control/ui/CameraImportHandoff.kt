package dev.openeos.control.ui

import android.content.ClipData
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import androidx.core.content.FileProvider
import dev.openeos.control.data.CameraInfo
import dev.openeos.control.data.CameraMediaDownloadResult
import dev.openeos.control.data.CameraMediaItem
import dev.openeos.control.data.CameraMediaTransferProgress
import dev.openeos.control.data.isVideoMedia
import dev.openeos.control.importing.CAMERA_IMPORT_ANDROID_HANDOFF_VERSION
import dev.openeos.control.importing.CAMERA_IMPORT_CONTRACT_VERSION
import dev.openeos.control.importing.CAMERA_IMPORT_MAX_BATCH_ITEMS
import dev.openeos.control.importing.CameraImportAndroidHandoffItemV1
import dev.openeos.control.importing.CameraImportAndroidHandoffManifestV1
import dev.openeos.control.importing.CameraImportAndroidIntentV1
import dev.openeos.control.importing.CameraImportChecksumAlgorithm
import dev.openeos.control.importing.CameraImportChecksumScope
import dev.openeos.control.importing.CameraImportCompanionRole
import dev.openeos.control.importing.CameraImportJsonCodecV1
import dev.openeos.control.importing.CameraImportMediaDescriptorV1
import dev.openeos.control.importing.CameraImportMediaKind
import dev.openeos.control.importing.CameraImportOutcome
import dev.openeos.control.importing.CameraImportPlatformRepresentationV1
import dev.openeos.control.importing.CameraImportReceiptBatchV1
import dev.openeos.control.importing.CameraImportRepresentation
import dev.openeos.control.importing.CameraImportSourceChecksumV1
import dev.openeos.control.importing.OPEN_EOS_CAMERA_IMPORT_PROVIDER_ID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.UUID

data class CameraImportHandoffSession(
    val sessionId: String,
    val manifestSha256: String,
    val manifestUri: Uri,
    val representationUris: List<Uri>,
    val mediaIds: Set<String>,
    val expectedOriginals: Map<String, CameraImportOriginalEvidence>,
    val itemCount: Int,
    val singleFilename: String? = null,
) {
    internal val returnKey get() = CameraImportReturnKey(sessionId, manifestSha256)
}

/** Only this opaque pair goes into Activity saved state. It grants no access to originals. */
internal data class CameraImportReturnKey(val sessionId: String, val manifestSha256: String) {
    init {
        val uuid = UUID.fromString(sessionId.removePrefix("session-"))
        require(sessionId == "session-$uuid" && manifestSha256.matches(Regex("[0-9a-f]{64}")))
    }
}

data class CameraImportOriginalEvidence(
    val byteLength: Long,
    val sha256: String,
)

data class CameraImportReceiptSummary(
    val imported: Int,
    val duplicates: Int,
    val failed: Int,
    val cancelled: Int,
    val failedPositions: Set<Int> = emptySet(),
) {
    val completed: Int
        get() = imported + duplicates
}

internal object SereinImportIntents {
    fun isAvailable(context: Context, targetPackage: String = CameraImportAndroidIntentV1.OPEN_NEGATIVE_PACKAGE): Boolean =
        profile(context, targetPackage) != null

    fun profile(context: Context, targetPackage: String): ImportReceiverProfile? {
        val receiver = context.packageManager.resolveActivity(
            availabilityProbe(targetPackage), PackageManager.MATCH_DEFAULT_ONLY or PackageManager.GET_META_DATA,
        )?.activityInfo ?: return null
        if (!receiver.exported || !receiver.enabled || receiver.packageName != targetPackage) return null
        val metadata = receiver.metaData
        if (metadata?.containsKey(IMPORT_PROFILE_KEY) != true) return parseImportProfile(null)
        return parseImportProfile(metadata.getString(IMPORT_PROFILE_KEY) ?: return null)
    }

    internal fun availabilityProbe(
        targetPackage: String = CameraImportAndroidIntentV1.OPEN_NEGATIVE_PACKAGE,
    ): Intent = probe(targetPackage, Uri.parse(CAMERA_IMPORT_AVAILABILITY_URI))

    fun create(
        session: CameraImportHandoffSession,
        targetPackage: String = CameraImportAndroidIntentV1.OPEN_NEGATIVE_PACKAGE,
    ): Intent = probe(targetPackage, session.manifestUri).apply {
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        clipData = ClipData.newRawUri("Open EOS Camera Import", session.manifestUri).apply {
            session.representationUris.forEach { addItem(ClipData.Item(it)) }
        }
    }

    private fun probe(targetPackage: String, dataUri: Uri): Intent = Intent(CameraImportAndroidIntentV1.ACTION)
        .setPackage(targetPackage)
        .addCategory(Intent.CATEGORY_DEFAULT)
        .setDataAndType(dataUri, CameraImportAndroidIntentV1.MIME_TYPE)
}

internal class CameraImportHandoffStorage(
    private val context: Context,
    private val deleteSessionDirectory: (File) -> Boolean = { it.deleteRecursively() },
) {
    private val root = File(context.cacheDir, ROOT_DIRECTORY)
    private val authority = "${context.packageName}.camera_import"

    /** Reserve before starting a job so its owner can clean even a cancelled return value. */
    fun reserveLocalSession(): CameraImportStagingReservation =
        CameraImportStagingReservation("session-${UUID.randomUUID()}")

    suspend fun preparePublishedJpegs(
        selected: List<DeliveredJpeg>,
        reservation: CameraImportStagingReservation,
        providerVersion: String,
        onItem: (index: Int, total: Int, name: String) -> Unit,
        onProgress: (CameraMediaTransferProgress) -> Unit,
    ): CameraImportHandoffSession {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) error("Saved Gallery JPEGs require Android 10 or newer.")
        val originals = selected.toList()
        require(originals.map { it.id }.toSet().size == originals.size) { "A saved JPEG was selected twice." }
        val requiredBytes = savedJpegStagingBytes(originals.map { it.evidence })
        val directory = stagingDirectory(reservation.sessionId)
        var created = false
        try {
            return withContext(Dispatchers.IO) {
                currentCoroutineContext().ensureActive()
                requireCameraImportSpace(requiredBytes, context.cacheDir.usableSpace, context.cacheDir.canWrite())
                check(directory.mkdirs()) { "Android could not create a Camera Import staging directory." }
                created = true
                var remainingBytes = requiredBytes
                val staged = originals.mapIndexed { index, original ->
                    currentCoroutineContext().ensureActive()
                    requireCameraImportSpace(remainingBytes, context.cacheDir.usableSpace, context.cacheDir.canWrite())
                    onItem(index, originals.size, original.row.filename)
                    stagePublishedJpeg(directory, reservation.sessionId, original, providerVersion, onProgress)
                        .also { remainingBytes -= original.evidence.byteLength }
                }
                commitSession(directory, reservation.sessionId, providerVersion, staged)
            }
        } catch (failure: Throwable) {
            // Includes prompt cancellation after IO produced a complete session but before its
            // return was delivered. The reservation remains with the caller if deletion fails.
            if (created) withContext(NonCancellable + Dispatchers.IO) { cleanup(reservation) }
            throw failure
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun verifyPublished(uri: Uri) {
        require(uri.scheme == "content" && uri.authority == MediaStore.AUTHORITY && ContentUris.parseId(uri) > 0) {
            "The saved photo has no valid Gallery handle."
        }
        // Query only the exact row this app published; never enumerate Gallery or trust a stale
        // index size in place of the byte/hash checks on the streamed original.
        context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.IS_PENDING), null, null, null)?.use { cursor ->
            val pending = cursor.getColumnIndex(MediaStore.MediaColumns.IS_PENDING)
            check(cursor.count == 1 && cursor.moveToFirst() && pending >= 0 && cursor.getInt(pending) == 0) {
                "The saved photo is no longer a published Gallery original."
            }
        } ?: error("Android could not confirm the saved Gallery original.")
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private suspend fun stagePublishedJpeg(
        directory: File,
        sessionId: String,
        original: DeliveredJpeg,
        providerVersion: String,
        onProgress: (CameraMediaTransferProgress) -> Unit,
    ): StagedItem {
        val uri = original.uri
        verifyPublished(uri)
        val cameraId = sourceCameraId(original.camera)
        val staged = stageLocal(
            directory, sessionId, "media-${original.id.value}", "jpg", original.item, original.camera,
            cameraId, providerVersion, uri, original.evidence, onProgress,
        )
        val descriptor = staged.handoffItem.descriptor
        require(descriptor.mediaKind == CameraImportMediaKind.JPEG && descriptor.mimeType == "image/jpeg") {
            "Only published JPEG originals can use this handoff."
        }
        return staged
    }

    private suspend fun stageLocal(
        directory: File,
        sessionId: String,
        mediaId: String,
        extension: String,
        item: CameraMediaItem,
        camera: CameraInfo,
        cameraId: String,
        providerVersion: String,
        uri: Uri,
        evidence: CameraImportOriginalEvidence,
        onProgress: (CameraMediaTransferProgress) -> Unit,
    ): StagedItem {
        require(uri.scheme == "content")
        val temporary = File(directory, "$mediaId.$extension.partial")
        val destination = File(directory, "$mediaId.$extension")
        currentCoroutineContext().ensureActive()
        context.contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(temporary).use { raw ->
                val output = BufferedOutputStream(raw)
                copyPublishedJpegOriginal(input, output, evidence, onProgress)
                output.flush()
                raw.fd.sync()
            }
        } ?: error("Android could not open the saved original.")
        currentCoroutineContext().ensureActive()
        check(temporary.renameTo(destination)) { "Android could not commit the staged original." }
        val descriptor = item.toImportDescriptor(
            sessionId = sessionId, mediaId = mediaId, camera = camera,
            opaqueCameraId = cameraId, opaqueStorageId = item.opaqueStorageId(cameraId),
            providerVersion = providerVersion, byteLength = evidence.byteLength,
            checksum = CameraImportSourceChecksumV1(CameraImportChecksumAlgorithm.SHA_256,
                evidence.sha256, CameraImportChecksumScope.FULL_ORIGINAL),
        )
        val stagedUri = contentUri(destination)
        return StagedItem(CameraImportAndroidHandoffItemV1(descriptor,
            listOf(CameraImportPlatformRepresentationV1(CameraImportRepresentation.ORIGINAL, stagedUri.toString()))),
            stagedUri, item.id)
    }

    suspend fun prepare(
        items: List<CameraMediaItem>,
        camera: CameraInfo,
        providerVersion: String,
        onItem: (index: Int, total: Int, name: String) -> Unit,
        onProgress: (CameraMediaTransferProgress) -> Unit,
        reservation: CameraImportStagingReservation = reserveLocalSession(),
        savedOriginals: Map<String, SavedCameraOriginal> = emptyMap(),
        companionIds: Set<String> = emptySet(),
        download: suspend (
            item: CameraMediaItem,
            destination: OutputStream,
            onProgress: (CameraMediaTransferProgress) -> Unit,
        ) -> CameraMediaDownloadResult,
    ): CameraImportHandoffSession {
        val sessionId = reservation.sessionId
        val sessionDirectory = stagingDirectory(sessionId)
        var created = false
        try {
            return withContext(Dispatchers.IO) {
                val selected = items.distinct()
                require(selected.map { it.id }.toSet().size == selected.size) { "Ambiguous media IDs." }
                require(selected.isNotEmpty()) { "Camera Import requires at least one media item." }
                require(selected.size <= CAMERA_IMPORT_MAX_BATCH_ITEMS) {
                    "Camera Import supports at most $CAMERA_IMPORT_MAX_BATCH_ITEMS items per handoff."
                }
                currentCoroutineContext().ensureActive()
                val sizes = selected.map { savedOriginals[it.id]?.publication?.byteLength ?: it.sizeBytes }
                var remainingBytes = cameraImportBytes(sizes)
                requireCameraImportSpace(remainingBytes, context.cacheDir.usableSpace, context.cacheDir.canWrite())
                check(sessionDirectory.mkdirs()) { "Android could not create a Camera Import staging directory." }
                created = true
                val cameraId = sourceCameraId(camera)
                val staged = selected.mapIndexed { index, item ->
                    currentCoroutineContext().ensureActive()
                    requireCameraImportSpace(remainingBytes, context.cacheDir.usableSpace, context.cacheDir.canWrite())
                    remainingBytes -= sizes[index] ?: 1L
                    onItem(index, selected.size, item.name)
                    stageItem(
                        sessionDirectory = sessionDirectory,
                        sessionId = sessionId,
                        item = item,
                        camera = camera,
                        cameraId = cameraId,
                        saved = savedOriginals[item.id],
                        reservedForOthers = remainingBytes,
                        providerVersion = providerVersion,
                        onProgress = onProgress,
                        download = download,
                    )
                }
                commitSession(sessionDirectory, sessionId, providerVersion, staged, companionIds)
            }
        } catch (failure: Throwable) {
            // The caller owns this reservation before the job starts. Protect the IO return
            // boundary too, and keep failed cleanup observable even under cancellation.
            if (created) withContext(NonCancellable + Dispatchers.IO) { cleanup(reservation) }
            throw failure
        }
    }

    fun cleanup(sessionId: String): Boolean = runCatching {
        val directory = stagingDirectory(sessionId)
        // Revoke only this owned session and its children, including Activity/ClipData grants.
        // Do this even after a partial deletion, and before removing the files. Never revoke
        // the provider root or the unrelated Gallery originals.
        context.revokeUriPermission(contentUri(directory),
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        !directory.exists() || deleteSessionDirectory(directory)
    }.getOrDefault(false)

    fun cleanup(reservation: CameraImportStagingReservation): Boolean = cleanup(reservation.sessionId).also {
        reservation.cleanupUnconfirmed = !it
    }

    fun cleanupExpiredSessions(
        nowMillis: Long = System.currentTimeMillis(),
        excludedSessionIds: Set<String> = emptySet(),
    ) {
        root.listFiles()?.filter { file ->
            file.isDirectory && file.name !in excludedSessionIds &&
                nowMillis - file.lastModified() >= SESSION_MAX_AGE_MILLIS
        }?.forEach { cleanup(it.name) }
    }

    private suspend fun stageItem(
        sessionDirectory: File,
        sessionId: String,
        item: CameraMediaItem,
        camera: CameraInfo,
        cameraId: String,
        saved: SavedCameraOriginal?,
        reservedForOthers: Long,
        providerVersion: String,
        onProgress: (CameraMediaTransferProgress) -> Unit,
        download: suspend (CameraMediaItem, OutputStream, (CameraMediaTransferProgress) -> Unit) ->
            CameraMediaDownloadResult,
    ): StagedItem {
        val storageId = item.opaqueStorageId(cameraId)
        val mediaId = "media-${sha256("$storageId|${item.id}").take(32)}"
        val filename = item.name.substringAfterLast('/').substringAfterLast('\\').ifBlank { "camera-media" }
        val safeExtension = filename.substringAfterLast('.', "")
            .filter(Char::isLetterOrDigit)
            .lowercase()
            .take(12)
        if (saved != null) {
            check(saved.matches(item)) { "The selected original changed." }
            try {
                if (saved.gallery) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) verifyPublished(saved.uri)
                    else throw SavedJpegSourceChangedException()
                }
                return stageLocal(sessionDirectory, sessionId, mediaId, safeExtension, item, camera, cameraId,
                    providerVersion, saved.uri, saved.evidence, onProgress)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Never silently switch to the camera when a previously saved original changed.
                throw SavedJpegSourceChangedException()
            }
        }
        val stagedName = if (safeExtension.isEmpty()) mediaId else "$mediaId.$safeExtension"
        val destination = File(sessionDirectory, stagedName)
        val temporary = File(sessionDirectory, "$stagedName.partial")
        var checksumBytes: ByteArray? = null
        val result = retryMediaRead {
            temporary.delete()
            val digest = MessageDigest.getInstance("SHA-256")
            FileOutputStream(temporary).use { rawOutput ->
                val budget = context.cacheDir.usableSpace - CAMERA_IMPORT_RESERVE_BYTES - reservedForOthers
                val output = BufferedOutputStream(CameraImportOutput(DigestOutputStream(rawOutput, digest), budget, item.sizeBytes))
                val completed = download(item, output, onProgress)
                output.flush()
                rawOutput.fd.sync()
                checksumBytes = digest.digest()
                completed
            }
        }
        check(result.item.id == item.id && result.item.name == item.name &&
            result.bytesTransferred > 0 && result.bytesTransferred == temporary.length()) {
            "Camera transfer length did not match the staged file for ${item.name}."
        }
        listOfNotNull(item.sizeBytes, result.item.sizeBytes).forEach { expected ->
            check(expected == temporary.length()) { "Camera changed the reported size of ${item.name}." }
        }
        check(temporary.renameTo(destination)) { "Android could not commit the staged copy of ${item.name}." }
        val contentUri = contentUri(destination)
        val checksum = CameraImportSourceChecksumV1(
            algorithm = CameraImportChecksumAlgorithm.SHA_256,
            value = requireNotNull(checksumBytes).toHex(),
            scope = CameraImportChecksumScope.FULL_ORIGINAL,
        )
        val descriptor = item.toImportDescriptor(
            sessionId = sessionId,
            mediaId = mediaId,
            camera = camera,
            opaqueCameraId = cameraId,
            opaqueStorageId = storageId,
            providerVersion = providerVersion,
            byteLength = destination.length(),
            checksum = checksum,
        )
        return StagedItem(
            sourceId = item.id,
            contentUri = contentUri,
            handoffItem = CameraImportAndroidHandoffItemV1(
                descriptor = descriptor,
                representations = listOf(
                    CameraImportPlatformRepresentationV1(
                        representation = CameraImportRepresentation.ORIGINAL,
                        contentUri = contentUri.toString(),
                    ),
                ),
            ),
        )
    }

    private suspend fun commitSession(
        directory: File,
        sessionId: String,
        providerVersion: String,
        staged: List<StagedItem>,
        companionIds: Set<String> = emptySet(),
    ): CameraImportHandoffSession {
        currentCoroutineContext().ensureActive()
        val items = staged.map(StagedItem::handoffItem)
        // Both must be unique in the original selection AND present in this exact handoff.
        val pairs = staged.groupBy { it.handoffItem.descriptor.captureGroupHint }.filter { (key, group) ->
            key != null && group.size == 2 && group.all { it.sourceId in companionIds } &&
                group.map { it.handoffItem.descriptor.mediaKind }.toSet() ==
                setOf(CameraImportMediaKind.RAW, CameraImportMediaKind.JPEG)
        }
        val manifest = CameraImportAndroidHandoffManifestV1(
            handoffVersion = CAMERA_IMPORT_ANDROID_HANDOFF_VERSION,
            contractVersion = CAMERA_IMPORT_CONTRACT_VERSION,
            providerId = OPEN_EOS_CAMERA_IMPORT_PROVIDER_ID,
            providerVersion = providerVersion,
            sessionId = sessionId,
            items = items.map { item ->
                val descriptor = item.descriptor
                if (descriptor.captureGroupHint in pairs) item
                else item.copy(descriptor = descriptor.copy(captureGroupHint = null, captureCorrelationId = null))
            },
        )
        val encoded = CameraImportJsonCodecV1.encodeAndroidHandoffManifest(manifest).toByteArray()
        require(encoded.size <= CAMERA_IMPORT_MAX_MANIFEST_BYTES) { "The selected manifest is too large." }
        currentCoroutineContext().ensureActive()
        val manifestFile = File(directory, MANIFEST_FILENAME)
        writeAtomically(manifestFile, encoded)
        val originals = manifest.originalEvidence()
        return CameraImportHandoffSession(
            sessionId = sessionId,
            manifestSha256 = MessageDigest.getInstance("SHA-256").digest(encoded).toHex(),
            manifestUri = contentUri(manifestFile),
            representationUris = staged.map(StagedItem::contentUri),
            mediaIds = originals.keys,
            expectedOriginals = originals,
            itemCount = staged.size,
            singleFilename = items.singleOrNull()?.descriptor?.filename,
        )
    }

    private fun contentUri(file: File): Uri = FileProvider.getUriForFile(context, authority, file)

    /** Rebuild only the receipt checks, never an Intent, URI grant or download request. */
    fun restoreEvidence(key: CameraImportReturnKey): Map<String, CameraImportOriginalEvidence> {
        val directory = stagingDirectory(key.sessionId)
        val file = File(directory, MANIFEST_FILENAME)
        require(file.canonicalFile == file && file.isFile)
        require(System.currentTimeMillis() - file.lastModified() in 0 until SESSION_MAX_AGE_MILLIS)
        val size = file.length()
        require(size in 1..CAMERA_IMPORT_MAX_MANIFEST_BYTES.toLong())
        val bytes = ByteArray(size.toInt())
        file.inputStream().buffered().use { input ->
            java.io.DataInputStream(input).readFully(bytes)
            require(input.read() == -1)
        }
        require(MessageDigest.getInstance("SHA-256").digest(bytes).toHex() == key.manifestSha256)
        val manifest = CameraImportJsonCodecV1.decodeAndroidHandoffManifest(bytes.decodeToString(throwOnInvalidSequence = true))
        require(manifest.providerId == OPEN_EOS_CAMERA_IMPORT_PROVIDER_ID && manifest.sessionId == key.sessionId)
        return manifest.originalEvidence()
    }

    private fun CameraImportAndroidHandoffManifestV1.originalEvidence() = items.associate { item ->
        val descriptor = item.descriptor
        val checksum = requireNotNull(descriptor.sourceChecksum)
        require(checksum.algorithm == CameraImportChecksumAlgorithm.SHA_256 &&
            checksum.scope == CameraImportChecksumScope.FULL_ORIGINAL)
        descriptor.mediaId to CameraImportOriginalEvidence(requireNotNull(descriptor.byteLength), checksum.value)
    }

    private fun stagingDirectory(sessionId: String): File {
        val directory = File(root, sessionId).canonicalFile
        check(directory.name == sessionId && directory.parentFile == root.canonicalFile) {
            "Camera Import session escaped its staging root."
        }
        return directory
    }

    private fun sourceCameraId(camera: CameraInfo): String {
        val preferences = context.getSharedPreferences(IDENTITY_PREFERENCES, Context.MODE_PRIVATE)
        val salt = preferences.getString(IDENTITY_SALT_KEY, null) ?: UUID.randomUUID().toString().also { generated ->
            check(preferences.edit().putString(IDENTITY_SALT_KEY, generated).commit()) {
                "Android could not persist the Camera Import identity salt."
            }
        }
        val source = camera.serial.takeUnless { it.isBlank() || it.equals("unknown", ignoreCase = true) }
            ?: "${camera.manufacturer.orEmpty()}|${camera.model}|${camera.api}"
        return "camera-${sha256("$salt|$source").take(32)}"
    }

    private fun writeAtomically(destination: File, bytes: ByteArray) {
        val temporary = File(destination.parentFile, "${destination.name}.partial")
        FileOutputStream(temporary).use { output ->
            output.write(bytes)
            output.flush()
            output.fd.sync()
        }
        check(temporary.renameTo(destination)) { "Android could not commit the Camera Import manifest." }
    }

    private data class StagedItem(
        val handoffItem: CameraImportAndroidHandoffItemV1,
        val contentUri: Uri,
        val sourceId: String,
    )

    companion object {
        private const val ROOT_DIRECTORY = "camera-import"
        private const val MANIFEST_FILENAME = "manifest.json"
        private const val IDENTITY_PREFERENCES = "camera_import_identity"
        private const val IDENTITY_SALT_KEY = "installation_salt"
        private const val SESSION_MAX_AGE_MILLIS = 24L * 60L * 60L * 1_000L
    }
}

internal fun readCameraImportReceiptBatch(
    context: Context,
    receiptUri: Uri,
    sessionId: String,
    expectedOriginals: Map<String, CameraImportOriginalEvidence>,
): CameraImportReceiptSummary {
    require(receiptUri.scheme == "content") { "Serein returned a non-content receipt URI." }
    val bytes = context.contentResolver.openInputStream(receiptUri)?.use { input ->
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            output.write(buffer, 0, count)
            require(output.size() <= MAX_RECEIPT_BYTES) { "Serein receipt is too large." }
        }
        output.toByteArray()
    } ?: error("Android could not open the Serein receipt.")
    val batch: CameraImportReceiptBatchV1 = CameraImportJsonCodecV1.decodeReceiptBatch(bytes.decodeToString(throwOnInvalidSequence = true))
    require(batch.providerId == OPEN_EOS_CAMERA_IMPORT_PROVIDER_ID) { "Serein returned an unexpected provider." }
    require(batch.sessionId == sessionId) { "Serein returned a receipt for another session." }
    require(batch.receipts.mapTo(hashSetOf()) { it.mediaId } == expectedOriginals.keys) {
        "Serein receipt does not cover every selected item."
    }
    batch.receipts.forEach { receipt ->
        if (receipt.outcome in setOf(CameraImportOutcome.IMPORTED, CameraImportOutcome.DUPLICATE)) {
            val expected = requireNotNull(expectedOriginals[receipt.mediaId]) {
                "Serein returned evidence for an unknown original."
            }
            require(receipt.byteLength == expected.byteLength) {
                "Serein receipt length does not match the staged original."
            }
            require(receipt.blobSha256.equals(expected.sha256, ignoreCase = true)) {
                "Serein receipt checksum does not match the staged original."
            }
        }
    }
    val failedIds = batch.receipts.filter { it.outcome == CameraImportOutcome.FAILED }.mapTo(hashSetOf()) { it.mediaId }
    return CameraImportReceiptSummary(
        imported = batch.receipts.count { it.outcome == CameraImportOutcome.IMPORTED },
        duplicates = batch.receipts.count { it.outcome == CameraImportOutcome.DUPLICATE },
        failed = failedIds.size,
        cancelled = batch.receipts.count { it.outcome == CameraImportOutcome.CANCELLED },
        failedPositions = expectedOriginals.keys.withIndex().filter { it.value in failedIds }.mapTo(linkedSetOf()) { it.index },
    )
}

/** Do not infer a shared card from a display name, a bridge label or a missing folder. */
internal fun CameraMediaItem.opaqueStorageId(cameraId: String): String {
    val scope = storageScope?.let { "storage:$it" } ?: folder?.let { "folder:${it.id}" } ?: "item:$id"
    return "storage-${sha256("$cameraId|$scope").take(32)}"
}

/** Only a candidate within this selection. It is never an identity or a duplicate check. */
internal fun CameraMediaItem.companionKey(): String? {
    val storage = storageScope?.takeIf(String::isNotBlank) ?: return null
    val directory = folder?.id?.takeIf(String::isNotBlank) ?: return null
    val filename = name.substringAfterLast('/').substringAfterLast('\\').lowercase()
    if (filename.substringAfterLast('.', "") !in setOf("jpg", "jpeg", "cr2", "cr3")) return null
    val stem = filename.substringBeforeLast('.').takeIf(String::isNotBlank) ?: return null
    val time = when (val date = parseMediaCaptureDate(captureTime)) {
        is MediaCaptureDate.OffsetInstant -> date.value.toString()
        is MediaCaptureDate.Floating -> date.value.toString()
        else -> return null
    }
    return listOf(storage, directory, time, stem).joinToString("") { "${it.length}:$it" }
}

internal fun CameraMediaItem.toImportDescriptor(
    sessionId: String,
    mediaId: String,
    camera: CameraInfo,
    opaqueCameraId: String,
    opaqueStorageId: String,
    providerVersion: String,
    byteLength: Long,
    checksum: CameraImportSourceChecksumV1,
): CameraImportMediaDescriptorV1 {
    val extension = name.substringAfterLast('.', "").lowercase()
    val kind = when {
        extension in setOf("cr2", "cr3") -> CameraImportMediaKind.RAW
        extension in setOf("jpg", "jpeg") -> CameraImportMediaKind.JPEG
        extension in setOf("heif", "heic", "hif") -> CameraImportMediaKind.HEIF
        isVideoMedia -> CameraImportMediaKind.VIDEO
        extension in setOf("xmp", "thm", "ctg") -> CameraImportMediaKind.SIDECAR
        else -> CameraImportMediaKind.OTHER
    }
    val role = when (kind) {
        CameraImportMediaKind.RAW -> CameraImportCompanionRole.RAW
        CameraImportMediaKind.JPEG -> CameraImportCompanionRole.JPEG
        CameraImportMediaKind.HEIF -> CameraImportCompanionRole.HEIF
        CameraImportMediaKind.VIDEO -> CameraImportCompanionRole.VIDEO
        CameraImportMediaKind.SIDECAR -> CameraImportCompanionRole.SIDECAR
        CameraImportMediaKind.OTHER -> CameraImportCompanionRole.PRIMARY
    }
    val filename = name.substringAfterLast('/').substringAfterLast('\\').ifBlank { "camera-media" }
    val groupId = companionKey()?.let { sha256("$sessionId|$opaqueCameraId|$opaqueStorageId|$it").take(32) }
    return CameraImportMediaDescriptorV1(
        contractVersion = CAMERA_IMPORT_CONTRACT_VERSION,
        providerId = OPEN_EOS_CAMERA_IMPORT_PROVIDER_ID,
        providerVersion = providerVersion,
        sessionId = sessionId,
        mediaId = mediaId,
        captureCorrelationId = groupId?.let { "capture-$it" },
        capturedAt = (parseMediaCaptureDate(captureTime) as? MediaCaptureDate.OffsetInstant)?.value?.toString(),
        filename = filename,
        mediaKind = kind,
        mimeType = contentType?.substringBefore(';')?.trim()?.takeIf(String::isNotEmpty) ?: mimeTypeFor(extension),
        byteLength = byteLength,
        sourceChecksum = checksum,
        sourceRevision = "revision-${sha256("$opaqueStorageId|$id|$byteLength|${checksum.value}").take(32)}",
        cameraId = opaqueCameraId,
        cameraModel = camera.model.ifBlank { "Canon EOS Camera" },
        storageId = opaqueStorageId,
        storageLabel = null,
        width = widthPixels,
        height = heightPixels,
        orientation = when (rotationDegrees) {
            0 -> 1
            90 -> 6
            180 -> 3
            270 -> 8
            else -> null
        },
        captureGroupHint = groupId?.let { "group-$it" },
        companionRole = role,
        availableRepresentations = listOf(CameraImportRepresentation.ORIGINAL),
        rangeSupported = true,
        resumeSupported = false,
        cancelSupported = false,
    )
}

private fun mimeTypeFor(extension: String): String? = when (extension) {
    "cr3" -> "image/x-canon-cr3"
    "cr2" -> "image/x-canon-cr2"
    "jpg", "jpeg" -> "image/jpeg"
    "heif", "heic", "hif" -> "image/heif"
    "mp4" -> "video/mp4"
    "mov" -> "video/quicktime"
    "xmp" -> "application/rdf+xml"
    else -> null
}

private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray())
    .toHex()

private fun ByteArray.toHex(): String = joinToString("") { byte ->
    (byte.toInt() and 0xff).toString(16).padStart(2, '0')
}

private const val MAX_RECEIPT_BYTES = 5 * 1024 * 1024
private const val CAMERA_IMPORT_AVAILABILITY_URI = "content://dev.openeos.control.camera_import/probe"
