package dev.openeos.control.ui

import android.content.Intent
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.openeos.control.data.CameraInfo
import dev.openeos.control.data.CameraMediaDownloadResult
import dev.openeos.control.data.CameraMediaFolder
import dev.openeos.control.data.CameraMediaItem
import dev.openeos.control.data.CameraMediaTransferProgress
import dev.openeos.control.importing.CAMERA_IMPORT_ANDROID_HANDOFF_VERSION
import dev.openeos.control.importing.CAMERA_IMPORT_CONTRACT_VERSION
import dev.openeos.control.importing.CameraImportAndroidIntentV1
import dev.openeos.control.importing.CameraImportJsonCodecV1
import dev.openeos.control.importing.CameraImportOutcome
import dev.openeos.control.importing.CameraImportReceiptBatchV1
import dev.openeos.control.importing.CameraImportReceiptV1
import dev.openeos.control.importing.OPEN_EOS_CAMERA_IMPORT_PROVIDER_ID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest

@RunWith(AndroidJUnit4::class)
class CameraImportHandoffInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun stagedOriginalUsesStrictManifestAndReadOnlyIntentGrant() = runBlocking {
        val bytes = "synthetic-camera-original".toByteArray()
        val item = CameraMediaItem(
            id = "synthetic-media-0001",
            name = "DEMO0001.CR3",
            kind = "raw",
            sizeBytes = bytes.size.toLong(),
            captureTime = "2026-08-21T12:34:56+08:00",
            contentType = "image/x-canon-cr3",
        )
        val storage = CameraImportHandoffStorage(context)
        val session = storage.prepare(
            items = listOf(item),
            camera = CameraInfo(true, "Canon EOS R6 Mark III", "PRIVATE-SERIAL", "ccapi"),
            providerVersion = "0.5.0",
            onItem = { _, _, _ -> },
            onProgress = {},
        ) { media, output, progress ->
            output.write(bytes)
            progress(CameraMediaTransferProgress(bytes.size.toLong(), bytes.size.toLong()))
            CameraMediaDownloadResult(media, bytes.size.toLong(), media.contentType)
        }

