package dev.openeos.control.ui

import dev.openeos.control.data.CapabilityMatrix
import dev.openeos.control.data.LensStatus
import org.junit.Assert.*
import org.junit.Test

class ReferenceAdviceTest {
    private val sample = CameraUiState().withOfflinePreview()
    private val camera = requireNotNull(sample.status).copy(lens = LensStatus(true, "Example lens"))
    private val capabilities = requireNotNull(sample.capabilities)
    private val info = ReferenceInfo(iso = 430, seconds = 0.004, aperture = 2.8, autoWhiteBalance = false)

    @Test fun sharingDoesNotCoverTheShutterStopButtonOrReview() {
        assertTrue(CameraUiState().canPresentPhotographyShare())
        assertTrue(sample.canPresentPhotographyShare())
        listOf(
            sample.copy(status = camera.copy(recording = true)),
            sample.copy(autofocusHoldState = AutofocusHoldState.HOLDING),
            sample.copy(pendingOperations = setOf(CameraOperation.CAPTURE)),
            sample.copy(activeSettingPicker = SettingPicker.ISO),
            sample.copy(uiMode = UiMode.MEDIA),
            sample.copy(liveViewStopUnconfirmed = true),
            sample.copy(foregroundImportOwnerActive = true),
        ).forEach { assertFalse(it.canPresentPhotographyShare()) }
    }

    @Test fun usesOnlyReportedChoicesAndDoesNotGuessManualWhiteBalance() {
        val rows = referenceAdvice(info, camera, capabilities)
        assertEquals(listOf("400", "1/250", null, null), rows.map { it.option })
        assertEquals(listOf(ReferenceMatch.NEARBY, ReferenceMatch.SELECTABLE, ReferenceMatch.SAME, ReferenceMatch.MANUAL),
            rows.map { it.match })
        assertEquals("1/250", rows[1].target)
    }

    @Test fun staleChoicesOrDifferentLensesAreNotActionable() {
        assertTrue(referenceAdvice(info, null, capabilities).all { it.option == null })
        assertTrue(referenceAdvice(info, camera, capabilities.copy(matrix = CapabilityMatrix())).all { it.option == null })
        val row = referenceAdvice(info.copy(aperture = 4.0, lens = "Other"), camera, capabilities)[2]
        assertEquals(ReferenceMatch.DIFFERENT_LENS, row.match)
        assertNull(row.option)
        val missing = referenceAdvice(info.copy(aperture = 4.0), camera, capabilities)[2]
        assertEquals(ReferenceMatch.NO_FOCAL, missing.match)
        assertNull(missing.option)
        val known = referenceAdvice(info.copy(aperture = 4.0, focalLengthMm = 35.0), camera, capabilities)[2]
        assertEquals("4.0", known.option)
        assertTrue(referenceAdvice(ReferenceInfo(), camera, capabilities).isEmpty())
    }
}
