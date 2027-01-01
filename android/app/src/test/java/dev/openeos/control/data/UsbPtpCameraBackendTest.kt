package dev.openeos.control.data

import androidx.lifecycle.viewModelScope
import dev.openeos.control.ui.AutofocusHoldState
import dev.openeos.control.ui.CameraOperation
import dev.openeos.control.ui.CameraUiState
import dev.openeos.control.ui.CameraViewModel
import dev.openeos.control.ui.CaptureReviewStatus
import dev.openeos.control.ui.FocusFeedback
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.async
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets

class UsbPtpCameraBackendTest {
    // Synthetic peer/application assumptions below exercise ownership, not physical-camera release.

    @Test fun canonBulbLostHalfPressAndFailedCleanupRetainsOriginalRelease() = runTest {
        val rejectedStages = mutableSetOf(2L)
        val transport = CanonEosScriptedTransport(
            loseNextRemotePressResponseStage = 1L,
            rejectedRemoteReleaseStages = rejectedStages,
        )
        val backend = UsbPtpCameraBackend(CameraConnection.AndroidUsbPtp("synthetic-usb-A"), PtpTransportFactory { transport })
        backend.initialize()

        val failure = runCatching { backend.startBulbExposure() }.exceptionOrNull()

        assertTrue(failure is ShutterReleaseException)
        assertTrue(failure?.suppressed?.any { it === transport.remotePressResponseFailure } == true)
        assertEquals(listOf(1L), transport.appliedRemotePressStages)
        assertEquals(listOf(
            CanonEosOperationCode.REMOTE_RELEASE_ON to listOf(1L, 0L),
            CanonEosOperationCode.REMOTE_RELEASE_OFF to listOf(2L),
            CanonEosOperationCode.REMOTE_RELEASE_OFF to listOf(1L),
        ), transport.remoteShutterCommands())
        assertEquals(listOf(1L), transport.acknowledgedRemoteReleaseStages)
        assertTrue(backend.status().shutterReleaseUnconfirmed == true)
        assertFalse(backend.status().bulbExposureActive == true)
        assertNoNewUsbPress(backend, transport)
        assertNoUsbCaptureObserved(backend)
        rejectedStages.clear()
        val retryStart = transport.sentContainers.size
        backend.retryShutterRelease()
        assertEquals(usbBulbOffOnly(), transport.sentContainers.drop(retryStart).map { it.code to it.parameters() })
        assertFalse(backend.status().shutterReleaseUnconfirmed == true)
        backend.close()
    }

    @Test fun canonBulbLostFullPressAndFailedCleanupRetainsOriginalRelease() = runTest {
        val rejectedStages = mutableSetOf(2L)
        val transport = CanonEosScriptedTransport(
            loseNextRemotePressResponseStage = 2L,
            rejectedRemoteReleaseStages = rejectedStages,
        )
        var openedOwners = 0
        val backend = UsbPtpCameraBackend(CameraConnection.AndroidUsbPtp("synthetic-usb-A"), PtpTransportFactory {
            openedOwners += 1
            transport
        })
        backend.initialize()

        val failure = runCatching { backend.startBulbExposure() }.exceptionOrNull()

        assertTrue("USB_BULB_LOST_FULL_OWNER", failure is ShutterReleaseException)
        assertRemoteReleaseFailure(failure, transport.remotePressResponseFailure)
        assertEquals(listOf(1L, 2L), transport.appliedRemotePressStages)
        assertEquals(listOf(
            CanonEosOperationCode.REMOTE_RELEASE_ON to listOf(1L, 0L),
            CanonEosOperationCode.REMOTE_RELEASE_ON to listOf(2L, 0L),
        ) + usbBulbOffOnly(), transport.remoteShutterCommands())
        assertEquals(listOf(1L), transport.acknowledgedRemoteReleaseStages)
        assertTrue(backend.status().shutterReleaseUnconfirmed == true)
        assertFalse(backend.status().bulbExposureActive == true)
        assertNoNewUsbPress(backend, transport)
        assertNoUsbCaptureObserved(backend)
        rejectedStages.clear()
        val retryStart = transport.sentContainers.size
        backend.retryShutterRelease()
        assertEquals(usbBulbOffOnly(), transport.sentContainers.drop(retryStart).map { it.code to it.parameters() })
        assertEquals(1, openedOwners)
        assertEquals(listOf(1L, 2L), transport.appliedRemotePressStages)
        backend.close()
    }

    @Test fun canonBulbLostStartWithFailedHalfReleasePreservesBothFailures() = runTest {
        val rejectedStages = mutableSetOf(1L)
        val transport = CanonEosScriptedTransport(
            loseNextRemotePressResponseStage = 2L,
            rejectedRemoteReleaseStages = rejectedStages,
        )
        val backend = UsbPtpCameraBackend(CameraConnection.AndroidUsbPtp("synthetic-usb-A"), PtpTransportFactory { transport })
        backend.initialize()

        val failure = runCatching { backend.startBulbExposure() }.exceptionOrNull()

        assertTrue("USB_BULB_LOST_START_HALF_OFF_OWNER", failure is ShutterReleaseException)
        assertRemoteReleaseFailure(failure, transport.remotePressResponseFailure)
        assertEquals(listOf(2L), transport.acknowledgedRemoteReleaseStages)
        assertEquals(usbBulbOffOnly(), transport.remoteShutterCommands().filter {
            it.first == CanonEosOperationCode.REMOTE_RELEASE_OFF
        })
        assertTrue(backend.status().shutterReleaseUnconfirmed == true)
        assertNoNewUsbPress(backend, transport)
        assertNoUsbCaptureObserved(backend)
        rejectedStages.clear()
        val retryStart = transport.sentContainers.size
        backend.retryShutterRelease()
        assertEquals(usbBulbOffOnly(), transport.sentContainers.drop(retryStart).map { it.code to it.parameters() })
        assertEquals(listOf(2L, 2L, 1L), transport.acknowledgedRemoteReleaseStages)
        assertFalse(backend.status().shutterReleaseUnconfirmed == true)
        backend.close()
    }

    @Test fun canonBulbCancellationWithFailedCleanupRetainsNonCancellableStop() = runTest {
        val rejectedStages = mutableSetOf(2L)
        val transport = CanonEosScriptedTransport(
            rejectedRemoteReleaseStages = rejectedStages,
            gateNextFullRemotePressResponse = true,
            requireActiveRemoteReleaseReceipt = true,
        )
        val backend = UsbPtpCameraBackend(CameraConnection.AndroidUsbPtp("synthetic-usb-A"), PtpTransportFactory { transport })
        backend.initialize()
        var failure: Throwable? = null
        val start = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { backend.startBulbExposure() }.also { failure = it.exceptionOrNull() }
        }
        transport.fullRemotePressResponseAwaited.await()
        assertEquals(listOf(1L, 2L), transport.appliedRemotePressStages)
        assertTrue(transport.acknowledgedRemoteReleaseStages.isEmpty())

        start.cancelAndJoin()