        try {
            val manifestText = context.contentResolver.openInputStream(session.manifestUri)
                ?.bufferedReader()
                ?.use { it.readText() }
                ?: error("Manifest was not readable")
            val manifest = CameraImportJsonCodecV1.decodeAndroidHandoffManifest(manifestText)
            assertEquals(session.sessionId, manifest.sessionId)
            assertEquals(session.mediaIds.single(), manifest.items.single().descriptor.mediaId)
            assertTrue(manifest.items.single().descriptor.sourceChecksum?.supportsExactDuplicate == true)
            val originalUri = session.representationUris.single()
            assertFalse(originalUri.toString().contains(item.name))
            assertArrayEquals(bytes, context.contentResolver.openInputStream(originalUri)?.use { it.readBytes() })

            val secondSession = storage.prepare(
                items = listOf(item),
                camera = CameraInfo(true, "Canon EOS R6 Mark III", "PRIVATE-SERIAL", "ccapi"),
                providerVersion = "0.5.0",
                onItem = { _, _, _ -> },
                onProgress = {},
            ) { media, output, _ ->
                output.write(bytes)
                CameraMediaDownloadResult(media, bytes.size.toLong(), media.contentType)
            }
            try {
                val secondManifest = context.contentResolver.openInputStream(secondSession.manifestUri)
                    ?.bufferedReader()
                    ?.use { CameraImportJsonCodecV1.decodeAndroidHandoffManifest(it.readText()) }
                    ?: error("Second manifest was not readable")
                assertEquals(
                    manifest.items.single().descriptor.cameraId,
                    secondManifest.items.single().descriptor.cameraId,
                )
                assertEquals(
                    manifest.items.single().descriptor.mediaId,
                    secondManifest.items.single().descriptor.mediaId,
                )
                assertFalse(secondManifest.toString().contains("PRIVATE-SERIAL"))
            } finally {
                storage.cleanup(secondSession.sessionId)
            }

            val intent = SereinImportIntents.create(session)
            assertEquals(CameraImportAndroidIntentV1.ACTION, intent.action)
            assertEquals(CameraImportAndroidIntentV1.OPEN_NEGATIVE_PACKAGE, intent.`package`)
            assertEquals(CameraImportAndroidIntentV1.MIME_TYPE, intent.type)
            assertEquals(session.manifestUri, intent.data)
            assertEquals(2, intent.clipData?.itemCount)
            assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
            assertFalse(intent.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION != 0)

            val availabilityProbe = SereinImportIntents.availabilityProbe()
            assertEquals(CameraImportAndroidIntentV1.ACTION, availabilityProbe.action)
            assertEquals(CameraImportAndroidIntentV1.OPEN_NEGATIVE_PACKAGE, availabilityProbe.`package`)
            assertEquals(CameraImportAndroidIntentV1.MIME_TYPE, availabilityProbe.type)
            assertEquals("content", availabilityProbe.data?.scheme)
        } finally {
            storage.cleanup(session.sessionId)
        }
    }

    @Test
    fun manifestRequiresTheUniqueOriginalPairAndBothCurrentMembers(): Unit = runBlocking {
        val storage = CameraImportHandoffStorage(context)
        val receiver = requireNotNull(parseImportProfile("formats=jpeg,cr3;maxItems=2"))
        fun photo(extension: String) = ImportPhoto(CameraMediaItem(
            "source-$extension", "DEMO.$extension", "image", sizeBytes = 1,
            folder = CameraMediaFolder("folder-1", "card1/DCIM"), storageScope = "ccapi:card1",
            captureTime = "2026-08-21T12:34:56Z",
        ))
        suspend fun hints(plan: CameraImportPlan): List<Pair<String?, String?>> {
            val session = storage.prepare(
                items = plan.current.map { it.item }, companionIds = plan.companionIds,
                camera = CameraInfo(true, "Test camera", "unknown", "ccapi"), providerVersion = "0.5.0",
                onItem = { _, _, _ -> }, onProgress = {},
            ) { item, output, _ ->
                output.write(1)
                CameraMediaDownloadResult(item, 1L, item.contentType)
            }
            return try {
                val json = requireNotNull(context.contentResolver.openInputStream(session.manifestUri))
                    .bufferedReader().use { it.readText() }
                CameraImportJsonCodecV1.decodeAndroidHandoffManifest(json).items.map {
                    it.descriptor.captureGroupHint to it.descriptor.captureCorrelationId
                }
            } finally {
                storage.cleanup(session.sessionId)
            }
        }
        val pair = listOf(photo("CR3"), photo("JPG"))
        val unique = planCameraImport(pair, receiver, 1L)
        val grouped = hints(unique)
        assertEquals(2, grouped.size)
        assertEquals(grouped.first(), grouped.last())
        assertTrue(grouped.first().first != null && grouped.first().second != null)
        val retry = requireNotNull(unique.after(CameraImportReceiptSummary(1, 0, 1, 0, setOf(1))))
        assertEquals(listOf(null to null), hints(retry))
        val ambiguous = planCameraImport(pair + photo("JPEG"), receiver, 1L)
        assertEquals(listOf(null to null, null to null), hints(ambiguous))
    }

    @Test
    fun receiptMustCoverTheExactHandoffSession(): Unit = runBlocking {
        val storage = CameraImportHandoffStorage(context)
        val bytes = byteArrayOf(1, 2, 3)
        val item = CameraMediaItem("synthetic-media-0002", "DEMO0002.JPG", "image", bytes.size.toLong())
        val session = storage.prepare(
            items = listOf(item),
            camera = CameraInfo(true, "Canon EOS Camera", "PRIVATE-SERIAL", "ccapi"),
            providerVersion = "0.5.0",
            onItem = { _, _, _ -> },
            onProgress = {},
        ) { media, output, _ ->
            output.write(bytes)
            CameraMediaDownloadResult(media, bytes.size.toLong(), "image/jpeg")
        }
        try {
            val receipt = CameraImportReceiptV1(
                contractVersion = CAMERA_IMPORT_CONTRACT_VERSION,
                importId = "import-demo-0002",
                providerId = OPEN_EOS_CAMERA_IMPORT_PROVIDER_ID,
                sessionId = session.sessionId,
                mediaId = session.mediaIds.single(),
                outcome = CameraImportOutcome.IMPORTED,
                assetId = "asset-demo-0002",
                blobSha256 = MessageDigest.getInstance("SHA-256").digest(bytes).toHex(),
                byteLength = bytes.size.toLong(),
                captureGroupId = "group-demo-0002",
                preservedRepresentationIds = listOf("blob-demo-original-0002"),
                safeErrorCode = null,
                completedAt = "2026-08-21T12:35:12+08:00",
            )
            val batch = CameraImportReceiptBatchV1(
                handoffVersion = CAMERA_IMPORT_ANDROID_HANDOFF_VERSION,
                contractVersion = CAMERA_IMPORT_CONTRACT_VERSION,
                providerId = OPEN_EOS_CAMERA_IMPORT_PROVIDER_ID,
                sessionId = session.sessionId,
                receipts = listOf(receipt),
            )
            val receiptFile = File(context.cacheDir, "camera-import/${session.sessionId}/receipt.json")
            receiptFile.writeText(
                CameraImportJsonCodecV1.encodeReceiptBatch(
                    batch.copy(receipts = listOf(receipt.copy(blobSha256 = "b".repeat(64)))),
                ),
            )
            val receiptUri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.camera_import",
                receiptFile,
            )
            assertThrows(IllegalArgumentException::class.java) {
                readCameraImportReceiptBatch(context, receiptUri, session.sessionId, session.expectedOriginals)
            }

            receiptFile.writeText(CameraImportJsonCodecV1.encodeReceiptBatch(batch))
            val restored = CameraImportHandoffStorage(context).restoreEvidence(session.returnKey)
            assertEquals(session.expectedOriginals, restored)
            val summary = readCameraImportReceiptBatch(context, receiptUri, session.sessionId, restored)
            assertEquals(1, summary.completed)
            assertEquals(0, summary.failed)

            val manifest = File(receiptFile.parentFile, "manifest.json")
            val original = manifest.readText()
            val changed = original.replace("DEMO0002.JPG", "DEMO0003.JPG")
            assertFalse(original == changed)
            manifest.writeText(changed)
            assertThrows(IllegalArgumentException::class.java) { storage.restoreEvidence(session.returnKey) }
            manifest.writeText(original)
            assertTrue(manifest.setLastModified(1_000))
            assertThrows(IllegalArgumentException::class.java) { storage.restoreEvidence(session.returnKey) }
            assertTrue(manifest.delete())
            assertThrows(IllegalArgumentException::class.java) { storage.restoreEvidence(session.returnKey) }
            assertThrows(IllegalArgumentException::class.java) { session.returnKey.copy(sessionId = "../other") }
        } finally {
            storage.cleanup(session.sessionId)
        }
    }

    private fun ByteArray.toHex(): String = joinToString("") { byte ->
        (byte.toInt() and 0xff).toString(16).padStart(2, '0')
    }
}
