package dev.openeos.control.ui

import dev.openeos.control.data.CameraMediaFolder
import dev.openeos.control.data.CameraMediaItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraImportPlanTest {
    private val receiver = requireNotNull(parseImportProfile("formats=jpeg,cr3;editable=jpeg;maxItems=2"))

    @Test fun aPairStaysTogetherAtTheLimitEvenWhenListingOrderSeparatesCompanions() {
        val a = photo("A.JPG")
        val b = photo("B.CR3")
        val c = photo("B.JPG")
        val d = photo("D.JPG")
        val pair = planCameraImport(listOf(b, c), receiver, 1L)
        assertEquals(listOf(listOf(b, c)), pair.batches)
        val plan = planCameraImport(listOf(a, b, d, c), receiver, 1L)
        assertEquals(listOf(listOf(a), listOf(b, c), listOf(d)), plan.batches)
        assertTrue(plan.requiresReview)
        val smaller = planCameraImport(listOf(a, b, c), receiver.copy(batchLimit = 1), 1L)
        assertEquals(listOf(listOf(a)), smaller.batches)
        assertEquals(listOf(b, c), smaller.excluded)
    }

    @Test fun unadvertisedLimitsDoNotImplyEditSupportAndInvalidProfilesFailClosed() {
        val legacy = requireNotNull(parseImportProfile(null))
        assertFalse(legacy.declared)
        assertTrue(legacy.editable.isEmpty())
        assertTrue(planCameraImport(listOf(photo("A.CR3")), legacy, 1L).requiresReview)
        for (bad in listOf("formats=jpeg;maxItems=0", "formats=jpeg;editable=cr3;maxItems=1",
            "formats=jpeg;maxItems=2;maxItems=3", "formats=jpeg;maxItems=3;maxBytes=-1", "bogus")) {
            assertNull(parseImportProfile(bad))
        }
        val capped = requireNotNull(parseImportProfile("formats=jpeg;maxItems=9000;maxBytes=6"))
        assertEquals(IMPORT_GRANT_LIMIT, capped.batchLimit)
        val a = photo("A.JPG")
        val b = photo("B.JPG")
        val rejected = listOf(photo("C.MP4"), photo("D.JPG", null), photo("E.JPG", 7L), photo("F.HEIF"))
        val plan = planCameraImport(listOf(a, b) + rejected, capped, 1L)
        assertEquals(listOf(listOf(a), listOf(b)), plan.batches)
        assertEquals(rejected, plan.excluded)
    }

    @Test fun retryOnlyConfirmedFailuresAndNeverAdvanceOnMissingOrCancelledResults() {
        val originals = listOf(photo("A.JPG"), photo("B.JPG"), photo("C.JPG"))
        val plan = planCameraImport(originals, receiver, 1L)
        assertEquals(listOf(2, 1), plan.batches.map { it.size })
        assertNull(plan.after(null))
        assertNull(plan.after(CameraImportReceiptSummary(1, 0, 0, 1)))
        assertNull(plan.after(CameraImportReceiptSummary(1, 0, 1, 0)))
        val review = CameraImportReview()
        review.submitted(8, plan)
        val result = CameraImportHandoffResult(8, CameraImportHandoffOrigin.CAMERA,
            CameraImportHandoffOutcome(summary = CameraImportReceiptSummary(0, 1, 1, 0, setOf(1))), false)
        review.finished(result.copy(token = 9))
        review.finished(result.copy(cleanupUnconfirmed = true))
        assertNull(review.state.value)
        review.finished(result)
        val retry = requireNotNull(review.state.value)
        assertSame(originals[1], retry.current.single())
        val next = requireNotNull(retry.after(CameraImportReceiptSummary(1, 0, 0, 0)))
        assertSame(originals[2], next.current.single())
        assertNull(next.after(CameraImportReceiptSummary(0, 1, 0, 0)))
        review.retireCamera()
        assertNull(review.state.value)
    }

    @Test fun savedHandlesAreBoundToOneSessionPublicationAndExactSource() {
        val index = SessionOriginals()
        val a = photo("A.JPG").item
        val b = photo("B.JPG").item
        val local = PublishedGalleryOriginal("content://test/original", 4, "a".repeat(64), "image/jpeg")
        index.remember(0, a, local, true)
        fun matches(item: CameraMediaItem) = index.candidates(0, listOf(item)).isNotEmpty()
        assertTrue(matches(a))
        assertFalse(matches(a.copy(captureTime = null)))
        assertFalse(matches(a.copy(storageScope = "second")))
        assertFalse(matches(a.copy(sizeBytes = 5L)))
        index.remember(0, b, local, false)
        assertFalse(matches(a))
        assertTrue(matches(b))
        index.reset(1)
        index.remember(0, a, local, true)
        assertTrue(index.candidates(1, listOf(a, b)).isEmpty())
    }

    private fun photo(name: String, size: Long? = 4L) = ImportPhoto(CameraMediaItem(
        name, name, if (name.endsWith("MP4")) "video" else "image", sizeBytes = size,
        captureTime = "2026-01-01T00:00:00Z", folder = CameraMediaFolder("one", "one"),
    ))
}
