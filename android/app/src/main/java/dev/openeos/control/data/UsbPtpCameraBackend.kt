package dev.openeos.control.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.io.OutputStream
import java.time.Instant
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

class UsbPtpCameraBackend(
    override val connection: CameraConnection.AndroidUsbPtp,
    private val transportFactory: PtpTransportFactory,
    private val hostCaptureStore: UsbHostCaptureStore? = null,
    private val currentEpochSeconds: () -> Long = { Instant.now().epochSecond },
) : CameraControlBackend {
    override val transport: CameraTransport = CameraTransport.USB_PTP
    override val prefersBitmapLiveViewFrames: Boolean = true
    override val networkDiagnostics: CameraNetworkDiagnostics = CameraNetworkDiagnostics.Empty

    private var session: PtpSession? = null
    private var deviceInfo: PtpDeviceInfo? = null
    private var storageSnapshot: List<PtpStorageInfo> = emptyList()
    private var storageError: String? = null
    private val mediaInfo = mutableMapOf<Long, PtpObjectInfo>()
    private val mediaFolderLock = Any()
    private var mediaFolderContext: MediaFolderContext? = null
    // Successful StorageIDs are topology evidence even when the following StorageInfo fails.
    private var confirmedStorageIds: Set<Long>? = null
    private val mediaRatingContracts = mutableMapOf<Int, MtpRatingContract?>()
    private val validatedMediaRatingFormats = mutableSetOf<Int>()
    private var propertyDescriptors: Map<Int, PtpDevicePropertyDescriptor> = emptyMap()
    private val propertyValues = mutableMapOf<Int, PtpPropertyValue>()
    private val propertyErrors = mutableMapOf<Int, String>()
    private var lastPropertyRefreshAtMillis = 0L
    private var canonRemotePrepared = false
    private var canonLiveViewActive = false
    private var canonLiveViewGeometry: CanonEosLiveViewGeometry? = null
    private val canonProperties = mutableMapOf<Int, CanonEosPropertyState>()
    private var canonPropertyDiscoveryAttempted = false
    private var canonTextPropertyDiscoveryAttempted = false
    private var canonPropertyError: String? = null
    private val canonUnknownPropertyEvents = linkedMapOf<Pair<Int, Int>, CanonEosUnknownPropertyEvent>()
    private var canonUnknownPropertyEventsTruncated = false
    private var selectedCaptureDestination: Long? = null
    // Explicit new-flow intent survives uncertain writes and contrary/stale events. It is not readback.
    private var shootingCaptureDestinationIntent: Long? = null
    private var advertisedStorageTargets: Map<String, Long> = emptyMap()
    private var bulbExposureActive = false
    private var bulbHostTransferPrepared = false
    // Canon remote-release intents own their original OFF before any ON can reach the camera.
    // A missing response is not proof that the press did not take effect.
    private val canonShutter = ShutterReleaseSession()
    // Dedicated AF also owns its original Cancel until the camera acknowledges it.
    private val canonAutofocus = HeldAutofocusSession()
    private val recordingSequence = java.util.concurrent.atomic.AtomicLong()
    @Volatile private var recordingEventObservation: RecordingObservation? = null
    private var recordingStopOwned = false
    // Same-session route authority survives cancelled/suppressed Stop ACK or observation.
    private var recordingStopAuthorized = false
    private val canonEventMutex = Mutex()
    private val observedFeatures = ConcurrentHashMap.newKeySet<CameraFeature>()

    override fun observedFeatures(): Set<CameraFeature> = observedFeatures.toSet()

    override suspend fun initialize() {
        if (session != null) return
        var acquiredSession: PtpSession? = null
        try {
            acquireConnectionResource(acquire = { transportFactory.open(connection) },
                retain = { acquiredSession = PtpSession(it) })
            val newSession = requireNotNull(acquiredSession)
            val info = newSession.initialize().copy(usbVendorId = connection.vendorId)
            deviceInfo = info
            session = newSession
            resetObservedMediaFolders(newSession)
            loadPropertyDescriptors(newSession, info)
            observedFeatures.addAll(setOf(CameraFeature.USB_DIAGNOSTICS, CameraFeature.CAMERA_IDENTITY))
        } catch (exception: Exception) {
            // Cancellation can occur after the OS opens a handle or during PTP setup.
            // Retire exactly that acquired owner, even before it became the active session.
            val cleanupFailure = withContext(NonCancellable) {
                runCatching { acquiredSession?.shutdownConnectionAttempt() }.exceptionOrNull()
            }
            if (session === acquiredSession) session = null
            if (cleanupFailure != null) throw ConnectionRetirementUnconfirmedException(exception).also {
                it.addSuppressed(cleanupFailure)
            }
            throw exception
        }
    }

    override suspend fun close() = closeInternal(strictConnectionAttempt = false)

    override suspend fun closeConnectionAttempt() = closeInternal(strictConnectionAttempt = true)

    private suspend fun closeInternal(strictConnectionAttempt: Boolean) {
        synchronized(mediaFolderLock) {
            resetObservedMediaFolders(null)
            observedFeatures.clear()
        }
        val current = session
        // Keep a failed release as the primary retirement error even though the USB
        // resources below must still close. Never replace the saved stop with a new session.
        val shutterReleaseFailure = if (bulbExposureActive && !canonShutter.releaseUnconfirmed) {
            // Preserve normal acknowledged-Bulb host transfer, but never retry OFF twice.
            // A read failure after confirmed release is not an unconfirmed shutter release.
            runCatching { stopBulbExposure() }.exceptionOrNull()?.takeIf { canonShutter.hasPendingRelease }
        } else {
            runCatching { retryShutterRelease() }.exceptionOrNull()
        }
        // Repository retirement may already have tried Stop; close must still expose
        // an unresolved saved owner rather than silently clearing local session state.
        val autofocusReleaseFailure = runCatching { retryAutofocusStop() }.exceptionOrNull()
        val releaseFailure = shutterReleaseFailure ?: autofocusReleaseFailure
        if (shutterReleaseFailure != null && autofocusReleaseFailure != null) {
            shutterReleaseFailure.addSuppressed(autofocusReleaseFailure)
        }
        if (current != null) {
            runCatching { stopLiveView() }
            if (canonRemotePrepared) {
                runCatching {
                    current.executeOperation(CanonEosOperationCode.SET_REMOTE_MODE, listOf(0L))
                    current.executeOperation(CanonEosOperationCode.SET_REMOTE_MODE, listOf(1L))
                    current.executeOperation(CanonEosOperationCode.SET_EVENT_MODE, listOf(0L))
                }
            }
        }
        session = null
        recordingStopOwned = false
        recordingStopAuthorized = false
        recordingEventObservation = null
        deviceInfo = null
        storageSnapshot = emptyList()
        storageError = null
        propertyDescriptors = emptyMap()
        propertyValues.clear()
        propertyErrors.clear()
        lastPropertyRefreshAtMillis = 0L
        canonRemotePrepared = false
        canonLiveViewActive = false
        canonLiveViewGeometry = null
        synchronized(canonProperties) { canonProperties.clear() }
        canonPropertyDiscoveryAttempted = false
        canonTextPropertyDiscoveryAttempted = false
        canonPropertyError = null
        synchronized(canonUnknownPropertyEvents) {
            canonUnknownPropertyEvents.clear()
            canonUnknownPropertyEventsTruncated = false
        }
        selectedCaptureDestination = null
        shootingCaptureDestinationIntent = null
        advertisedStorageTargets = emptyMap()
        bulbExposureActive = false
        bulbHostTransferPrepared = false
        synchronized(mediaFolderLock) {
            // Cleanup may observe its own features; never clear a replacement session's set.
            if (mediaFolderContext == null) observedFeatures.clear()
        }
        try {
            if (strictConnectionAttempt) current?.shutdownConnectionAttempt() else current?.shutdown()
        } catch (shutdownFailure: Throwable) {
            if (releaseFailure == null) throw shutdownFailure
            releaseFailure.addSuppressed(shutdownFailure)
        }
        releaseFailure?.let { throw it }
    }

    override suspend fun info(): CameraInfo {
        val info = requireDeviceInfo()
        observedFeatures.add(CameraFeature.CAMERA_IDENTITY)
        val model = listOf(info.manufacturer, info.model)
            .filter { it.isNotBlank() }
            .joinToString(" ")
            .replace(Regex("^(Canon\\s+)+", RegexOption.IGNORE_CASE), "Canon ")
            .ifBlank { connection.deviceName ?: "USB PTP camera" }
        return CameraInfo(
            connected = true,
            model = model,
            serial = info.serialNumber.ifBlank { "unknown" },
            api = "ptp-usb/${formatPtpVersion(info.standardVersion)}",
            deviceVersion = info.deviceVersion.numericCameraVersion(),
        )
    }

    override suspend fun status(): CameraStatus {
        val info = requireDeviceInfo()
        refreshCanonPropertyState(info)
        refreshPropertyValuesIfNeeded(info)
        refreshStorageSnapshot(info, observeStatus = true)
        val batteryLevel = propertyValues[PtpDevicePropertyCode.BATTERY_LEVEL]
            ?.unsignedLong()
            ?.takeIf { it <= 100UL }
            ?.toInt()
        if (PtpDevicePropertyCode.BATTERY_LEVEL in propertyValues) {
            observedFeatures.add(CameraFeature.BATTERY_STATUS)
        }
        val standardFreeImages = storageSnapshot.mapNotNull {
            it.freeSpaceImages.takeIf { value -> value >= 0 && value != 0xFFFF_FFFFL }
        }
            .takeIf(List<Long>::isNotEmpty)?.sum()
        val freeImages = CanonEosPtp.availableShots(
            canonPropertyState(CanonEosPropertyCode.AVAILABLE_SHOTS).currentValue,
        ) ?: standardFreeImages
        val lensName = canonPropertyState(CanonEosPropertyCode.LENS_NAME).currentText
        if (lensName != null) observedFeatures.add(CameraFeature.LENS_STATUS)
        return CameraStatus(
            connected = true,
            batteryLevel = batteryLevel,
            batteryStatus = batteryStatus(batteryLevel),
            recording = CanonEosPtp.movieRecording(
                canonPropertyState(CanonEosPropertyCode.EVF_RECORD_STATUS).currentValue,
            ),
            recordingObservation = recordingEventObservation,
            mode = corePropertyDisplay(
                CanonEosPropertyCode.AUTO_EXPOSURE_MODE,
                PtpDevicePropertyCode.EXPOSURE_PROGRAM_MODE,
            ).takeUnless { it == "-" } ?: "PTP",
            mediaAvailable = storageSnapshot.isNotEmpty(),
            remainingMinutes = null,
            exposure = ExposureState(
                iso = corePropertyDisplay(CanonEosPropertyCode.ISO_SPEED, PtpDevicePropertyCode.EXPOSURE_INDEX),
                shutter = corePropertyDisplay(
                    CanonEosPropertyCode.SHUTTER_SPEED,
                    PtpDevicePropertyCode.EXPOSURE_TIME,
                ),
                aperture = corePropertyDisplay(CanonEosPropertyCode.APERTURE, PtpDevicePropertyCode.F_NUMBER),
                whiteBalance = corePropertyDisplay(
                    CanonEosPropertyCode.WHITE_BALANCE,
                    PtpDevicePropertyCode.WHITE_BALANCE,
                ),
            ),
            storageTotalBytes = storageSnapshot.sumUnsignedBytesOrNull(PtpStorageInfo::maxCapacityBytes),
            storageFreeBytes = storageSnapshot.sumUnsignedBytesOrNull(PtpStorageInfo::freeSpaceBytes),
            storageFreeImages = freeImages,
            storageDeviceCount = storageSnapshot.size,
            rawBatteryJson = batteryPropertyJson(batteryLevel),
            rawStorageJson = storageError?.let(::storageErrorJson) ?: storageSnapshot.toStorageJson(),
            rawTransportJson = ptpTransportJson(info),
            bulbExposureActive = bulbExposureActive,
            shutterReleaseUnconfirmed = true.takeIf { canonShutter.releaseUnconfirmed },
            lens = lensName?.let { LensStatus(mounted = it.isNotBlank(), name = it) },
        )
    }

    override suspend fun capabilities(): CameraCapabilities {
        val info = requireDeviceInfo()
        refreshCanonPropertyState(info)
        if (storageSnapshot.isEmpty() && supportsStorage(info)) refreshStorageSnapshot(info)
        val canSetProperties = info.supports(PtpOperationCode.SET_DEVICE_PROP_VALUE)
        val iso = corePropertyOptions(
            CanonEosPropertyCode.ISO_SPEED,
            PtpDevicePropertyCode.EXPOSURE_INDEX,
            canSetProperties,
        )
        val shutter = corePropertyOptions(
            CanonEosPropertyCode.SHUTTER_SPEED,
            PtpDevicePropertyCode.EXPOSURE_TIME,
            canSetProperties,
        )
        val aperture = corePropertyOptions(
            CanonEosPropertyCode.APERTURE,
            PtpDevicePropertyCode.F_NUMBER,
            canSetProperties,
        )
        val whiteBalance = corePropertyOptions(
            CanonEosPropertyCode.WHITE_BALANCE,
            PtpDevicePropertyCode.WHITE_BALANCE,
            canSetProperties,
        )
        val advancedSettings = advancedPropertyControls(
            info = info,
            canSetStandardProperties = canSetProperties,
            canSetCanonProperties = CanonEosPtp.supportsPropertyControl(info),
        )
        val supportsCanonRelease = CanonEosPtp.supportsRemoteRelease(info)
        val supportsCanonEvents = CanonEosPtp.supportsRemotePreparation(info)
        val supportsCanonAutofocus = CanonEosPtp.supportsAutofocus(info)
        val supportsCanonLiveView = CanonEosPtp.supportsLiveView(info)
        val supportsCanonFocusDrive = CanonEosPtp.supportsFocusDrive(info)
        val supportsCanonLiveViewMagnification = CanonEosPtp.supportsLiveViewMagnification(info)
        val supportsCanonTouchAutofocus = CanonEosPtp.supportsTouchAutofocus(info)
        val supportsCanonClickWhiteBalance = CanonEosPtp.supportsClickWhiteBalance(info)
        val supportsCanonMovieRecording = CanonEosPtp.supportsMovieRecording(
            info,
            canonPropertyState(CanonEosPropertyCode.EVF_RECORD_STATUS).availableValues,
        )
        val supportsCanonClockSync = canonClockPropertyCode(info) != null
        val supportsCanonLensStatus = canonPropertyState(CanonEosPropertyCode.LENS_NAME).currentText != null
        val supportsHostMedia = hostCaptureStore != null
        val supportsMtpMediaRating = supportsMediaBrowser(info) &&
            supportsMtpObjectProperties(info) &&
            synchronized(mediaFolderLock) { validatedMediaRatingFormats.isNotEmpty() }
        val supportsMediaUpload = supportsMediaUpload(info, storageSnapshot)
        val supported = buildSet {
            add(CameraFeature.USB_DIAGNOSTICS)
            add(CameraFeature.CAMERA_IDENTITY)
            if (supportsCanonEvents) add(CameraFeature.EVENT_POLLING)
            if (PtpDevicePropertyCode.BATTERY_LEVEL in propertyDescriptors) add(CameraFeature.BATTERY_STATUS)
            if (supportsStorage(info)) add(CameraFeature.STORAGE_STATUS)
            if (supportsCanonLensStatus) add(CameraFeature.LENS_STATUS)
            if (supportsMediaBrowser(info) || supportsHostMedia) add(CameraFeature.MEDIA_BROWSER)
            if ((supportsMediaBrowser(info) && info.supports(PtpOperationCode.GET_THUMB)) || supportsHostMedia) {
                add(CameraFeature.MEDIA_THUMBNAIL)
            }
            if (info.supports(PtpOperationCode.GET_OBJECT) || supportsHostMedia) add(CameraFeature.MEDIA_PREVIEW)
            if (info.supports(PtpOperationCode.GET_OBJECT) || supportsHostMedia) add(CameraFeature.MEDIA_DOWNLOAD)
            if (supportsMediaUpload) add(CameraFeature.MEDIA_UPLOAD)
            if (info.supports(PtpOperationCode.DELETE_OBJECT) || supportsHostMedia) add(CameraFeature.MEDIA_DELETE)
            if (supportsMediaBrowser(info) && info.supports(PtpOperationCode.SET_OBJECT_PROTECTION)) {
                add(CameraFeature.MEDIA_PROTECT)
            }
            if (supportsMtpMediaRating) add(CameraFeature.MEDIA_RATING)
            if (info.supports(PtpOperationCode.INITIATE_CAPTURE) || supportsCanonRelease) {
                add(CameraFeature.STILL_CAPTURE)
            }
            if (supportsCanonRelease) {
                add(CameraFeature.SHUTTER_HALF_PRESS)
                add(CameraFeature.BULB_EXPOSURE)
            }
            if (supportsCanonAutofocus || supportsCanonRelease) add(CameraFeature.AUTOFOCUS)
            if (supportsCanonLiveView) {
                add(CameraFeature.LIVE_VIEW)
                add(CameraFeature.LIVE_VIEW_JPEG_POLLING)
            }
            if (supportsCanonTouchAutofocus) add(CameraFeature.TAP_FOCUS)
            if (supportsCanonClickWhiteBalance) add(CameraFeature.CLICK_WHITE_BALANCE)
            if (supportsCanonFocusDrive) add(CameraFeature.FOCUS_DRIVE)
            if (supportsCanonLiveViewMagnification) add(CameraFeature.LIVE_VIEW_MAGNIFICATION)
            if (supportsCanonMovieRecording) add(CameraFeature.VIDEO_RECORDING)
            if (iso.isNotEmpty() || shutter.isNotEmpty() || aperture.isNotEmpty()) {
                add(CameraFeature.EXPOSURE_CONTROL)
            }
            if (whiteBalance.isNotEmpty()) add(CameraFeature.WHITE_BALANCE_CONTROL)
            if (advancedSettings.isNotEmpty()) add(CameraFeature.ADVANCED_SETTINGS)
            if (supportsCanonClockSync) add(CameraFeature.CAMERA_CLOCK_SYNC)
        }
        val candidates = setOf(
            CameraFeature.BATTERY_STATUS,
            CameraFeature.STORAGE_STATUS,
            CameraFeature.LENS_STATUS,
            CameraFeature.EVENT_POLLING,
            CameraFeature.STILL_CAPTURE,
            CameraFeature.BULB_EXPOSURE,
            CameraFeature.AUTOFOCUS,
            CameraFeature.SHUTTER_HALF_PRESS,
            CameraFeature.VIDEO_RECORDING,
            CameraFeature.TAP_FOCUS,
            CameraFeature.CLICK_WHITE_BALANCE,
            CameraFeature.LIVE_VIEW,
            CameraFeature.LIVE_VIEW_JPEG_POLLING,
            CameraFeature.LIVE_VIEW_MAGNIFICATION,
            CameraFeature.FOCUS_DRIVE,
            CameraFeature.EXPOSURE_CONTROL,
            CameraFeature.WHITE_BALANCE_CONTROL,
            CameraFeature.ADVANCED_SETTINGS,
            CameraFeature.MEDIA_BROWSER,
            CameraFeature.MEDIA_THUMBNAIL,
            CameraFeature.MEDIA_PREVIEW,
            CameraFeature.MEDIA_DOWNLOAD,
            CameraFeature.MEDIA_UPLOAD,
            CameraFeature.MEDIA_DELETE,
            CameraFeature.MEDIA_PROTECT,
            CameraFeature.MEDIA_ARCHIVE,
            CameraFeature.MEDIA_RATING,
            CameraFeature.MEDIA_ROTATE,
            CameraFeature.CAMERA_CLOCK_SYNC,
        )
        val writableSettings = buildList {
            if (iso.isNotEmpty()) add("iso")
            if (shutter.isNotEmpty()) add("shutter")
            if (aperture.isNotEmpty()) add("aperture")
            if (whiteBalance.isNotEmpty()) add("whitebalance")
            if (supportsCanonMovieRecording) add("movierecordtarget")
            addAll(advancedSettings.map(CameraSettingControl::key))
        }.distinct().sorted()
        val advertisedCommands = info.operations
            .asSequence()
            .sorted()
            .map { "0x%04X".format(Locale.US, it) }
            .take(MAX_CAPABILITY_EVIDENCE_ITEMS)
            .toList()
        return CameraCapabilities(
            iso = iso,
            shutter = shutter,
            aperture = aperture,
            whiteBalance = whiteBalance,
            advancedSettings = advancedSettings,
            matrix = CapabilityMatrix(
                supported = supported,
                planned = candidates - supported,
                reasons = mapOf(
                    CameraFeature.EVENT_POLLING to
                        "Uses Canon EOS GetEvent only when SetRemoteMode, SetEventMode, and GetEvent are all advertised.",
                    CameraFeature.LENS_STATUS to
                        "Requires a successful Canon EOS LensName event read through RequestDevicePropValue.",
                    CameraFeature.STILL_CAPTURE to
                        "Uses standard InitiateCapture or Canon EOS RemoteReleaseOn/Off; advertised host-RAM transfers are downloaded in 1 MiB partial-object chunks before TransferComplete.",
                    CameraFeature.SHUTTER_HALF_PRESS to
                        "Uses Canon EOS RemoteReleaseOn/Off only when the camera advertises the full remote event sequence.",
                    CameraFeature.BULB_EXPOSURE to
                        "Holds Canon EOS RemoteReleaseOn half/full until explicit RemoteReleaseOff full/half cleanup.",
                    CameraFeature.AUTOFOCUS to
                        "Prefers advertised Canon EOS DoAf/AfCancel and falls back to a balanced half-press sequence.",
                    CameraFeature.TAP_FOCUS to
                        "Requires advertised Canon EOS TouchAfPosition, complete Live View, a balanced AF path, and sensor geometry from viewfinder block 0x0E.",
                    CameraFeature.CLICK_WHITE_BALANCE to
                        "Requires advertised Canon EOS ClickWB, complete Live View, and sensor geometry from viewfinder block 0x0E.",
                    CameraFeature.FOCUS_DRIVE to
                        "Uses Canon EOS DriveLens with the Near/Far 1-3 values documented by libgphoto2.",
                    CameraFeature.LIVE_VIEW_MAGNIFICATION to
                        "Uses the advertised Canon EOS Zoom operation with the libgphoto2-verified 1x and 5x values.",
                    CameraFeature.VIDEO_RECORDING to
                        "Uses Canon EOS EVFRecordStatus only when camera events advertise both Card and None values.",
                    CameraFeature.MEDIA_BROWSER to
                        "Uses standard camera object operations plus completed Canon EOS host captures stored in app-private media.",
                    CameraFeature.MEDIA_THUMBNAIL to
                        "Uses advertised standard PTP GetThumb for card media or Android decoding for app-private host captures.",
                    CameraFeature.MEDIA_PREVIEW to
                        "Uses bounded standard PTP GetObject or app-private host files only for complete JPEG/PNG images up to 32 MiB.",
                    CameraFeature.CAMERA_CLOCK_SYNC to
                        "Requires an advertised Canon EOS UTC/CameraTime event plus SetDevicePropValueEx; " +
                        "success requires a matching post-write event readback.",
                    CameraFeature.MEDIA_DOWNLOAD to
                        "Uses standard GetObject with bounded USB reads or streams a completed app-private host capture.",
                    CameraFeature.MEDIA_UPLOAD to
                        "Uses advertised standard SendObjectInfo and SendObject only with a writable card, an advertised object format, exact byte counts, and ObjectInfo readback.",
                    CameraFeature.MEDIA_DELETE to
                        "Uses standard DeleteObject for card media and local deletion for app-private host captures.",
                    CameraFeature.MEDIA_PROTECT to
                        "Uses advertised standard PTP SetObjectProtection for card media and requires exact ObjectInfo readback.",
                    CameraFeature.MEDIA_ARCHIVE to
                        "No standard PTP or validated Canon EOS USB command maps to the CCAPI archive attribute.",
                    CameraFeature.MEDIA_RATING to
                        "Uses standard MTP Rating only after a card-media format advertises writable UINT16 0-100 values and an object value is read successfully; writes require exact same-handle readback.",
                    CameraFeature.MEDIA_ROTATE to
                        "No standard PTP or validated Canon EOS USB command maps to the CCAPI display-rotation attribute.",
                    CameraFeature.EXPOSURE_CONTROL to
                        "Uses writable standard PTP descriptors or Canon EOS PropValueChanged/AvailListChanged events with SetDevicePropValueEx.",
                    CameraFeature.LIVE_VIEW to
                        "Uses Canon EOS GetViewFinderData and extracts the documented type 1/11 JPEG block.",
                ),
            ),
            liveView = if (supportsCanonLiveView) {
                LiveViewCapabilities(
                    sources = listOf(LiveViewSource.USB_PTP_PREVIEW),
                    defaultSource = LiveViewSource.USB_PTP_PREVIEW,
                    sizes = listOf(LiveViewSize.MEDIUM),
                    defaultSize = LiveViewSize.MEDIUM,
                    minFps = 1,
                    maxFps = 30,
                    magnifications = if (supportsCanonLiveViewMagnification) {
                        listOf(LiveViewMagnification.X1, LiveViewMagnification.X5)
                    } else {
                        emptyList()
                    },
                    currentMagnification = if (supportsCanonLiveViewMagnification) {
                        LiveViewMagnification.X1
                    } else {
                        null
                    },
                )
            } else {
                LiveViewCapabilities()
            },
            profile = CameraProfile.fromModelName(info.model),
            evidence = CameraCapabilityEvidence(
                source = "PTP GetDeviceInfo",
                usbRemote = UsbRemoteEvidence(
                    info.vendorExtensionId,
                    when {
                        !CanonEosPtp.isCanonEos(info) -> UsbRemoteGate.UNRECOGNIZED
                        !supportsCanonEvents -> UsbRemoteGate.MISSING_OPERATIONS
                        !canonRemotePrepared -> UsbRemoteGate.PREPARATION_UNCONFIRMED
                        else -> UsbRemoteGate.PREPARED
                    },
                ),
                protocolVersions = listOf(
                    "PTP ${formatPtpVersion(info.standardVersion)}",
                    "vendor 0x%08X/%d".format(
                        Locale.US,
                        info.vendorExtensionId,
                        info.vendorExtensionVersion,
                    ),
                ),
                advertisedCommands = advertisedCommands,
                writableSettings = writableSettings.take(MAX_CAPABILITY_EVIDENCE_ITEMS),
                observedFeatures = observedFeatures.toSet(),
                truncated = info.operations.size > MAX_CAPABILITY_EVIDENCE_ITEMS ||
                    writableSettings.size > MAX_CAPABILITY_EVIDENCE_ITEMS,
            ),
        )
    }

    override suspend fun pollEvent(): CameraEvent {
        if (!CanonEosPtp.supportsRemotePreparation(requireDeviceInfo())) {
            unsupported<CameraEvent>(CameraFeature.EVENT_POLLING)
        }
        ensureCanonRemoteMode()
        repeat(CANON_EVENT_LONG_POLL_ATTEMPTS) {
            val changedKeys = canonEventMutex.withLock {
                val payload = drainCanonEventsLocked()
                handleExternalCanonTransfersLocked(payload)
                canonEventChangeKeys(payload)
            }
            observedFeatures.add(CameraFeature.EVENT_POLLING)
            if (changedKeys.isNotEmpty()) return CameraEvent(changedKeys)
            delay(CANON_EVENT_POLL_INTERVAL_MILLIS)
        }
        return CameraEvent()
    }

    override fun maintenanceAccess(request: MaintenanceRequest, liveView: LiveViewRequest?): MaintenanceAccess {
        require(request.action == MaintenanceAction.CLOCK_SYNC) { "USB does not advertise sleep or sensor cleaning." }
        val owner = requireSession()
        val property = canonClockPropertyCode(requireDeviceInfo()) ?: unsupported<Int>(CameraFeature.CAMERA_CLOCK_SYNC)
        fun current() { check(session === owner && canonRemotePrepared) { "USB maintenance session is not prepared or has changed." } }
        return MaintenanceAccess("USB PTP", restoreAvailable = false, stopEvents = {}, stopLiveView = {}, dispatch = { frozen, evidence ->
            require(frozen == request); current()
            val requested = requireNotNull(request.clock).epochMillis / 1_000L
            require(requested in 0L..UINT32_MAX)
            evidence.reference(MaintenanceClockReference(requested - 10, requested + 10, null, null))
            canonEventMutex.withLock {
                current(); currentCoroutineContext().ensureActive()
                // Discard queued pre-write clock events; only the next same-property event is verification.
                owner.executeDataInOperation(CanonEosOperationCode.GET_EVENT)
                current(); currentCoroutineContext().ensureActive(); evidence.beforeDispatch()
                owner.executeDataOutOperation(CanonEosOperationCode.SET_DEVICE_PROP_VALUE_EX,
                    CanonEosPtp.uint32PropertyPayload(property, requested))
                evidence.responseReceived()
                currentCoroutineContext().ensureActive(); current()
                var last: MaintenanceClockObservation? = null
                withTimeoutOrNull(CANON_CLOCK_SYNC_VERIFY_TIMEOUT_MILLIS) {
                    while (true) {
                        currentCoroutineContext().ensureActive(); current()
                        val payload = owner.executeDataInOperation(CanonEosOperationCode.GET_EVENT)
                        currentCoroutineContext().ensureActive(); current()
                        CanonEosPtp.propertyUpdates(payload).lastOrNull { it.propertyCode == property && it.currentValue != null }
                            ?.currentValue?.let { value ->
                                last = MaintenanceClockObservation(value)
                                if (abs(value - requested) <= CANON_CLOCK_SYNC_TOLERANCE_SECONDS) return@withTimeoutOrNull
                            }
                        delay(CANON_EVENT_POLL_INTERVAL_MILLIS)
                    }
                }
                val observation = last
                if (observation == null) evidence.initialUnavailable()
                else evidence.initialRead(MaintenanceReadback(observation))
            }
        }, read = { frozen ->
            require(frozen == request); current()
            // No prepare, property request, status, cached value, write, or live-view start.
            canonEventMutex.withLock {
                currentCoroutineContext().ensureActive(); current()
                val payload = owner.executeDataInOperation(CanonEosOperationCode.GET_EVENT)
                currentCoroutineContext().ensureActive(); current()
                val value = CanonEosPtp.propertyUpdates(payload)
                    .lastOrNull { it.propertyCode == property && it.currentValue != null }?.currentValue
                    ?: error("No fresh same-property USB clock observation.")
                MaintenanceReadback(MaintenanceClockObservation(value))
            }
        }, restore = { error("Clock sync does not restore monitoring.") })
    }

    override suspend fun syncCameraClock(): CameraStatus {
        val info = requireDeviceInfo()
        refreshCanonPropertyState(info)
        val propertyCode = canonClockPropertyCode(info)
            ?: unsupported<Int>(CameraFeature.CAMERA_CLOCK_SYNC)
        val requested = currentEpochSeconds()
        if (requested !in 0L..UINT32_MAX) {
            throw PtpProtocolException("Current Unix time $requested does not fit the Canon EOS UINT32 clock property.")
        }

        ensureCanonRemoteMode()
        var lastReadback: Long? = null
        val verified = canonEventMutex.withLock {
            drainCanonEventsLocked()
            requireSession().executeDataOutOperation(
                operationCode = CanonEosOperationCode.SET_DEVICE_PROP_VALUE_EX,
                payload = CanonEosPtp.uint32PropertyPayload(propertyCode, requested),
            )
            withTimeoutOrNull(CANON_CLOCK_SYNC_VERIFY_TIMEOUT_MILLIS) {
                while (true) {
                    val payload = drainCanonEventsLocked()
                    CanonEosPtp.propertyUpdates(payload)
                        .lastOrNull { it.propertyCode == propertyCode && it.currentValue != null }
                        ?.currentValue
                        ?.let { readback ->
                            lastReadback = readback
                            if (abs(readback - requested) <= CANON_CLOCK_SYNC_TOLERANCE_SECONDS) {
                                return@withTimeoutOrNull readback
                            }
                        }
                    delay(CANON_EVENT_POLL_INTERVAL_MILLIS)
                }
            }
        }
        if (verified == null) {
            throw PtpProtocolException(
                "Canon EOS accepted the clock write but did not report a matching ${propertyCode.ptpHexCode()} readback " +
                    "within ${CANON_CLOCK_SYNC_VERIFY_TIMEOUT_MILLIS / 1_000} seconds " +
                    "(requested=$requested, last=${lastReadback ?: "none"})."
            )
        }
        observedFeatures.add(CameraFeature.CAMERA_CLOCK_SYNC)
        return status()
    }

    override suspend fun captureStill(): CameraStatus {
        requireCanonShutterReleased()
        val info = requireDeviceInfo()
        if (!CanonEosPtp.supportsRemoteRelease(info) && info.supports(PtpOperationCode.INITIATE_CAPTURE)) {
            requireSession().initiateCapture()
            observedFeatures.add(CameraFeature.STILL_CAPTURE)
            return status()
        }
        if (!CanonEosPtp.supportsRemoteRelease(info)) unsupported<Unit>(CameraFeature.STILL_CAPTURE)

        ensureCanonRemoteMode()
        val ptp = requireSession()
        canonEventMutex.withLock {
            drainCanonEventsLocked()
            val hostTransferPrepared = prepareCanonCaptureDestination()
            canonShutter.pressAndRelease(start = {
                ptp.executeOperation(CanonEosOperationCode.REMOTE_RELEASE_ON, listOf(1L, 0L))
                ptp.executeOperation(CanonEosOperationCode.REMOTE_RELEASE_ON, listOf(2L, 0L))
            }, stop = { releaseCanonShutter(ptp) })
            awaitCanonCapturedObjectLocked(hostTransferPrepared)
        }
        observedFeatures.add(CameraFeature.STILL_CAPTURE)
        return status()
    }

    /** Explicit recovery only releases the session captured by the original intent. */
    override suspend fun retryShutterRelease() {
        canonShutter.retryRelease()
        // Release ACK and later object/status reads are separate outcomes.
        bulbExposureActive = false
        bulbHostTransferPrepared = false
    }

    private fun requireCanonShutterReleased() {
        if (canonShutter.hasPendingRelease) {
            throw ShutterReleaseException(IllegalStateException("Release the previous USB shutter before another press."))
        }
    }

    private suspend fun releaseCanonShutter(owner: PtpSession) {
        var failure: Throwable? = null
        for (stage in listOf(2L, 1L)) {
            try {
                owner.executeOperation(CanonEosOperationCode.REMOTE_RELEASE_OFF, listOf(stage))
            } catch (releaseFailure: Throwable) {
                if (failure == null) failure = releaseFailure else failure.addSuppressed(releaseFailure)
            }
        }
        failure?.let { throw it }
    }

    override suspend fun halfPressShutter(): CameraStatus {
        requireCanonShutterReleased()
        if (!CanonEosPtp.supportsRemoteRelease(requireDeviceInfo())) {
            unsupported<Unit>(CameraFeature.SHUTTER_HALF_PRESS)
        }
        ensureCanonRemoteMode()
        val ptp = requireSession()
        // Match still/Bulb lock order: event owner first, then saved shutter release.
        canonEventMutex.withLock {
            drainCanonEventsLocked()
            canonShutter.pressAndRelease(start = {
                ptp.executeOperation(CanonEosOperationCode.REMOTE_RELEASE_ON, listOf(1L, 0L))
                drainCanonEventsLocked()
            }, stop = {
                ptp.executeOperation(CanonEosOperationCode.REMOTE_RELEASE_OFF, listOf(1L))
            })
            drainCanonEventsLocked()
        }
        observedFeatures.add(CameraFeature.SHUTTER_HALF_PRESS)
        return status()
    }

    override suspend fun startBulbExposure(): CameraStatus {
        if (canonShutter.releaseUnconfirmed) requireCanonShutterReleased()
        if (bulbExposureActive) return status()
        requireCanonShutterReleased()
        if (!CanonEosPtp.supportsRemoteRelease(requireDeviceInfo())) {
            unsupported<Unit>(CameraFeature.BULB_EXPOSURE)
        }
        ensureCanonRemoteMode()
        val baseline = status()
        val ptp = requireSession()
        val hostTransferPrepared = canonEventMutex.withLock {
            drainCanonEventsLocked()
            val prepared = prepareCanonCaptureDestination()
            // The saved release owns this exact PtpSession even if an ON response is lost.
            canonShutter.start(start = {
                ptp.executeOperation(CanonEosOperationCode.REMOTE_RELEASE_ON, listOf(1L, 0L))
                ptp.executeOperation(CanonEosOperationCode.REMOTE_RELEASE_ON, listOf(2L, 0L))
            }, stop = { releaseCanonShutter(ptp) })
            prepared
        }
        bulbHostTransferPrepared = hostTransferPrepared
        bulbExposureActive = true
        return baseline.copy(bulbExposureActive = true)
    }

    override suspend fun stopBulbExposure(): CameraStatus {
        if (canonShutter.releaseUnconfirmed) {
            // An unresolved Start/Stop is recovery, not an acknowledged capture result.
            retryShutterRelease()
            return status()
        }
        if (!bulbExposureActive) return status()
        canonEventMutex.withLock {
            val hostTransferPrepared = bulbHostTransferPrepared
            retryShutterRelease()
            awaitCanonCapturedObjectLocked(hostTransferPrepared)
        }
        observedFeatures.add(CameraFeature.BULB_EXPOSURE)
        return status()
    }

    override suspend fun autofocus(): CameraStatus {
        val info = requireDeviceInfo()
        if (!CanonEosPtp.supportsAutofocus(info)) {
            if (!CanonEosPtp.supportsRemoteRelease(info)) unsupported<Unit>(CameraFeature.AUTOFOCUS)
            return halfPressShutter().also { observedFeatures.add(CameraFeature.AUTOFOCUS) }
        }

        ensureCanonRemoteMode()
        drainCanonEvents()
        val ptp = requireSession()
        canonAutofocus.hold(start = {
            ptp.executeOperation(CanonEosOperationCode.DO_AF)
        }, stop = {
            // Never look up mutable session here: recovery belongs to this exact intent.
            ptp.executeOperation(CanonEosOperationCode.AF_CANCEL)
        }, whileHeld = {
            delay(CANON_AUTOFOCUS_HOLD_MILLIS)
            drainCanonEvents()
        })
        drainCanonEvents()
        observedFeatures.add(CameraFeature.AUTOFOCUS)
        return status()
    }

    /** A failed AF Cancel can only retry the saved original Stop, never DoAF. */
    override suspend fun retryAutofocusStop() = canonAutofocus.retryStop()

    override suspend fun driveFocus(
        direction: FocusDriveDirection,
        step: FocusDriveStep,
    ): FocusDriveResult {
        if (!CanonEosPtp.supportsFocusDrive(requireDeviceInfo())) unsupported<Unit>(CameraFeature.FOCUS_DRIVE)
        ensureCanonRemoteMode()
        requireSession().executeOperation(
            CanonEosOperationCode.DRIVE_LENS,
            listOf(CanonEosPtp.focusDriveAmount(direction, step)),
        )
        drainCanonEvents()
        observedFeatures.add(CameraFeature.FOCUS_DRIVE)
        return FocusDriveResult(ok = true, direction = direction, step = step)
    }

    override suspend fun setLiveViewMagnification(
        magnification: LiveViewMagnification,
    ): LiveViewMagnificationResult {
        if (!CanonEosPtp.supportsLiveViewMagnification(requireDeviceInfo())) {
            unsupported<Unit>(CameraFeature.LIVE_VIEW_MAGNIFICATION)
        }
        if (!canonLiveViewActive) {
            throw PtpProtocolException("Canon EOS Live View magnification requires an active Live View session.")
        }
        requireSession().executeOperation(
            CanonEosOperationCode.ZOOM,
            listOf(magnification.value.toLong()),
        )
        drainCanonEvents()
        observedFeatures.add(CameraFeature.LIVE_VIEW_MAGNIFICATION)
        return LiveViewMagnificationResult(ok = true, magnification = magnification)
    }

    override suspend fun setExposure(iso: String?, shutter: String?, aperture: String?): CameraStatus {
        iso?.let {
            setCoreProperty(
                CanonEosPropertyCode.ISO_SPEED,
                PtpDevicePropertyCode.EXPOSURE_INDEX,
                it,
                CameraFeature.EXPOSURE_CONTROL,
            )
        }
        shutter?.let {
            setCoreProperty(
                CanonEosPropertyCode.SHUTTER_SPEED,
                PtpDevicePropertyCode.EXPOSURE_TIME,
                it,
                CameraFeature.EXPOSURE_CONTROL,
            )
        }
        aperture?.let {
            setCoreProperty(
                CanonEosPropertyCode.APERTURE,
                PtpDevicePropertyCode.F_NUMBER,
                it,
                CameraFeature.EXPOSURE_CONTROL,
            )
        }
        observedFeatures.add(CameraFeature.EXPOSURE_CONTROL)
        return status()
    }

    override suspend fun setWhiteBalance(value: String): CameraStatus {
        setCoreProperty(
            CanonEosPropertyCode.WHITE_BALANCE,
            PtpDevicePropertyCode.WHITE_BALANCE,
            value,
            CameraFeature.WHITE_BALANCE_CONTROL,
        )
        observedFeatures.add(CameraFeature.WHITE_BALANCE_CONTROL)
        return status()
    }

    override fun shootingSettingAccess(request: ShootingSettingRequest): ShootingSettingAccess {
        val ptp = requireSession()
        val route = shootingSettingRoute(request.key)
        return ShootingSettingAccess(transport.label, write = { frozen, evidence ->
            require(frozen == request); check(requireSession() === ptp); writeShootingSetting(frozen, evidence, route)
        }, read = { frozen -> require(frozen == request); check(requireSession() === ptp); readShootingSetting(frozen, route) })
    }

    override suspend fun writeShootingSetting(request: ShootingSettingRequest, evidence: ShootingSettingEvidence) =
        writeShootingSetting(request, evidence, shootingSettingRoute(request.key))

    private suspend fun writeShootingSetting(request: ShootingSettingRequest, evidence: ShootingSettingEvidence,
        route: UsbShootingSettingRoute) {
        require(evidence.request == request)
        val key = request.key
        val value = request.requestedValue
        val info = requireDeviceInfo()
        // Strictly consume pending Canon ability events. No event is not proof of a newly
        // fetched ability; standard PTP below explicitly re-reads its descriptor before write.
        // Unlike the legacy status refresh, event-read failures cannot silently reuse cache.
        if (CanonEosPtp.supportsRemotePreparation(info)) {
            ensureCanonRemoteMode()
            drainCanonEvents()
        }
        check(shootingSettingRoute(key) == route) { "The selected USB property route changed before dispatch." }
        val core = shootingCoreProperty(key)
        if (core != null) {
            if (route.canonCode != null) {
                check(setAdvertisedCanonProperty(route.canonCode, value, evidence)) { "The frozen Canon setting route is no longer available." }
            } else {
                setProperty(requireNotNull(route.standardCode), value,
                    if (key == "whitebalance") CameraFeature.WHITE_BALANCE_CONTROL else CameraFeature.EXPOSURE_CONTROL, evidence)
            }
            return
        }
        when (key) {
            USB_CAPTURE_TARGET_KEY -> setCanonCaptureTarget(info, value, evidence)
            USB_CAPTURE_STORAGE_KEY -> setCanonCaptureStorage(info, value, evidence)
            USB_MOVIE_MODE_KEY -> check(setCanonMovieMode(info, value, evidence)) { "The frozen Canon movie-mode route is no longer available." }
            else -> {
                val text = CanonEosPtp.textSettingSpecs.firstOrNull { it.key == key }
                if (text != null) { setCanonTextMetadata(info, text, value, evidence); return }
                if (route.canonCode != null) {
                    check(setAdvertisedCanonProperty(route.canonCode, value, evidence)) { "The frozen Canon setting route is no longer available." }
                } else {
                    setProperty(requireNotNull(route.standardCode), value, CameraFeature.ADVANCED_SETTINGS, evidence)
                }
            }
        }
    }

    private fun shootingCoreProperty(key: String): Pair<Int, Int>? = when (key) {
        "iso" -> CanonEosPropertyCode.ISO_SPEED to PtpDevicePropertyCode.EXPOSURE_INDEX
        "shutter" -> CanonEosPropertyCode.SHUTTER_SPEED to PtpDevicePropertyCode.EXPOSURE_TIME
        "aperture" -> CanonEosPropertyCode.APERTURE to PtpDevicePropertyCode.F_NUMBER
        "whitebalance" -> CanonEosPropertyCode.WHITE_BALANCE to PtpDevicePropertyCode.WHITE_BALANCE
        else -> null
    }

    private data class UsbShootingSettingRoute(val canonCode: Int?, val standardCode: Int?, val text: CanonEosTextSettingSpec?)
    private fun shootingSettingRoute(key: String): UsbShootingSettingRoute {
        val core = shootingCoreProperty(key)
        val text = CanonEosPtp.textSettingSpecs.firstOrNull { it.key == key }
        val canonCode = when (key) {
            USB_CAPTURE_TARGET_KEY -> CanonEosPropertyCode.CAPTURE_DESTINATION
            USB_CAPTURE_STORAGE_KEY -> CanonEosPropertyCode.CURRENT_STORAGE
            USB_MOVIE_MODE_KEY -> CanonEosPropertyCode.FIXED_MOVIE
            else -> text?.propertyCode ?: CanonEosPtp.settingSpecs.firstOrNull { it.key == key }?.propertyCode
                ?: core?.first
        }?.takeIf { text != null || key in setOf(USB_MOVIE_MODE_KEY, USB_CAPTURE_TARGET_KEY, USB_CAPTURE_STORAGE_KEY) ||
            canonPropertyState(it).availableValues.isNotEmpty() }
        val standardCode = core?.second ?: PtpStandardProperties.advancedProperties.firstOrNull { it.key == key }?.propertyCode
        require(canonCode != null || standardCode != null) { "The USB setting has no readable property route." }
        return UsbShootingSettingRoute(canonCode, standardCode, text)
    }

    /** Fresh selected property only. Never prepares remote mode, lists cards or trusts write-side caches. */
    override suspend fun readShootingSetting(request: ShootingSettingRequest): ShootingSettingObservation =
        readShootingSetting(request, shootingSettingRoute(request.key))

    private suspend fun readShootingSetting(request: ShootingSettingRequest, route: UsbShootingSettingRoute): ShootingSettingObservation {
        val ptp = requireSession()
        val info = requireDeviceInfo()
        val key = request.key
        val text = route.text
        val canonCode = route.canonCode
        val value = if (canonCode != null) {
            check(canonRemotePrepared && info.supports(CanonEosOperationCode.REQUEST_DEVICE_PROP_VALUE)) {
                "This USB session does not advertise a fresh property read."
            }
            canonEventMutex.withLock {
                check(requireSession() === ptp)
                val prior = ptp.executeDataInOperation(CanonEosOperationCode.GET_EVENT)
                check(requireSession() === ptp)
                applyCanonPropertyUpdates(prior) // Discard older pending events before this explicit request.
                ptp.executeOperation(CanonEosOperationCode.REQUEST_DEVICE_PROP_VALUE, listOf(canonCode.toLong()))
                var observed: String? = null
                repeat(10) {
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    check(requireSession() === ptp)
                    val payload = ptp.executeDataInOperation(CanonEosOperationCode.GET_EVENT)
                    check(requireSession() === ptp)
                    applyCanonPropertyUpdates(payload)
                    val update = CanonEosPtp.propertyUpdates(payload).lastOrNull { it.propertyCode == canonCode &&
                        (if (text != null) it.currentText != null else it.currentValue != null) }
                    if (update != null) {
                        observed = if (text != null) update.currentText else update.currentValue?.let { raw ->
                            when (key) {
                                USB_MOVIE_MODE_KEY -> when (raw) { 0L -> USB_MOVIE_MODE_OFF; 1L -> USB_MOVIE_MODE_ON; else -> null }
                                USB_CAPTURE_TARGET_KEY -> when {
                                    raw == CanonEosPtp.CAPTURE_DESTINATION_HOST -> USB_CAPTURE_TARGET_PHONE
                                    raw in canonPropertyState(canonCode).availableValues -> USB_CAPTURE_TARGET_CARD
                                    else -> null
                                }
                                USB_CAPTURE_STORAGE_KEY -> advertisedStorageTargets.entries.singleOrNull { it.value == raw }?.key
                                else -> CanonEosPtp.propertyLabel(canonCode, raw)
                            }
                        }
                        return@withLock requireNotNull(observed) { "The USB property read returned an unknown value." }
                    }
                    delay(CANON_EVENT_POLL_INTERVAL_MILLIS)
                }
                error("The USB session did not return a fresh setting event.")
            }
        } else {
            val code = requireNotNull(route.standardCode)
            check(info.supports(PtpOperationCode.GET_DEVICE_PROP_VALUE))
            val descriptor = requireNotNull(propertyDescriptors[code])
            val raw = ptp.devicePropertyValue(code, descriptor.dataType)
            check(requireSession() === ptp)
            propertyValues[code] = raw
            PtpStandardProperties.options(descriptor).firstOrNull { it.value == raw }?.label
                ?: error("The USB property read returned an unknown value.")
        }
        return ShootingSettingObservation(key, value)
    }

    override suspend fun setSetting(key: String, value: String): CameraStatus {
        val info = requireDeviceInfo()
        refreshCanonPropertyState(info)
        if (key == USB_CAPTURE_TARGET_KEY) {
            setCanonCaptureTarget(info, value)
            observedFeatures.add(CameraFeature.ADVANCED_SETTINGS)
            return status()
        }
        if (key == USB_CAPTURE_STORAGE_KEY) {
            setCanonCaptureStorage(info, value)
            observedFeatures.add(CameraFeature.ADVANCED_SETTINGS)
            return status()
        }
        if (key == USB_MOVIE_MODE_KEY) {
            if (setCanonMovieMode(info, value)) {
                observedFeatures.add(CameraFeature.ADVANCED_SETTINGS)
            }
            return status()
        }
        val canonTextSpec = CanonEosPtp.textSettingSpecs.firstOrNull { it.key == key }
        if (canonTextSpec != null) {
            setCanonTextMetadata(info, canonTextSpec, value)
            observedFeatures.add(CameraFeature.ADVANCED_SETTINGS)
            return status()
        }
        val canonSpec = CanonEosPtp.settingSpecs.firstOrNull { it.key == key }
        if (canonSpec != null && setAdvertisedCanonProperty(canonSpec.propertyCode, value)) {
            observedFeatures.add(CameraFeature.ADVANCED_SETTINGS)
            return status()
        }
        val spec = PtpStandardProperties.advancedProperties.firstOrNull { it.key == key }
            ?: throw UnsupportedOperationException("USB PTP setting $key is not implemented.")
        setProperty(spec.propertyCode, value, CameraFeature.ADVANCED_SETTINGS)
        observedFeatures.add(CameraFeature.ADVANCED_SETTINGS)
        return status()
    }

    override suspend fun listMedia(
        maximumItems: Int?,
        onProgress: (List<CameraMediaItem>) -> Unit,
    ): List<CameraMediaItem> {
        require(maximumItems == null || maximumItems > 0) { "Media item limit must be positive." }
        currentCoroutineContext().ensureActive()
        requireMediaBrowser()
        val hostItems = hostCaptureStore?.list().orEmpty().let { items ->
            maximumItems?.let(items::take) ?: items
        }
        if (!supportsMediaBrowser(requireDeviceInfo())) {
            if (hostItems.isNotEmpty()) observedFeatures.add(CameraFeature.MEDIA_BROWSER)
            return hostItems.also(onProgress)
        }
        val ptp = requireSession()
        val context = beginMediaFolderListing(ptp)
        val info = requireDeviceInfo()
        val streamAvailable = info.supports(PtpOperationCode.GET_PARTIAL_OBJECT)
        val storageIds = ptp.storageIds()
        synchronized(mediaFolderLock) {
            // beginMediaFolderListing already retired the earlier listing's observations.
            if (isCurrentMediaFolderContext(context)) confirmedStorageIds = storageIds.toSet()
        }
        val folders = PtpObservedMediaFolders.Builder(storageIds)
        val handles = storageIds
            .flatMap { storageId ->
                ensureMediaListingSession(context)
                ptp.objectHandles(storageId)
            }
            .distinct()
            .reversed()

        val remainingItems = maximumItems?.let { (it - hostItems.size).coerceAtLeast(0) }
        var firstFailure: Exception? = null
        val objectInfos = mutableListOf<PtpObjectInfo>()
        for (handle in handles) {
            // The caller's lookahead is a media-item budget, not a raw handle budget.
            // Directories and unnamed non-media objects must not hide later valid files.
            if (remainingItems != null && objectInfos.size >= remainingItems) break
            ensureMediaListingSession(context)
            try {
                val objectInfo = ptp.objectInfo(handle)
                ensureMediaListingSession(context)
                folders.observe(objectInfo)
                if (objectInfo.objectFormat != PtpObjectFormat.ASSOCIATION && objectInfo.filename.isNotBlank()) {
                    rememberMediaInfo(context, objectInfo)
                    objectInfos += objectInfo
                    if (objectInfos.size % MEDIA_LIST_PROGRESS_BATCH_SIZE == 0) {
                        val snapshot = folders.snapshot()
                        publishMediaFolders(context, snapshot)
                        onProgress(hostItems + objectInfos.map {
                            it.toMediaItem(streamAvailable = streamAvailable, folder = snapshot.folderFor(it))
                        })
                    }
                }
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                if (firstFailure == null) firstFailure = exception
            }
        }
        ensureMediaListingSession(context)
        // Retain published progress, but never promote an omitted required object read to
        // a complete listing, even when other camera files or saved host items survived.
        firstFailure?.let { throw it }
        val ratingSamples = mutableMapOf<Long, MtpMediaRatingRead>()
        if (supportsMtpObjectProperties(info)) {
            objectInfos.groupBy(PtpObjectInfo::objectFormat).values.forEach { sameFormat ->
                ensureMediaListingSession(context)
                val sample = sameFormat.first()
                val rating = try {
                    readMtpMediaRating(sample, context)
                } catch (exception: CancellationException) {
                    throw exception
                } catch (_: Exception) {
                    null
                }
                rating?.let { ratingSamples[sample.handle] = it }
            }
        }
        ensureMediaListingSession(context)
        val snapshot = folders.snapshot()
        val ratedFormats = objectInfos.filter { it.handle in ratingSamples }.map { it.objectFormat }.toSet()
        val items = objectInfos.map { objectInfo ->
            objectInfo.toMediaItem(
                rating = ratingSamples[objectInfo.handle]?.stars,
                ratingWritable = objectInfo.objectFormat in ratedFormats,
                streamAvailable = streamAvailable,
                folder = snapshot.folderFor(objectInfo),
                deleteWritable = false.takeIf { storageSnapshot.any { storage -> storage.storageId == objectInfo.storageId && storage.accessCapability == 1 } },
            )
        }
        return completeMediaOperation(context, CameraFeature.MEDIA_BROWSER) {
            publishMediaFolders(context, snapshot)
            (hostItems + items).let { listed -> maximumItems?.let(listed::take) ?: listed }
        }.also(onProgress)
    }

    // Only the latest listing of this session may publish shared provenance. Older calls
    // still build their own progress/final values, without clearing or borrowing another call's data.
    private data class MediaFolderContext(
        val session: PtpSession,
        val generation: Any = Any(),
        val folders: PtpObservedMediaFolders = PtpObservedMediaFolders.Empty,
    )

    private fun resetObservedMediaFolders(ptp: PtpSession?) = synchronized(mediaFolderLock) {
        mediaFolderContext = ptp?.let { MediaFolderContext(it) }
        confirmedStorageIds = null
        mediaInfo.clear()
        mediaRatingContracts.clear()
        validatedMediaRatingFormats.clear()
    }

    private fun beginMediaFolderListing(ptp: PtpSession): MediaFolderContext = synchronized(mediaFolderLock) {
        if (mediaFolderContext?.session !== ptp) throw CancellationException("USB media session changed.")
        MediaFolderContext(ptp).also {
            mediaFolderContext = it
            mediaInfo.clear()
            mediaRatingContracts.clear()
            validatedMediaRatingFormats.clear()
        }
    }

    private fun captureMediaFolderContext(ptp: PtpSession): MediaFolderContext = synchronized(mediaFolderLock) {
        mediaFolderContext?.takeIf { it.session === ptp } ?: MediaFolderContext(ptp)
    }

    private fun isCurrentMediaFolderContext(context: MediaFolderContext): Boolean =
        mediaFolderContext?.let { it.session === context.session && it.generation === context.generation } == true

    private suspend fun ensureMediaListingSession(context: MediaFolderContext) {
        currentCoroutineContext().ensureActive()
        synchronized(mediaFolderLock) {
            if (mediaFolderContext?.session !== context.session) throw CancellationException("USB media session changed.")
        }
    }

    private fun publishMediaFolders(context: MediaFolderContext, folders: PtpObservedMediaFolders) =
        synchronized(mediaFolderLock) {
            if (isCurrentMediaFolderContext(context)) mediaFolderContext = context.copy(folders = folders)
        }

    private fun observedMediaFolder(context: MediaFolderContext, info: PtpObjectInfo): CameraMediaFolder? =
        synchronized(mediaFolderLock) {
            if (isCurrentMediaFolderContext(context)) mediaFolderContext?.folders?.folderFor(info) else null
        }

    private fun rememberMediaInfo(context: MediaFolderContext, info: PtpObjectInfo) = synchronized(mediaFolderLock) {
        if (isCurrentMediaFolderContext(context)) mediaInfo[info.handle] = info
    }

    private fun cachedMediaInfo(context: MediaFolderContext, handle: Long): PtpObjectInfo? = synchronized(mediaFolderLock) {
        if (isCurrentMediaFolderContext(context)) mediaInfo[handle] else null
    }

    private fun hasValidatedMediaRating(context: MediaFolderContext, format: Int): Boolean = synchronized(mediaFolderLock) {
        isCurrentMediaFolderContext(context) && format in validatedMediaRatingFormats
    }

    // Linearize media success with close's invalidation. A newer listing in the same
    // session may retire cache ownership without cancelling an otherwise valid operation.
    private suspend fun <T> completeMediaOperation(
        context: MediaFolderContext,
        feature: CameraFeature? = null,
        result: () -> T,
    ): T {
        currentCoroutineContext().ensureActive()
        return synchronized(mediaFolderLock) {
            if (mediaFolderContext?.session !== context.session) throw CancellationException("USB media session changed.")
            result().also { feature?.let(observedFeatures::add) }
        }
    }

    override suspend fun mediaThumbnail(item: CameraMediaItem): CameraMediaThumbnail {
        require(item.isVisualMedia) { "Thumbnails require an unambiguous photo or video item." }
        hostCaptureStore?.takeIf { it.owns(item) }?.let { store ->
            return store.thumbnail(item).also { observedFeatures.add(CameraFeature.MEDIA_THUMBNAIL) }
        }
        requireOperation(PtpOperationCode.GET_THUMB, CameraFeature.MEDIA_THUMBNAIL)
        val handle = item.ptpHandle()
        val ptp = requireSession()
        val context = captureMediaFolderContext(ptp)
        val objectInfo = cachedMediaInfo(context, handle) ?: ptp.objectInfo(handle).also { rememberMediaInfo(context, it) }
        ensureMediaListingSession(context)
        val sourceItem = objectInfo.toMediaItem(folder = observedMediaFolder(context, objectInfo))
        require(sourceItem.id == item.id && sourceItem.name == item.name && sourceItem.isVisualMedia) {
            "Camera changed the media identity or type before reading its thumbnail."
        }
        if (objectInfo.thumbnailSizeBytes <= 0L || objectInfo.thumbnailFormat == 0) {
            throw PtpProtocolException("${item.name} does not advertise an embedded PTP thumbnail.")
        }
        if (objectInfo.thumbnailSizeBytes > MAX_PTP_THUMBNAIL_BYTES) {
            throw PtpProtocolException(
                "${item.name} advertises a ${objectInfo.thumbnailSizeBytes}-byte thumbnail; " +
                    "limit is $MAX_PTP_THUMBNAIL_BYTES bytes."
            )
        }
        val bytes = ptp.objectThumbnail(handle)
        if (bytes.size > MAX_PTP_THUMBNAIL_BYTES) {
            throw PtpProtocolException(
                "${item.name} thumbnail is ${bytes.size} bytes; limit is $MAX_PTP_THUMBNAIL_BYTES bytes."
            )
        }
        return completeMediaOperation(context, CameraFeature.MEDIA_THUMBNAIL) {
            CameraMediaThumbnail(
                item = item.copy(folder = observedMediaFolder(context, objectInfo)),
                bytes = bytes,
                contentType = thumbnailContentType(objectInfo.thumbnailFormat, bytes),
            )
        }
    }

    override suspend fun mediaPreview(item: CameraMediaItem): CameraMediaPreview {
        require(item.isPhotoMedia) { "Display preview requires an unambiguous photo item." }
        hostCaptureStore?.takeIf { it.owns(item) }?.let { store ->
            return store.preview(item).also { observedFeatures.add(CameraFeature.MEDIA_PREVIEW) }
        }
        requireOperation(PtpOperationCode.GET_OBJECT, CameraFeature.MEDIA_PREVIEW)
        val handle = item.ptpHandle()
        val ptp = requireSession()
        val context = captureMediaFolderContext(ptp)
        val objectInfo = cachedMediaInfo(context, handle) ?: ptp.objectInfo(handle).also { rememberMediaInfo(context, it) }
        ensureMediaListingSession(context)
        val mediaItem = objectInfo.toMediaItem(folder = observedMediaFolder(context, objectInfo))
        require(mediaItem.id == item.id && mediaItem.name == item.name) {
            "Camera changed the media identity before reading its preview."
        }
        if (!mediaItem.isPhotoMedia || !mediaItem.previewAvailable) {
            throw PtpProtocolException("${item.name} does not advertise a bounded JPEG or PNG preview object.")
        }
        val output = BoundedByteArrayOutputStream(MAX_PTP_MEDIA_PREVIEW_BYTES)
        ptp.downloadObject(handle, output)
        val bytes = output.toByteArray()
        val contentType = mediaPreviewContentType(objectInfo.objectFormat, bytes)
            ?: throw PtpProtocolException("${item.name} is not a complete JPEG or PNG image.")
        return completeMediaOperation(context, CameraFeature.MEDIA_PREVIEW) {
            CameraMediaPreview(
                item = mediaItem.copy(folder = observedMediaFolder(context, objectInfo)),
                bytes = bytes,
                contentType = contentType,
            )
        }
    }

    override suspend fun openMediaStream(item: CameraMediaItem): CameraMediaStreamSource {
        hostCaptureStore?.takeIf { it.owns(item) }?.let { return it.openStream(item) }
        require(item.isVideoMedia) { "Media streaming is available only for video items." }
        requireOperation(PtpOperationCode.GET_PARTIAL_OBJECT, CameraFeature.MEDIA_DOWNLOAD)
        val handle = item.ptpHandle()
        val ptp = requireSession()
        val context = captureMediaFolderContext(ptp)
        val objectInfo = cachedMediaInfo(context, handle) ?: ptp.objectInfo(handle).also { rememberMediaInfo(context, it) }
        ensureMediaListingSession(context)
        val mediaItem = objectInfo.toMediaItem(folder = observedMediaFolder(context, objectInfo))
        require(mediaItem.id == item.id && mediaItem.name == item.name && mediaItem.isVideoMedia) {
            "Camera changed the media identity or type before playback."
        }
        require(mediaItem.sizeBytes != null && mediaItem.sizeBytes > 0L) {
            "${item.name} does not report a valid video size."
        }
        return completeMediaOperation(context) {
            ChunkedCameraMediaStreamSource(
                item = mediaItem,
                contentType = contentTypeFor(mediaItem.name, mediaItem.kind),
            ) { position, maxBytes ->
                ensureMediaListingSession(context)
                val bytes = ptp.partialObject(handle, position, maxBytes)
                completeMediaOperation(context) { bytes }
            }
        }
    }

    override suspend fun downloadMedia(
        item: CameraMediaItem,
        destination: OutputStream,
        onProgress: (CameraMediaTransferProgress) -> Unit,
    ): CameraMediaDownloadResult {
        hostCaptureStore?.takeIf { it.owns(item) }?.let { store ->
            return store.download(item, destination, onProgress)
                .also { observedFeatures.add(CameraFeature.MEDIA_DOWNLOAD) }
        }
        requireOperation(PtpOperationCode.GET_OBJECT, CameraFeature.MEDIA_DOWNLOAD)
        val handle = item.ptpHandle()
        val ptp = requireSession()
        val context = captureMediaFolderContext(ptp)
        val objectInfo = cachedMediaInfo(context, handle)
        val bytesTransferred = ptp.downloadObject(handle, destination) { transferred, total ->
            onProgress(CameraMediaTransferProgress(transferred, total.takeIf { it > 0L } ?: item.sizeBytes))
        }
        return completeMediaOperation(context, CameraFeature.MEDIA_DOWNLOAD) {
            CameraMediaDownloadResult(
                item = item.copy(folder = objectInfo?.let { observedMediaFolder(context, it) }),
                bytesTransferred = bytesTransferred,
                contentType = contentTypeFor(item.name, item.kind),
            )
        }
    }

    override suspend fun uploadMedia(
        name: String,
        sizeBytes: Long,
        contentType: String?,
        source: InputStream,
        evidence: MediaUploadEvidence,
        onProgress: (CameraMediaTransferProgress) -> Unit,
    ): CameraMediaUploadResult {
        val info = requireDeviceInfo()
        val storages = refreshStorageSnapshot(info)?.getOrThrow().orEmpty()
        if (!supportsMediaUpload(info, storages)) unsupported<Unit>(CameraFeature.MEDIA_UPLOAD)
        val safeName = validatePtpUploadName(name)
        if (sizeBytes !in 1L..MAX_PTP_OBJECT_BYTES) {
            throw PtpProtocolException("USB PTP upload size must be from 1 through $MAX_PTP_OBJECT_BYTES bytes.")
        }
        val objectFormat = ptpUploadFormat(safeName, contentType, info.imageFormats)
        val writable = storages.filter { storage ->
            storage.accessCapability == PTP_STORAGE_READ_WRITE &&
                (storage.freeSpaceBytes == ULong.MAX_VALUE || storage.freeSpaceBytes >= sizeBytes.toULong())
        }
        val currentStorage = canonPropertyState(CanonEosPropertyCode.CURRENT_STORAGE).currentValue
        val target = writable.firstOrNull { it.storageId == currentStorage } ?: writable.firstOrNull()
            ?: throw PtpProtocolException("No writable camera storage has enough free space for $safeName.")
        val ptp = requireSession()
        val context = captureMediaFolderContext(ptp)
        val existingRootItems = ptp.objectHandles(
            storageId = target.storageId,
            associationHandle = PTP_ROOT_OBJECT_HANDLE,
        ).mapNotNull { handle -> runCatching { ptp.objectInfo(handle) }.getOrNull() }
        if (existingRootItems.any { it.filename.equals(safeName, ignoreCase = true) }) {
            throw PtpProtocolException("A camera-root object named $safeName already exists.")
        }

        val outgoing = PtpObjectInfo(
            handle = 0L,
            storageId = target.storageId,
            objectFormat = objectFormat,
            protectionStatus = PtpProtectionStatus.NONE,
            sizeBytes = sizeBytes,
            thumbnailFormat = 0,
            thumbnailSizeBytes = 0,
            thumbnailWidth = 0,
            thumbnailHeight = 0,
            imageWidth = 0,
            imageHeight = 0,
            imageBitDepth = 0,
            parentObject = PTP_ROOT_OBJECT_HANDLE,
            associationType = 0,
            associationDescription = 0,
            sequenceNumber = 0,
            filename = safeName,
            captureDate = "",
            modificationDate = "",
            keywords = "",
        )
        var dispatchStarted = false
        val sent = try {
            ptp.uploadObject(
                storageId = target.storageId,
                parentObject = PTP_ROOT_OBJECT_HANDLE,
                objectInfo = outgoing,
                source = source,
                beforeDispatch = { evidence.beforeDispatch(); dispatchStarted = true },
            ) { transferred, total ->
                onProgress(CameraMediaTransferProgress(transferred, total))
            }
        } catch (exception: CancellationException) {
            if (dispatchStarted) abortUploadSession(ptp)
            throw exception
        } catch (exception: Exception) {
            if (!dispatchStarted) throw exception
            abortUploadSession(ptp)
            throw PtpProtocolException(
                "USB PTP upload failed after SendObjectInfo; reconnect the camera before another command.",
                exception,
            )
        }
        val readback = withContext(NonCancellable) { ptp.objectInfo(sent.objectHandle) }
        if (
            readback.storageId != sent.storageId ||
            readback.parentObject != sent.parentObject ||
            readback.objectFormat != objectFormat ||
            readback.sizeBytes != sizeBytes ||
            !readback.filename.equals(safeName, ignoreCase = false)
        ) {
            throw PtpProtocolException(
                "Camera accepted $safeName but ObjectInfo readback did not match the uploaded object."
            )
        }
        rememberMediaInfo(context, readback)
        val item = readback.toMediaItem(
            streamAvailable = requireDeviceInfo().supports(PtpOperationCode.GET_PARTIAL_OBJECT),
            folder = observedMediaFolder(context, readback),
        )
        observedFeatures.addAll(setOf(CameraFeature.MEDIA_UPLOAD, CameraFeature.MEDIA_BROWSER))
        val result = CameraMediaUploadResult(item = item, bytesTransferred = sizeBytes).also(evidence.onConfirmed)
        // A later storage refresh cannot erase this operation's verified handle/readback.
        withContext(NonCancellable) {
            try { refreshStorageSnapshot(info) } catch (_: Exception) { /* Optional freshness only. */ }
        }
        return result
    }

    private suspend fun abortUploadSession(ptp: PtpSession) {
        ptp.abort()
        if (session === ptp) session = null
        close()
    }

    override suspend fun mediaInfo(item: CameraMediaItem): CameraMediaItem {
        hostCaptureStore?.takeIf { it.owns(item) }?.let { return item }
        requireMediaBrowser()
        val handle = item.ptpHandle()
        val ptp = requireSession()
        val context = captureMediaFolderContext(ptp)
        val objectInfo = ptp.objectInfo(handle).also { rememberMediaInfo(context, it) }
        ensureMediaListingSession(context)
        val rating = if (supportsMtpObjectProperties(requireDeviceInfo())) readMtpMediaRating(objectInfo, context) else null
        return completeMediaOperation(context) {
            objectInfo.toMediaItem(
                rating = rating?.stars,
                ratingWritable = rating != null,
                streamAvailable = item.streamAvailable,
                folder = observedMediaFolder(context, objectInfo),
                deleteWritable = false.takeIf { storageSnapshot.any { storage -> storage.storageId == objectInfo.storageId && storage.accessCapability == 1 } },
            )
        }
    }

    override suspend fun setMediaProtection(item: CameraMediaItem, enabled: Boolean): CameraMediaItem {
        if (hostCaptureStore?.owns(item) == true) unsupported<Unit>(CameraFeature.MEDIA_PROTECT)
        requireMediaBrowser()
        requireOperation(PtpOperationCode.SET_OBJECT_PROTECTION, CameraFeature.MEDIA_PROTECT)
        val handle = item.ptpHandle()
        val ptp = requireSession()
        val context = captureMediaFolderContext(ptp)
        ptp.setObjectProtection(handle, enabled)
        ensureMediaListingSession(context)

        var latest = item
        repeat(PTP_OBJECT_PROTECTION_READBACK_ATTEMPTS) { attempt ->
            ensureMediaListingSession(context)
            val refreshed = ptp.objectInfo(handle).also { rememberMediaInfo(context, it) }
            ensureMediaListingSession(context)
            latest = refreshed.toMediaItem(
                rating = item.rating,
                ratingWritable = hasValidatedMediaRating(context, refreshed.objectFormat),
                streamAvailable = item.streamAvailable,
                folder = observedMediaFolder(context, refreshed),
            )
            if (latest.protected == enabled) {
                return completeMediaOperation(context, CameraFeature.MEDIA_PROTECT) { latest }
            }
            if (attempt < PTP_OBJECT_PROTECTION_READBACK_ATTEMPTS - 1) {
                delay(PTP_OBJECT_PROTECTION_READBACK_DELAY_MILLIS)
            }
        }
        throw PtpProtocolException(
            "Camera accepted SetObjectProtection for ${item.name} but did not report " +
                "ProtectionStatus=${if (enabled) PtpProtectionStatus.READ_ONLY else PtpProtectionStatus.NONE}.",
        )
    }

    override suspend fun setMediaRating(item: CameraMediaItem, rating: Int): CameraMediaItem {
        require(rating in 0..5) { "Media rating must be from 0 through 5." }
        if (hostCaptureStore?.owns(item) == true) unsupported<Unit>(CameraFeature.MEDIA_RATING)
        requireMediaBrowser()
        val info = requireDeviceInfo()
        if (!supportsMtpObjectProperties(info)) unsupported<Unit>(CameraFeature.MEDIA_RATING)

        val handle = item.ptpHandle()
        val ptp = requireSession()
        val context = captureMediaFolderContext(ptp)
        val objectInfo = ptp.objectInfo(handle).also { rememberMediaInfo(context, it) }
        ensureMediaListingSession(context)
        val contract = resolveMtpRatingContract(objectInfo.objectFormat, context)
            ?: throw UnsupportedOperationException(
                "${item.name} does not advertise a writable standard MTP Rating property for " +
                    "format ${objectInfo.objectFormat.ptpHexCode()}."
            )
        val requested = contract.wireValue(rating)
        ptp.setObjectPropertyValue(
            handle = handle,
            propertyCode = MtpObjectPropertyCode.RATING,
            dataType = contract.dataType,
            value = requested,
        )

        var lastReadback: PtpPropertyValue? = null
        repeat(MTP_RATING_READBACK_ATTEMPTS) { attempt ->
            ensureMediaListingSession(context)
            lastReadback = ptp.objectPropertyValue(
                handle = handle,
                propertyCode = MtpObjectPropertyCode.RATING,
                dataType = contract.dataType,
            )
            ensureMediaListingSession(context)
            if (lastReadback == requested) {
                return completeMediaOperation(context, CameraFeature.MEDIA_RATING) {
                    if (isCurrentMediaFolderContext(context)) validatedMediaRatingFormats += objectInfo.objectFormat
                    objectInfo.toMediaItem(
                        rating = rating,
                        ratingWritable = true,
                        streamAvailable = item.streamAvailable,
                        folder = observedMediaFolder(context, objectInfo),
                        deleteWritable = false.takeIf { storageSnapshot.any { storage -> storage.storageId == objectInfo.storageId && storage.accessCapability == 1 } },
                    )
                }
            }
            if (attempt < MTP_RATING_READBACK_ATTEMPTS - 1) delay(MTP_RATING_READBACK_DELAY_MILLIS)
        }
        throw PtpProtocolException(
            "Camera accepted MTP Rating=${requested.value} for ${item.name} but exact same-handle readback " +
                "was ${lastReadback ?: "missing"}."
        )
    }

    override suspend fun deleteMedia(item: CameraMediaItem) = deleteMedia(item, MediaDeleteEvidence())

    override suspend fun deleteMedia(item: CameraMediaItem, evidence: MediaDeleteEvidence) {
        check(item.protected != true && item.deleteWritable != false) { "This media item cannot be deleted." }
        hostCaptureStore?.takeIf { it.owns(item) }?.let { store ->
            store.delete(item, evidence)
            observedFeatures.add(CameraFeature.MEDIA_DELETE)
            return
        }
        val handle = mediaDeletePtpHandle(item.id)
        requireOperation(PtpOperationCode.DELETE_OBJECT, CameraFeature.MEDIA_DELETE)
        val ptp = requireSession()
        val context = captureMediaFolderContext(ptp)
        val guarded = evidence.copy(beforeDispatch = {
            synchronized(mediaFolderLock) {
                if (mediaFolderContext?.session !== context.session) throw CancellationException("USB media session changed.")
            }
            val known = cachedMediaInfo(context, handle)
            check(known?.protectionStatus != PtpProtectionStatus.READ_ONLY) { "Known protected media cannot be deleted." }
            check(storageSnapshot.none { it.storageId == known?.storageId && it.accessCapability == 1 }) {
                "Known read-only storage does not permit deletion."
            }
            evidence.beforeDispatch()
        })
        ptp.deleteObject(handle, evidence = guarded)
        observedFeatures.add(CameraFeature.MEDIA_DELETE)
    }

    override suspend fun startLiveView(request: LiveViewRequest) {
        if (!CanonEosPtp.supportsLiveView(requireDeviceInfo())) unsupported<Unit>(CameraFeature.LIVE_VIEW)
        if (canonLiveViewActive) return
        canonLiveViewGeometry = null
        ensureCanonRemoteMode()
        val ptp = requireSession()
        ptp.executeDataOutOperation(
            operationCode = CanonEosOperationCode.SET_DEVICE_PROP_VALUE_EX,
            payload = CanonEosPtp.uint16PropertyPayload(CanonEosPropertyCode.EVF_MODE, 1),
        )
        try {
            ptp.executeDataOutOperation(
                operationCode = CanonEosOperationCode.SET_DEVICE_PROP_VALUE_EX,
                payload = CanonEosPtp.uint32PropertyPayload(CanonEosPropertyCode.EVF_OUTPUT_DEVICE, 2L),
            )
            canonLiveViewActive = true
            drainCanonEvents()
            observedFeatures.add(CameraFeature.LIVE_VIEW)
        } catch (exception: Exception) {
            runCatching {
                ptp.executeDataOutOperation(
                    operationCode = CanonEosOperationCode.SET_DEVICE_PROP_VALUE_EX,
                    payload = CanonEosPtp.uint32PropertyPayload(CanonEosPropertyCode.EVF_OUTPUT_DEVICE, 0L),
                )
            }
            throw exception
        }
    }

    override suspend fun stopLiveView() {
        if (!canonLiveViewActive) return
        try {
            requireSession().executeDataOutOperation(
                operationCode = CanonEosOperationCode.SET_DEVICE_PROP_VALUE_EX,
                payload = CanonEosPtp.uint32PropertyPayload(CanonEosPropertyCode.EVF_OUTPUT_DEVICE, 0L),
            )
        } finally {
            canonLiveViewActive = false
            canonLiveViewGeometry = null
        }
    }

    override suspend fun startRecording(): CameraStatus = setCanonMovieRecording(recording = true)

    override suspend fun stopRecording(): CameraStatus = setCanonMovieRecording(recording = false)

    override suspend fun tapFocus(x: Double, y: Double): FocusResult {
        val info = requireDeviceInfo()
        if (!CanonEosPtp.supportsTouchAutofocus(info)) unsupported<Unit>(CameraFeature.TAP_FOCUS)
        val (cameraX, cameraY) = canonLiveViewCoordinates(x, y, action = "Touch AF")

        ensureCanonRemoteMode()
        requireSession().executeOperation(
            CanonEosOperationCode.TOUCH_AF_POSITION,
            listOf(CANON_TOUCH_AF_MODE, cameraX, cameraY),
        )
        autofocus()
        observedFeatures.add(CameraFeature.TAP_FOCUS)
        return FocusResult(ok = true, x = x, y = y)
    }

    override suspend fun clickWhiteBalance(x: Double, y: Double): CameraStatus {
        val info = requireDeviceInfo()
        if (!CanonEosPtp.supportsClickWhiteBalance(info)) {
            unsupported<Unit>(CameraFeature.CLICK_WHITE_BALANCE)
        }
        val (cameraX, cameraY) = canonLiveViewCoordinates(x, y, action = "Click WB")

        ensureCanonRemoteMode()
        requireSession().executeOperation(
            CanonEosOperationCode.CLICK_WHITE_BALANCE,
            listOf(cameraX, cameraY),
        )
        observedFeatures.add(CameraFeature.CLICK_WHITE_BALANCE)
        return status()
    }

    override fun liveViewFrameUrl(cacheKey: Long, request: LiveViewRequest): String =
        throw UnsupportedOperationException("USB PTP Live View frames are returned as in-memory JPEG data.")

    override suspend fun liveViewFrame(cacheKey: Long, request: LiveViewRequest): LiveViewFrame {
        if (!canonLiveViewActive) throw PtpProtocolException("Canon EOS USB Live View is not running.")
        val payload = readCanonViewfinderData()
        val data = CanonEosPtp.liveViewData(payload)
        data.geometry?.let { canonLiveViewGeometry = it }
        return LiveViewFrame(
            bytes = data.jpeg,
            contentType = "image/jpeg",
            sourceUrl = "ptp-usb://canon-eos/viewfinder?frame=$cacheKey",
        ).also {
            observedFeatures.add(CameraFeature.LIVE_VIEW)
            observedFeatures.add(CameraFeature.LIVE_VIEW_JPEG_POLLING)
        }
    }

    private suspend fun ensureCanonRemoteMode() {
        if (canonRemotePrepared) return
        canonEventMutex.withLock { ensureCanonRemoteModeLocked() }
    }

    private suspend fun canonLiveViewCoordinates(
        x: Double,
        y: Double,
        action: String,
    ): Pair<Long, Long> {
        if (!canonLiveViewActive) {
            throw PtpProtocolException("Canon EOS USB $action requires an active Live View session.")
        }
        if (!x.isFinite() || !y.isFinite() || x !in 0.0..1.0 || y !in 0.0..1.0) {
            throw PtpProtocolException(
                "Canon EOS USB $action coordinates must be normalized to 0.0..1.0."
            )
        }

        val geometry = canonLiveViewGeometry ?: CanonEosPtp.liveViewData(readCanonViewfinderData())
            .geometry
            ?.also { canonLiveViewGeometry = it }
            ?: throw PtpProtocolException(
                "Canon EOS USB $action requires sensor geometry from Live View block 0x0E."
            )
        return (x * geometry.width.toDouble()).toLong() to
            (y * geometry.height.toDouble()).toLong()
    }

    private suspend fun ensureCanonRemoteModeLocked() {
        if (canonRemotePrepared) return
        val info = requireDeviceInfo()
        if (!CanonEosPtp.supportsRemotePreparation(info)) {
            throw PtpProtocolException("Camera does not advertise the Canon EOS remote/event mode sequence.")
        }
        val ptp = requireSession()
        ptp.executeOperation(CanonEosOperationCode.SET_REMOTE_MODE, listOf(1L))
        try {
            ptp.executeOperation(CanonEosOperationCode.SET_EVENT_MODE, listOf(1L))
            drainCanonEventsLocked()
            canonRemotePrepared = true
        } catch (exception: Exception) {
            runCatching { ptp.executeOperation(CanonEosOperationCode.SET_REMOTE_MODE, listOf(0L)) }
            throw exception
        }
    }

    private suspend fun drainCanonEvents(): ByteArray = canonEventMutex.withLock { drainCanonEventsLocked() }

    private suspend fun drainCanonEventsLocked(): ByteArray =
        requireSession().executeDataInOperation(CanonEosOperationCode.GET_EVENT).also(::applyCanonPropertyUpdates)

    private suspend fun refreshCanonPropertyState(info: PtpDeviceInfo) {
        if (!CanonEosPtp.supportsRemotePreparation(info)) return
        if (!canonRemotePrepared) {
            try {
                ensureCanonRemoteMode()
            } catch (exception: Exception) {
                canonPropertyError = exception.message ?: exception.javaClass.simpleName
                return
            }
        }

        try {
            if (!canonPropertyDiscoveryAttempted) {
                canonPropertyDiscoveryAttempted = true
                for (attempt in 1 until CANON_PROPERTY_DISCOVERY_ATTEMPTS) {
                    if (hasCanonPropertyDiscoveryEvidence()) break
                    delay(CANON_PROPERTY_DISCOVERY_RETRY_MILLIS)
                    drainCanonEvents()
                }
            } else {
                drainCanonEvents()
            }
            canonPropertyError = if (hasCanonPropertyDiscoveryEvidence()) {
                null
            } else {
                "Canon EOS remote mode returned no supported property events."
            }
            if (!canonTextPropertyDiscoveryAttempted && CanonEosPtp.supportsTextPropertyRead(info)) {
                discoverCanonTextProperties(info)
            }
        } catch (exception: Exception) {
            canonPropertyError = exception.message ?: exception.javaClass.simpleName
        }
    }

    private suspend fun discoverCanonTextProperties(info: PtpDeviceInfo) {
        canonTextPropertyDiscoveryAttempted = true
        canonEventMutex.withLock {
            val propertyCodes = buildList {
                add(CanonEosPropertyCode.LENS_NAME)
                if (CanonEosPtp.supportsTextMetadata(info)) {
                    addAll(CanonEosPtp.textSettingSpecs.map(CanonEosTextSettingSpec::propertyCode))
                }
            }
            propertyCodes.forEach { propertyCode ->
                if (canonPropertyState(propertyCode).currentText != null) return@forEach
                val requested = runCatching {
                    requireSession().executeOperation(
                        CanonEosOperationCode.REQUEST_DEVICE_PROP_VALUE,
                        listOf(propertyCode.toLong()),
                    )
                }.isSuccess
                if (!requested) return@forEach
                withTimeoutOrNull(CANON_TEXT_METADATA_DISCOVERY_TIMEOUT_MILLIS) {
                    while (canonPropertyState(propertyCode).currentText == null) {
                        drainCanonEventsLocked()
                        delay(CANON_PROPERTY_DISCOVERY_RETRY_MILLIS)
                    }
                }
            }
        }
    }

    private fun applyCanonPropertyUpdates(payload: ByteArray) {
        val unknownEvidence = CanonEosPtp.unknownPropertyEvidence(payload)
        synchronized(canonUnknownPropertyEvents) {
            unknownEvidence.events.forEach { event ->
                val key = event.propertyCode to event.eventCode
                if (key in canonUnknownPropertyEvents || canonUnknownPropertyEvents.size < MAX_CANON_UNKNOWN_PROPERTIES) {
                    canonUnknownPropertyEvents[key] = event
                } else {
                    canonUnknownPropertyEventsTruncated = true
                }
            }
            canonUnknownPropertyEventsTruncated =
                canonUnknownPropertyEventsTruncated || unknownEvidence.truncated
        }
        val updates = CanonEosPtp.propertyUpdates(payload)
        if (updates.isEmpty()) return
        synchronized(canonProperties) {
            updates.forEach { update ->
                if (
                    update.propertyCode == CanonEosPropertyCode.CAPTURE_DESTINATION &&
                    update.currentValue != null &&
                    selectedCaptureDestination != null &&
                    update.currentValue != selectedCaptureDestination
                ) {
                    selectedCaptureDestination = null
                }
                val previous = canonProperties[update.propertyCode] ?: CanonEosPropertyState()
                canonProperties[update.propertyCode] = previous.copy(
                    currentValue = update.currentValue ?: previous.currentValue,
                    currentText = update.currentText ?: previous.currentText,
                    availableValues = update.availableValues ?: previous.availableValues,
                )
            }
        }
    }

    private fun hasCanonCorePropertyOptions(): Boolean = synchronized(canonProperties) {
        canonProperties.values.any { it.availableValues.isNotEmpty() }
    }

    private fun hasCanonPropertyDiscoveryEvidence(): Boolean =
        hasCanonCorePropertyOptions() ||
            canonPropertyState(CanonEosPropertyCode.FIXED_MOVIE).currentValue in 0L..1L

    private suspend fun awaitCanonCapturedObjectLocked(hostTransferPrepared: Boolean) {
        var deadline = System.currentTimeMillis() + CANON_CAPTURE_EVENT_TIMEOUT_MILLIS
        var hostTransferCount = 0
        var hostTransferQuietAt = Long.MAX_VALUE
        do {
            val payload = drainCanonEventsLocked()
            val transfers = CanonEosPtp.objectTransferRequests(payload)
            if (transfers.isNotEmpty()) {
                if (!hostTransferPrepared) {
                    throw PtpProtocolException(
                        "Canon EOS requested a host object transfer without the required advertised transfer operations."
                    )
                }
                transfers.forEach { transfer -> downloadCanonHostCapture(transfer) }
                hostTransferCount += transfers.size
                hostTransferQuietAt = System.currentTimeMillis() + CANON_HOST_TRANSFER_QUIET_MILLIS
                deadline = maxOf(deadline, hostTransferQuietAt)
            }
            if (CanonEosPtp.containsCardCapturedObjectEvent(payload)) return
            if (hostTransferCount > 0 && System.currentTimeMillis() >= hostTransferQuietAt) return
            delay(CANON_EVENT_POLL_INTERVAL_MILLIS)
        } while (System.currentTimeMillis() < deadline)
        throw PtpProtocolException(
            "Canon EOS shutter commands completed, but the camera did not report a captured object " +
                "within ${CANON_CAPTURE_EVENT_TIMEOUT_MILLIS / 1_000} seconds."
        )
    }

    private suspend fun handleExternalCanonTransfersLocked(payload: ByteArray) {
        val transfers = CanonEosPtp.objectTransferRequests(payload)
        if (transfers.isEmpty()) return
        val info = requireDeviceInfo()
        if (!supportsCanonHostCaptureTarget(info) || hostCaptureStore == null) {
            throw PtpProtocolException(
                "Canon EOS requested a host object transfer outside an app capture, but the verified host-transfer path is unavailable."
            )
        }
        if (!prepareCanonHostCapacity(info)) {
            throw PtpProtocolException("Canon EOS host capacity could not be prepared for an external camera capture.")
        }
        transfers.forEach { downloadCanonHostCapture(it) }
    }

    private fun canonEventChangeKeys(payload: ByteArray): Set<String> = buildSet {
        val eventCodes = CanonEosPtp.eventCodes(payload)
        val updates = CanonEosPtp.propertyUpdates(payload)
        if (
            CanonEosEventCode.PROPERTY_VALUE_CHANGED in eventCodes ||
            CanonEosEventCode.AVAILABLE_LIST_CHANGED in eventCodes
        ) {
            add("shootingsettings")
        }
        if (updates.any { it.propertyCode == CanonEosPropertyCode.EVF_RECORD_STATUS }) add("recording")
        if (
            updates.any {
                it.propertyCode == CanonEosPropertyCode.AVAILABLE_SHOTS ||
                    it.propertyCode == CanonEosPropertyCode.CAPTURE_DESTINATION ||
                    it.propertyCode == CanonEosPropertyCode.CURRENT_STORAGE
            }
        ) {
            add("storage")
        }
        if (CanonEosPtp.containsCapturedObjectEvent(payload)) add("contents")
    }

    private suspend fun downloadCanonHostCapture(request: CanonEosObjectTransferRequest) {
        if (request.handle == 0L || request.sizeBytes <= 0L || request.sizeBytes > UINT32_MAX) {
            throw PtpProtocolException(
                "Canon EOS host transfer advertised invalid handle/size " +
                    "0x${request.handle.toString(16)}/${request.sizeBytes}."
            )
        }
        val store = hostCaptureStore
            ?: throw PtpProtocolException("Android host-capture storage is unavailable.")
        val ptp = requireSession()
        val filename = request.filename ?: synthesizedCaptureFilename(request.objectFormat)
        val item = store.save(
            filename = filename,
            kind = mediaKind(filename, request.objectFormat),
            expectedSizeBytes = request.sizeBytes,
        ) { output ->
            var offset = 0L
            while (offset < request.sizeBytes) {
                val requested = minOf(CANON_HOST_TRANSFER_CHUNK_BYTES.toLong(), request.sizeBytes - offset).toInt()
                val chunk = ptp.partialObject(request.handle, offset, requested)
                if (chunk.size > requested || offset + chunk.size > request.sizeBytes) {
                    throw PtpProtocolException(
                        "Canon EOS host transfer returned ${chunk.size} bytes at offset $offset; " +
                            "$requested were requested."
                    )
                }
                output.write(chunk)
                offset += chunk.size
            }
            offset
        }
        try {
            ptp.executeOperation(CanonEosOperationCode.TRANSFER_COMPLETE, listOf(request.handle))
        } catch (exception: Exception) {
            runCatching { store.delete(item) }
            throw exception
        }
        observedFeatures.add(CameraFeature.MEDIA_BROWSER)
        observedFeatures.add(CameraFeature.MEDIA_DOWNLOAD)
    }

    private suspend fun prepareCanonCaptureDestination(): Boolean {
        val state = canonPropertyState(CanonEosPropertyCode.CAPTURE_DESTINATION)
        val intent = shootingCaptureDestinationIntent
        if (intent != null && state.currentValue != intent) {
            val target = if (intent == CanonEosPtp.CAPTURE_DESTINATION_HOST) "phone" else "memory-card"
            throw PtpProtocolException("Canon EOS has not confirmed the explicitly selected $target capture destination.")
        }
        if (state.currentValue != CanonEosPtp.CAPTURE_DESTINATION_HOST) return false
        val info = requireDeviceInfo()
        val hostTransferReady = supportsCanonHostCaptureTarget(info) &&
            prepareCanonHostCapacity(info)
        if (hostTransferReady) return true
        if (selectedCaptureDestination == CanonEosPtp.CAPTURE_DESTINATION_HOST ||
            shootingCaptureDestinationIntent == CanonEosPtp.CAPTURE_DESTINATION_HOST) {
            throw PtpProtocolException(
                "Canon EOS cannot prepare the explicitly selected phone capture destination."
            )
        }
        ensureCanonCaptureDestinationOnCard()
        return false
    }

    private suspend fun prepareCanonHostCapacity(info: PtpDeviceInfo): Boolean {
        val availableShots = CanonEosPtp.availableShots(
            canonPropertyState(CanonEosPropertyCode.AVAILABLE_SHOTS).currentValue,
        )
        if (availableShots != null && availableShots >= CANON_HOST_MIN_AVAILABLE_SHOTS) return true
        if (!info.supports(CanonEosOperationCode.PC_HDD_CAPACITY)) return false
        return try {
            requireSession().executeOperation(
                CanonEosOperationCode.PC_HDD_CAPACITY,
                listOf(CANON_HOST_CAPACITY_CLUSTERS, CANON_HOST_CAPACITY_CLUSTER_BYTES, 1L),
            )
            true
        } catch (exception: PtpResponseException) {
            exception.responseCode == PtpResponseCode.DEVICE_BUSY
        }
    }

    private suspend fun ensureCanonCaptureDestinationOnCard() {
        val state = canonPropertyState(CanonEosPropertyCode.CAPTURE_DESTINATION)
        if (state.currentValue != CanonEosPtp.CAPTURE_DESTINATION_HOST) return

        val cardTarget = CanonEosPtp.captureDestinationCardValue(state.availableValues)
            ?: throw PtpProtocolException(
                "Canon EOS is targeting host RAM but did not advertise a memory-card capture destination."
            )
        requireSession().executeDataOutOperation(
            operationCode = CanonEosOperationCode.SET_DEVICE_PROP_VALUE_EX,
            payload = CanonEosPtp.uint32PropertyPayload(
                CanonEosPropertyCode.CAPTURE_DESTINATION,
                cardTarget,
            ),
        )
        synchronized(canonProperties) {
            canonProperties[CanonEosPropertyCode.CAPTURE_DESTINATION] = state.copy(currentValue = cardTarget)
        }
        selectedCaptureDestination = null
    }

    private suspend fun setCanonCaptureTarget(info: PtpDeviceInfo, label: String, evidence: ShootingSettingEvidence? = null) {
        val control = captureTargetControl(info)
            ?: unsupported<CameraSettingControl>(CameraFeature.ADVANCED_SETTINGS)
        if (label !in control.values) {
            throw PtpProtocolException("Value '$label' is not an available Android USB capture target.")
        }
        val state = canonPropertyState(CanonEosPropertyCode.CAPTURE_DESTINATION)
        val target = when (label) {
            USB_CAPTURE_TARGET_PHONE -> CanonEosPtp.CAPTURE_DESTINATION_HOST
            USB_CAPTURE_TARGET_CARD -> CanonEosPtp.captureDestinationCardValue(state.availableValues)
                ?: throw PtpProtocolException("Canon EOS did not advertise a memory-card capture destination.")
            else -> throw PtpProtocolException("Value '$label' is not an available Android USB capture target.")
        }
        ensureCanonRemoteMode()
        evidence?.beforeDispatch()
        // Record operator intent before dispatch; cancellation or a lost response must not permit card fallback.
        if (evidence != null) shootingCaptureDestinationIntent = target
        requireSession().executeDataOutOperation(
            operationCode = CanonEosOperationCode.SET_DEVICE_PROP_VALUE_EX,
            payload = CanonEosPtp.uint32PropertyPayload(CanonEosPropertyCode.CAPTURE_DESTINATION, target),
        )
        evidence?.responseReceived()
        if (evidence != null) return
        synchronized(canonProperties) {
            canonProperties[CanonEosPropertyCode.CAPTURE_DESTINATION] = state.copy(currentValue = target)
        }
        selectedCaptureDestination = target
        shootingCaptureDestinationIntent = null
    }

    override suspend fun recordingObservation(): RecordingObservation? = recordingIoScope {
        val owner = requireSession()
        val info = requireDeviceInfo()
        if (!canonRemotePrepared || !info.supports(CanonEosOperationCode.REQUEST_DEVICE_PROP_VALUE)) return@recordingIoScope null
        canonEventMutex.withLock { readCanonRecordingObservationLocked(owner) }
    }

    /** Existing advertised selected-property reader: drain, request exact EVF status, then match its event. */
    private suspend fun readCanonRecordingObservationLocked(owner: PtpSession): RecordingObservation? {
        if (!canonRemotePrepared || !requireDeviceInfo().supports(CanonEosOperationCode.REQUEST_DEVICE_PROP_VALUE)) return null
        check(session === owner)
        currentCoroutineContext().ensureActive()
        val prior = owner.executeDataInOperation(CanonEosOperationCode.GET_EVENT)
        check(session === owner)
        applyCanonPropertyUpdates(prior) // Queued events update display only, never lifecycle evidence.
        owner.executeOperation(CanonEosOperationCode.REQUEST_DEVICE_PROP_VALUE,
            listOf(CanonEosPropertyCode.EVF_RECORD_STATUS.toLong()))
        repeat(10) {
            currentCoroutineContext().ensureActive()
            check(session === owner)
            val payload = owner.executeDataInOperation(CanonEosOperationCode.GET_EVENT)
            check(session === owner)
            applyCanonPropertyUpdates(payload)
            val values = CanonEosPtp.propertyUpdates(payload).filter {
                it.propertyCode == CanonEosPropertyCode.EVF_RECORD_STATUS && it.currentValue != null
            }.mapNotNull { it.currentValue }.distinct()
            if (values.isNotEmpty()) {
                check(values.size == 1) { "Conflicting USB recording values." }
                val value = requireNotNull(CanonEosPtp.movieRecording(values.single())) { "Unknown USB recording value." }
                return RecordingObservation(value, recordingSequence.incrementAndGet(), RecordingObservationSource.USB_EVENT)
                    .also { recordingEventObservation = it; recordingStopOwned = value; if (value) recordingStopAuthorized = true }
            }
            delay(CANON_EVENT_POLL_INTERVAL_MILLIS)
        }
        return null
    }

    private suspend fun setCanonMovieRecording(recording: Boolean): CameraStatus = recordingIoScope {
        val command = if (recording) RecordingCommand.START else RecordingCommand.STOP
        val evidence = currentCoroutineContext()[RecordingRequestEvidence] ?: RecordingRequestEvidence(command)
        val owner = requireSession()
        evidence.observationFloor = recordingSequence.get()
        val info = requireDeviceInfo()
        refreshCanonPropertyState(info)
        val state = canonPropertyState(CanonEosPropertyCode.EVF_RECORD_STATUS)
        if (!CanonEosPtp.supportsMovieRecording(info, state.availableValues) && (recording || !recordingStopAuthorized)) {
            unsupported<Unit>(CameraFeature.VIDEO_RECORDING)
        }
        val target = if (recording) CanonEosPtp.MOVIE_RECORD_TARGET_CARD else CanonEosPtp.MOVIE_RECORD_TARGET_NONE
        ensureCanonRemoteMode()
        canonEventMutex.withLock {
            check(session === owner)
            // A cached target is insufficient: only a supported explicit read can authorize the no-op.
            val before = if (state.currentValue == target) {
                try { readCanonRecordingObservationLocked(owner) }
                catch (failure: CancellationException) { throw failure }
                catch (_: Exception) { null }
            } else null
            if (before?.recording == recording) {
                recordingStopAuthorized = true // This validated no-op also retains the same-session Stop route.
                evidence.noOp()
                evidence.observe(before)
                if (!recording) recordingStopOwned = false
            } else {
                drainCanonEventsLocked()
                evidence.observationFloor = recordingSequence.get()
                check(session === owner)
                currentCoroutineContext().ensureActive()
                val priorStopOwned = recordingStopOwned
                evidence.beginRequest()
                recordingStopAuthorized = true
                recordingStopOwned = true
                try {
                    owner.executeDataOutOperation(CanonEosOperationCode.SET_DEVICE_PROP_VALUE_EX,
                        CanonEosPtp.uint16PropertyPayload(CanonEosPropertyCode.EVF_RECORD_STATUS, target.toInt()))
                } catch (failure: PtpResponseException) {
                    evidence.rejected = true
                    recordingStopOwned = priorStopOwned
                    throw failure
                }
                evidence.acknowledge()
                if (!recording) recordingStopOwned = false
                val observed = try { readCanonRecordingObservationLocked(owner) }
                catch (failure: CancellationException) { throw failure }
                catch (failure: Exception) { throw RecordingStatusReadbackException(command, failure) }
                evidence.observe(observed)
                if (observed == null) throw RecordingStatusReadbackException(command,
                    PtpProtocolException("Canon EOS accepted the movie-record command; fresh EVF recording status is unavailable."))
            }
        }
        observedFeatures.add(CameraFeature.VIDEO_RECORDING)
        try { status().also { evidence.observe(it.recordingObservation) } }
        catch (failure: CancellationException) { throw failure }
        catch (failure: Exception) { throw RecordingStatusReadbackException(command, failure) }
    }

    private suspend fun setCanonMovieMode(info: PtpDeviceInfo, label: String, evidence: ShootingSettingEvidence? = null): Boolean {
        val control = movieModeControl(info)
            ?: unsupported<CameraSettingControl>(CameraFeature.ADVANCED_SETTINGS)
        if (label !in control.values) {
            throw PtpProtocolException("Value '$label' is not an available Canon EOS movie mode.")
        }
        val target = if (label == USB_MOVIE_MODE_ON) 1L else 0L
        val state = canonPropertyState(CanonEosPropertyCode.FIXED_MOVIE)
        if (state.currentValue == target) return false

        ensureCanonRemoteMode()
        var lastReadback: Long? = null
        val verified = canonEventMutex.withLock {
            drainCanonEventsLocked()
            evidence?.beforeDispatch()
            requireSession().executeOperation(
                operationCode = if (target == 1L) {
                    CanonEosOperationCode.MOVIE_SELECT_SWITCH_ON
                } else {
                    CanonEosOperationCode.MOVIE_SELECT_SWITCH_OFF
                },
                parameters = emptyList(),
            )
            evidence?.responseReceived()
            if (evidence != null) return true
            withTimeoutOrNull(CANON_MOVIE_MODE_VERIFY_TIMEOUT_MILLIS) {
                while (true) {
                    val payload = drainCanonEventsLocked()
                    CanonEosPtp.propertyUpdates(payload)
                        .lastOrNull {
                            it.propertyCode == CanonEosPropertyCode.FIXED_MOVIE && it.currentValue != null
                        }
                        ?.currentValue
                        ?.let { readback ->
                            lastReadback = readback
                            if (readback == target) return@withTimeoutOrNull readback
                        }
                    delay(CANON_EVENT_POLL_INTERVAL_MILLIS)
                }
            }
        }
        if (verified == null) {
            throw PtpProtocolException(
                "Canon EOS accepted the movie-mode command but did not report FixedMovie=${target} " +
                    "within ${CANON_MOVIE_MODE_VERIFY_TIMEOUT_MILLIS / 1_000} seconds " +
                    "(last=${lastReadback ?: "none"})."
            )
        }
        return true
    }

    private suspend fun setCanonTextMetadata(
        info: PtpDeviceInfo,
        spec: CanonEosTextSettingSpec,
        value: String,
        evidence: ShootingSettingEvidence? = null,
    ) {
        if (!CanonEosPtp.supportsTextMetadata(info)) unsupported<Unit>(CameraFeature.ADVANCED_SETTINGS)
        if (!CanonEosPtp.validTextMetadata(value)) {
            throw PtpProtocolException(
                "Canon EOS ${spec.fallbackLabel} must contain at most " +
                    "${CanonEosPtp.MAX_TEXT_METADATA_BYTES} printable ASCII bytes."
            )
        }
        val current = canonPropertyState(spec.propertyCode).currentText
            ?: throw UnsupportedOperationException(
                "The camera did not return the Canon EOS ${spec.fallbackLabel} property."
            )
        if (current == value) return

        ensureCanonRemoteMode()
        var lastReadback: String? = null
        val verified = canonEventMutex.withLock {
            drainCanonEventsLocked()
            evidence?.beforeDispatch()
            requireSession().executeDataOutOperation(
                operationCode = CanonEosOperationCode.SET_DEVICE_PROP_VALUE_EX,
                payload = CanonEosPtp.textPropertyPayload(spec.propertyCode, value),
            )
            evidence?.responseReceived()
            if (evidence != null) return
            requireSession().executeOperation(
                CanonEosOperationCode.REQUEST_DEVICE_PROP_VALUE,
                listOf(spec.propertyCode.toLong()),
            )
            withTimeoutOrNull(CANON_TEXT_METADATA_VERIFY_TIMEOUT_MILLIS) {
                while (true) {
                    val payload = drainCanonEventsLocked()
                    CanonEosPtp.propertyUpdates(payload)
                        .lastOrNull {
                            it.propertyCode == spec.propertyCode && it.currentText != null
                        }
                        ?.currentText
                        ?.let { readback ->
                            lastReadback = readback
                            if (readback == value) return@withTimeoutOrNull readback
                        }
                    delay(CANON_EVENT_POLL_INTERVAL_MILLIS)
                }
            }
        }
        if (verified == null) {
            throw PtpProtocolException(
                "Canon EOS accepted ${spec.fallbackLabel}, but exact property readback did not match " +
                    "within ${CANON_TEXT_METADATA_VERIFY_TIMEOUT_MILLIS / 1_000} seconds " +
                    "(last=${lastReadback?.let { "${it.length} ASCII bytes" } ?: "none"})."
            )
        }
    }

    private suspend fun readCanonViewfinderData(): ByteArray {
        val deadline = System.currentTimeMillis() + CANON_LIVE_VIEW_READY_TIMEOUT_MILLIS
        var retryDelay = 5L
        while (true) {
            try {
                return requireSession().executeDataInOperation(
                    operationCode = CanonEosOperationCode.GET_VIEWFINDER_DATA,
                    parameters = listOf(CanonEosPtp.VIEWFINDER_REQUEST_BYTES, 0L, 0L),
                )
            } catch (exception: PtpResponseException) {
                val retryable = exception.responseCode == PtpResponseCode.DEVICE_BUSY ||
                    exception.responseCode == CanonEosPtp.VIEWFINDER_NOT_READY_RESPONSE
                if (!retryable || System.currentTimeMillis() >= deadline) throw exception
                delay(retryDelay)
                retryDelay = (retryDelay + 5L).coerceAtMost(100L)
            }
        }
    }

    private suspend fun readStorageSnapshot(context: MediaFolderContext): List<PtpStorageInfo> {
        val ptp = context.session
        ensureMediaListingSession(context)
        val storageIds = ptp.storageIds()
        completeMediaOperation(context) {
            if (isCurrentMediaFolderContext(context)) {
                val refreshedIds = storageIds.toSet()
                if (confirmedStorageIds?.let { it != refreshedIds } == true) {
                    resetObservedMediaFolders(context.session)
                }
                confirmedStorageIds = refreshedIds
            }
        }
        return storageIds.map { storageId ->
            ensureMediaListingSession(context)
            ptp.storageInfo(storageId)
        }
    }

    private suspend fun refreshStorageSnapshot(
        info: PtpDeviceInfo,
        observeStatus: Boolean = false,
    ): Result<List<PtpStorageInfo>>? {
        if (!supportsStorage(info)) return null
        val context = captureMediaFolderContext(requireSession())
        val result = runCatching { readStorageSnapshot(context) }.onFailure {
            if (it is CancellationException) throw it
        }
        // Success and rejection belong to the captured session, including after a newer listing.
        return completeMediaOperation(context) {
            storageSnapshot = result.getOrDefault(emptyList())
            storageError = result.exceptionOrNull()?.message
            if (observeStatus && result.isSuccess) observedFeatures.add(CameraFeature.STORAGE_STATUS)
            result
        }
    }

    private suspend fun loadPropertyDescriptors(ptp: PtpSession, info: PtpDeviceInfo) {
        if (!info.supports(PtpOperationCode.GET_DEVICE_PROP_DESC)) return
        val descriptors = mutableMapOf<Int, PtpDevicePropertyDescriptor>()
        PtpStandardProperties.knownPropertyCodes
            .filter { it in info.deviceProperties }
            .sorted()
            .forEach { propertyCode ->
                runCatching { ptp.devicePropertyDescriptor(propertyCode) }
                    .onSuccess { descriptor ->
                        descriptors[propertyCode] = descriptor
                        propertyValues[propertyCode] = descriptor.currentValue
                        propertyErrors.remove(propertyCode)
                    }
                    .onFailure { propertyErrors[propertyCode] = it.message ?: it.javaClass.simpleName }
            }
        propertyDescriptors = descriptors
        lastPropertyRefreshAtMillis = System.currentTimeMillis()
    }

    private suspend fun refreshPropertyValuesIfNeeded(info: PtpDeviceInfo) {
        val now = System.currentTimeMillis()
        if (
            !info.supports(PtpOperationCode.GET_DEVICE_PROP_VALUE) ||
            now - lastPropertyRefreshAtMillis < PROPERTY_REFRESH_INTERVAL_MILLIS
        ) return
        val ptp = requireSession()
        propertyDescriptors.forEach { (propertyCode, descriptor) ->
            runCatching { ptp.devicePropertyValue(propertyCode, descriptor.dataType) }
                .onSuccess { value ->
                    propertyValues[propertyCode] = value
                    propertyErrors.remove(propertyCode)
                }
                .onFailure { propertyErrors[propertyCode] = it.message ?: it.javaClass.simpleName }
        }
        lastPropertyRefreshAtMillis = now
    }

    private suspend fun setCoreProperty(
        canonPropertyCode: Int,
        standardPropertyCode: Int,
        label: String,
        feature: CameraFeature,
        evidence: ShootingSettingEvidence? = null,
    ) {
        if (setAdvertisedCanonProperty(canonPropertyCode, label, evidence)) return
        setProperty(standardPropertyCode, label, feature, evidence)
    }

    private suspend fun setAdvertisedCanonProperty(propertyCode: Int, label: String, evidence: ShootingSettingEvidence? = null): Boolean {
        if (!CanonEosPtp.supportsPropertyControl(requireDeviceInfo())) return false
        val state = canonPropertyState(propertyCode)
        if (state.availableValues.isEmpty()) return false
        val value = CanonEosPtp.propertyValue(propertyCode, state.availableValues, label)
            ?: throw PtpProtocolException(
                "Value '$label' is not advertised for Canon EOS USB property " +
                    "0x${propertyCode.toString(16).uppercase().padStart(4, '0')}."
            )
        ensureCanonRemoteMode()
        evidence?.beforeDispatch()
        requireSession().executeDataOutOperation(
            operationCode = CanonEosOperationCode.SET_DEVICE_PROP_VALUE_EX,
            payload = CanonEosPtp.propertyPayload(propertyCode, value),
        )
        evidence?.responseReceived()
        if (evidence != null) return true
        synchronized(canonProperties) {
            canonProperties[propertyCode] = state.copy(currentValue = value)
        }
        return true
    }

    private suspend fun setProperty(propertyCode: Int, label: String, feature: CameraFeature, evidence: ShootingSettingEvidence? = null) {
        val info = requireDeviceInfo()
        if (!info.supports(PtpOperationCode.SET_DEVICE_PROP_VALUE)) unsupported<Unit>(feature)
        val descriptor = if (evidence != null) {
            check(info.supports(PtpOperationCode.GET_DEVICE_PROP_DESC))
            requireSession().devicePropertyDescriptor(propertyCode).also { fresh ->
                propertyDescriptors = propertyDescriptors + (propertyCode to fresh)
            }
        } else propertyDescriptors[propertyCode] ?: unsupported<PtpDevicePropertyDescriptor>(feature)
        if (!descriptor.writable) unsupported<Unit>(feature)
        val option = PtpStandardProperties.options(descriptor).firstOrNull { it.label == label }
            ?: throw PtpProtocolException(
                "Value '$label' is not advertised for USB PTP property " +
                    "0x${propertyCode.toString(16).uppercase().padStart(4, '0')}."
            )
        evidence?.beforeDispatch()
        requireSession().setDevicePropertyValue(propertyCode, descriptor.dataType, option.value)
        evidence?.responseReceived()
        if (evidence != null) return
        propertyValues[propertyCode] = option.value
        propertyErrors.remove(propertyCode)
        lastPropertyRefreshAtMillis = System.currentTimeMillis()
    }

    private fun writablePropertyOptions(propertyCode: Int, canSetProperties: Boolean): List<PtpPropertyOption> {
        if (!canSetProperties) return emptyList()
        val descriptor = propertyDescriptors[propertyCode]?.takeIf { it.writable } ?: return emptyList()
        return PtpStandardProperties.options(descriptor)
    }

    private fun corePropertyOptions(
        canonPropertyCode: Int,
        standardPropertyCode: Int,
        canSetStandardProperties: Boolean,
    ): List<String> {
        val canonOptions = canonPropertyState(canonPropertyCode).availableValues
            .let { CanonEosPtp.propertyOptions(canonPropertyCode, it) }
            .map(CanonEosPropertyOption::label)
        return canonOptions.ifEmpty {
            writablePropertyOptions(standardPropertyCode, canSetStandardProperties).map(PtpPropertyOption::label)
        }
    }

    private fun advancedPropertyControls(
        info: PtpDeviceInfo,
        canSetStandardProperties: Boolean,
        canSetCanonProperties: Boolean,
    ): List<CameraSettingControl> {
        val controls = linkedMapOf<String, CameraSettingControl>()
        movieModeControl(info)?.let { controls[it.key] = it }
        if (canSetCanonProperties) {
            CanonEosPtp.settingSpecs.forEach { spec ->
                val state = canonPropertyState(spec.propertyCode)
                val options = CanonEosPtp.propertyOptions(spec.propertyCode, state.availableValues)
                if (options.isNotEmpty()) {
                    controls[spec.key] = CameraSettingControl(
                        key = spec.key,
                        label = spec.fallbackLabel,
                        value = state.currentValue?.let { CanonEosPtp.propertyLabel(spec.propertyCode, it) } ?: "-",
                        values = options.map(CanonEosPropertyOption::label),
                    )
                }
            }
            if (CanonEosPtp.supportsTextMetadata(info)) {
                CanonEosPtp.textSettingSpecs.forEach { spec ->
                    val current = canonPropertyState(spec.propertyCode).currentText ?: return@forEach
                    controls[spec.key] = CameraSettingControl(
                        key = spec.key,
                        label = spec.fallbackLabel,
                        value = current,
                        values = emptyList(),
                        inputKind = CameraSettingInputKind.TEXT,
                        maxLength = CanonEosPtp.MAX_TEXT_METADATA_BYTES,
                    )
                }
            }
            captureTargetControl(info)?.let { controls[it.key] = it }
            captureStorageControl(info)?.let { controls[it.key] = it }
        }
        if (!canSetStandardProperties) return controls.values.toList()
        PtpStandardProperties.advancedProperties.forEach { spec ->
            val descriptor = propertyDescriptors[spec.propertyCode]?.takeIf { it.writable } ?: return@forEach
            val options = PtpStandardProperties.options(descriptor)
            if (options.isNotEmpty() && spec.key !in controls) {
                controls[spec.key] = CameraSettingControl(
                    key = spec.key,
                    label = spec.fallbackLabel,
                    value = propertyDisplay(spec.propertyCode),
                    values = options.map(PtpPropertyOption::label),
                )
            }
        }
        return controls.values.toList()
    }

    private fun movieModeControl(info: PtpDeviceInfo): CameraSettingControl? {
        val current = canonPropertyState(CanonEosPropertyCode.FIXED_MOVIE).currentValue
        if (!CanonEosPtp.supportsMovieModeSwitch(info, current)) return null
        return CameraSettingControl(
            key = USB_MOVIE_MODE_KEY,
            label = "Movie mode",
            value = if (current == 1L) USB_MOVIE_MODE_ON else USB_MOVIE_MODE_OFF,
            values = listOf(USB_MOVIE_MODE_OFF, USB_MOVIE_MODE_ON),
        )
    }

    private fun captureTargetControl(info: PtpDeviceInfo): CameraSettingControl? {
        if (!CanonEosPtp.supportsRemoteRelease(info) || !supportsCanonHostCaptureTarget(info)) return null
        val state = canonPropertyState(CanonEosPropertyCode.CAPTURE_DESTINATION)
        if (CanonEosPtp.CAPTURE_DESTINATION_HOST !in state.availableValues) return null
        if (CanonEosPtp.captureDestinationCardValue(state.availableValues) == null) return null
        val current = when {
            state.currentValue == CanonEosPtp.CAPTURE_DESTINATION_HOST -> USB_CAPTURE_TARGET_PHONE
            state.currentValue != null && state.currentValue in state.availableValues -> USB_CAPTURE_TARGET_CARD
            else -> "-"
        }
        return CameraSettingControl(
            key = USB_CAPTURE_TARGET_KEY,
            label = "Capture target",
            value = current,
            values = listOf(USB_CAPTURE_TARGET_PHONE, USB_CAPTURE_TARGET_CARD),
        )
    }

    private fun captureStorageControl(info: PtpDeviceInfo): CameraSettingControl? {
        advertisedStorageTargets = emptyMap()
        if (!supportsStorage(info)) return null
        val current = canonPropertyState(CanonEosPropertyCode.CURRENT_STORAGE).currentValue ?: return null
        val options = CanonEosPtp.storageTargetOptions(storageSnapshot)
        if (options.size < 2 || options.none { it.value == current }) return null
        advertisedStorageTargets = options.associate { it.label to it.value }
        return CameraSettingControl(
            key = USB_CAPTURE_STORAGE_KEY,
            label = "Recording card",
            value = options.first { it.value == current }.label,
            values = options.map(CanonEosPropertyOption::label),
        )
    }

    private suspend fun setCanonCaptureStorage(info: PtpDeviceInfo, label: String, evidence: ShootingSettingEvidence? = null) {
        if (!CanonEosPtp.supportsPropertyControl(info) || !supportsStorage(info)) {
            unsupported<Unit>(CameraFeature.ADVANCED_SETTINGS)
        }
        val current = canonPropertyState(CanonEosPropertyCode.CURRENT_STORAGE).currentValue
            ?: throw UnsupportedOperationException("The camera did not advertise its current recording card.")
        val storages = refreshStorageSnapshot(info)?.getOrThrow()
            ?: unsupported(CameraFeature.ADVANCED_SETTINGS)
        val options = CanonEosPtp.storageTargetOptions(storages)
        if (options.size < 2 || options.none { it.value == current }) {
            throw UnsupportedOperationException("The camera does not currently expose two writable recording cards.")
        }
        val targetId = advertisedStorageTargets[label]
            ?: throw PtpProtocolException("Recording card '$label' is no longer available.")
        if (options.none { it.value == targetId }) {
            throw PtpProtocolException("Recording card '$label' is no longer available.")
        }
        ensureCanonRemoteMode()
        evidence?.beforeDispatch()
        requireSession().executeDataOutOperation(
            operationCode = CanonEosOperationCode.SET_DEVICE_PROP_VALUE_EX,
            payload = CanonEosPtp.propertyPayload(CanonEosPropertyCode.CURRENT_STORAGE, targetId),
        )
        evidence?.responseReceived()
        if (evidence != null) return
        synchronized(canonProperties) {
            val state = canonProperties[CanonEosPropertyCode.CURRENT_STORAGE] ?: CanonEosPropertyState()
            canonProperties[CanonEosPropertyCode.CURRENT_STORAGE] = state.copy(currentValue = targetId)
        }
    }

    private fun supportsCanonHostCaptureTarget(info: PtpDeviceInfo): Boolean {
        val availableShots = CanonEosPtp.availableShots(
            canonPropertyState(CanonEosPropertyCode.AVAILABLE_SHOTS).currentValue,
        )
        val capacityCanBePrepared = availableShots?.let { it >= CANON_HOST_MIN_AVAILABLE_SHOTS } == true ||
            info.supports(CanonEosOperationCode.PC_HDD_CAPACITY)
        return hostCaptureStore != null &&
            info.supports(PtpOperationCode.GET_PARTIAL_OBJECT) &&
            info.supports(CanonEosOperationCode.TRANSFER_COMPLETE) &&
            capacityCanBePrepared
    }

    private fun propertyDisplay(propertyCode: Int): String = propertyValues[propertyCode]
        ?.let { PtpStandardProperties.format(propertyCode, it) }
        ?: "-"

    private fun corePropertyDisplay(canonPropertyCode: Int, standardPropertyCode: Int): String =
        canonPropertyState(canonPropertyCode).currentValue
            ?.let { CanonEosPtp.propertyLabel(canonPropertyCode, it) }
            ?: propertyDisplay(standardPropertyCode)

    private fun canonPropertyState(propertyCode: Int): CanonEosPropertyState = synchronized(canonProperties) {
        canonProperties[propertyCode] ?: CanonEosPropertyState()
    }

    private fun canonClockPropertyCode(info: PtpDeviceInfo): Int? {
        if (!CanonEosPtp.supportsPropertyControl(info)) return null
        return listOf(CanonEosPropertyCode.UTC_TIME, CanonEosPropertyCode.CAMERA_TIME)
            .firstOrNull { canonPropertyState(it).currentValue != null }
    }

    private fun batteryPropertyJson(level: Int?): String = JSONObject()
        .put("kind", "ptp-device-property")
        .put("code", "0x5001")
        .put("level", level ?: JSONObject.NULL)
        .apply {
            propertyErrors[PtpDevicePropertyCode.BATTERY_LEVEL]?.let { put("error", it) }
        }
        .toString()

    private fun ptpTransportJson(info: PtpDeviceInfo): String {
        val properties = JSONArray()
        PtpStandardProperties.knownPropertyCodes.sorted().forEach { propertyCode ->
            val descriptor = propertyDescriptors[propertyCode]
            val error = propertyErrors[propertyCode]
            if (descriptor != null || error != null || propertyCode in info.deviceProperties) {
                properties.put(
                    JSONObject()
                        .put("code", propertyCode.ptpHexCode())
                        .put("advertised", propertyCode in info.deviceProperties)
                        .put("dataType", descriptor?.dataType?.code?.ptpHexCode() ?: JSONObject.NULL)
                        .put("writable", descriptor?.writable ?: false)
                        .put(
                            "current",
                            propertyValues[propertyCode]
                                ?.let { PtpStandardProperties.format(propertyCode, it) }
                                ?: JSONObject.NULL,
                        )
                        .put("optionCount", descriptor?.let { PtpStandardProperties.options(it).size } ?: 0)
                        .apply { error?.let { put("error", it) } }
                )
            }
        }
        val canonVendorProperties = JSONArray()
        val canonSnapshot = synchronized(canonProperties) { canonProperties.toSortedMap() }
        canonSnapshot.forEach { (propertyCode, state) ->
            canonVendorProperties.put(
                JSONObject()
                    .put("code", propertyCode.ptpHexCode())
                    .put("setting", CanonEosPtp.settingKey(propertyCode) ?: JSONObject.NULL)
                    .put("valueBytes", CanonEosPtp.propertyValueBytes(propertyCode) ?: JSONObject.NULL)
                    .put(
                        "rawValue",
                        state.currentValue?.let { "0x${it.toString(16).uppercase().padStart(8, '0')}" }
                            ?: JSONObject.NULL,
                    )
                    .put(
                        "current",
                        state.currentValue?.let { CanonEosPtp.propertyLabel(propertyCode, it) } ?: JSONObject.NULL,
                    )
                    .put("optionCount", state.availableValues.size)
                    .put(
                        "rawOptions",
                        JSONArray(
                            state.availableValues.map { value ->
                                "0x${value.toString(16).uppercase().padStart(8, '0')}"
                            }
                        ),
                    )
                    .put(
                        "options",
                        JSONArray(CanonEosPtp.propertyOptions(propertyCode, state.availableValues).map { it.label }),
                    )
            )
        }
        val unknownCanonVendorProperties = JSONArray()
        val (unknownSnapshot, unknownSnapshotTruncated) = synchronized(canonUnknownPropertyEvents) {
            canonUnknownPropertyEvents.values.sortedWith(
                compareBy<CanonEosUnknownPropertyEvent> { it.propertyCode }.thenBy { it.eventCode }
            ) to canonUnknownPropertyEventsTruncated
        }
        unknownSnapshot.forEach { event ->
            unknownCanonVendorProperties.put(
                JSONObject()
                    .put("code", event.propertyCode.ptpHexCode())
                    .put("eventCode", event.eventCode.ptpHexCode())
                    .put(
                        "event",
                        when (event.eventCode) {
                            CanonEosEventCode.PROPERTY_VALUE_CHANGED -> "valueChanged"
                            CanonEosEventCode.AVAILABLE_LIST_CHANGED -> "availableListChanged"
                            else -> "unknown"
                        },
                    )
                    .put("blockLength", event.blockLength)
                    .put("payloadLength", event.payloadLength)
                    .apply { event.listType?.let { put("listType", it) } }
                    .apply { event.declaredOptionCount?.let { put("declaredOptionCount", it) } }
            )
        }
        return JSONObject()
            .put("kind", "ptp-usb")
            .put("vendorExtensionId", info.vendorExtensionId.toInt().ptpHexCode(8))
            .put(
                "canonLiveViewGeometry",
                canonLiveViewGeometry?.let { geometry ->
                    JSONObject()
                        .put("width", geometry.width)
                        .put("height", geometry.height)
                } ?: JSONObject.NULL,
            )
            .put("operations", JSONArray(info.operations.sorted().map { it.ptpHexCode() }))
            .put("advertisedDeviceProperties", JSONArray(info.deviceProperties.sorted().map { it.ptpHexCode() }))
            .put("loadedProperties", properties)
            .put("canonVendorProperties", canonVendorProperties)
            .put("unknownCanonVendorProperties", unknownCanonVendorProperties)
            .put("unknownCanonVendorPropertiesTruncated", unknownSnapshotTruncated)
            .apply { canonPropertyError?.let { put("canonPropertyError", it) } }
            .toString()
    }

    private fun requireMediaBrowser() {
        val info = requireDeviceInfo()
        if (!supportsMediaBrowser(info) && hostCaptureStore == null) unsupported<Unit>(CameraFeature.MEDIA_BROWSER)
    }

    private fun requireOperation(operationCode: Int, feature: CameraFeature) {
        if (!requireDeviceInfo().supports(operationCode)) unsupported<Unit>(feature)
    }

    private fun requireSession(): PtpSession = session ?: throw PtpProtocolException("USB PTP backend is not connected.")

    private fun requireDeviceInfo(): PtpDeviceInfo = deviceInfo
        ?: throw PtpProtocolException("USB PTP DeviceInfo has not been loaded.")

    private fun supportsStorage(info: PtpDeviceInfo): Boolean =
        info.supports(PtpOperationCode.GET_STORAGE_IDS) && info.supports(PtpOperationCode.GET_STORAGE_INFO)

    private fun supportsMediaBrowser(info: PtpDeviceInfo): Boolean =
        info.supports(PtpOperationCode.GET_STORAGE_IDS) &&
            info.supports(PtpOperationCode.GET_OBJECT_HANDLES) &&
            info.supports(PtpOperationCode.GET_OBJECT_INFO)

    private fun supportsMediaUpload(info: PtpDeviceInfo, storages: List<PtpStorageInfo>): Boolean =
        supportsMediaBrowser(info) &&
            info.supports(PtpOperationCode.SEND_OBJECT_INFO) &&
            info.supports(PtpOperationCode.SEND_OBJECT) &&
            storages.any { it.accessCapability == PTP_STORAGE_READ_WRITE } &&
            info.imageFormats.any(::isSupportedPtpUploadFormat)

    private fun supportsMtpObjectProperties(info: PtpDeviceInfo): Boolean =
        info.supports(PtpOperationCode.GET_OBJECT_PROPS_SUPPORTED) &&
            info.supports(PtpOperationCode.GET_OBJECT_PROP_DESC) &&
            info.supports(PtpOperationCode.GET_OBJECT_PROP_VALUE) &&
            info.supports(PtpOperationCode.SET_OBJECT_PROP_VALUE)

    private suspend fun resolveMtpRatingContract(
        objectFormat: Int,
        context: MediaFolderContext,
    ): MtpRatingContract? {
        if (objectFormat == PtpObjectFormat.ASSOCIATION) return null
        ensureMediaListingSession(context)
        val cached = synchronized(mediaFolderLock) {
            if (isCurrentMediaFolderContext(context) && mediaRatingContracts.containsKey(objectFormat)) {
                true to mediaRatingContracts[objectFormat]
            } else false to null
        }
        if (cached.first) return cached.second
        val ptp = context.session
        val supported = ptp.objectPropertiesSupported(objectFormat)
        ensureMediaListingSession(context)
        val contract = if (MtpObjectPropertyCode.RATING in supported) {
            MtpRatingContract.from(ptp.objectPropertyDescriptor(MtpObjectPropertyCode.RATING, objectFormat))
        } else null
        ensureMediaListingSession(context)
        synchronized(mediaFolderLock) {
            if (isCurrentMediaFolderContext(context)) mediaRatingContracts[objectFormat] = contract
        }
        return contract
    }

    private suspend fun readMtpMediaRating(
        objectInfo: PtpObjectInfo,
        context: MediaFolderContext,
    ): MtpMediaRatingRead? {
        val contract = resolveMtpRatingContract(objectInfo.objectFormat, context) ?: return null
        ensureMediaListingSession(context)
        val value = context.session.objectPropertyValue(
            handle = objectInfo.handle,
            propertyCode = MtpObjectPropertyCode.RATING,
            dataType = contract.dataType,
        )
        ensureMediaListingSession(context)
        val wireValue = (value as? PtpPropertyValue.Unsigned)?.value
            ?: throw PtpProtocolException("MTP Rating readback was not an unsigned value.")
        if (wireValue > 100UL) {
            throw PtpProtocolException("MTP Rating readback $wireValue is outside the standard 0-100 range.")
        }
        synchronized(mediaFolderLock) {
            if (isCurrentMediaFolderContext(context)) validatedMediaRatingFormats += objectInfo.objectFormat
        }
        return MtpMediaRatingRead(stars = contract.stars(value))
    }
}

