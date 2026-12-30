package dev.openeos.control.ui

import dev.openeos.control.data.CameraTransport

import android.app.Activity
import android.content.ActivityNotFoundException
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.Alignment
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.openeos.control.PhotographyShare
import dev.openeos.control.R
import dev.openeos.control.data.LiveViewSize
import dev.openeos.control.data.LiveViewSource
import dev.openeos.control.data.LiveViewMagnification
import dev.openeos.control.data.CameraMediaItem
import dev.openeos.control.data.CameraFeature
import dev.openeos.control.data.CameraFileNamingField
import dev.openeos.control.data.FocusDriveDirection
import dev.openeos.control.data.FocusDriveStep

private val handoffReturnSaver = listSaver<CameraImportReturnKey?, String>(
    save = { key -> if (key == null) emptyList() else listOf(key.sessionId, key.manifestSha256) },
    restore = { values ->
        if (values.size == 2) runCatching { CameraImportReturnKey(values[0], values[1]) }.getOrNull() else null
    },
)

@Composable
internal fun OpenEosControlApp(
    viewModel: CameraViewModel = viewModel(),
    controlRotationDegrees: Float = 0f,
    animateControlRotation: Boolean = true,
    systemAutoRotationEnabled: Boolean = false,
    incomingShare: PhotographyShare? = null,
    onShareHandled: (PhotographyShare) -> Unit = {},
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val mediaSession = viewModel.mediaBrowseFor(state)
    // Keep grid position while the viewfinder replaces the gallery. No view references in the ViewModel.
    val mediaGrid = key(mediaSession) { rememberLazyGridState() }
    val downloadHistory by viewModel.downloadHistoryState.collectAsStateWithLifecycle()
    val downloadContinuation by viewModel.downloadContinuation.collectAsStateWithLifecycle()
    var showDownloadHistory by rememberSaveable { mutableStateOf(false) }
    var showSavedJpegs by rememberSaveable { mutableStateOf(false) }
    var showPhotographyTools by rememberSaveable { mutableStateOf(false) }
    var showShareReview by rememberSaveable { mutableStateOf(false) }

    fun openPhotography() {
        if (viewModel.photography.shareReview != null) showShareReview = true else showPhotographyTools = true
    }

    val savedJpegs by viewModel.savedJpegState.collectAsStateWithLifecycle()
    val handoff by viewModel.cameraImportHandoffState.collectAsStateWithLifecycle()
    val review by viewModel.importReview.state.collectAsStateWithLifecycle()
    var handoffWasActive by rememberSaveable { mutableStateOf(false) }
    var showHandoffNotice by rememberSaveable { mutableStateOf(false) }
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    var pendingReturn by rememberSaveable(stateSaver = handoffReturnSaver) { mutableStateOf<CameraImportReturnKey?>(null) }
    LaunchedEffect(handoff.busy, handoff.lastResult, lifecycleState) {
        // Registration can synchronously deliver a restored Activity result before collection starts.
        val latest = viewModel.cameraImportHandoffState.value
        if (!latest.busy) {
            latest.lastResult?.let(viewModel.importReview::finished)
            if (handoffWasActive && (latest.lastResult == null ||
                    latest.lastResult.origin == CameraImportHandoffOrigin.RESTORED_RECEIPT)) {
                if (lifecycleState != Lifecycle.State.RESUMED) return@LaunchedEffect
                pendingReturn = null
                showSavedJpegs = false
                showHandoffNotice = true
            }
        }
        handoffWasActive = latest.busy
    }
    val context = LocalContext.current
    val mediaPickers = rememberCameraMediaPickerLaunchers(viewModel)
    val loadCubeLut = rememberCubeLutPickerLauncher(viewModel)
    val returnSession = handoff.active?.reservation?.sessionId ?: pendingReturn?.sessionId
    val sereinLauncher = key(returnSession) {
        rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val key = pendingReturn?.takeIf { it.sessionId == returnSession } ?: return@rememberLauncherForActivityResult
            pendingReturn = null
            viewModel.handleSereinResult(context, key, result.resultCode, result.data)
        }
    }
    LaunchedEffect(handoff.active?.token, handoff.active?.phase, lifecycleState) {
        if (!lifecycleState.isAtLeast(Lifecycle.State.RESUMED)) return@LaunchedEffect
        val token = handoff.active?.takeIf { it.phase == CameraImportHandoffPhase.READY }?.token ?: return@LaunchedEffect
        val session = viewModel.claimSereinLaunch(token) ?: return@LaunchedEffect
        pendingReturn = session.returnKey
        handoffWasActive = true
        try {
            sereinLauncher.launch(SereinImportIntents.create(session, viewModel.cameraImportTargetPackage))
        } catch (_: ActivityNotFoundException) {
            pendingReturn = null
            viewModel.handleSereinLaunchFailure(context, token)
        } catch (_: SecurityException) {
            pendingReturn = null
            viewModel.handleSereinLaunchFailure(context, token)
        } catch (_: IllegalStateException) {
            pendingReturn = null
            viewModel.handleSereinLaunchFailure(context, token)
        }
    }
    LaunchedEffect(handoff.active?.cleanupUnconfirmed) {
        if (handoff.active?.cleanupUnconfirmed == true) showSavedJpegs = true
    }
    val animatedControlRotation by animateFloatAsState(
        targetValue = controlRotationDegrees,
        animationSpec = if (animateControlRotation) tween(durationMillis = 180) else snap(),
        label = "camera-control-rotation",
    )
    LaunchedEffect(viewModel) { viewModel.initialize(context) }
    LaunchedEffect(viewModel, lifecycleState, viewModel.photography.serein) {
        if (lifecycleState == Lifecycle.State.RESUMED) {
            viewModel.photography.refreshReceivers(context.applicationContext, viewModel.cameraImportTargetPackage)
        }
    }
    LaunchedEffect(incomingShare) {
        val share = incomingShare ?: return@LaunchedEffect
        val flow = viewModel.photography
        if (!flow.receiveShare(context, share)) {
            android.widget.Toast.makeText(context, R.string.workshop_share_declined, android.widget.Toast.LENGTH_LONG).show()
        } else if (viewModel.uiState.value.canPresentPhotographyShare() &&
            !viewModel.cameraImportHandoffState.value.busy && viewModel.importReview.state.value == null &&
            !showHandoffNotice && !showSavedJpegs && !showDownloadHistory && downloadContinuation == null
        ) {
            openPhotography()
        } else {
            android.widget.Toast.makeText(context, R.string.workshop_in_tools, android.widget.Toast.LENGTH_LONG).show()
        }
        onShareHandled(share)
    }
    LifecycleEventEffect(Lifecycle.Event.ON_START) { viewModel.setAppForeground(true) }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { viewModel.setAppForeground(false) }

    val actions = CameraActions(
        setConnectionTarget = viewModel::setConnectionTarget,
        setBaseUrl = viewModel::setBaseUrl,
        setUsername = viewModel::setUsername,
        setPassword = viewModel::setPassword,
        setBridgeBaseUrl = viewModel::setBridgeBaseUrl,
        setBridgeToken = viewModel::setBridgeToken,
        scanDesktopBridge = viewModel::scanDesktopBridge,
        selectBridgeCamera = viewModel::selectBridgeCamera,
        useHttpPreset = viewModel::useDirectCameraPreset,
        useHttpsPreset = viewModel::useDirectCameraHttpsPreset,
        useSimulatorPreset = viewModel::useDevSimulatorPreset,
        enterOfflinePreview = viewModel::enterOfflinePreview,
        openDownloadHistory = { showDownloadHistory = true },
        openSavedJpegs = { showSavedJpegs = true },
        openPhotography = ::openPhotography,
        connect = {
            viewModel.rememberConnection(context)
            viewModel.connect()
        },
        connectBridge = {
            viewModel.rememberConnection(context)
            viewModel.connectBridge()
        },
        cancelConnectionAttempt = viewModel::cancelConnectionAttempt,
        disconnect = viewModel::disconnect,
        refresh = viewModel::refresh,
        refreshRecordingStatus = viewModel::refreshRecordingStatus,
        refreshUsb = { viewModel.refreshUsbDiagnostics(context) },
        requestUsbPermission = { viewModel.requestUsbPermission(context, it) },
        connectUsb = viewModel::connectUsb,
        setUiMode = viewModel::setUiMode,
        setCaptureMode = viewModel::setCaptureMode,
        setHudVisible = viewModel::setHudVisible,
        setGridVisible = viewModel::setGridVisible,
        setHistogramVisible = viewModel::setHistogramVisible,
        setWaveformVisible = viewModel::setWaveformVisible,
        setZebraThreshold = viewModel::setZebraThreshold,
        setFalseColorEnabled = viewModel::setFalseColorEnabled,
        setFocusPeakingEnabled = viewModel::setFocusPeakingEnabled,
        setFrameGuide = viewModel::setFrameGuide,
        setSafeAreaVisible = viewModel::setSafeAreaVisible,
        setDesqueeze = viewModel::setDesqueeze,
        loadCubeLut = loadCubeLut,
        clearCubeLut = viewModel::clearCubeLut,
        cancelCubeLutImport = viewModel::cancelCubeLutImport,
        setLiveViewTapAction = viewModel::setLiveViewTapAction,
        openPicker = viewModel::openSettingPicker,
        closePicker = viewModel::closeSettingPicker,
        setIso = viewModel::setIso,
        setShutter = viewModel::setShutter,
        setAperture = viewModel::setAperture,
        setWhiteBalance = viewModel::setWhiteBalance,
        setCameraSetting = viewModel::setCameraSetting,
        submitShootingSetting = viewModel::submitShootingSetting,
        cancelShootingSetting = viewModel::cancelShootingSetting,
        recoverShootingSetting = viewModel::recoverShootingSetting,
        createDirectory = viewModel::createDirectory,
        setFileNaming = viewModel::setFileNaming,
        submitCaptureConfiguration = viewModel::submitCaptureConfiguration,
        cancelCaptureConfiguration = viewModel::cancelCaptureConfiguration,
        recoverCaptureConfiguration = viewModel::recoverCaptureConfiguration,
        submitMaintenance = viewModel::submitMaintenance,
        cancelMaintenance = viewModel::cancelMaintenance,
        recoverMaintenance = viewModel::recoverMaintenance,
        restoreMaintenance = viewModel::restoreMaintenance,
        syncCameraClock = viewModel::syncCameraClock,
        cleanSensor = viewModel::cleanSensor,
        sleepCamera = viewModel::sleepCamera,
        captureStill = viewModel::captureStill,
        toggleBulbExposure = viewModel::toggleBulbExposure,
        retryShutterRelease = viewModel::retryShutterRelease,
        autofocus = viewModel::autofocus,
        startHeldAutofocus = viewModel::startHeldAutofocus,
        setShutterAutofocus = viewModel::setShutterAutofocus,
        stopHeldAutofocus = viewModel::stopHeldAutofocus,
        retryHeldAutofocusStop = viewModel::retryHeldAutofocusStop,
        halfPressShutter = viewModel::halfPressShutter,
        driveFocus = viewModel::driveFocus,
        setLiveViewMagnification = viewModel::setLiveViewMagnification,
        toggleRecording = viewModel::toggleRecording,
        tapFocus = viewModel::tapFocus,
        clickWhiteBalance = viewModel::clickWhiteBalance,
        openCaptureReview = viewModel::openCaptureReview,
        selectCaptureReview = viewModel::selectCaptureReview,
        retryCaptureReview = viewModel::retryCaptureReview,
        refreshMedia = viewModel::refreshMedia,
        setMediaLibraryScope = viewModel::setMediaLibraryScope,
        setMediaDateRange = { range ->
            viewModel.setMediaDateRange(range, state.info, state.mediaSessionGeneration)
        },
        setMediaFolderFilter = { filter ->
            viewModel.setMediaFolderFilter(filter, state.info, state.mediaSessionGeneration)
        },
        setMediaRatingFilter = { filter ->
            viewModel.setMediaRatingFilter(filter, state.info, state.mediaSessionGeneration)
        },
        cancelMediaLibraryLoad = viewModel::cancelMediaLibraryLoad,
        loadMediaThumbnail = viewModel::loadMediaThumbnail,
        openMediaPreview = viewModel::openMediaPreview,
        previewAdjacentMedia = viewModel::previewAdjacentMedia,
        closeMediaPreview = viewModel::closeMediaPreview,
        loadMediaInfo = viewModel::loadMediaInfo,
        setMediaProtection = viewModel::setMediaProtection,
        setMediaArchived = viewModel::setMediaArchived,
        setMediaRating = viewModel::setMediaRating,
        setMediaRotation = viewModel::setMediaRotation,
        setMediaProtectionBatch = viewModel::setMediaProtectionBatch,
        setMediaArchivedBatch = viewModel::setMediaArchivedBatch,
        setMediaRatingBatch = viewModel::setMediaRatingBatch,
        setMediaRotationBatch = viewModel::setMediaRotationBatch,
        downloadMedia = mediaPickers.downloadDocument,
        downloadMediaBatch = mediaPickers.downloadFolder,
        saveMediaToPhone = { items -> viewModel.downloadMediaBatch(context, items) },
        enableForegroundJpegImport = { viewModel.enableForegroundJpegImport(context) },
        stopForegroundJpegImport = viewModel::stopForegroundJpegImport,
        acknowledgeForegroundImportCleanupWarning = { viewModel.acknowledgeForegroundImportCleanupWarning(context) },
        cancelMediaThumbnail = viewModel::cancelMediaThumbnail,
        openInSerein = { items -> viewModel.openInSerein(context, items) },
        uploadMedia = mediaPickers.upload,
        deleteMedia = viewModel::deleteMedia,
        deleteMediaBatch = viewModel::deleteMediaBatch,
        cancelMediaDeletion = viewModel::cancelMediaDeletion,
        inspectMediaDeletion = viewModel::inspectMediaDeletion,
        cancelMediaDownload = viewModel::cancelMediaDownload,
        cancelMediaMetadataBatch = viewModel::cancelMediaMetadataBatch,
        cancelMediaUpload = viewModel::cancelMediaUpload,
        refreshLiveView = viewModel::refreshLiveViewFrame,
        restartLiveView = viewModel::restartLiveView,
        setAutoRefresh = viewModel::setLiveViewAutoRefresh,
        setRtpAudioEnabled = viewModel::setRtpAudioEnabled,
        setFps = viewModel::setLiveViewFrameRate,
        setLiveViewSize = viewModel::setLiveViewSize,
        setLiveViewSource = viewModel::setLiveViewSource,
        setAppLanguage = { language ->
            viewModel.closeSettingPicker()
            AppLanguageManager.set(language)
        },
        setOperatorConfirmation = viewModel::setOperatorConfirmation,
        clearError = viewModel::clearError,
    )

    CompositionLocalProvider(
        LocalCameraControlRotation provides animatedControlRotation,
        LocalCameraControlTargetRotation provides controlRotationDegrees,
        LocalPhotography provides viewModel.photography,
    ) {
        MaterialTheme(colorScheme = OpenEosColorScheme) {
            SystemBarsEffect(immersive = state.connected && state.uiMode == UiMode.CONTROL)
            ForegroundImportCleanupWarningHost(state, actions) {
                Box(Modifier.fillMaxSize().background(AppBackground)) {
                    if (!state.connected) {
                        ConnectionScreen(state, actions)
                    } else if (state.uiMode == UiMode.MEDIA) {
                        MediaScreen(state, actions, mediaSession, mediaGrid) { viewModel.uiState.value }
                    } else if (state.uiMode == UiMode.DEBUG) {
                        DebugScreen(
                            state = state,
                            actions = actions,
                            systemAutoRotationEnabled = systemAutoRotationEnabled,
                            controlRotationDegrees = controlRotationDegrees,
                        )
                    } else {
                        CameraControlScreen(
                            state = state,
                            actions = actions,
                        )
                    }
                    // Recovery guidance and retained recording receipts can include live
                    // actions. Keep the whole presentation above the capture controls,
                    // including after a confirmed recording Stop leaves its receipt visible.
                    val keepCaptureControlsClear = state.shutterReleaseUnconfirmed || state.bridgeBulbStopRequired ||
                        state.pendingRecordingCommand != null ||
                        state.recordingReceipt?.let { !it.retired && it.sameOwner } == true
                    Box(
                        Modifier.align(if (keepCaptureControlsClear) Alignment.TopCenter else Alignment.BottomCenter)
                            .padding(
                                top = if (keepCaptureControlsClear) CAMERA_OVERLAY_HEADER_HEIGHT else 0.dp,
                                bottom = if (!keepCaptureControlsClear && state.connected &&
                                    state.uiMode == UiMode.CONTROL && state.showForegroundJpegImportStatus
                                ) FOREGROUND_IMPORT_BAR_HEIGHT else 0.dp,
                            ),
                    ) {
                        CameraErrorPresentation(state, actions.clearError, actions.refreshRecordingStatus, actions.toggleRecording)
                    }
                }
            }
            LanguageSettingsSheet(state, actions)
            if (showPhotographyTools) {
                PhotographyTools(viewModel.photography, state, actions, transferring = handoff.busy || review != null,
                    onDismiss = { showPhotographyTools = false })
            }
            // Keep the underlying tools, scroll position and draft alive while reviewing another share.
            val candidate = viewModel.photography.shareReview
            val comparing = showPhotographyTools && candidate is ShareReview.Recipe && candidate.replacing != null
            if (candidate != null && (showShareReview || comparing) && !handoff.busy && review == null) {
                SharedPhotographyReview(viewModel.photography, candidate) { useLink ->
                    showShareReview = false
                    if (useLink) showPhotographyTools = true
                }
            }
            if (showSavedJpegs) {
                SavedJpegDialog(
                    state = savedJpegs, handoff = handoff,
                    automaticImportActive = state.foregroundImportOwnerActive,
                    onToggle = viewModel::toggleSavedJpeg,
                    onSend = { viewModel.sendSavedJpegs(context, savedJpegs.selectedIds) },
                    onCancel = viewModel::cancelSavedJpegPreparation,
                    onClear = viewModel::clearSavedJpegs,
                    onRetryCleanup = viewModel::retryCameraImportCleanup,
                    onStopAutomaticImport = viewModel::stopForegroundJpegImport,
                    onRecheck = { viewModel.recheckSavedJpeg(context, it) },
                    onDismiss = { showSavedJpegs = false },
                )
            }
            review?.let { plan ->
                CameraImportReviewDialog(plan,
                    onConfirm = { viewModel.confirmCameraImport(context, plan, it) },
                    onDismiss = viewModel.importReview::dismiss)
            }
            if (showHandoffNotice && !handoff.busy) {
                val outcome = handoff.lastResult?.takeIf { it.origin == CameraImportHandoffOrigin.RESTORED_RECEIPT }?.outcome
                AlertDialog(
                    onDismissRequest = { showHandoffNotice = false },
                    text = {
                        val summary = outcome?.summary
                        Text(when {
                            summary != null -> stringResource(R.string.saved_jpegs_result,
                                summary.imported, summary.duplicates, summary.failed, summary.cancelled)
                            outcome?.issue != null -> stringResource(savedJpegIssueText(outcome.issue))
                            else -> stringResource(R.string.serein_review_interrupted)
                        })
                    },
                    confirmButton = {
                        TextButton(onClick = { showHandoffNotice = false }) { Text(stringResource(R.string.done)) }
                    },
                )
            }
            if (showDownloadHistory) {
                DownloadHistoryDialog(
                    state = downloadHistory,
                    onClear = viewModel::clearDownloadHistory,
                    onDismiss = { showDownloadHistory = false },
                    continuationAvailable = state.connected && !state.previewMode && state.mediaItems.isNotEmpty() &&
                        state.supports(CameraFeature.MEDIA_DOWNLOAD) && !state.isBusy(CameraOperation.MEDIA) &&
                        !state.foregroundImportOwnerActive,
                    onContinue = { worklistId ->
                        if (viewModel.beginDownloadContinuation(worklistId)) showDownloadHistory = false
                    },
                )
            }
            downloadContinuation?.let { draft ->
                DownloadContinuationDialog(
                    draft = draft,
                    onMap = { rowId, sourceId -> viewModel.mapDownloadContinuation(draft.id, rowId, sourceId) },
                    onConfirmUnknown = { viewModel.confirmDownloadContinuationUnknown(draft.id, it) },
                    onGallery = { viewModel.continueDownloadToGallery(context, draft.id) },
                    onFolder = { mediaPickers.continueFolder(draft.id) },
                    onDismiss = viewModel::cancelDownloadContinuation,
                )
            }
        }
    }
}