        assertTrue(start.isCancelled)
        assertTrue(failure is ShutterReleaseException)
        val primaryChain = assertRemoteReleaseFailure(failure)
        assertTrue(suppressedEvidenceOnPrimaryChain(primaryChain).any { it is kotlinx.coroutines.CancellationException })
        assertEquals(usbBulbOffOnly(), transport.remoteShutterCommands().filter {
            it.first == CanonEosOperationCode.REMOTE_RELEASE_OFF
        })
        // The receipt calls ensureActive: OFF1 cannot ACK in the cancelled Start context.
        assertEquals(listOf(1L), transport.acknowledgedRemoteReleaseStages)
        assertTrue(backend.status().shutterReleaseUnconfirmed == true)
        assertNoNewUsbPress(backend, transport)
        assertNoUsbCaptureObserved(backend)
        rejectedStages.clear()
        val retryStart = transport.sentContainers.size
        backend.retryShutterRelease()
        assertEquals(usbBulbOffOnly(), transport.sentContainers.drop(retryStart).map { it.code to it.parameters() })
        assertFalse(backend.status().shutterReleaseUnconfirmed == true)
        backend.close()
    }

    @Test fun canonAcknowledgedBulbOwnsReleaseUntilBothOffAcks() = runTest {
        val rejectedStages = mutableSetOf<Long>()
        val transport = CanonEosScriptedTransport(rejectedRemoteReleaseStages = rejectedStages)
        val backend = UsbPtpCameraBackend(CameraConnection.AndroidUsbPtp("synthetic-usb-A"), PtpTransportFactory { transport })
        backend.initialize()

        assertTrue(backend.startBulbExposure().bulbExposureActive == true)
        assertTrue(transport.acknowledgedRemoteReleaseStages.isEmpty())
        assertEquals(listOf(1L, 2L), transport.appliedRemotePressStages)
        val heldCommands = transport.remoteShutterCommands()
        assertTrue(backend.startBulbExposure().bulbExposureActive == true)
        assertTrue(runCatching { backend.captureStill() }.exceptionOrNull() is ShutterReleaseException)
        assertTrue(runCatching { backend.halfPressShutter() }.exceptionOrNull() is ShutterReleaseException)
        assertEquals(heldCommands, transport.remoteShutterCommands())
        rejectedStages += 2L

        val failure = runCatching { backend.stopBulbExposure() }.exceptionOrNull()

        assertTrue(failure is ShutterReleaseException)
        assertEquals(usbBulbOffOnly(), transport.remoteShutterCommands().drop(heldCommands.size))
        assertEquals(listOf(1L), transport.acknowledgedRemoteReleaseStages)
        assertTrue(backend.status().shutterReleaseUnconfirmed == true)
        assertNoNewUsbPress(backend, transport)
        assertNoUsbCaptureObserved(backend)
        rejectedStages.clear()
        val recoveryStart = transport.remoteShutterCommands().size
        val recoveryCommandsStart = transport.sentContainers.size
        val recovered = backend.stopBulbExposure()
        assertEquals(usbBulbOffOnly(), transport.remoteShutterCommands().drop(recoveryStart))
        assertTrue(transport.sentContainers.drop(recoveryCommandsStart).none {
            it.code in setOf(PtpOperationCode.GET_OBJECT_HANDLES, PtpOperationCode.GET_OBJECT_INFO,
                PtpOperationCode.GET_OBJECT, PtpOperationCode.GET_PARTIAL_OBJECT, CanonEosOperationCode.TRANSFER_COMPLETE)
        })
        assertFalse(recovered.bulbExposureActive == true)
        assertFalse(recovered.shutterReleaseUnconfirmed == true)
        assertNoUsbCaptureObserved(backend)
        val afterRelease = transport.remoteShutterCommands()
        backend.retryShutterRelease()
        assertEquals(afterRelease, transport.remoteShutterCommands())
        backend.close()

        // A separately acknowledged host-target owner retains its prepared destination
        // through OFF, and only that normal Stop may read and acknowledge the new object.
        val captured = HostCaptureObject(0x66, PtpObjectFormat.EXIF_JPEG, "SYNTHETIC_BULB.JPG", OBJECT_BYTES)
        val hostTransport = CanonEosScriptedTransport(
            captureDestination = CanonEosPtp.CAPTURE_DESTINATION_HOST.toInt(),
            advertiseCardCaptureDestination = false,
            hostCaptureObjects = listOf(captured),
            availableShots = 0,
        )
        val store = MemoryHostCaptureStore()
        val hostBackend = UsbPtpCameraBackend(
            CameraConnection.AndroidUsbPtp("synthetic-usb-host-A"),
            PtpTransportFactory { hostTransport },
            hostCaptureStore = store,
        )
        hostBackend.initialize()
        assertTrue(hostBackend.startBulbExposure().bulbExposureActive == true)
        assertTrue(hostTransport.hasOperation(CanonEosOperationCode.PC_HDD_CAPACITY))
        assertTrue(hostTransport.sentContainers.indexOfFirst { it.code == CanonEosOperationCode.PC_HDD_CAPACITY } <
            hostTransport.sentContainers.indexOfFirst { it.code == CanonEosOperationCode.REMOTE_RELEASE_ON })
        assertFalse(hostTransport.hasOperation(PtpOperationCode.GET_PARTIAL_OBJECT))
        assertTrue(hostTransport.acknowledgedRemoteReleaseStages.isEmpty())
        val normalStopStart = hostTransport.sentContainers.size
        // The existing host-transfer quiet period uses wall time. Real delay here keeps
        // this added case bounded without a virtual-time spin or changing product clocks.
        val stopped = withContext(Dispatchers.Default) { hostBackend.stopBulbExposure() }
        val stopCommands = hostTransport.sentContainers.drop(normalStopStart)
        assertEquals(usbBulbOffOnly(), stopCommands.take(2).map { it.code to it.parameters() })
        assertEquals(usbBulbOffOnly(), stopCommands.filter { it.code == CanonEosOperationCode.REMOTE_RELEASE_OFF }
            .map { it.code to it.parameters() })
        val objectEvent = stopCommands.indexOfFirst { it.code == CanonEosOperationCode.GET_EVENT }
        val objectRead = stopCommands.indexOfFirst { it.code == PtpOperationCode.GET_PARTIAL_OBJECT }
        val objectComplete = stopCommands.indexOfFirst { it.code == CanonEosOperationCode.TRANSFER_COMPLETE }
        assertTrue(objectEvent > 1)
        assertTrue(objectRead > objectEvent)
        assertTrue(objectComplete > objectRead)
        assertEquals(listOf(captured.handle, 0L, captured.bytes.size.toLong()), stopCommands[objectRead].parameters())
        assertEquals(listOf(captured.handle), stopCommands[objectComplete].parameters())
        assertEquals(listOf(2L, 1L), hostTransport.acknowledgedRemoteReleaseStages)
        assertArrayEquals(captured.bytes, store.bytes(store.list().single()))
        assertFalse(stopped.bulbExposureActive == true)
        assertFalse(stopped.shutterReleaseUnconfirmed == true)
        assertTrue(CameraFeature.BULB_EXPOSURE in hostBackend.observedFeatures())
        val normalReleasedCommands = hostTransport.remoteShutterCommands()
        hostBackend.close()
        assertEquals(normalReleasedCommands, hostTransport.remoteShutterCommands())
    }

    @Test fun canonBulbExplicitRetryIsOffOnlyWithoutCaptureSuccess() = runTest {
        val rejectedStages = mutableSetOf(2L)
        val store = MemoryHostCaptureStore()
        val transport = CanonEosScriptedTransport(
            loseNextRemotePressResponseStage = 2L,
            rejectedRemoteReleaseStages = rejectedStages,
            captureDestination = CanonEosPtp.CAPTURE_DESTINATION_HOST.toInt(),
            advertiseCardCaptureDestination = false,
            hostCaptureObjects = listOf(HostCaptureObject(0x67, PtpObjectFormat.EXIF_JPEG, "SYNTHETIC_UNKNOWN.JPG", OBJECT_BYTES)),
            availableShots = 0,
        )
        var openedOwners = 0
        val backend = UsbPtpCameraBackend(CameraConnection.AndroidUsbPtp("synthetic-usb-A"), PtpTransportFactory {
            openedOwners += 1
            transport
        }, hostCaptureStore = store)
        backend.initialize()
        assertTrue(runCatching { backend.startBulbExposure() }.exceptionOrNull() is ShutterReleaseException)
        assertTrue(transport.hasOperation(CanonEosOperationCode.PC_HDD_CAPACITY))
        assertTrue(transport.sentContainers.indexOfFirst { it.code == CanonEosOperationCode.PC_HDD_CAPACITY } <
            transport.sentContainers.indexOfFirst { it.code == CanonEosOperationCode.REMOTE_RELEASE_ON })
        rejectedStages.clear(); rejectedStages += 1L
        val failedRetryStart = transport.sentContainers.size

        assertTrue(runCatching { backend.retryShutterRelease() }.exceptionOrNull() is ShutterReleaseException)

        assertEquals(usbBulbOffOnly(), transport.sentContainers.drop(failedRetryStart).map { it.code to it.parameters() })
        assertTrue(backend.status().shutterReleaseUnconfirmed == true)
        rejectedStages.clear()
        val successfulRetryStart = transport.sentContainers.size
        backend.retryShutterRelease()
        assertEquals(usbBulbOffOnly(), transport.sentContainers.drop(successfulRetryStart).map { it.code to it.parameters() })
        assertFalse(backend.status().shutterReleaseUnconfirmed == true)
        assertFalse(backend.status().bulbExposureActive == true)
        assertNoUsbCaptureObserved(backend)

        // A later status read is separately cancellable; it cannot resurrect an ACKed OFF.
        transport.gateNextStorageIdsRead()
        var readFailure: Throwable? = null
        val read = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { backend.status() }.also { readFailure = it.exceptionOrNull() }
        }
        transport.storageIdsResponseAwaited.await()
        read.cancelAndJoin()
        assertTrue(readFailure is kotlinx.coroutines.CancellationException)
        val afterReadFailure = transport.sentContainers.size
        backend.retryShutterRelease()
        assertEquals(afterReadFailure, transport.sentContainers.size)
        assertFalse(backend.status().shutterReleaseUnconfirmed == true)
        assertNoUsbCaptureObserved(backend)
        assertEquals(1, openedOwners)
        assertEquals(listOf(1L, 2L), transport.appliedRemotePressStages)
        assertTrue(store.list().isEmpty())
        assertFalse(transport.hasOperation(PtpOperationCode.GET_PARTIAL_OBJECT))
        assertFalse(transport.hasOperation(CanonEosOperationCode.TRANSFER_COMPLETE))
        val beforeClose = transport.remoteShutterCommands()
        backend.close()
        assertEquals(beforeClose, transport.remoteShutterCommands())
    }

    @Test fun canonBulbFailedCloseBlocksReplacementAtRepositoryBoundary() = runTest {
        val transportA = CanonEosScriptedTransport(
            loseNextRemotePressResponseStage = 2L,
            rejectedRemoteReleaseStages = mutableSetOf(2L),
        )
        val transportB = CanonEosScriptedTransport()
        val openedDevices = mutableListOf<String?>()
        val repository = CameraRepository(CameraBackendFactory(ptpTransportFactory = PtpTransportFactory { connection ->
            openedDevices += connection.deviceName
            when (connection.deviceName) {
                "synthetic-usb-A" -> transportA
                "synthetic-usb-B" -> transportB
                else -> error("Unexpected synthetic USB owner")
            }
        }))
        repository.connectUsb("synthetic-usb-A", CANON_USB_VENDOR_ID, 0x1234, startLiveView = false)
        assertTrue(runCatching { repository.startBulbExposure() }.exceptionOrNull() is ShutterReleaseException)
        assertTrue(repository.refreshStatus().shutterReleaseUnconfirmed == true)
        // Read-only identity witness, not a mock or constructor-count claim. The production
        // revision guard precedes backendFactory.create; B transport acquisition must stay zero.
        val backendField = CameraRepository::class.java.getDeclaredField("backend").apply { isAccessible = true }
        val originalBackend = backendField.get(repository)
        val replacementStart = transportA.sentContainers.size

        val failure = runCatching {
            repository.connectUsb("synthetic-usb-B", CANON_USB_VENDOR_ID, 0x1235, startLiveView = false)
        }.exceptionOrNull()

        assertTrue(failure is ConnectionRetirementBlockedException)
        assertTrue(repository.connectionRetirementRevision > 0L)
        assertEquals(setOf(PreviousConnectionSafetyWarning.SHUTTER), repository.connectionRetirementSafetyWarnings)
        assertSame(originalBackend, backendField.get(repository))
        assertEquals(listOf("synthetic-usb-A"), openedDevices)
        assertTrue(transportB.sentContainers.isEmpty())
        assertTrue(transportA.closed)
        val closeCommands = transportA.sentContainers.drop(replacementStart)
        assertEquals(usbBulbOffOnly(), closeCommands.filter { it.code == CanonEosOperationCode.REMOTE_RELEASE_OFF }
            .map { it.code to it.parameters() })
        assertTrue(closeCommands.none { it.code == CanonEosOperationCode.REMOTE_RELEASE_ON })
        assertTrue(closeCommands.indexOfLast { it.code == CanonEosOperationCode.REMOTE_RELEASE_OFF } <
            closeCommands.indexOfFirst { it.code == PtpOperationCode.CLOSE_SESSION })
        val retainedRevision = repository.connectionRetirementRevision
        val retiredCommandCount = transportA.sentContainers.size
        assertTrue(runCatching {
            repository.connectUsb("synthetic-usb-B", CANON_USB_VENDOR_ID, 0x1235, startLiveView = false)
        }.exceptionOrNull() is ConnectionRetirementBlockedException)
        assertEquals(retainedRevision, repository.connectionRetirementRevision)
        assertSame(originalBackend, backendField.get(repository))
        assertEquals(retiredCommandCount, transportA.sentContainers.size)
        assertEquals(listOf("synthetic-usb-A"), openedDevices)
        assertTrue(transportB.sentContainers.isEmpty())

        // Both OFF receipts precede this rejected object read inside normal active close.
        // The read failure is not an outstanding release and must not poison retirement.
        val captured = HostCaptureObject(0x68, PtpObjectFormat.EXIF_JPEG, "SYNTHETIC_CLOSE.JPG", OBJECT_BYTES)
        val readFailureTransport = CanonEosScriptedTransport(
            captureDestination = CanonEosPtp.CAPTURE_DESTINATION_HOST.toInt(),
            advertiseCardCaptureDestination = false,
            hostCaptureObjects = listOf(captured),
            rejectPartialAtOffset = 0L,
        )
        val failedReadStore = MemoryHostCaptureStore()
        val readFailureBackend = UsbPtpCameraBackend(
            CameraConnection.AndroidUsbPtp("synthetic-usb-close-read"),
            PtpTransportFactory { readFailureTransport },
            hostCaptureStore = failedReadStore,
        )
        readFailureBackend.initialize()
        assertTrue(readFailureBackend.startBulbExposure().bulbExposureActive == true)
        val readCloseStart = readFailureTransport.sentContainers.size
        val readCloseFailure = runCatching { readFailureBackend.close() }.exceptionOrNull()
        assertNull(readCloseFailure)
        assertTrue(readFailureTransport.closed)
        assertEquals(listOf(2L, 1L), readFailureTransport.acknowledgedRemoteReleaseStages)
        val readCloseCommands = readFailureTransport.sentContainers.drop(readCloseStart)
        assertEquals(usbBulbOffOnly(), readCloseCommands.take(2).map { it.code to it.parameters() })
        assertEquals(usbBulbOffOnly(), readCloseCommands.filter { it.code == CanonEosOperationCode.REMOTE_RELEASE_OFF }
            .map { it.code to it.parameters() })
        val failedReadIndex = readCloseCommands.indexOfFirst { it.code == PtpOperationCode.GET_PARTIAL_OBJECT }
        assertTrue(failedReadIndex > 1)
        assertEquals(listOf(captured.handle, 0L, captured.bytes.size.toLong()), readCloseCommands[failedReadIndex].parameters())
        assertTrue(failedReadIndex < readCloseCommands.indexOfFirst { it.code == PtpOperationCode.CLOSE_SESSION })
        assertTrue(failedReadStore.list().isEmpty())
        assertFalse(readFailureTransport.hasOperation(CanonEosOperationCode.TRANSFER_COMPLETE))
        val releasedReadFailureCommands = readFailureTransport.sentContainers.size
        readFailureBackend.retryShutterRelease()
        assertEquals(releasedReadFailureCommands, readFailureTransport.sentContainers.size)

        // By contrast, a genuine OFF rejection remains primary even when shutdown fails.
        val shutdownFailure = java.io.IOException("Synthetic original transport shutdown failed")
        val rejectedCloseStages = mutableSetOf<Long>()
        val failedCloseTransport = CanonEosScriptedTransport(
            rejectedRemoteReleaseStages = rejectedCloseStages,
            closeFailure = shutdownFailure,
        )
        val failedCloseBackend = UsbPtpCameraBackend(
            CameraConnection.AndroidUsbPtp("synthetic-usb-close-off"),
            PtpTransportFactory { failedCloseTransport },
        )
        failedCloseBackend.initialize()
        assertTrue(failedCloseBackend.startBulbExposure().bulbExposureActive == true)
        rejectedCloseStages += 2L
        val failedCloseStart = failedCloseTransport.sentContainers.size
        val failedClose = runCatching { failedCloseBackend.close() }.exceptionOrNull()
        assertTrue(failedClose is ShutterReleaseException)
        val closeWarning = failedClose as ShutterReleaseException
        assertRemoteReleaseFailure(closeWarning, shutdownFailure)
        assertEquals(setOf(PreviousConnectionSafetyWarning.SHUTTER), previousConnectionSafetyWarnings(closeWarning))
        val failedCloseCommands = failedCloseTransport.sentContainers.drop(failedCloseStart)
        assertEquals(usbBulbOffOnly(), failedCloseCommands.filter { it.code == CanonEosOperationCode.REMOTE_RELEASE_OFF }
            .map { it.code to it.parameters() })
        assertTrue(failedCloseCommands.none { it.code == CanonEosOperationCode.REMOTE_RELEASE_ON })
        assertEquals(listOf(1L), failedCloseTransport.acknowledgedRemoteReleaseStages)
        assertTrue(failedCloseTransport.closed)
        assertTrue(failedCloseCommands.indexOfLast { it.code == CanonEosOperationCode.REMOTE_RELEASE_OFF } <
            failedCloseCommands.indexOfFirst { it.code == PtpOperationCode.CLOSE_SESSION })
    }

    @Test fun canonHalfPressLostResponseStillAttemptsOriginalOff() = runTest {
        val transport = CanonEosScriptedTransport(loseNextRemotePressResponseStage = 1L)
        val backend = UsbPtpCameraBackend(CameraConnection.AndroidUsbPtp("synthetic-usb-A"), PtpTransportFactory { transport })
        backend.initialize()

        val failure = runCatching { backend.halfPressShutter() }.exceptionOrNull()

        assertSame(transport.remotePressResponseFailure, failure)
        assertFalse(failure is PtpResponseException)
        assertEquals("USB_HALF_LOST_ON_REQUIRES_OFF", listOf(
            CanonEosOperationCode.REMOTE_RELEASE_ON to listOf(1L, 0L),
            CanonEosOperationCode.REMOTE_RELEASE_OFF to listOf(1L),
        ), transport.remoteShutterCommands())
        assertEquals(listOf(1L), transport.appliedRemotePressStages)
        assertEquals(listOf(1L), transport.acknowledgedRemoteReleaseStages)
        assertFalse(backend.status().shutterReleaseUnconfirmed == true)
        assertFalse(CameraFeature.SHUTTER_HALF_PRESS in backend.observedFeatures())
        assertNoUsbCaptureObserved(backend)
        val afterRelease = transport.sentContainers.size
        backend.retryShutterRelease()
        assertEquals(afterRelease, transport.sentContainers.size)
        backend.close()
    }

    @Test fun canonHalfPressFailedOffRetainsOriginalRelease() = runTest {
        val rejectedStages = mutableSetOf(1L)
        val transport = CanonEosScriptedTransport(rejectedRemoteReleaseStages = rejectedStages)
        var openedOwners = 0
        val backend = UsbPtpCameraBackend(CameraConnection.AndroidUsbPtp("synthetic-usb-A"), PtpTransportFactory {
            openedOwners += 1
            transport
        })
        backend.initialize()

        val failure = runCatching { backend.halfPressShutter() }.exceptionOrNull()

        assertTrue(failure is ShutterReleaseException)
        assertRemoteReleaseFailure(failure)
        assertEquals(listOf(
            CanonEosOperationCode.REMOTE_RELEASE_ON to listOf(1L, 0L),
            CanonEosOperationCode.REMOTE_RELEASE_OFF to listOf(1L),
        ), transport.remoteShutterCommands())
        assertTrue(transport.acknowledgedRemoteReleaseStages.isEmpty())
        assertTrue(backend.status().shutterReleaseUnconfirmed == true)
        assertNoNewUsbPress(backend, transport)
        assertFalse(CameraFeature.SHUTTER_HALF_PRESS in backend.observedFeatures())
        rejectedStages.clear()
        val retryStart = transport.sentContainers.size
        backend.retryShutterRelease()
        assertEquals(listOf(CanonEosOperationCode.REMOTE_RELEASE_OFF to listOf(1L)),
            transport.sentContainers.drop(retryStart).map { it.code to it.parameters() })
        assertEquals(listOf(1L), transport.acknowledgedRemoteReleaseStages)
        assertEquals(1, openedOwners)
        assertFalse(backend.status().shutterReleaseUnconfirmed == true)
        assertNoUsbCaptureObserved(backend)
        backend.close()

        // A complete ON rejection is different from a missing response, but still owns OFF.
        val rejectedPress = CanonEosScriptedTransport(rejectHalfRemotePress = true)
        val rejectedBackend = UsbPtpCameraBackend(CameraConnection.AndroidUsbPtp("synthetic-usb-rejected"), PtpTransportFactory { rejectedPress })
        rejectedBackend.initialize()
        val rejectedFailure = runCatching { rejectedBackend.halfPressShutter() }.exceptionOrNull()
        assertTrue(rejectedFailure is PtpResponseException)
        assertEquals(CanonEosOperationCode.REMOTE_RELEASE_ON, (rejectedFailure as PtpResponseException).operationCode)
        assertTrue(rejectedPress.appliedRemotePressStages.isEmpty())
        assertEquals(listOf(1L), rejectedPress.acknowledgedRemoteReleaseStages)
        assertFalse(rejectedBackend.status().shutterReleaseUnconfirmed == true)
        assertFalse(CameraFeature.SHUTTER_HALF_PRESS in rejectedBackend.observedFeatures())
        rejectedBackend.close()
    }

    @Test fun canonHalfPressCancellationUsesNonCancellableOriginalOff() = runTest {
        for (rejectOff in listOf(false, true)) {
            val rejectedStages = if (rejectOff) mutableSetOf(1L) else mutableSetOf()
            val transport = CanonEosScriptedTransport(
                rejectedRemoteReleaseStages = rejectedStages,
                gateNextHalfRemotePressResponse = true,
                requireActiveRemoteReleaseReceipt = true,
            )
            val backend = UsbPtpCameraBackend(CameraConnection.AndroidUsbPtp("synthetic-usb-A"), PtpTransportFactory { transport })
            backend.initialize()
            var failure: Throwable? = null
            val press = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { backend.halfPressShutter() }.also { failure = it.exceptionOrNull() }
            }
            transport.halfRemotePressResponseAwaited.await()
            assertEquals(listOf(1L), transport.appliedRemotePressStages)

            press.cancelAndJoin()

            assertTrue(press.isCancelled)
            assertEquals(listOf(
                CanonEosOperationCode.REMOTE_RELEASE_ON to listOf(1L, 0L),
                CanonEosOperationCode.REMOTE_RELEASE_OFF to listOf(1L),
            ), transport.remoteShutterCommands())
            if (rejectOff) {
                assertTrue(failure is ShutterReleaseException)
                assertTrue(failure?.suppressed?.any { it is kotlinx.coroutines.CancellationException } == true)
                assertTrue(transport.acknowledgedRemoteReleaseStages.isEmpty())
                assertTrue(backend.status().shutterReleaseUnconfirmed == true)
                assertNoNewUsbPress(backend, transport)
                rejectedStages.clear()
                val retryStart = transport.sentContainers.size
                backend.retryShutterRelease()
                assertEquals(listOf(CanonEosOperationCode.REMOTE_RELEASE_OFF to listOf(1L)),
                    transport.sentContainers.drop(retryStart).map { it.code to it.parameters() })
            } else {
                assertTrue(failure is kotlinx.coroutines.CancellationException)
                assertFalse(failure is ShutterReleaseException)
                assertEquals(listOf(1L), transport.acknowledgedRemoteReleaseStages)
            }
            assertFalse(backend.status().shutterReleaseUnconfirmed == true)
            assertFalse(CameraFeature.SHUTTER_HALF_PRESS in backend.observedFeatures())
            assertNoUsbCaptureObserved(backend)
            backend.close()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun canonUsbBulbUnknownStartKeepsVmStopAndSuppressesSuccess() = runTest {
        val rejectedStages = mutableSetOf(2L)
        val transport = CanonEosScriptedTransport(
            loseNextRemotePressResponseStage = 2L,
            rejectedRemoteReleaseStages = rejectedStages,
            advertiseMediaBrowser = true,
            scriptedEvents = listOf(eosPropertyValue(CanonEosPropertyCode.AUTO_EXPOSURE_MODE, 0x0004) + eosBlock(0, byteArrayOf())),
        )
        withUsbReleaseViewModel(transport) { viewModel, repository, openedDevices ->
            assertTrue(viewModel.uiState.value.bulbMode)
            val mediaReads = transport.mediaListingCount()
            assertTrue(mediaReads > 0)
            val states = mutableListOf<CameraUiState>()
            val observer = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                viewModel.uiState.collect { states += it }
            }

            viewModel.toggleBulbExposure()
            testScheduler.runCurrent()

            val unknown = viewModel.uiState.value
            assertTrue("USB_VM_BULB_UNKNOWN_STOP_ONLY", unknown.shutterReleaseUnconfirmed)
            assertTrue(unknown.status?.shutterReleaseUnconfirmed == true)
            assertNull(unknown.status?.bulbExposureActive)
            assertTrue(unknown.isBusy(CameraOperation.CAPTURE))
            assertFalse(unknown.isBusy(CameraOperation.SHUTTER_RELEASE))
            assertFalse(unknown.isBusy(CameraOperation.STATUS))
            assertEquals(CameraOperation.CAPTURE, unknown.errorOperation)
            assertTrue(unknown.pendingOperations.isEmpty())
            val blockedCommands = transport.remoteShutterCommands()
            viewModel.toggleBulbExposure()
            viewModel.captureStill()
            viewModel.halfPressShutter()
            testScheduler.runCurrent()
            assertEquals(blockedCommands, transport.remoteShutterCommands())
            val failedRetryStart = transport.remoteShutterCommands().size
            viewModel.retryShutterRelease()
            testScheduler.runCurrent()
            assertEquals(usbBulbOffOnly(), transport.remoteShutterCommands().drop(failedRetryStart))
            assertTrue(viewModel.uiState.value.shutterReleaseUnconfirmed)
            rejectedStages.clear()
            val retryStart = transport.remoteShutterCommands().size

            viewModel.retryShutterRelease()
            testScheduler.runCurrent()

            assertEquals(usbBulbOffOnly(), transport.remoteShutterCommands().drop(retryStart))
            assertFalse(viewModel.uiState.value.shutterReleaseUnconfirmed)
            assertFalse(viewModel.uiState.value.status?.shutterReleaseUnconfirmed == true)
            assertFalse(viewModel.uiState.value.bulbExposureActive)
            val acknowledgedCommands = transport.remoteShutterCommands()
            viewModel.retryShutterRelease()
            testScheduler.advanceTimeBy(3_000L)
            testScheduler.runCurrent()
            assertEquals(acknowledgedCommands, transport.remoteShutterCommands())
            assertEquals(listOf(1L, 2L), transport.appliedRemotePressStages)
            assertEquals(listOf("synthetic-usb-A"), openedDevices)
            // At the fixed command instant the poller is delayed; retry's immediate
            // status GET_EVENT consumes its capture event before virtual time advances.
            // A later independent contents event may legitimately refresh the gallery.
            assertEquals(mediaReads, transport.mediaListingCount())
            assertFalse(CameraFeature.STILL_CAPTURE in repository.observedFeatures())
            assertFalse(CameraFeature.BULB_EXPOSURE in repository.observedFeatures())
            assertFalse(CameraFeature.SHUTTER_HALF_PRESS in repository.observedFeatures())
            assertTrue(states.none { it.captureFeedback != null || it.captureReviewLoading || it.captureReviewItem != null })
            assertTrue(states.all { it.captureReviewStatus == CaptureReviewStatus.IDLE })
            assertTrue(states.none { it.status?.bulbExposureActive == true })
            assertTrue(viewModel.uiState.value.mediaItems.isEmpty())
            observer.cancel()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun canonUsbHalfPressUnknownReleaseKeepsVmStopAndBlocksNewPress() = runTest {
        val rejectedStages = mutableSetOf(1L)
        val transport = CanonEosScriptedTransport(
            loseNextRemotePressResponseStage = 1L,
            rejectedRemoteReleaseStages = rejectedStages,
            advertiseMediaBrowser = true,
        )
        withUsbReleaseViewModel(transport) { viewModel, repository, openedDevices ->
            val mediaReads = transport.mediaListingCount()
            assertTrue(mediaReads > 0)
            val states = mutableListOf<CameraUiState>()
            val observer = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                viewModel.uiState.collect { states += it }
            }

            viewModel.halfPressShutter()
            testScheduler.runCurrent()

            val unknown = viewModel.uiState.value
            assertTrue(unknown.shutterReleaseUnconfirmed)
            assertTrue(unknown.status?.shutterReleaseUnconfirmed == true)
            assertNull(unknown.status?.bulbExposureActive)
            assertEquals(CameraOperation.FOCUS, unknown.errorOperation)
            assertTrue(unknown.isBusy(CameraOperation.FOCUS))
            assertTrue(unknown.isBusy(CameraOperation.CAPTURE))
            assertFalse(unknown.isBusy(CameraOperation.SHUTTER_RELEASE))
            assertTrue(unknown.pendingOperations.isEmpty())
            assertEquals(listOf(
                CanonEosOperationCode.REMOTE_RELEASE_ON to listOf(1L, 0L),
                CanonEosOperationCode.REMOTE_RELEASE_OFF to listOf(1L),
            ), transport.remoteShutterCommands())
            val blockedCommands = transport.remoteShutterCommands()
            viewModel.halfPressShutter()
            viewModel.captureStill()
            viewModel.toggleBulbExposure()
            testScheduler.runCurrent()
            assertEquals(blockedCommands, transport.remoteShutterCommands())
            rejectedStages.clear()
            val retryStart = transport.remoteShutterCommands().size

            viewModel.retryShutterRelease()
            testScheduler.runCurrent()

            assertEquals(listOf(CanonEosOperationCode.REMOTE_RELEASE_OFF to listOf(1L)),
                transport.remoteShutterCommands().drop(retryStart))
            assertFalse(viewModel.uiState.value.shutterReleaseUnconfirmed)
            assertFalse(viewModel.uiState.value.status?.shutterReleaseUnconfirmed == true)
            assertFalse(viewModel.uiState.value.bulbExposureActive)
            val acknowledgedCommands = transport.remoteShutterCommands()
            viewModel.retryShutterRelease()
            testScheduler.advanceTimeBy(3_000L)
            testScheduler.runCurrent()
            assertEquals(acknowledgedCommands, transport.remoteShutterCommands())
            assertEquals(listOf(1L), transport.appliedRemotePressStages)
            assertEquals(listOf(1L), transport.acknowledgedRemoteReleaseStages)
            assertEquals(listOf("synthetic-usb-A"), openedDevices)
            assertEquals(mediaReads, transport.mediaListingCount())
            assertFalse(CameraFeature.STILL_CAPTURE in repository.observedFeatures())
            assertFalse(CameraFeature.BULB_EXPOSURE in repository.observedFeatures())
            assertFalse(CameraFeature.SHUTTER_HALF_PRESS in repository.observedFeatures())
            assertTrue(states.none { it.captureFeedback != null || it.captureReviewLoading || it.captureReviewItem != null })
            assertTrue(states.all { it.captureReviewStatus == CaptureReviewStatus.IDLE })
            observer.cancel()
        }
    }

    @Test fun releaseFailureAssertionRejectsMissingOrWrongOuterOwner() {
        val releaseFailure = PtpResponseException(
            CanonEosOperationCode.REMOTE_RELEASE_OFF, PtpResponseCode.GENERAL_ERROR,
        )
        listOf(null, releaseFailure, IllegalStateException(releaseFailure)).forEach { failure ->
            assertReleaseFailureAssertionRejected { assertRemoteReleaseFailure(failure) }
        }
    }

    @Test fun releaseFailureAssertionRejectsUnrelatedIntermediateWrapper() {
        val failure = ShutterReleaseException(IllegalStateException(
            "Unrelated primary wrapper",
            PtpResponseException(CanonEosOperationCode.REMOTE_RELEASE_OFF, PtpResponseCode.GENERAL_ERROR),
        ))
        assertReleaseFailureAssertionRejected { assertRemoteReleaseFailure(failure) }
    }

    @Test fun releaseFailureAssertionRejectsNonPtpRoot() {
        val failure = ShutterReleaseException(java.io.IOException("Not a PTP release response"))
        assertReleaseFailureAssertionRejected { assertRemoteReleaseFailure(failure) }
    }

    @Test fun releaseFailureAssertionRejectsWrongOperation() {
        val failure = ShutterReleaseException(PtpResponseException(
            CanonEosOperationCode.REMOTE_RELEASE_ON, PtpResponseCode.GENERAL_ERROR,
        ))
        assertReleaseFailureAssertionRejected { assertRemoteReleaseFailure(failure) }
    }

    @Test fun releaseFailureAssertionRejectsWrongResponse() {
        val failure = ShutterReleaseException(PtpResponseException(
            CanonEosOperationCode.REMOTE_RELEASE_OFF, PtpResponseCode.OK,
        ))
        assertReleaseFailureAssertionRejected { assertRemoteReleaseFailure(failure) }
    }

    @Test fun releaseFailureAssertionRejectsMissingExactOriginalSuppressedIdentity() {
        val original = java.io.IOException("Synthetic original press response lost")
        val failure = ShutterReleaseException(PtpResponseException(
            CanonEosOperationCode.REMOTE_RELEASE_OFF, PtpResponseCode.GENERAL_ERROR,
        ))
        assertReleaseFailureAssertionRejected { assertRemoteReleaseFailure(failure, original) }
        // Matching type and text are not evidence that the exact thrown original survived.
        failure.addSuppressed(java.io.IOException(original.message))
        assertReleaseFailureAssertionRejected { assertRemoteReleaseFailure(failure, original) }
    }

    @Test fun autofocusCancelFailureAssertionRejectsMissingOrWrongOuterOwner() {
        val cancelFailure = PtpResponseException(
            CanonEosOperationCode.AF_CANCEL, PtpResponseCode.GENERAL_ERROR,
        )
        listOf(null, cancelFailure, IllegalStateException(cancelFailure), ShutterReleaseException(cancelFailure))
            .forEach { failure ->
                assertReleaseFailureAssertionRejected { assertAutofocusCancelFailure(failure) }
                assertReleaseFailureAssertionRejected { assertAutofocusClosedOriginalSessionFailure(failure) }
            }
        val closedSession = PtpProtocolException("PTP session is not open.")
        listOf(closedSession, IllegalStateException(closedSession), ShutterReleaseException(closedSession)).forEach { failure ->
            assertReleaseFailureAssertionRejected { assertAutofocusClosedOriginalSessionFailure(failure) }
        }
    }

    @Test fun autofocusCancelFailureAssertionRejectsUnrelatedIntermediateWrapper() {
        val cancelFailure = PtpResponseException(
            CanonEosOperationCode.AF_CANCEL, PtpResponseCode.GENERAL_ERROR,
        )
        listOf(IllegalStateException(cancelFailure), ShutterReleaseException(cancelFailure)).forEach { unrelated ->
            assertReleaseFailureAssertionRejected {
                assertAutofocusCancelFailure(AutofocusReleaseException(unrelated))
            }
        }
        val closedSession = PtpProtocolException("PTP session is not open.")
        listOf(IllegalStateException(closedSession), ShutterReleaseException(closedSession)).forEach { unrelated ->
            assertReleaseFailureAssertionRejected {
                assertAutofocusClosedOriginalSessionFailure(AutofocusReleaseException(unrelated))
            }
        }
    }

    @Test fun autofocusCancelFailureAssertionRejectsNonPtpRoot() {
        val failure = AutofocusReleaseException(java.io.IOException("Not a PTP autofocus Cancel response"))
        // A valid response reachable only through suppressed evidence is not the primary cause.
        failure.addSuppressed(PtpResponseException(CanonEosOperationCode.AF_CANCEL, PtpResponseCode.GENERAL_ERROR))
        assertReleaseFailureAssertionRejected { assertAutofocusCancelFailure(failure) }
        assertReleaseFailureAssertionRejected { assertAutofocusClosedOriginalSessionFailure(failure) }
        val wrongRoot = AutofocusReleaseException(IllegalStateException("PTP session is not open."))
        assertReleaseFailureAssertionRejected { assertAutofocusClosedOriginalSessionFailure(wrongRoot) }
    }

    @Test fun autofocusCancelFailureAssertionRejectsWrongOperation() {
        listOf(CanonEosOperationCode.DO_AF, CanonEosOperationCode.REMOTE_RELEASE_OFF).forEach { operation ->
            val failure = AutofocusReleaseException(PtpResponseException(operation, PtpResponseCode.GENERAL_ERROR))
            assertReleaseFailureAssertionRejected { assertAutofocusCancelFailure(failure) }
            assertReleaseFailureAssertionRejected { assertAutofocusClosedOriginalSessionFailure(failure) }
        }
    }

    @Test fun autofocusCancelFailureAssertionRejectsWrongResponse() {
        val failure = AutofocusReleaseException(PtpResponseException(
            CanonEosOperationCode.AF_CANCEL, PtpResponseCode.OK,
        ))
        assertReleaseFailureAssertionRejected { assertAutofocusCancelFailure(failure) }
        val wrongMessage = AutofocusReleaseException(PtpProtocolException("Synthetic different protocol failure"))
        assertReleaseFailureAssertionRejected { assertAutofocusClosedOriginalSessionFailure(wrongMessage) }
        val responseRoot = AutofocusReleaseException(PtpResponseException(CanonEosOperationCode.AF_CANCEL, PtpResponseCode.GENERAL_ERROR))
        assertReleaseFailureAssertionRejected { assertAutofocusClosedOriginalSessionFailure(responseRoot) }
    }

    @Test fun autofocusCancelFailureAssertionRejectsMissingWrongOrExtraSuppressedOriginal() {
        val original = java.io.IOException("Synthetic original autofocus response lost")
        fun owner(vararg suppressed: Throwable) = AutofocusReleaseException(PtpResponseException(
            CanonEosOperationCode.AF_CANCEL, PtpResponseCode.GENERAL_ERROR,
        )).also { failure -> suppressed.forEach(failure::addSuppressed) }

        assertReleaseFailureAssertionRejected { assertAutofocusCancelFailure(owner(), original) }
        assertReleaseFailureAssertionRejected {
            assertAutofocusCancelFailure(owner(java.io.IOException(original.message)), original)
        }
        // Finding the original below an unrelated suppressed wrapper must not satisfy identity.
        assertReleaseFailureAssertionRejected {
            assertAutofocusCancelFailure(owner(java.io.IOException("Unrelated suppressed wrapper", original)), original)
        }
        assertReleaseFailureAssertionRejected {
            assertAutofocusCancelFailure(owner(original, java.io.IOException("Unrelated extra failure")), original)
        }
        assertReleaseFailureAssertionRejected { assertAutofocusCancelFailure(owner(original)) }
        assertReleaseFailureAssertionRejected { assertAutofocusCancelFailure(owner(original, original), original) }
        val unrelatedCopy = AutofocusReleaseException(owner(original)).also {
            it.addSuppressed(java.io.IOException("Unrelated failure on recovery owner"))
        }
        assertReleaseFailureAssertionRejected { assertAutofocusCancelFailure(unrelatedCopy, original) }
        val rootSuppressed = owner().also { it.cause!!.addSuppressed(original) }
        assertReleaseFailureAssertionRejected { assertAutofocusCancelFailure(rootSuppressed, original) }

        // A recovery owner may repeat the same original object, never create another original.
        val copiedOwner = AutofocusReleaseException(owner(original)).also { it.addSuppressed(original) }
        assertAutofocusCancelFailure(copiedOwner, original)
        assertAutofocusCancelFailure(AutofocusReleaseException(owner()))

        assertReleaseFailureAssertionRejected { assertAutofocusCancelFailure(owner(), expectCancellation = true) }
        assertReleaseFailureAssertionRejected { assertAutofocusCancelFailure(owner(original), expectCancellation = true) }
        val cancellation = kotlinx.coroutines.CancellationException("Synthetic autofocus cancellation")
        val otherCancellation = kotlinx.coroutines.CancellationException("Synthetic autofocus cancellation")
        val twoCancellations = AutofocusReleaseException(owner(cancellation)).also { it.addSuppressed(otherCancellation) }
        assertReleaseFailureAssertionRejected { assertAutofocusCancelFailure(twoCancellations, expectCancellation = true) }
        assertReleaseFailureAssertionRejected {
            assertAutofocusCancelFailure(owner(cancellation, original), expectCancellation = true)
        }
        val copiedCancellation = AutofocusReleaseException(owner(cancellation)).also { it.addSuppressed(cancellation) }
        assertAutofocusCancelFailure(copiedCancellation, expectCancellation = true)

        val closedOwner = AutofocusReleaseException(PtpProtocolException("PTP session is not open."))
        assertAutofocusClosedOriginalSessionFailure(AutofocusReleaseException(closedOwner))
        closedOwner.addSuppressed(original)
        assertReleaseFailureAssertionRejected { assertAutofocusClosedOriginalSessionFailure(closedOwner) }
        val closedRootSuppressed = AutofocusReleaseException(PtpProtocolException("PTP session is not open.").also {
            it.addSuppressed(original)
        })
        assertReleaseFailureAssertionRejected { assertAutofocusClosedOriginalSessionFailure(closedRootSuppressed) }
    }

    private fun assertAutofocusCancelFailure(
        failure: Throwable?,
        vararg expectedSuppressed: Throwable,
        expectCancellation: Boolean = false,
    ): List<Throwable> {
        assertEquals("The outer failure must own autofocus release", AutofocusReleaseException::class.java, failure?.javaClass)
        val primaryChain = boundedCauseChain(failure!!)
        assertTrue("An autofocus release owner must retain its PTP cause", primaryChain.size >= 2)
        val owners = primaryChain.dropLast(1)
        // Only exact AF owner recovery copies may wrap the exact failed AF_CANCEL response.
        // Do not search suppressed causes or accept an unrelated primary wrapper.
        owners.forEach { owner ->
            assertEquals("Only typed AF owners may wrap the primary PTP response", AutofocusReleaseException::class.java, owner.javaClass)
        }
        val root = primaryChain.last()
        assertEquals("The primary root must be an exact PTP response failure", PtpResponseException::class.java, root.javaClass)
        val cancelFailure = root as PtpResponseException
        assertEquals(CanonEosOperationCode.AF_CANCEL, cancelFailure.operationCode)
        assertEquals(PtpResponseCode.GENERAL_ERROR, cancelFailure.responseCode)
        assertTrue("The PTP response root must not contain extra suppressed evidence", root.suppressed.isEmpty())

        assertTrue("These AF cases expect at most one original suppressed failure", expectedSuppressed.size <= 1)
        assertFalse("Cancellation and explicit-original contracts are mutually exclusive",
            expectCancellation && expectedSuppressed.isNotEmpty())
        val originals = mutableListOf<Throwable>()
        owners.forEach { owner ->
            // HeldAutofocusSession adds its caught Start/cancellation directly; close adds
            // its caught shutdown directly. Each owner retains the original empty/single
            // contract. Recovery copies may repeat only that identical original object.
            assertTrue("Each AF owner must retain empty or single suppressed evidence", owner.suppressed.size <= 1)
            owner.suppressed.forEach { original ->
                if (originals.none { it === original }) originals += original
            }
        }
        if (expectCancellation) {
            assertEquals("The single original cancellation must survive", 1, originals.size)
            assertTrue("The original suppressed failure must be cancellation",
                originals.single() is kotlinx.coroutines.CancellationException)
        } else {
            assertEquals("Missing or unrelated original suppressed evidence is forbidden", expectedSuppressed.size, originals.size)
            expectedSuppressed.forEachIndexed { index, original ->
                assertSame("The exact original failure must survive directly as suppressed evidence", original, originals[index])
            }
        }
        return primaryChain
    }

    private fun assertAutofocusClosedOriginalSessionFailure(failure: Throwable?): List<Throwable> {
        assertEquals("The outer failure must retain the closed original AF owner", AutofocusReleaseException::class.java, failure?.javaClass)
        val primaryChain = boundedCauseChain(failure!!)
        assertTrue("The closed AF owner must retain its protocol cause", primaryChain.size >= 2)
        primaryChain.dropLast(1).forEach { owner ->
            assertEquals("Only typed AF owners may wrap the closed-session failure", AutofocusReleaseException::class.java, owner.javaClass)
        }
        val root = primaryChain.last()
        assertEquals("The closed original session must fail with the exact protocol type", PtpProtocolException::class.java, root.javaClass)
        assertEquals("PTP session is not open.", root.message)
        primaryChain.forEach { node ->
            assertTrue("A closed-owner retry must not hide extra suppressed evidence", node.suppressed.isEmpty())
        }
        return primaryChain
    }

    private fun assertRemoteReleaseFailure(
        failure: Throwable?,
        vararg expectedSuppressed: Throwable,
    ): List<Throwable> {
        assertEquals("The outer failure must own shutter release", ShutterReleaseException::class.java, failure?.javaClass)
        val primaryChain = boundedCauseChain(failure!!)
        assertTrue("A release owner must retain its PTP cause", primaryChain.size >= 2)
        // Coroutine recovery may copy ShutterReleaseException and retain the original as
        // its cause. No other wrapper or suppressed-only PTP response satisfies ownership.
        primaryChain.dropLast(1).forEach { owner ->
            assertEquals("Only typed release owners may wrap the primary PTP response", ShutterReleaseException::class.java, owner.javaClass)
        }
        val root = primaryChain.last()
        assertEquals("The primary root must be an exact PTP response failure", PtpResponseException::class.java, root.javaClass)
        val releaseFailure = root as PtpResponseException
        assertEquals(CanonEosOperationCode.REMOTE_RELEASE_OFF, releaseFailure.operationCode)
        assertEquals(PtpResponseCode.GENERAL_ERROR, releaseFailure.responseCode)
        expectedSuppressed.forEach { original ->
            assertTrue("The exact original failure must survive as suppressed evidence on the primary chain",
                suppressedEvidenceOnPrimaryChain(primaryChain).any { it === original })
        }
        return primaryChain
    }

    private fun boundedCauseChain(failure: Throwable): List<Throwable> {
        val chain = mutableListOf<Throwable>()
        var current: Throwable? = failure
        while (current != null) {
            val node = current
            assertTrue("Failure cause chains must stay bounded", chain.size < 32)
            assertFalse("Failure cause chains must not contain an identity cycle", chain.any { it === node })
            chain += node
            current = node.cause
        }
        return chain
    }

    private fun suppressedEvidenceOnPrimaryChain(primaryChain: List<Throwable>): List<Throwable> =
        primaryChain.flatMap { owner -> owner.suppressed.flatMap { boundedCauseChain(it) } }

    private fun assertReleaseFailureAssertionRejected(assertion: () -> Unit) {
        // Only synchronous, synthetic helper checks belong here, never backend/async work.
        val rejected = try {
            assertion()
            false
        } catch (_: AssertionError) {
            true
        }
        assertTrue("The malformed release failure must be rejected", rejected)
    }

    private fun usbBulbOffOnly(): List<Pair<Int, List<Long>>> = listOf(
        CanonEosOperationCode.REMOTE_RELEASE_OFF to listOf(2L),
        CanonEosOperationCode.REMOTE_RELEASE_OFF to listOf(1L),
    )

    private fun assertNoUsbCaptureObserved(backend: UsbPtpCameraBackend) {
        assertFalse(CameraFeature.STILL_CAPTURE in backend.observedFeatures())
        assertFalse(CameraFeature.BULB_EXPOSURE in backend.observedFeatures())
    }

    private suspend fun assertNoNewUsbPress(backend: UsbPtpCameraBackend, transport: CanonEosScriptedTransport) {
        val commands = transport.remoteShutterCommands()
        assertTrue(runCatching { backend.captureStill() }.exceptionOrNull() is ShutterReleaseException)
        assertTrue(runCatching { backend.halfPressShutter() }.exceptionOrNull() is ShutterReleaseException)
        assertTrue(runCatching { backend.startBulbExposure() }.exceptionOrNull() is ShutterReleaseException)
        assertEquals(commands, transport.remoteShutterCommands())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun TestScope.withUsbReleaseViewModel(
        transport: CanonEosScriptedTransport,
        block: suspend (CameraViewModel, CameraRepository, List<String?>) -> Unit,
    ) {
        // Plain JUnit, like the existing VM recovery suite. No product method is stubbed.
        // Disabling live frames avoids Android bitmap/native-clock paths in this witness.
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        var viewModel: CameraViewModel? = null
        try {
            val openedDevices = mutableListOf<String?>()
            val repository = CameraRepository(CameraBackendFactory(ptpTransportFactory = PtpTransportFactory { connection ->
                openedDevices += connection.deviceName
                check(connection.deviceName == "synthetic-usb-A")
                transport
            }))
            val owner = CameraViewModel(repository)
            viewModel = owner
            owner.setLiveViewAutoRefresh(false)
            testScheduler.runCurrent()
            owner.connectUsb("synthetic-usb-A", CANON_USB_VENDOR_ID, 0x1234)
            testScheduler.runCurrent()
            // Let only the original bounded empty-gallery review finish; never run an
            // unbounded advanceUntilIdle against the real background event poller.
            testScheduler.advanceTimeBy(3_000L)
            testScheduler.runCurrent()
            assertTrue(owner.uiState.value.connected)
            assertTrue(owner.uiState.value.pendingOperations.isEmpty())
            assertTrue(owner.uiState.value.supports(CameraFeature.MEDIA_BROWSER))
            assertFalse(owner.uiState.value.captureReviewLoading)
            assertNull(owner.uiState.value.captureReviewItem)
            assertNull(owner.uiState.value.captureFeedback)
            assertEquals(CaptureReviewStatus.IDLE, owner.uiState.value.captureReviewStatus)
            assertFalse(repository.isLiveViewRunning())
            block(owner, repository, openedDevices)
        } finally {
            try {
                viewModel?.let { owner ->
                    owner.disconnect()
                    testScheduler.runCurrent()
                    val scopeJob = requireNotNull(owner.viewModelScope.coroutineContext[Job])
                    owner.viewModelScope.cancel()
                    testScheduler.runCurrent()
                    assertTrue("USB release ViewModel scope did not finish teardown", scopeJob.isCompleted)
                }
            } finally {
                Dispatchers.resetMain()
            }
        }
    }

    @Test fun canonStillLostHalfPressResponseReleasesBothStagesWithoutFullPress() = runTest {
        val transport = CanonEosScriptedTransport(loseNextRemotePressResponseStage = 1L)
        val backend = UsbPtpCameraBackend(CameraConnection.AndroidUsbPtp("synthetic-usb-A"), PtpTransportFactory { transport })
        backend.initialize()

        val failure = runCatching { backend.captureStill() }.exceptionOrNull()

        assertTrue(failure === transport.remotePressResponseFailure)
        assertEquals(listOf(1L), transport.appliedRemotePressStages)
        assertEquals(listOf(
            CanonEosOperationCode.REMOTE_RELEASE_ON to listOf(1L, 0L),
            CanonEosOperationCode.REMOTE_RELEASE_OFF to listOf(2L),
            CanonEosOperationCode.REMOTE_RELEASE_OFF to listOf(1L),
        ), transport.remoteShutterCommands())
        assertEquals(listOf(2L, 1L), transport.acknowledgedRemoteReleaseStages)
        assertFalse(backend.status().shutterReleaseUnconfirmed == true)
        assertFalse(CameraFeature.STILL_CAPTURE in backend.observedFeatures())
        backend.close()
    }

    @Test fun canonStillLostFullPressResponseReleasesBothStagesWithoutPressReplay() = runTest {
        val transport = CanonEosScriptedTransport(loseNextRemotePressResponseStage = 2L)
        val backend = UsbPtpCameraBackend(CameraConnection.AndroidUsbPtp("synthetic-usb-A"), PtpTransportFactory { transport })
        backend.initialize()

        val failure = runCatching { backend.captureStill() }.exceptionOrNull()

        assertTrue(failure === transport.remotePressResponseFailure)
        assertEquals(listOf(1L, 2L), transport.appliedRemotePressStages)
        assertEquals("USB_STILL_LOST_FULL_RELEASE", listOf(
            CanonEosOperationCode.REMOTE_RELEASE_ON to listOf(1L, 0L),
            CanonEosOperationCode.REMOTE_RELEASE_ON to listOf(2L, 0L),
            CanonEosOperationCode.REMOTE_RELEASE_OFF to listOf(2L),
            CanonEosOperationCode.REMOTE_RELEASE_OFF to listOf(1L),
        ), transport.remoteShutterCommands())
        assertEquals(listOf(2L, 1L), transport.acknowledgedRemoteReleaseStages)
        assertFalse(backend.status().shutterReleaseUnconfirmed == true)
        assertFalse(CameraFeature.STILL_CAPTURE in backend.observedFeatures())
        backend.close()
    }

    @Test fun canonStillCancellationAwaitingFullPressResponseReleasesNonCancellably() = runTest {
        val transport = CanonEosScriptedTransport(
            gateNextFullRemotePressResponse = true,
            requireActiveRemoteReleaseReceipt = true,
        )
        val backend = UsbPtpCameraBackend(CameraConnection.AndroidUsbPtp("synthetic-usb-A"), PtpTransportFactory { transport })
        backend.initialize()
        var failure: Throwable? = null
        val capture = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { backend.captureStill() }.also { failure = it.exceptionOrNull() }
        }
        transport.fullRemotePressResponseAwaited.await()
        assertEquals(listOf(1L, 2L), transport.appliedRemotePressStages)

        capture.cancelAndJoin()

        assertTrue(capture.isCancelled)
        assertTrue(failure is kotlinx.coroutines.CancellationException)
        assertFalse(failure is ShutterReleaseException)
        assertEquals(listOf(
            CanonEosOperationCode.REMOTE_RELEASE_ON to listOf(1L, 0L),
            CanonEosOperationCode.REMOTE_RELEASE_ON to listOf(2L, 0L),
            CanonEosOperationCode.REMOTE_RELEASE_OFF to listOf(2L),
            CanonEosOperationCode.REMOTE_RELEASE_OFF to listOf(1L),
        ), transport.remoteShutterCommands())
        assertEquals(listOf(2L, 1L), transport.acknowledgedRemoteReleaseStages)
        assertFalse(backend.status().shutterReleaseUnconfirmed == true)
        assertFalse(CameraFeature.STILL_CAPTURE in backend.observedFeatures())
        backend.close()
    }

    @Test fun canonStillOff2FailureRetainsUnknownOwnerAndBlocksNewPresses() = runTest {
        val rejectedStages = mutableSetOf(2L)
        val transport = CanonEosScriptedTransport(rejectedRemoteReleaseStages = rejectedStages)
        val backend = UsbPtpCameraBackend(CameraConnection.AndroidUsbPtp("synthetic-usb-A"), PtpTransportFactory { transport })
        backend.initialize()

        val failure = runCatching { backend.captureStill() }.exceptionOrNull()

        assertTrue("USB_STILL_RELEASE_OWNER", failure is ShutterReleaseException)
        assertRemoteReleaseFailure(failure)
        assertEquals(listOf(
            CanonEosOperationCode.REMOTE_RELEASE_ON to listOf(1L, 0L),
            CanonEosOperationCode.REMOTE_RELEASE_ON to listOf(2L, 0L),
            CanonEosOperationCode.REMOTE_RELEASE_OFF to listOf(2L),
            CanonEosOperationCode.REMOTE_RELEASE_OFF to listOf(1L),
        ), transport.remoteShutterCommands())
        assertEquals(listOf(1L), transport.acknowledgedRemoteReleaseStages)
        assertTrue(backend.status().shutterReleaseUnconfirmed == true)
        val commandsBeforeRejectedPresses = transport.remoteShutterCommands()
        assertTrue(runCatching { backend.captureStill() }.isFailure)
        assertTrue(runCatching { backend.halfPressShutter() }.isFailure)
        assertTrue(runCatching { backend.startBulbExposure() }.isFailure)
        assertEquals(commandsBeforeRejectedPresses, transport.remoteShutterCommands())
        assertTrue(backend.status().shutterReleaseUnconfirmed == true)
        assertFalse(CameraFeature.STILL_CAPTURE in backend.observedFeatures())
        rejectedStages.clear()
        backend.close()
    }

    @Test fun canonStillOff1FailurePreservesOwnerAndOriginalLostPressError() = runTest {
        val rejectedStages = mutableSetOf(1L)
        val transport = CanonEosScriptedTransport(
            loseNextRemotePressResponseStage = 2L,
            rejectedRemoteReleaseStages = rejectedStages,
        )
        val backend = UsbPtpCameraBackend(CameraConnection.AndroidUsbPtp("synthetic-usb-A"), PtpTransportFactory { transport })
        backend.initialize()

        val failure = runCatching { backend.captureStill() }.exceptionOrNull()

        assertTrue(failure is ShutterReleaseException)
        assertRemoteReleaseFailure(failure, transport.remotePressResponseFailure)
        assertEquals(listOf(2L), transport.acknowledgedRemoteReleaseStages)
        assertEquals(listOf(listOf(2L), listOf(1L)), transport.remoteShutterCommands()
            .filter { it.first == CanonEosOperationCode.REMOTE_RELEASE_OFF }.map { it.second })
        assertTrue(backend.status().shutterReleaseUnconfirmed == true)
        assertFalse(CameraFeature.STILL_CAPTURE in backend.observedFeatures())
        rejectedStages.clear()
        backend.retryShutterRelease()
        assertFalse(backend.status().shutterReleaseUnconfirmed == true)
        backend.close()
    }

    @Test fun canonStillExplicitRetryUsesSavedOwnerOffOnlyUntilBothAcks() = runTest {
        val rejectedStages = mutableSetOf(2L)
        val transport = CanonEosScriptedTransport(
            loseNextRemotePressResponseStage = 2L,
            rejectedRemoteReleaseStages = rejectedStages,
        )
        var openedOwners = 0
        val backend = UsbPtpCameraBackend(CameraConnection.AndroidUsbPtp("synthetic-usb-A"), PtpTransportFactory {
            openedOwners += 1
            transport
        })
        backend.initialize()
        assertTrue(runCatching { backend.captureStill() }.exceptionOrNull() is ShutterReleaseException)
        assertTrue(backend.status().shutterReleaseUnconfirmed == true)
        val releaseOnly = listOf(
            CanonEosOperationCode.REMOTE_RELEASE_OFF to listOf(2L),
            CanonEosOperationCode.REMOTE_RELEASE_OFF to listOf(1L),
        )
        rejectedStages.clear(); rejectedStages += 1L
        val failedRetryStart = transport.sentContainers.size

        assertTrue(runCatching { backend.retryShutterRelease() }.exceptionOrNull() is ShutterReleaseException)

        assertEquals(releaseOnly, transport.sentContainers.drop(failedRetryStart)
            .map { it.code to it.parameters() })
        assertTrue(backend.status().shutterReleaseUnconfirmed == true)
        rejectedStages.clear()
        val successfulRetryStart = transport.sentContainers.size
        val acknowledgementsBeforeRetry = transport.acknowledgedRemoteReleaseStages.size

        backend.retryShutterRelease()

        assertEquals(releaseOnly, transport.sentContainers.drop(successfulRetryStart)
            .map { it.code to it.parameters() })
        assertEquals(listOf(2L, 1L), transport.acknowledgedRemoteReleaseStages.drop(acknowledgementsBeforeRetry))
        assertEquals(1, openedOwners)
        assertEquals(listOf(1L, 2L), transport.appliedRemotePressStages)
        assertFalse(backend.status().shutterReleaseUnconfirmed == true)
        assertFalse(CameraFeature.STILL_CAPTURE in backend.observedFeatures())
        val afterAcknowledgedRelease = transport.sentContainers.size
        backend.retryShutterRelease()
        assertEquals(afterAcknowledgedRelease, transport.sentContainers.size)
        backend.close()
    }

    @Test fun canonStillCloseRetriesSavedReleaseAndClosesTransportOnTypedFailure() = runTest {
        val transport = CanonEosScriptedTransport(
            loseNextRemotePressResponseStage = 2L,
            rejectedRemoteReleaseStages = mutableSetOf(1L),
        )
        val backend = UsbPtpCameraBackend(CameraConnection.AndroidUsbPtp("synthetic-usb-A"), PtpTransportFactory { transport })
        backend.initialize()
        assertTrue(runCatching { backend.captureStill() }.exceptionOrNull() is ShutterReleaseException)
        val closeStart = transport.sentContainers.size

        val closeFailure = runCatching { backend.close() }.exceptionOrNull()

        assertTrue(closeFailure is ShutterReleaseException)
        assertRemoteReleaseFailure(closeFailure)
        val closeCommands = transport.sentContainers.drop(closeStart)
        assertEquals(listOf(
            CanonEosOperationCode.REMOTE_RELEASE_OFF to listOf(2L),
            CanonEosOperationCode.REMOTE_RELEASE_OFF to listOf(1L),
        ), closeCommands.filter { it.code == CanonEosOperationCode.REMOTE_RELEASE_OFF }
            .map { it.code to it.parameters() })
        assertTrue(closeCommands.none { it.code == CanonEosOperationCode.REMOTE_RELEASE_ON })
        assertTrue(closeCommands.indexOfLast { it.code == CanonEosOperationCode.REMOTE_RELEASE_OFF } <
            closeCommands.indexOfFirst { it.code == PtpOperationCode.CLOSE_SESSION })
        assertTrue(transport.closed)
    }

    @Test fun canonStillRepositoryRetirementBlocksReplacementAfterBothCleanupFailures() = runTest {
        val transportA = CanonEosScriptedTransport(
            loseNextRemotePressResponseStage = 2L,
            rejectedRemoteReleaseStages = mutableSetOf(2L),
        )
        val transportB = CanonEosScriptedTransport()
        val openedDevices = mutableListOf<String?>()
        val repository = CameraRepository(CameraBackendFactory(ptpTransportFactory = PtpTransportFactory { connection ->
            openedDevices += connection.deviceName
            when (connection.deviceName) {
                "synthetic-usb-A" -> transportA
                "synthetic-usb-B" -> transportB
                else -> error("Unexpected synthetic USB owner")
            }
        }))
        repository.connectUsb("synthetic-usb-A", CANON_USB_VENDOR_ID, 0x1234, startLiveView = false)
        assertTrue(runCatching { repository.captureStill() }.exceptionOrNull() is ShutterReleaseException)
        assertTrue(repository.refreshStatus().shutterReleaseUnconfirmed == true)
        assertEquals(0L, repository.connectionRetirementRevision)
        val replacementStart = transportA.sentContainers.size

        val replacementFailure = runCatching {
            repository.connectUsb("synthetic-usb-B", CANON_USB_VENDOR_ID, 0x1235, startLiveView = false)
        }.exceptionOrNull()

        assertTrue(replacementFailure is ConnectionRetirementBlockedException)
        assertTrue(repository.connectionRetirementRevision > 0L)
        assertEquals(setOf(PreviousConnectionSafetyWarning.SHUTTER), repository.connectionRetirementSafetyWarnings)
        assertEquals(listOf("synthetic-usb-A"), openedDevices)
        assertTrue(transportB.sentContainers.isEmpty())
        assertTrue(transportA.closed)
        assertEquals(listOf(listOf(2L), listOf(1L)), transportA.sentContainers.drop(replacementStart)
            .filter { it.code == CanonEosOperationCode.REMOTE_RELEASE_OFF }.map { it.parameters() })
        val retainedRevision = repository.connectionRetirementRevision
        val retiredCommandCount = transportA.sentContainers.size
        assertTrue(runCatching {
            repository.connectUsb("synthetic-usb-B", CANON_USB_VENDOR_ID, 0x1235, startLiveView = false)
        }.exceptionOrNull() is ConnectionRetirementBlockedException)
        assertEquals(retainedRevision, repository.connectionRetirementRevision)
        assertEquals(setOf(PreviousConnectionSafetyWarning.SHUTTER), repository.connectionRetirementSafetyWarnings)
        assertEquals(retiredCommandCount, transportA.sentContainers.size)
        assertEquals(listOf("synthetic-usb-A"), openedDevices)
        assertTrue(transportB.sentContainers.isEmpty())
    }

    @Test fun cancelledTransportAcquisitionClosesHandleBeforeAnyPtpCommand() = runTest {
        val transport = ScriptedTransport(advertiseCapture = false)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val backend = UsbPtpCameraBackend(CameraConnection.AndroidUsbPtp("synthetic-usb"), PtpTransportFactory {
            entered.complete(Unit)
            withContext(kotlinx.coroutines.NonCancellable) { release.await() }
            transport
        })
        val attempt = launch(start = CoroutineStart.UNDISPATCHED) { backend.initialize() }
        entered.await(); attempt.cancel(); release.complete(Unit); attempt.join()
        assertTrue(transport.closed)
        assertTrue(transport.sentContainers.isEmpty())
    }

    @Test fun cancelledUsbStopAfterAckKeepsSameSessionStopRouteWhenCapabilitiesDisappear() = runTest {
        val transport = CanonEosScriptedTransport(advertiseRecordingRead = true)
        val backend = UsbPtpCameraBackend(CameraConnection.AndroidUsbPtp("synthetic-usb"), PtpTransportFactory { transport })
        backend.initialize(); backend.capabilities(); backend.startRecording()
        transport.gateNextRecordingRead()
        val cancelled = RecordingRequestEvidence(RecordingCommand.STOP)
        val operation = async(start = CoroutineStart.UNDISPATCHED) { withContext(cancelled) { backend.stopRecording() } }
        assertEquals(RecordingResponseEvidence.RESPONSE_RECEIVED, cancelled.responseEvidence())
        operation.cancelAndJoin()
        transport.suppressRecordingReads = true
        transport.queueEvent(eosAvailableValues(CanonEosPropertyCode.EVF_RECORD_STATUS) + eosBlock(0, byteArrayOf()))
        backend.status()
        assertFalse(backend.capabilities().matrix.supports(CameraFeature.VIDEO_RECORDING))
        val retry = RecordingRequestEvidence(RecordingCommand.STOP)
        assertTrue(runCatching { withContext(retry) { backend.stopRecording() } }.exceptionOrNull() is RecordingStatusReadbackException)
        assertTrue(retry.attempted)
        assertEquals(RecordingResponseEvidence.RESPONSE_RECEIVED, retry.responseEvidence())
        val writes = transport.sentContainers.filter { it.type == PtpContainerType.DATA &&
            it.code == CanonEosOperationCode.SET_DEVICE_PROP_VALUE_EX && it.payloadU32(4)?.toInt() == CanonEosPropertyCode.EVF_RECORD_STATUS }
        assertEquals(3, writes.size)
        backend.close()
    }

    @Test fun authoritativeUsbTrueRetainsStopAfterCapabilityWithdrawalForReadAndNoOpStart() = runTest {
        for (noOpStart in listOf(false, true)) {
            val transport = CanonEosScriptedTransport(advertiseRecordingRead = true)
            val backend = UsbPtpCameraBackend(CameraConnection.AndroidUsbPtp("synthetic-usb"), PtpTransportFactory { transport })
            backend.initialize(); backend.capabilities()
            transport.setRecordingForTest(true)
            backend.status()
            if (noOpStart) {
                val evidence = RecordingRequestEvidence(RecordingCommand.START)
                withContext(evidence) { backend.startRecording() }
                assertEquals(RecordingResponseEvidence.NOT_REQUIRED, evidence.responseEvidence())
                assertEquals(true, evidence.observation?.recording)
            } else assertEquals(true, backend.recordingObservation()?.recording)
            transport.queueEvent(eosAvailableValues(CanonEosPropertyCode.EVF_RECORD_STATUS) + eosBlock(0, byteArrayOf()))
            backend.status()
            assertFalse(backend.capabilities().matrix.supports(CameraFeature.VIDEO_RECORDING))
            val evidence = RecordingRequestEvidence(RecordingCommand.STOP)
            withContext(evidence) { backend.stopRecording() }
            assertEquals(RecordingResponseEvidence.RESPONSE_RECEIVED, evidence.responseEvidence())
            assertEquals(false, evidence.observation?.recording)
            val writes = transport.sentContainers.filter { it.type == PtpContainerType.DATA &&
                it.code == CanonEosOperationCode.SET_DEVICE_PROP_VALUE_EX && it.payloadU32(4)?.toInt() == CanonEosPropertyCode.EVF_RECORD_STATUS }
            assertEquals(1, writes.size)
            backend.close()
        }
    }

    @Test fun usbRecordingReadAndAlreadyStoppedNoOpUseAdvertisedExactPropertyReadOnly() = runTest {
        val transport = CanonEosScriptedTransport(advertiseRecordingRead = true)
        val backend = UsbPtpCameraBackend(CameraConnection.AndroidUsbPtp("synthetic-usb"), PtpTransportFactory { transport })
        backend.initialize(); backend.capabilities()
        val before = transport.sentContainers.size
        val observed = backend.recordingObservation()
        assertEquals(false, observed?.recording)
        val commands = transport.sentContainers.drop(before).filter { it.type == PtpContainerType.COMMAND }
        assertEquals(listOf(CanonEosOperationCode.GET_EVENT, CanonEosOperationCode.REQUEST_DEVICE_PROP_VALUE,
            CanonEosOperationCode.GET_EVENT), commands.map { it.code })
        assertEquals(CanonEosPropertyCode.EVF_RECORD_STATUS.toLong(), commands[1].parameters().single())
        val evidence = RecordingRequestEvidence(RecordingCommand.STOP)
        withContext(evidence) { backend.stopRecording() }
        assertEquals(RecordingResponseEvidence.NOT_REQUIRED, evidence.responseEvidence())
        assertFalse(evidence.attempted)
        assertEquals(false, evidence.observation?.recording)
        assertTrue(transport.sentContainers.none { it.type == PtpContainerType.DATA &&
            it.code == CanonEosOperationCode.SET_DEVICE_PROP_VALUE_EX && it.payloadU32(4)?.toInt() == CanonEosPropertyCode.EVF_RECORD_STATUS })
        backend.close()
    }

    @Test fun usbMissingAdvertisedRecordingReaderNeverTreatsQueueDrainAsFresh() = runTest {
        val transport = CanonEosScriptedTransport(advertiseRecordingRead = false)
        val backend = UsbPtpCameraBackend(CameraConnection.AndroidUsbPtp("synthetic-usb"), PtpTransportFactory { transport })
        backend.initialize(); backend.capabilities()
        val before = transport.sentContainers.size
        assertNull(backend.recordingObservation())
        assertEquals(before, transport.sentContainers.size)
        val evidence = RecordingRequestEvidence(RecordingCommand.STOP)
        assertTrue(runCatching { withContext(evidence) { backend.stopRecording() } }.exceptionOrNull() is RecordingStatusReadbackException)
        assertTrue(evidence.attempted)
        assertEquals(RecordingResponseEvidence.RESPONSE_RECEIVED, evidence.responseEvidence())
        assertNull(evidence.observation)
        backend.close()
    }

    @Test fun lostUsbStartAndMissingEvfStillSendsOneExplicitStopDespiteCachedFalse() = runTest {
        val transport = CanonEosScriptedTransport(movieRecordingReadback = false, loseFirstMovieResponse = true)
        val backend = UsbPtpCameraBackend(CameraConnection.AndroidUsbPtp("synthetic-usb"), PtpTransportFactory { transport })
        backend.initialize(); backend.capabilities()
        val start = RecordingRequestEvidence(RecordingCommand.START)
        assertTrue(runCatching { withContext(start) { backend.startRecording() } }.isFailure)
        assertEquals(RecordingResponseEvidence.UNKNOWN, start.responseEvidence())
        assertEquals(false, backend.status().recording)
        val stop = RecordingRequestEvidence(RecordingCommand.STOP)
        assertTrue(runCatching { withContext(stop) { backend.stopRecording() } }.exceptionOrNull() is RecordingStatusReadbackException)
        val writes = transport.sentContainers.filter { it.type == PtpContainerType.DATA &&
            it.code == CanonEosOperationCode.SET_DEVICE_PROP_VALUE_EX && it.payloadU32(4)?.toInt() == CanonEosPropertyCode.EVF_RECORD_STATUS }
        assertEquals(2, writes.size)
        assertEquals(CanonEosPtp.MOVIE_RECORD_TARGET_CARD, writes[0].payloadU32(8)?.and(0xFFFF))
        assertEquals(CanonEosPtp.MOVIE_RECORD_TARGET_NONE, writes[1].payloadU32(8)?.and(0xFFFF))
        assertEquals(RecordingResponseEvidence.RESPONSE_RECEIVED, stop.responseEvidence())
        assertNull(stop.observation)
        backend.close()
    }

    @Test fun maintenanceUsbClockRetainsEpochOnlyProofAndRecoveryUsesGetEventOnly() = runTest {
        val transport = CanonEosScriptedTransport()
        val backend = UsbPtpCameraBackend(CameraConnection.AndroidUsbPtp("synthetic-usb"), PtpTransportFactory { transport })
        backend.initialize(); backend.capabilities()
        val request = MaintenanceRequest(MaintenanceAction.CLOCK_SYNC, MaintenanceClockTarget(TEST_CLOCK_EPOCH_SECONDS * 1_000, 28_800, false))
        val access = backend.maintenanceAccess(request, null)
        val attempt = dev.openeos.control.ui.MaintenanceAttempt(dev.openeos.control.ui.MaintenanceDraft(
            dev.openeos.control.ui.MaintenanceOwner(Any(), 1), "synthetic", request), access, { true }, publish = {})
        attempt.run()
        assertEquals(MaintenanceCommandEvidence.RESPONSE_RECEIVED, attempt.snapshot().evidence.command)
        assertEquals(MaintenanceClockEvidence.MATCHED, attempt.snapshot().evidence.clockRead)
        assertNull(attempt.snapshot().evidence.clockReference?.utcOffsetMinutes)
        assertNull(attempt.snapshot().evidence.clockReference?.daylightSaving)
        val before = transport.sentContainers.size
        attempt.recover()
        assertTrue(transport.sentContainers.drop(before).all { it.code == CanonEosOperationCode.GET_EVENT })
        assertEquals(MaintenanceClockEvidence.MATCHED, attempt.snapshot().evidence.clockRead)
        backend.close()
    }

    @Test fun maintenanceUsbDoesNotPrepareRetiredSessionOrInventCleaningSupport() = runTest {
        val transport = CanonEosScriptedTransport()
        val backend = UsbPtpCameraBackend(CameraConnection.AndroidUsbPtp("synthetic-usb"), PtpTransportFactory { transport })
        backend.initialize(); backend.capabilities()
        val request = MaintenanceRequest(MaintenanceAction.CLOCK_SYNC, MaintenanceClockTarget(TEST_CLOCK_EPOCH_SECONDS * 1_000, 0, false))
        val access = backend.maintenanceAccess(request, null)
        assertTrue(runCatching { backend.maintenanceAccess(MaintenanceRequest(MaintenanceAction.SENSOR_CLEANING), null) }.isFailure)
        backend.close(); val before = transport.sentContainers.size
        assertTrue(runCatching { access.read(request) }.isFailure)
        assertEquals(before, transport.sentContainers.size)
    }

    @Test
    fun shootingSettingStandardWriteHasOneMutationAndFreshPropertyRead() = runTest {
        val transport = ScriptedTransport(advertiseCapture = false)
        val backend = UsbPtpCameraBackend(CameraConnection.AndroidUsbPtp("SYNTHETIC"), PtpTransportFactory { transport })
        backend.initialize()
        val request = ShootingSettingRequest("iso", "800")
        val evidence = ShootingSettingEvidence(request)
        val before = transport.sentContainers.size
        backend.writeShootingSetting(request, evidence)
        assertEquals(ShootingSettingWriteEvidence.RESPONSE_RECEIVED, evidence.snapshot().writeEvidence)
        val commands = transport.sentContainers.drop(before).filter { it.type == PtpContainerType.COMMAND }
        assertEquals(1, commands.count { it.code == PtpOperationCode.SET_DEVICE_PROP_VALUE })
        assertTrue(commands.any { it.code == PtpOperationCode.GET_DEVICE_PROP_DESC })
        val readStart = transport.sentContainers.size
        assertEquals("800", backend.readShootingSetting(request).value)
        val reads = transport.sentContainers.drop(readStart).filter { it.type == PtpContainerType.COMMAND }
        assertEquals(listOf(PtpOperationCode.GET_DEVICE_PROP_VALUE), reads.map { it.code })
    }

    @Test
    fun canonWithoutExplicitPropertyReadCannotVerifyOptimisticCache() = runTest {
        val transport = CanonEosScriptedTransport(advertiseTextMetadata = false, advertiseLensName = false)
        val backend = UsbPtpCameraBackend(CameraConnection.AndroidUsbPtp("SYNTHETIC"), PtpTransportFactory { transport })
        backend.initialize()
        backend.capabilities()
        val request = ShootingSettingRequest("iso", "800")
        val evidence = ShootingSettingEvidence(request)
        backend.writeShootingSetting(request, evidence)
        assertEquals(ShootingSettingWriteEvidence.RESPONSE_RECEIVED, evidence.snapshot().writeEvidence)
        val before = transport.sentContainers.size
        assertTrue(runCatching { backend.readShootingSetting(request) }.isFailure)
        assertEquals(before, transport.sentContainers.size)
    }

    @Test
    fun unknownUsbSettingFailsWithoutMutationOrReadFanout() = runTest {
        val transport = ScriptedTransport(advertiseCapture = false)
        val backend = UsbPtpCameraBackend(CameraConnection.AndroidUsbPtp("SYNTHETIC"), PtpTransportFactory { transport })
        backend.initialize()
        val request = ShootingSettingRequest("unknownsetting", "800")
        val evidence = ShootingSettingEvidence(request)
        val before = transport.sentContainers.size
        assertTrue(runCatching { backend.writeShootingSetting(request, evidence) }.isFailure)
        assertEquals(ShootingSettingWriteEvidence.NOT_SENT, evidence.snapshot().writeEvidence)
        assertEquals(before, transport.sentContainers.size)
    }

    @Test
    fun backendExposesOnlyAdvertisedStandardOperationsAndRunsMediaPath() = runTest {
        val transport = ScriptedTransport(advertiseCapture = true)
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3", CANON_USB_VENDOR_ID, 0x1234),
            transportFactory = PtpTransportFactory { transport },
        )

        backend.initialize()
        val info = backend.info()
        val status = backend.status()
        val capabilities = backend.capabilities()
        val exposureStatus = backend.setExposure(iso = "800", shutter = "1/50", aperture = "2.8")
        val whiteBalanceStatus = backend.setWhiteBalance("daylight")
        val media = backend.listMedia()
        val mediaInfo = backend.mediaInfo(media.single())
        val thumbnail = backend.mediaThumbnail(media.single())
        val preview = backend.mediaPreview(media.single())
        val output = ByteArrayOutputStream()
        val progress = mutableListOf<CameraMediaTransferProgress>()
        val download = backend.downloadMedia(media.single(), output, progress::add)
        val protectedMedia = backend.setMediaProtection(mediaInfo, enabled = true)
        val unprotectedMedia = backend.setMediaProtection(protectedMedia, enabled = false)
        backend.deleteMedia(media.single())
        backend.captureStill()
        val observedFeatures = backend.observedFeatures()
        backend.close()

        assertEquals("Canon EOS R6 Mark III", info.model)
        assertEquals("ptp-usb/1.00", info.api)
        assertEquals(true, status.mediaAvailable)
        assertEquals(64L * 1024L * 1024L * 1024L, status.storageTotalBytes)
        assertEquals(32L * 1024L * 1024L * 1024L, status.storageFreeBytes)
        assertEquals(1_234L, status.storageFreeImages)
        assertEquals(1, status.storageDeviceCount)
        assertEquals(82, status.batteryLevel)
        assertEquals("400", status.exposure.iso)
        assertTrue(status.rawStorageJson.contains("EOS_CARD"))
        assertTrue(status.rawTransportJson.contains("\"vendorExtensionId\":\"0x0000000B\""))
        assertTrue(status.rawTransportJson.contains("\"code\":\"0x500F\""))
        assertTrue(status.rawTransportJson.contains("\"writable\":true"))
        assertTrue(capabilities.matrix.supports(CameraFeature.USB_DIAGNOSTICS))
        assertTrue(capabilities.matrix.supports(CameraFeature.STORAGE_STATUS))
        assertTrue(capabilities.matrix.supports(CameraFeature.MEDIA_BROWSER))
        assertTrue(capabilities.matrix.supports(CameraFeature.MEDIA_THUMBNAIL))
        assertTrue(capabilities.matrix.supports(CameraFeature.MEDIA_PREVIEW))
        assertTrue(capabilities.matrix.supports(CameraFeature.MEDIA_DOWNLOAD))
        assertTrue(capabilities.matrix.supports(CameraFeature.MEDIA_DELETE))
        assertTrue(capabilities.matrix.supports(CameraFeature.MEDIA_PROTECT))
        assertTrue(capabilities.matrix.supports(CameraFeature.STILL_CAPTURE))
        assertTrue(capabilities.matrix.supports(CameraFeature.BATTERY_STATUS))
        assertTrue(capabilities.matrix.supports(CameraFeature.EXPOSURE_CONTROL))
        assertTrue(capabilities.matrix.supports(CameraFeature.WHITE_BALANCE_CONTROL))
        assertFalse(capabilities.matrix.supports(CameraFeature.LIVE_VIEW))
        assertEquals("PTP GetDeviceInfo", capabilities.evidence.source)
        assertTrue("0x100E" in capabilities.evidence.advertisedCommands)
        assertTrue("iso" in capabilities.evidence.writableSettings)
        assertEquals(listOf("100", "400", "800"), capabilities.iso)
        assertEquals(listOf("1/50", "1/25"), capabilities.shutter)
        assertEquals(listOf("2.8", "4"), capabilities.aperture)
        assertEquals("800", exposureStatus.exposure.iso)
        assertEquals("daylight", whiteBalanceStatus.exposure.whiteBalance)
        assertTrue(
            observedFeatures.containsAll(
                setOf(
                    CameraFeature.USB_DIAGNOSTICS,
                    CameraFeature.CAMERA_IDENTITY,
                    CameraFeature.BATTERY_STATUS,
                    CameraFeature.STORAGE_STATUS,
                    CameraFeature.EXPOSURE_CONTROL,
                    CameraFeature.WHITE_BALANCE_CONTROL,
                    CameraFeature.MEDIA_BROWSER,
                    CameraFeature.MEDIA_THUMBNAIL,
                    CameraFeature.MEDIA_PREVIEW,
                    CameraFeature.MEDIA_DOWNLOAD,
                    CameraFeature.MEDIA_DELETE,
                    CameraFeature.MEDIA_PROTECT,
                    CameraFeature.STILL_CAPTURE,
                ),
            ),
        )
        assertEquals("IMG_0042.JPG", media.single().name)
        assertEquals("2026-07-21 14:30:25", media.single().captureTime)
        assertEquals("image/jpeg", media.single().contentType)
        assertEquals(6000, media.single().widthPixels)
        assertEquals(4000, media.single().heightPixels)
        assertEquals(false, mediaInfo.protected)
        assertEquals(true, protectedMedia.protected)
        assertEquals(false, unprotectedMedia.protected)
        assertArrayEquals(THUMBNAIL_BYTES, thumbnail.bytes)
        assertEquals("image/jpeg", thumbnail.contentType)
        assertTrue(media.single().previewAvailable)
        assertArrayEquals(OBJECT_BYTES, preview.bytes)
        assertEquals("image/jpeg", preview.contentType)
        assertArrayEquals(OBJECT_BYTES, output.toByteArray())
        assertEquals(OBJECT_BYTES.size.toLong(), download.bytesTransferred)
        assertEquals(OBJECT_BYTES.size.toLong(), progress.last().bytesTransferred)
        assertArrayEquals(
            byteArrayOf(0x42, 0, 0, 0, 0, 0, 0, 0),
            transport.sentContainers.single {
                it.type == PtpContainerType.COMMAND && it.code == PtpOperationCode.DELETE_OBJECT
            }.payload,
        )
        assertEquals(
            listOf(
                byteArrayOf(0x42, 0, 0, 0, 1, 0, 0, 0).toList(),
                byteArrayOf(0x42, 0, 0, 0, 0, 0, 0, 0).toList(),
            ),
            transport.sentContainers.filter {
                it.type == PtpContainerType.COMMAND && it.code == PtpOperationCode.SET_OBJECT_PROTECTION
            }.map { it.payload.toList() },
        )
        assertTrue(PtpOperationCode.INITIATE_CAPTURE in transport.sentOperations)
        assertArrayEquals(
            ByteArray(8),
            transport.sentContainers.single { it.code == PtpOperationCode.INITIATE_CAPTURE }.payload,
        )
        assertTrue(
            transport.sentContainers.any {
                it.type == PtpContainerType.DATA &&
                    it.code == PtpOperationCode.SET_DEVICE_PROP_VALUE &&
                    it.payload.contentEquals(byteArrayOf(0x20, 0x03))
            }
        )
        assertTrue(transport.closed)
    }

    @Test
    fun captureRemainsPlannedWhenDeviceInfoDoesNotAdvertiseInitiateCapture() = runTest {
        val transport = ScriptedTransport(advertiseCapture = false)
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
        )

        backend.initialize()
        val capabilities = backend.capabilities()

        assertFalse(capabilities.matrix.supports(CameraFeature.STILL_CAPTURE))
        assertTrue(capabilities.matrix.isPlanned(CameraFeature.STILL_CAPTURE))
        backend.close()
    }

    @Test
    fun mediaDeletionRemainsUnavailableWithoutAdvertisedDeleteObject() = runTest {
        val transport = ScriptedTransport(advertiseCapture = false, advertiseDelete = false)
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
        )
        backend.initialize()

        val capabilities = backend.capabilities()
        val failure = runCatching {
            backend.deleteMedia(CameraMediaItem("ptp:00000042", "IMG_0042.JPG", "image"))
        }.exceptionOrNull()

        assertFalse(capabilities.matrix.supports(CameraFeature.MEDIA_DELETE))
        assertTrue(capabilities.matrix.isPlanned(CameraFeature.MEDIA_DELETE))
        assertTrue(failure is UnsupportedOperationException)
        assertFalse(PtpOperationCode.DELETE_OBJECT in transport.sentOperations)
        backend.close()
    }

    @Test
    fun localCancellationAtUsbDispatchBoundaryDoesNotSendOrAbortSession() = runTest {
        val transport = ScriptedTransport(advertiseCapture = false, advertiseUpload = true)
        val backend = UsbPtpCameraBackend(CameraConnection.AndroidUsbPtp("synthetic-usb-upload"),
            transportFactory = PtpTransportFactory { transport })
        backend.initialize()
        val attempt = MediaUploadAttempt().also { it.cancel() }
        val failure = runCatching {
            backend.uploadMedia("SYNTHETIC.JPG", 1, "image/jpeg", ByteArrayInputStream(byteArrayOf(7)),
                evidence = MediaUploadEvidence(attempt::beforeDispatch, attempt::confirm))
        }.exceptionOrNull()
        assertTrue(failure is kotlinx.coroutines.CancellationException)
        assertEquals(MediaUploadStatus.NOT_SENT, attempt.finish())
        assertFalse(PtpOperationCode.SEND_OBJECT_INFO in transport.sentOperations)
        assertFalse(transport.closed)
        backend.close()
    }

    @Test
    fun mediaUploadRequiresAdvertisedOperationsAndVerifiesExactObjectInfo() = runTest {
        val transport = ScriptedTransport(advertiseCapture = false, advertiseUpload = true)
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3-upload"),
            transportFactory = PtpTransportFactory { transport },
        )
        val bytes = "phone-to-camera".toByteArray()
        val progress = mutableListOf<CameraMediaTransferProgress>()
        val attempt = MediaUploadAttempt()
        backend.initialize()

        val capabilities = backend.capabilities()
        val result = backend.uploadMedia(
            name = "PHONE_0001.JPG",
            sizeBytes = bytes.size.toLong(),
            contentType = "image/jpeg",
            source = ByteArrayInputStream(bytes),
            evidence = MediaUploadEvidence(attempt::beforeDispatch, attempt::confirm),
            onProgress = progress::add,
        )

        attempt.cancel()
        assertEquals(MediaUploadStatus.CONFIRMED, attempt.finish())
        assertEquals(result, attempt.confirmedResult())
        assertTrue(capabilities.matrix.supports(CameraFeature.MEDIA_UPLOAD))
        assertEquals("PHONE_0001.JPG", result.item.name)
        assertEquals(bytes.size.toLong(), result.item.sizeBytes)
        assertEquals(bytes.size.toLong(), result.bytesTransferred)
        assertEquals(bytes.size.toLong(), progress.last().bytesTransferred)
        assertTrue(CameraFeature.MEDIA_UPLOAD in backend.observedFeatures())
        assertTrue(PtpOperationCode.SEND_OBJECT_INFO in transport.sentOperations)
        assertTrue(PtpOperationCode.SEND_OBJECT in transport.sentOperations)
        assertArrayEquals(
            bytes,
            transport.sentContainers.last {
                it.type == PtpContainerType.DATA && it.code == PtpOperationCode.SEND_OBJECT
            }.payload,
        )
        backend.close()
    }

    @Test
    fun failedMediaUploadAbortsTransportAndRequiresReconnect() = runTest {
        val transport = ScriptedTransport(advertiseCapture = false, advertiseUpload = true)
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3-short-upload"),
            transportFactory = PtpTransportFactory { transport },
        )
        backend.initialize()

        val attempt = MediaUploadAttempt()
        val failure = runCatching {
            backend.uploadMedia(
                name = "PHONE_0002.JPG",
                sizeBytes = 2,
                contentType = "image/jpeg",
                source = ByteArrayInputStream(byteArrayOf(1)),
                evidence = MediaUploadEvidence(attempt::beforeDispatch, attempt::confirm),
                onProgress = {},
            )
        }.exceptionOrNull()
        backend.close()

        assertEquals(MediaUploadStatus.UNCERTAIN, attempt.finish())
        assertTrue(failure is PtpProtocolException)
        assertTrue(failure?.message.orEmpty().contains("reconnect"))
        assertTrue(transport.closed)
        assertTrue(PtpOperationCode.SEND_OBJECT in transport.sentOperations)
        assertFalse(PtpOperationCode.CLOSE_SESSION in transport.sentOperations)
    }

    @Test
    fun mediaProtectionRemainsUnavailableWithoutAdvertisedSetObjectProtection() = runTest {
        val transport = ScriptedTransport(advertiseCapture = false, advertiseProtection = false)
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3-no-protection"),
            transportFactory = PtpTransportFactory { transport },
        )
        backend.initialize()

        val capabilities = backend.capabilities()
        val failure = runCatching {
            backend.setMediaProtection(
                CameraMediaItem("ptp:00000042", "IMG_0042.JPG", "image", protected = false),
                enabled = true,
            )
        }.exceptionOrNull()

        assertFalse(capabilities.matrix.supports(CameraFeature.MEDIA_PROTECT))
        assertTrue(capabilities.matrix.isPlanned(CameraFeature.MEDIA_PROTECT))
        assertTrue(failure is UnsupportedOperationException)
        assertFalse(PtpOperationCode.SET_OBJECT_PROTECTION in transport.sentOperations)
        backend.close()
    }

    @Test
    fun mediaProtectionRequiresCompleteAdvertisedMediaBrowser() = runTest {
        val transport = ScriptedTransport(
            advertiseCapture = false,
            advertiseObjectInfo = false,
        )
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3-incomplete-media-browser"),
            transportFactory = PtpTransportFactory { transport },
        )
        backend.initialize()

        val failure = runCatching {
            backend.setMediaProtection(
                CameraMediaItem("ptp:00000042", "IMG_0042.JPG", "image", protected = false),
                enabled = true,
            )
        }.exceptionOrNull()

        assertFalse(backend.capabilities().matrix.supports(CameraFeature.MEDIA_PROTECT))
        assertTrue(failure is UnsupportedOperationException)
        assertFalse(PtpOperationCode.SET_OBJECT_PROTECTION in transport.sentOperations)
        backend.close()
    }

    @Test
    fun mediaProtectionNeverSendsPtpForHostCapturedMedia() = runTest {
        val transport = ScriptedTransport(advertiseCapture = false)
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3-host-protection"),
            transportFactory = PtpTransportFactory { transport },
            hostCaptureStore = MemoryHostCaptureStore(),
        )
        backend.initialize()

        val failure = runCatching {
            backend.setMediaProtection(
                CameraMediaItem("memory-host:IMG_0042.JPG", "IMG_0042.JPG", "image"),
                enabled = true,
            )
        }.exceptionOrNull()

        assertTrue(backend.capabilities().matrix.supports(CameraFeature.MEDIA_PROTECT))
        assertTrue(failure is UnsupportedOperationException)
        assertFalse(PtpOperationCode.SET_OBJECT_PROTECTION in transport.sentOperations)
        assertFalse(CameraFeature.MEDIA_PROTECT in backend.observedFeatures())
        backend.close()
    }

    @Test
    fun mediaInfoKeepsReservedProtectionStatusUnknown() = runTest {
        val transport = ScriptedTransport(
            advertiseCapture = false,
            initialProtectionStatus = 0xFFFF,
        )
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3-unknown-protection"),
            transportFactory = PtpTransportFactory { transport },
        )
        backend.initialize()

        val item = backend.listMedia().single()
        val refreshed = backend.mediaInfo(item)

        assertEquals(null, item.protected)
        assertEquals(null, refreshed.protected)
        assertFalse(CameraFeature.MEDIA_PROTECT in backend.observedFeatures())
        backend.close()
    }

    @Test
    fun mediaProtectionRejectsCommandFailureAndMismatchedReadback() = runTest {
        val rejectedTransport = ScriptedTransport(advertiseCapture = false, rejectProtection = true)
        val rejectedBackend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3-protection-rejected"),
            transportFactory = PtpTransportFactory { rejectedTransport },
        )
        rejectedBackend.initialize()

        val rejected = runCatching {
            rejectedBackend.setMediaProtection(
                CameraMediaItem("ptp:00000042", "IMG_0042.JPG", "image", protected = false),
                enabled = true,
            )
        }.exceptionOrNull()

        assertTrue(rejected is PtpResponseException)
        assertFalse(CameraFeature.MEDIA_PROTECT in rejectedBackend.observedFeatures())
        rejectedBackend.close()

        val mismatchTransport = ScriptedTransport(
            advertiseCapture = false,
            protectionReadbackMatches = false,
        )
        val mismatchBackend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3-protection-mismatch"),
            transportFactory = PtpTransportFactory { mismatchTransport },
        )
        mismatchBackend.initialize()

        val mismatch = runCatching {
            mismatchBackend.setMediaProtection(
                CameraMediaItem("ptp:00000042", "IMG_0042.JPG", "image", protected = false),
                enabled = true,
            )
        }.exceptionOrNull()

        assertTrue(mismatch is PtpProtocolException)
        assertTrue(mismatch?.message.orEmpty().contains("ProtectionStatus=1"))
        assertEquals(
            3,
            mismatchTransport.sentOperations.count { it == PtpOperationCode.GET_OBJECT_INFO },
        )
        assertFalse(CameraFeature.MEDIA_PROTECT in mismatchBackend.observedFeatures())
        mismatchBackend.close()
    }

    @Test
    fun mediaRatingRequiresValidatedMtpDescriptorAndExactReadback() = runTest {
        val transport = ScriptedTransport(
            advertiseCapture = false,
            advertiseRating = true,
            initialRatingWireValue = 40,
        )
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3-rating"),
            transportFactory = PtpTransportFactory { transport },
        )
        backend.initialize()

        val beforeMedia = backend.capabilities()
        val item = backend.listMedia().single()
        val afterMedia = backend.capabilities()
        val protected = backend.setMediaProtection(item, enabled = true)
        val rated = backend.setMediaRating(protected, 5)

        assertFalse(beforeMedia.matrix.supports(CameraFeature.MEDIA_RATING))
        assertTrue(beforeMedia.matrix.isPlanned(CameraFeature.MEDIA_RATING))
        assertEquals(2, item.rating)
        assertEquals(true, item.ratingWritable)
        assertTrue(afterMedia.matrix.supports(CameraFeature.MEDIA_RATING))
        assertEquals(2, protected.rating)
        assertEquals(true, protected.ratingWritable)
        assertEquals(5, rated.rating)
        assertEquals(true, rated.ratingWritable)
        assertEquals("Storage 00010001", item.folder?.label)
        assertEquals(item.folder, protected.folder)
        assertEquals(item.folder, rated.folder)
        assertTrue(CameraFeature.MEDIA_RATING in backend.observedFeatures())
        val setContainers = transport.sentContainers.filter { it.code == PtpOperationCode.SET_OBJECT_PROP_VALUE }
        assertEquals(listOf(PtpContainerType.COMMAND, PtpContainerType.DATA), setContainers.map(PtpContainer::type))
        assertArrayEquals(
            byteArrayOf(0x42, 0, 0, 0, 0x8A.toByte(), 0xDC.toByte(), 0, 0),
            setContainers.first().payload,
        )
        assertArrayEquals(byteArrayOf(100, 0), setContainers.last().payload)
        assertTrue(
            transport.sentContainers
                .filter { it.type == PtpContainerType.COMMAND && it.code == PtpOperationCode.GET_OBJECT_PROP_VALUE }
                .all { container -> transport.run { container.parameterU32() == OBJECT_HANDLE } },
        )
        backend.close()
    }

    @Test
    fun mediaRatingRevalidatesTheFormatContractOnEveryMediaRefresh() = runTest {
        val transport = ScriptedTransport(
            advertiseCapture = false,
            advertiseRating = true,
            initialRatingWireValue = 20,
        )
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3-rating-refresh"),
            transportFactory = PtpTransportFactory { transport },
        )
        backend.initialize()

        assertEquals(1, backend.listMedia().single().rating)
        assertEquals(1, backend.listMedia().single().rating)

        assertEquals(
            2,
            transport.sentOperations.count { it == PtpOperationCode.GET_OBJECT_PROPS_SUPPORTED },
        )
        assertEquals(
            2,
            transport.sentOperations.count { it == PtpOperationCode.GET_OBJECT_PROP_DESC },
        )
        backend.close()
    }

    @Test
    fun mediaRatingRejectsReadonlyAndNonstandardDescriptorsWithoutWriting() = runTest {
        val readonlyTransport = ScriptedTransport(
            advertiseCapture = false,
            advertiseRating = true,
            ratingWritable = false,
        )
        val readonlyBackend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3-rating-readonly"),
            transportFactory = PtpTransportFactory { readonlyTransport },
        )
        readonlyBackend.initialize()
        val readonlyItem = readonlyBackend.listMedia().single()
        val readonlyFailure = runCatching { readonlyBackend.setMediaRating(readonlyItem, 4) }.exceptionOrNull()

        assertEquals(false, readonlyItem.ratingWritable)
        assertFalse(readonlyBackend.capabilities().matrix.supports(CameraFeature.MEDIA_RATING))
        assertTrue(readonlyFailure is UnsupportedOperationException)
        assertFalse(PtpOperationCode.SET_OBJECT_PROP_VALUE in readonlyTransport.sentOperations)
        readonlyBackend.close()

        val nonstandardTransport = ScriptedTransport(
            advertiseCapture = false,
            advertiseRating = true,
            ratingRangeMaximum = 5,
        )
        val nonstandardBackend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3-rating-nonstandard"),
            transportFactory = PtpTransportFactory { nonstandardTransport },
        )
        nonstandardBackend.initialize()
        val nonstandardItem = nonstandardBackend.listMedia().single()

        assertEquals(false, nonstandardItem.ratingWritable)
        assertFalse(nonstandardBackend.capabilities().matrix.supports(CameraFeature.MEDIA_RATING))
        assertFalse(PtpOperationCode.SET_OBJECT_PROP_VALUE in nonstandardTransport.sentOperations)
        nonstandardBackend.close()
    }

    @Test
    fun mediaRatingPreservesNonIntegralWireValueAsUnknownAndRejectsMismatchedWrite() = runTest {
        val transport = ScriptedTransport(
            advertiseCapture = false,
            advertiseRating = true,
            initialRatingWireValue = 37,
            ratingReadbackMatches = false,
        )
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3-rating-mismatch"),
            transportFactory = PtpTransportFactory { transport },
        )
        backend.initialize()
        val item = backend.listMedia().single()

        val failure = runCatching { backend.setMediaRating(item, 3) }.exceptionOrNull()

        assertEquals(null, item.rating)
        assertEquals(true, item.ratingWritable)
        assertTrue(backend.capabilities().matrix.supports(CameraFeature.MEDIA_RATING))
        assertTrue(failure is PtpProtocolException)
        assertTrue(failure?.message.orEmpty().contains("exact same-handle readback"))
        assertEquals(
            4,
            transport.sentOperations.count { it == PtpOperationCode.GET_OBJECT_PROP_VALUE },
        )
        assertFalse(CameraFeature.MEDIA_RATING in backend.observedFeatures())
        backend.close()
    }

    @Test
    fun mediaThumbnailRemainsUnavailableWithoutAdvertisedGetThumb() = runTest {
        val transport = ScriptedTransport(advertiseCapture = false, advertiseThumbnail = false)
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
        )
        backend.initialize()

        val capabilities = backend.capabilities()
        val failure = runCatching {
            backend.mediaThumbnail(CameraMediaItem("ptp:00000042", "IMG_0042.JPG", "image"))
        }.exceptionOrNull()

        assertFalse(capabilities.matrix.supports(CameraFeature.MEDIA_THUMBNAIL))
        assertTrue(capabilities.matrix.isPlanned(CameraFeature.MEDIA_THUMBNAIL))
        assertTrue(failure is UnsupportedOperationException)
        assertFalse(PtpOperationCode.GET_THUMB in transport.sentOperations)
        backend.close()
    }

    @Test
    fun mediaThumbnailRejectsOversizedMetadataBeforeGetThumb() = runTest {
        val transport = ScriptedTransport(
            advertiseCapture = false,
            advertisedThumbnailSize = MAX_PTP_THUMBNAIL_BYTES.toLong() + 1L,
        )
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
        )
        backend.initialize()
        val item = backend.listMedia().single()

        val failure = runCatching { backend.mediaThumbnail(item) }.exceptionOrNull()

        assertTrue(failure is PtpProtocolException)
        assertTrue(failure?.message.orEmpty().contains("limit is $MAX_PTP_THUMBNAIL_BYTES bytes"))
        assertFalse(PtpOperationCode.GET_THUMB in transport.sentOperations)
        backend.close()
    }

    @Test
    fun oneRejectedPropertyDescriptorDoesNotBlockTheUsbSession() = runTest {
        val transport = ScriptedTransport(
            advertiseCapture = false,
            descriptorFailureCode = PtpDevicePropertyCode.WHITE_BALANCE,
        )
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
        )

        backend.initialize()
        val status = backend.status()
        val capabilities = backend.capabilities()

        assertEquals(82, status.batteryLevel)
        assertTrue(capabilities.matrix.supports(CameraFeature.BATTERY_STATUS))
        assertFalse(capabilities.matrix.supports(CameraFeature.WHITE_BALANCE_CONTROL))
        assertTrue(status.rawTransportJson.contains("\"code\":\"0x5005\""))
        assertTrue(status.rawTransportJson.contains("DevicePropNotSupported"))
        backend.close()
    }

    @Test
    fun canonEventPollingIsSupportedOnlyWhenGetEventIsAdvertised() = runTest {
        val supportedBackend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { CanonEosScriptedTransport() },
        )
        supportedBackend.initialize()

        val unavailableBackend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3-no-events"),
            transportFactory = PtpTransportFactory {
                CanonEosScriptedTransport(advertiseEventPolling = false)
            },
        )
        unavailableBackend.initialize()

        assertTrue(supportedBackend.capabilities().matrix.supports(CameraFeature.EVENT_POLLING))
        assertFalse(unavailableBackend.capabilities().matrix.supports(CameraFeature.EVENT_POLLING))
        assertTrue(unavailableBackend.capabilities().matrix.isPlanned(CameraFeature.EVENT_POLLING))
        val failure = runCatching { unavailableBackend.pollEvent() }.exceptionOrNull()
        assertTrue(failure is UnsupportedOperationException)
        supportedBackend.close()
        unavailableBackend.close()
    }

    @Test
    fun canonClockSyncUsesAdvertisedUtcTimeAndRequiresMatchingEventReadback() = runTest {
        val transport = CanonEosScriptedTransport()
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
            currentEpochSeconds = { TEST_CLOCK_EPOCH_SECONDS },
        )
        backend.initialize()

        val capabilities = backend.capabilities()
        val status = backend.syncCameraClock()

        assertTrue(capabilities.matrix.supports(CameraFeature.CAMERA_CLOCK_SYNC))
        assertTrue(status.connected)
        assertTrue(CameraFeature.CAMERA_CLOCK_SYNC in backend.observedFeatures())
        assertArrayEquals(
            CanonEosPtp.uint32PropertyPayload(CanonEosPropertyCode.UTC_TIME, TEST_CLOCK_EPOCH_SECONDS),
            transport.sentContainers.single {
                it.type == PtpContainerType.DATA &&
                    it.code == CanonEosOperationCode.SET_DEVICE_PROP_VALUE_EX &&
                    it.parameters().getOrNull(1)?.toInt() == CanonEosPropertyCode.UTC_TIME
            }.payload,
        )
        backend.close()
    }

    @Test
    fun canonClockSyncFallsBackToAdvertisedCameraTime() = runTest {
        val transport = CanonEosScriptedTransport(advertisedClockProperty = CanonEosPropertyCode.CAMERA_TIME)
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3-camera-time"),
            transportFactory = PtpTransportFactory { transport },
            currentEpochSeconds = { TEST_CLOCK_EPOCH_SECONDS },
        )
        backend.initialize()

        assertTrue(backend.capabilities().matrix.supports(CameraFeature.CAMERA_CLOCK_SYNC))
        backend.syncCameraClock()

        assertTrue(transport.hasCanonPropertyWrite(CanonEosPropertyCode.CAMERA_TIME))
        assertFalse(transport.hasCanonPropertyWrite(CanonEosPropertyCode.UTC_TIME))
        backend.close()
    }

    @Test
    fun canonClockSyncIsHiddenWithoutAnAdvertisedClockProperty() = runTest {
        val transport = CanonEosScriptedTransport(advertisedClockProperty = null)
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3-no-clock"),
            transportFactory = PtpTransportFactory { transport },
            currentEpochSeconds = { TEST_CLOCK_EPOCH_SECONDS },
        )
        backend.initialize()

        val capabilities = backend.capabilities()
        val failure = runCatching { backend.syncCameraClock() }.exceptionOrNull()

        assertFalse(capabilities.matrix.supports(CameraFeature.CAMERA_CLOCK_SYNC))
        assertTrue(capabilities.matrix.isPlanned(CameraFeature.CAMERA_CLOCK_SYNC))
        assertTrue(failure is UnsupportedOperationException)
        assertFalse(transport.hasCanonPropertyWrite(CanonEosPropertyCode.UTC_TIME))
        backend.close()
    }

    @Test
    fun canonClockSyncDoesNotClaimObservationAfterRejectedOrMismatchedWrite() = runTest {
        val rejectedTransport = CanonEosScriptedTransport(rejectPropertyCode = CanonEosPropertyCode.UTC_TIME)
        val rejectedBackend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3-clock-rejected"),
            transportFactory = PtpTransportFactory { rejectedTransport },
            currentEpochSeconds = { TEST_CLOCK_EPOCH_SECONDS },
        )
        rejectedBackend.initialize()

        val rejected = runCatching { rejectedBackend.syncCameraClock() }.exceptionOrNull()

        assertTrue(rejected is PtpResponseException)
        assertFalse(CameraFeature.CAMERA_CLOCK_SYNC in rejectedBackend.observedFeatures())
        rejectedBackend.close()

        val mismatchedTransport = CanonEosScriptedTransport(clockReadbackOffsetSeconds = 60)
        val mismatchedBackend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3-clock-mismatch"),
            transportFactory = PtpTransportFactory { mismatchedTransport },
            currentEpochSeconds = { TEST_CLOCK_EPOCH_SECONDS },
        )
        mismatchedBackend.initialize()

        val mismatched = runCatching { mismatchedBackend.syncCameraClock() }.exceptionOrNull()

        assertTrue(mismatched is PtpProtocolException)
        assertTrue(mismatched?.message.orEmpty().contains("last=${TEST_CLOCK_EPOCH_SECONDS + 60}"))
        assertFalse(CameraFeature.CAMERA_CLOCK_SYNC in mismatchedBackend.observedFeatures())
        mismatchedBackend.close()
    }

    @Test
    fun canonMovieModeSwitchUsesAdvertisedOperationsAndMatchingFixedMovieReadback() = runTest {
        val transport = CanonEosScriptedTransport(advertisePropertyWrites = false)
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3-movie-mode"),
            transportFactory = PtpTransportFactory { transport },
        )
        backend.initialize()

        val initial = backend.capabilities().advancedSettings.single { it.key == "moviemode" }
        assertEquals("off", initial.value)
        assertEquals(listOf("off", "on"), initial.values)

        backend.setSetting("moviemode", "on")
        val movie = backend.capabilities().advancedSettings.single { it.key == "moviemode" }
        backend.setSetting("moviemode", "off")
        val photo = backend.capabilities().advancedSettings.single { it.key == "moviemode" }

        assertTrue(transport.hasOperation(CanonEosOperationCode.MOVIE_SELECT_SWITCH_ON))
        assertTrue(transport.hasOperation(CanonEosOperationCode.MOVIE_SELECT_SWITCH_OFF))
        assertEquals("on", movie.value)
        assertEquals("off", photo.value)
        assertTrue(CameraFeature.ADVANCED_SETTINGS in backend.observedFeatures())
        backend.close()
    }

    @Test
    fun canonMovieModeSwitchStaysHiddenWithoutTheCompleteAdvertisedPair() = runTest {
        val transport = CanonEosScriptedTransport(advertiseMovieModeSwitch = false)
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3-no-movie-mode"),
            transportFactory = PtpTransportFactory { transport },
        )
        backend.initialize()

        val capabilities = backend.capabilities()
        val failure = runCatching { backend.setSetting("moviemode", "on") }.exceptionOrNull()

        assertTrue(capabilities.advancedSettings.none { it.key == "moviemode" })
        assertTrue(failure is UnsupportedOperationException)
        assertFalse(transport.hasOperation(CanonEosOperationCode.MOVIE_SELECT_SWITCH_ON))
        backend.close()
    }

    @Test
    fun canonMovieModeSwitchRejectsCommandFailureAndMissingReadbackWithoutChangingState() = runTest {
        val rejectedTransport = CanonEosScriptedTransport(
            rejectOperationCode = CanonEosOperationCode.MOVIE_SELECT_SWITCH_ON,
        )
        val rejectedBackend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3-movie-mode-rejected"),
            transportFactory = PtpTransportFactory { rejectedTransport },
        )
        rejectedBackend.initialize()
        rejectedBackend.capabilities()

        val rejected = runCatching { rejectedBackend.setSetting("moviemode", "on") }.exceptionOrNull()

        assertTrue(rejected is PtpResponseException)
        assertEquals(
            "off",
            rejectedBackend.capabilities().advancedSettings.single { it.key == "moviemode" }.value,
        )
        assertFalse(CameraFeature.ADVANCED_SETTINGS in rejectedBackend.observedFeatures())
        rejectedBackend.close()

        val timeoutTransport = CanonEosScriptedTransport(movieModeReadback = false)
        val timeoutBackend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3-movie-mode-timeout"),
            transportFactory = PtpTransportFactory { timeoutTransport },
        )
        timeoutBackend.initialize()
        timeoutBackend.capabilities()

        val timeout = runCatching { timeoutBackend.setSetting("moviemode", "on") }.exceptionOrNull()

        assertTrue(timeout is PtpProtocolException)
        assertTrue(timeout?.message.orEmpty().contains("FixedMovie=1"))
        assertEquals(
            "off",
            timeoutBackend.capabilities().advancedSettings.single { it.key == "moviemode" }.value,
        )
        assertFalse(CameraFeature.ADVANCED_SETTINGS in timeoutBackend.observedFeatures())
        timeoutBackend.close()
    }

    @Test
    fun canonEventPollingAppliesPropertyUpdatesAndReturnsRefreshHints() = runTest {
        val transport = CanonEosScriptedTransport(
            scriptedEvents = listOf(
                eosPropertyValue(CanonEosPropertyCode.ISO_SPEED, 0x60) +
                    eosPropertyValue(CanonEosPropertyCode.FIXED_MOVIE, 1) +
                    eosPropertyValue(
                        CanonEosPropertyCode.EVF_RECORD_STATUS,
                        CanonEosPtp.MOVIE_RECORD_TARGET_CARD.toInt(),
                    ) +
                    eosPropertyValue(CanonEosPropertyCode.AVAILABLE_SHOTS, 321) +
                    eosPropertyValue(CanonEosPropertyCode.CURRENT_STORAGE, 0x00010001) +
                    eosBlock(0, byteArrayOf()),
            ),
        )
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
        )
        backend.initialize()

        val event = backend.pollEvent()
        val status = backend.status()
        val movieMode = backend.capabilities().advancedSettings.single { it.key == "moviemode" }

        assertEquals(setOf("shootingsettings", "recording", "storage"), event.changedKeys)
        assertEquals("800", status.exposure.iso)
        assertEquals("on", movieMode.value)
        assertTrue(status.recording == true)
        assertEquals(321L, status.storageFreeImages)
        assertTrue(CameraFeature.EVENT_POLLING in backend.observedFeatures())
        backend.close()
    }

    @Test
    fun canonUnknownPropertyDiagnosticsExposeStructureWithoutValues() = runTest {
        val unknownPropertyCode = 0xD2FE
        val privateValue = 0x1234_5678
        val privateOption = 0x5566_7788
        val transport = CanonEosScriptedTransport(
            scriptedEvents = listOf(
                eosPropertyValue(unknownPropertyCode, privateValue) +
                    eosAvailableValues(unknownPropertyCode, privateOption) +
                    eosBlock(0, byteArrayOf()),
            ),
        )
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
        )
        backend.initialize()
        backend.capabilities()

        val diagnostics = backend.status().rawTransportJson

        assertTrue(diagnostics.contains("\"unknownCanonVendorProperties\""))
        assertTrue(diagnostics.contains("\"code\":\"0xD2FE\""))
        assertTrue(diagnostics.contains("\"event\":\"valueChanged\""))
        assertTrue(diagnostics.contains("\"event\":\"availableListChanged\""))
        assertTrue(diagnostics.contains("\"declaredOptionCount\":1"))
        assertFalse(diagnostics.contains("12345678", ignoreCase = true))
        assertFalse(diagnostics.contains("55667788", ignoreCase = true))
        backend.close()
    }

    @Test
    fun canonEventPollingReturnsEmptyAfterBoundedImmediatePolls() = runTest {
        val transport = CanonEosScriptedTransport()
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
        )
        backend.initialize()

        val event = backend.pollEvent()

        assertTrue(event.changedKeys.isEmpty())
        assertEquals(
            11,
            transport.sentContainers.count {
                it.type == PtpContainerType.COMMAND && it.code == CanonEosOperationCode.GET_EVENT
            },
        )
        backend.close()
    }

    @Test
    fun canonEventPollingCompletesExternalHostCaptureTransfer() = runTest {
        val captured = HostCaptureObject(
            handle = 0x81,
            objectFormat = PtpObjectFormat.EXIF_JPEG,
            filename = "IMG_0081.JPG",
            bytes = byteArrayOf(8, 1, 8, 1),
        )
        val transport = CanonEosScriptedTransport(
            captureDestination = CanonEosPtp.CAPTURE_DESTINATION_HOST.toInt(),
            advertiseCardCaptureDestination = false,
            hostCaptureObjects = listOf(captured),
            scriptedEvents = listOf(eosHostTransfer(captured) + eosBlock(0, byteArrayOf())),
        )
        val store = MemoryHostCaptureStore()
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
            hostCaptureStore = store,
        )
        backend.initialize()

        val event = backend.pollEvent()
        val media = store.list().single()

        assertEquals(setOf("contents"), event.changedKeys)
        assertEquals("IMG_0081.JPG", media.name)
        assertArrayEquals(captured.bytes, store.bytes(media))
        assertTrue(
            transport.sentContainers.any {
                it.type == PtpContainerType.COMMAND &&
                    it.code == CanonEosOperationCode.TRANSFER_COMPLETE &&
                    it.parameters() == listOf(captured.handle)
            },
        )
        backend.close()
    }

    @Test
    fun canonAppCaptureOwnsObjectEventsWhileBackgroundPollingIsActive() = runTest {
        val transport = CanonEosScriptedTransport(delayAfterFullReleaseMillis = 100L)
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
        )
        backend.initialize()
        val polling = launch(start = CoroutineStart.UNDISPATCHED) { backend.pollEvent() }

        backend.captureStill()
        polling.cancelAndJoin()

        assertTrue(CameraFeature.STILL_CAPTURE in backend.observedFeatures())
        assertTrue(transport.hasOperation(CanonEosOperationCode.REMOTE_RELEASE_ON))
        backend.close()
    }

    @Test
    fun canonCaptureAppliesPendingHostDestinationEventBeforePreparation() = runTest {
        val captured = HostCaptureObject(
            handle = 0x82,
            objectFormat = PtpObjectFormat.EXIF_JPEG,
            filename = "IMG_0082.JPG",
            bytes = byteArrayOf(8, 2),
        )
        val transport = CanonEosScriptedTransport(
            captureDestination = 2,
            hostCaptureObjects = listOf(captured),
            scriptedEvents = listOf(
                eosPropertyValue(
                    CanonEosPropertyCode.CAPTURE_DESTINATION,
                    CanonEosPtp.CAPTURE_DESTINATION_HOST.toInt(),
                ) + eosBlock(0, byteArrayOf()),
            ),
        )
        val store = MemoryHostCaptureStore()
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
            hostCaptureStore = store,
        )
        backend.initialize()

        backend.captureStill()

        assertEquals("IMG_0082.JPG", store.list().single().name)
        assertTrue(transport.hasOperation(CanonEosOperationCode.TRANSFER_COMPLETE))
        backend.close()
    }

    @Test
    fun canonBulbStopOwnsObjectEventWhileBackgroundPollingIsActive() = runTest {
        val transport = CanonEosScriptedTransport(delayAfterFullReleaseMillis = 100L)
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
        )
        backend.initialize()
        backend.startBulbExposure()
        val polling = launch(start = CoroutineStart.UNDISPATCHED) { backend.pollEvent() }

        val status = backend.stopBulbExposure()
        polling.cancelAndJoin()

        assertFalse(status.bulbExposureActive == true)
        assertTrue(CameraFeature.BULB_EXPOSURE in backend.observedFeatures())
        backend.close()
    }

    @Test
    fun eosUsingMicrosoftExtensionPreservesWireIdentityAndRequiresBoundCanonUsbVendor() = runTest {
        for (vendorId in listOf(CANON_USB_VENDOR_ID, 0x1234)) {
            val transport = CanonEosScriptedTransport(microsoftExtension = true)
            val backend = UsbPtpCameraBackend(
                CameraConnection.AndroidUsbPtp("SYNTHETIC", vendorId),
                PtpTransportFactory { transport },
            )
            backend.initialize()
            val capabilities = backend.capabilities()
            assertTrue(capabilities.evidence.protocolVersions.contains("vendor 0x00000006/100"))
            assertEquals("3-1.0.0", backend.info().deviceVersion)
            assertEquals(
                UsbRemoteEvidence(6L, if (vendorId == CANON_USB_VENDOR_ID) UsbRemoteGate.PREPARED else UsbRemoteGate.UNRECOGNIZED),
                capabilities.evidence.usbRemote,
            )
            assertTrue(backend.status().rawTransportJson.contains("\"vendorExtensionId\":\"0x00000006\""))
            assertFalse(CameraFeature.LIVE_VIEW in backend.observedFeatures())
            if (vendorId == CANON_USB_VENDOR_ID) {
                assertTrue(capabilities.matrix.supports(CameraFeature.LIVE_VIEW))
                assertTrue(capabilities.matrix.supports(CameraFeature.STILL_CAPTURE))
                backend.startLiveView(LiveViewRequest())
                assertArrayEquals(CANON_LIVE_VIEW_JPEG, backend.liveViewFrame(cacheKey = 1).bytes)
            } else {
                assertFalse(capabilities.matrix.supports(CameraFeature.LIVE_VIEW))
                assertFalse(capabilities.matrix.supports(CameraFeature.STILL_CAPTURE))
                assertTrue(transport.sentContainers.none { it.code in 0x9100..0x91FF })
            }
            backend.close()
        }
    }

    @Test
    fun canonEosVendorOperationsProvideCaptureFocusAndJpegLiveViewWhenAdvertised() = runTest {
        val transport = CanonEosScriptedTransport(advertiseRecordingRead = true)
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
        )

        backend.initialize()
        val capabilities = backend.capabilities()
        val initialStatus = backend.status()
        backend.setSetting("shootingmode", "AV")
        backend.setSetting("afoperation", "One Shot")
        backend.setSetting("continuousaf", "On")
        backend.setSetting("afmethod", "LiveSpotAF")
        backend.setSetting("drivemode", "Continuous high speed")
        backend.setSetting("meteringmode", "Spot")
        backend.setSetting("picturestyle", "Fine detail")
        backend.setSetting("stillimagequality", "cRAW + Large Fine JPEG")
        backend.setSetting("stillimagequalitysd", "Large Normal JPEG")
        backend.setSetting("stillimagequalitycf", "RAW")
        backend.setSetting("movieservoaf", "Off")
        backend.setSetting("exposurecompensation", "1.3")
        backend.setSetting("colortemperature", "5600")
        backend.setSetting("whitebalanceadjusta", "-9")
        backend.setSetting("whitebalanceadjustb", "9")
        backend.setSetting("colorspace", "AdobeRGB")
        backend.setSetting("aspectratio", "16:9")
        backend.setSetting("zoomspeed", "12")
        backend.setSetting("autopoweroff", "Disable")
        backend.setSetting("highisonr", "High")
        backend.setSetting("alomode", "High")
        backend.setSetting("aeb", "+/- 2")
        backend.setSetting("moviemode", "on")
        backend.setSetting("moviemode", "off")
        val recordingStatus = backend.startRecording()
        val stoppedRecordingStatus = backend.stopRecording()
        val exposureStatus = backend.setExposure(iso = "800", shutter = "1/50", aperture = "4")
        val whiteBalanceStatus = backend.setWhiteBalance("Daylight")
        backend.startLiveView(LiveViewRequest(fps = 30, size = LiveViewSize.MEDIUM))
        val frame = backend.liveViewFrame(cacheKey = 27)
        val magnification = backend.setLiveViewMagnification(LiveViewMagnification.X5)
        backend.autofocus()
        backend.halfPressShutter()
        val focusDrive = backend.driveFocus(FocusDriveDirection.FAR, FocusDriveStep.MEDIUM)
        backend.captureStill()
        backend.stopLiveView()
        backend.close()

        assertTrue(capabilities.matrix.supports(CameraFeature.STILL_CAPTURE))
        assertTrue(capabilities.matrix.supports(CameraFeature.EVENT_POLLING))
        assertTrue(capabilities.matrix.supports(CameraFeature.SHUTTER_HALF_PRESS))
        assertTrue(capabilities.matrix.supports(CameraFeature.AUTOFOCUS))
        assertTrue(capabilities.matrix.supports(CameraFeature.LIVE_VIEW))
        assertTrue(capabilities.matrix.supports(CameraFeature.LIVE_VIEW_JPEG_POLLING))
        assertTrue(capabilities.matrix.supports(CameraFeature.FOCUS_DRIVE))
        assertTrue(capabilities.matrix.supports(CameraFeature.LIVE_VIEW_MAGNIFICATION))
        assertTrue(capabilities.matrix.supports(CameraFeature.EXPOSURE_CONTROL))
        assertTrue(capabilities.matrix.supports(CameraFeature.WHITE_BALANCE_CONTROL))
        assertFalse(capabilities.matrix.supports(CameraFeature.TAP_FOCUS))
        assertFalse(capabilities.matrix.supports(CameraFeature.CLICK_WHITE_BALANCE))
        assertTrue(capabilities.matrix.supports(CameraFeature.VIDEO_RECORDING))
        assertTrue(capabilities.matrix.supports(CameraFeature.ADVANCED_SETTINGS))
        assertTrue("movierecordtarget" in capabilities.evidence.writableSettings)
        assertTrue("moviemode" in capabilities.evidence.writableSettings)
        assertTrue(CanonEosPtp.settingSpecs.all { it.key in capabilities.evidence.writableSettings })
        assertEquals("Manual", initialStatus.mode)
        assertEquals(46_822L, initialStatus.storageFreeImages)
        assertTrue(initialStatus.rawTransportJson.contains("\"code\":\"0xD11B\""))
        assertEquals(listOf("100", "400", "800"), capabilities.iso)
        assertEquals(listOf("1/30", "1/50"), capabilities.shutter)
        assertEquals(listOf("2.8", "4"), capabilities.aperture)
        assertEquals(listOf("Auto", "Daylight", "Shadow"), capabilities.whiteBalance)
        val settings = capabilities.advancedSettings.associateBy(CameraSettingControl::key)
        assertEquals("off", settings.getValue("moviemode").value)
        assertEquals(listOf("off", "on"), settings.getValue("moviemode").values)
        assertEquals("Manual", settings.getValue("shootingmode").value)
        assertTrue("Movie" in settings.getValue("shootingmode").values)
        assertEquals("AI Servo", settings.getValue("afoperation").value)
        assertEquals("0", settings.getValue("exposurecompensation").value)
        assertEquals("5200", settings.getValue("colortemperature").value)
        assertEquals("0", settings.getValue("whitebalanceadjusta").value)
        assertEquals("-2", settings.getValue("whitebalanceadjustb").value)
        assertEquals(listOf("sRGB", "AdobeRGB"), settings.getValue("colorspace").values)
        assertEquals("1.6x", settings.getValue("aspectratio").value)
        assertEquals(listOf("3:2", "1:1", "4:3", "16:9", "1.6x"), settings.getValue("aspectratio").values)
        assertEquals("8", settings.getValue("zoomspeed").value)
        assertEquals("30 seconds", settings.getValue("autopoweroff").value)
        assertEquals(
            listOf(
                "15 seconds",
                "30 seconds",
                "1 minute",
                "3 minutes",
                "5 minutes",
                "10 minutes",
                "30 minutes",
                "Disable",
            ),
            settings.getValue("autopoweroff").values,
        )
        assertEquals(listOf("Off", "On"), settings.getValue("continuousaf").values)
        assertEquals("WholeAreaAF", settings.getValue("afmethod").value)
        assertEquals("Super high speed continuous shooting", settings.getValue("drivemode").value)
        assertEquals("Evaluative", settings.getValue("meteringmode").value)
        assertEquals(listOf("Off", "Low", "Normal", "High"), settings.getValue("highisonr").values)
        assertEquals("Standard", settings.getValue("alomode").value)
        assertEquals(listOf("Standard", "Low", "High", "Off"), settings.getValue("alomode").values)
        assertEquals("off", settings.getValue("aeb").value)
        assertEquals("Auto", settings.getValue("picturestyle").value)
        assertEquals("RAW", settings.getValue("stillimagequality").value)
        assertEquals("RAW", settings.getValue("stillimagequalitysd").value)
        assertEquals("RAW", settings.getValue("stillimagequalitycf").value)
        assertEquals(
            listOf(
                "Large Fine JPEG",
                "Large Normal JPEG",
                "Smaller JPEG",
                "cRAW + Large Fine JPEG",
                "cRAW + Large Normal JPEG",
                "RAW + Large Fine JPEG",
                "RAW + Large Normal JPEG",
                "cRAW + Smaller JPEG",
                "RAW + Smaller JPEG",
                "RAW",
                "cRAW",
            ),
            settings.getValue("stillimagequality").values,
        )
        assertEquals("On", settings.getValue("movieservoaf").value)
        assertEquals("800", exposureStatus.exposure.iso)
        assertEquals("1/50", exposureStatus.exposure.shutter)
        assertEquals("4", exposureStatus.exposure.aperture)
        assertEquals("Daylight", whiteBalanceStatus.exposure.whiteBalance)
        assertEquals(true, recordingStatus.recording)
        assertEquals(false, stoppedRecordingStatus.recording)
        assertTrue(whiteBalanceStatus.rawTransportJson.contains("\"canonVendorProperties\""))
        assertTrue(whiteBalanceStatus.rawTransportJson.contains("\"setting\":\"drivemode\""))
        assertTrue(whiteBalanceStatus.rawTransportJson.contains("\"valueBytes\":2"))
        assertTrue(whiteBalanceStatus.rawTransportJson.contains("\"rawOptions\""))
        assertTrue(whiteBalanceStatus.rawTransportJson.contains("0xFFFFFFFF"))
        assertEquals(listOf(LiveViewSource.USB_PTP_PREVIEW), capabilities.liveView.sources)
        assertEquals(30, capabilities.liveView.maxFps)
        assertArrayEquals(CANON_LIVE_VIEW_JPEG, frame.bytes)
        assertEquals("image/jpeg", frame.contentType)
        assertEquals("ptp-usb://canon-eos/viewfinder?frame=27", frame.sourceUrl)
        assertEquals(FocusDriveDirection.FAR, focusDrive.direction)
        assertEquals(FocusDriveStep.MEDIUM, focusDrive.step)
        assertTrue(focusDrive.ok)
        assertEquals(LiveViewMagnification.X5, magnification.magnification)

        val autofocusStart = transport.sentContainers.indexOfFirst { container ->
            container.type == PtpContainerType.COMMAND && container.code == CanonEosOperationCode.DO_AF
        }
        val autofocusCancel = transport.sentContainers.indexOfFirst { container ->
            container.type == PtpContainerType.COMMAND && container.code == CanonEosOperationCode.AF_CANCEL
        }
        assertTrue(autofocusStart >= 0)
        assertTrue(autofocusCancel > autofocusStart)

        val viewfinderCommand = transport.sentContainers.single {
            it.type == PtpContainerType.COMMAND && it.code == CanonEosOperationCode.GET_VIEWFINDER_DATA
        }
        assertEquals(listOf(0x00200000L, 0L, 0L), viewfinderCommand.parameters())
        assertTrue(
            transport.sentContainers.any {
                it.type == PtpContainerType.COMMAND &&
                    it.code == CanonEosOperationCode.DRIVE_LENS &&
                    it.parameters() == listOf(0x8002L)
            }
        )
        assertTrue(
            transport.sentContainers.any {
                it.type == PtpContainerType.COMMAND &&
                    it.code == CanonEosOperationCode.ZOOM &&
                    it.parameters() == listOf(5L)
            }
        )
        assertTrue(
            transport.sentContainers.any {
                it.type == PtpContainerType.COMMAND &&
                    it.code == CanonEosOperationCode.REMOTE_RELEASE_ON &&
                    it.parameters() == listOf(2L, 0L)
            }
        )
        assertTrue(
            transport.sentContainers.any {
                it.type == PtpContainerType.COMMAND &&
                    it.code == CanonEosOperationCode.REMOTE_RELEASE_OFF &&
                    it.parameters() == listOf(2L)
            }
        )
        val propertyWrites = transport.sentContainers.filter {
            it.type == PtpContainerType.DATA && it.code == CanonEosOperationCode.SET_DEVICE_PROP_VALUE_EX
        }.map(PtpContainer::payload)
        assertTrue(
            propertyWrites.any {
                it.contentEquals(CanonEosPtp.uint16PropertyPayload(CanonEosPropertyCode.EVF_MODE, 1))
            }
        )
        assertTrue(
            propertyWrites.any {
                it.contentEquals(CanonEosPtp.uint32PropertyPayload(CanonEosPropertyCode.EVF_OUTPUT_DEVICE, 2))
            }
        )
        assertTrue(
            propertyWrites.any {
                it.contentEquals(CanonEosPtp.uint32PropertyPayload(CanonEosPropertyCode.EVF_OUTPUT_DEVICE, 0))
            }
        )
        assertTrue(
            propertyWrites.any {
                it.contentEquals(CanonEosPtp.uint16PropertyPayload(CanonEosPropertyCode.ISO_SPEED, 0x60))
            }
        )
        assertTrue(
            propertyWrites.any {
                it.contentEquals(CanonEosPtp.uint16PropertyPayload(CanonEosPropertyCode.SHUTTER_SPEED, 0x65))
            }
        )
        assertTrue(
            propertyWrites.any {
                it.contentEquals(CanonEosPtp.uint16PropertyPayload(CanonEosPropertyCode.APERTURE, 0x28))
            }
        )
        assertTrue(
            propertyWrites.any {
                it.contentEquals(CanonEosPtp.uint8PropertyPayload(CanonEosPropertyCode.WHITE_BALANCE, 1))
            }
        )
        assertTrue(
            propertyWrites.any {
                it.contentEquals(CanonEosPtp.uint32PropertyPayload(CanonEosPropertyCode.FOCUS_MODE, 0))
            }
        )
        assertTrue(
            propertyWrites.any {
                it.contentEquals(CanonEosPtp.uint32PropertyPayload(CanonEosPropertyCode.CONTINUOUS_AF_MODE, 1))
            }
        )
        assertTrue(
            propertyWrites.any {
                it.contentEquals(CanonEosPtp.uint32PropertyPayload(CanonEosPropertyCode.LIVE_VIEW_AF_SYSTEM, 10))
            }
        )
        assertTrue(
            propertyWrites.any {
                it.contentEquals(CanonEosPtp.uint16PropertyPayload(CanonEosPropertyCode.DRIVE_MODE, 4))
            }
        )
        assertTrue(
            propertyWrites.any {
                it.contentEquals(CanonEosPtp.uint8PropertyPayload(CanonEosPropertyCode.METERING_MODE, 1))
            }
        )
        assertTrue(
            propertyWrites.any {
                it.contentEquals(CanonEosPtp.uint8PropertyPayload(CanonEosPropertyCode.PICTURE_STYLE, 0x88))
            }
        )
        assertTrue(
            propertyWrites.any {
                it.contentEquals(CanonEosPtp.uint32PropertyPayload(CanonEosPropertyCode.MOVIE_SERVO_AF, 0))
            }
        )
        assertTrue(
            propertyWrites.any {
                it.contentEquals(CanonEosPtp.uint8PropertyPayload(CanonEosPropertyCode.EXPOSURE_COMPENSATION, 0x0B))
            }
        )
        assertTrue(
            propertyWrites.any {
                it.contentEquals(CanonEosPtp.uint32PropertyPayload(CanonEosPropertyCode.COLOR_TEMPERATURE, 5600))
            }
        )
        assertTrue(
            propertyWrites.any {
                it.contentEquals(CanonEosPtp.int32PropertyPayload(CanonEosPropertyCode.WHITE_BALANCE_ADJUST_A, -9))
            }
        )
        assertTrue(
            propertyWrites.any {
                it.contentEquals(CanonEosPtp.int32PropertyPayload(CanonEosPropertyCode.WHITE_BALANCE_ADJUST_B, 9))
            }
        )
        assertTrue(
            propertyWrites.any {
                it.contentEquals(CanonEosPtp.uint16PropertyPayload(CanonEosPropertyCode.COLOR_SPACE, 2))
            }
        )
        assertTrue(
            propertyWrites.any {
                it.contentEquals(CanonEosPtp.uint16PropertyPayload(CanonEosPropertyCode.AUTO_EXPOSURE_MODE, 0x0002))
            }
        )
        assertTrue(
            propertyWrites.any {
                it.contentEquals(CanonEosPtp.uint32PropertyPayload(CanonEosPropertyCode.MULTI_ASPECT, 7))
            }
        )
        assertTrue(
            propertyWrites.any {
                it.contentEquals(CanonEosPtp.uint32PropertyPayload(CanonEosPropertyCode.POWER_ZOOM_SPEED, 12))
            }
        )
        assertTrue(
            propertyWrites.any {
                it.contentEquals(CanonEosPtp.uint32PropertyPayload(CanonEosPropertyCode.AUTO_POWER_OFF, 0))
            }
        )
        assertTrue(
            propertyWrites.any {
                it.contentEquals(CanonEosPtp.uint16PropertyPayload(CanonEosPropertyCode.HIGH_ISO_NOISE_REDUCTION, 3))
            }
        )
        assertTrue(
            propertyWrites.any {
                it.contentEquals(
                    CanonEosPtp.uint32PropertyPayload(CanonEosPropertyCode.AUTO_LIGHTING_OPTIMIZER, 0x00010202),
                )
            }
        )
        assertTrue(
            propertyWrites.any {
                it.contentEquals(CanonEosPtp.uint16PropertyPayload(CanonEosPropertyCode.AEB, 0x10))
            }
        )
        assertTrue(
            propertyWrites.any {
                it.contentEquals(CanonEosPtp.propertyPayload(CanonEosPropertyCode.IMAGE_FORMAT, 0x0B03))
            }
        )
        assertTrue(
            propertyWrites.any {
                it.contentEquals(CanonEosPtp.propertyPayload(CanonEosPropertyCode.IMAGE_FORMAT_SD, 0x02FF))
            }
        )
        assertTrue(
            propertyWrites.any {
                it.contentEquals(CanonEosPtp.propertyPayload(CanonEosPropertyCode.IMAGE_FORMAT_CF, 0x0CFF))
            }
        )
        assertTrue(
            propertyWrites.any {
                it.contentEquals(
                    CanonEosPtp.uint16PropertyPayload(
                        CanonEosPropertyCode.EVF_RECORD_STATUS,
                        CanonEosPtp.MOVIE_RECORD_TARGET_CARD.toInt(),
                    )
                )
            }
        )
        assertTrue(
            propertyWrites.any {
                it.contentEquals(
                    CanonEosPtp.uint16PropertyPayload(
                        CanonEosPropertyCode.EVF_RECORD_STATUS,
                        CanonEosPtp.MOVIE_RECORD_TARGET_NONE.toInt(),
                    )
                )
            }
        )
        assertTrue(transport.closed)
    }

    @Test
    fun canonAvailableShotsUnknownSentinelFallsBackToStandardStorageCount() = runTest {
        val transport = CanonEosScriptedTransport(availableShots = -1)
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
        )
        backend.initialize()

        val status = backend.status()

        assertEquals(1_234L, status.storageFreeImages)
        backend.close()
    }

    @Test
    fun canonLiveViewMagnificationRequiresAdvertisedOperationAndActiveLiveView() = runTest {
        val unavailableBackend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory {
                CanonEosScriptedTransport(advertiseLiveViewMagnification = false)
            },
        )
        unavailableBackend.initialize()

        assertFalse(unavailableBackend.capabilities().matrix.supports(CameraFeature.LIVE_VIEW_MAGNIFICATION))
        assertTrue(
            runCatching {
                unavailableBackend.setLiveViewMagnification(LiveViewMagnification.X5)
            }.exceptionOrNull() is UnsupportedOperationException
        )
        unavailableBackend.close()

        val availableBackend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { CanonEosScriptedTransport() },
        )
        availableBackend.initialize()

        assertTrue(
            runCatching {
                availableBackend.setLiveViewMagnification(LiveViewMagnification.X5)
            }.exceptionOrNull() is PtpProtocolException
        )
        availableBackend.close()
    }

    @Test
    fun canonMovieRecordingRemainsPlannedWithoutAdvertisedCardAndNoneTargets() = runTest {
        val transport = CanonEosScriptedTransport(advertiseMovieRecording = false)
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
        )
        backend.initialize()

        val capabilities = backend.capabilities()
        val failure = runCatching { backend.startRecording() }.exceptionOrNull()

        assertFalse(capabilities.matrix.supports(CameraFeature.VIDEO_RECORDING))
        assertTrue(capabilities.matrix.isPlanned(CameraFeature.VIDEO_RECORDING))
        assertTrue(failure is UnsupportedOperationException)
        assertFalse(
            transport.sentContainers.any {
                it.type == PtpContainerType.DATA &&
                    it.code == CanonEosOperationCode.SET_DEVICE_PROP_VALUE_EX &&
                    it.payload.size >= 8 &&
                    it.payload[4] == 0xB8.toByte() &&
                    it.payload[5] == 0xD1.toByte()
            }
        )
        backend.close()
    }

    @Test
    fun canonMovieRecordingDoesNotReportSuccessWhenCameraRejectsThePropertyWrite() = runTest {
        val transport = CanonEosScriptedTransport(rejectMovieRecording = true)
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
        )
        backend.initialize()
        assertTrue(backend.capabilities().matrix.supports(CameraFeature.VIDEO_RECORDING))

        val failure = runCatching { backend.startRecording() }.exceptionOrNull()
        val status = backend.status()

        assertTrue(failure is PtpResponseException)
        assertEquals(PtpResponseCode.GENERAL_ERROR, (failure as PtpResponseException).responseCode)
        assertEquals(false, status.recording)
        backend.close()
    }

    @Test
    fun canonMovieRecordingDoesNotReportSuccessWithoutMatchingPropertyReadback() = runTest {
        val transport = CanonEosScriptedTransport(movieRecordingReadback = false, advertiseRecordingRead = true)
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
        )
        backend.initialize()

        val failure = runCatching { backend.startRecording() }.exceptionOrNull()

        assertTrue(failure is RecordingStatusReadbackException)
        assertEquals(RecordingCommand.START, (failure as RecordingStatusReadbackException).command)
        assertEquals(false, backend.status().recording)
        assertFalse(CameraFeature.VIDEO_RECORDING in backend.observedFeatures())
        backend.close()
    }

    @Test
    fun canonTextMetadataIsExposedOnlyAfterReadbackAndUsesExactVerifiedPayload() = runTest {
        val transport = CanonEosScriptedTransport(advertiseTextMetadata = true)
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
        )
        backend.initialize()

        val textControls = backend.capabilities().advancedSettings.filter {
            it.inputKind == CameraSettingInputKind.TEXT
        }
        assertEquals(
            setOf("ownername", "artist", "copyright", "nickname"),
            textControls.map { it.key }.toSet(),
        )
        assertTrue(textControls.all { it.values.isEmpty() && it.maxLength == 255 })
        assertEquals("TEST OWNER", textControls.single { it.key == "ownername" }.value)
        val diagnostics = backend.status().rawTransportJson
        assertTrue(diagnostics.contains("\"setting\":\"ownername\""))
        assertFalse(diagnostics.contains("TEST OWNER"))
        assertFalse(diagnostics.contains("TEST ARTIST"))

        backend.setSetting("ownername", "OPEN EOS")

        assertArrayEquals(
            CanonEosPtp.textPropertyPayload(CanonEosPropertyCode.OWNER, "OPEN EOS"),
            transport.propertyWritePayload(CanonEosPropertyCode.OWNER),
        )
        assertEquals(
            "OPEN EOS",
            backend.capabilities().advancedSettings.single { it.key == "ownername" }.value,
        )
        assertTrue(CameraFeature.ADVANCED_SETTINGS in backend.observedFeatures())

        backend.setSetting("copyright", "")
        assertArrayEquals(
            CanonEosPtp.textPropertyPayload(CanonEosPropertyCode.COPYRIGHT, ""),
            transport.propertyWritePayload(CanonEosPropertyCode.COPYRIGHT),
        )
        assertEquals(
            "",
            backend.capabilities().advancedSettings.single { it.key == "copyright" }.value,
        )
        backend.close()
    }

    @Test
    fun canonTextMetadataRejectsInvalidInputAndCameraFailuresWithoutOptimisticSuccess() = runTest {
        val invalidTransport = CanonEosScriptedTransport(advertiseTextMetadata = true)
        val invalidBackend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { invalidTransport },
        )
        invalidBackend.initialize()

        listOf("line\nbreak", "測試", "A".repeat(256)).forEach { invalidValue ->
            assertTrue(
                runCatching {
                    invalidBackend.setSetting("ownername", invalidValue)
                }.exceptionOrNull() is PtpProtocolException,
            )
        }
        assertFalse(invalidTransport.hasCanonPropertyWrite(CanonEosPropertyCode.OWNER))
        invalidBackend.close()

        val rejectedTransport = CanonEosScriptedTransport(
            advertiseTextMetadata = true,
            rejectPropertyCode = CanonEosPropertyCode.OWNER,
        )
        val rejectedBackend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { rejectedTransport },
        )
        rejectedBackend.initialize()
        val rejected = runCatching { rejectedBackend.setSetting("ownername", "OPEN EOS") }.exceptionOrNull()
        assertTrue(rejected is PtpResponseException)
        assertEquals(
            "TEST OWNER",
            rejectedBackend.capabilities().advancedSettings.single { it.key == "ownername" }.value,
        )
        rejectedBackend.close()
    }

    @Test
    fun canonTextMetadataRequiresDiscoveryAndExactPostWriteReadback() = runTest {
        val undiscoveredBackend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory {
                CanonEosScriptedTransport(advertiseTextMetadata = true, textMetadataReadback = false)
            },
        )
        undiscoveredBackend.initialize()
        assertTrue(
            undiscoveredBackend.capabilities().advancedSettings.none {
                it.inputKind == CameraSettingInputKind.TEXT
            },
        )
        assertTrue(
            runCatching {
                undiscoveredBackend.setSetting("ownername", "OPEN EOS")
            }.exceptionOrNull() is UnsupportedOperationException,
        )
        undiscoveredBackend.close()

        val timeoutTransport = CanonEosScriptedTransport(
            advertiseTextMetadata = true,
            textMetadataWriteReadback = false,
        )
        val timeoutBackend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { timeoutTransport },
        )
        timeoutBackend.initialize()
        val timeout = runCatching { timeoutBackend.setSetting("ownername", "OPEN EOS") }.exceptionOrNull()
        assertTrue(timeout is PtpProtocolException)
        assertEquals(
            "TEST OWNER",
            timeoutBackend.capabilities().advancedSettings.single { it.key == "ownername" }.value,
        )
        assertFalse(CameraFeature.ADVANCED_SETTINGS in timeoutBackend.observedFeatures())
        timeoutBackend.close()

        val mismatchTransport = CanonEosScriptedTransport(
            advertiseTextMetadata = true,
            textMetadataReadbackOverride = "CAMERA VALUE",
        )
        val mismatchBackend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { mismatchTransport },
        )
        mismatchBackend.initialize()
        val mismatch = runCatching { mismatchBackend.setSetting("ownername", "OPEN EOS") }.exceptionOrNull()
        assertTrue(mismatch is PtpProtocolException)
        assertEquals(
            "CAMERA VALUE",
            mismatchBackend.capabilities().advancedSettings.single { it.key == "ownername" }.value,
        )
        assertFalse(CameraFeature.ADVANCED_SETTINGS in mismatchBackend.observedFeatures())
        mismatchBackend.close()
    }

    @Test
    fun canonTextMetadataExternalEventRefreshesTheCameraReportedValue() = runTest {
        val transport = CanonEosScriptedTransport(advertiseTextMetadata = true)
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
        )
        backend.initialize()
        transport.queueEvent(
            eosTextPropertyValue(CanonEosPropertyCode.OWNER, "EXTERNAL OWNER") +
                eosBlock(0, byteArrayOf()),
        )

        val event = backend.pollEvent()

        assertTrue("shootingsettings" in event.changedKeys)
        assertEquals(
            "EXTERNAL OWNER",
            backend.capabilities().advancedSettings.single { it.key == "ownername" }.value,
        )
        backend.close()
    }

    @Test
    fun canonLensStatusRequiresARealLensNameReadback() = runTest {
        val lensName = "RF24-105mm F4 L IS USM"
        val transport = CanonEosScriptedTransport(
            advertisePropertyWrites = false,
            advertiseLensName = true,
            lensName = lensName,
        )
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
        )
        backend.initialize()

        val capabilities = backend.capabilities()
        val status = backend.status()

        assertTrue(capabilities.matrix.supports(CameraFeature.LENS_STATUS))
        assertEquals(LensStatus(mounted = true, name = lensName), status.lens)
        assertTrue(CameraFeature.LENS_STATUS in backend.observedFeatures())
        assertEquals(listOf(CanonEosPropertyCode.LENS_NAME), transport.requestedCanonProperties())
        backend.close()
    }

    @Test
    fun canonLensStatusTreatsAnEmptyReadbackAsNoMountedLens() = runTest {
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory {
                CanonEosScriptedTransport(
                    advertisePropertyWrites = false,
                    advertiseLensName = true,
                    lensName = "",
                )
            },
        )
        backend.initialize()

        assertTrue(backend.capabilities().matrix.supports(CameraFeature.LENS_STATUS))
        assertEquals(LensStatus(mounted = false, name = ""), backend.status().lens)
        backend.close()
    }

    @Test
    fun canonLensStatusStaysPlannedWithoutAPropertyReadback() = runTest {
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory {
                CanonEosScriptedTransport(
                    advertisePropertyWrites = false,
                    advertiseLensName = true,
                    lensNameReadback = false,
                )
            },
        )
        backend.initialize()

        val capabilities = backend.capabilities()

        assertFalse(capabilities.matrix.supports(CameraFeature.LENS_STATUS))
        assertTrue(CameraFeature.LENS_STATUS in capabilities.matrix.planned)
        assertEquals(null, backend.status().lens)
        assertFalse(CameraFeature.LENS_STATUS in backend.observedFeatures())
        backend.close()
    }

    @Test
    fun canonAdvancedSettingsRequireAdvertisedValuesAndPreserveStateAfterRejectedWrite() = runTest {
        val unavailableTransport = CanonEosScriptedTransport(
            advertiseAdvancedSettings = false,
            advertiseMovieModeSwitch = false,
        )
        val unavailableBackend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { unavailableTransport },
        )
        unavailableBackend.initialize()

        val unavailableCapabilities = unavailableBackend.capabilities()
        val unavailableFailure = runCatching {
            unavailableBackend.setSetting("drivemode", "Continuous high speed")
        }.exceptionOrNull()

        assertFalse(unavailableCapabilities.matrix.supports(CameraFeature.ADVANCED_SETTINGS))
        assertTrue(unavailableCapabilities.advancedSettings.isEmpty())
        assertTrue(unavailableFailure is UnsupportedOperationException)
        assertFalse(unavailableTransport.hasCanonPropertyWrite(CanonEosPropertyCode.DRIVE_MODE))
        unavailableBackend.close()

        val rejectedTransport = CanonEosScriptedTransport(
            rejectPropertyCode = CanonEosPropertyCode.DRIVE_MODE,
        )
        val rejectedBackend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { rejectedTransport },
        )
        rejectedBackend.initialize()
        assertEquals(
            "Super high speed continuous shooting",
            rejectedBackend.capabilities().advancedSettings.first { it.key == "drivemode" }.value,
        )

        val rejectedFailure = runCatching {
            rejectedBackend.setSetting("drivemode", "Continuous high speed")
        }.exceptionOrNull()

        assertTrue(rejectedFailure is PtpResponseException)
        assertEquals(
            "Super high speed continuous shooting",
            rejectedBackend.capabilities().advancedSettings.first { it.key == "drivemode" }.value,
        )
        rejectedBackend.close()

        val rejectedImageTransport = CanonEosScriptedTransport(
            rejectPropertyCode = CanonEosPropertyCode.IMAGE_FORMAT,
        )
        val rejectedImageBackend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { rejectedImageTransport },
        )
        rejectedImageBackend.initialize()
        assertEquals(
            "RAW",
            rejectedImageBackend.capabilities().advancedSettings.first { it.key == "stillimagequality" }.value,
        )

        val rejectedImageFailure = runCatching {
            rejectedImageBackend.setSetting("stillimagequality", "cRAW + Large Fine JPEG")
        }.exceptionOrNull()

        assertTrue(rejectedImageFailure is PtpResponseException)
        assertEquals(
            "RAW",
            rejectedImageBackend.capabilities().advancedSettings.first { it.key == "stillimagequality" }.value,
        )
        rejectedImageBackend.close()
    }

    @Test
    fun canonDualCardStorageSelectorWritesOnlyTheFreshCameraStorageId() = runTest {
        val cfeId = 0x00010001L
        val sdId = 0x00020001L
        val transport = CanonEosScriptedTransport(
            currentStorageId = cfeId,
            storageDevices = mutableListOf(
                StorageFixture(cfeId, "CFe", ""),
                StorageFixture(sdId, "SD", ""),
            ),
        )
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
        )
        backend.initialize()

        val initial = backend.capabilities().advancedSettings.first { it.key == "capturestorage" }
        backend.setSetting("capturestorage", "SD")
        val updated = backend.capabilities().advancedSettings.first { it.key == "capturestorage" }
        val write = transport.sentContainers.last { container ->
            container.type == PtpContainerType.DATA &&
                container.code == CanonEosOperationCode.SET_DEVICE_PROP_VALUE_EX &&
                container.parameters().getOrNull(1)?.toInt() == CanonEosPropertyCode.CURRENT_STORAGE
        }

        assertEquals("CFe", initial.value)
        assertEquals(listOf("CFe", "SD"), initial.values)
        assertEquals("SD", updated.value)
        assertArrayEquals(
            CanonEosPtp.uint32PropertyPayload(CanonEosPropertyCode.CURRENT_STORAGE, sdId),
            write.payload,
        )
        assertTrue("capturestorage" in backend.capabilities().evidence.writableSettings)
        backend.close()
    }

    @Test
    fun canonStorageSelectorStaysHiddenWithoutAnAdvertisedCurrentDualCardState() = runTest {
        suspend fun settingsFor(
            currentStorageId: Long?,
            storageDevices: MutableList<StorageFixture>,
        ): List<CameraSettingControl> {
            val backend = UsbPtpCameraBackend(
                connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
                transportFactory = PtpTransportFactory {
                    CanonEosScriptedTransport(
                        currentStorageId = currentStorageId,
                        storageDevices = storageDevices,
                    )
                },
            )
            backend.initialize()
            return backend.capabilities().advancedSettings.also { backend.close() }
        }
        val dualCards = mutableListOf(
            StorageFixture(0x00010001L, "CFe", ""),
            StorageFixture(0x00020001L, "SD", ""),
        )

        assertFalse(settingsFor(null, dualCards).any { it.key == "capturestorage" })
        assertFalse(
            settingsFor(
                0x00010001L,
                mutableListOf(StorageFixture(0x00010001L, "CFe", "")),
            ).any { it.key == "capturestorage" }
        )
        assertFalse(settingsFor(0x00030001L, dualCards).any { it.key == "capturestorage" })
    }

    @Test
    fun canonGenericCardLabelsKeepTheirAdvertisedIdsWhenEnumerationOrderChanges() = runTest {
        val firstId = 0x00010001L
        val secondId = 0x00020001L
        val transport = CanonEosScriptedTransport(
            currentStorageId = firstId,
            storageDevices = mutableListOf(
                StorageFixture(firstId, "Removable", ""),
                StorageFixture(secondId, "Removable", ""),
            ),
        )
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
        )
        backend.initialize()
        assertEquals(
            listOf("Card 1", "Card 2"),
            backend.capabilities().advancedSettings.first { it.key == "capturestorage" }.values,
        )
        transport.reverseStorages()

        backend.setSetting("capturestorage", "Card 2")

        val write = transport.sentContainers.last { container ->
            container.type == PtpContainerType.DATA &&
                container.code == CanonEosOperationCode.SET_DEVICE_PROP_VALUE_EX &&
                container.parameters().getOrNull(1)?.toInt() == CanonEosPropertyCode.CURRENT_STORAGE
        }
        assertArrayEquals(
            CanonEosPtp.uint32PropertyPayload(CanonEosPropertyCode.CURRENT_STORAGE, secondId),
            write.payload,
        )
        backend.close()
    }

    @Test
    fun canonStorageSelectorRejectsRemovedCardsAndPreservesStateAfterCameraFailure() = runTest {
        val cfeId = 0x00010001L
        val sdId = 0x00020001L
        val devices = mutableListOf(
            StorageFixture(cfeId, "CFe", ""),
            StorageFixture(sdId, "SD", ""),
        )
        val removedTransport = CanonEosScriptedTransport(
            currentStorageId = cfeId,
            storageDevices = devices,
        )
        val removedBackend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { removedTransport },
        )
        removedBackend.initialize()
        assertTrue(removedBackend.capabilities().advancedSettings.any { it.key == "capturestorage" })
        removedTransport.removeStorage(sdId)

        val removedFailure = runCatching {
            removedBackend.setSetting("capturestorage", "SD")
        }.exceptionOrNull()

        assertTrue(removedFailure is UnsupportedOperationException)
        assertFalse(removedTransport.hasCanonPropertyWrite(CanonEosPropertyCode.CURRENT_STORAGE))
        removedBackend.close()

        val rejectedTransport = CanonEosScriptedTransport(
            currentStorageId = cfeId,
            storageDevices = mutableListOf(
                StorageFixture(cfeId, "CFe", ""),
                StorageFixture(sdId, "SD", ""),
            ),
            rejectPropertyCode = CanonEosPropertyCode.CURRENT_STORAGE,
        )
        val rejectedBackend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { rejectedTransport },
        )
        rejectedBackend.initialize()
        assertEquals(
            "CFe",
            rejectedBackend.capabilities().advancedSettings.first { it.key == "capturestorage" }.value,
        )

        val rejectedFailure = runCatching {
            rejectedBackend.setSetting("capturestorage", "SD")
        }.exceptionOrNull()

        assertTrue(rejectedFailure is PtpResponseException)
        assertEquals(
            "CFe",
            rejectedBackend.capabilities().advancedSettings.first { it.key == "capturestorage" }.value,
        )
        rejectedBackend.close()
    }

    @Test
    fun canonCaptureDoesNotReportSuccessWhenTheConfirmationEventIsInvalid() = runTest {
        val transport = CanonEosScriptedTransport(malformedCaptureEvent = true)
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
        )
        backend.initialize()

        val failure = runCatching { backend.captureStill() }.exceptionOrNull()

        assertTrue(failure is PtpProtocolException)
        assertTrue(failure?.message.orEmpty().contains("event block"))
        backend.close()
    }

    @Test
    fun canonHostCaptureDownloadsInBoundedChunksBeforeTransferComplete() = runTest {
        val objectBytes = ByteArray(1024 * 1024 + 17) { index -> (index % 251).toByte() }
        val captured = HostCaptureObject(
            handle = 0x42,
            objectFormat = PtpObjectFormat.EXIF_JPEG,
            filename = "IMG_0042.JPG",
            bytes = objectBytes,
        )
        val transport = CanonEosScriptedTransport(
            captureDestination = CanonEosPtp.CAPTURE_DESTINATION_HOST.toInt(),
            advertiseCardCaptureDestination = false,
            hostCaptureObjects = listOf(captured),
        )
        val store = MemoryHostCaptureStore()
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
            hostCaptureStore = store,
        )
        backend.initialize()

        backend.captureStill()
        val media = backend.listMedia().single()
        val output = ByteArrayOutputStream()
        backend.downloadMedia(media, output) {}

        assertEquals("IMG_0042.JPG", media.name)
        assertEquals("image", media.kind)
        assertArrayEquals(objectBytes, store.bytes(media))
        assertArrayEquals(objectBytes, output.toByteArray())
        val partialCommands = transport.sentContainers.filter {
            it.type == PtpContainerType.COMMAND && it.code == PtpOperationCode.GET_PARTIAL_OBJECT
        }
        assertEquals(2, partialCommands.size)
        assertEquals(listOf(0L, 1024L * 1024L), partialCommands.map { it.parameters()[1] })
        val transferComplete = transport.sentContainers.indexOfFirst {
            it.type == PtpContainerType.COMMAND && it.code == CanonEosOperationCode.TRANSFER_COMPLETE
        }
        val lastPartial = transport.sentContainers.indexOfLast {
            it.type == PtpContainerType.COMMAND && it.code == PtpOperationCode.GET_PARTIAL_OBJECT
        }
        assertTrue(transferComplete > lastPartial)
        assertFalse(transport.hasCanonPropertyWrite(CanonEosPropertyCode.CAPTURE_DESTINATION))

        backend.deleteMedia(media)
        assertTrue(backend.listMedia().isEmpty())
        backend.close()
    }

    @Test
    fun canonUsbCaptureTargetSelectsPhoneOrCameraCardOnlyWhenBothPathsAreSafe() = runTest {
        val captured = HostCaptureObject(
            handle = 0x49,
            objectFormat = PtpObjectFormat.EXIF_JPEG,
            filename = "IMG_0049.JPG",
            bytes = byteArrayOf(4, 9),
        )
        val transport = CanonEosScriptedTransport(
            captureDestination = CanonEosPtp.CAPTURE_DESTINATION_HOST.toInt(),
            hostCaptureObjects = listOf(captured),
        )
        val store = MemoryHostCaptureStore()
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
            hostCaptureStore = store,
        )
        backend.initialize()

        val initial = backend.capabilities()
        val target = initial.advancedSettings.single { it.key == "capturetarget" }
        assertEquals("Phone", target.value)
        assertEquals(listOf("Phone", "Memory card"), target.values)
        assertTrue("capturetarget" in initial.evidence.writableSettings)
        assertTrue(backend.status().rawTransportJson.contains("\"setting\":\"capturetarget\""))

        backend.setSetting("capturetarget", "Memory card")
        assertEquals(
            2L,
            transport.sentContainers.last {
                it.type == PtpContainerType.DATA &&
                    it.code == CanonEosOperationCode.SET_DEVICE_PROP_VALUE_EX &&
                    it.parameters().getOrNull(1)?.toInt() == CanonEosPropertyCode.CAPTURE_DESTINATION
            }.parameters()[2],
        )
        assertEquals(
            "Memory card",
            backend.capabilities().advancedSettings.single { it.key == "capturetarget" }.value,
        )

        backend.setSetting("capturetarget", "Phone")
        backend.captureStill()

        assertEquals(
            CanonEosPtp.CAPTURE_DESTINATION_HOST,
            transport.sentContainers.last {
                it.type == PtpContainerType.DATA &&
                    it.code == CanonEosOperationCode.SET_DEVICE_PROP_VALUE_EX &&
                    it.parameters().getOrNull(1)?.toInt() == CanonEosPropertyCode.CAPTURE_DESTINATION
            }.parameters()[2],
        )
        assertEquals("IMG_0049.JPG", store.list().single().name)
        assertTrue(transport.hasOperation(CanonEosOperationCode.TRANSFER_COMPLETE))
        backend.close()
    }

    @Test
    fun canonUsbCaptureTargetIsHiddenAndCannotWriteWithoutHostTransferSupport() = runTest {
        val transport = CanonEosScriptedTransport()
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
            hostCaptureStore = MemoryHostCaptureStore(),
        )
        backend.initialize()

        val capabilities = backend.capabilities()
        val failure = runCatching { backend.setSetting("capturetarget", "Phone") }.exceptionOrNull()

        assertTrue(capabilities.advancedSettings.none { it.key == "capturetarget" })
        assertTrue(failure is UnsupportedOperationException)
        assertFalse(transport.hasCanonPropertyWrite(CanonEosPropertyCode.CAPTURE_DESTINATION))
        backend.close()
    }

    @Test
    fun canonUsbCaptureTargetPreservesStateWhenCameraRejectsTheWrite() = runTest {
        val transport = CanonEosScriptedTransport(
            captureDestination = CanonEosPtp.CAPTURE_DESTINATION_HOST.toInt(),
            hostCaptureObjects = listOf(
                HostCaptureObject(0x4B, PtpObjectFormat.EXIF_JPEG, "IMG_0051.JPG", byteArrayOf(5, 1)),
            ),
            rejectPropertyCode = CanonEosPropertyCode.CAPTURE_DESTINATION,
        )
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
            hostCaptureStore = MemoryHostCaptureStore(),
        )
        backend.initialize()
        assertEquals(
            "Phone",
            backend.capabilities().advancedSettings.single { it.key == "capturetarget" }.value,
        )

        val failure = runCatching { backend.setSetting("capturetarget", "Memory card") }.exceptionOrNull()

        assertTrue(failure is PtpResponseException)
        assertEquals(
            "Phone",
            backend.capabilities().advancedSettings.single { it.key == "capturetarget" }.value,
        )
        backend.close()
    }

    @Test
    fun selectedPhoneCaptureTargetStopsBeforeShutterWhenCapacityPreparationFails() = runTest {
        val transport = CanonEosScriptedTransport(
            captureDestination = 2,
            availableShots = 0,
            hostCaptureObjects = listOf(
                HostCaptureObject(0x4A, PtpObjectFormat.EXIF_JPEG, "IMG_0050.JPG", byteArrayOf(5, 0)),
            ),
            rejectOperationCode = CanonEosOperationCode.PC_HDD_CAPACITY,
        )
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
            hostCaptureStore = MemoryHostCaptureStore(),
        )
        backend.initialize()
        assertTrue(backend.capabilities().advancedSettings.any { it.key == "capturetarget" })
        backend.setSetting("capturetarget", "Phone")

        val failure = runCatching { backend.captureStill() }.exceptionOrNull()

        assertTrue(failure is PtpProtocolException)
        assertTrue(failure?.message.orEmpty().contains("explicitly selected phone"))
        assertFalse(transport.hasOperation(CanonEosOperationCode.REMOTE_RELEASE_ON))
        backend.close()
    }

    @Test
    fun shootingSettingPhoneIntentPreventsFallbackWhenCapacityPreparationFails() = runTest {
        val transport = CanonEosScriptedTransport(captureDestination = 4, availableShots = 0,
            hostCaptureObjects = listOf(HostCaptureObject(0x4A, PtpObjectFormat.EXIF_JPEG, "IMG_0050.JPG", byteArrayOf(5, 0))),
            rejectOperationCode = CanonEosOperationCode.PC_HDD_CAPACITY)
        val backend = UsbPtpCameraBackend(CameraConnection.AndroidUsbPtp("SYNTHETIC"),
            PtpTransportFactory { transport }, MemoryHostCaptureStore())
        backend.initialize()
        backend.capabilities()
        val request = ShootingSettingRequest("capturetarget", "Phone")
        val evidence = ShootingSettingEvidence(request)
        backend.shootingSettingAccess(request).write(request, evidence)
        assertEquals(ShootingSettingWriteEvidence.RESPONSE_RECEIVED, evidence.snapshot().writeEvidence)
        val before = transport.sentContainers.size
        val failure = runCatching { backend.captureStill() }.exceptionOrNull()
        assertTrue(failure is PtpProtocolException)
        assertTrue(failure?.message.orEmpty().contains("explicitly selected phone"))
        assertFalse(transport.hasOperation(CanonEosOperationCode.REMOTE_RELEASE_ON))
        assertFalse(transport.sentContainers.drop(before).any {
            it.type == PtpContainerType.COMMAND && it.code == CanonEosOperationCode.SET_DEVICE_PROP_VALUE_EX
        })
        backend.close()
    }

    @Test
    fun uncertainPhoneTargetWriteRetainsIntentBeforeShutter() = runTest {
        val transport = CanonEosScriptedTransport(captureDestination = 2, availableShots = 0,
            hostCaptureObjects = listOf(HostCaptureObject(0x4A, PtpObjectFormat.EXIF_JPEG, "IMG_0050.JPG", byteArrayOf(5, 0))),
            rejectPropertyCode = CanonEosPropertyCode.CAPTURE_DESTINATION)
        val backend = UsbPtpCameraBackend(CameraConnection.AndroidUsbPtp("SYNTHETIC"),
            PtpTransportFactory { transport }, MemoryHostCaptureStore())
        backend.initialize()
        backend.capabilities()
        val request = ShootingSettingRequest("capturetarget", "Phone")
        val evidence = ShootingSettingEvidence(request)
        assertTrue(runCatching { backend.shootingSettingAccess(request).write(request, evidence) }.isFailure)
        assertEquals(ShootingSettingWriteEvidence.UNKNOWN, evidence.snapshot().writeEvidence)
        val failure = runCatching { backend.captureStill() }.exceptionOrNull()
        assertTrue(failure is PtpProtocolException)
        assertTrue(failure?.message.orEmpty().contains("explicitly selected phone"))
        assertFalse(transport.hasOperation(CanonEosOperationCode.REMOTE_RELEASE_ON))
        backend.close()
    }

    @Test
    fun uncertainCardTargetNeverCapturesToPhoneOrAutomaticallyRetriesCard() = runTest {
        val transport = CanonEosScriptedTransport(captureDestination = 4, availableShots = 0,
            hostCaptureObjects = listOf(HostCaptureObject(0x4A, PtpObjectFormat.EXIF_JPEG, "IMG_0050.JPG", byteArrayOf(5, 0))),
            rejectPropertyCode = CanonEosPropertyCode.CAPTURE_DESTINATION)
        val backend = UsbPtpCameraBackend(CameraConnection.AndroidUsbPtp("SYNTHETIC"),
            PtpTransportFactory { transport }, MemoryHostCaptureStore())
        backend.initialize()
        backend.capabilities()
        val request = ShootingSettingRequest("capturetarget", "Memory card")
        val evidence = ShootingSettingEvidence(request)
        assertTrue(runCatching { backend.shootingSettingAccess(request).write(request, evidence) }.isFailure)
        assertEquals(ShootingSettingWriteEvidence.UNKNOWN, evidence.snapshot().writeEvidence)
        val before = transport.sentContainers.size
        val failure = runCatching { backend.captureStill() }.exceptionOrNull()
        assertTrue(failure is PtpProtocolException)
        assertTrue(failure?.message.orEmpty().contains("explicitly selected memory-card"))
        assertFalse(transport.hasOperation(CanonEosOperationCode.REMOTE_RELEASE_ON))
        assertFalse(transport.sentContainers.drop(before).any {
            it.type == PtpContainerType.COMMAND && it.code == CanonEosOperationCode.SET_DEVICE_PROP_VALUE_EX
        })
        backend.close()
    }

    @Test
    fun canonHostCaptureCompletesEveryRawAndJpegTransferRequest() = runTest {
        val jpeg = HostCaptureObject(
            handle = 0x51,
            objectFormat = PtpObjectFormat.EXIF_JPEG,
            filename = "IMG_0051.JPG",
            bytes = byteArrayOf(1, 2, 3, 4),
        )
        val raw = HostCaptureObject(
            handle = 0x52,
            objectFormat = PtpObjectFormat.CANON_CR3,
            filename = null,
            bytes = byteArrayOf(5, 6, 7, 8, 9),
            eventCode = CanonEosEventCode.REQUEST_OBJECT_TRANSFER_64_LFN,
        )
        val transport = CanonEosScriptedTransport(
            captureDestination = CanonEosPtp.CAPTURE_DESTINATION_HOST.toInt(),
            advertiseCardCaptureDestination = false,
            hostCaptureObjects = listOf(jpeg, raw),
        )
        val store = MemoryHostCaptureStore()
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
            hostCaptureStore = store,
        )
        backend.initialize()

        backend.captureStill()

        val media = backend.listMedia()
        assertEquals(2, media.size)
        assertTrue(media.any { it.name == "IMG_0051.JPG" && it.kind == "image" })
        assertTrue(media.any { it.name.endsWith(".cr3") && it.kind == "raw" })
        assertTrue(media.all { it.folder == null })
        assertEquals(
            listOf(0x51L, 0x52L),
            transport.sentContainers.filter {
                it.type == PtpContainerType.COMMAND && it.code == CanonEosOperationCode.TRANSFER_COMPLETE
            }.map { it.parameters().single() },
        )
        backend.close()
    }

    @Test
    fun canonHostCaptureRefreshesPcCapacityBeforeShutterWhenShotsAreLow() = runTest {
        val transport = CanonEosScriptedTransport(
            captureDestination = CanonEosPtp.CAPTURE_DESTINATION_HOST.toInt(),
            advertiseCardCaptureDestination = false,
            availableShots = 0,
            hostCaptureObjects = listOf(
                HostCaptureObject(0x61, PtpObjectFormat.EXIF_JPEG, "IMG_0061.JPG", byteArrayOf(1)),
            ),
        )
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
            hostCaptureStore = MemoryHostCaptureStore(),
        )
        backend.initialize()

        backend.captureStill()

        val capacity = transport.sentContainers.indexOfFirst {
            it.type == PtpContainerType.COMMAND && it.code == CanonEosOperationCode.PC_HDD_CAPACITY
        }
        val shutter = transport.sentContainers.indexOfFirst {
            it.type == PtpContainerType.COMMAND && it.code == CanonEosOperationCode.REMOTE_RELEASE_ON
        }
        assertTrue(capacity >= 0)
        assertTrue(capacity < shutter)
        assertEquals(listOf(0x0FFF_FFFFL, 0x1000L, 1L), transport.sentContainers[capacity].parameters())
        backend.close()
    }

    @Test
    fun canonHostCaptureFailureLeavesNoFileAndDoesNotAcknowledgeTransfer() = runTest {
        val transport = CanonEosScriptedTransport(
            captureDestination = CanonEosPtp.CAPTURE_DESTINATION_HOST.toInt(),
            advertiseCardCaptureDestination = false,
            hostCaptureObjects = listOf(
                HostCaptureObject(0x71, PtpObjectFormat.EXIF_JPEG, "IMG_0071.JPG", byteArrayOf(1, 2, 3)),
            ),
            rejectPartialAtOffset = 0,
        )
        val store = MemoryHostCaptureStore()
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
            hostCaptureStore = store,
        )
        backend.initialize()

        val failure = runCatching { backend.captureStill() }.exceptionOrNull()

        assertTrue(failure is PtpResponseException)
        assertTrue(store.list().isEmpty())
        assertFalse(transport.hasOperation(CanonEosOperationCode.TRANSFER_COMPLETE))
        backend.close()
    }

    @Test
    fun canonCaptureRestoresCameraAdvertisedCardDestinationBeforeShutter() = runTest {
        val transport = CanonEosScriptedTransport(
            captureDestination = CanonEosPtp.CAPTURE_DESTINATION_HOST.toInt(),
        )
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
        )
        backend.initialize()

        backend.captureStill()

        val destinationWrite = transport.sentContainers.indexOfFirst { container ->
            container.type == PtpContainerType.DATA &&
                container.code == CanonEosOperationCode.SET_DEVICE_PROP_VALUE_EX &&
                container.parameters().getOrNull(1)?.toInt() == CanonEosPropertyCode.CAPTURE_DESTINATION
        }
        val shutter = transport.sentContainers.indexOfFirst { container ->
            container.type == PtpContainerType.COMMAND &&
                container.code == CanonEosOperationCode.REMOTE_RELEASE_ON
        }

        assertTrue(destinationWrite >= 0)
        assertTrue(shutter >= 0)
        assertTrue(destinationWrite < shutter)
        val destinationFields = transport.sentContainers[destinationWrite].parameters()
        assertEquals(2L, destinationFields[2])
        backend.close()
    }

    @Test
    fun canonCaptureDoesNotRewriteAnExistingCardDestination() = runTest {
        val transport = CanonEosScriptedTransport(captureDestination = 2)
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
        )
        backend.initialize()

        backend.captureStill()

        assertFalse(transport.hasCanonPropertyWrite(CanonEosPropertyCode.CAPTURE_DESTINATION))
        backend.close()
    }

    @Test
    fun mediaPreviewRejectsOversizedObjectMetadataBeforeGetObject() = runTest {
        val transport = ScriptedTransport(
            advertiseCapture = false,
            advertisedObjectSize = 32L * 1024L * 1024L + 1L,
        )
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
        )
        backend.initialize()
        val item = backend.listMedia().single()

        val failure = runCatching { backend.mediaPreview(item) }.exceptionOrNull()

        assertFalse(item.previewAvailable)
        assertTrue(failure is PtpProtocolException)
        assertFalse(PtpOperationCode.GET_OBJECT in transport.sentOperations)
        backend.close()
    }

    @Test
    fun canonBulbExposureUsesBalancedHalfAndFullRemoteReleaseSequence() = runTest {
        val transport = CanonEosScriptedTransport(captureDestination = 2)
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
        )
        backend.initialize()

        assertTrue(backend.capabilities().matrix.supports(CameraFeature.BULB_EXPOSURE))
        val started = backend.startBulbExposure()
        val stopped = backend.stopBulbExposure()

        val releaseCommands = transport.sentContainers.filter {
            it.type == PtpContainerType.COMMAND &&
                it.code in setOf(CanonEosOperationCode.REMOTE_RELEASE_ON, CanonEosOperationCode.REMOTE_RELEASE_OFF)
        }.map { it.code to it.parameters() }
        assertEquals(
            listOf(
                CanonEosOperationCode.REMOTE_RELEASE_ON to listOf(1L, 0L),
                CanonEosOperationCode.REMOTE_RELEASE_ON to listOf(2L, 0L),
                CanonEosOperationCode.REMOTE_RELEASE_OFF to listOf(2L),
                CanonEosOperationCode.REMOTE_RELEASE_OFF to listOf(1L),
            ),
            releaseCommands,
        )
        assertTrue(started.bulbExposureActive == true)
        assertTrue(stopped.bulbExposureActive == false)
        assertTrue(CameraFeature.BULB_EXPOSURE in backend.observedFeatures())
        backend.close()
    }

    @Test
    fun canonCloseReleasesAnActiveBulbExposure() = runTest {
        val transport = CanonEosScriptedTransport(captureDestination = 2)
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
        )
        backend.initialize()

        backend.startBulbExposure()
        backend.close()

        val releaseCommands = transport.sentContainers.filter {
            it.type == PtpContainerType.COMMAND && it.code == CanonEosOperationCode.REMOTE_RELEASE_OFF
        }.map { it.parameters() }
        assertEquals(listOf(listOf(2L), listOf(1L)), releaseCommands)
        assertTrue(transport.closed)
    }

    @Test
    fun canonFailedFullBulbPressAttemptsFullAndHalfRelease() = runTest {
        val transport = CanonEosScriptedTransport(rejectFullRemotePress = true)
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
        )
        backend.initialize()

        val failure = runCatching { backend.startBulbExposure() }.exceptionOrNull()

        val releaseCommands = transport.sentContainers.filter {
            it.type == PtpContainerType.COMMAND && it.code == CanonEosOperationCode.REMOTE_RELEASE_OFF
        }.map { it.parameters() }
        assertTrue(failure is PtpResponseException)
        assertEquals(listOf(listOf(2L), listOf(1L)), releaseCommands)
        assertFalse(backend.status().bulbExposureActive == true)
        backend.close()
    }

    @Test
    fun canonFailedHalfBulbPressStillAttemptsFullAndHalfRelease() = runTest {
        val transport = CanonEosScriptedTransport(rejectHalfRemotePress = true)
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
        )
        backend.initialize()

        val failure = runCatching { backend.startBulbExposure() }.exceptionOrNull()

        val releaseCommands = transport.sentContainers.filter {
            it.type == PtpContainerType.COMMAND && it.code == CanonEosOperationCode.REMOTE_RELEASE_OFF
        }.map { it.parameters() }
        assertTrue(failure is PtpResponseException)
        assertEquals(listOf(listOf(2L), listOf(1L)), releaseCommands)
        assertFalse(backend.status().bulbExposureActive == true)
        backend.close()
    }

    @Test
    fun canonCaptureRefusesHostDestinationWhenNoCardTargetIsAdvertised() = runTest {
        val transport = CanonEosScriptedTransport(
            captureDestination = CanonEosPtp.CAPTURE_DESTINATION_HOST.toInt(),
            advertiseCardCaptureDestination = false,
        )
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
        )
        backend.initialize()

        val failure = runCatching { backend.captureStill() }.exceptionOrNull()

        assertTrue(failure is PtpProtocolException)
        assertTrue(failure?.message.orEmpty().contains("memory-card capture destination"))
        assertFalse(transport.hasOperation(CanonEosOperationCode.REMOTE_RELEASE_ON))
        backend.close()
    }

    @Test
    fun canonCaptureStopsBeforeShutterWhenCardDestinationWriteIsRejected() = runTest {
        val transport = CanonEosScriptedTransport(
            captureDestination = CanonEosPtp.CAPTURE_DESTINATION_HOST.toInt(),
            rejectPropertyCode = CanonEosPropertyCode.CAPTURE_DESTINATION,
        )
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
        )
        backend.initialize()

        val failure = runCatching { backend.captureStill() }.exceptionOrNull()

        assertTrue(failure is PtpResponseException)
        assertFalse(transport.hasOperation(CanonEosOperationCode.REMOTE_RELEASE_ON))
        backend.close()
    }

    @Test
    fun canonAutofocusFallsBackToBalancedHalfPressWithoutDedicatedOperations() = runTest {
        val transport = CanonEosScriptedTransport(advertiseDedicatedAutofocus = false)
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
        )
        backend.initialize()

        assertTrue(backend.capabilities().matrix.supports(CameraFeature.AUTOFOCUS))
        backend.autofocus()

        assertFalse(transport.hasOperation(CanonEosOperationCode.DO_AF))
        assertFalse(transport.hasOperation(CanonEosOperationCode.AF_CANCEL))
        assertTrue(transport.hasOperation(CanonEosOperationCode.REMOTE_RELEASE_ON))
        assertTrue(transport.hasOperation(CanonEosOperationCode.REMOTE_RELEASE_OFF))
        backend.close()
    }

    @Test
    fun canonDedicatedAutofocusDoesNotRequireRemoteReleaseOperations() = runTest {
        val transport = CanonEosScriptedTransport(advertiseRemoteRelease = false)
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
        )
        backend.initialize()

        val capabilities = backend.capabilities()
        backend.autofocus()
        val halfPressFailure = runCatching { backend.halfPressShutter() }.exceptionOrNull()

        assertTrue(capabilities.matrix.supports(CameraFeature.AUTOFOCUS))
        assertFalse(capabilities.matrix.supports(CameraFeature.SHUTTER_HALF_PRESS))
        assertFalse(capabilities.matrix.supports(CameraFeature.STILL_CAPTURE))
        assertTrue(transport.hasOperation(CanonEosOperationCode.DO_AF))
        assertTrue(transport.hasOperation(CanonEosOperationCode.AF_CANCEL))
        assertTrue(halfPressFailure is UnsupportedOperationException)
        backend.close()
    }

    @Test
    fun canonDedicatedAutofocusCancelsAfterStartFailure() = runTest {
        val transport = CanonEosScriptedTransport(
            rejectOperationCode = CanonEosOperationCode.DO_AF,
        )
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
        )
        backend.initialize()

        val failure = runCatching { backend.autofocus() }.exceptionOrNull()

        assertTrue(failure is PtpResponseException)
        assertTrue(transport.hasOperation(CanonEosOperationCode.DO_AF))
        assertTrue(transport.hasOperation(CanonEosOperationCode.AF_CANCEL))
        assertFalse(transport.hasOperation(CanonEosOperationCode.REMOTE_RELEASE_ON))
        backend.close()
    }

    @Test
    fun canonDedicatedAutofocusCancelsCameraWhenCoroutineIsCancelled() = runTest {
        val transport = CanonEosScriptedTransport()
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
        )
        backend.initialize()

        val autofocus = launch(start = CoroutineStart.UNDISPATCHED) {
            backend.autofocus()
        }
        assertTrue(transport.hasOperation(CanonEosOperationCode.DO_AF))

        autofocus.cancelAndJoin()

        assertTrue(transport.hasOperation(CanonEosOperationCode.AF_CANCEL))
        backend.close()
    }

    @Test fun canonDedicatedAutofocusLostStartAndFailedCancelRetainsOriginalStop() = runTest {
        val rejectedOperations = mutableSetOf(CanonEosOperationCode.AF_CANCEL)
        val transport = CanonEosScriptedTransport(
            loseNextAutofocusResponse = true,
            rejectedAutofocusOperations = rejectedOperations,
        )
        var openedOwners = 0
        val backend = UsbPtpCameraBackend(CameraConnection.AndroidUsbPtp("synthetic-usb-A"), PtpTransportFactory {
            openedOwners += 1
            transport
        })
        backend.initialize()

        val failure = runCatching { backend.autofocus() }.exceptionOrNull()

        assertTrue("USB_AF_LOST_START_OWNER", failure is AutofocusReleaseException)
        assertAutofocusCancelFailure(failure, transport.autofocusResponseFailure)
        // This peer applied DO_AF before losing its response. No receive is not a rejection.
        assertEquals(1, transport.appliedAutofocusStarts.size)
        assertTrue(transport.acknowledgedAutofocusStarts.isEmpty())
        assertTrue(transport.acknowledgedAutofocusCancels.isEmpty())
        assertEquals(listOf(
            CanonEosOperationCode.DO_AF to emptyList<Long>(),
            CanonEosOperationCode.AF_CANCEL to emptyList<Long>(),
        ), transport.dedicatedAutofocusCommands())
        assertFalse(CameraFeature.AUTOFOCUS in backend.observedFeatures())
        rejectedOperations.clear()
        val retryStart = transport.sentContainers.size

        backend.retryAutofocusStop()

        assertEquals(listOf(CanonEosOperationCode.AF_CANCEL to emptyList<Long>()),
            transport.sentContainers.drop(retryStart).map { it.code to it.parameters() })
        assertEquals(1, transport.acknowledgedAutofocusCancels.size)
        assertEquals(1, transport.appliedAutofocusStarts.size)
        assertEquals(1, openedOwners)
        assertFalse(CameraFeature.AUTOFOCUS in backend.observedFeatures())
        val acknowledgedStopCount = transport.sentContainers.size
        backend.retryAutofocusStop()
        assertEquals(acknowledgedStopCount, transport.sentContainers.size)
        backend.close()
    }

    @Test fun canonDedicatedAutofocusAcknowledgedStartWithFailedCancelBlocksNextStart() = runTest {
        val rejectedOperations = mutableSetOf(CanonEosOperationCode.AF_CANCEL)
        val transport = CanonEosScriptedTransport(rejectedAutofocusOperations = rejectedOperations)
        val backend = UsbPtpCameraBackend(CameraConnection.AndroidUsbPtp("synthetic-usb-A"), PtpTransportFactory { transport })
        backend.initialize()

        val failure = runCatching { backend.autofocus() }.exceptionOrNull()

        assertTrue("USB_AF_ACK_STOP_OWNER", failure is AutofocusReleaseException)
        assertAutofocusCancelFailure(failure)
        assertEquals(transport.appliedAutofocusStarts, transport.acknowledgedAutofocusStarts)
        assertEquals(1, transport.acknowledgedAutofocusStarts.size)
        val blockedCommands = transport.dedicatedAutofocusCommands()
        val blockedStart = runCatching { backend.autofocus() }.exceptionOrNull()
        assertTrue(blockedStart is IllegalStateException)
        assertEquals(blockedCommands, transport.dedicatedAutofocusCommands())
        assertFalse(CameraFeature.AUTOFOCUS in backend.observedFeatures())
        val failedRetryStart = transport.sentContainers.size
        assertTrue(runCatching { backend.retryAutofocusStop() }.exceptionOrNull() is AutofocusReleaseException)
        assertEquals(listOf(CanonEosOperationCode.AF_CANCEL to emptyList<Long>()),
            transport.sentContainers.drop(failedRetryStart).map { it.code to it.parameters() })
        rejectedOperations.clear()
        val retryStart = transport.sentContainers.size
        backend.retryAutofocusStop()
        assertEquals(listOf(CanonEosOperationCode.AF_CANCEL to emptyList<Long>()),
            transport.sentContainers.drop(retryStart).map { it.code to it.parameters() })
        assertFalse(CameraFeature.AUTOFOCUS in backend.observedFeatures())

        backend.autofocus()

        assertEquals(2, transport.appliedAutofocusStarts.size)
        assertEquals(transport.appliedAutofocusStarts, transport.acknowledgedAutofocusStarts)
        assertEquals(2, transport.acknowledgedAutofocusCancels.size)
        assertTrue(CameraFeature.AUTOFOCUS in backend.observedFeatures())
        assertTrue(transport.remoteShutterCommands().isEmpty())
        backend.close()
    }

    @Test fun canonDedicatedAutofocusCancellationWithFailedCancelRetainsOriginalStop() = runTest {
        val rejectedOperations = mutableSetOf(CanonEosOperationCode.AF_CANCEL)
        val transport = CanonEosScriptedTransport(
            rejectedAutofocusOperations = rejectedOperations,
            gateNextAutofocusResponse = true,
            requireActiveAutofocusCancelReceipt = true,
        )
        var openedOwners = 0
        val backend = UsbPtpCameraBackend(CameraConnection.AndroidUsbPtp("synthetic-usb-A"), PtpTransportFactory {
            openedOwners += 1
            transport
        })
        backend.initialize()
        var failure: Throwable? = null
        val autofocus = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { backend.autofocus() }.also { failure = it.exceptionOrNull() }
        }
        transport.autofocusResponseAwaited.await()
        assertEquals(1, transport.appliedAutofocusStarts.size)
        assertTrue(transport.acknowledgedAutofocusStarts.isEmpty())

        autofocus.cancelAndJoin()

        assertTrue(autofocus.isCancelled)
        assertTrue(failure is AutofocusReleaseException)
        assertAutofocusCancelFailure(failure, expectCancellation = true)
        assertEquals(listOf(
            CanonEosOperationCode.DO_AF to emptyList<Long>(),
            CanonEosOperationCode.AF_CANCEL to emptyList<Long>(),
        ), transport.dedicatedAutofocusCommands())
        // The receipt checks ensureActive, so the failed Stop was actually read outside cancellation.
        assertTrue(transport.acknowledgedAutofocusCancels.isEmpty())
        rejectedOperations.clear()
        val retryStart = transport.sentContainers.size
        backend.retryAutofocusStop()
        assertEquals(listOf(CanonEosOperationCode.AF_CANCEL to emptyList<Long>()),
            transport.sentContainers.drop(retryStart).map { it.code to it.parameters() })
        assertEquals(1, transport.appliedAutofocusStarts.size)
        assertEquals(1, transport.acknowledgedAutofocusCancels.size)
        assertEquals(1, openedOwners)
        assertFalse(CameraFeature.AUTOFOCUS in backend.observedFeatures())
        backend.close()
    }

    @Test fun canonDedicatedAutofocusCloseRetriesSavedCancelBeforeOriginalSessionShutdown() = runTest {
        val rejectedOperations = mutableSetOf(CanonEosOperationCode.AF_CANCEL)
        val transport = CanonEosScriptedTransport(rejectedAutofocusOperations = rejectedOperations)
        var openedOwners = 0
        val backend = UsbPtpCameraBackend(CameraConnection.AndroidUsbPtp("synthetic-usb-A"), PtpTransportFactory {
            openedOwners += 1
            transport
        })
        backend.initialize()
        assertTrue(runCatching { backend.autofocus() }.exceptionOrNull() is AutofocusReleaseException)
        rejectedOperations.clear()
        val closeStart = transport.sentContainers.size

        backend.close()

        val closeCommands = transport.sentContainers.drop(closeStart)
        assertEquals(listOf(CanonEosOperationCode.AF_CANCEL to emptyList<Long>()),
            closeCommands.filter { it.code == CanonEosOperationCode.AF_CANCEL }.map { it.code to it.parameters() })
        assertTrue(closeCommands.none { it.code == CanonEosOperationCode.DO_AF })
        assertEquals(CanonEosOperationCode.AF_CANCEL, closeCommands.first().code)
        assertTrue(closeCommands.indexOfFirst { it.code == CanonEosOperationCode.AF_CANCEL } <
            closeCommands.indexOfFirst { it.code == PtpOperationCode.CLOSE_SESSION })
        assertEquals(1, transport.appliedAutofocusStarts.size)
        assertEquals(1, transport.acknowledgedAutofocusCancels.size)
        assertEquals(1, openedOwners)
        assertTrue(transport.closed)
        val closedCommandCount = transport.sentContainers.size
        backend.retryAutofocusStop()
        assertEquals(closedCommandCount, transport.sentContainers.size)
    }

    @Test fun canonDedicatedAutofocusFailedClosePreservesTypedStopAndNeverRebindsReplacement() = runTest {
        val shutdownFailure = java.io.IOException("Synthetic autofocus owner shutdown failed")
        val transportA = CanonEosScriptedTransport(
            rejectedAutofocusOperations = mutableSetOf(CanonEosOperationCode.AF_CANCEL),
            closeFailure = shutdownFailure,
        )
        val transportB = CanonEosScriptedTransport()
        var openedOwners = 0
        val backend = UsbPtpCameraBackend(CameraConnection.AndroidUsbPtp("synthetic-usb-A"), PtpTransportFactory {
            openedOwners += 1
            when (openedOwners) {
                1 -> transportA
                2 -> transportB
                else -> error("Unexpected synthetic autofocus owner")
            }
        })
        backend.initialize()
        assertTrue(runCatching { backend.autofocus() }.exceptionOrNull() is AutofocusReleaseException)
        val closeStart = transportA.sentContainers.size

        val closeFailure = runCatching { backend.close() }.exceptionOrNull()

        assertTrue(closeFailure is AutofocusReleaseException)
        val releaseFailure = closeFailure as AutofocusReleaseException
        assertAutofocusCancelFailure(releaseFailure, shutdownFailure)
        assertEquals(setOf(PreviousConnectionSafetyWarning.SHUTTER), previousConnectionSafetyWarnings(releaseFailure))
        val closeCommands = transportA.sentContainers.drop(closeStart)
        assertEquals(1, closeCommands.count { it.code == CanonEosOperationCode.AF_CANCEL })
        assertTrue(closeCommands.none { it.code == CanonEosOperationCode.DO_AF })
        assertTrue(closeCommands.indexOfFirst { it.code == CanonEosOperationCode.AF_CANCEL } <
            closeCommands.indexOfFirst { it.code == PtpOperationCode.CLOSE_SESSION })
        assertTrue(transportA.closed)
        assertEquals(1, openedOwners)

        // Deliberately exercise the backend below the repository's replacement guard: the
        // captured, now-closed PtpSession must not redirect its saved Stop to a mutable B.
        backend.initialize()
        val originalClosedCount = transportA.sentContainers.size
        val replacementCount = transportB.sentContainers.size
        val retryFailure = runCatching { backend.retryAutofocusStop() }.exceptionOrNull()
        assertTrue(retryFailure is AutofocusReleaseException)
        assertAutofocusClosedOriginalSessionFailure(retryFailure)
        assertEquals(originalClosedCount, transportA.sentContainers.size)
        assertEquals(replacementCount, transportB.sentContainers.size)
        assertTrue(transportB.dedicatedAutofocusCommands().isEmpty())
        assertEquals(2, openedOwners)
        assertTrue(runCatching { backend.close() }.exceptionOrNull() is AutofocusReleaseException)
        assertTrue(transportB.dedicatedAutofocusCommands().isEmpty())
        assertTrue(transportB.closed)
    }

    @Test fun canonDedicatedAutofocusFailedRetirementBlocksReplacementBackend() = runTest {
        val transportA = CanonEosScriptedTransport(
            loseNextAutofocusResponse = true,
            rejectedAutofocusOperations = mutableSetOf(CanonEosOperationCode.AF_CANCEL),
        )
        val transportB = CanonEosScriptedTransport()
        val openedDevices = mutableListOf<String?>()
        val repository = CameraRepository(CameraBackendFactory(ptpTransportFactory = PtpTransportFactory { connection ->
            openedDevices += connection.deviceName
            when (connection.deviceName) {
                "synthetic-usb-A" -> transportA
                "synthetic-usb-B" -> transportB
                else -> error("Unexpected synthetic autofocus owner")
            }
        }))
        repository.connectUsb("synthetic-usb-A", CANON_USB_VENDOR_ID, 0x1234, startLiveView = false)
        val autofocusFailure = runCatching { repository.autofocus() }.exceptionOrNull()
        assertTrue(autofocusFailure != null)
        val backendField = CameraRepository::class.java.getDeclaredField("backend").apply { isAccessible = true }
        val originalBackend = backendField.get(repository)
        val retirementStart = transportA.sentContainers.size

        val replacementFailure = runCatching {
            repository.connectUsb("synthetic-usb-B", CANON_USB_VENDOR_ID, 0x1235, startLiveView = false)
        }.exceptionOrNull()

        assertTrue("USB_AF_RETIREMENT_BLOCKS_REPLACEMENT", replacementFailure is ConnectionRetirementBlockedException)
        assertTrue(autofocusFailure is AutofocusReleaseException)
        assertTrue(repository.connectionRetirementRevision > 0L)
        assertEquals(setOf(PreviousConnectionSafetyWarning.SHUTTER), repository.connectionRetirementSafetyWarnings)
        assertSame(originalBackend, backendField.get(repository))
        assertEquals(listOf("synthetic-usb-A"), openedDevices)
        assertTrue(transportB.sentContainers.isEmpty())
        assertTrue(transportA.closed)
        val retirementCommands = transportA.sentContainers.drop(retirementStart)
        // The repository's best-effort retry cannot hide close's still-failing original Stop.
        assertEquals(listOf(
            CanonEosOperationCode.AF_CANCEL to emptyList<Long>(),
            CanonEosOperationCode.AF_CANCEL to emptyList<Long>(),
        ), retirementCommands.filter { it.code == CanonEosOperationCode.AF_CANCEL }.map { it.code to it.parameters() })
        assertTrue(retirementCommands.none { it.code == CanonEosOperationCode.DO_AF })
        assertTrue(retirementCommands.indexOfLast { it.code == CanonEosOperationCode.AF_CANCEL } <
            retirementCommands.indexOfFirst { it.code == PtpOperationCode.CLOSE_SESSION })
        val retainedRevision = repository.connectionRetirementRevision
        val retiredCommandCount = transportA.sentContainers.size
        assertTrue(runCatching {
            repository.connectUsb("synthetic-usb-B", CANON_USB_VENDOR_ID, 0x1235, startLiveView = false)
        }.exceptionOrNull() is ConnectionRetirementBlockedException)
        assertEquals(retainedRevision, repository.connectionRetirementRevision)
        assertEquals(retiredCommandCount, transportA.sentContainers.size)
        assertSame(originalBackend, backendField.get(repository))
        assertEquals(listOf("synthetic-usb-A"), openedDevices)
        assertTrue(transportB.sentContainers.isEmpty())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun canonDedicatedAutofocusViewModelFailedStopKeepsFocusBusyUntilRetry() = runTest {
        val rejectedOperations = mutableSetOf(CanonEosOperationCode.AF_CANCEL)
        val transport = CanonEosScriptedTransport(
            advertiseMediaBrowser = true,
            loseNextAutofocusResponse = true,
            rejectedAutofocusOperations = rejectedOperations,
        )
        withUsbReleaseViewModel(transport) { viewModel, repository, openedDevices ->
            val states = mutableListOf<CameraUiState>()
            val observer = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                viewModel.uiState.collect { states += it }
            }
            try {
                viewModel.autofocus()
                testScheduler.runCurrent()

                val failed = viewModel.uiState.value
                assertEquals("USB_AF_VM_RELEASE_FAILED", AutofocusHoldState.RELEASE_FAILED, failed.autofocusHoldState)
                assertTrue(failed.connected)
                assertTrue(failed.isBusy(CameraOperation.FOCUS))
                assertTrue(CameraOperation.FOCUS in failed.pendingOperations)
                assertEquals(CameraOperation.FOCUS, failed.errorOperation)
                // Stopped-preview reconciliation clears presentation, not saved Stop ownership.
                assertTrue(states.any { it.focusFeedback == FocusFeedback.FAILURE })
                assertNull(failed.focusFeedback)
                assertEquals(1, transport.appliedAutofocusStarts.size)
                assertTrue(transport.acknowledgedAutofocusStarts.isEmpty())
                assertTrue(transport.acknowledgedAutofocusCancels.isEmpty())
                assertFalse(CameraFeature.AUTOFOCUS in repository.observedFeatures())
                val blockedCommands = transport.dedicatedAutofocusCommands()
                viewModel.autofocus()
                testScheduler.runCurrent()
                assertEquals(blockedCommands, transport.dedicatedAutofocusCommands())
                rejectedOperations.clear()
                val retryStart = transport.dedicatedAutofocusCommands().size

                viewModel.retryHeldAutofocusStop()
                testScheduler.runCurrent()

                assertEquals(listOf(CanonEosOperationCode.AF_CANCEL to emptyList<Long>()),
                    transport.dedicatedAutofocusCommands().drop(retryStart))
                val recovered = viewModel.uiState.value
                assertEquals(AutofocusHoldState.IDLE, recovered.autofocusHoldState)
                assertFalse(recovered.isBusy(CameraOperation.FOCUS))
                assertFalse(CameraOperation.FOCUS in recovered.pendingOperations)
                assertNull(recovered.error)
                assertNull(recovered.errorOperation)
                assertNull(recovered.focusFeedback)
                assertEquals(1, transport.appliedAutofocusStarts.size)
                assertEquals(1, transport.acknowledgedAutofocusCancels.size)
                assertEquals(listOf("synthetic-usb-A"), openedDevices)
                assertFalse(CameraFeature.AUTOFOCUS in repository.observedFeatures())
                assertTrue(states.none { it.focusFeedback in setOf(FocusFeedback.ACCEPTED, FocusFeedback.SUCCESS) })
                val acknowledgedCommands = transport.dedicatedAutofocusCommands()
                viewModel.retryHeldAutofocusStop()
                testScheduler.runCurrent()
                assertEquals(acknowledgedCommands, transport.dedicatedAutofocusCommands())
            } finally {
                observer.cancel()
            }
        }
    }

    @Test fun canonDedicatedAutofocusLostStartWithAcknowledgedCancelDoesNotRetainStop() = runTest {
        val transport = CanonEosScriptedTransport(loseNextAutofocusResponse = true)
        val backend = UsbPtpCameraBackend(CameraConnection.AndroidUsbPtp("synthetic-usb-A"), PtpTransportFactory { transport })
        backend.initialize()

        val failure = runCatching { backend.autofocus() }.exceptionOrNull()

        assertSame(transport.autofocusResponseFailure, failure)
        assertFalse(failure is PtpResponseException)
        assertTrue(failure?.suppressed?.isEmpty() == true)
        assertEquals(1, transport.appliedAutofocusStarts.size)
        assertTrue(transport.acknowledgedAutofocusStarts.isEmpty())
        assertEquals(1, transport.acknowledgedAutofocusCancels.size)
        assertFalse(CameraFeature.AUTOFOCUS in backend.observedFeatures())
        val stoppedCommandCount = transport.sentContainers.size
        backend.retryAutofocusStop()
        assertEquals(stoppedCommandCount, transport.sentContainers.size)

        backend.autofocus()

        assertEquals(2, transport.appliedAutofocusStarts.size)
        assertEquals(listOf(transport.appliedAutofocusStarts.last()), transport.acknowledgedAutofocusStarts)
        assertEquals(2, transport.acknowledgedAutofocusCancels.size)
        assertTrue(CameraFeature.AUTOFOCUS in backend.observedFeatures())
        assertTrue(transport.remoteShutterCommands().isEmpty())
        val autofocusCommands = transport.dedicatedAutofocusCommands()
        backend.close()
        assertEquals(autofocusCommands, transport.dedicatedAutofocusCommands())
    }

    @Test
    fun canonTouchAutofocusMapsNormalizedPointToAdvertisedSensorGeometry() = runTest {
        val transport = CanonEosScriptedTransport(
            advertiseTouchAutofocus = true,
            liveViewSensorSize = 6_000 to 4_000,
        )
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
        )
        backend.initialize()

        assertTrue(backend.capabilities().matrix.supports(CameraFeature.TAP_FOCUS))
        backend.startLiveView(LiveViewRequest())
        backend.liveViewFrame(cacheKey = 1)
        val result = backend.tapFocus(x = 0.25, y = 0.75)
        val status = backend.status()

        assertTrue(result.ok)
        assertEquals(0.25, result.x, 0.0)
        assertEquals(0.75, result.y, 0.0)
        assertTrue(CameraFeature.TAP_FOCUS in backend.observedFeatures())
        assertTrue(status.rawTransportJson.contains("\"canonLiveViewGeometry\":{\"width\":6000,\"height\":4000}"))
        val touch = transport.sentContainers.single { container ->
            container.type == PtpContainerType.COMMAND &&
                container.code == CanonEosOperationCode.TOUCH_AF_POSITION
        }
        assertEquals(listOf(3L, 1_500L, 3_000L), touch.parameters())
        val touchIndex = transport.sentContainers.indexOf(touch)
        val autofocusIndex = transport.sentContainers.indexOfFirst { container ->
            container.type == PtpContainerType.COMMAND && container.code == CanonEosOperationCode.DO_AF
        }
        val cancelIndex = transport.sentContainers.indexOfFirst { container ->
            container.type == PtpContainerType.COMMAND && container.code == CanonEosOperationCode.AF_CANCEL
        }
        assertTrue(autofocusIndex > touchIndex)
        assertTrue(cancelIndex > autofocusIndex)
        backend.stopLiveView()
        backend.close()
    }

    @Test
    fun canonTouchAutofocusIsUnavailableWithoutAdvertisedOperation() = runTest {
        val transport = CanonEosScriptedTransport(liveViewSensorSize = 6_000 to 4_000)
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
        )
        backend.initialize()

        val failure = runCatching { backend.tapFocus(x = 0.5, y = 0.5) }.exceptionOrNull()

        assertFalse(backend.capabilities().matrix.supports(CameraFeature.TAP_FOCUS))
        assertTrue(failure is UnsupportedOperationException)
        assertFalse(transport.hasOperation(CanonEosOperationCode.TOUCH_AF_POSITION))
        backend.close()
    }

    @Test
    fun canonTouchAutofocusRequiresActiveLiveViewAndValidCoordinates() = runTest {
        val transport = CanonEosScriptedTransport(
            advertiseTouchAutofocus = true,
            liveViewSensorSize = 6_000 to 4_000,
        )
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
        )
        backend.initialize()

        val inactiveFailure = runCatching { backend.tapFocus(x = 0.5, y = 0.5) }.exceptionOrNull()
        backend.startLiveView(LiveViewRequest())
        val coordinateFailure = runCatching { backend.tapFocus(x = -0.1, y = 0.5) }.exceptionOrNull()

        assertTrue(inactiveFailure is PtpProtocolException)
        assertTrue(inactiveFailure?.message.orEmpty().contains("active Live View"))
        assertTrue(coordinateFailure is PtpProtocolException)
        assertTrue(coordinateFailure?.message.orEmpty().contains("normalized"))
        assertFalse(transport.hasOperation(CanonEosOperationCode.TOUCH_AF_POSITION))
        backend.stopLiveView()
        backend.close()
    }

    @Test
    fun canonTouchAutofocusRefusesToGuessMissingSensorGeometry() = runTest {
        val transport = CanonEosScriptedTransport(advertiseTouchAutofocus = true)
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
        )
        backend.initialize()
        backend.startLiveView(LiveViewRequest())

        val failure = runCatching { backend.tapFocus(x = 0.5, y = 0.5) }.exceptionOrNull()

        assertTrue(failure is PtpProtocolException)
        assertTrue(failure?.message.orEmpty().contains("block 0x0E"))
        assertFalse(transport.hasOperation(CanonEosOperationCode.TOUCH_AF_POSITION))
        assertFalse(CameraFeature.TAP_FOCUS in backend.observedFeatures())
        backend.stopLiveView()
        backend.close()
    }

    @Test
    fun canonTouchAutofocusDoesNotReportSuccessWhenCameraRejectsPosition() = runTest {
        val transport = CanonEosScriptedTransport(
            advertiseTouchAutofocus = true,
            liveViewSensorSize = 6_000 to 4_000,
            rejectOperationCode = CanonEosOperationCode.TOUCH_AF_POSITION,
        )
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
        )
        backend.initialize()
        backend.startLiveView(LiveViewRequest())
        backend.liveViewFrame(cacheKey = 1)

        val failure = runCatching { backend.tapFocus(x = 0.5, y = 0.5) }.exceptionOrNull()

        assertTrue(failure is PtpResponseException)
        assertTrue(transport.hasOperation(CanonEosOperationCode.TOUCH_AF_POSITION))
        assertFalse(transport.hasOperation(CanonEosOperationCode.DO_AF))
        assertFalse(CameraFeature.TAP_FOCUS in backend.observedFeatures())
        backend.stopLiveView()
        backend.close()
    }

    @Test
    fun canonClickWhiteBalanceMapsNormalizedPointWithoutStartingAutofocus() = runTest {
        val transport = CanonEosScriptedTransport(
            advertiseClickWhiteBalance = true,
            liveViewSensorSize = 6_000 to 4_000,
        )
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
        )
        backend.initialize()

        assertTrue(backend.capabilities().matrix.supports(CameraFeature.CLICK_WHITE_BALANCE))
        backend.startLiveView(LiveViewRequest())
        backend.liveViewFrame(cacheKey = 1)
        val status = backend.clickWhiteBalance(x = 0.4, y = 0.6)

        assertTrue(status.connected)
        assertTrue(CameraFeature.CLICK_WHITE_BALANCE in backend.observedFeatures())
        val click = transport.sentContainers.single { container ->
            container.type == PtpContainerType.COMMAND &&
                container.code == CanonEosOperationCode.CLICK_WHITE_BALANCE
        }
        assertEquals(listOf(2_400L, 2_400L), click.parameters())
        assertFalse(transport.hasOperation(CanonEosOperationCode.DO_AF))
        assertFalse(transport.hasOperation(CanonEosOperationCode.AF_CANCEL))
        backend.stopLiveView()
        backend.close()
    }

    @Test
    fun canonClickWhiteBalanceIsUnavailableWithoutAdvertisedOperation() = runTest {
        val transport = CanonEosScriptedTransport(liveViewSensorSize = 6_000 to 4_000)
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
        )
        backend.initialize()

        val failure = runCatching { backend.clickWhiteBalance(x = 0.5, y = 0.5) }.exceptionOrNull()

        assertFalse(backend.capabilities().matrix.supports(CameraFeature.CLICK_WHITE_BALANCE))
        assertTrue(failure is UnsupportedOperationException)
        assertFalse(transport.hasOperation(CanonEosOperationCode.CLICK_WHITE_BALANCE))
        backend.close()
    }

    @Test
    fun canonClickWhiteBalanceRequiresActiveLiveViewAndValidCoordinates() = runTest {
        val transport = CanonEosScriptedTransport(
            advertiseClickWhiteBalance = true,
            liveViewSensorSize = 6_000 to 4_000,
        )
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
        )
        backend.initialize()

        val inactiveFailure = runCatching { backend.clickWhiteBalance(x = 0.5, y = 0.5) }.exceptionOrNull()
        backend.startLiveView(LiveViewRequest())
        val coordinateFailure = runCatching {
            backend.clickWhiteBalance(x = Double.NaN, y = 0.5)
        }.exceptionOrNull()

        assertTrue(inactiveFailure is PtpProtocolException)
        assertTrue(inactiveFailure?.message.orEmpty().contains("active Live View"))
        assertTrue(coordinateFailure is PtpProtocolException)
        assertTrue(coordinateFailure?.message.orEmpty().contains("normalized"))
        assertFalse(transport.hasOperation(CanonEosOperationCode.CLICK_WHITE_BALANCE))
        backend.stopLiveView()
        backend.close()
    }

    @Test
    fun canonClickWhiteBalanceRefusesToGuessMissingSensorGeometry() = runTest {
        val transport = CanonEosScriptedTransport(advertiseClickWhiteBalance = true)
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
        )
        backend.initialize()
        backend.startLiveView(LiveViewRequest())

        val failure = runCatching { backend.clickWhiteBalance(x = 0.5, y = 0.5) }.exceptionOrNull()

        assertTrue(failure is PtpProtocolException)
        assertTrue(failure?.message.orEmpty().contains("block 0x0E"))
        assertFalse(transport.hasOperation(CanonEosOperationCode.CLICK_WHITE_BALANCE))
        assertFalse(CameraFeature.CLICK_WHITE_BALANCE in backend.observedFeatures())
        backend.stopLiveView()
        backend.close()
    }

    @Test
    fun canonClickWhiteBalanceDoesNotReportSuccessWhenCameraRejectsPoint() = runTest {
        val transport = CanonEosScriptedTransport(
            advertiseClickWhiteBalance = true,
            liveViewSensorSize = 6_000 to 4_000,
            rejectOperationCode = CanonEosOperationCode.CLICK_WHITE_BALANCE,
        )
        val backend = UsbPtpCameraBackend(
            connection = CameraConnection.AndroidUsbPtp("usb-r6m3"),
            transportFactory = PtpTransportFactory { transport },
        )
        backend.initialize()
        backend.startLiveView(LiveViewRequest())
        backend.liveViewFrame(cacheKey = 1)

        val failure = runCatching { backend.clickWhiteBalance(x = 0.5, y = 0.5) }.exceptionOrNull()

        assertTrue(failure is PtpResponseException)
        assertTrue(transport.hasOperation(CanonEosOperationCode.CLICK_WHITE_BALANCE))
        assertFalse(CameraFeature.CLICK_WHITE_BALANCE in backend.observedFeatures())
        backend.stopLiveView()
        backend.close()
    }

    private class ScriptedTransport(
        private val advertiseCapture: Boolean,
        private val advertiseUpload: Boolean = false,
        private val advertiseDelete: Boolean = true,
        private val advertiseThumbnail: Boolean = true,
        private val advertiseObjectInfo: Boolean = true,
        private val advertiseProtection: Boolean = true,
        private val rejectProtection: Boolean = false,
        private val protectionReadbackMatches: Boolean = true,
        private val advertiseRating: Boolean = false,
        private val ratingWritable: Boolean = true,
        private val ratingRangeMaximum: Int = 100,
        private val ratingReadbackMatches: Boolean = true,
        initialRatingWireValue: Int = 0,
        initialProtectionStatus: Int = PtpProtectionStatus.NONE,
        private val advertisedThumbnailSize: Long = THUMBNAIL_BYTES.size.toLong(),
        private val advertisedObjectSize: Long = OBJECT_BYTES.size.toLong(),
        private val descriptorFailureCode: Int? = null,
    ) : PtpTransport {
        private val incoming = ArrayDeque<PtpContainer>()
        val sentOperations = mutableListOf<Int>()
        val sentContainers = mutableListOf<PtpContainer>()
        var closed = false
        private var pendingPropertyWrite: Int? = null
        private var pendingObjectPropertyWrite = false
        private var protectionStatus = initialProtectionStatus
        private var ratingWireValue = initialRatingWireValue
        private var pendingUploadInfo: PtpObjectInfo? = null
        private var uploadedObjectInfo: PtpObjectInfo? = null
        private val properties = propertyFixtures().toMutableMap()

        override suspend fun send(container: PtpContainer) {
            sentOperations += container.code
            sentContainers += container
            val transaction = container.transactionId
            when (container.code) {
                PtpOperationCode.GET_DEVICE_INFO -> {
                    incoming += data(
                        container.code,
                        transaction,
                        deviceInfoPayload(
                            advertiseCapture,
                            advertiseDelete,
                            advertiseThumbnail,
                            advertiseObjectInfo,
                            advertiseProtection,
                            advertiseProperties = true,
                            advertiseRating = advertiseRating,
                            advertiseUpload = advertiseUpload,
                        ),
                    )
                    incoming += ok(transaction)
                }

                PtpOperationCode.OPEN_SESSION,
                PtpOperationCode.CLOSE_SESSION,
                PtpOperationCode.INITIATE_CAPTURE,
                PtpOperationCode.DELETE_OBJECT,
                -> incoming += ok(transaction)

                PtpOperationCode.SET_OBJECT_PROTECTION -> {
                    if (rejectProtection) {
                        incoming += PtpContainer(
                            PtpContainerType.RESPONSE,
                            PtpResponseCode.GENERAL_ERROR,
                            transaction,
                        )
                    } else {
                        if (protectionReadbackMatches) {
                            protectionStatus = container.parameterU32(offset = 4).toInt()
                        }
                        incoming += ok(transaction)
                    }
                }

                PtpOperationCode.GET_STORAGE_IDS -> {
                    incoming += data(container.code, transaction, Writer().apply {
                        u32(1)
                        u32(STORAGE_ID)
                    }.bytes())
                    incoming += ok(transaction)
                }

                PtpOperationCode.GET_STORAGE_INFO -> {
                    incoming += data(container.code, transaction, storageInfoPayload())
                    incoming += ok(transaction)
                }

                PtpOperationCode.GET_OBJECT_HANDLES -> {
                    incoming += data(container.code, transaction, Writer().apply {
                        u32(1)
                        u32(OBJECT_HANDLE)
                    }.bytes())
                    incoming += ok(transaction)
                }

                PtpOperationCode.GET_OBJECT_INFO -> {
                    val requestedHandle = container.parameterU32()
                    val payload = if (requestedHandle == UPLOADED_OBJECT_HANDLE) {
                        PtpDatasets.encodeObjectInfo(
                            uploadedObjectInfo ?: error("Uploaded ObjectInfo was requested before SendObject completed.")
                        )
                    } else {
                        objectInfoPayload(advertisedThumbnailSize, advertisedObjectSize, protectionStatus)
                    }
                    incoming += data(
                        container.code,
                        transaction,
                        payload,
                    )
                    incoming += ok(transaction)
                }

                PtpOperationCode.SEND_OBJECT_INFO -> {
                    if (container.type == PtpContainerType.DATA) {
                        pendingUploadInfo = PtpDatasets.objectInfo(0, container.payload)
                        incoming += ok(transaction, STORAGE_ID, UINT32_MAX, UPLOADED_OBJECT_HANDLE)
                    }
                }

                PtpOperationCode.SEND_OBJECT -> {
                    if (container.type == PtpContainerType.DATA) {
                        val pending = pendingUploadInfo ?: error("SendObject data arrived without ObjectInfo.")
                        check(container.payload.size.toLong() == pending.sizeBytes)
                        uploadedObjectInfo = pending.copy(
                            handle = UPLOADED_OBJECT_HANDLE,
                            storageId = STORAGE_ID,
                            parentObject = UINT32_MAX,
                        )
                        incoming += ok(transaction)
                    }
                }

                PtpOperationCode.GET_OBJECT_PROPS_SUPPORTED -> {
                    incoming += data(container.code, transaction, Writer().apply {
                        u32(if (advertiseRating) 1 else 0)
                        if (advertiseRating) u16(MtpObjectPropertyCode.RATING)
                    }.bytes())
                    incoming += ok(transaction)
                }

                PtpOperationCode.GET_OBJECT_PROP_DESC -> {
                    incoming += data(container.code, transaction, Writer().apply {
                        u16(MtpObjectPropertyCode.RATING)
                        u16(PtpDataType.UINT16)
                        u8(if (ratingWritable) 1 else 0)
                        u16(0)
                        u32(0)
                        u8(1)
                        u16(0)
                        u16(ratingRangeMaximum)
                        u16(1)
                    }.bytes())
                    incoming += ok(transaction)
                }

                PtpOperationCode.GET_OBJECT_PROP_VALUE -> {
                    check(container.parameterU32() == OBJECT_HANDLE) { "Rating read used the wrong object handle." }
                    check(container.parameterU32(offset = 4).toInt() == MtpObjectPropertyCode.RATING) {
                        "Rating read used the wrong object property."
                    }
                    incoming += data(
                        container.code,
                        transaction,
                        PtpPropertyCodec.encodeValue(
                            PtpDataType(PtpDataType.UINT16),
                            PtpPropertyValue.Unsigned(ratingWireValue.toULong()),
                        ),
                    )
                    incoming += ok(transaction)
                }

                PtpOperationCode.SET_OBJECT_PROP_VALUE -> {
                    if (container.type == PtpContainerType.COMMAND) {
                        check(container.parameterU32() == OBJECT_HANDLE) { "Rating write used the wrong object handle." }
                        check(container.parameterU32(offset = 4).toInt() == MtpObjectPropertyCode.RATING) {
                            "Rating write used the wrong object property."
                        }
                        pendingObjectPropertyWrite = true
                    } else {
                        check(pendingObjectPropertyWrite) { "Object property data arrived without a command." }
                        val requested = MtpObjectPropertyCodec.decodeValue(
                            PtpDataType(PtpDataType.UINT16),
                            container.payload,
                        ) as PtpPropertyValue.Unsigned
                        if (ratingReadbackMatches) ratingWireValue = requested.value.toInt()
                        pendingObjectPropertyWrite = false
                        incoming += ok(transaction)
                    }
                }

                PtpOperationCode.GET_OBJECT -> {
                    incoming += data(container.code, transaction, OBJECT_BYTES)
                    incoming += ok(transaction)
                }

                PtpOperationCode.GET_THUMB -> {
                    incoming += data(container.code, transaction, THUMBNAIL_BYTES)
                    incoming += ok(transaction)
                }

                PtpOperationCode.GET_DEVICE_PROP_DESC -> {
                    val propertyCode = container.parameterU32().toInt()
                    if (propertyCode == descriptorFailureCode) {
                        incoming += PtpContainer(
                            PtpContainerType.RESPONSE,
                            PtpResponseCode.DEVICE_PROP_NOT_SUPPORTED,
                            transaction,
                        )
                    } else {
                        val fixture = properties[propertyCode]
                            ?: error("Unexpected property 0x${propertyCode.toString(16)}")
                        incoming += data(container.code, transaction, fixture.descriptorPayload())
                        incoming += ok(transaction)
                    }
                }

                PtpOperationCode.GET_DEVICE_PROP_VALUE -> {
                    val propertyCode = container.parameterU32().toInt()
                    val fixture = properties[propertyCode] ?: error("Unexpected property 0x${propertyCode.toString(16)}")
                    incoming += data(
                        container.code,
                        transaction,
                        PtpPropertyCodec.encodeValue(fixture.dataType, fixture.current),
                    )
                    incoming += ok(transaction)
                }

                PtpOperationCode.SET_DEVICE_PROP_VALUE -> {
                    if (container.type == PtpContainerType.COMMAND) {
                        pendingPropertyWrite = container.parameterU32().toInt()
                    } else {
                        val propertyCode = pendingPropertyWrite ?: error("Property data arrived without a command.")
                        val fixture = properties[propertyCode] ?: error("Unexpected property 0x${propertyCode.toString(16)}")
                        fixture.current = PtpPropertyCodec.decodeValue(fixture.dataType, container.payload)
                        pendingPropertyWrite = null
                        incoming += ok(transaction)
                    }
                }

                else -> error("Unexpected operation 0x${container.code.toString(16)}")
            }
        }

        override suspend fun receive(maxPayloadBytes: Int): PtpContainer =
            incoming.removeFirstOrNull() ?: error("No scripted response is queued.")

        override fun close() {
            closed = true
        }

        private fun data(operation: Int, transaction: Long, payload: ByteArray) =
            PtpContainer(PtpContainerType.DATA, operation, transaction, payload)

        private fun ok(transaction: Long, vararg parameters: Long) =
            PtpContainer(
                PtpContainerType.RESPONSE,
                PtpResponseCode.OK,
                transaction,
                Writer().apply { parameters.forEach(::u32) }.bytes(),
            )

        fun PtpContainer.parameterU32(offset: Int = 0): Long =
            payload[offset].toUByte().toLong() or
                (payload[offset + 1].toUByte().toLong() shl 8) or
                (payload[offset + 2].toUByte().toLong() shl 16) or
                (payload[offset + 3].toUByte().toLong() shl 24)
    }

    private inner class CanonEosScriptedTransport(
        private val malformedCaptureEvent: Boolean = false,
        private val advertiseEventPolling: Boolean = true,
        private val advertiseMovieRecording: Boolean = true,
        private val rejectMovieRecording: Boolean = false,
        private val movieRecordingReadback: Boolean = true,
        private val advertiseRecordingRead: Boolean = false,
        private var loseFirstMovieResponse: Boolean = false,
        private val advertiseMovieModeSwitch: Boolean = true,
        private val movieModeReadback: Boolean = true,
        private val advertisePropertyWrites: Boolean = true,
        private val advertiseTextMetadata: Boolean = false,
        private val advertiseLensName: Boolean = false,
        private val lensName: String = "RF24-105mm F4 L IS USM",
        private val lensNameReadback: Boolean = true,
        private val textMetadataReadback: Boolean = true,
        private val textMetadataWriteReadback: Boolean = true,
        private val textMetadataReadbackOverride: String? = null,
        private val advertiseAdvancedSettings: Boolean = true,
        private val rejectPropertyCode: Int? = null,
        private val captureDestination: Int = 2,
        private val advertiseCardCaptureDestination: Boolean = true,
        private val advertiseDedicatedAutofocus: Boolean = true,
        private val advertiseRemoteRelease: Boolean = true,
        private val advertiseLiveViewMagnification: Boolean = true,
        private val advertiseTouchAutofocus: Boolean = false,
        private val advertiseClickWhiteBalance: Boolean = false,
        private val liveViewSensorSize: Pair<Int, Int>? = null,
        private val rejectOperationCode: Int? = null,
        private val rejectHalfRemotePress: Boolean = false,
        private val rejectFullRemotePress: Boolean = false,
        private val availableShots: Int = 46_822,
        private val hostCaptureObjects: List<HostCaptureObject> = emptyList(),
        private val advertiseHostTransferOperations: Boolean = hostCaptureObjects.isNotEmpty(),
        private val rejectPartialAtOffset: Long? = null,
        private val delayAfterFullReleaseMillis: Long = 0L,
        private val currentStorageId: Long? = null,
        private val storageDevices: MutableList<StorageFixture> = mutableListOf(defaultStorageFixture()),
        private val advertisedClockProperty: Int? = CanonEosPropertyCode.UTC_TIME,
        private val clockReadbackOffsetSeconds: Int = 0,
        scriptedEvents: List<ByteArray> = emptyList(),
        private var loseNextRemotePressResponseStage: Long? = null,
        private val rejectedRemoteReleaseStages: MutableSet<Long> = mutableSetOf(),
        private var gateNextFullRemotePressResponse: Boolean = false,
        private val requireActiveRemoteReleaseReceipt: Boolean = false,
        private var gateNextHalfRemotePressResponse: Boolean = false,
        private val advertiseMediaBrowser: Boolean = false,
        private val microsoftExtension: Boolean = false,
        private val closeFailure: Throwable? = null,
        private var loseNextAutofocusResponse: Boolean = false,
        private val rejectedAutofocusOperations: MutableSet<Int> = mutableSetOf(),
        private var gateNextAutofocusResponse: Boolean = false,
        private val requireActiveAutofocusCancelReceipt: Boolean = false,
    ) : PtpTransport {
        private val incoming = ArrayDeque<PtpContainer>()
        private val pendingScriptedEvents = ArrayDeque(scriptedEvents)
        val sentContainers = mutableListOf<PtpContainer>()
        var closed = false
        private var pendingPropertyWrite = false
        private var captureEventPending = false
        private var fullPressActive = false
        // A possible applied press followed by lost receive evidence is not a PTP rejection.
        val remotePressResponseFailure = java.io.IOException("Synthetic remote-press response lost after application")
        val appliedRemotePressStages = mutableListOf<Long>()
        val acknowledgedRemoteReleaseStages = mutableListOf<Long>()
        val fullRemotePressResponseAwaited = CompletableDeferred<Unit>()
        val halfRemotePressResponseAwaited = CompletableDeferred<Unit>()
        val storageIdsResponseAwaited = CompletableDeferred<Unit>()
        private var pendingRemotePressReceiveFailure: java.io.IOException? = null
        private var pendingFullRemotePressResponseGate: CompletableDeferred<Unit>? = null
        private var pendingHalfRemotePressResponseGate: CompletableDeferred<Unit>? = null
        private var pendingStorageIdsResponseGate: CompletableDeferred<Unit>? = null
        private var gateNextStorageIdsResponse = false
        fun gateNextStorageIdsRead() { gateNextStorageIdsResponse = true }
        private var pendingRemoteReleaseReceipt: Pair<Long, Long>? = null
        // A synthetic applied AF command with a missing receive is not definitive rejection.
        val autofocusResponseFailure = java.io.IOException("Synthetic autofocus response lost after application")
        val appliedAutofocusStarts = mutableListOf<Long>()
        val acknowledgedAutofocusStarts = mutableListOf<Long>()
        val acknowledgedAutofocusCancels = mutableListOf<Long>()
        val autofocusResponseAwaited = CompletableDeferred<Unit>()
        private var pendingAutofocusReceiveFailure: java.io.IOException? = null
        private var pendingAutofocusResponseGate: CompletableDeferred<Unit>? = null
        private var pendingAutofocusStartReceipt: Long? = null
        private var pendingAutofocusCancelReceipt: Long? = null
        private var initialPropertyEventsPending = true
        var suppressRecordingReads = false
        private var recordingReadGate: CompletableDeferred<Unit>? = null
        fun gateNextRecordingRead() { recordingReadGate = CompletableDeferred() }
        private var moviePropertyValue: Int = 0
        private var moviePropertyEventPending: Int? = null
        private var movieModeEventPending: Int? = null
        private var clockPropertyEventPending: Pair<Int, Int>? = null
        private var textPropertyEventPending: Pair<Int, String>? = null
        private var textPropertyWriteSeen = false
        private val textMetadata = CanonEosPtp.textSettingSpecs.associate { spec ->
            spec.propertyCode to when (spec.propertyCode) {
                CanonEosPropertyCode.OWNER -> "TEST OWNER"
                CanonEosPropertyCode.ARTIST -> "TEST ARTIST"
                CanonEosPropertyCode.COPYRIGHT -> "TEST COPYRIGHT"
                else -> "TEST CAMERA"
            }
        }.toMutableMap().apply {
            if (advertiseLensName) this[CanonEosPropertyCode.LENS_NAME] = lensName
        }

        override suspend fun send(container: PtpContainer) {
            sentContainers += container
            val transaction = container.transactionId
            when (container.code) {
                PtpOperationCode.GET_DEVICE_INFO -> {
                    incoming += data(
                        container.code,
                        transaction,
                        canonDeviceInfoPayload(
                            advertiseDedicatedAutofocus,
                            advertiseRemoteRelease,
                            advertiseHostTransferOperations,
                            advertiseLiveViewMagnification,
                            advertiseEventPolling,
                            advertiseTouchAutofocus,
                            advertiseClickWhiteBalance,
                            advertiseMovieModeSwitch,
                            advertisePropertyWrites,
                            advertiseTextMetadata || advertiseLensName,
                            advertiseRecordingRead,
                            advertiseMediaBrowser,
                            microsoftExtension,
                        ),
                    )
                    incoming += ok(transaction)
                }

                PtpOperationCode.OPEN_SESSION,
                PtpOperationCode.CLOSE_SESSION,
                CanonEosOperationCode.SET_REMOTE_MODE,
                CanonEosOperationCode.SET_EVENT_MODE,
                CanonEosOperationCode.DRIVE_LENS,
                CanonEosOperationCode.ZOOM,
                CanonEosOperationCode.TOUCH_AF_POSITION,
                CanonEosOperationCode.CLICK_WHITE_BALANCE,
                CanonEosOperationCode.TRANSFER_COMPLETE,
                CanonEosOperationCode.PC_HDD_CAPACITY,
                -> incoming += if (container.code == rejectOperationCode) {
                    response(PtpResponseCode.GENERAL_ERROR, transaction)
                } else {
                    ok(transaction)
                }

                CanonEosOperationCode.DO_AF -> {
                    val rejected = container.code == rejectOperationCode || container.code in rejectedAutofocusOperations
                    if (!rejected) appliedAutofocusStarts += transaction
                    when {
                        !rejected && loseNextAutofocusResponse -> {
                            loseNextAutofocusResponse = false
                            pendingAutofocusReceiveFailure = autofocusResponseFailure
                        }
                        !rejected && gateNextAutofocusResponse -> {
                            gateNextAutofocusResponse = false
                            pendingAutofocusResponseGate = CompletableDeferred()
                        }
                        else -> {
                            incoming += if (rejected) response(PtpResponseCode.GENERAL_ERROR, transaction) else ok(transaction)
                            pendingAutofocusStartReceipt = transaction
                        }
                    }
                }

                CanonEosOperationCode.AF_CANCEL -> {
                    val rejected = container.code == rejectOperationCode || container.code in rejectedAutofocusOperations
                    incoming += if (rejected) response(PtpResponseCode.GENERAL_ERROR, transaction) else ok(transaction)
                    pendingAutofocusCancelReceipt = transaction
                }

                CanonEosOperationCode.MOVIE_SELECT_SWITCH_ON,
                CanonEosOperationCode.MOVIE_SELECT_SWITCH_OFF,
                -> {
                    val rejected = container.code == rejectOperationCode
                    if (!rejected && movieModeReadback) {
                        movieModeEventPending = if (
                            container.code == CanonEosOperationCode.MOVIE_SELECT_SWITCH_ON
                        ) {
                            1
                        } else {
                            0
                        }
                    }
                    incoming += if (rejected) {
                        response(PtpResponseCode.GENERAL_ERROR, transaction)
                    } else {
                        ok(transaction)
                    }
                }

                CanonEosOperationCode.REMOTE_RELEASE_ON -> {
                    val stage = container.parameters().firstOrNull()
                    val fullPress = container.parameters().firstOrNull() == 2L
                    val rejected =
                        (rejectHalfRemotePress && container.parameters().firstOrNull() == 1L) ||
                            (rejectFullRemotePress && container.parameters().firstOrNull() == 2L)
                    val reply = if (rejected) {
                        response(PtpResponseCode.GENERAL_ERROR, transaction)
                    } else {
                        stage?.let(appliedRemotePressStages::add)
                        if (fullPress) fullPressActive = true
                        ok(transaction)
                    }
                    when {
                        !rejected && stage != null && stage == loseNextRemotePressResponseStage -> {
                            loseNextRemotePressResponseStage = null
                            pendingRemotePressReceiveFailure = remotePressResponseFailure
                        }
                        !rejected && fullPress && gateNextFullRemotePressResponse -> {
                            gateNextFullRemotePressResponse = false
                            pendingFullRemotePressResponseGate = CompletableDeferred()
                        }
                        !rejected && stage == 1L && gateNextHalfRemotePressResponse -> {
                            gateNextHalfRemotePressResponse = false
                            pendingHalfRemotePressResponseGate = CompletableDeferred()
                        }
                        else -> incoming += reply
                    }
                }

                CanonEosOperationCode.REMOTE_RELEASE_OFF -> {
                    val stage = container.parameters().firstOrNull()
                    val fullRelease = container.parameters().firstOrNull() == 2L
                    val rejected = container.code == rejectOperationCode ||
                        stage?.let(rejectedRemoteReleaseStages::contains) == true
                    if (!rejected && fullRelease && fullPressActive) {
                        captureEventPending = true
                        fullPressActive = false
                    }
                    incoming += if (rejected) {
                        response(PtpResponseCode.GENERAL_ERROR, transaction)
                    } else {
                        ok(transaction)
                    }
                    pendingRemoteReleaseReceipt = stage?.let { transaction to it }
                    if (fullRelease && delayAfterFullReleaseMillis > 0L) delay(delayAfterFullReleaseMillis)
                }

                CanonEosOperationCode.REQUEST_DEVICE_PROP_VALUE -> {
                    val propertyCode = container.parameters().single().toInt()
                    if (propertyCode == CanonEosPropertyCode.EVF_RECORD_STATUS) {
                        recordingReadGate?.let { gate -> recordingReadGate = null; gate.await() }
                        if (advertiseRecordingRead && movieRecordingReadback && !suppressRecordingReads) moviePropertyEventPending = moviePropertyValue
                        incoming += if (advertiseRecordingRead) ok(transaction) else response(PtpResponseCode.GENERAL_ERROR, transaction)
                        return
                    }
                    val value = textMetadata[propertyCode]
                    val propertyAdvertised = if (propertyCode == CanonEosPropertyCode.LENS_NAME) {
                        advertiseLensName
                    } else {
                        advertiseTextMetadata
                    }
                    val readbackEnabled = if (propertyCode == CanonEosPropertyCode.LENS_NAME) {
                        lensNameReadback
                    } else {
                        textMetadataReadback && (!textPropertyWriteSeen || textMetadataWriteReadback)
                    }
                    if (propertyAdvertised && readbackEnabled && value != null) {
                        textPropertyEventPending = propertyCode to value
                    }
                    incoming += if (propertyAdvertised && value != null) {
                        ok(transaction)
                    } else {
                        response(PtpResponseCode.GENERAL_ERROR, transaction)
                    }
                }

                CanonEosOperationCode.GET_EVENT -> {
                    val moviePropertyValue = moviePropertyEventPending
                    val payload = when {
                        initialPropertyEventsPending -> canonPropertyEvents(
                            advertiseMovieRecording,
                            advertiseAdvancedSettings,
                            captureDestination,
                            advertiseCardCaptureDestination,
                            availableShots,
                            currentStorageId,
                            advertisedClockProperty,
                            advertiseMovieModeSwitch,
                        ).also {
                            initialPropertyEventsPending = false
                        }
                        pendingScriptedEvents.isNotEmpty() -> pendingScriptedEvents.removeFirst()
                        clockPropertyEventPending != null -> clockPropertyEventPending!!.let { (propertyCode, value) ->
                            clockPropertyEventPending = null
                            eosPropertyValue(propertyCode, value) + eosBlock(0, byteArrayOf())
                        }
                        movieModeEventPending != null ->
                            (eosPropertyValue(CanonEosPropertyCode.FIXED_MOVIE, movieModeEventPending!!) +
                                eosBlock(0, byteArrayOf())).also {
                                movieModeEventPending = null
                            }
                        textPropertyEventPending != null ->
                            textPropertyEventPending!!.let { (propertyCode, value) ->
                                eosTextPropertyValue(propertyCode, value) + eosBlock(0, byteArrayOf())
                            }.also {
                                textPropertyEventPending = null
                            }
                        moviePropertyValue != null ->
                            (eosPropertyValue(CanonEosPropertyCode.EVF_RECORD_STATUS, moviePropertyValue) +
                                eosBlock(0, byteArrayOf())).also {
                                moviePropertyEventPending = null
                            }
                        !captureEventPending -> eosBlock(0, byteArrayOf())
                        malformedCaptureEvent -> byteArrayOf(40, 0, 0, 0, 0x81.toByte(), 0xC1.toByte(), 0, 0)
                        hostCaptureObjects.isNotEmpty() -> hostCaptureObjects
                            .fold(byteArrayOf()) { events, item -> events + eosHostTransfer(item) } +
                            eosBlock(0, byteArrayOf())
                        else -> eosBlock(CanonEosEventCode.OBJECT_ADDED_EX, ByteArray(40)) + eosBlock(0, byteArrayOf())
                    }
                    captureEventPending = false
                    incoming += data(container.code, transaction, payload)
                    incoming += ok(transaction)
                }

                CanonEosOperationCode.GET_VIEWFINDER_DATA -> {
                    val geometry = liveViewSensorSize?.let { (width, height) ->
                        eosSensorGeometry(width, height)
                    } ?: byteArrayOf()
                    val payload = eosBlock(2, byteArrayOf(1, 2, 3)) +
                        eosBlock(1, CANON_LIVE_VIEW_JPEG) +
                        geometry
                    incoming += data(container.code, transaction, payload)
                    incoming += ok(transaction)
                }

                CanonEosOperationCode.SET_DEVICE_PROP_VALUE_EX -> {
                    if (container.type == PtpContainerType.COMMAND) {
                        pendingPropertyWrite = true
                    } else {
                        check(pendingPropertyWrite) { "Canon property data arrived without a command." }
                        pendingPropertyWrite = false
                        val propertyCode = container.payloadU32(4)?.toInt()
                        val value = container.payloadU32(8)?.toInt()
                        if (
                            propertyCode == rejectPropertyCode ||
                            propertyCode == CanonEosPropertyCode.EVF_RECORD_STATUS && rejectMovieRecording
                        ) {
                            incoming += response(PtpResponseCode.GENERAL_ERROR, transaction)
                        } else {
                            if (propertyCode == CanonEosPropertyCode.EVF_RECORD_STATUS && value != null) moviePropertyValue = value and 0xFFFF
                            if (
                                propertyCode == CanonEosPropertyCode.EVF_RECORD_STATUS &&
                                value != null &&
                                movieRecordingReadback
                            ) {
                                moviePropertyEventPending = value and 0xFFFF
                            }
                            if (propertyCode != null && propertyCode == advertisedClockProperty && value != null) {
                                clockPropertyEventPending = propertyCode to (value + clockReadbackOffsetSeconds)
                            }
                            if (propertyCode != null && propertyCode in textMetadata && container.payload.size >= 9) {
                                textPropertyWriteSeen = true
                                val bytes = container.payload
                                    .copyOfRange(8, container.payload.size)
                                    .takeWhile { it != 0.toByte() }
                                    .toByteArray()
                                textMetadata[propertyCode] = textMetadataReadbackOverride ?:
                                    String(bytes, StandardCharsets.US_ASCII)
                            }
                            if (propertyCode == CanonEosPropertyCode.EVF_RECORD_STATUS && loseFirstMovieResponse) {
                                loseFirstMovieResponse = false
                            } else incoming += ok(transaction)
                        }
                    }
                }

                PtpOperationCode.GET_STORAGE_IDS -> {
                    if (gateNextStorageIdsResponse) {
                        gateNextStorageIdsResponse = false
                        pendingStorageIdsResponseGate = CompletableDeferred()
                    } else {
                        incoming += data(container.code, transaction, Writer().apply {
                            u32(storageDevices.size)
                            storageDevices.forEach { u32(it.id) }
                        }.bytes())
                        incoming += ok(transaction)
                    }
                }

                PtpOperationCode.GET_OBJECT_HANDLES -> {
                    check(advertiseMediaBrowser) { "Unadvertised synthetic media listing" }
                    incoming += data(container.code, transaction, Writer().apply { u32(0) }.bytes())
                    incoming += ok(transaction)
                }

                PtpOperationCode.GET_STORAGE_INFO -> {
                    val storageId = container.parameters().single()
                    val storage = storageDevices.single { it.id == storageId }
                    incoming += data(container.code, transaction, storageInfoPayload(storage))
                    incoming += ok(transaction)
                }

                PtpOperationCode.GET_PARTIAL_OBJECT -> {
                    val parameters = container.parameters()
                    val handle = parameters[0]
                    val offset = parameters[1]
                    val requested = parameters[2].toInt()
                    val item = hostCaptureObjects.single { it.handle == handle }
                    if (offset == rejectPartialAtOffset) {
                        incoming += response(PtpResponseCode.GENERAL_ERROR, transaction)
                    } else {
                        val start = offset.toInt()
                        val end = minOf(start + requested, item.bytes.size)
                        incoming += data(container.code, transaction, item.bytes.copyOfRange(start, end))
                        incoming += ok(transaction)
                    }
                }

                else -> error("Unexpected Canon EOS operation 0x${container.code.toString(16)}")
            }
        }

        override suspend fun receive(maxPayloadBytes: Int): PtpContainer {
            pendingAutofocusReceiveFailure?.let { failure ->
                pendingAutofocusReceiveFailure = null
                throw failure
            }
            pendingAutofocusResponseGate?.let { gate ->
                // Consume before suspension so cancellation cannot replay this gate on Cancel.
                pendingAutofocusResponseGate = null
                autofocusResponseAwaited.complete(Unit)
                gate.await()
            }
            pendingRemotePressReceiveFailure?.let { failure ->
                pendingRemotePressReceiveFailure = null
                throw failure
            }
            pendingFullRemotePressResponseGate?.let { gate ->
                // Consume the one-shot gate before suspension: cancellation cannot replay it on OFF.
                pendingFullRemotePressResponseGate = null
                fullRemotePressResponseAwaited.complete(Unit)
                gate.await()
            }
            pendingHalfRemotePressResponseGate?.let { gate ->
                pendingHalfRemotePressResponseGate = null
                halfRemotePressResponseAwaited.complete(Unit)
                gate.await()
            }
            pendingStorageIdsResponseGate?.let { gate ->
                pendingStorageIdsResponseGate = null
                storageIdsResponseAwaited.complete(Unit)
                gate.await()
            }
            val reply = incoming.removeFirstOrNull() ?: error("No Canon EOS scripted response is queued.")
            pendingAutofocusStartReceipt?.let { transaction ->
                if (reply.type == PtpContainerType.RESPONSE && reply.transactionId == transaction) {
                    pendingAutofocusStartReceipt = null
                    if (reply.code == PtpResponseCode.OK) acknowledgedAutofocusStarts += transaction
                }
            }
            pendingAutofocusCancelReceipt?.let { transaction ->
                if (reply.type == PtpContainerType.RESPONSE && reply.transactionId == transaction) {
                    pendingAutofocusCancelReceipt = null
                    if (requireActiveAutofocusCancelReceipt) kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    if (reply.code == PtpResponseCode.OK) acknowledgedAutofocusCancels += transaction
                }
            }
            pendingRemoteReleaseReceipt?.let { (transaction, stage) ->
                if (reply.type == PtpContainerType.RESPONSE && reply.transactionId == transaction) {
                    pendingRemoteReleaseReceipt = null
                    if (requireActiveRemoteReleaseReceipt) kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    if (reply.code == PtpResponseCode.OK) acknowledgedRemoteReleaseStages += stage
                }
            }
            return reply
        }

        fun mediaListingCount(): Int = sentContainers.count {
            it.type == PtpContainerType.COMMAND && it.code == PtpOperationCode.GET_OBJECT_HANDLES
        }

        fun remoteShutterCommands(): List<Pair<Int, List<Long>>> = sentContainers.filter {
            it.type == PtpContainerType.COMMAND &&
                it.code in setOf(CanonEosOperationCode.REMOTE_RELEASE_ON, CanonEosOperationCode.REMOTE_RELEASE_OFF)
        }.map { it.code to it.parameters() }

        fun dedicatedAutofocusCommands(): List<Pair<Int, List<Long>>> = sentContainers.filter {
            it.type == PtpContainerType.COMMAND &&
                it.code in setOf(CanonEosOperationCode.DO_AF, CanonEosOperationCode.AF_CANCEL)
        }.map { it.code to it.parameters() }

        override fun close() {
            closed = true
            closeFailure?.let { throw it }
        }

        fun hasCanonPropertyWrite(propertyCode: Int): Boolean = sentContainers.any { container ->
            container.type == PtpContainerType.DATA &&
                container.code == CanonEosOperationCode.SET_DEVICE_PROP_VALUE_EX &&
                container.payloadU32(4)?.toInt() == propertyCode
        }

        fun hasOperation(operationCode: Int): Boolean = sentContainers.any { container ->
            container.type == PtpContainerType.COMMAND && container.code == operationCode
        }

        fun propertyWritePayload(propertyCode: Int): ByteArray? = sentContainers.firstOrNull { container ->
            container.type == PtpContainerType.DATA &&
                container.code == CanonEosOperationCode.SET_DEVICE_PROP_VALUE_EX &&
                container.payloadU32(4)?.toInt() == propertyCode
        }?.payload

        fun setRecordingForTest(recording: Boolean) {
            moviePropertyValue = if (recording) CanonEosPtp.MOVIE_RECORD_TARGET_CARD.toInt() else 0
            queueEvent(eosPropertyValue(CanonEosPropertyCode.EVF_RECORD_STATUS, moviePropertyValue) + eosBlock(0, byteArrayOf()))
        }

        fun queueEvent(payload: ByteArray) {
            pendingScriptedEvents += payload
        }

        fun requestedCanonProperties(): List<Int> = sentContainers
            .filter {
                it.type == PtpContainerType.COMMAND &&
                    it.code == CanonEosOperationCode.REQUEST_DEVICE_PROP_VALUE
            }
            .map { it.parameters().single().toInt() }

        fun removeStorage(storageId: Long) {
            storageDevices.removeAll { it.id == storageId }
        }

        fun reverseStorages() {
            storageDevices.reverse()
        }

        private fun data(operation: Int, transaction: Long, payload: ByteArray) =
            PtpContainer(PtpContainerType.DATA, operation, transaction, payload)

        private fun ok(transaction: Long) =
            PtpContainer(PtpContainerType.RESPONSE, PtpResponseCode.OK, transaction)

        private fun response(code: Int, transaction: Long) =
            PtpContainer(PtpContainerType.RESPONSE, code, transaction)
    }

    private data class HostCaptureObject(
        val handle: Long,
        val objectFormat: Int,
        val filename: String?,
        val bytes: ByteArray,
        val eventCode: Int = CanonEosEventCode.REQUEST_OBJECT_TRANSFER,
    )

    private data class StorageFixture(
        val id: Long,
        val description: String,
        val volumeLabel: String,
        val accessCapability: Int = 0,
        val freeImages: Long = 1_234L,
    )

    private class MemoryHostCaptureStore : UsbHostCaptureStore {
        private val items = linkedMapOf<String, Pair<CameraMediaItem, ByteArray>>()

        override fun owns(item: CameraMediaItem): Boolean = item.id.startsWith("memory-host:")

        override suspend fun save(
            filename: String,
            kind: String,
            expectedSizeBytes: Long,
            writer: suspend (OutputStream) -> Long,
        ): CameraMediaItem {
            val output = ByteArrayOutputStream()
            val written = writer(output)
            assertEquals(expectedSizeBytes, written)
            assertEquals(expectedSizeBytes, output.size().toLong())
            val id = "memory-host:${items.size}:$filename"
            val item = CameraMediaItem(
                id,
                filename,
                kind,
                written,
                "test",
                previewAvailable = kind == "image" && filename.endsWith(".jpg", ignoreCase = true),
            )
            items[id] = item to output.toByteArray()
            return item
        }

        override suspend fun list(): List<CameraMediaItem> = items.values.map { it.first }

        override suspend fun thumbnail(item: CameraMediaItem): CameraMediaThumbnail = CameraMediaThumbnail(
            item = item,
            bytes = requireEntry(item).second,
            contentType = "image/jpeg",
        )

        override suspend fun preview(item: CameraMediaItem): CameraMediaPreview {
            val bytes = requireEntry(item).second
            check(item.previewAvailable)
            check(bytes.size >= 4 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte())
            check(bytes[bytes.lastIndex - 1] == 0xFF.toByte() && bytes.last() == 0xD9.toByte())
            return CameraMediaPreview(item, bytes, "image/jpeg")
        }

        override suspend fun download(
            item: CameraMediaItem,
            destination: OutputStream,
            onProgress: (CameraMediaTransferProgress) -> Unit,
        ): CameraMediaDownloadResult {
            val bytes = requireEntry(item).second
            destination.write(bytes)
            onProgress(CameraMediaTransferProgress(bytes.size.toLong(), bytes.size.toLong()))
            return CameraMediaDownloadResult(item, bytes.size.toLong(), "application/octet-stream")
        }

        override suspend fun delete(item: CameraMediaItem) {
            check(items.remove(item.id) != null)
        }

        override suspend fun delete(item: CameraMediaItem, evidence: MediaDeleteEvidence) {
            evidence.beforeDispatch()
            delete(item)
            evidence.onConfirmed()
        }

        fun bytes(item: CameraMediaItem): ByteArray = requireEntry(item).second

        private fun requireEntry(item: CameraMediaItem): Pair<CameraMediaItem, ByteArray> =
            items[item.id] ?: error("Missing host capture ${item.id}")
    }

    private fun PtpContainer.parameters(): List<Long> = payload.asList().chunked(4).map { bytes ->
        bytes[0].toUByte().toLong() or
            (bytes[1].toUByte().toLong() shl 8) or
            (bytes[2].toUByte().toLong() shl 16) or
            (bytes[3].toUByte().toLong() shl 24)
    }

    private fun PtpContainer.payloadU32(offset: Int): Long? {
        if (offset < 0 || offset + 4 > payload.size) return null
        return payload[offset].toUByte().toLong() or
            (payload[offset + 1].toUByte().toLong() shl 8) or
            (payload[offset + 2].toUByte().toLong() shl 16) or
            (payload[offset + 3].toUByte().toLong() shl 24)
    }

    private fun eosBlock(type: Int, data: ByteArray): ByteArray = ByteArray(data.size + 8).also { block ->
        repeat(4) { index -> block[index] = (block.size ushr (index * 8)).toByte() }
        repeat(4) { index -> block[4 + index] = (type ushr (index * 8)).toByte() }
        data.copyInto(block, destinationOffset = 8)
    }

    private fun eosSensorGeometry(width: Int, height: Int): ByteArray = eosBlock(
        type = 0x0E,
        data = ByteArray(8).also { data ->
            repeat(4) { index -> data[index] = (width ushr (index * 8)).toByte() }
            repeat(4) { index -> data[4 + index] = (height ushr (index * 8)).toByte() }
        },
    )

    private fun eosHostTransfer(item: HostCaptureObject): ByteArray {
        val lfn = item.eventCode == CanonEosEventCode.REQUEST_OBJECT_TRANSFER_64_LFN
        val filename = if (lfn) byteArrayOf() else item.filename.orEmpty().encodeToByteArray() + byteArrayOf(0)
        val data = ByteArray(if (lfn) 29 else 20 + filename.size)
        repeat(4) { index -> data[index] = (item.handle ushr (index * 8)).toByte() }
        repeat(2) { index -> data[4 + index] = (item.objectFormat ushr (index * 8)).toByte() }
        repeat(4) { index -> data[12 + index] = (item.bytes.size ushr (index * 8)).toByte() }
        if (!lfn) filename.copyInto(data, destinationOffset = 20)
        return eosBlock(item.eventCode, data)
    }

    private fun canonPropertyEvents(
        advertiseMovieRecording: Boolean,
        advertiseAdvancedSettings: Boolean,
        captureDestination: Int,
        advertiseCardCaptureDestination: Boolean,
        availableShots: Int,
        currentStorageId: Long?,
        advertisedClockProperty: Int?,
        advertiseMovieModeSwitch: Boolean,
    ): ByteArray {
        var payload = eosPropertyValue(CanonEosPropertyCode.ISO_SPEED, 0x58) +
            eosAvailableValues(CanonEosPropertyCode.ISO_SPEED, 0x48, 0x58, 0x60) +
            eosPropertyValue(CanonEosPropertyCode.SHUTTER_SPEED, 0x60) +
            eosAvailableValues(CanonEosPropertyCode.SHUTTER_SPEED, 0x60, 0x65) +
            eosPropertyValue(CanonEosPropertyCode.APERTURE, 0x20) +
            eosAvailableValues(CanonEosPropertyCode.APERTURE, 0x20, 0x28) +
            eosPropertyValue(CanonEosPropertyCode.WHITE_BALANCE, 0) +
            eosAvailableValues(CanonEosPropertyCode.WHITE_BALANCE, 0, 1, 8)
        payload += eosPropertyValue(CanonEosPropertyCode.AVAILABLE_SHOTS, availableShots)
        payload += eosPropertyValue(CanonEosPropertyCode.CAPTURE_DESTINATION, captureDestination)
        payload += eosAvailableValues(
            CanonEosPropertyCode.CAPTURE_DESTINATION,
            *if (advertiseCardCaptureDestination) intArrayOf(4, 2) else intArrayOf(4),
        )
        currentStorageId?.let { storageId ->
            payload += eosPropertyValue(CanonEosPropertyCode.CURRENT_STORAGE, storageId.toInt())
        }
        advertisedClockProperty?.let { propertyCode ->
            payload += eosPropertyValue(propertyCode, TEST_CLOCK_EPOCH_SECONDS.toInt())
        }
        if (advertiseMovieModeSwitch) {
            payload += eosPropertyValue(CanonEosPropertyCode.FIXED_MOVIE, 0)
        }
        if (advertiseAdvancedSettings) {
            payload += eosPropertyValue(CanonEosPropertyCode.EXPOSURE_COMPENSATION, 0)
            payload += eosAvailableValues(CanonEosPropertyCode.EXPOSURE_COMPENSATION, 0xE8, 0, 0x0B, 0x18)
            payload += eosPropertyValue(CanonEosPropertyCode.COLOR_TEMPERATURE, 5200)
            payload += eosAvailableValues(CanonEosPropertyCode.COLOR_TEMPERATURE, 2500, 5200, 5600, 10000)
            payload += eosPropertyValue(CanonEosPropertyCode.WHITE_BALANCE_ADJUST_A, 0)
            payload += eosAvailableValues(CanonEosPropertyCode.WHITE_BALANCE_ADJUST_A, -9, 0, 9)
            payload += eosPropertyValue(CanonEosPropertyCode.WHITE_BALANCE_ADJUST_B, -2)
            payload += eosAvailableValues(CanonEosPropertyCode.WHITE_BALANCE_ADJUST_B, -9, -2, 0, 9)
            payload += eosPropertyValue(CanonEosPropertyCode.AUTO_EXPOSURE_MODE, 0x0003)
            payload += eosAvailableValues(
                CanonEosPropertyCode.AUTO_EXPOSURE_MODE,
                0x0000,
                0x0001,
                0x0002,
                0x0003,
                0x0004,
                0x0014,
                0x0037,
            )
            payload += eosPropertyValue(CanonEosPropertyCode.COLOR_SPACE, 1)
            payload += eosAvailableValues(CanonEosPropertyCode.COLOR_SPACE, 1, 2)
            payload += eosPropertyValue(CanonEosPropertyCode.MULTI_ASPECT, 0x0D)
            payload += eosAvailableValues(CanonEosPropertyCode.MULTI_ASPECT, 0, 1, 2, 7, 0x0D)
            payload += eosPropertyValue(CanonEosPropertyCode.POWER_ZOOM_SPEED, 8)
            payload += eosAvailableValues(CanonEosPropertyCode.POWER_ZOOM_SPEED, *IntArray(15) { it + 1 })
            payload += eosPropertyValue(CanonEosPropertyCode.AUTO_POWER_OFF, 30)
            payload += eosAvailableValues(
                CanonEosPropertyCode.AUTO_POWER_OFF,
                15, 30, 60, 180, 300, 600, 1800, 0, -1,
            )
            payload += eosPropertyValue(CanonEosPropertyCode.FOCUS_MODE, 1)
            payload += eosAvailableValues(CanonEosPropertyCode.FOCUS_MODE, 0, 1, 2)
            payload += eosPropertyValue(CanonEosPropertyCode.CONTINUOUS_AF_MODE, 0)
            payload += eosAvailableValues(CanonEosPropertyCode.CONTINUOUS_AF_MODE, 0, 1)
            payload += eosPropertyValue(CanonEosPropertyCode.LIVE_VIEW_AF_SYSTEM, 14)
            payload += eosAvailableValues(
                CanonEosPropertyCode.LIVE_VIEW_AF_SYSTEM,
                10, 1, 5, 6, 11, 12, 13, 14, 15, 16, 17, 18,
            )
            payload += eosPropertyValue(CanonEosPropertyCode.DRIVE_MODE, 0x12)
            payload += eosAvailableValues(CanonEosPropertyCode.DRIVE_MODE, 0, 0x12, 4, 5, 0x10, 0x11, 7)
            payload += eosPropertyValue(CanonEosPropertyCode.METERING_MODE, 3)
            payload += eosAvailableValues(CanonEosPropertyCode.METERING_MODE, 3, 4, 1, 5)
            payload += eosPropertyValue(CanonEosPropertyCode.HIGH_ISO_NOISE_REDUCTION, 0)
            payload += eosAvailableValues(CanonEosPropertyCode.HIGH_ISO_NOISE_REDUCTION, 0, 1, 2, 3)
            payload += eosPropertyValue(CanonEosPropertyCode.AUTO_LIGHTING_OPTIMIZER, 0x00010000)
            payload += eosAvailableValues(
                CanonEosPropertyCode.AUTO_LIGHTING_OPTIMIZER,
                0x00010000, 0x00010101, 0x00010202, 0x00010303,
            )
            payload += eosPropertyValue(CanonEosPropertyCode.AEB, 0)
            payload += eosAvailableValues(
                CanonEosPropertyCode.AEB,
                0, 0x03, 0x05, 0x08, 0x0B, 0x0D, 0x10, 0x13, 0x15, 0x18,
            )
            payload += eosPropertyValue(CanonEosPropertyCode.PICTURE_STYLE, 0x87)
            payload += eosAvailableValues(
                CanonEosPropertyCode.PICTURE_STYLE,
                0x81, 0x82, 0x83, 0x84, 0x85, 0x86, 0x87, 0x88, 0x21, 0x22, 0x23,
            )
            val imageFormats = intArrayOf(
                0x03FF,
                0x02FF,
                0xE0FF,
                0x0B03,
                0x0B02,
                0x0C03,
                0x0C02,
                0x0BE0,
                0x0CE0,
                0x0CFF,
                0x0BFF,
            )
            payload += eosImageFormatPropertyValue(CanonEosPropertyCode.IMAGE_FORMAT, 0x0CFF)
            payload += eosImageFormatAvailableValues(CanonEosPropertyCode.IMAGE_FORMAT, *imageFormats)
            payload += eosImageFormatPropertyValue(CanonEosPropertyCode.IMAGE_FORMAT_SD, 0x0CFF)
            payload += eosImageFormatAvailableValues(CanonEosPropertyCode.IMAGE_FORMAT_SD, *imageFormats)
            payload += eosImageFormatPropertyValue(CanonEosPropertyCode.IMAGE_FORMAT_CF, 0x0CFF)
            payload += eosImageFormatAvailableValues(CanonEosPropertyCode.IMAGE_FORMAT_CF, *imageFormats)
            payload += eosPropertyValue(CanonEosPropertyCode.MOVIE_SERVO_AF, 1)
            payload += eosAvailableValues(CanonEosPropertyCode.MOVIE_SERVO_AF, 0, 1)
        }
        if (advertiseMovieRecording) {
            payload += eosPropertyValue(
                CanonEosPropertyCode.EVF_RECORD_STATUS,
                CanonEosPtp.MOVIE_RECORD_TARGET_SDRAM.toInt(),
            )
            payload += eosAvailableValues(
                CanonEosPropertyCode.EVF_RECORD_STATUS,
                CanonEosPtp.MOVIE_RECORD_TARGET_CARD.toInt(),
                CanonEosPtp.MOVIE_RECORD_TARGET_NONE.toInt(),
                CanonEosPtp.MOVIE_RECORD_TARGET_SDRAM.toInt(),
            )
        }
        return payload + eosBlock(0, byteArrayOf())
    }

    private fun eosPropertyValue(propertyCode: Int, value: Int): ByteArray = eosBlock(
        CanonEosEventCode.PROPERTY_VALUE_CHANGED,
        Writer().apply {
            u32(propertyCode)
            u32(value)
        }.bytes(),
    )

    private fun eosTextPropertyValue(propertyCode: Int, value: String): ByteArray = eosBlock(
        CanonEosEventCode.PROPERTY_VALUE_CHANGED,
        u32Fields(propertyCode) + value.toByteArray(StandardCharsets.US_ASCII) + byteArrayOf(0),
    )

    private fun eosAvailableValues(propertyCode: Int, vararg values: Int): ByteArray = eosBlock(
        CanonEosEventCode.AVAILABLE_LIST_CHANGED,
        Writer().apply {
            u32(propertyCode)
            u32(3)
            u32(values.size)
            values.forEach(::u32)
        }.bytes(),
    )

    private fun eosImageFormatPropertyValue(propertyCode: Int, value: Int): ByteArray = eosBlock(
        CanonEosEventCode.PROPERTY_VALUE_CHANGED,
        u32Fields(propertyCode) + imageFormatData(propertyCode, value),
    )

    private fun eosImageFormatAvailableValues(propertyCode: Int, vararg values: Int): ByteArray {
        var data = u32Fields(propertyCode, 3, values.size)
        values.forEach { value -> data += imageFormatData(propertyCode, value) }
        return eosBlock(CanonEosEventCode.AVAILABLE_LIST_CHANGED, data)
    }

    private fun imageFormatData(propertyCode: Int, value: Int): ByteArray =
        CanonEosPtp.propertyPayload(propertyCode, value.toLong()).let { it.copyOfRange(8, it.size) }

    private fun u32Fields(vararg values: Int): ByteArray = Writer().apply {
        values.forEach(::u32)
    }.bytes()

    private class Writer {
        private val output = ByteArrayOutputStream()

        fun u16(value: Int) {
            output.write(value and 0xFF)
            output.write((value ushr 8) and 0xFF)
        }

        fun u8(value: Int) {
            output.write(value and 0xFF)
        }

        fun u32(value: Int) = u32(value.toLong())

        fun u32(value: Long) {
            repeat(4) { index -> output.write(((value ushr (index * 8)) and 0xFF).toInt()) }
        }

        fun u64(value: ULong) {
            repeat(8) { index -> output.write(((value shr (index * 8)) and 0xFFUL).toInt()) }
        }

        fun raw(bytes: ByteArray) {
            output.write(bytes)
        }

        fun u16Array(values: List<Int>) {
            u32(values.size)
            values.forEach(::u16)
        }

        fun string(value: String) {
            if (value.isEmpty()) {
                output.write(0)
                return
            }
            val encoded = value.toByteArray(StandardCharsets.UTF_16LE)
            output.write(encoded.size / 2 + 1)
            output.write(encoded)
            output.write(0)
            output.write(0)
        }

        fun bytes() = output.toByteArray()
    }

    companion object {
        private const val STORAGE_ID = 0x00010001L
        private const val TEST_CLOCK_EPOCH_SECONDS = 1_700_000_000L
        private const val OBJECT_HANDLE = 0x42L
        private const val UPLOADED_OBJECT_HANDLE = 0x77L
        private val OBJECT_BYTES = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 3, 3, 7, 9, 0xFF.toByte(), 0xD9.toByte())
        private val THUMBNAIL_BYTES = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(), 4, 2, 0xFF.toByte(), 0xD9.toByte(),
        )
        private val CANON_LIVE_VIEW_JPEG = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(), 1, 2, 3, 4, 0xFF.toByte(), 0xD9.toByte(),
        )

        private fun canonDeviceInfoPayload(
            advertiseDedicatedAutofocus: Boolean,
            advertiseRemoteRelease: Boolean,
            advertiseHostTransferOperations: Boolean = false,
            advertiseLiveViewMagnification: Boolean = true,
            advertiseEventPolling: Boolean = true,
            advertiseTouchAutofocus: Boolean = false,
            advertiseClickWhiteBalance: Boolean = false,
            advertiseMovieModeSwitch: Boolean = true,
            advertisePropertyWrites: Boolean = true,
            advertiseTextMetadata: Boolean = false,
            advertiseRecordingRead: Boolean = false,
            advertiseMediaBrowser: Boolean = false,
            microsoftExtension: Boolean = false,
        ): ByteArray = Writer().apply {
            u16(100)
            u32(if (microsoftExtension) 6L else CanonEosPtp.VENDOR_EXTENSION_ID)
            u16(100)
            string("")
            u16(0)
            u16Array(
                buildList {
                    addAll(
                        listOf(
                            PtpOperationCode.GET_DEVICE_INFO,
                            PtpOperationCode.OPEN_SESSION,
                            PtpOperationCode.CLOSE_SESSION,
                            PtpOperationCode.GET_STORAGE_IDS,
                            PtpOperationCode.GET_STORAGE_INFO,
                            CanonEosOperationCode.SET_REMOTE_MODE,
                            CanonEosOperationCode.SET_EVENT_MODE,
                            CanonEosOperationCode.GET_VIEWFINDER_DATA,
                            CanonEosOperationCode.DRIVE_LENS,
                        )
                    )
                    if (advertiseMediaBrowser) {
                        add(PtpOperationCode.GET_OBJECT_HANDLES)
                        add(PtpOperationCode.GET_OBJECT_INFO)
                    }
                    if (advertisePropertyWrites) add(CanonEosOperationCode.SET_DEVICE_PROP_VALUE_EX)
                    if (advertiseTextMetadata || advertiseRecordingRead) add(CanonEosOperationCode.REQUEST_DEVICE_PROP_VALUE)
                    if (advertiseEventPolling) add(CanonEosOperationCode.GET_EVENT)
                    if (advertiseRemoteRelease) {
                        add(CanonEosOperationCode.REMOTE_RELEASE_ON)
                        add(CanonEosOperationCode.REMOTE_RELEASE_OFF)
                    }
                    if (advertiseDedicatedAutofocus) {
                        add(CanonEosOperationCode.DO_AF)
                        add(CanonEosOperationCode.AF_CANCEL)
                    }
                    if (advertiseLiveViewMagnification) {
                        add(CanonEosOperationCode.ZOOM)
                    }
                    if (advertiseTouchAutofocus) {
                        add(CanonEosOperationCode.TOUCH_AF_POSITION)
                    }
                    if (advertiseClickWhiteBalance) {
                        add(CanonEosOperationCode.CLICK_WHITE_BALANCE)
                    }
                    if (advertiseMovieModeSwitch) {
                        add(CanonEosOperationCode.MOVIE_SELECT_SWITCH_ON)
                        add(CanonEosOperationCode.MOVIE_SELECT_SWITCH_OFF)
                    }
                    if (advertiseHostTransferOperations) {
                        add(PtpOperationCode.GET_PARTIAL_OBJECT)
                        add(CanonEosOperationCode.TRANSFER_COMPLETE)
                        add(CanonEosOperationCode.PC_HDD_CAPACITY)
                    }
                }
            )
            u16Array(emptyList())
            u16Array(emptyList())
            u16Array(listOf(PtpObjectFormat.EXIF_JPEG))
            u16Array(listOf(PtpObjectFormat.EXIF_JPEG))
            string(if (microsoftExtension) "Canon Inc." else "Canon.Inc")
            string(if (microsoftExtension) "Canon EOS 5D Mark III" else "Canon EOS R6 Mark III")
            string("3-1.0.0")
            string("TEST-SERIAL-0001")
        }.bytes()

        private fun deviceInfoPayload(
            advertiseCapture: Boolean,
            advertiseDelete: Boolean,
            advertiseThumbnail: Boolean,
            advertiseObjectInfo: Boolean,
            advertiseProtection: Boolean,
            advertiseProperties: Boolean,
            advertiseRating: Boolean,
            advertiseUpload: Boolean,
        ): ByteArray = Writer().apply {
            u16(100)
            u32(0x0000000B)
            u16(100)
            string("Canon extension")
            u16(0)
            u16Array(
                buildList {
                    add(PtpOperationCode.GET_DEVICE_INFO)
                    add(PtpOperationCode.OPEN_SESSION)
                    add(PtpOperationCode.CLOSE_SESSION)
                    add(PtpOperationCode.GET_STORAGE_IDS)
                    add(PtpOperationCode.GET_STORAGE_INFO)
                    add(PtpOperationCode.GET_OBJECT_HANDLES)
                    if (advertiseObjectInfo) add(PtpOperationCode.GET_OBJECT_INFO)
                    add(PtpOperationCode.GET_OBJECT)
                    if (advertiseThumbnail) add(PtpOperationCode.GET_THUMB)
                    if (advertiseDelete) add(PtpOperationCode.DELETE_OBJECT)
                    if (advertiseProtection) add(PtpOperationCode.SET_OBJECT_PROTECTION)
                    if (advertiseUpload) {
                        add(PtpOperationCode.SEND_OBJECT_INFO)
                        add(PtpOperationCode.SEND_OBJECT)
                    }
                    if (advertiseCapture) add(PtpOperationCode.INITIATE_CAPTURE)
                    if (advertiseProperties) {
                        add(PtpOperationCode.GET_DEVICE_PROP_DESC)
                        add(PtpOperationCode.GET_DEVICE_PROP_VALUE)
                        add(PtpOperationCode.SET_DEVICE_PROP_VALUE)
                    }
                    if (advertiseRating) {
                        add(PtpOperationCode.GET_OBJECT_PROPS_SUPPORTED)
                        add(PtpOperationCode.GET_OBJECT_PROP_DESC)
                        add(PtpOperationCode.GET_OBJECT_PROP_VALUE)
                        add(PtpOperationCode.SET_OBJECT_PROP_VALUE)
                    }
                }
            )
            u16Array(emptyList())
            u16Array(if (advertiseProperties) propertyFixtures().keys.toList() else emptyList())
            u16Array(listOf(PtpObjectFormat.EXIF_JPEG))
            u16Array(listOf(PtpObjectFormat.EXIF_JPEG))
            string("Canon")
            string("EOS R6 Mark III")
            string("1.0.0")
            string("TEST-SERIAL-0001")
        }.bytes()

        private fun propertyFixtures(): Map<Int, PropertyFixture> = listOf(
            PropertyFixture(
                code = PtpDevicePropertyCode.BATTERY_LEVEL,
                dataType = PtpDataType(PtpDataType.UINT8),
                writable = false,
                defaultValue = PtpPropertyValue.Unsigned(100UL),
                current = PtpPropertyValue.Unsigned(82UL),
                values = emptyList(),
            ),
            unsignedProperty(PtpDevicePropertyCode.WHITE_BALANCE, PtpDataType.UINT16, 2, 2, 4, 6),
            unsignedProperty(PtpDevicePropertyCode.F_NUMBER, PtpDataType.UINT16, 400, 280, 400),
            unsignedProperty(PtpDevicePropertyCode.EXPOSURE_TIME, PtpDataType.UINT32, 400, 200, 400),
            unsignedProperty(PtpDevicePropertyCode.EXPOSURE_INDEX, PtpDataType.UINT16, 400, 100, 400, 800),
        ).associateBy(PropertyFixture::code)

        private fun unsignedProperty(
            code: Int,
            typeCode: Int,
            current: Long,
            vararg values: Long,
        ) = PropertyFixture(
            code = code,
            dataType = PtpDataType(typeCode),
            writable = true,
            defaultValue = PtpPropertyValue.Unsigned(values.first().toULong()),
            current = PtpPropertyValue.Unsigned(current.toULong()),
            values = values.map { PtpPropertyValue.Unsigned(it.toULong()) },
        )

        private fun defaultStorageFixture() = StorageFixture(
            id = STORAGE_ID,
            description = "SD",
            volumeLabel = "EOS_CARD",
        )

        private fun storageInfoPayload(): ByteArray = storageInfoPayload(defaultStorageFixture())

        private fun storageInfoPayload(storage: StorageFixture): ByteArray = Writer().apply {
            u16(3)
            u16(2)
            u16(storage.accessCapability)
            u64(64UL * 1024UL * 1024UL * 1024UL)
            u64(32UL * 1024UL * 1024UL * 1024UL)
            u32(storage.freeImages)
            string(storage.description)
            string(storage.volumeLabel)
        }.bytes()

        private fun objectInfoPayload(
            thumbnailSize: Long,
            objectSize: Long = OBJECT_BYTES.size.toLong(),
            protectionStatus: Int = PtpProtectionStatus.NONE,
        ): ByteArray = Writer().apply {
            u32(STORAGE_ID)
            u16(PtpObjectFormat.EXIF_JPEG)
            u16(protectionStatus)
            u32(objectSize)
            u16(PtpObjectFormat.EXIF_JPEG)
            u32(thumbnailSize)
            u32(160)
            u32(120)
            u32(6000)
            u32(4000)
            u32(24)
            u32(0)
            u16(0)
            u32(0)
            u32(42)
            string("IMG_0042.JPG")
            string("20260721T143025")
            string("20260721T143026")
            string("")
        }.bytes()

        private data class PropertyFixture(
            val code: Int,
            val dataType: PtpDataType,
            val writable: Boolean,
            val defaultValue: PtpPropertyValue,
            var current: PtpPropertyValue,
            val values: List<PtpPropertyValue>,
        ) {
            fun descriptorPayload(): ByteArray = Writer().apply {
                u16(code)
                u16(dataType.code)
                u8(if (writable) 1 else 0)
                raw(PtpPropertyCodec.encodeValue(dataType, defaultValue))
                raw(PtpPropertyCodec.encodeValue(dataType, current))
                if (values.isEmpty()) {
                    u8(0)
                } else {
                    u8(2)
                    u16(values.size)
                    values.forEach { raw(PtpPropertyCodec.encodeValue(dataType, it)) }
                }
            }.bytes()
        }
    }
}