private fun Int.ptpHexCode(width: Int = 4): String =
    "0x${toUInt().toString(16).uppercase(Locale.ROOT).padStart(width, '0')}"

private data class CanonEosPropertyState(
    val currentValue: Long? = null,
    val currentText: String? = null,
    val availableValues: List<Long> = emptyList(),
)

private data class MtpMediaRatingRead(
    val stars: Int?,
)

private fun PtpObjectInfo.toMediaItem(
    rating: Int? = null,
    ratingWritable: Boolean? = null,
    streamAvailable: Boolean = false,
    folder: CameraMediaFolder? = null,
    deleteWritable: Boolean? = null,
): CameraMediaItem = CameraMediaItem(
    id = "ptp:${handle.toString(16).uppercase(Locale.ROOT).padStart(8, '0')}",
    name = filename,
    kind = mediaKind(filename, objectFormat),
    sizeBytes = sizeBytes,
    captureTime = captureDate.toDisplayPtpDate(),
    previewAvailable = sizeBytes in 1..MAX_PTP_MEDIA_PREVIEW_BYTES.toLong() &&
        (objectFormat == PtpObjectFormat.EXIF_JPEG || objectFormat == PtpObjectFormat.PNG),
    protected = when (protectionStatus) {
        PtpProtectionStatus.NONE -> false
        PtpProtectionStatus.READ_ONLY -> true
        else -> null
    },
    rating = rating,
    ratingWritable = ratingWritable,
    streamAvailable = streamAvailable && mediaKind(filename, objectFormat) == "video",
    contentType = contentTypeFor(filename, mediaKind(filename, objectFormat)),
    widthPixels = imageWidth.takeIf { it in 1..Int.MAX_VALUE.toLong() }?.toInt(),
    heightPixels = imageHeight.takeIf { it in 1..Int.MAX_VALUE.toLong() }?.toInt(),
    folder = folder,
    storageScope = storageId.takeIf { it in 1L..0xffff_fffeL }?.let { "ptp:$it" },
    deleteWritable = deleteWritable,
)

