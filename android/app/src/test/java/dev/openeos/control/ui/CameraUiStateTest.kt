package dev.openeos.control.ui

import dev.openeos.control.data.CameraMediaItem
import dev.openeos.control.data.CameraSettingControl
import dev.openeos.control.data.CameraSettingInputKind
import dev.openeos.control.data.CameraStatus
import dev.openeos.control.data.ExposureState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraUiStateTest {
    @Test fun uncertainPreviousConnectionBlocksConnectAndCannotBeDismissedIntoPermission() {
        val state = CameraUiState(connectionRetirementUnconfirmed = true)
        assertTrue(state.isBusy(CameraOperation.CONNECT))
        assertTrue(state.isBusy(CameraOperation.BRIDGE))
        assertFalse(state.isBusy(CameraOperation.USB))
        assertTrue(state.dismissVisibleCameraMessage().connectionRetirementUnconfirmed)
        assertTrue(state.copy(error = "synthetic current error").dismissVisibleCameraMessage().connectionRetirementUnconfirmed)
    }

    @Test fun teardownPendingKeepsExplicitRetryAvailableWithoutClaimingItAlreadyFinished() {
        val state = CameraUiState(connectionTeardownPending = true)
        assertFalse(state.connected)
        assertFalse(state.isBusy(CameraOperation.CONNECT))
        assertTrue(state.connectionTeardownPending)
        assertTrue(state.isBusy(CameraOperation.BRIDGE))
    }

    @Test fun captureAndRecordingAdmissionAreMutuallyExclusiveButReleaseStaysAvailable() {
        val state = CameraUiState().withOfflinePreview()
        assertTrue(state.copy(pendingOperations = setOf(CameraOperation.RECORDING)).isBusy(CameraOperation.CAPTURE))
        assertTrue(state.copy(pendingOperations = setOf(CameraOperation.CAPTURE)).isBusy(CameraOperation.RECORDING))
        assertFalse(state.copy(pendingOperations = setOf(CameraOperation.RECORDING)).isBusy(CameraOperation.SHUTTER_RELEASE))
        val owned = state.copy(captureMode = CaptureMode.PHOTO, capabilities = null,
            status = state.status!!.copy(connected = false),
            recordingReceipt = dev.openeos.control.data.RecordingReceipt(
                dev.openeos.control.data.RecordingCommand.START, dev.openeos.control.data.RecordingResponseEvidence.RESPONSE_RECEIVED,
                dev.openeos.control.data.RecordingObservation(true, 1, dev.openeos.control.data.RecordingObservationSource.SIMULATOR_STATUS)))
        assertTrue(owned.recordingStopAvailable)
        assertTrue(owned.isBusy(CameraOperation.CAPTURE))
        assertFalse(owned.isBusy(CameraOperation.RECORDING))
        assertFalse(owned.copy(pendingOperations = setOf(CameraOperation.CAPTURE)).isBusy(CameraOperation.RECORDING))
    }

    @Test fun bridgeThumbnailDemandResumesOnlyAfterSuccessfulCompletion() {
        for (status in MediaLibraryLoadStatus.entries) {
            val state = CameraUiState(transport = dev.openeos.control.data.CameraTransport.DESKTOP_BRIDGE,
                mediaLibraryLoadStatus = status)
            assertEquals(status != MediaLibraryLoadStatus.COMPLETE, state.mediaListingDefersThumbnails)
            assertTrue(state.copy(mediaLibraryLoading = true).mediaListingDefersThumbnails)
            assertFalse(state.copy(transport = dev.openeos.control.data.CameraTransport.CCAPI_NETWORK,
                mediaLibraryLoading = true).mediaListingDefersThumbnails)
        }
    }

    @Test fun pendingRecordingBlocksPhotoAndPreservesStopDuringForegroundImport() {
        for (command in dev.openeos.control.data.RecordingCommand.entries) for (unconfirmed in listOf(false, true)) {
            val state = CameraUiState().withOfflinePreview().copy(
                pendingRecordingCommand = command,
                recordingCommandUnconfirmed = unconfirmed,
                pendingOperations = setOf(CameraOperation.MEDIA),
                foregroundJpegImport = ForegroundJpegImportStatus(phase = ForegroundImportPhase.SAVING),
            )
            assertTrue(state.recordingStopAvailable)
            assertFalse(captureModeSwitchEnabled(state))
            assertTrue(state.isBusy(CameraOperation.CAPTURE))
            assertTrue(state.isBusy(CameraOperation.SETTING))
            assertFalse(state.isBusy(CameraOperation.RECORDING))
            assertFalse(state.isBusy(CameraOperation.STATUS))
            assertFalse(state.foregroundImportCameraIdle())
            assertEquals(state, state.dismissVisibleCameraMessage())
        }
    }

    @Test fun previousCameraRecordingWarningDoesNotCreateStopResponsibilityInNewSession() {
        val state = CameraUiState().withOfflinePreview().copy(recordingDisconnectWarning = true)
        assertFalse(state.recordingStopAvailable)
        assertFalse(state.recordingCommandUnconfirmed)
        assertNull(state.pendingRecordingCommand)
        assertFalse(state.dismissVisibleCameraMessage().recordingDisconnectWarning)
    }

    @Test fun boundedFocusBlocksConflictingCommandsButNotReadOnlyStatus() {
        val state = CameraUiState().withOfflinePreview().copy(pendingOperations = setOf(CameraOperation.FOCUS))
        for (operation in HELD_AF_INTERLOCK_OPERATIONS) {
            assertTrue(state.isBusy(operation))
            assertTrue(state.copy(pendingOperations = setOf(operation)).isBusy(CameraOperation.FOCUS))
        }
        assertFalse(state.isBusy(CameraOperation.STATUS))
        assertFalse(state.canChangeShutterAutofocus())
        assertFalse(captureModeSwitchEnabled(state))
    }

    @Test fun shutterAutofocusRequiresPhotoCapabilityAndIdleState() {
        val ready = CameraUiState().withOfflinePreview()
        assertTrue(ready.shutterAutofocus)
        assertTrue(ready.showShutterAutofocus())
        assertTrue(ready.canChangeShutterAutofocus())
        assertFalse(CameraUiState().showShutterAutofocus())
        assertFalse(ready.copy(captureMode = CaptureMode.VIDEO).showShutterAutofocus())
        assertFalse(ready.copy(capabilities = ready.capabilities!!.copy(shutterAutofocusSupported = false)).showShutterAutofocus())
        assertFalse(ready.copy(capabilities = ready.capabilities.copy(advancedSettings = emptyList()),
            status = ready.status!!.copy(mode = "Bulb")).showShutterAutofocus())
        assertFalse(ready.copy(status = ready.status!!.copy(recording = true)).canChangeShutterAutofocus())
        for (operation in CameraOperation.entries) {
            assertFalse(ready.copy(pendingOperations = setOf(operation)).canChangeShutterAutofocus())
        }
        for (hold in AutofocusHoldState.entries.filter { it != AutofocusHoldState.IDLE }) {
            assertFalse(ready.copy(autofocusHoldState = hold).canChangeShutterAutofocus())
        }
        assertTrue(ready.copy(shutterAutofocus = false).withOfflinePreview().shutterAutofocus)
        val withdrawn = ready.copy(shutterAutofocus = false,
            capabilities = ready.capabilities.copy(shutterAutofocusSupported = false))
        assertFalse(withdrawn.shutterAutofocus)
        assertTrue(withdrawn.showShutterAutofocus())
        assertTrue(withdrawn.canChangeShutterAutofocus())
    }

    @Test
    fun operationBusyStateOnlyBlocksMatchingControl() {
        val state = CameraUiState(pendingOperations = setOf(CameraOperation.SETTING))

        assertTrue(state.busy)
        assertTrue(state.isBusy(CameraOperation.SETTING))
        assertFalse(state.isBusy(CameraOperation.CAPTURE))
        assertFalse(state.isBusy(CameraOperation.RECORDING))
    }

    @Test
    fun captureModeSwitchIsBlockedDuringRecordingBulbAndCaptureWrites() {
        val status = CameraStatus(
            connected = true,
            batteryLevel = 80,
            batteryStatus = "normal",
            recording = false,
            mode = "Manual",
            mediaAvailable = true,
            remainingMinutes = null,
            exposure = ExposureState("400", "1/50", "2.8", "Auto"),
        )
        val ready = CameraUiState(status = status)

        assertTrue(captureModeSwitchEnabled(ready))
        assertFalse(captureModeSwitchEnabled(ready.copy(status = status.copy(recording = true))))
        assertFalse(
            captureModeSwitchEnabled(
                ready.copy(status = status.copy(bulbExposureActive = true)),
            ),
        )
        assertFalse(
            captureModeSwitchEnabled(
                ready.copy(pendingOperations = setOf(CameraOperation.CAPTURE)),
            ),
        )
    }

    @Test
    fun advertisedShootingModeResolvesCaptureContextAndRestoresOnlyKnownPhotoMode() {
        val photoSetting = CameraSettingControl(
            key = "shootingmode",
            label = "Shooting mode",
            value = "Manual",
            values = listOf("P", "TV", "AV", "Manual", "Movie"),
        )
        val movieSetting = photoSetting.copy(value = "Movie")

        assertEquals(CaptureMode.PHOTO, photoSetting.currentCaptureMode())
        assertEquals("Movie", photoSetting.valueForCaptureMode(CaptureMode.VIDEO, null))
        assertEquals(CaptureMode.VIDEO, movieSetting.currentCaptureMode())
        assertEquals("Manual", movieSetting.valueForCaptureMode(CaptureMode.PHOTO, "Manual"))
        assertNull(movieSetting.valueForCaptureMode(CaptureMode.PHOTO, null))
        assertTrue("auto_exposure_mode".isShootingModeKey())
        assertEquals(CaptureMode.VIDEO, captureModeForShootingValue("movie manual exposure"))

        val movieMode = CameraSettingControl("moviemode", "Movie mode", "off", listOf("off", "on"))
        assertEquals(CaptureMode.PHOTO, movieMode.currentCaptureMode())
        assertEquals("on", movieMode.valueForCaptureMode(CaptureMode.VIDEO, null))
        assertEquals("off", movieMode.copy(value = "on").valueForCaptureMode(CaptureMode.PHOTO, null))
        assertTrue("movie_mode".isMovieModeKey())
        assertTrue("moviemode".isCaptureModeKey())
        assertTrue(settingsForMode(listOf(movieMode), CaptureMode.PHOTO).isEmpty())
    }

    @Test
    fun advancedSettingsHideSingleChoiceEvidenceButKeepUsableAloControl() {
        val singleChoice = CameraSettingControl("alomode", "ALO", "x3", listOf("x3"))
        val usable = CameraSettingControl(
            "alomode",
            "ALO",
            "Standard",
            listOf("Standard", "Low", "High", "Off"),
        )

        assertTrue(settingsForMode(listOf(singleChoice), CaptureMode.PHOTO).isEmpty())
        assertEquals(listOf(usable), settingsForMode(listOf(usable), CaptureMode.PHOTO))
        assertEquals(listOf(usable), settingsForMode(listOf(usable), CaptureMode.VIDEO))
    }

    @Test
    fun advancedSettingsKeepTextControlsWithoutFakeChoiceValues() {
        val owner = CameraSettingControl(
            key = "ownername",
            label = "Owner name",
            value = "TEST OWNER",
            values = emptyList(),
            inputKind = CameraSettingInputKind.TEXT,
            maxLength = 255,
        )

        assertEquals(listOf(owner), settingsForMode(listOf(owner), CaptureMode.PHOTO))
        assertEquals(listOf(owner), settingsForMode(listOf(owner), CaptureMode.VIDEO))
    }

    @Test
    fun sourceSpecificAudioControlsStayInVideoMode() {
        val settings = listOf(
            CameraSettingControl("soundrecordingmodeintmic", "Internal mic", "auto", listOf("auto", "manual")),
            CameraSettingControl("soundrecordinglevelintmic", "Internal mic level", "32", (0..63).map(Int::toString)),
            CameraSettingControl("windfilterintmic", "Internal wind filter", "enable", listOf("enable", "disable")),
            CameraSettingControl("attenuatoracc", "Accessory attenuator", "enable", listOf("enable", "disable")),
        )

        assertTrue(settingsForMode(settings, CaptureMode.PHOTO).isEmpty())
        assertEquals(settings, settingsForMode(settings, CaptureMode.VIDEO))
    }

    @Test fun selectionRefreshesRatingsButKeepsItsSourceAcrossPartialAndReplacedListings() {
        val selected = CameraMediaItem("same", "A.JPG", "image", sizeBytes = 4L, storageScope = "ccapi:card1")
        val enriched = selected.copy(rating = 4, protected = true, sizeBytes = null, captureTime = "2026-01-01T00:00:00Z")
        val snapshot = enriched.selectionSnapshot(selected)
        assertEquals(enriched.copy(sizeBytes = 4L), snapshot)
        assertEquals(snapshot, enriched.copy(sizeBytes = 5L, rating = 1).selectionSnapshot(snapshot))
        assertEquals(snapshot, enriched.copy(storageScope = "ccapi:card2").selectionSnapshot(snapshot))
        assertEquals(enriched, enriched.selectionSnapshot(null))
    }

    @Test fun aReusedCameraPathMustNotCarryAnOldPreviewOrThumbnailIntoTheNewPhoto() {
        val original = CameraMediaItem("path", "A.JPG", "image", sizeBytes = 4L,
            captureTime = "2026-01-01T00:00:00Z", storageScope = "ccapi:card1")
        val state = CameraUiState(mediaItems = listOf(original), mediaPreviewItem = original,
            captureReviewItem = original, photoReviewChoices = listOf(original),
            cameraImportSourceId = original.id, mediaSaveFeedback = mapOf(original.id to MediaSaveFeedback.Saved("test")),
            mediaPreviewBytes = byteArrayOf(1), mediaThumbnailLoadingIds = setOf(original.id))
        val model = CameraViewModel()
        for (changed in listOf(original.copy(sizeBytes = 5L), original.copy(storageScope = "ccapi:card2"),
            original.copy(captureTime = "2026-01-01T01:00:00Z"))) {
            val replaced = with(model) { state.withEventMediaItems(listOf(changed), preservePreview = true) }
            assertNull(replaced.mediaPreviewItem)
            assertNull(replaced.mediaPreviewBytes)
            assertNull(replaced.captureReviewItem)
            assertNull(replaced.cameraImportSourceId)
            assertTrue(replaced.mediaSaveFeedback.isEmpty())
            assertTrue(replaced.photoReviewChoices.isEmpty())
            assertTrue(replaced.mediaThumbnailLoadingIds.isEmpty())
        }
        val updated = original.copy(protected = true, rating = 3, captureTime = "2026-01-01T08:00:00+08:00")
        val refreshed = with(model) { state.withEventMediaItems(listOf(updated)) }
        assertEquals(original, refreshed.mediaPreviewItem)
        assertEquals(original, refreshed.captureReviewItem)
        assertEquals(state.mediaSaveFeedback, refreshed.mediaSaveFeedback)
        assertFalse(original.conflictsWithSource(original.copy(sizeBytes = null, captureTime = null)))
        assertEquals(setOf(original.id), refreshed.mediaThumbnailLoadingIds)
        val partialPage = with(model) { state.withEventMediaItems(emptyList(), preservePreview = true) }
        assertEquals(original, partialPage.mediaPreviewItem)
    }

    @Test
    fun eventMediaRefreshPreservesCurrentItemsAndClosesRemovedPreview() {
        val retained = CameraMediaItem("media-1", "IMG_0001.JPG", "image", previewAvailable = true)
        val removed = CameraMediaItem("media-2", "IMG_0002.JPG", "image", previewAvailable = true)
        val added = CameraMediaItem("media-3", "IMG_0003.JPG", "image", previewAvailable = true)
        val state = CameraUiState(
            mediaItems = listOf(retained, removed),
            mediaThumbnailLoadingIds = setOf("media-1", "media-2"),
            mediaPreviewItem = removed,
            mediaPreviewBytes = byteArrayOf(1, 2, 3),
            mediaPreviewLoading = true,
        )

        val refreshed = with(CameraViewModel()) {
            state.withEventMediaItems(listOf(retained, added))
        }

        assertEquals(listOf(retained, added), refreshed.mediaItems)
        assertEquals(setOf("media-1"), refreshed.mediaThumbnailLoadingIds)
        assertNull(refreshed.mediaPreviewItem)
        assertNull(refreshed.mediaPreviewBytes)
        assertFalse(refreshed.mediaPreviewLoading)
        assertNull(refreshed.mediaStreamSource)

        val preservedPreview = with(CameraViewModel()) {
            state.copy(mediaPreviewItem = retained).withEventMediaItems(listOf(retained, added))
        }
        assertEquals(retained, preservedPreview.mediaPreviewItem)
        assertTrue(preservedPreview.mediaPreviewBytes?.contentEquals(byteArrayOf(1, 2, 3)) == true)
        assertTrue(preservedPreview.mediaPreviewLoading)
    }
}