@Composable
internal fun CameraErrorPresentation(state: CameraUiState, onDismiss: () -> Unit, onRefresh: () -> Unit = {},
    onStopRecording: () -> Unit = {}) {
    val recordingReceipt = state.recordingReceipt?.takeIf { !it.retired && it.sameOwner }
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
    if (recordingReceipt != null) {
        val response = stringResource(when (recordingReceipt.response) {
            dev.openeos.control.data.RecordingResponseEvidence.RESPONSE_RECEIVED -> R.string.recording_response_received
            dev.openeos.control.data.RecordingResponseEvidence.UNKNOWN -> R.string.recording_response_unknown
            dev.openeos.control.data.RecordingResponseEvidence.REJECTED -> R.string.recording_response_rejected
            else -> R.string.recording_response_not_sent
        })
        val observation = stringResource(when (recordingReceipt.observation?.takeIf { recordingReceipt.canPublish }?.recording) {
            true -> R.string.recording_observed_active
            false -> R.string.recording_observed_stopped
            null -> R.string.recording_observed_unavailable
        })
        PersistentCameraWarning(stringResource(R.string.recording_receipt_details,
            stringResource(if (recordingReceipt.command == dev.openeos.control.data.RecordingCommand.START)
                R.string.start_recording else R.string.stop_recording), response, observation),
            onRefresh = onRefresh,
            refreshEnabled = state.info != null && !state.isBusy(CameraOperation.STATUS) && !state.isBusy(CameraOperation.RECORDING),
            onStopRecording = onStopRecording.takeIf { state.recordingStopAvailable },
            stopEnabled = state.info != null && !state.isBusy(CameraOperation.RECORDING))
    }
    if (recordingReceipt == null && state.pendingRecordingCommand != null && !state.shutterReleaseUnconfirmed) {
        PersistentCameraWarning(
            stringResource(when {
                state.recordingCommandUnconfirmed -> R.string.recording_command_unconfirmed
                state.pendingRecordingCommand == dev.openeos.control.data.RecordingCommand.START -> R.string.recording_start_pending
                else -> R.string.recording_stop_pending
            }),
            onRefresh = onRefresh,
            refreshEnabled = state.connected && !state.isBusy(CameraOperation.STATUS) && !state.isBusy(CameraOperation.RECORDING),
        )
    }
    ErrorBanner(
        when {
            // A permitted status refresh clears transient errors, not this saved owner's
            // release duty. Keep its guidance measurable and non-dismissible until Stop.
            state.bridgeBulbStopRequired -> when {
                state.bridgeBulbStopPending -> CameraAppError.BRIDGE_BULB_STOP_PENDING.messageToken
                state.bridgeBulbStartPending -> CameraAppError.BRIDGE_BULB_START_PENDING.messageToken
                state.bridgeBulbUnconfirmed ->
                    state.error.takeIf { it == CameraAppError.BRIDGE_BULB_OWNERSHIP_UNAVAILABLE.messageToken }
                        ?: CameraAppError.BRIDGE_BULB_RELEASE_REQUIRED.messageToken
                else -> state.error
            }
            state.shutterReleaseUnconfirmed -> stringResource(
                if (state.transport == CameraTransport.DESKTOP_BRIDGE) R.string.bridge_shutter_release_unconfirmed
                else R.string.shutter_release_unconfirmed,
            )
            state.needsLiveViewStopRecovery -> stringResource(R.string.live_view_stop_unconfirmed)
            state.liveViewStopPending -> stringResource(R.string.live_view_stop_pending)
            state.connectionRetirementUnconfirmed -> listOfNotNull(
                stringResource(R.string.shutter_disconnect_warning).takeIf { state.shutterDisconnectWarning },
                stringResource(R.string.live_view_disconnect_warning).takeIf { state.liveViewDisconnectWarning },
                stringResource(R.string.recording_disconnect_warning).takeIf { state.recordingDisconnectWarning },
                stringResource(R.string.connection_retirement_unconfirmed),
            ).joinToString("\n")
            state.error != null && (state.connected || state.connectionRecovery == null) -> state.error
            state.recordingStartNotConfirmed -> stringResource(R.string.recording_start_not_confirmed)
            state.recordingDisconnectWarning -> stringResource(R.string.recording_disconnect_warning)
            state.shutterDisconnectWarning -> stringResource(R.string.shutter_disconnect_warning)
            state.liveViewDisconnectWarning -> stringResource(R.string.live_view_disconnect_warning)
            else -> null
        },
        onDismiss,
        dismissible = !state.bridgeBulbStopRequired && !state.shutterReleaseUnconfirmed &&
            !state.needsLiveViewStopRecovery && !state.liveViewStopPending &&
            !state.connectionRetirementUnconfirmed,
    )
    }
}