private fun CameraMediaItem.ptpHandle(): Long {
    val encoded = id.removePrefix("ptp:")
    return encoded.toLongOrNull(16)
        ?: throw PtpProtocolException("Media item $id is not a USB PTP object handle.")
}

private fun thumbnailContentType(format: Int, bytes: ByteArray): String? = when {
    format == PtpObjectFormat.EXIF_JPEG || bytes.hasJpegMarkers() -> "image/jpeg"
    format == PtpObjectFormat.PNG || bytes.hasPngSignature() -> "image/png"
    else -> null
}

private fun mediaPreviewContentType(format: Int, bytes: ByteArray): String? = when {
    format == PtpObjectFormat.EXIF_JPEG && bytes.hasJpegMarkers() -> "image/jpeg"
    format == PtpObjectFormat.PNG && bytes.hasCompletePngMarkers() -> "image/png"
    else -> null
}

private class BoundedByteArrayOutputStream(private val maxBytes: Int) : OutputStream() {
    private val output = java.io.ByteArrayOutputStream()

    override fun write(value: Int) {
        ensureCapacity(1)
        output.write(value)
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        require(offset >= 0 && length >= 0 && offset <= bytes.size - length) {
            "Invalid media preview byte range."
        }
        ensureCapacity(length)
        output.write(bytes, offset, length)
    }

    fun toByteArray(): ByteArray = output.toByteArray()

    private fun ensureCapacity(additionalBytes: Int) {
        if (output.size() > maxBytes - additionalBytes) {
            throw PtpProtocolException("USB PTP media preview exceeded $maxBytes bytes.")
        }
    }
}

private fun ByteArray.hasJpegMarkers(): Boolean =
    size >= 4 &&
        this[0] == 0xFF.toByte() && this[1] == 0xD8.toByte() &&
        this[lastIndex - 1] == 0xFF.toByte() && this[lastIndex] == 0xD9.toByte()

private fun ByteArray.hasPngSignature(): Boolean =
    size >= 8 &&
        this[0] == 0x89.toByte() && this[1] == 0x50.toByte() && this[2] == 0x4E.toByte() &&
        this[3] == 0x47.toByte() && this[4] == 0x0D.toByte() && this[5] == 0x0A.toByte() &&
        this[6] == 0x1A.toByte() && this[7] == 0x0A.toByte()

private fun ByteArray.hasCompletePngMarkers(): Boolean =
    hasPngSignature() && size >= 20 && copyOfRange(size - 12, size).contentEquals(
        byteArrayOf(0, 0, 0, 0, 0x49, 0x45, 0x4E, 0x44, 0xAE.toByte(), 0x42, 0x60, 0x82.toByte()),
    )