@Composable
private fun SystemBarsEffect(immersive: Boolean) {
    val view = LocalView.current
    val activity = view.context as? Activity ?: return
    fun applySystemBars() {
        WindowInsetsControllerCompat(activity.window, view).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
            if (immersive) {
                hide(WindowInsetsCompat.Type.systemBars())
            } else {
                show(WindowInsetsCompat.Type.systemBars())
            }
        }
    }
    DisposableEffect(view, immersive) {
        applySystemBars()
        val focusListener = android.view.ViewTreeObserver.OnWindowFocusChangeListener { hasFocus ->
            if (hasFocus) applySystemBars()
        }
        view.viewTreeObserver.addOnWindowFocusChangeListener(focusListener)
        onDispose {
            if (view.viewTreeObserver.isAlive) {
                view.viewTreeObserver.removeOnWindowFocusChangeListener(focusListener)
            }
        }
    }
}

data class CameraActions(
    val setConnectionTarget: (ConnectionTarget) -> Unit,
    val setBaseUrl: (String) -> Unit,
    val setUsername: (String) -> Unit,
    val setPassword: (String) -> Unit,
    val setBridgeBaseUrl: (String) -> Unit,
    val setBridgeToken: (String) -> Unit,
    val scanDesktopBridge: () -> Unit,
    val selectBridgeCamera: (String) -> Unit,
    val useHttpPreset: () -> Unit,
    val useHttpsPreset: () -> Unit,
    val useSimulatorPreset: () -> Unit,
    val enterOfflinePreview: () -> Unit,
    val openDownloadHistory: () -> Unit = {},
    val openSavedJpegs: () -> Unit = {},
    val openPhotography: () -> Unit = {},
    val connect: () -> Unit,
    val connectBridge: () -> Unit,
    val cancelConnectionAttempt: () -> Unit = {},
    val disconnect: () -> Unit,
    val refresh: () -> Unit,
    val refreshRecordingStatus: () -> Unit = refresh,
    val refreshUsb: () -> Unit,
    val requestUsbPermission: (String) -> Unit,
    val connectUsb: (String, Int, Int) -> Unit,
    val setUiMode: (UiMode) -> Unit,
    val setCaptureMode: (CaptureMode) -> Unit,
    val setHudVisible: (Boolean) -> Unit,
    val setGridVisible: (Boolean) -> Unit,
    val setHistogramVisible: (Boolean) -> Unit = {},
    val setWaveformVisible: (Boolean) -> Unit = {},
    val setZebraThreshold: (Int?) -> Unit = {},
    val setFalseColorEnabled: (Boolean) -> Unit = {},
    val setFocusPeakingEnabled: (Boolean) -> Unit = {},
    val setFrameGuide: (LiveViewFrameGuide) -> Unit = {},
    val setSafeAreaVisible: (Boolean) -> Unit = {},
    val setDesqueeze: (LiveViewDesqueeze) -> Unit = {},
    val loadCubeLut: () -> Unit = {},
    val clearCubeLut: () -> Unit = {},
    val cancelCubeLutImport: () -> Unit = {},
    val setLiveViewTapAction: (LiveViewTapAction) -> Unit,
    val openPicker: (SettingPicker) -> Unit,
    val closePicker: () -> Unit,
    val setIso: (String) -> Unit,
    val setShutter: (String) -> Unit,
    val setAperture: (String) -> Unit,
    val setWhiteBalance: (String) -> Unit,
    val setCameraSetting: (String, String) -> Unit,
    val submitShootingSetting: ((ShootingSettingDraft) -> Unit)? = null,
    val cancelShootingSetting: (String) -> Unit = {},
    val recoverShootingSetting: (String) -> Unit = {},
    val createDirectory: (String) -> Unit = {},
    val setFileNaming: (CameraFileNamingField, String) -> Unit = { _, _ -> },
    val submitCaptureConfiguration: ((CaptureConfigurationDraft) -> Unit)? = null,
    val cancelCaptureConfiguration: (String) -> Unit = {},
    val recoverCaptureConfiguration: (String) -> Unit = {},
    val submitMaintenance: ((MaintenanceDraft) -> Unit)? = null,
    val cancelMaintenance: (String) -> Unit = {},
    val recoverMaintenance: (String) -> Unit = {},
    val restoreMaintenance: (String) -> Unit = {},
    val syncCameraClock: () -> Unit = {},
    val cleanSensor: (Boolean) -> Unit = {},
    val sleepCamera: () -> Unit = {},
    val captureStill: () -> Unit,
    val toggleBulbExposure: () -> Unit = {},
    val retryShutterRelease: () -> Unit = {},
    val autofocus: () -> Unit,
    val startHeldAutofocus: () -> Unit = {},
    val setShutterAutofocus: (Boolean) -> Unit = {},
    val stopHeldAutofocus: () -> Unit = {},
    val retryHeldAutofocusStop: () -> Unit = {},
    val halfPressShutter: () -> Unit,
    val driveFocus: (FocusDriveDirection, FocusDriveStep) -> Unit,
    val setLiveViewMagnification: (LiveViewMagnification) -> Unit,
    val toggleRecording: () -> Unit,
    val tapFocus: (Double, Double) -> Unit,
    val clickWhiteBalance: (Double, Double) -> Unit,
    val openCaptureReview: () -> Unit = {},
    val selectCaptureReview: (Long, String) -> Unit = { _, _ -> },
    val retryCaptureReview: () -> Unit = {},
    val refreshMedia: () -> Unit,
    val setMediaLibraryScope: (MediaLibraryScope) -> Unit = {},
    val setMediaDateRange: (MediaDateRange?) -> Unit = {},
    val setMediaRatingFilter: (MediaRatingFilter) -> Unit = {},
    val setMediaFolderFilter: (MediaFolderFilter) -> Unit = {},
    val cancelMediaLibraryLoad: () -> Unit = {},
    val loadMediaThumbnail: (CameraMediaItem) -> Unit,
    val openMediaPreview: (CameraMediaItem) -> Unit,
    val previewAdjacentMedia: (List<CameraMediaItem>, Int) -> Unit = { _, _ -> },
    val closeMediaPreview: () -> Unit,
    val loadMediaInfo: (CameraMediaItem) -> Unit = {},
    val setMediaProtection: (CameraMediaItem, Boolean) -> Unit = { _, _ -> },
    val setMediaArchived: (CameraMediaItem, Boolean) -> Unit = { _, _ -> },
    val setMediaRating: (CameraMediaItem, Int) -> Unit = { _, _ -> },
    val setMediaRotation: (CameraMediaItem, Int) -> Unit = { _, _ -> },
    val setMediaProtectionBatch: (MediaMetadataSelection, Boolean) -> Unit = { _, _ -> },
    val setMediaArchivedBatch: (MediaMetadataSelection, Boolean) -> Unit = { _, _ -> },
    val setMediaRatingBatch: (MediaMetadataSelection, Int) -> Unit = { _, _ -> },
    val setMediaRotationBatch: (MediaMetadataSelection, Int) -> Unit = { _, _ -> },
    val downloadMedia: (CameraMediaItem) -> Unit,
    val downloadMediaBatch: (List<CameraMediaItem>) -> Unit = {},
    val saveMediaToPhone: (List<CameraMediaItem>) -> Unit = {},
    val enableForegroundJpegImport: () -> Unit = {},
    val stopForegroundJpegImport: () -> Unit = {},
    val acknowledgeForegroundImportCleanupWarning: () -> Unit = {},
    val cancelMediaThumbnail: (CameraMediaItem) -> Unit = {},
    val openInSerein: (List<CameraMediaItem>) -> Unit = {},
    val uploadMedia: () -> Unit = {},
    val deleteMedia: (CameraMediaItem) -> Unit,
    val deleteMediaBatch: (List<CameraMediaItem>) -> Unit = {},
    val cancelMediaDeletion: (MediaDeleteOwner) -> Unit = {},
    val inspectMediaDeletion: (MediaDeleteOwner) -> Unit = {},
    val cancelMediaDownload: () -> Unit,
    val cancelMediaMetadataBatch: (MediaMetadataOwner) -> Unit = {},
    val cancelMediaUpload: () -> Unit = {},
    val refreshLiveView: () -> Unit,
    val restartLiveView: () -> Unit,
    val setAutoRefresh: (Boolean) -> Unit,
    val setRtpAudioEnabled: (Boolean) -> Unit = {},
    val setFps: (Int) -> Unit,
    val setLiveViewSize: (LiveViewSize) -> Unit,
    val setLiveViewSource: (LiveViewSource) -> Unit,
    val setAppLanguage: (AppLanguage) -> Unit,
    val clearError: () -> Unit,
    val setOperatorConfirmation: (CameraFeature, Boolean) -> Unit = { _, _ -> },
)