private fun List<PtpStorageInfo>.toStorageJson(): String {
    val array = JSONArray()
    forEach { storage ->
        array.put(
            JSONObject()
                .put("id", "0x${storage.storageId.toString(16).uppercase(Locale.ROOT).padStart(8, '0')}")
                .put("description", storage.description)
                .put("volumeLabel", storage.volumeLabel)
                .put("maxCapacityBytes", storage.maxCapacityBytes.toString())
                .put("freeSpaceBytes", storage.freeSpaceBytes.toString())
                .put("freeSpaceImages", storage.freeSpaceImages)
                .put("accessCapability", storage.accessCapability)
        )
    }
    return array.toString()
}

private fun List<PtpStorageInfo>.sumUnsignedBytesOrNull(selector: (PtpStorageInfo) -> ULong): Long? {
    val values = map(selector).filter { it != ULong.MAX_VALUE }
    if (values.isEmpty()) return null
    var total = 0UL
    for (value in values) {
        total = if (ULong.MAX_VALUE - total < value) ULong.MAX_VALUE else total + value
    }
    return total.takeIf { it <= Long.MAX_VALUE.toULong() }?.toLong()
}

private fun storageErrorJson(message: String): String = JSONObject().put("error", message).toString()

private fun PtpPropertyValue.unsignedLong(): ULong? = when (this) {
    is PtpPropertyValue.Unsigned -> value
    is PtpPropertyValue.Signed -> value.takeIf { it >= 0L }?.toULong()
    else -> null
}

private fun batteryStatus(level: Int?): String = when {
    level == null -> "unavailable"
    level <= 10 -> "critical"
    level <= 25 -> "low"
    level >= 95 -> "full"
    else -> "good"
}

private fun mediaKind(filename: String, objectFormat: Int): String {
    val extension = filename.substringAfterLast('.', "").lowercase(Locale.ROOT)
    return when {
        extension in setOf("cr2", "cr3", "dng", "raw") || objectFormat in setOf(
            PtpObjectFormat.DNG,
            PtpObjectFormat.CANON_CRW,
            PtpObjectFormat.CANON_CRW3,
            PtpObjectFormat.CANON_CR3,
        ) -> "raw"
        extension in setOf("mp4", "mov", "avi", "mkv") || objectFormat == PtpObjectFormat.MP4 -> "video"
        else -> "image"
    }
}

private fun synthesizedCaptureFilename(objectFormat: Int): String {
    val extension = when (objectFormat) {
        PtpObjectFormat.CANON_CRW, PtpObjectFormat.CANON_CRW3 -> "cr2"
        PtpObjectFormat.CANON_CR3 -> "cr3"
        PtpObjectFormat.DNG -> "dng"
        PtpObjectFormat.PNG -> "png"
        else -> "jpg"
    }
    return "capture-${System.currentTimeMillis()}.$extension"
}

private fun contentTypeFor(filename: String, kind: String): String =
    when (filename.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "tif", "tiff" -> "image/tiff"
        "dng" -> "image/x-adobe-dng"
        "cr2", "cr3" -> "image/x-canon-raw"
        "mp4" -> "video/mp4"
        "mov" -> "video/quicktime"
        else -> "application/octet-stream"
    }

private fun validatePtpUploadName(name: String): String {
    val trimmed = name.trim()
    if (
        trimmed.isEmpty() || trimmed.length > 120 || trimmed != name ||
        trimmed == "." || trimmed == ".." || trimmed.endsWith('.') ||
        trimmed.endsWith(' ') || trimmed.any { it == '/' || it == '\\' || it == ':' || it.isISOControl() }
    ) {
        throw PtpProtocolException("Camera upload filename is invalid.")
    }
    return trimmed
}

private fun ptpUploadFormat(name: String, contentType: String?, advertisedFormats: Set<Int>): Int {
    val candidates = when (name.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
        "jpg", "jpeg" -> listOf(PtpObjectFormat.EXIF_JPEG)
        "png" -> listOf(PtpObjectFormat.PNG)
        "tif", "tiff" -> listOf(PtpObjectFormat.TIFF_EP)
        "dng" -> listOf(PtpObjectFormat.DNG)
        "cr2" -> listOf(PtpObjectFormat.CANON_CRW3, PtpObjectFormat.CANON_CRW)
        "cr3" -> listOf(PtpObjectFormat.CANON_CR3)
        "mov" -> listOf(PtpObjectFormat.CANON_MOV)
        "mp4" -> listOf(PtpObjectFormat.MP4)
        else -> emptyList()
    }
    if (candidates.isEmpty()) {
        throw PtpProtocolException("Camera upload supports only advertised JPEG, PNG, TIFF, DNG, CR2, CR3, MOV, or MP4 formats.")
    }
    val expectedKind = contentType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
    if (
        expectedKind != null && expectedKind != "application/octet-stream" &&
        ((name.substringAfterLast('.', "").lowercase(Locale.ROOT) in setOf("mov", "mp4")) != expectedKind.startsWith("video/"))
    ) {
        throw PtpProtocolException("Upload content type $contentType does not match $name.")
    }
    return candidates.firstOrNull(advertisedFormats::contains)
        ?: throw PtpProtocolException("The camera does not advertise the object format required by $name.")
}

private fun isSupportedPtpUploadFormat(format: Int): Boolean = format in setOf(
    PtpObjectFormat.EXIF_JPEG,
    PtpObjectFormat.PNG,
    PtpObjectFormat.TIFF_EP,
    PtpObjectFormat.DNG,
    PtpObjectFormat.CANON_CRW,
    PtpObjectFormat.CANON_CRW3,
    PtpObjectFormat.CANON_CR3,
    PtpObjectFormat.CANON_MOV,
    PtpObjectFormat.MP4,
)

private fun String.toDisplayPtpDate(): String? {
    if (length < 15 || getOrNull(8) != 'T') return takeIf { it.isNotBlank() }
    return "${substring(0, 4)}-${substring(4, 6)}-${substring(6, 8)} " +
        "${substring(9, 11)}:${substring(11, 13)}:${substring(13, 15)}"
}

private fun formatPtpVersion(value: Int): String =
    "${value / 100}.${(value % 100).toString().padStart(2, '0')}"

private const val MEDIA_LIST_PROGRESS_BATCH_SIZE = 50
private const val PTP_STORAGE_READ_WRITE = 0
private const val PTP_ROOT_OBJECT_HANDLE = UINT32_MAX
private const val MAX_PTP_MEDIA_PREVIEW_BYTES = 32 * 1024 * 1024
private const val PTP_OBJECT_PROTECTION_READBACK_ATTEMPTS = 3
private const val PTP_OBJECT_PROTECTION_READBACK_DELAY_MILLIS = 100L
private const val MTP_RATING_READBACK_ATTEMPTS = 3
private const val MTP_RATING_READBACK_DELAY_MILLIS = 100L
private const val PROPERTY_REFRESH_INTERVAL_MILLIS = 500L
private const val CANON_EVENT_POLL_INTERVAL_MILLIS = 100L
private const val CANON_CLOCK_SYNC_VERIFY_TIMEOUT_MILLIS = 3_000L
private const val CANON_MOVIE_RECORD_VERIFY_TIMEOUT_MILLIS = 3_000L
private const val CANON_MOVIE_MODE_VERIFY_TIMEOUT_MILLIS = 3_000L
private const val CANON_TEXT_METADATA_VERIFY_TIMEOUT_MILLIS = 3_000L
private const val CANON_TEXT_METADATA_DISCOVERY_TIMEOUT_MILLIS = 500L
private const val CANON_CLOCK_SYNC_TOLERANCE_SECONDS = 10L
private const val CANON_EVENT_LONG_POLL_ATTEMPTS = 10
private const val CANON_AUTOFOCUS_HOLD_MILLIS = 350L
private const val CANON_TOUCH_AF_MODE = 3L
private const val CANON_PROPERTY_DISCOVERY_ATTEMPTS = 10
private const val CANON_PROPERTY_DISCOVERY_RETRY_MILLIS = 50L
private const val MAX_CANON_UNKNOWN_PROPERTIES = 64
private const val CANON_CAPTURE_EVENT_TIMEOUT_MILLIS = 90_000L
private const val CANON_HOST_TRANSFER_QUIET_MILLIS = 1_000L
private const val CANON_HOST_TRANSFER_CHUNK_BYTES = 1 * 1024 * 1024
private const val CANON_HOST_MIN_AVAILABLE_SHOTS = 100L
private const val USB_CAPTURE_TARGET_KEY = "capturetarget"
private const val USB_CAPTURE_STORAGE_KEY = "capturestorage"
private const val USB_MOVIE_MODE_KEY = "moviemode"
private const val USB_MOVIE_MODE_OFF = "off"
private const val USB_MOVIE_MODE_ON = "on"
private const val USB_CAPTURE_TARGET_PHONE = "Phone"
private const val USB_CAPTURE_TARGET_CARD = "Memory card"
private const val CANON_HOST_CAPACITY_CLUSTERS = 0x0FFF_FFFFL
private const val CANON_HOST_CAPACITY_CLUSTER_BYTES = 0x0000_1000L
private const val CANON_LIVE_VIEW_READY_TIMEOUT_MILLIS = 3_000L
