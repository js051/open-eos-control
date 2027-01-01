package dev.openeos.control.ui

import android.content.ActivityNotFoundException
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Matrix
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.Locales
import androidx.compose.ui.test.WindowInsets
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.text.intl.LocaleList
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.text.TextLayoutResult
import androidx.annotation.StringRes
import androidx.core.graphics.Insets
import androidx.core.view.WindowInsetsCompat
import dev.openeos.control.R
import dev.openeos.control.data.CameraCapabilityEvidence
import dev.openeos.control.data.CameraCapabilities
import dev.openeos.control.data.CameraFeature
import dev.openeos.control.data.CameraFileNaming
import dev.openeos.control.data.ConnectionFailureReason
import dev.openeos.control.data.CameraFileNamingField
import dev.openeos.control.data.CameraInfo
import dev.openeos.control.data.CameraIntegerRange
import dev.openeos.control.data.CameraMediaItem
import dev.openeos.control.data.CameraMediaTransferProgress
import dev.openeos.control.data.CameraStatus
import dev.openeos.control.data.CameraTemperatureStatus
import dev.openeos.control.data.CameraSettingControl
import dev.openeos.control.data.CameraSettingInputKind
import dev.openeos.control.data.CapabilityMatrix
import dev.openeos.control.data.DesktopBridgeCamera
import dev.openeos.control.data.ExposureState
import dev.openeos.control.data.FocusDriveDirection
import dev.openeos.control.data.FocusDriveStep
import dev.openeos.control.data.LiveViewCapabilities
import dev.openeos.control.data.LiveViewMagnification
import dev.openeos.control.data.LiveViewSource
import dev.openeos.control.data.NativeLiveViewAudioStatus
import dev.openeos.control.data.UsbCameraDevice
import dev.openeos.control.data.UsbCameraInterface
import dev.openeos.control.data.UsbPtpDiagnostics
import androidx.test.services.storage.TestStorage
import org.junit.Rule
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

class CameraScreensTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun maintenanceHoldKeepsReviewVisibleWithoutASecondCameraAction() {
        var opened: SettingPicker? = null
        compose.setContent { MaterialTheme(colorScheme = OpenEosColorScheme) {
            CameraControlScreen(connectedState().copy(maintenanceSuspended = true), noOpActions().copy(openPicker = { opened = it }))
        } }
        compose.onNodeWithTag("maintenance-hold-banner").assertIsDisplayed()
        compose.onNodeWithTag("maintenance-review").performClick()
        compose.runOnIdle { assertEquals(SettingPicker.MORE, opened) }
    }

    @Test fun maintenanceSleepConfirmationCannotSurviveOwnerReplacement() {
        val base = connectedState()
        val capabilities = requireNotNull(base.capabilities)
        val supported = base.copy(activeSettingPicker = SettingPicker.MORE, capabilities = capabilities.copy(
            matrix = capabilities.matrix.copy(supported = capabilities.matrix.supported + CameraFeature.CAMERA_SLEEP)))
        val state = mutableStateOf(supported); var commands = 0
        compose.setContent { MaterialTheme(colorScheme = OpenEosColorScheme) {
            CameraControlScreen(state.value, noOpActions().copy(submitMaintenance = { commands++ }))
        } }
        compose.onNodeWithTag("camera-sleep").performScrollTo().performClick()
        compose.onNodeWithTag("camera-sleep-confirm").assertIsDisplayed()
        compose.runOnIdle { state.value = supported.copy(mediaSessionGeneration = supported.mediaSessionGeneration + 1) }
        compose.onNodeWithTag("camera-sleep-confirm").assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, commands) }
    }

    @Test fun cameraHudTextFitsAfterRotationLocaleAndFontChanges() {
        val bitmap = Bitmap.createBitmap(16, 12, Bitmap.Config.ARGB_8888).apply {
            eraseColor(android.graphics.Color.DKGRAY)
        }
        val base = CameraUiState().withOfflinePreview().copy(previewMode = false, liveViewBitmap = bitmap)
        val readyState = base.copy(status = base.status!!.copy(
            recordableShots = null, storageFreeImages = null, storageFreeBytes = null,
        ))
        val states = listOf(
            readyState,
            base.copy(liveViewFrameRateFps = 30, shutterAutofocus = false,
                status = base.status.copy(batteryLevel = 100, recordableShots = 99_999,
                    exposure = ExposureState("102400", "1/8000", "22", "awb white"))),
            base.copy(captureMode = CaptureMode.VIDEO, liveViewFrameRateFps = 30,
                status = base.status.copy(recording = true, remainingRecordingSeconds = 7_200)),
            base.copy(bulbStartedAtMillis = android.os.SystemClock.elapsedRealtime(),
                status = base.status.copy(mode = "Bulb", bulbExposureActive = true)),
            base.copy(capabilities = base.capabilities!!.copy(heldAutofocusSupported = true),
                status = base.status.copy(exposure = base.status.exposure.copy(whiteBalance = "fluorescent"))),
        )
        val state = mutableStateOf(readyState)
        val size = mutableStateOf(DpSize(360.dp, 800.dp))
        val rotation = mutableFloatStateOf(90f)
        val locale = mutableStateOf(LocaleList("en"))
        val fontScale = mutableFloatStateOf(1.5f)
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.WindowInsets(WindowInsetsCompat.Builder().build())) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(size.value)) {
                    DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(fontScale.floatValue)) {
                        DeviceConfigurationOverride(DeviceConfigurationOverride.Locales(locale.value)) {
                            CompositionLocalProvider(LocalCameraControlTargetRotation provides rotation.floatValue,
                                LocalCameraControlRotation provides rotation.floatValue) {
                                MaterialTheme(colorScheme = OpenEosColorScheme) {
                                    CameraControlScreen(state.value, noOpActions())
                                }
                            }
                        }
                    }
                }
            }
        }
        val failures = mutableListOf<String>()
        val stableTags = listOf("camera-model-status", "battery-status", "storage-status", "fps-control",
            "capture-mode-PHOTO", "capture-mode-VIDEO", "exposure-control-ISO", "exposure-control-SHUTTER",
            "exposure-control-APERTURE", "exposure-control-WHITE_BALANCE")
        val stableBounds = mutableMapOf<Pair<String, String>, androidx.compose.ui.geometry.Rect>()
        for (language in listOf("en", "zh-TW")) {
            for ((name, viewport) in listOf("portrait" to DpSize(360.dp, 800.dp),
                "landscape" to DpSize(800.dp, 360.dp), "tablet" to DpSize(800.dp, 1280.dp))) {
                for (scale in listOf(1.5f, 2f, 1f)) {
                    for (angle in listOf(90f, 180f, 270f, 0f)) {
                        compose.runOnIdle {
                            size.value = viewport; locale.value = LocaleList(language)
                            fontScale.floatValue = scale; rotation.floatValue = angle
                        }
                        for ((case, displayedState) in states.withIndex()) {
                            compose.runOnIdle { state.value = displayedState }
                            compose.waitForIdle()
                            stableTags.forEach { tag ->
                                val bounds = compose.onNodeWithTag(tag).assertIsDisplayed()
                                    .assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
                                    .fetchSemanticsNode().boundsInRoot
                                val previous = stableBounds.getOrPut(name to tag) { bounds }
                                assertEquals("Stable $tag at $language/$name/$scale/$angle/$case", previous, bounds)
                            }
                            compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult),
                                useUnmergedTree = true).fetchSemanticsNodes().forEach { node ->
                                val results = mutableListOf<TextLayoutResult>()
                                node.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(results)
                                results.forEach { result ->
                                    if (result.hasVisualOverflow || (0 until result.lineCount).any(result::isLineEllipsized)) {
                                        failures += "$language/$name/$scale/$angle/$case: ${result.layoutInput.text} ${result.layoutInput.style.fontSize} ${result.size}"
                                    }
                                    Regex("[0-9][0-9,:./%]*").findAll(result.layoutInput.text.text).forEach { number ->
                                        if (result.getLineForOffset(number.range.first) != result.getLineForOffset(number.range.last)) {
                                            failures += "$language/$name/$scale/$angle/$case: number split across lines: ${number.value}"
                                        }
                                    }
                                    val quarterTurn = cameraRotationSwapsDimensions(angle)
                                    val width = if (quarterTurn) result.size.height else result.size.width
                                    val height = if (quarterTurn) result.size.width else result.size.height
                                    val visible = node.boundsInRoot
                                    if (visible.width + 1f < width || visible.height + 1f < height) {
                                        failures += "$language/$name/$scale/$angle/$case: parent clips ${result.layoutInput.text}, visible=$visible expected=${width}x$height"
                                    }
                                }
                            }
                        }
                    }
                }
                for (case in listOf(0, 1, 2)) {
                    compose.runOnIdle { rotation.floatValue = 90f; fontScale.floatValue = 2f; state.value = states[case] }
                    val screenshot = compose.onNodeWithTag("camera-control-root").captureToImage().asAndroidBitmap()
                    java.io.File(compose.activity.cacheDir, "hud-text-$language-$name-$case.png").outputStream().use {
                        assertTrue(screenshot.compress(Bitmap.CompressFormat.PNG, 100, it))
                    }
                }
            }
        }
        assertTrue("${failures.size} clipped HUD labels:\n${failures.take(30).joinToString("\n")}", failures.isEmpty())
    }

    @Test fun compactHudKeepsFullWhiteBalanceAndStorageDetailsAccessible() {
        val base = CameraUiState().withOfflinePreview()
        val state = mutableStateOf(base.copy(
            capabilities = base.capabilities!!.copy(whiteBalance = base.capabilities.whiteBalance + "awb white"),
            status = base.status!!.copy(exposure = base.status.exposure.copy(whiteBalance = "awb white")),
        ))
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 800.dp))) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(2f)) {
                    CompositionLocalProvider(LocalCameraControlRotation provides 90f, LocalCameraControlTargetRotation provides 90f) {
                        MaterialTheme(colorScheme = OpenEosColorScheme) {
                            CameraControlScreen(state.value, noOpActions().copy(
                                openPicker = { state.value = state.value.copy(activeSettingPicker = it) },
                                closePicker = { state.value = state.value.copy(activeSettingPicker = null) },
                                setCaptureMode = { state.value = state.value.copy(captureMode = it) },
                            ))
                        }
                    }
                }
            }
        }
        compose.onNodeWithText(resourceText(R.string.camera_value_awb_white_compact)).assertIsDisplayed()
        compose.onNodeWithContentDescription("${resourceText(R.string.white_balance)}: ${resourceText(R.string.camera_value_awb_white)}")
            .performClick()
        compose.onAllNodesWithText(resourceText(R.string.camera_value_awb_white)).fetchSemanticsNodes().let {
            assertTrue("The picker retains the complete white balance label", it.isNotEmpty())
        }
        compose.runOnIdle { state.value = state.value.copy(activeSettingPicker = null) }
        compose.onNodeWithTag("storage-status").performClick()
        compose.onNodeWithTag("camera-status-dialog-rotation", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("camera-status-storage-detail", useUnmergedTree = true).performScrollTo()
        compose.onNode(hasText("2,418", substring = true) and
            hasAnyAncestor(hasTestTag("camera-status-dialog-rotation")), useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithContentDescription(resourceText(R.string.dismiss)).performScrollTo().performClick()
        compose.onNodeWithTag("capture-mode-VIDEO").performClick().assertIsSelected()
        compose.onNodeWithTag("capture-mode-PHOTO").performClick().assertIsSelected()
        compose.onNodeWithTag("fps-control").performClick()
        compose.runOnIdle { assertEquals(SettingPicker.LIVE_VIEW, state.value.activeSettingPicker) }
    }

    @Test fun allKnownWhiteBalanceHudLabelsFitAtLargeFontWithFullDescriptions() {
        val base = CameraUiState().withOfflinePreview()
        val state = mutableStateOf(base)
        val locale = mutableStateOf(LocaleList("en"))
        val rotation = mutableFloatStateOf(0f)
        var expectedDescription = ""
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 800.dp))) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(2f)) {
                    DeviceConfigurationOverride(DeviceConfigurationOverride.Locales(locale.value)) {
                        CompositionLocalProvider(LocalCameraControlRotation provides rotation.floatValue,
                            LocalCameraControlTargetRotation provides rotation.floatValue) {
                            MaterialTheme(colorScheme = OpenEosColorScheme) {
                                val description = "${androidx.compose.ui.res.stringResource(R.string.white_balance)}: " +
                                    localizedCameraValue("whitebalance", state.value.status!!.exposure.whiteBalance)
                                SideEffect { expectedDescription = description }
                                ExposureStrip(state.value, noOpActions())
                            }
                        }
                    }
                }
            }
        }
        val values = listOf("auto", "daylight", "shade", "shadow", "cloudy", "tungsten", "fluorescent",
            "flash", "manual", "manual 2", "manual 3", "manual 4", "manual 5", "one push auto",
            "color temperature", "custom wb 1", "custom wb 2", "custom wb 3", "custom wb 4", "custom wb 5", "awb white")
        for (language in listOf("en", "zh-TW")) {
            for (angle in listOf(0f, 90f, 180f, 270f)) {
                for (raw in values) {
                    compose.runOnIdle {
                        locale.value = LocaleList(language); rotation.floatValue = angle
                        state.value = base.copy(status = base.status!!.copy(exposure = base.status.exposure.copy(whiteBalance = raw)))
                    }
                    val nodes = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult),
                        useUnmergedTree = true).fetchSemanticsNodes()
                    assertTrue(nodes.isNotEmpty())
                    compose.onNodeWithContentDescription(expectedDescription).assertIsDisplayed()
                    for (node in nodes) {
                        val results = mutableListOf<TextLayoutResult>()
                        node.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(results)
                        assertTrue("$language/$angle/$raw clipped", results.all { result ->
                            !result.hasVisualOverflow && (0 until result.lineCount).none(result::isLineEllipsized)
                        })
                    }
                }
            }
        }
    }

    @Test fun shutterAfSettingIsAccessibleAndDisabledDuringOperations() {
        val state = mutableStateOf(CameraUiState().withOfflinePreview().copy(activeSettingPicker = SettingPicker.MORE))
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) {
                CameraControlScreen(state.value, noOpActions().copy(
                    setShutterAutofocus = { state.value = state.value.copy(shutterAutofocus = it) },
                ))
            }
        }
        val toggle = compose.onNodeWithTag("shutter-autofocus-setting")
        toggle.assertHeightIsAtLeast(48.dp).assertIsOn().performClick().assertIsOff()
        compose.runOnIdle { state.value = state.value.copy(pendingOperations = setOf(CameraOperation.CAPTURE)) }
        toggle.assertIsNotEnabled().assertIsOff()
        compose.runOnIdle { state.value = state.value.copy(pendingOperations = emptySet(), autofocusHoldState = AutofocusHoldState.RELEASE_FAILED) }
        toggle.assertIsNotEnabled()
    }

    @Test fun shutterAfSettingIsHiddenForVideoBulbAndUnsupportedCamera() {
        val base = CameraUiState().withOfflinePreview().copy(activeSettingPicker = SettingPicker.MORE)
        val state = mutableStateOf(base)
        compose.setContent { MaterialTheme { CameraControlScreen(state.value, noOpActions()) } }
        compose.onNodeWithTag("shutter-autofocus-setting").assertExists()
        for (hidden in listOf(
            base.copy(captureMode = CaptureMode.VIDEO),
            base.copy(capabilities = base.capabilities!!.copy(advancedSettings = emptyList()), status = base.status!!.copy(mode = "Bulb")),
            base.copy(capabilities = base.capabilities.copy(shutterAutofocusSupported = false)),
            base.copy(capabilities = base.capabilities.copy(matrix = CapabilityMatrix(supported = emptySet()))),
        )) {
            compose.runOnIdle { state.value = hidden }
            compose.onNodeWithTag("shutter-autofocus-setting").assertDoesNotExist()
        }
    }

    @Test fun shutterAfLayoutFitsLargeTextAndRotatedPhoneAndTablet() {
        compose.activityRule.scenario.onActivity {
            it.enableEdgeToEdge()
            androidx.core.view.WindowCompat.getInsetsController(it.window, it.window.decorView)
                .hide(WindowInsetsCompat.Type.systemBars())
        }
        val size = mutableStateOf(DpSize(360.dp, 800.dp))
        val rotation = mutableFloatStateOf(0f)
        val language = mutableStateOf("en")
        val fixtureInsets = mutableStateOf(WindowInsetsCompat.Builder().build())
        val state = mutableStateOf(CameraUiState().withOfflinePreview().copy(shutterAutofocus = false))
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.WindowInsets(fixtureInsets.value)) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(size.value)) {
                    val density = LocalDensity.current
                    val cutout = with(density) { 32.dp.roundToPx() }
                    SideEffect {
                        fixtureInsets.value = WindowInsetsCompat.Builder()
                            .setInsets(WindowInsetsCompat.Type.displayCutout(),
                                if (size.value.width > size.value.height) Insets.of(cutout, 0, 0, 0) else Insets.of(0, cutout, 0, 0))
                            .build()
                    }
                    DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(1.5f)) {
                        DeviceConfigurationOverride(DeviceConfigurationOverride.Locales(LocaleList(language.value))) {
                            CompositionLocalProvider(LocalCameraControlRotation provides rotation.floatValue,
                                LocalCameraControlTargetRotation provides rotation.floatValue) {
                                MaterialTheme(colorScheme = OpenEosColorScheme) { CameraControlScreen(state.value, noOpActions()) }
                            }
                        }
                    }
                }
            }
        }
        fun snapshot(stem: String) {
            val image = compose.onNodeWithTag("camera-control-root").captureToImage().asAndroidBitmap()
            java.io.File(compose.activity.cacheDir, "$stem.png").outputStream().use {
                assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        }
        for ((index, viewport) in listOf(DpSize(360.dp, 800.dp), DpSize(800.dp, 360.dp), DpSize(800.dp, 1280.dp)).withIndex()) {
            compose.runOnIdle { size.value = viewport; language.value = if (index == 0) "en" else "zh-TW" }
            for (degrees in listOf(0f, 90f, 180f, -90f)) {
                compose.runOnIdle { rotation.floatValue = degrees }
                val button = compose.onNodeWithTag("capture-button", useUnmergedTree = true)
                button.assertIsDisplayed().assertHeightIsAtLeast(48.dp)
                val indicator = compose.onNodeWithTag("shutter-af-off-indicator", useUnmergedTree = true)
                indicator.assertIsDisplayed()
                val outer = button.fetchSemanticsNode().boundsInRoot
                val inner = indicator.fetchSemanticsNode().boundsInRoot
                assertTrue("AF indicator must fit inside shutter", inner.left >= outer.left && inner.top >= outer.top &&
                    inner.right <= outer.right && inner.bottom <= outer.bottom)
            }
            snapshot("shutter-af-off-$index")
            compose.runOnIdle { state.value = state.value.copy(activeSettingPicker = SettingPicker.MORE) }
            compose.onNodeWithTag("shutter-autofocus-setting").assertIsDisplayed().assertIsOff()
            snapshot("shutter-af-sheet-$index")
            compose.runOnIdle { state.value = state.value.copy(activeSettingPicker = null) }
        }
    }

    @Test fun heldAfGestureSurvivesRecompositionAndReleasesOnUpOrCancel() {
        val base = connectedState()
        val state = mutableStateOf(base.copy(capabilities = base.capabilities!!.copy(heldAutofocusSupported = true)))
        var starts = 0
        var stops = 0
        var timed = 0
        val actions = noOpActions().copy(
            startHeldAutofocus = { starts++; state.value = state.value.copy(autofocusHoldState = AutofocusHoldState.HOLDING) },
            stopHeldAutofocus = { stops++; state.value = state.value.copy(autofocusHoldState = AutofocusHoldState.IDLE) },
            autofocus = { timed++ },
        )
        compose.setContent {
            val platformWindow = LocalWindowInfo.current
            val window = remember(platformWindow) {
                // Pointer/recomposition behavior is independent of emulator window transitions.
                // Focus-loss safety is exercised separately below.
                object : WindowInfo by platformWindow {
                    override val isWindowFocused = true
                }
            }
            CompositionLocalProvider(LocalWindowInfo provides window) {
                MaterialTheme { CameraAutofocusButton(state.value, actions) }
            }
        }
        compose.runOnIdle { assertEquals(0, starts); assertEquals(0, stops) }
        val button = compose.onNodeWithTag("held-autofocus")
        button.assertHeightIsAtLeast(48.dp).performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(1_000)
        compose.runOnIdle { assertEquals(1, starts); assertEquals(0, stops) }
        button.performTouchInput { up() }
        compose.runOnIdle { assertEquals(1, stops); assertEquals(0, timed) }
        button.performTouchInput { down(center) }
        button.performTouchInput { cancel() }
        compose.runOnIdle { assertEquals(2, starts); assertEquals(2, stops) }
        button.performSemanticsAction(SemanticsActions.OnClick) { it() }
        compose.runOnIdle { assertEquals(1, timed); assertEquals(2, starts) }
    }

    @Test fun heldAfWindowFocusLossReleasesWithoutRestartingOnReturn() {
        val base = connectedState()
        val state = mutableStateOf(base.copy(capabilities = base.capabilities!!.copy(heldAutofocusSupported = true)))
        val focused = mutableStateOf(false)
        var starts = 0
        var stops = 0
        val actions = noOpActions().copy(
            startHeldAutofocus = { starts++; state.value = state.value.copy(autofocusHoldState = AutofocusHoldState.HOLDING) },
            stopHeldAutofocus = { stops++; state.value = state.value.copy(autofocusHoldState = AutofocusHoldState.IDLE) },
        )
        compose.setContent {
            val platformWindow = LocalWindowInfo.current
            val window = remember(platformWindow) {
                object : WindowInfo by platformWindow {
                    override val isWindowFocused: Boolean get() = focused.value
                }
            }
            CompositionLocalProvider(LocalWindowInfo provides window) {
                MaterialTheme { CameraAutofocusButton(state.value, actions) }
            }
        }
        compose.runOnIdle { assertEquals(1, stops); assertEquals(0, starts); focused.value = true }
        val button = compose.onNodeWithTag("held-autofocus")
        button.performTouchInput { down(center) }
        compose.runOnIdle { assertEquals(1, starts); assertEquals(1, stops); focused.value = false }
        compose.runOnIdle {
            assertEquals(2, stops)
            assertEquals(AutofocusHoldState.IDLE, state.value.autofocusHoldState)
            focused.value = true
        }
        compose.runOnIdle { assertEquals(1, starts); assertEquals(2, stops) }
        button.performTouchInput { up() }
        compose.runOnIdle { assertEquals(1, starts) }
    }

    @Test fun heldAfDisposalReleasesAndFailedStopOnlyRetries() {
        val base = connectedState()
        val state = mutableStateOf(base.copy(capabilities = base.capabilities!!.copy(heldAutofocusSupported = true)))
        val shown = mutableStateOf(true)
        var stops = 0
        var retries = 0
        var starts = 0
        val actions = noOpActions().copy(startHeldAutofocus = { starts++ }, stopHeldAutofocus = { stops++ },
            retryHeldAutofocusStop = { retries++ })
        compose.setContent { if (shown.value) MaterialTheme { CameraAutofocusButton(state.value, actions) } }
        compose.onNodeWithTag("held-autofocus").performTouchInput { down(center) }
        compose.runOnIdle { shown.value = false }
        compose.runOnIdle { assertTrue(stops >= 1); assertEquals(1, starts) }
        compose.runOnIdle { state.value = state.value.copy(autofocusHoldState = AutofocusHoldState.RELEASE_FAILED); shown.value = true }
        compose.onNodeWithTag("held-autofocus").performTouchInput { up() }
        compose.onNodeWithContentDescription(resourceText(R.string.retry_af_stop)).performClick()
        compose.runOnIdle { assertEquals(1, retries); assertEquals(1, starts) }
    }

    @Test fun focusReleaseRecoveryRemainsVisibleWithoutHeldCapabilityAcrossViewports() {
        val base = connectedState()
        val bitmap = Bitmap.createBitmap(16, 12, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.DKGRAY) }
        val state = mutableStateOf(base.copy(autofocusHoldState = AutofocusHoldState.RELEASE_FAILED,
            liveViewBitmap = bitmap, pendingOperations = setOf(CameraOperation.FOCUS),
            capabilities = base.capabilities!!.copy(heldAutofocusSupported = false,
                matrix = CapabilityMatrix(supported = base.capabilities.matrix.supported + CameraFeature.STILL_CAPTURE + CameraFeature.LIVE_VIEW))))
        val size = mutableStateOf(DpSize(360.dp, 800.dp))
        val rotation = mutableFloatStateOf(0f)
        val locale = mutableStateOf(LocaleList("en"))
        var starts = 0
        var retries = 0
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.WindowInsets(WindowInsetsCompat.Builder().build())) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(size.value)) {
                    DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(1.5f)) {
                        DeviceConfigurationOverride(DeviceConfigurationOverride.Locales(locale.value)) {
                            CompositionLocalProvider(LocalCameraControlTargetRotation provides rotation.floatValue,
                                LocalCameraControlRotation provides rotation.floatValue) {
                                MaterialTheme { CameraControlScreen(state.value, noOpActions().copy(
                                    startHeldAutofocus = { starts++ }, autofocus = { starts++ },
                                    retryHeldAutofocusStop = { retries++ })) }
                            }
                        }
                    }
                }
            }
        }
        for (language in listOf("en", "zh-TW")) {
            for ((name, viewport) in listOf("portrait" to DpSize(360.dp, 800.dp),
                "landscape" to DpSize(800.dp, 360.dp), "tablet" to DpSize(800.dp, 1280.dp))) {
                for (angle in listOf(0f, 90f, 180f, 270f)) {
                    compose.runOnIdle { size.value = viewport; locale.value = LocaleList(language); rotation.floatValue = angle }
                    val button = compose.onNodeWithTag("held-autofocus").assertIsDisplayed().assertHeightIsAtLeast(48.dp)
                    val bounds = button.fetchSemanticsNode().boundsInRoot
                    val header = compose.onNodeWithTag("camera-overlay-header").fetchSemanticsNode().boundsInRoot
                    val exposure = compose.onNodeWithTag("exposure-control-ISO").fetchSemanticsNode().boundsInRoot
                    assertTrue(bounds.top >= header.bottom)
                    assertTrue(bounds.bottom <= exposure.top)
                    button.performClick()
                }
                val screenshot = compose.onNodeWithTag("camera-control-root").captureToImage().asAndroidBitmap()
                java.io.File(compose.activity.cacheDir, "focus-release-$language-$name.png").outputStream().use {
                    assertTrue(screenshot.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
            }
        }
        compose.runOnIdle { assertEquals(0, starts); assertEquals(24, retries)
            state.value = state.value.copy(autofocusHoldState = AutofocusHoldState.RELEASING) }
        compose.onNodeWithTag("held-autofocus").assertIsDisplayed().assertIsNotEnabled()
        compose.runOnIdle { state.value = state.value.copy(autofocusHoldState = AutofocusHoldState.IDLE, pendingOperations = emptySet()) }
        compose.onNodeWithTag("held-autofocus").assertDoesNotExist()
    }

    @Test fun heldAfRequiresExplicitCapabilityAndDoesNotOverlapZoomAcrossViewports() {
        compose.runOnIdle { compose.activity.enableEdgeToEdge() }
        val base = connectedState()
        val state = mutableStateOf(base)
        val size = mutableStateOf(DpSize(360.dp, 800.dp))
        val rotation = mutableFloatStateOf(0f)
        val systemBarsVisible = mutableStateOf(false)
        val fixtureInsets = mutableStateOf(WindowInsetsCompat.Builder().build())
        compose.setContent {
            // Keep the Android View boundary outside density/configuration overrides.
            DeviceConfigurationOverride(DeviceConfigurationOverride.WindowInsets(fixtureInsets.value)) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(size.value)) {
                    // ForcedSize changes density; host insets no longer describe this viewport.
                    val density = LocalDensity.current
                    val cutout = with(density) { 32.dp.roundToPx() }
                    val insets = WindowInsetsCompat.Builder()
                        .setInsets(WindowInsetsCompat.Type.displayCutout(),
                            if (size.value.width > size.value.height) Insets.of(cutout, 0, 0, 0)
                            else Insets.of(0, cutout, 0, 0))
                        .setInsets(WindowInsetsCompat.Type.systemBars(),
                            if (systemBarsVisible.value) with(density) { Insets.of(0, 32.dp.roundToPx(), 0, 48.dp.roundToPx()) }
                            else Insets.NONE)
                        .build()
                    SideEffect { fixtureInsets.value = insets }
                    DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(1.5f)) {
                        DeviceConfigurationOverride(DeviceConfigurationOverride.Locales(LocaleList("zh-TW"))) {
                            CompositionLocalProvider(LocalCameraControlTargetRotation provides rotation.floatValue,
                                LocalCameraControlRotation provides rotation.floatValue) {
                                MaterialTheme { CameraControlScreen(state.value, noOpActions()) }
                            }
                        }
                    }
                }
            }
        }
        compose.onNodeWithTag("held-autofocus").assertDoesNotExist()
        compose.runOnIdle {
            val bitmap = Bitmap.createBitmap(16, 12, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.DKGRAY) }
            state.value = base.copy(liveViewBitmap = bitmap, capabilities = base.capabilities!!.copy(heldAutofocusSupported = true,
                matrix = CapabilityMatrix(supported = base.capabilities.matrix.supported + CameraFeature.LIVE_VIEW_MAGNIFICATION + CameraFeature.STILL_CAPTURE),
                liveView = base.capabilities.liveView.copy(magnifications = listOf(LiveViewMagnification.X1, LiveViewMagnification.X5))))
        }
        for ((name, viewport) in listOf("portrait" to DpSize(360.dp, 800.dp), "landscape" to DpSize(800.dp, 360.dp),
            "tablet" to DpSize(800.dp, 1280.dp), "portrait-bars" to DpSize(360.dp, 800.dp))) {
            for (angle in listOf(0f, 90f, 180f, 270f)) {
                compose.runOnIdle { size.value = viewport; rotation.floatValue = angle; systemBarsVisible.value = name == "portrait-bars" }
                val root = compose.onNodeWithTag("camera-control-root").fetchSemanticsNode()
                val focus = compose.onNodeWithTag("held-autofocus").fetchSemanticsNode()
                println("held-af viewport=$name angle=$angle root=${root.boundsInRoot} density=${root.layoutInfo.density} af=${focus.boundsInRoot}")
                with(root.layoutInfo.density) {
                    assertEquals("Viewport width for $name", viewport.width.toPx(), root.boundsInRoot.width, 1f)
                    assertEquals("Viewport height for $name", viewport.height.toPx(), root.boundsInRoot.height, 1f)
                }
                val af = compose.onNodeWithTag("held-autofocus").assertIsDisplayed().assertHeightIsAtLeast(48.dp).fetchSemanticsNode().boundsInRoot
                val zoom = compose.onNodeWithTag("live-view-magnification").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                assertFalse("AF and zoom touch targets must not overlap", af.overlaps(zoom))
                val header = compose.onNodeWithTag("camera-overlay-header").fetchSemanticsNode().boundsInRoot
                val exposure = compose.onNodeWithTag("exposure-control-ISO").fetchSemanticsNode().boundsInRoot
                val safe = fixtureInsets.value.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
                assertTrue("Header respects left inset", header.left >= root.boundsInRoot.left + safe.left)
                assertTrue("Header respects top inset", header.top >= root.boundsInRoot.top + safe.top)
                assertTrue("AF stays below header", af.top >= header.bottom)
                assertTrue("AF stays above exposure strip", af.bottom <= exposure.top)
            }
            val screenshot = compose.onNodeWithTag("camera-control-root").captureToImage().asAndroidBitmap()
            java.io.File(compose.activity.cacheDir, "held-af-$name.png").outputStream().use {
                assertTrue(screenshot.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        }
    }

    @Test
    fun liveViewInterlockStillAllowsActiveBulbExposureToBeReleased() {
        lateinit var viewModel: CameraViewModel
        compose.runOnIdle {
            viewModel = CameraViewModel()
            viewModel.enterOfflinePreview()
            viewModel.setCameraSetting("shootingmode", "Bulb")
        }
        compose.waitUntil(5_000) { viewModel.uiState.value.bulbMode && !viewModel.uiState.value.busy }
        compose.runOnIdle { viewModel.toggleBulbExposure() }
        compose.waitUntil(5_000) {
            viewModel.uiState.value.bulbExposureActive && !viewModel.uiState.value.isBusy(CameraOperation.CAPTURE)
        }
        compose.runOnIdle {
            viewModel.setLiveViewAutoRefresh(false)
            viewModel.toggleBulbExposure()
        }
        compose.waitUntil(5_000) { !viewModel.uiState.value.bulbExposureActive }
        compose.runOnIdle { viewModel.disconnect() }
    }

    @Test
    fun cameraFocusTelemetryDoesNotOverlayOfflinePausedOrMissingImages() {
        val info = dev.openeos.control.data.CameraFocusInfo(
            listOf(dev.openeos.control.data.CameraFocusFrame(0.25f, 0.25f, 0.75f, 0.75f,
                dev.openeos.control.data.CameraFocusStatus.FOCUSED, dev.openeos.control.data.CameraFocusFrameKind.FACE)),
            1, 4f / 3f,
        )
        val bitmap = Bitmap.createBitmap(16, 12, Bitmap.Config.ARGB_8888)
        val state = mutableStateOf(CameraUiState(cameraFocusInfo = info, cameraFocusInfoAtMillis = System.currentTimeMillis(), liveViewAspectRatio = 4f / 3f))
        compose.setContent { MaterialTheme { LiveViewFrame(state.value, noOpActions(), Modifier.fillMaxSize()) } }
        compose.onNodeWithTag("camera-focus-frames").assertDoesNotExist()
        compose.runOnIdle { state.value = state.value.copy(liveViewBitmap = bitmap, previewMode = true) }
        compose.onNodeWithTag("camera-focus-frames").assertDoesNotExist()
        compose.runOnIdle { state.value = state.value.copy(previewMode = false, liveViewAutoRefresh = false) }
        compose.onNodeWithTag("camera-focus-frames").assertDoesNotExist()
        compose.runOnIdle { state.value = state.value.copy(liveViewAutoRefresh = true, cameraFocusInfoAtMillis = System.currentTimeMillis()) }
        compose.onNodeWithTag("camera-focus-frames").assertIsDisplayed()
    }

    @Test
    fun focusIndicatorUsesOpenCornersAndDoesNotSignalUnconfirmedSuccess() {
        compose.setContent {
            Box(Modifier.fillMaxSize()) {
                FocusIndicator(FocusPoint(0.5, 0.5), FocusFeedback.ACCEPTED, 3f / 2f)
            }
        }
        compose.onNodeWithContentDescription(resourceText(R.string.focus_command_accepted)).assertIsDisplayed()
        val frame = compose.onNodeWithTag("focus-indicator").captureToImage().asAndroidBitmap()
        var cyanPixels = 0
        var greenPixels = 0
        for (y in 0 until frame.height) {
            for (x in 0 until frame.width) {
                val pixel = frame.getPixel(x, y)
                val red = android.graphics.Color.red(pixel)
                val green = android.graphics.Color.green(pixel)
                val blue = android.graphics.Color.blue(pixel)
                if (green > red + 50 && blue > red + 50) cyanPixels++
                if (green > red + 50 && green > blue + 50) greenPixels++
            }
        }
        assertTrue("Visible cyan focus corners", cyanPixels > 20)
        assertEquals("No unconfirmed green success", 0, greenPixels)
        assertTrue("Focus marker must remain sparse", cyanPixels < frame.width * frame.height / 50)
        java.io.File(compose.activity.cacheDir, "focus-corners-accepted.png").outputStream().use {
            assertTrue(frame.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
    }

    @Test
    fun disconnectedStateShowsDedicatedConnectionScreen() {
        compose.setContent { MaterialTheme { ConnectionScreen(CameraUiState(), noOpActions()) } }
        compose.onNodeWithText(resourceText(R.string.connect_title)).assertIsDisplayed()
        compose.onNodeWithText(resourceText(R.string.ccapi_setup_hint)).assertIsDisplayed()
        compose.onNodeWithText(resourceText(R.string.preview_interface)).assertIsDisplayed()
        compose.onNodeWithText(resourceText(R.string.connect)).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun simulatorConnectionDoesNotSuggestPhysicalCameraPairing() {
        compose.setContent {
            MaterialTheme { ConnectionScreen(CameraUiState(ccapiSimulatorMode = true), noOpActions()) }
        }
        compose.onNodeWithText(resourceText(R.string.ccapi_setup_hint)).assertDoesNotExist()
        compose.onNodeWithText(resourceText(R.string.connect)).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun readyCanonPtpDeviceOffersRealUsbConnectAction() {
        var selectedDevice: Triple<String, Int, Int>? = null
        val device = UsbCameraDevice(
            deviceName = "usb-r6m3",
            manufacturerName = "Canon",
            productName = "EOS R6 Mark III",
            vendorId = 0x04A9,
            productId = 0x1234,
            deviceClass = 0,
            deviceSubclass = 0,
            deviceProtocol = 0,
            hasPermission = true,
            interfaces = listOf(
                UsbCameraInterface(
                    id = 0,
                    interfaceClass = 6,
                    interfaceSubclass = 1,
                    interfaceProtocol = 1,
                    endpoints = emptyList(),
                )
            ),
        )
        val actions = noOpActions().copy(
            connectUsb = { name, vendorId, productId ->
                selectedDevice = Triple(name, vendorId, productId)
            }
        )
        compose.setContent {
            MaterialTheme {
                ConnectionScreen(
                    CameraUiState(usbDiagnostics = UsbPtpDiagnostics(listOf(device))),
                    actions,
                )
            }
        }

        compose.onNodeWithText(resourceText(R.string.connect_usb_camera)).performScrollTo().performClick()

        compose.runOnIdle {
            assertEquals(Triple("usb-r6m3", 0x04A9, 0x1234), selectedDevice)
        }
    }

    @Test
    fun desktopBridgeModeCanScanSelectAndConnectWithoutPersistingTokenUi() {
        var scanRequested = false
        var selectedCamera: String? = null
        var connectRequested = false
        val camera = DesktopBridgeCamera(
            id = "camera-r6m3",
            model = "Canon EOS R6 Mark III",
            port = "usb:001,007",
            engine = "libgphoto2",
        )
        val actions = noOpActions().copy(
            scanDesktopBridge = { scanRequested = true },
            selectBridgeCamera = { selectedCamera = it },
            connectBridge = { connectRequested = true },
        )
        compose.setContent {
            MaterialTheme {
                ConnectionScreen(
                    CameraUiState(
                        connectionTarget = ConnectionTarget.DESKTOP_BRIDGE,
                        bridgeToken = "secret",
                        bridgeCameras = listOf(camera),
                    ),
                    actions,
                )
            }
        }

        compose.onNodeWithText(resourceText(R.string.desktop_bridge_token_hint)).assertIsDisplayed()
        compose.onNodeWithText(resourceText(R.string.scan_desktop_bridge)).performClick()
        compose.onNodeWithText(camera.model).performClick()
        compose.onNodeWithText(resourceText(R.string.connect_desktop_bridge)).performScrollTo().performClick()

        compose.runOnIdle {
            assertTrue(scanRequested)
            assertEquals(camera.id, selectedCamera)
            assertTrue(connectRequested)
        }
    }

    @Test
    fun offlinePreviewShowsCameraControlsWithoutAConnection() {
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) {
                CameraControlScreen(CameraUiState().withOfflinePreview(), noOpActions())
            }
        }

        compose.onNodeWithText(resourceText(R.string.offline_preview)).assertIsDisplayed()
        compose.onNodeWithText("R6 III").assertIsDisplayed()
        compose.onNodeWithContentDescription("Canon EOS R6 Mark III").assertIsDisplayed()
        compose.onNodeWithContentDescription(resourceText(R.string.capture_photo)).assertIsDisplayed()
        compose.onNodeWithText("800").assertIsDisplayed()
        compose.onNodeWithContentDescription(
            compose.activity.resources.getQuantityString(R.plurals.storage_shots_remaining, 2_418, 2_418L)
        ).assertIsDisplayed()
    }

    @Test
    fun videoPreviewShowsExactRemainingRecordingDuration() {
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) {
                CameraControlScreen(
                    CameraUiState().withOfflinePreview().copy(captureMode = CaptureMode.VIDEO),
                    noOpActions(),
                )
            }
        }

        compose.onNodeWithContentDescription(
            resourceText(R.string.recording_time_remaining, "1:58:00"),
        ).assertIsDisplayed()
        compose.onNodeWithText("1:58:00").assertIsDisplayed()
    }

    @Test
    fun videoPlaybackTransportFailureOffersWorkingRecoveryActions() {
        var retryCount = 0
        var downloadCount = 0
        val item = CameraMediaItem("video-1", "MVI_0001.MP4", "video")
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) {
                CameraVideoPlaybackFailureContent(
                    item = item,
                    failure = CameraVideoPlaybackFailure.TRANSFER,
                    downloadEnabled = true,
                    onRetry = { retryCount += 1 },
                    onDownload = { downloadCount += 1 },
                )
            }
        }

        compose.onNodeWithText(resourceText(R.string.media_video_playback_failed, "MP4")).assertIsDisplayed()
        compose.onNodeWithText(resourceText(R.string.retry_media_video)).performClick()
        compose.onNodeWithText(resourceText(R.string.download_original)).performClick()
        compose.runOnIdle {
            assertEquals(1, retryCount)
            assertEquals(1, downloadCount)
        }
    }

    @Test
    fun videoPlaybackCodecFailureNamesContainerAndOmitsIneffectiveRetry() {
        val item = CameraMediaItem("video-1", "MVI_0001.MP4", "video")
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) {
                CameraVideoPlaybackFailureContent(
                    item = item,
                    failure = CameraVideoPlaybackFailure.CODEC,
                    downloadEnabled = true,
                    onRetry = {},
                    onDownload = {},
                )
            }
        }

        compose.onNodeWithText(resourceText(R.string.media_video_codec_unsupported, "MP4")).assertIsDisplayed()
        compose.onAllNodesWithText(resourceText(R.string.retry_media_video)).assertCountEquals(0)
        compose.onNodeWithText(resourceText(R.string.download_original)).assertIsDisplayed()
    }

    @Test
    fun offlinePreviewTapActionDoesNotCoverEmptyState() {
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) {
                CameraControlScreen(CameraUiState().withOfflinePreview(), noOpActions())
            }
        }

        val tapAction = compose
            .onNodeWithContentDescription(resourceText(R.string.tap_action_focus))
            .assertIsDisplayed()
        val tapActionBounds = tapAction
            .fetchSemanticsNode()
            .boundsInRoot
        val emptyStateBounds = compose
            .onNodeWithText(resourceText(R.string.offline_preview))
            .fetchSemanticsNode()
            .boundsInRoot
        val magnificationBounds = compose
            .onNodeWithTag("live-view-magnification")
            .fetchSemanticsNode()
            .boundsInRoot
        val captureReviewBounds = compose
            .onNodeWithTag("capture-review-button")
            .fetchSemanticsNode()
            .boundsInRoot

        assertFalse(
            "Tap action $tapActionBounds overlaps empty state $emptyStateBounds",
            tapActionBounds.overlaps(emptyStateBounds),
        )
        assertFalse(
            "Tap action $tapActionBounds overlaps capture review $captureReviewBounds",
            tapActionBounds.overlaps(captureReviewBounds),
        )
        assertFalse(
            "Magnification $magnificationBounds overlaps empty state $emptyStateBounds",
            magnificationBounds.overlaps(emptyStateBounds),
        )
    }

    @Test
    fun captureReviewShortcutOpensLatestMediaAndSettingsRemainInActionMenu() {
        var captureReviewOpened = false
        var selectedPicker: SettingPicker? = null
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) {
                CameraControlScreen(
                    CameraUiState().withOfflinePreview(),
                    noOpActions().copy(
                        openCaptureReview = { captureReviewOpened = true },
                        openPicker = { selectedPicker = it },
                    ),
                )
            }
        }

        compose.onNodeWithTag("capture-review-button").assertIsDisplayed().performClick()
        compose.runOnIdle { assertTrue(captureReviewOpened) }

        openMoreSettings()
        compose.runOnIdle { assertEquals(SettingPicker.MORE, selectedPicker) }
    }

    @Test
    fun captureReviewShortcutIsDisabledUntilLatestMediaArrives() {
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) {
                CameraControlScreen(
                    CameraUiState().withOfflinePreview().copy(captureReviewItem = null),
                    noOpActions(),
                )
            }
        }

        compose.onNodeWithTag("capture-review-button").assertIsDisplayed().assertIsNotEnabled()
    }

    @Test
    fun offlineCaptureReviewViewerUsesAnExplicitPlaceholderInsteadOfCameraFailure() {
        val state = CameraUiState().withOfflinePreview()
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) {
                MediaScreen(
                    state.copy(mediaPreviewItem = state.captureReviewItem),
                    noOpActions(),
                )
            }
        }

        compose.onNodeWithText(resourceText(R.string.offline_media_preview_placeholder)).assertIsDisplayed()
        compose.onAllNodesWithText(resourceText(R.string.media_preview_unavailable)).assertCountEquals(0)
    }

    @Test
    fun portraitPhoneSizeKeepsPrimaryCameraControlsVisible() {
        compose.setContent {
            DeviceConfigurationOverride(
                DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 800.dp)),
            ) {
                MaterialTheme(colorScheme = OpenEosColorScheme) {
                    CameraControlScreen(CameraUiState().withOfflinePreview(), noOpActions())
                }
            }
        }

        assertPrimaryCameraControlsVisible()
        compose.onNodeWithTag("offline-preview-stacked", useUnmergedTree = true).assertExists()
        compose.onAllNodesWithTag("offline-preview-inline", useUnmergedTree = true).assertCountEquals(0)
    }

    @Test
    fun landscapePhoneSizeKeepsTheSameCameraControlLayout() {
        compose.setContent {
            DeviceConfigurationOverride(
                DeviceConfigurationOverride.WindowInsets(
                    WindowInsetsCompat.Builder().build(),
                ),
            ) {
                DeviceConfigurationOverride(
                    DeviceConfigurationOverride.ForcedSize(DpSize(800.dp, 360.dp)),
                ) {
                    MaterialTheme(colorScheme = OpenEosColorScheme) {
                        CameraControlScreen(CameraUiState().withOfflinePreview(), noOpActions())
                    }
                }
            }
        }

        saveVisualSnapshot(
            stem = "camera-control-landscape-en",
            nodeTag = "camera-control-root",
        )
        assertPrimaryCameraControlsVisible()
        val exposureCenters = listOf(
            "exposure-control-ISO",
            "exposure-control-SHUTTER",
            "exposure-control-APERTURE",
            "exposure-control-WHITE_BALANCE",
        ).map { tag -> compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot.center.y }
        assertTrue(
            "Exposure controls must remain in one stable row instead of switching to a landscape grid",
            exposureCenters.max() - exposureCenters.min() < 1f,
        )
        val previewHintBounds = compose
            .onNodeWithText(resourceText(R.string.offline_preview_hint))
            .fetchSemanticsNode()
            .boundsInRoot
        val exposureBounds = compose
            .onNodeWithTag("exposure-control-ISO")
            .fetchSemanticsNode()
            .boundsInRoot
        assertTrue(
            "Landscape preview content must stay above the fixed exposure controls",
            previewHintBounds.bottom <= exposureBounds.top,
        )
    }

    @Test
    fun safeDrawingInsetsKeepTheFixedCameraControlsInsideTheUsableWindow() {
        val insets = WindowInsetsCompat.Builder()
            .setInsets(
                WindowInsetsCompat.Type.systemBars(),
                Insets.of(0, 24, 0, 48),
            )
            .setInsets(
                WindowInsetsCompat.Type.displayCutout(),
                Insets.of(16, 0, 0, 0),
            )
            .build()
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.WindowInsets(insets)) {
                DeviceConfigurationOverride(
                    DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 800.dp)),
                ) {
                    MaterialTheme(colorScheme = OpenEosColorScheme) {
                        CameraControlScreen(CameraUiState().withOfflinePreview(), noOpActions())
                    }
                }
            }
        }

        assertPrimaryCameraControlsVisible()
        val root = compose.onNodeWithTag("camera-control-root").fetchSemanticsNode().boundsInRoot
        listOf(
            "camera-overlay-header",
            "exposure-control-ISO",
            "capture-mode-selector",
        ).forEach { tag ->
            val control = compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot
            assertTrue(
                "Safe-area control $tag $control must remain inside the camera root $root",
                control.left >= root.left && control.top >= root.top &&
                    control.right <= root.right && control.bottom <= root.bottom,
            )
        }
    }

    @Test
    fun decodedLiveViewUsesTheSpaceBetweenHeaderAndExposureControls() {
        val frame = Bitmap.createBitmap(3, 2, Bitmap.Config.ARGB_8888)
        compose.setContent {
            DeviceConfigurationOverride(
                DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 800.dp)),
            ) {
                MaterialTheme {
                    CameraControlScreen(
                        connectedState().copy(liveViewBitmap = frame),
                        noOpActions(),
                    )
                }
            }
        }

        val viewport = compose
            .onNodeWithTag("live-view-viewport", useUnmergedTree = true)
            .fetchSemanticsNode()
            .boundsInRoot
        val decodedFrame = compose
            .onNodeWithTag("live-view-decoded-frame", useUnmergedTree = true)
            .fetchSemanticsNode()
            .boundsInRoot
        val header = compose
            .onNodeWithTag("camera-overlay-header")
            .fetchSemanticsNode()
            .boundsInRoot
        val exposure = compose
            .onNodeWithTag("exposure-control-ISO")
            .fetchSemanticsNode()
            .boundsInRoot

        assertTrue("Live View viewport $viewport must start below header $header", viewport.top >= header.bottom)
        assertTrue("Live View viewport $viewport must end above exposure controls $exposure", viewport.bottom <= exposure.top)
        assertTrue(
            "Decoded frame $decodedFrame must stay inside Live View viewport $viewport",
            decodedFrame.left >= viewport.left && decodedFrame.top >= viewport.top &&
                decodedFrame.right <= viewport.right && decodedFrame.bottom <= viewport.bottom,
        )
    }

    @Test
    fun quarterTurnUsesAReadableCameraStateWithoutDroppingCopy() {
        compose.setContent {
            DeviceConfigurationOverride(
                DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 800.dp)),
            ) {
                CompositionLocalProvider(
                    LocalCameraControlRotation provides -90f,
                    LocalCameraControlTargetRotation provides -90f,
                ) {
                    MaterialTheme(colorScheme = OpenEosColorScheme) {
                        CameraControlScreen(CameraUiState().withOfflinePreview(), noOpActions())
                    }
                }
            }
        }

        compose.onNodeWithText(resourceText(R.string.offline_preview_hint)).assertIsDisplayed()
        compose.onNodeWithTag("offline-preview-inline", useUnmergedTree = true).assertExists()
        compose.onAllNodesWithTag("offline-preview-stacked", useUnmergedTree = true).assertCountEquals(0)
        compose.onAllNodesWithTag("offline-preview-title-overflow", useUnmergedTree = true).assertCountEquals(0)
        compose.onAllNodesWithTag("offline-preview-hint-overflow", useUnmergedTree = true).assertCountEquals(0)
        val previewTitleBounds = compose
            .onNodeWithText(resourceText(R.string.offline_preview))
            .fetchSemanticsNode()
            .boundsInRoot
        val previewIconBounds = compose
            .onNodeWithTag("offline-preview-icon", useUnmergedTree = true)
            .fetchSemanticsNode()
            .boundsInRoot
        val previewBounds = compose
            .onNodeWithTag("live-view-frame")
            .fetchSemanticsNode()
            .boundsInRoot
        val previewViewportBounds = compose
            .onNodeWithTag("offline-preview-viewport", useUnmergedTree = true)
            .fetchSemanticsNode()
            .boundsInRoot
        val offlineContentBounds = compose
            .onNodeWithTag("offline-preview-content", useUnmergedTree = true)
            .fetchSemanticsNode()
            .boundsInRoot
        val previewHintBounds = compose
            .onNodeWithText(resourceText(R.string.offline_preview_hint))
            .fetchSemanticsNode()
            .boundsInRoot
        val exposureBounds = compose
            .onNodeWithTag("exposure-control-ISO")
            .fetchSemanticsNode()
            .boundsInRoot
        val headerBounds = compose
            .onNodeWithTag("camera-overlay-header")
            .fetchSemanticsNode()
            .boundsInRoot
        val cameraNameBounds = compose
            .onNodeWithTag("camera-name", useUnmergedTree = true)
            .fetchSemanticsNode()
            .boundsInRoot
        val storageBounds = compose
            .onNodeWithTag("storage-status", useUnmergedTree = true)
            .fetchSemanticsNode()
            .boundsInRoot
        assertTrue(
            "Preview title should rotate with the camera controls: $previewTitleBounds",
            previewTitleBounds.height > previewTitleBounds.width,
        )
        assertTrue(
            "Sideways camera state should keep its icon and short title separated",
            kotlin.math.abs(previewIconBounds.center.y - previewTitleBounds.center.y) > 24f,
        )
        assertTrue(
            "Rotated offline content $offlineContentBounds must stay inside live view $previewBounds",
            offlineContentBounds.left >= previewBounds.left &&
                offlineContentBounds.top >= previewBounds.top &&
                offlineContentBounds.right <= previewBounds.right &&
                offlineContentBounds.bottom <= previewBounds.bottom,
        )
        val density = compose.activity.resources.displayMetrics.density
        assertTrue(
            "Sideways guidance should use the available Live View long axis instead of a narrow fixed width: $previewViewportBounds",
            previewViewportBounds.height >= 360f * density,
        )
        assertTrue(
            "English sideways guidance should remain a compact two-line reading block: $previewHintBounds",
            previewHintBounds.width <= 54f * density,
        )
        assertTrue(
            "The complete offline hint $previewHintBounds must stay inside its readable group $offlineContentBounds",
            previewHintBounds.left >= offlineContentBounds.left &&
                previewHintBounds.top >= offlineContentBounds.top &&
                previewHintBounds.right <= offlineContentBounds.right &&
                previewHintBounds.bottom <= offlineContentBounds.bottom,
        )
        assertTrue(
            "Rotated offline content must stay above exposure controls",
            offlineContentBounds.bottom <= exposureBounds.top,
        )
        listOf(cameraNameBounds, storageBounds).forEach { statusBounds ->
            assertTrue(
                "Rotated status $statusBounds must stay inside header $headerBounds",
                statusBounds.left >= headerBounds.left &&
                    statusBounds.top >= headerBounds.top &&
                    statusBounds.right <= headerBounds.right &&
                    statusBounds.bottom <= headerBounds.bottom,
            )
        }
        val stableSlots = listOf(
            "camera-model-status" to "camera-name",
            "exposure-control-ISO" to "exposure-content-ISO",
            "exposure-control-SHUTTER" to "exposure-content-SHUTTER",
            "exposure-control-APERTURE" to "exposure-content-APERTURE",
            "exposure-control-WHITE_BALANCE" to "exposure-content-WHITE_BALANCE",
            "battery-status" to "battery-status-content",
            "storage-status" to "storage-status-content",
            "fps-control" to "fps-content",
        )
        stableSlots.forEach { (slotTag, contentTag) ->
            val slotBounds = compose.onNodeWithTag(slotTag).fetchSemanticsNode().boundsInRoot
            val contentBounds = compose
                .onNodeWithTag(contentTag, useUnmergedTree = true)
                .fetchSemanticsNode()
                .boundsInRoot
            assertTrue(
                "Rotated content $contentTag $contentBounds must stay inside $slotTag $slotBounds",
                contentBounds.left >= slotBounds.left &&
                    contentBounds.top >= slotBounds.top &&
                    contentBounds.right <= slotBounds.right &&
                    contentBounds.bottom <= slotBounds.bottom,
            )
        }
    }

    @Test
    fun quarterTurnActionMenuRemeasuresFullLabelsWithoutMovingTheCameraLayout() {
        var selectedPicker: SettingPicker? = null
        val menuVisible = mutableStateOf(true)
        compose.setContent {
            DeviceConfigurationOverride(
                DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 800.dp)),
            ) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(1.5f)) {
                    CompositionLocalProvider(
                        LocalCameraControlRotation provides -90f,
                        LocalCameraControlTargetRotation provides -90f,
                    ) {
                        MaterialTheme(colorScheme = OpenEosColorScheme) {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                if (menuVisible.value) {
                                    CameraActionMenuPanel(
                                        state = connectedState(),
                                        actions = noOpActions().copy(openPicker = { selectedPicker = it }),
                                        onDismissRequest = { menuVisible.value = false },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithText(
                resourceText(R.string.language),
                useUnmergedTree = true,
            )
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        listOf(
            R.string.language,
            R.string.debug,
            R.string.disconnect,
        ).forEach { labelResource ->
            val labelBounds = compose
                .onNodeWithText(resourceText(labelResource), useUnmergedTree = true)
                .fetchSemanticsNode()
                .boundsInRoot
            assertTrue(
                "A sideways action label must be rotated for the user's physical viewpoint: $labelBounds",
                labelBounds.height > labelBounds.width,
            )
        }
        listOf(
            "camera-action-language",
            "camera-action-debug",
            "camera-action-disconnect",
        ).forEach { actionTag ->
            compose.onAllNodesWithTag(
                "$actionTag-label-overflow",
                useUnmergedTree = true,
            ).assertCountEquals(0)
        }

        compose.onNodeWithTag("camera-action-language").performClick()
        compose.runOnIdle { assertEquals(SettingPicker.LANGUAGE, selectedPicker) }
        compose.runOnIdle { assertFalse(menuVisible.value) }
        compose.onAllNodesWithText(
            resourceText(R.string.language),
            useUnmergedTree = true,
        ).assertCountEquals(0)
    }

    @Test
    fun quarterTurnKeepsLocalizedCopyInsideTheLiveViewViewport() {
        compose.setContent {
            DeviceConfigurationOverride(
                DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 800.dp)),
            ) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(2f)) {
                    CompositionLocalProvider(
                        LocalCameraControlRotation provides -90f,
                        LocalCameraControlTargetRotation provides -90f,
                    ) {
                        MaterialTheme(colorScheme = OpenEosColorScheme) {
                            CameraControlScreen(CameraUiState().withOfflinePreview(), noOpActions())
                        }
                    }
                }
            }
        }

        val viewport = compose
            .onNodeWithTag("offline-preview-viewport", useUnmergedTree = true)
            .fetchSemanticsNode()
            .boundsInRoot
        val content = compose
            .onNodeWithTag("offline-preview-content", useUnmergedTree = true)
            .fetchSemanticsNode()
            .boundsInRoot
        val hint = compose
            .onNodeWithText(resourceText(R.string.offline_preview_hint))
            .fetchSemanticsNode()
            .boundsInRoot
        val modelSlot = compose
            .onNodeWithTag("camera-model-status")
            .fetchSemanticsNode()
            .boundsInRoot
        val modelText = compose
            .onNodeWithTag("camera-name", useUnmergedTree = true)
            .fetchSemanticsNode()
            .boundsInRoot
        assertTrue(
            "Rotated compact state $content must stay inside the orientation-aware viewport $viewport",
            content.left >= viewport.left &&
                content.top >= viewport.top &&
                content.right <= viewport.right &&
                content.bottom <= viewport.bottom,
        )
        assertTrue(
            "Localized offline copy $hint must stay inside the readable state $content",
            hint.left >= content.left && hint.top >= content.top &&
                hint.right <= content.right && hint.bottom <= content.bottom,
        )
        compose.onNodeWithText(resourceText(R.string.offline_preview_hint)).assertIsDisplayed()
        compose.onAllNodesWithTag("offline-preview-title-overflow", useUnmergedTree = true).assertCountEquals(0)
        compose.onAllNodesWithTag("offline-preview-hint-overflow", useUnmergedTree = true).assertCountEquals(0)
        compose.onNodeWithText("R6 III").assertIsDisplayed()
        compose.onNodeWithText("82%").assertIsDisplayed()
        compose.onNodeWithText("2,418").assertIsDisplayed()
        compose.onNodeWithContentDescription("Canon EOS R6 Mark III").assertIsDisplayed()
        assertTrue(
            "The complete rotated model name $modelText must stay inside its stable HUD slot $modelSlot",
            modelText.left >= modelSlot.left &&
                modelText.top >= modelSlot.top &&
                modelText.right <= modelSlot.right &&
                modelText.bottom <= modelSlot.bottom,
        )
    }

    @Test
    fun quarterTurnKeepsExactCameraStatusAvailableInAnOrientationAwarePanel() {
        val fullCameraName = "Canon EOS R6 Mark III"
        val fullStorage = compose.activity.resources.getQuantityString(
            R.plurals.storage_shots_remaining,
            2_418,
            2_418L,
        )
        compose.setContent {
            DeviceConfigurationOverride(
                DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 800.dp)),
            ) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(1.3f)) {
                    CompositionLocalProvider(
                        LocalCameraControlRotation provides -90f,
                        LocalCameraControlTargetRotation provides -90f,
                    ) {
                        MaterialTheme(colorScheme = OpenEosColorScheme) {
                            CameraControlScreen(CameraUiState().withOfflinePreview(), noOpActions())
                        }
                    }
                }
            }
        }

        compose.onNodeWithContentDescription(fullCameraName).performClick()
        compose.onNodeWithText(resourceText(R.string.camera_status)).assertIsDisplayed()
        compose.onNodeWithText(fullCameraName).assertIsDisplayed()
        compose.onNodeWithText(fullStorage).assertIsDisplayed()

        val dialog = compose
            .onNodeWithTag("camera-status-dialog-rotation", useUnmergedTree = true)
            .fetchSemanticsNode()
            .boundsInRoot
        assertTrue(
            "A side-facing status panel must remain wide from the user's viewpoint: $dialog",
            dialog.height > dialog.width,
        )
        listOf("camera-status-model-detail", "camera-status-battery-detail", "camera-status-storage-detail")
            .forEach { tag ->
                val detail = compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
                assertTrue(
                    "Full status detail $tag $detail must stay inside the rotated dialog $dialog",
                    detail.left >= dialog.left && detail.top >= dialog.top &&
                        detail.right <= dialog.right && detail.bottom <= dialog.bottom,
                )
            }
        compose.onNodeWithContentDescription(resourceText(R.string.dismiss)).performClick()
        compose.onAllNodesWithTag("camera-status-dialog").assertCountEquals(0)
    }

    @Test
    fun quarterTurnKeepsLongMessageDialogsWideFromTheUsersViewpoint() {
        val title = "Camera request failed"
        val message = "The camera rejected this command. Check the advertised capability and try again."
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(1.5f)) {
                CompositionLocalProvider(
                    LocalCameraControlRotation provides -90f,
                    LocalCameraControlTargetRotation provides -90f,
                ) {
                    MaterialTheme(colorScheme = OpenEosColorScheme) {
                        CameraRotatingMessageDialog(title, message, onDismissRequest = {})
                    }
                }
            }
        }

        compose.onNodeWithText(title).assertIsDisplayed()
        compose.onNodeWithText(message).assertIsDisplayed()
        val panel = compose
            .onNodeWithTag("camera-message-dialog-rotation", useUnmergedTree = true)
            .fetchSemanticsNode()
            .boundsInRoot
        val copy = compose
            .onNodeWithTag("camera-message-dialog-text", useUnmergedTree = true)
            .fetchSemanticsNode()
            .boundsInRoot
        assertTrue(
            "A side-facing message panel must remain wide from the user's viewpoint: $panel",
            panel.height > panel.width,
        )
        assertTrue(
            "Long message copy $copy must stay inside its readable panel $panel",
            copy.left >= panel.left && copy.top >= panel.top &&
                copy.right <= panel.right && copy.bottom <= panel.bottom,
        )
    }

    @Test
    fun quarterTurnRemeasuresLiveViewSettingsInsideAFullLengthSidePanel() {
        val picker = mutableStateOf<SettingPicker?>(SettingPicker.LIVE_VIEW)
        val actions = noOpActions().copy(closePicker = { picker.value = null })
        compose.setContent {
            CompositionLocalProvider(
                LocalCameraControlRotation provides -90f,
                LocalCameraControlTargetRotation provides -90f,
            ) {
                MaterialTheme(colorScheme = OpenEosColorScheme) {
                    CameraControlScreen(
                        connectedState().copy(activeSettingPicker = picker.value),
                        actions,
                    )
                }
            }
        }

        val viewportBounds = compose
            .onNodeWithTag("settings-content-viewport", useUnmergedTree = true)
            .fetchSemanticsNode()
            .boundsInRoot
        val panelBounds = compose
            .onNodeWithTag("camera-settings-panel")
            .fetchSemanticsNode()
            .boundsInRoot
        val rotatedViewportBounds = compose
            .onNodeWithTag("settings-content-rotation", useUnmergedTree = true)
            .fetchSemanticsNode()
            .boundsInRoot
        val titleBounds = compose
            .onNodeWithText(resourceText(R.string.live_view_settings))
            .fetchSemanticsNode()
            .boundsInRoot
        assertTrue(
            "Quarter-turn settings title should be upright when the device is held sideways: $titleBounds",
            titleBounds.height > titleBounds.width,
        )
        assertTrue(
            "Sideways settings should retain a measurable constrained viewport: $viewportBounds",
            viewportBounds.width > 0f && viewportBounds.height > 0f,
        )
        assertTrue(
            "Quarter-turn settings should use a tall side panel in the fixed camera layout: $panelBounds",
            panelBounds.height > panelBounds.width,
        )
        assertTrue(
            "Quarter-turn settings must use the full fixed panel instead of discarding its long axis: $rotatedViewportBounds, $panelBounds",
            kotlin.math.abs(rotatedViewportBounds.width - panelBounds.width) < 2f &&
                kotlin.math.abs(rotatedViewportBounds.height - panelBounds.height) < 2f,
        )
        compose.onNodeWithText(resourceText(R.string.remote_live_view)).assertIsDisplayed()
        compose.onNodeWithText(resourceText(R.string.composition_grid)).assertIsDisplayed()
        compose.onNodeWithContentDescription(resourceText(R.string.dismiss)).performClick()
        compose.runOnIdle { assertEquals(null, picker.value) }
        compose.onAllNodesWithText(resourceText(R.string.live_view_settings)).assertCountEquals(0)
    }

    @Test
    fun upsideDownSettingsKeepTheSameBottomAnchoredLayout() {
        compose.setContent {
            CompositionLocalProvider(
                LocalCameraControlRotation provides 180f,
                LocalCameraControlTargetRotation provides 180f,
            ) {
                MaterialTheme(colorScheme = OpenEosColorScheme) {
                    CameraControlScreen(
                        connectedState().copy(activeSettingPicker = SettingPicker.LIVE_VIEW),
                        noOpActions(),
                    )
                }
            }
        }

        val root = compose.onNodeWithTag("camera-settings-root").fetchSemanticsNode().boundsInRoot
        val panel = compose.onNodeWithTag("camera-settings-panel").fetchSemanticsNode().boundsInRoot
        val spaceAbove = panel.top - root.top
        val spaceBelow = root.bottom - panel.bottom
        assertTrue(
            "Upside-down settings must keep the panel anchored to the layout bottom: $panel, $root",
            spaceBelow < spaceAbove,
        )
        compose.onNodeWithTag("settings-content-rotation").fetchSemanticsNode()
        compose.onNodeWithText(resourceText(R.string.live_view_settings)).assertIsDisplayed()
        compose.onNodeWithText(resourceText(R.string.remote_live_view)).assertIsDisplayed()
    }

    @Test
    fun openSettingsRemainVisibleWhenSystemRotationLockChanges() {
        val controlRotation = mutableFloatStateOf(-90f)
        compose.setContent {
            CompositionLocalProvider(
                LocalCameraControlRotation provides controlRotation.floatValue,
                LocalCameraControlTargetRotation provides controlRotation.floatValue,
            ) {
                MaterialTheme(colorScheme = OpenEosColorScheme) {
                    CameraControlScreen(
                        connectedState().copy(activeSettingPicker = SettingPicker.LIVE_VIEW),
                        noOpActions(),
                    )
                }
            }
        }

        val sidewaysTitle = compose
            .onNodeWithText(resourceText(R.string.live_view_settings))
            .fetchSemanticsNode()
            .boundsInRoot
        val sidewaysPanel = compose
            .onNodeWithTag("camera-settings-panel")
            .fetchSemanticsNode()
            .boundsInRoot
        assertTrue(sidewaysTitle.height > sidewaysTitle.width)

        compose.runOnIdle { controlRotation.floatValue = 0f }
        compose.onNodeWithText(resourceText(R.string.live_view_settings)).assertIsDisplayed()
        compose.onNodeWithText(resourceText(R.string.remote_live_view)).assertIsDisplayed()
        val naturalTitle = compose
            .onNodeWithText(resourceText(R.string.live_view_settings))
            .fetchSemanticsNode()
            .boundsInRoot
        val naturalPanel = compose
            .onNodeWithTag("camera-settings-panel")
            .fetchSemanticsNode()
            .boundsInRoot
        assertTrue(naturalTitle.width > naturalTitle.height)
        assertTrue(sidewaysPanel.height > sidewaysPanel.width)
        assertEquals(sidewaysPanel, naturalPanel)

        compose.runOnIdle { controlRotation.floatValue = -90f }
        compose.onNodeWithText(resourceText(R.string.live_view_settings)).assertIsDisplayed()
        val restoredSidewaysTitle = compose
            .onNodeWithText(resourceText(R.string.live_view_settings))
            .fetchSemanticsNode()
            .boundsInRoot
        assertTrue(restoredSidewaysTitle.height > restoredSidewaysTitle.width)
        assertEquals(
            sidewaysPanel,
            compose.onNodeWithTag("camera-settings-panel").fetchSemanticsNode().boundsInRoot,
        )
    }

    @Test
    fun visualSnapshotShowsEnglishPortraitCameraControls() {
        compose.setContent {
            DeviceConfigurationOverride(
                DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 800.dp)),
            ) {
                DeviceConfigurationOverride(
                    DeviceConfigurationOverride.Locales(LocaleList("en")),
                ) {
                    MaterialTheme(colorScheme = OpenEosColorScheme) {
                        CameraControlScreen(CameraUiState().withOfflinePreview(), noOpActions())
                    }
                }
            }
        }

        saveVisualSnapshot("camera-control-portrait-en")
        compose.onNodeWithText("Offline UI preview").assertIsDisplayed()
    }

    @Test
    fun visualSnapshotShowsReadableTraditionalChineseSideControlsAtLargeText() {
        compose.setContent {
            DeviceConfigurationOverride(
                DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 800.dp)),
            ) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(1.3f)) {
                    DeviceConfigurationOverride(
                        DeviceConfigurationOverride.Locales(LocaleList("zh-TW")),
                    ) {
                        CompositionLocalProvider(
                            LocalCameraControlRotation provides -90f,
                            LocalCameraControlTargetRotation provides -90f,
                        ) {
                            MaterialTheme(colorScheme = OpenEosColorScheme) {
                                CameraControlScreen(CameraUiState().withOfflinePreview(), noOpActions())
                            }
                        }
                    }
                }
            }
        }

        saveVisualSnapshot(
            stem = "camera-control-side-zh-TW-130pct",
            userViewRotationDegrees = -90f,
        )
        val selector = compose
            .onNodeWithTag("capture-mode-selector", useUnmergedTree = true)
            .fetchSemanticsNode()
            .boundsInRoot
        val photoMode = compose
            .onNodeWithTag("capture-mode-PHOTO", useUnmergedTree = true)
            .fetchSemanticsNode()
            .boundsInRoot
        assertTrue(
            "The fixed mode hit target must keep a physical-edge inset after a quarter turn: " +
                "selector=$selector photo=$photoMode",
            photoMode.top > selector.top && photoMode.bottom < selector.bottom,
        )
        compose.onNodeWithTag("capture-mode-indicator-PHOTO", useUnmergedTree = true)
            .assertIsDisplayed()
        compose.onNodeWithText("離線 UI 預覽").assertIsDisplayed()
    }

    @Test
    fun visualSnapshotShowsReadableTraditionalChineseSideSettingsAtLargeText() {
        compose.setContent {
            DeviceConfigurationOverride(
                DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 800.dp)),
            ) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(1.3f)) {
                    DeviceConfigurationOverride(
                        DeviceConfigurationOverride.Locales(LocaleList("zh-TW")),
                    ) {
                        CompositionLocalProvider(
                            LocalCameraControlRotation provides -90f,
                            LocalCameraControlTargetRotation provides -90f,
                        ) {
                            MaterialTheme(colorScheme = OpenEosColorScheme) {
                                CameraControlScreen(
                                    connectedState().copy(activeSettingPicker = SettingPicker.LIVE_VIEW),
                                    noOpActions(),
                                )
                            }
                        }
                    }
                }
            }
        }

        saveVisualSnapshot(
            stem = "live-view-settings-side-zh-TW-130pct",
            userViewRotationDegrees = -90f,
        )
        val settingsRoot = compose
            .onNodeWithTag("camera-settings-root", useUnmergedTree = true)
            .fetchSemanticsNode()
            .boundsInRoot
        val settingsPanel = compose
            .onNodeWithTag("camera-settings-panel", useUnmergedTree = true)
            .fetchSemanticsNode()
            .boundsInRoot
        val settingsTitle = compose
            .onNodeWithText("Live View 設定", useUnmergedTree = true)
            .fetchSemanticsNode()
            .boundsInRoot
        assertTrue(
            "Side settings title must remain inside its visible panel: " +
                "root=$settingsRoot panel=$settingsPanel title=$settingsTitle",
            settingsTitle.left >= settingsPanel.left &&
                settingsTitle.top >= settingsPanel.top &&
                settingsTitle.right <= settingsPanel.right &&
                settingsTitle.bottom <= settingsPanel.bottom &&
                settingsPanel.left >= settingsRoot.left &&
                settingsPanel.top >= settingsRoot.top &&
                settingsPanel.right <= settingsRoot.right &&
                settingsPanel.bottom <= settingsRoot.bottom,
        )
        compose.onNodeWithText("遠端即時取景").assertIsDisplayed()
    }

    @Test
    fun visualSnapshotShowsTraditionalChineseUpsideDownControlsWithoutMovingLayout() {
        compose.setContent {
            DeviceConfigurationOverride(
                DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 800.dp)),
            ) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(1.3f)) {
                    DeviceConfigurationOverride(
                        DeviceConfigurationOverride.Locales(LocaleList("zh-TW")),
                    ) {
                        CompositionLocalProvider(
                            LocalCameraControlRotation provides 180f,
                            LocalCameraControlTargetRotation provides 180f,
                        ) {
                            MaterialTheme(colorScheme = OpenEosColorScheme) {
                                CameraControlScreen(CameraUiState().withOfflinePreview(), noOpActions())
                            }
                        }
                    }
                }
            }
        }

        saveVisualSnapshot(
            stem = "camera-control-upside-down-zh-TW-130pct",
            userViewRotationDegrees = 180f,
        )
        compose.onNodeWithText("離線 UI 預覽").assertIsDisplayed()
    }

    @Test
    fun enlargedTextKeepsPrimaryCameraControlsVisible() {
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(1.5f)) {
                MaterialTheme(colorScheme = OpenEosColorScheme) {
                    CameraControlScreen(CameraUiState().withOfflinePreview(), noOpActions())
                }
            }
        }

        assertPrimaryCameraControlsVisible()
    }

    @Test
    fun quarterTurnKeepsLongExposureValuesInsideFixedAtomicSlots() {
        val status = requireNotNull(connectedState().status).copy(
            exposure = ExposureState(
                iso = "102400",
                shutter = "1/16000",
                aperture = "F32",
                whiteBalance = "White fluorescent light",
            ),
        )
        compose.setContent {
            DeviceConfigurationOverride(
                DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 800.dp)),
            ) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(1.5f)) {
                    CompositionLocalProvider(
                        LocalCameraControlRotation provides -90f,
                        LocalCameraControlTargetRotation provides -90f,
                    ) {
                        MaterialTheme(colorScheme = OpenEosColorScheme) {
                            CameraControlScreen(connectedState().copy(status = status), noOpActions())
                        }
                    }
                }
            }
        }

        SettingPicker.entries.filter { it in setOf(
            SettingPicker.ISO,
            SettingPicker.SHUTTER,
            SettingPicker.APERTURE,
            SettingPicker.WHITE_BALANCE,
        ) }.forEach { picker ->
            val slot = compose.onNodeWithTag("exposure-control-${picker.name}")
                .fetchSemanticsNode().boundsInRoot
            val value = compose.onNodeWithTag("exposure-value-${picker.name}", useUnmergedTree = true)
                .fetchSemanticsNode().boundsInRoot
            assertTrue(
                "Rotated exposure value $picker must stay inside its fixed slot: $value, $slot",
                value.left >= slot.left && value.top >= slot.top &&
                    value.right <= slot.right && value.bottom <= slot.bottom,
            )
        }
        assertPrimaryCameraControlsVisible()
    }

    @Test
    fun localizedAdvancedSettingStillSendsCameraRawValue() {
        val picker = mutableStateOf<SettingPicker?>(null)
        var request: Pair<String, String>? = null
        val actions = noOpActions().copy(
            openPicker = { picker.value = it },
            closePicker = { picker.value = null },
            setCameraSetting = { key, value -> request = key to value },
        )
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) {
                CameraControlScreen(
                    CameraUiState().withOfflinePreview().copy(activeSettingPicker = picker.value),
                    actions,
                )
            }
        }

        openMoreSettings()
        compose.onNodeWithTag("advanced-setting-shootingmode")
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNodeWithTag("advanced-setting-values-shootingmode").performScrollToIndex(2)
        compose.onNodeWithText(resourceText(R.string.camera_value_aperture_priority_ae))
            .assertIsDisplayed()
            .performClick()
        compose.onNodeWithTag("shooting-setting-apply-shootingmode").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals("shootingmode" to "AV", request)
        }
        compose.onNodeWithTag("advanced-setting-aspectratio")
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNodeWithTag("advanced-setting-values-aspectratio").performScrollToIndex(3)
        compose.onNodeWithText("16:9").assertIsDisplayed().performClick()
        compose.onNodeWithTag("shooting-setting-apply-aspectratio").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals("aspectratio" to "16:9", request)
        }
        compose.onNodeWithTag("advanced-setting-zoom")
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNodeWithTag("advanced-setting-values-zoom").assertIsDisplayed()
        compose.onNodeWithText("50%").assertIsDisplayed()
        compose.onNodeWithTag("advanced-setting-zoomspeed")
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNodeWithTag("advanced-setting-values-zoomspeed").performScrollToIndex(11)
        compose.onNodeWithText("12").assertIsDisplayed().performClick()
        compose.onNodeWithTag("shooting-setting-apply-zoomspeed").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals("zoomspeed" to "12", request)
        }
        compose.onNodeWithTag("advanced-setting-alomode")
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNodeWithTag("advanced-setting-value-alomode-High")
            .assertIsDisplayed()
            .performClick()
        compose.onNodeWithTag("shooting-setting-apply-alomode").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals("alomode" to "High", request)
        }
        compose.onNodeWithText(resourceText(R.string.setting_drive_mode))
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNodeWithText(resourceText(R.string.setting_metering_mode))
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNodeWithTag("advanced-setting-drivemode").performScrollTo()
        compose.onNodeWithTag("advanced-setting-values-drivemode").performScrollToIndex(2)
        compose.onNodeWithText(resourceText(R.string.camera_value_super_high_speed_continuous))
            .assertIsDisplayed()
            .performClick()

        compose.onNodeWithTag("shooting-setting-apply-drivemode").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals("drivemode" to "Super high speed continuous shooting", request)
        }
        compose.onNodeWithTag("advanced-setting-capturetarget")
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNodeWithText(resourceText(R.string.camera_value_phone))
            .assertIsDisplayed()
            .performClick()
        compose.onNodeWithTag("shooting-setting-apply-capturetarget").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals("capturetarget" to "Phone", request)
        }
        compose.onNodeWithTag("advanced-setting-capturestorage")
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNodeWithText("SD").assertIsDisplayed().performClick()
        compose.onNodeWithTag("shooting-setting-apply-capturestorage").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals("capturestorage" to "SD", request)
        }
    }

    @Test
    fun textMetadataSettingPreservesDirtyDraftAndAppliesRawAsciiValue() {
        val base = connectedState()
        val owner = CameraSettingControl(
            key = "ownername",
            label = "Owner name",
            value = "TEST OWNER",
            values = emptyList(),
            inputKind = CameraSettingInputKind.TEXT,
            maxLength = 255,
        )
        val screenState = mutableStateOf(
            base.copy(
                activeSettingPicker = SettingPicker.MORE,
                capabilities = base.capabilities?.copy(advancedSettings = listOf(owner)),
            ),
        )
        var request: Pair<String, String>? = null
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) {
                CameraControlScreen(
                    screenState.value,
                    noOpActions().copy(setCameraSetting = { key, value -> request = key to value }),
                )
            }
        }

        compose.onNodeWithTag("advanced-setting-ownername").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("advanced-setting-text-ownername").performTextReplacement("OPEN EOS")
        compose.runOnIdle {
            screenState.value = screenState.value.copy(
                capabilities = screenState.value.capabilities?.copy(
                    advancedSettings = listOf(owner.copy(value = "CAMERA REFRESH")),
                ),
            )
        }
        compose.onNodeWithTag("shooting-setting-apply-ownername")
            .assertIsEnabled()
            .performClick()

        compose.runOnIdle { assertEquals("ownername" to "OPEN EOS", request) }
    }

    @Test
    fun soundRecordingControlsAppearOnlyInVideoSettings() {
        val state = mutableStateOf(CameraUiState().withOfflinePreview())
        val picker = mutableStateOf<SettingPicker?>(null)
        val actions = noOpActions().copy(
            openPicker = { picker.value = it },
            closePicker = { picker.value = null },
        )
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) {
                CameraControlScreen(state.value.copy(activeSettingPicker = picker.value), actions)
            }
        }

        openMoreSettings()
        compose.onAllNodesWithTag("advanced-setting-soundrecording").assertCountEquals(0)
        compose.onAllNodesWithTag("advanced-setting-soundrecordinglevel").assertCountEquals(0)
        compose.onAllNodesWithTag("advanced-setting-windfilter").assertCountEquals(0)
        compose.onAllNodesWithTag("advanced-setting-attenuator").assertCountEquals(0)
        compose.runOnIdle {
            picker.value = null
            state.value = state.value.copy(captureMode = CaptureMode.VIDEO)
        }
        openMoreSettings()
        compose.onNodeWithTag("advanced-setting-soundrecording")
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNodeWithTag("advanced-setting-windfilter")
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNodeWithTag("advanced-setting-attenuator")
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNodeWithTag("advanced-setting-soundrecordinglevel")
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNodeWithTag("advanced-setting-values-soundrecordinglevel").assertIsDisplayed()
        compose.onNodeWithText(resourceText(R.string.setting_sound_recording_level)).assertIsDisplayed()
        compose.onNodeWithText("32").assertIsDisplayed()
    }

    @Test
    fun deviceFunctionSettingsRemainAvailableInPhotoAndVideoAndSendRawValues() {
        val state = mutableStateOf(CameraUiState().withOfflinePreview())
        val picker = mutableStateOf<SettingPicker?>(null)
        var request: Pair<String, String>? = null
        val actions = noOpActions().copy(
            openPicker = { picker.value = it },
            closePicker = { picker.value = null },
            setCameraSetting = { key, value -> request = key to value },
        )
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) {
                CameraControlScreen(state.value.copy(activeSettingPicker = picker.value), actions)
            }
        }

        openMoreSettings()
        compose.onNodeWithTag("advanced-setting-beep").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(resourceText(R.string.setting_beep)).assertIsDisplayed()
        compose.onNodeWithTag("advanced-setting-value-beep-disabletouch")
            .assertIsDisplayed()
            .performClick()
        compose.onNodeWithTag("shooting-setting-apply-beep").performScrollTo().performClick()
        compose.runOnIdle { assertEquals("beep" to "disabletouch", request) }

        compose.onNodeWithTag("advanced-setting-displayoff").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(resourceText(R.string.setting_display_off)).assertIsDisplayed()
        compose.onNodeWithTag("advanced-setting-values-displayoff").performScrollToIndex(4)
        compose.onNodeWithTag("advanced-setting-value-displayoff-120")
            .assertIsDisplayed()
            .performClick()
        compose.onNodeWithTag("shooting-setting-apply-displayoff").performScrollTo().performClick()
        compose.runOnIdle { assertEquals("displayoff" to "120", request) }

        compose.runOnIdle {
            picker.value = null
            state.value = state.value.copy(captureMode = CaptureMode.VIDEO)
        }
        openMoreSettings()
        compose.onNodeWithTag("advanced-setting-beep").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("advanced-setting-displayoff").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun focusBracketingControlsAppearOnlyInPhotoSettingsAndUseRanges() {
        val state = mutableStateOf(CameraUiState().withOfflinePreview())
        val picker = mutableStateOf<SettingPicker?>(null)
        val actions = noOpActions().copy(
            openPicker = { picker.value = it },
            closePicker = { picker.value = null },
        )
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) {
                CameraControlScreen(state.value.copy(activeSettingPicker = picker.value), actions)
            }
        }

        openMoreSettings()
        compose.onNodeWithTag("advanced-setting-focusbracketing")
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNodeWithTag("advanced-setting-focusbracketingnumberofshots")
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNodeWithTag("advanced-setting-values-focusbracketingnumberofshots")
            .assertIsDisplayed()
        compose.onNodeWithTag("advanced-setting-focusbracketingfocusincrement")
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNodeWithTag("advanced-setting-values-focusbracketingfocusincrement")
            .assertIsDisplayed()
        compose.onNodeWithTag("advanced-setting-focusbracketingexposuresmoothing")
            .performScrollTo()
            .assertIsDisplayed()

        compose.runOnIdle {
            picker.value = null
            state.value = state.value.copy(captureMode = CaptureMode.VIDEO)
        }
        openMoreSettings()
        for (key in listOf(
            "focusbracketing",
            "focusbracketingnumberofshots",
            "focusbracketingfocusincrement",
            "focusbracketingexposuresmoothing",
        )) {
            compose.onAllNodesWithTag("advanced-setting-$key").assertCountEquals(0)
        }
    }

    @Test
    fun movieSettingsAppearOnlyInVideoModeWithReadableQualityValues() {
        val state = mutableStateOf(
            CameraUiState().withOfflinePreview().copy(captureMode = CaptureMode.VIDEO),
        )
        val picker = mutableStateOf<SettingPicker?>(null)
        val actions = noOpActions().copy(
            openPicker = { picker.value = it },
            closePicker = { picker.value = null },
        )
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) {
                CameraControlScreen(state.value.copy(activeSettingPicker = picker.value), actions)
            }
        }

        openMoreSettings()
        compose.onNodeWithTag("advanced-setting-moviequality")
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNodeWithText("3840x2160 / 59.94p / IPB").assertIsDisplayed()
        for ((key, label) in listOf(
            "highframerate" to resourceText(R.string.setting_high_frame_rate),
            "moviecropping" to resourceText(R.string.setting_movie_cropping),
            "movieformat" to resourceText(R.string.setting_movie_format),
        )) {
            compose.onNodeWithTag("advanced-setting-$key")
                .performScrollTo()
                .assertIsDisplayed()
            compose.onNodeWithText(label).assertIsDisplayed()
        }

        compose.runOnIdle {
            picker.value = null
            state.value = state.value.copy(captureMode = CaptureMode.PHOTO)
        }
        openMoreSettings()
        for (key in listOf("moviequality", "highframerate", "moviecropping", "movieformat")) {
            compose.onAllNodesWithTag("advanced-setting-$key").assertCountEquals(0)
        }
    }

    @Test
    fun offlinePreviewExposesCanonManualFocusDriveControls() {
        val picker = mutableStateOf<SettingPicker?>(null)
        var requestedFocusDrive: Pair<FocusDriveDirection, FocusDriveStep>? = null
        val actions = noOpActions().copy(
            openPicker = { picker.value = it },
            closePicker = { picker.value = null },
            driveFocus = { direction, step -> requestedFocusDrive = direction to step },
        )
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 640.dp))) {
                MaterialTheme(colorScheme = OpenEosColorScheme) {
                    CameraControlScreen(
                        CameraUiState().withOfflinePreview().copy(activeSettingPicker = picker.value),
                        actions,
                    )
                }
            }
        }

        openMoreSettings()
        compose.onNodeWithText(resourceText(R.string.manual_focus_drive)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription(
            resourceText(R.string.focus_drive_step, resourceText(R.string.focus_farther), 3),
        ).performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(FocusDriveDirection.FAR to FocusDriveStep.LARGE, requestedFocusDrive)
        }
        compose.onNodeWithTag("shutter-autofocus-setting").performScrollTo().assertIsDisplayed().assertIsOn()
    }

    @Test
    fun offlinePreviewExposesCapabilityGatedShutterHalfPress() {
        val picker = mutableStateOf<SettingPicker?>(null)
        var halfPressRequested = false
        val actions = noOpActions().copy(
            openPicker = { picker.value = it },
            closePicker = { picker.value = null },
            halfPressShutter = { halfPressRequested = true },
        )
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) {
                CameraControlScreen(
                    CameraUiState().withOfflinePreview().copy(activeSettingPicker = picker.value),
                    actions,
                )
            }
        }

        openMoreSettings()
        compose.onNodeWithContentDescription(resourceText(R.string.half_press_shutter_action))
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        compose.runOnIdle { assertTrue(halfPressRequested) }
    }

    @Test
    fun moreSettingsShowsClockSyncOnlyWhenCapabilityIsAdvertised() {
        var syncRequested = false
        val base = connectedState()
        val capabilities = requireNotNull(base.capabilities)
        val supportedState = base.copy(
            activeSettingPicker = SettingPicker.MORE,
            capabilities = capabilities.copy(
                matrix = capabilities.matrix.copy(
                    supported = capabilities.matrix.supported + CameraFeature.CAMERA_CLOCK_SYNC,
                ),
            ),
        )
        val screenState = mutableStateOf(supportedState)
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) {
                CameraControlScreen(
                    screenState.value,
                    noOpActions().copy(syncCameraClock = { syncRequested = true }),
                )
            }
        }

        compose.onNodeWithTag("sync-camera-clock")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        compose.runOnIdle { assertTrue(syncRequested) }

        compose.runOnIdle {
            screenState.value = base.copy(activeSettingPicker = SettingPicker.MORE)
        }
        compose.onNodeWithTag("sync-camera-clock").assertDoesNotExist()
    }

    @Test
    fun moreSettingsConfirmsAdvertisedCameraSleepBeforeDispatch() {
        var sleepRequested = false
        val base = connectedState()
        val capabilities = requireNotNull(base.capabilities)
        val state = base.copy(
            activeSettingPicker = SettingPicker.MORE,
            capabilities = capabilities.copy(
                matrix = capabilities.matrix.copy(
                    supported = capabilities.matrix.supported + CameraFeature.CAMERA_SLEEP,
                ),
            ),
        )
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) {
                CameraControlScreen(
                    state,
                    noOpActions().copy(sleepCamera = { sleepRequested = true }),
                )
            }
        }

        compose.onNodeWithTag("camera-sleep")
            .performScrollTo()
            .assertIsDisplayed()
            .assertIsEnabled()
            .performClick()
        compose.runOnIdle { assertFalse(sleepRequested) }
        compose.onNodeWithTag("camera-sleep-confirm")
            .assertIsDisplayed()
            .performClick()
        compose.runOnIdle { assertTrue(sleepRequested) }
    }

    @Test
    fun offlinePreviewCameraSleepIsVisibleButDisabled() {
        val state = CameraUiState().withOfflinePreview().copy(activeSettingPicker = SettingPicker.MORE)
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) {
                CameraControlScreen(state, noOpActions())
            }
        }

        compose.onNodeWithTag("camera-sleep")
            .performScrollTo()
            .assertIsDisplayed()
            .assertIsNotEnabled()
    }

    @Test
    fun moreSettingsConfirmsAdvertisedSensorCleaningAndPowerOffChoice() {
        var requestedAutoPowerOff: Boolean? = null
        val base = connectedState()
        val capabilities = requireNotNull(base.capabilities)
        val state = base.copy(
            activeSettingPicker = SettingPicker.MORE,
            capabilities = capabilities.copy(
                matrix = capabilities.matrix.copy(
                    supported = capabilities.matrix.supported + CameraFeature.SENSOR_CLEANING,
                ),
            ),
        )
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) {
                CameraControlScreen(
                    state,
                    noOpActions().copy(cleanSensor = { requestedAutoPowerOff = it }),
                )
            }
        }

        compose.onNodeWithTag("sensor-cleaning")
            .performScrollTo()
            .assertIsDisplayed()
            .assertIsEnabled()
            .performClick()
        compose.runOnIdle { assertEquals(null, requestedAutoPowerOff) }
        compose.onNodeWithText(resourceText(R.string.sensor_cleaning_power_off)).performClick()
        compose.onNodeWithTag("sensor-cleaning-confirm")
            .assertIsDisplayed()
            .performClick()
        compose.runOnIdle { assertEquals(true, requestedAutoPowerOff) }
    }

    @Test
    fun offlinePreviewSensorCleaningIsVisibleButDisabled() {
        val state = CameraUiState().withOfflinePreview().copy(activeSettingPicker = SettingPicker.MORE)
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) {
                CameraControlScreen(state, noOpActions())
            }
        }

        compose.onNodeWithTag("sensor-cleaning")
            .performScrollTo()
            .assertIsDisplayed()
            .assertIsNotEnabled()
    }

    @Test
    fun moreSettingsCreatesAdvertisedDirectoryWithSanitizedAsciiName() {
        var requestedName: String? = null
        val base = connectedState()
        val capabilities = requireNotNull(base.capabilities)
        val state = base.copy(
            activeSettingPicker = SettingPicker.MORE,
            capabilities = capabilities.copy(
                matrix = capabilities.matrix.copy(
                    supported = capabilities.matrix.supported + CameraFeature.DIRECTORY_CONTROL,
                ),
            ),
        )
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) {
                CameraControlScreen(
                    state,
                    noOpActions().copy(createDirectory = { requestedName = it }),
                )
            }
        }

        compose.onNodeWithTag("create-directory")
            .performScrollTo()
            .assertIsDisplayed()
            .assertIsEnabled()
            .performClick()
        compose.onNodeWithTag("directory-name").performTextInput("abc12")
        compose.onNodeWithTag("create-directory-confirm").performClick()

        compose.runOnIdle { assertEquals("ABC12", requestedName) }
    }

    @Test
    fun offlinePreviewDirectoryCreationIsVisibleButDisabled() {
        val state = CameraUiState().withOfflinePreview().copy(activeSettingPicker = SettingPicker.MORE)
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) {
                CameraControlScreen(state, noOpActions())
            }
        }

        compose.onNodeWithTag("create-directory")
            .performScrollTo()
            .assertIsDisplayed()
            .assertIsNotEnabled()
    }

    @Test
    fun photoFileNamingEditorNormalizesAndDispatchesAdvertisedPrefix() {
        var requested: Pair<CameraFileNamingField, String>? = null
        val state = connectedStateWithFileNaming().copy(activeSettingPicker = SettingPicker.MORE)
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) {
                CameraControlScreen(
                    state,
                    noOpActions().copy(setFileNaming = { field, value -> requested = field to value }),
                )
            }
        }

        compose.onNodeWithTag("file-naming")
            .performScrollTo()
            .assertIsDisplayed()
            .assertIsEnabled()
            .performClick()
        compose.onNodeWithTag("still-user-setting-1")
            .assertIsDisplayed()
            .performTextReplacement("r6m_")
        compose.onNodeWithTag("still-user-setting-1-apply")
            .assertIsEnabled()
            .performClick()

        compose.runOnIdle {
            assertEquals(CameraFileNamingField.STILL_USER_SETTING_1 to "R6M_", requested)
        }
    }

    @Test
    fun videoFileNamingEditorFiltersFieldsAndRejectsOutOfRangeReel() {
        var requested: Pair<CameraFileNamingField, String>? = null
        val state = connectedStateWithFileNaming().copy(
            activeSettingPicker = SettingPicker.MORE,
            captureMode = CaptureMode.VIDEO,
        )
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) {
                CameraControlScreen(
                    state,
                    noOpActions().copy(setFileNaming = { field, value -> requested = field to value }),
                )
            }
        }

        compose.onNodeWithTag("file-naming").performScrollTo().performClick()
        compose.onNodeWithTag("movie-index").assertIsDisplayed()
        compose.onNodeWithTag("still-user-setting-1").assertDoesNotExist()
        compose.onNodeWithTag("movie-reel-number").performTextReplacement("0")
        compose.onNodeWithTag("movie-reel-number-apply").assertIsNotEnabled()
        compose.onNodeWithTag("movie-reel-number").performTextReplacement("42")
        compose.onNodeWithTag("movie-reel-number-apply").assertIsEnabled().performClick()

        compose.runOnIdle {
            assertEquals(CameraFileNamingField.MOVIE_REEL_NUMBER to "42", requested)
        }
    }

    @Test
    fun namingEditorKeepsNewerTypedDraftWhenReadbackChangesCapabilities() {
        val state = mutableStateOf(connectedStateWithFileNaming().copy(activeSettingPicker = SettingPicker.MORE))
        var writes = 0
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) {
                CameraControlScreen(state.value, noOpActions().copy(setFileNaming = { _, _ -> writes++ }))
            }
        }
        compose.onNodeWithTag("file-naming").performScrollTo().performClick()
        compose.onNodeWithTag("still-user-setting-1").performTextReplacement("ABCD")
        compose.runOnIdle {
            val capabilities = requireNotNull(state.value.capabilities)
            state.value = state.value.copy(capabilities = capabilities.copy(fileNaming = requireNotNull(capabilities.fileNaming).copy(stillUserSetting1 = "EOS_")))
        }
        compose.onNodeWithTag("still-user-setting-1").assertTextContains("ABCD")
        compose.runOnIdle { assertEquals(0, writes) }
    }

    @Test
    fun captureConfigurationReceiptOffersOnlyExplicitReadAndShowsIndependentEvidence() {
        val request = dev.openeos.control.data.CaptureConfigurationRequest(
            dev.openeos.control.data.CaptureConfigurationOperation.CREATE_DIRECTORY, "ABCDE")
        val receipt = CaptureConfigurationReceipt("SYNTHETIC-attempt",
            CaptureConfigurationDraft(CaptureConfigurationOwner(Any(), 1), "SYNTHETIC-draft", 0, request),
            "https://synthetic.invalid", dev.openeos.control.data.CaptureConfigurationSnapshot(request,
                dev.openeos.control.data.CaptureConfigurationWriteEvidence.ACKNOWLEDGED,
                dev.openeos.control.data.CaptureConfigurationReadEvidence.UNAVAILABLE, acknowledgedValue = "OTHER"), running = false)
        var reads = 0
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) {
                CaptureConfigurationReceiptView(receipt, true, {}, { reads++ })
            }
        }
        compose.onNodeWithTag("capture-configuration-write").assertIsDisplayed()
        compose.onNodeWithTag("capture-configuration-readback").assertIsDisplayed()
        compose.onNodeWithTag("capture-configuration-cancel").assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, reads) }
        compose.onNodeWithTag("capture-configuration-recover").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(1, reads) }
    }

    @Test
    fun moreSettingsHidesShutterHalfPressWhenTheCameraDoesNotAdvertiseIt() {
        val picker = mutableStateOf<SettingPicker?>(null)
        val preview = CameraUiState().withOfflinePreview()
        val capabilities = requireNotNull(preview.capabilities)
        val state = preview.copy(
            capabilities = capabilities.copy(
                matrix = capabilities.matrix.copy(
                    supported = capabilities.matrix.supported - CameraFeature.SHUTTER_HALF_PRESS,
                ),
            ),
        )
        val actions = noOpActions().copy(
            openPicker = { picker.value = it },
            closePicker = { picker.value = null },
        )
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) {
                CameraControlScreen(state.copy(activeSettingPicker = picker.value), actions)
            }
        }

        openMoreSettings()
        compose.onAllNodesWithContentDescription(resourceText(R.string.half_press_shutter_action))
            .assertCountEquals(0)
    }

    @Test
    fun offlinePreviewCanSelectClickWhiteBalanceAsTheLiveViewTapAction() {
        val picker = mutableStateOf<SettingPicker?>(null)
        var selectedAction: LiveViewTapAction? = null
        val actions = noOpActions().copy(
            openPicker = { picker.value = it },
            closePicker = { picker.value = null },
            setLiveViewTapAction = { selectedAction = it },
        )
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) {
                CameraControlScreen(
                    CameraUiState().withOfflinePreview().copy(activeSettingPicker = picker.value),
                    actions,
                )
            }
        }

        openMoreSettings()
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithText(resourceText(R.string.live_view_tap_action))
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        compose.onNodeWithText(resourceText(R.string.live_view_tap_action))
            .performScrollTo()
            .assertIsDisplayed()
        val whiteBalanceLabel = compose.onNodeWithText(
            resourceText(R.string.tap_action_white_balance),
            useUnmergedTree = true,
        )
        whiteBalanceLabel
            .performScrollTo()
            .assertIsDisplayed()
        val buttonBounds = compose
            .onNodeWithTag("tap-action-white-balance")
            .fetchSemanticsNode()
            .boundsInRoot
        val labelBounds = whiteBalanceLabel.fetchSemanticsNode().boundsInRoot
        assertTrue(
            "The longest tap-action label must remain inside its button: $labelBounds, $buttonBounds",
            labelBounds.left >= buttonBounds.left &&
                labelBounds.top >= buttonBounds.top &&
                labelBounds.right <= buttonBounds.right &&
                labelBounds.bottom <= buttonBounds.bottom,
        )
        whiteBalanceLabel
            .performClick()

        compose.runOnIdle {
            assertEquals(LiveViewTapAction.WHITE_BALANCE, selectedAction)
        }
    }

    @Test
    fun advertisedClickWhiteBalanceEnablesTheConnectedCameraTapAction() {
        val picker = mutableStateOf<SettingPicker?>(null)
        var selectedAction: LiveViewTapAction? = null
        val base = connectedState()
        val capabilities = requireNotNull(base.capabilities)
        val state = base.copy(
            capabilities = capabilities.copy(
                matrix = capabilities.matrix.copy(
                    supported = capabilities.matrix.supported + CameraFeature.CLICK_WHITE_BALANCE,
                ),
            ),
        )
        val actions = noOpActions().copy(
            openPicker = { picker.value = it },
            closePicker = { picker.value = null },
            setLiveViewTapAction = { selectedAction = it },
        )
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) {
                CameraControlScreen(state.copy(activeSettingPicker = picker.value), actions)
            }
        }

        openMoreSettings()
        compose.onNodeWithTag("tap-action-white-balance")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()

        compose.runOnIdle {
            assertEquals(LiveViewTapAction.WHITE_BALANCE, selectedAction)
        }
    }

    @Test
    fun connectedCameraDoesNotShowClickWhiteBalanceWithoutCapability() {
        val picker = mutableStateOf<SettingPicker?>(null)
        val actions = noOpActions().copy(
            openPicker = { picker.value = it },
            closePicker = { picker.value = null },
        )
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) {
                CameraControlScreen(connectedState().copy(activeSettingPicker = picker.value), actions)
            }
        }

        openMoreSettings()
        compose.onAllNodesWithTag("tap-action-white-balance").assertCountEquals(0)
    }

    @Test
    fun offlinePreviewIncludesMediaBrowserWithoutEnablingFakeDownloads() {
        val state = CameraUiState().withOfflinePreview().copy(uiMode = UiMode.MEDIA)
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) {
                MediaScreen(state, noOpActions())
            }
        }

        compose.onNodeWithText(resourceText(R.string.camera_media)).assertIsDisplayed()
        compose.onNodeWithText(
            resourceText(
                R.string.media_recent_item_count_sort,
                state.mediaItems.size,
                resourceText(R.string.media_newest_first),
            ),
        ).assertIsDisplayed()
        compose.onNodeWithText("2026-07-21").assertIsDisplayed()
        compose.onNodeWithContentDescription(resourceText(R.string.download_media, "R6M3_0001.CR3"))
            .assertDoesNotExist()
        compose.onNodeWithContentDescription(resourceText(R.string.media_actions, "R6M3_0001.CR3"))
            .performClick()
        compose.onNodeWithText(resourceText(R.string.delete_media, "R6M3_0001.CR3"))
            .assertDoesNotExist()
    }

    @Test
    fun mediaLibraryDefaultsToRecentAndCanRequestTheEntireCard() {
        val state = mutableStateOf(CameraUiState().withOfflinePreview().copy(uiMode = UiMode.MEDIA))
        var requestedScope: MediaLibraryScope? = null
        val actions = noOpActions().copy(
            setMediaLibraryScope = { scope ->
                requestedScope = scope
                state.value = state.value.copy(mediaLibraryScope = scope)
            },
        )
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) {
                MediaScreen(state.value, actions)
            }
        }

        compose.onNodeWithText(resourceText(R.string.media_scope_recent)).assertIsSelected()
        compose.onNodeWithText(resourceText(R.string.media_scope_all)).performClick()
        compose.runOnIdle { assertEquals(MediaLibraryScope.ALL, requestedScope) }
        compose.onNodeWithText(resourceText(R.string.media_scope_all)).assertIsSelected()
    }

    @Test
    fun mediaLibraryLoadingExposesCancellationAndNeverLabelsPartialItemsAsComplete() {
        val preview = CameraUiState().withOfflinePreview()
        val state = mutableStateOf(
            preview.copy(
                previewMode = false,
                mediaLibraryLoading = true,
                mediaLibraryLoadStatus = MediaLibraryLoadStatus.LOADING,
            ),
        )
        var cancelled = false
        val actions = noOpActions().copy(
            cancelMediaLibraryLoad = {
                cancelled = true
                state.value = state.value.copy(
                    mediaLibraryLoading = false,
                    mediaLibraryLoadStatus = MediaLibraryLoadStatus.CANCELLED,
                )
            },
        )
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) {
                MediaScreen(state.value, actions)
            }
        }

        compose.onNodeWithText(
            resourceText(
                R.string.media_loading_count_sort,
                state.value.mediaItems.size,
                resourceText(R.string.media_newest_first),
            ),
        ).assertIsDisplayed()
        compose.onNodeWithContentDescription(resourceText(R.string.cancel_loading_media)).performClick()
        compose.runOnIdle { assertTrue(cancelled) }
        compose.onNodeWithText(
            resourceText(
                R.string.media_cancelled_count_sort,
                state.value.mediaItems.size,
                resourceText(R.string.media_newest_first),
            ),
        ).assertIsDisplayed()
        compose.onNodeWithContentDescription(resourceText(R.string.refresh_media)).assertIsDisplayed()
    }

    @Test
    fun cancelledEmptyMediaLibraryOffersACompleteReloadInsteadOfClaimingTheCameraIsEmpty() {
        val state = CameraUiState().withOfflinePreview().copy(
            previewMode = false,
            mediaItems = emptyList(),
            mediaLibraryLoadStatus = MediaLibraryLoadStatus.CANCELLED,
        )
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) {
                MediaScreen(state, noOpActions())
            }
        }

        compose.onNodeWithText(resourceText(R.string.media_load_cancelled)).assertIsDisplayed()
        compose.onNodeWithText(resourceText(R.string.no_media)).assertDoesNotExist()
    }

    @Test
    fun mediaThumbnailLoadsWhenAdvertisedAndExposesAnAccessibleDescription() {
        val item = CameraMediaItem("ptp:00000042", "IMG_0042.JPG", "image")
        val preview = CameraUiState().withOfflinePreview()
        val capabilities = requireNotNull(preview.capabilities)
        val state = mutableStateOf(
            preview.copy(
                previewMode = false,
                mediaItems = listOf(item),
                capabilities = capabilities.copy(
                    matrix = capabilities.matrix.copy(
                        supported = capabilities.matrix.supported + CameraFeature.MEDIA_THUMBNAIL,
                    ),
                ),
            ),
        )
        var requestedItem: CameraMediaItem? = null
        val actions = noOpActions().copy(loadMediaThumbnail = { requestedItem = it })
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) {
                MediaScreen(state.value, actions)
            }
        }

        compose.runOnIdle {
            assertEquals(item, requestedItem)
            state.value = state.value.copy(
                mediaThumbnails = mapOf(
                    item.id to Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888),
                ),
            )
        }
        compose.onNodeWithContentDescription(resourceText(R.string.media_thumbnail, item.name))
            .assertIsDisplayed()
    }

    @Test
    fun mediaPreviewOpensFromThumbnailOnlyWhenAdvertised() {
        val item = CameraMediaItem("ccapi:image", "IMG_0042.JPG", "image", previewAvailable = true)
        val preview = CameraUiState().withOfflinePreview()
        val capabilities = requireNotNull(preview.capabilities)
        val state = mutableStateOf(
            preview.copy(
                previewMode = false,
                mediaItems = listOf(item),
                capabilities = capabilities.copy(
                    matrix = capabilities.matrix.copy(
                        supported = capabilities.matrix.supported + CameraFeature.MEDIA_PREVIEW,
                    ),
                ),
            ),
        )
        var openedItem: CameraMediaItem? = null
        val actions = noOpActions().copy(
            openMediaPreview = {
                openedItem = it
                state.value = state.value.copy(mediaPreviewItem = it, mediaPreviewLoading = true)
            },
            closeMediaPreview = {
                state.value = state.value.copy(mediaPreviewItem = null, mediaPreviewLoading = false)
            },
        )
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) { MediaScreen(state.value, actions) }
        }

        compose.onNodeWithContentDescription(resourceText(R.string.preview_media, item.name)).performClick()
        compose.runOnIdle { assertEquals(item, openedItem) }
        compose.onNodeWithContentDescription(resourceText(R.string.close_media_preview)).assertIsDisplayed()
            .performClick()
        compose.onNodeWithContentDescription(resourceText(R.string.close_media_preview)).assertDoesNotExist()
    }

    @Test
    fun mediaViewerExposesPositionDownloadActionsAndAdjacentNavigation() {
        val item = CameraMediaItem(
            id = "ccapi:image",
            name = "IMG_0042.JPG",
            kind = "image",
            sizeBytes = 2 * 1024L * 1024L,
            captureTime = "2026-08-14T10:05:00",
        )
        var downloaded = false
        var openedActions = false
        var movedNext = false
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) {
                MediaViewerDialog(
                    displayZone = java.time.ZoneId.of("UTC"),
                    item = item,
                    bytes = null,
                    streamSource = null,
                    loading = true,
                    position = 2,
                    totalCount = 8,
                    canMovePrevious = false,
                    canMoveNext = true,
                    onPrevious = {},
                    onNext = { movedNext = true },
                    downloadEnabled = true,
                    onDownload = { downloaded = true },
                    actionsEnabled = true,
                    onActions = { openedActions = true },
                    onDismiss = {},
                )
            }
        }

        compose.onNodeWithText(resourceText(R.string.media_viewer_position, 2, 8)).assertIsDisplayed()
        compose.onNodeWithText("2026-08-14 10:05 (${compose.activity.getString(R.string.media_time_zone_unknown)})").assertIsDisplayed()
        compose.onNodeWithText("2.0 MB").assertIsDisplayed()
        compose.onNodeWithContentDescription(resourceText(R.string.previous_media)).assertDoesNotExist()
        compose.onNodeWithContentDescription(resourceText(R.string.next_media)).performClick()
        compose.onNodeWithContentDescription(resourceText(R.string.download_media, item.name)).performClick()
        compose.onNodeWithContentDescription(resourceText(R.string.media_actions, item.name)).performClick()
        compose.runOnIdle {
            assertTrue(movedNext)
            assertTrue(downloaded)
            assertTrue(openedActions)
        }
    }

    @Test
    fun mediaPreviewButtonIsHiddenWhenTheItemHasNoDecodablePreview() {
        val item = CameraMediaItem("ptp:raw", "IMG_0042.CR3", "raw", previewAvailable = false)
        val preview = CameraUiState().withOfflinePreview()
        val capabilities = requireNotNull(preview.capabilities)
        val state = preview.copy(
            previewMode = false,
            mediaItems = listOf(item),
            capabilities = capabilities.copy(
                matrix = capabilities.matrix.copy(
                    supported = capabilities.matrix.supported + CameraFeature.MEDIA_PREVIEW,
                ),
            ),
        )
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) { MediaScreen(state, noOpActions()) }
        }

        compose.onNodeWithContentDescription(resourceText(R.string.preview_media, item.name)).assertDoesNotExist()
        compose.onNodeWithContentDescription(resourceText(R.string.media_actions, item.name)).assertIsDisplayed()
    }

    @Test
    fun mediaVideoPlaybackRequiresPerItemStreamingSupport() {
        val playable = CameraMediaItem(
            id = "video-playable",
            name = "CLIP_0001.MP4",
            kind = "file",
            streamAvailable = true,
        )
        val downloadOnly = CameraMediaItem(
            id = "video-download-only",
            name = "CLIP_0002.MP4",
            kind = "video",
            streamAvailable = false,
        )
        val preview = CameraUiState().withOfflinePreview()
        val state = preview.copy(
            previewMode = false,
            mediaItems = listOf(playable, downloadOnly),
        )
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) { MediaScreen(state, noOpActions()) }
        }

        compose.onNodeWithContentDescription(resourceText(R.string.preview_media, playable.name)).assertIsEnabled()
        compose.onNodeWithContentDescription(resourceText(R.string.preview_media, downloadOnly.name)).assertDoesNotExist()
    }

    @Test
    fun mediaDeleteRequiresConfirmationBeforeDispatchingCameraAction() {
        var deletedName: String? = null
        val state = CameraUiState().withOfflinePreview().copy(previewMode = false, uiMode = UiMode.MEDIA)
        val actions = noOpActions().copy(deleteMediaBatch = { deletedName = it.single().name })
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) {
                MediaScreen(state, actions)
            }
        }

        compose.onNodeWithContentDescription(resourceText(R.string.media_actions, "R6M3_0001.CR3"))
            .performClick()
        compose.onNodeWithText(resourceText(R.string.delete_media, "R6M3_0001.CR3"))
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        compose.runOnIdle { assertEquals(null, deletedName) }
        compose.onNodeWithText(
            resourceText(R.string.delete_media_confirmation, "R6M3_0001.CR3"),
        ).assertIsDisplayed()
        compose.onNodeWithText(resourceText(R.string.delete)).performClick()
        compose.runOnIdle { assertEquals("R6M3_0001.CR3", deletedName) }
    }

    @Test
    fun mediaLongPressEntersSelectionAndTapsToggleAdditionalItems() {
        val items = listOf(
            CameraMediaItem("one", "IMG_0001.JPG", "image", previewAvailable = true),
            CameraMediaItem("two", "IMG_0002.JPG", "image", previewAvailable = true),
            CameraMediaItem("three", "IMG_0003.JPG", "image", previewAvailable = true),
        )
        val preview = CameraUiState().withOfflinePreview()
        val state = preview.copy(previewMode = false, uiMode = UiMode.MEDIA, mediaItems = items)
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) { MediaScreen(state, noOpActions()) }
        }

        compose.onNodeWithContentDescription(resourceText(R.string.select_media_item, items[0].name))
            .performSemanticsAction(SemanticsActions.OnLongClick)
        compose.onNodeWithText(resourceText(R.string.media_selected_count, 1)).assertIsDisplayed()
        compose.onNodeWithContentDescription(resourceText(R.string.select_media_item, items[1].name))
            .performClick()
        compose.onNodeWithText(resourceText(R.string.media_selected_count, 2)).assertIsDisplayed()
        compose.onNodeWithContentDescription(resourceText(R.string.select_media_item, items[0].name))
            .performClick()
        compose.onNodeWithText(resourceText(R.string.media_selected_count, 1)).assertIsDisplayed()
    }

    @Test
    fun mediaLongPressDragSelectsEveryTileCrossedByTheGesture() {
        val items = (1..3).map { index ->
            CameraMediaItem("item-$index", "IMG_000$index.JPG", "image")
        }
        val preview = CameraUiState().withOfflinePreview()
        val state = preview.copy(previewMode = false, uiMode = UiMode.MEDIA, mediaItems = items)
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) { MediaScreen(state, noOpActions()) }
        }

        compose.onNodeWithContentDescription(resourceText(R.string.select_media_item, items[0].name))
            .performTouchInput {
                down(center)
                advanceEventTime(750)
                moveTo(Offset(center.x + width * 2f, center.y))
                advanceEventTime(100)
                up()
            }

        compose.onNodeWithText(resourceText(R.string.media_selected_count, 3)).assertIsDisplayed()
    }

    @Test
    fun selectedMediaDeleteRequiresOneConfirmationAndDispatchesTheBatch() {
        val items = listOf(
            CameraMediaItem("one", "IMG_0001.JPG", "image", previewAvailable = true),
            CameraMediaItem("two", "IMG_0002.JPG", "image", previewAvailable = true),
        )
        val preview = CameraUiState().withOfflinePreview()
        val state = preview.copy(previewMode = false, uiMode = UiMode.MEDIA, mediaItems = items)
        var deleted = emptyList<CameraMediaItem>()
        val actions = noOpActions().copy(deleteMediaBatch = { deleted = it })
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) { MediaScreen(state, actions) }
        }

        compose.onNodeWithContentDescription(resourceText(R.string.select_media_item, items[0].name))
            .performSemanticsAction(SemanticsActions.OnLongClick)
        compose.onNodeWithContentDescription(resourceText(R.string.select_media_item, items[1].name))
            .performClick()
        compose.onNodeWithContentDescription(resourceText(R.string.delete_selected_media, 2)).performClick()
        compose.runOnIdle { assertEquals(emptyList<CameraMediaItem>(), deleted) }
        compose.onNodeWithText(resourceText(R.string.delete_selected_media_confirmation, 2)).assertIsDisplayed()
        compose.onNodeWithText(resourceText(R.string.delete)).performClick()
        compose.runOnIdle { assertEquals(items, deleted) }
    }

    @Test
    fun confirmedDeleteConsumesOnlyOriginalSelectionAndRetainsRejectedDeleteEntry() {
        val items = listOf(CameraMediaItem("card-a/A", "SAME.JPG", "image", protected = false),
            CameraMediaItem("card-b/A", "SAME.JPG", "image", protected = false))
        val initial = CameraUiState().withOfflinePreview().copy(previewMode = false, uiMode = UiMode.MEDIA,
            transport = dev.openeos.control.data.CameraTransport.CCAPI_NETWORK, mediaItems = items)
        val state = mutableStateOf(initial)
        var selection: MediaDeleteSelection? = null
        val actions = noOpActions().copy(deleteMediaBatch = { selection = it as MediaDeleteSelection })
        compose.setContent { MaterialTheme(colorScheme = OpenEosColorScheme) { MediaScreen(state.value, actions) } }
        compose.onAllNodesWithContentDescription(resourceText(R.string.select_media_item, "SAME.JPG"))[0]
            .performSemanticsAction(SemanticsActions.OnLongClick)
        compose.onAllNodesWithContentDescription(resourceText(R.string.select_media_item, "SAME.JPG"))[1].performClick()
        compose.onNodeWithContentDescription(resourceText(R.string.delete_selected_media, 2)).performClick()
        compose.onNodeWithText(resourceText(R.string.delete)).performClick()
        compose.runOnIdle {
            val frozen = requireNotNull(selection)
            val receipt = MediaDeleteReceipt(frozen.attemptId, frozen.owner, listOf(
                MediaDeleteRow(frozen.requests[0], dev.openeos.control.data.MediaDeleteOutcome.CONFIRMED),
                MediaDeleteRow(frozen.requests[1], dev.openeos.control.data.MediaDeleteOutcome.REJECTED)))
            state.value = state.value.copy(mediaItems = listOf(items[1]), mediaDeleteReceipt = receipt,
                mediaDeleteHistory = listOf(receipt))
        }
        compose.onNodeWithText(resourceText(R.string.media_selected_count, 1)).assertIsDisplayed()
        compose.onNodeWithContentDescription(resourceText(R.string.delete_selected_media, 1)).assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithContentDescription(resourceText(R.string.delete_selected_media, 1)).performClick()
        compose.onNodeWithText("card-b/A").assertIsDisplayed()
        compose.onNodeWithText("card-a/A").assertDoesNotExist()
    }

    @Test
    fun leavingAndReturningToMediaCannotReuseSelectionEpochForLateDeleteReceipt() {
        val item = CameraMediaItem("same-owner/A", "SYNTHETIC.JPG", "image", protected = false)
        val initial = CameraUiState().withOfflinePreview().copy(previewMode = false, uiMode = UiMode.MEDIA,
            transport = dev.openeos.control.data.CameraTransport.CCAPI_NETWORK, mediaItems = listOf(item))
        val state = mutableStateOf(initial)
        val inMedia = mutableStateOf(true)
        var opening: MediaDeleteSelection? = null
        val actions = noOpActions().copy(deleteMediaBatch = { opening = it as MediaDeleteSelection })
        compose.setContent { MaterialTheme(colorScheme = OpenEosColorScheme) {
            if (inMedia.value) MediaScreen(state.value, actions) else Text("SYNTHETIC CONTROL")
        } }
        compose.onNodeWithContentDescription(resourceText(R.string.select_media_item, item.name))
            .performSemanticsAction(SemanticsActions.OnLongClick)
        compose.onNodeWithContentDescription(resourceText(R.string.delete_selected_media, 1)).performClick()
        compose.onNodeWithText(resourceText(R.string.delete)).performClick()
        val oldSelection = requireNotNull(opening)
        // Actually dispose and recreate the media composition under the same owner/generation.
        compose.runOnIdle { inMedia.value = false }
        compose.onNodeWithText("SYNTHETIC CONTROL").assertIsDisplayed()
        compose.runOnIdle { inMedia.value = true }
        compose.onNodeWithContentDescription(resourceText(R.string.select_media_item, item.name))
            .performSemanticsAction(SemanticsActions.OnLongClick)
        compose.runOnIdle {
            val receipt = MediaDeleteReceipt(oldSelection.attemptId, oldSelection.owner, listOf(
                MediaDeleteRow(oldSelection.requests.single(), dev.openeos.control.data.MediaDeleteOutcome.CONFIRMED)))
            state.value = state.value.copy(mediaDeleteReceipt = receipt, mediaDeleteHistory = listOf(receipt))
        }
        compose.onNodeWithText(resourceText(R.string.media_selected_count, 1)).assertIsDisplayed()
        compose.onNodeWithContentDescription(resourceText(R.string.delete_selected_media, 1)).performClick()
        compose.onNodeWithText(resourceText(R.string.delete)).performClick()
        compose.runOnIdle {
            org.junit.Assert.assertNotEquals(oldSelection.requests.single().selectionToken,
                requireNotNull(opening).requests.single().selectionToken)
        }
    }

    @Test
    fun bridgeHostConfirmationShowsTheFrozenConnectedEndpointAndRemoteLocation() {
        val item = CameraMediaItem("gphoto2-host:U1lOVEhFVElDLkpQRw", "SYNTHETIC.JPG", "image")
        val info = requireNotNull(CameraUiState().withOfflinePreview().info).copy(
            bridgeEngine = "libgphoto2", bridgeEndpoint = "https://bridge.example:8443")
        val selection = MediaDeleteSelection(listOf(item), MediaDeleteOwner(info, 9),
            dev.openeos.control.data.CameraTransport.DESKTOP_BRIDGE,
            bridgeEngine = info.bridgeEngine, bridgeEndpoint = info.bridgeEndpoint)
        compose.setContent { MaterialTheme(colorScheme = OpenEosColorScheme) {
            MediaDeleteConfirmation(selection, true, {}, {})
        } }
        compose.onNodeWithText(resourceText(R.string.media_delete_bridge_endpoint,
            "https://bridge.example:8443", "libgphoto2")).assertIsDisplayed()
        compose.onNodeWithText(resourceText(R.string.media_delete_source_desktop)).assertIsDisplayed()
        compose.onNodeWithText(resourceText(R.string.media_delete_source_android)).assertDoesNotExist()
        compose.onNodeWithText(resourceText(R.string.media_delete_source_camera)).assertDoesNotExist()
    }

    @Test
    fun hostCaptureConfirmationNamesAndroidPrivateStorage() {
        val item = CameraMediaItem("usb-host:SYNTHETIC.JPG", "SYNTHETIC.JPG", "image")
        val state = CameraUiState().withOfflinePreview().copy(previewMode = false, uiMode = UiMode.MEDIA,
            transport = dev.openeos.control.data.CameraTransport.USB_PTP, mediaItems = listOf(item))
        compose.setContent { MaterialTheme(colorScheme = OpenEosColorScheme) { MediaScreen(state, noOpActions()) } }
        compose.onNodeWithContentDescription(resourceText(R.string.media_actions, item.name)).performClick()
        compose.onNodeWithText(resourceText(R.string.delete_media, item.name)).performScrollTo().performClick()
        compose.onNodeWithText(resourceText(R.string.media_delete_source_android)).assertIsDisplayed()
        compose.onNodeWithText(resourceText(R.string.media_delete_source_camera)).assertDoesNotExist()
    }

    @Test
    fun selectedMediaMetadataActionDispatchesTheCompleteSelection() {
        val preview = CameraUiState().withOfflinePreview()
        val state = preview.copy(previewMode = false, uiMode = UiMode.MEDIA)
        val selected = state.mediaItems.take(2)
        var protectedItems = emptyList<CameraMediaItem>()
        var protection: Boolean? = null
        val actions = noOpActions().copy(
            setMediaProtectionBatch = { items, enabled ->
                protectedItems = items
                protection = enabled
            },
        )
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) { MediaScreen(state, actions) }
        }

        compose.onNodeWithContentDescription(resourceText(R.string.select_media_item, selected[0].name))
            .performSemanticsAction(SemanticsActions.OnLongClick)
        compose.onNodeWithContentDescription(resourceText(R.string.select_media_item, selected[1].name))
            .performClick()
        compose.onNodeWithContentDescription(resourceText(R.string.edit_selected_media, 2)).performClick()
        compose.onNodeWithText(resourceText(R.string.protect_selected_media)).performClick()

        compose.runOnIdle {
            assertEquals(selected, protectedItems)
            assertEquals(true, protection)
        }
    }

    @Test
    fun selectedMediaCanBeHandedToSereinWithoutChangingCameraMedia() {
        val preview = CameraUiState().withOfflinePreview()
        val state = preview.copy(previewMode = false, uiMode = UiMode.MEDIA)
        val selected = state.mediaItems.take(2)
        var handedOff = emptyList<CameraMediaItem>()
        val actions = noOpActions().copy(openInSerein = { handedOff = it })
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) { MediaScreen(state, actions) }
        }

        compose.onNodeWithContentDescription(resourceText(R.string.select_media_item, selected[0].name))
            .performSemanticsAction(SemanticsActions.OnLongClick)
        compose.onNodeWithContentDescription(resourceText(R.string.select_media_item, selected[1].name))
            .performClick()
        compose.onNodeWithContentDescription(
            resourceText(R.string.open_selected_in_serein, selected.size),
        ).performClick()

        compose.runOnIdle { assertEquals(selected, handedOff) }
    }

    @Test
    fun mediaSelectionActionsRemainReachableInTraditionalChineseAtLargeText() {
        val preview = CameraUiState().withOfflinePreview()
        val state = preview.copy(previewMode = false, uiMode = UiMode.MEDIA)
        val first = state.mediaItems.first()
        val protectionRequests = mutableListOf<Pair<List<CameraMediaItem>, Boolean>>()
        val actions = noOpActions().copy(
            setMediaProtectionBatch = { items, enabled -> protectionRequests += items to enabled },
        )
        lateinit var contentDensity: androidx.compose.ui.unit.Density
        assertTrue(state.supports(CameraFeature.MEDIA_PROTECT))
        compose.setContent {
            DeviceConfigurationOverride(
                DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 800.dp)),
            ) {
                DeviceConfigurationOverride(
                    DeviceConfigurationOverride.Locales(LocaleList("zh-TW")),
                ) {
                    DialogFontScaleOverride(1.3f) {
                        MaterialTheme(colorScheme = OpenEosColorScheme) {
                            contentDensity = LocalDensity.current
                            MediaScreen(state, actions)
                        }
                    }
                }
            }
        }

        compose.onNodeWithContentDescription("選取 ${first.name}")
            .performSemanticsAction(SemanticsActions.OnLongClick)
        compose.onNodeWithText("已選取 1 個").assertIsDisplayed()
        val controls = listOf(
            "離開媒體選取模式", "全選顯示項目", "在 Serein 編輯選取的 1 個項目",
            "下載選取的 1 個項目", "編輯選取的 1 個項目", "刪除選取的 1 個項目",
        ).map { description ->
            compose.onNode(
                androidx.compose.ui.test.hasContentDescription(description) and androidx.compose.ui.test.hasClickAction(),
            ).assertIsDisplayed().fetchSemanticsNode()
        }
        compose.runOnIdle {
            val minimumTarget = with(contentDensity) { 48.dp.toPx() }
            val fullBounds = controls.map { node ->
                val full = androidx.compose.ui.geometry.Rect(node.positionInWindow, androidx.compose.ui.geometry.Size(
                    node.size.width.toFloat(), node.size.height.toFloat(),
                ))
                val clipped = node.boundsInWindow
                assertTrue("Full selection touch targets must be at least 48dp", full.width >= minimumTarget - 1f && full.height >= minimumTarget - 1f)
                assertTrue("Selection actions must not be clipped by their parent", full.left >= clipped.left - 1f &&
                    full.top >= clipped.top - 1f && full.right <= clipped.right + 1f && full.bottom <= clipped.bottom + 1f)
                val view = (node.root as androidx.compose.ui.platform.ViewRootForTest).view
                val visible = android.graphics.Rect()
                assertTrue("The selection toolbar Android root must be visible", view.getLocalVisibleRect(visible))
                val location = IntArray(2).also(view::getLocationOnScreen)
                val screen = node.positionOnScreen
                assertTrue("Full selection actions must fit the actual window", screen.x >= visible.left + location[0] - 1f &&
                    screen.y >= visible.top + location[1] - 1f &&
                    screen.x + node.size.width <= visible.right + location[0] + 1f &&
                    screen.y + node.size.height <= visible.bottom + location[1] + 1f)
                full
            }
            fullBounds.forEachIndexed { index, bounds ->
                fullBounds.drop(index + 1).forEach { other ->
                    assertFalse("Selection actions must not overlap", bounds.overlaps(other))
                }
            }
        }
        compose.onNodeWithContentDescription("全選顯示項目").performTouchInput { click() }
        compose.onNodeWithText("已選取 ${state.mediaItems.size} 個").assertIsDisplayed()
        compose.onNodeWithContentDescription("取消選取顯示項目").performTouchInput { click() }
        compose.onNodeWithContentDescription("離開媒體選取模式").assertDoesNotExist()
        compose.onNodeWithContentDescription("選取 ${first.name}")
            .performSemanticsAction(SemanticsActions.OnLongClick)
        compose.onNodeWithContentDescription("編輯選取的 1 個項目").performClick()
        val sheet = compose.onNodeWithTag("media-batch-metadata-sheet").assertIsDisplayed().fetchSemanticsNode()
        val sheetResources = compose.runOnIdle {
            // Verify the real Dialog context, not just the parent composition override.
            (sheet.root as androidx.compose.ui.platform.ViewRootForTest).view.resources.also { resources ->
                assertEquals("zh-TW", resources.configuration.locales[0].toLanguageTag())
                assertEquals(1.3f, resources.configuration.fontScale, 0.01f)
                assertEquals(1.3f, sheet.layoutInfo.density.fontScale, 0.01f)
                assertEquals("全部保護", resources.getString(R.string.protect_selected_media))
                assertEquals("全部取消保護", resources.getString(R.string.unprotect_selected_media))
            }
        }
        val inSheet = hasAnyAncestor(hasTestTag("media-batch-metadata-sheet"))
        compose.onNode(hasText(sheetResources.getString(R.string.edit_selected_media, 1)) and inSheet)
            .assertIsDisplayed()
        listOf(R.string.protect_selected_media to true, R.string.unprotect_selected_media to false)
            .forEachIndexed { index, (label, enabled) ->
                compose.onNode(
                    hasText(sheetResources.getString(label)) and inSheet and androidx.compose.ui.test.hasClickAction(),
                ).performScrollTo().assertIsDisplayed().assertIsEnabled().performTouchInput { click() }
                compose.runOnIdle {
                    assertEquals(index + 1, protectionRequests.size)
                    assertEquals(listOf(first) to enabled, protectionRequests.last())
                }
            }
    }

    @Test
    fun mediaMetadataSheetLoadsAndDispatchesOnlyAdvertisedActions() {
        val item = CameraMediaItem(
            id = "ccapi:image",
            name = "IMG_0042.JPG",
            kind = "image",
            protected = false,
            archived = false,
            rating = 2,
            rotationDegrees = 0,
        )
        val preview = CameraUiState().withOfflinePreview()
        val state = preview.copy(previewMode = false, uiMode = UiMode.MEDIA, mediaItems = listOf(item))
        var loaded: CameraMediaItem? = null
        var protection: Boolean? = null
        var archived: Boolean? = null
        var rating: Int? = null
        var rotation: Int? = null
        val actions = noOpActions().copy(
            loadMediaInfo = { loaded = it },
            setMediaProtection = { _, value -> protection = value },
            setMediaArchived = { _, value -> archived = value },
            setMediaRating = { _, value -> rating = value },
            setMediaRotation = { _, value -> rotation = value },
        )
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) { MediaScreen(state, actions) }
        }

        compose.onNodeWithContentDescription(resourceText(R.string.media_actions, item.name)).performClick()
        compose.waitForIdle()
        compose.runOnIdle { assertEquals(item, loaded) }

        compose.onNodeWithContentDescription(resourceText(R.string.protect_media, item.name)).performClick()
        compose.onNodeWithContentDescription(resourceText(R.string.archive_media, item.name)).performClick()
        compose.onNodeWithContentDescription(resourceText(R.string.set_media_rating, item.name, 4)).performClick()
        compose.onNodeWithText(resourceText(R.string.rotation_degrees_short, 180)).performClick()
        compose.runOnIdle {
            assertEquals(true, protection)
            assertEquals(true, archived)
            assertEquals(4, rating)
            assertEquals(180, rotation)
        }
    }

    @Test
    fun mediaMetadataSheetHidesProtectionActionsWhenItemStatusIsUnknown() {
        val item = CameraMediaItem(
            id = "usb-host:IMG_0042.JPG",
            name = "IMG_0042.JPG",
            kind = "image",
            protected = null,
        )
        val preview = CameraUiState().withOfflinePreview()
        val state = preview.copy(previewMode = false, uiMode = UiMode.MEDIA, mediaItems = listOf(item))
        var loaded: CameraMediaItem? = null
        val actions = noOpActions().copy(loadMediaInfo = { loaded = it })
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) { MediaScreen(state, actions) }
        }

        compose.onNodeWithContentDescription(resourceText(R.string.media_actions, item.name)).performClick()
        compose.waitForIdle()

        compose.runOnIdle { assertEquals(item, loaded) }
        compose.onNodeWithContentDescription(resourceText(R.string.protect_media, item.name)).assertDoesNotExist()
        compose.onNodeWithContentDescription(resourceText(R.string.unprotect_media, item.name)).assertDoesNotExist()
    }

    @Test
    fun mediaMetadataSheetHidesRatingForExplicitlyUnsupportedItem() {
        val item = CameraMediaItem(
            id = "usb-host:IMG_0042.JPG",
            name = "IMG_0042.JPG",
            kind = "image",
            ratingWritable = false,
        )
        val preview = CameraUiState().withOfflinePreview()
        val state = preview.copy(previewMode = false, uiMode = UiMode.MEDIA, mediaItems = listOf(item))
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) { MediaScreen(state, noOpActions()) }
        }

        compose.onNodeWithContentDescription(resourceText(R.string.media_actions, item.name)).performClick()
        compose.waitForIdle()

        compose.onNodeWithContentDescription(resourceText(R.string.set_media_rating, item.name, 1))
            .assertDoesNotExist()
        compose.onNodeWithContentDescription(resourceText(R.string.clear_media_rating, item.name))
            .assertDoesNotExist()
    }

    @Test
    fun mediaDownloadShowsProgressAndCancelAction() {
        val name = "R6M3_0002.MP4"
        val state = CameraUiState().withOfflinePreview().copy(
            uiMode = UiMode.MEDIA,
            activeMediaDownloadName = name,
            mediaDownloadProgress = CameraMediaTransferProgress(
                bytesTransferred = 32L * 1024L * 1024L,
                totalBytes = 128L * 1024L * 1024L,
            ),
            pendingOperations = setOf(CameraOperation.MEDIA),
        )
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) {
                MediaScreen(state, noOpActions())
            }
        }

        compose.onNodeWithText(resourceText(R.string.downloading_media, name)).assertIsDisplayed()
        compose.onNodeWithText("32.0 MB / 128.0 MB (25%)").assertIsDisplayed()
        compose.onNodeWithContentDescription(resourceText(R.string.cancel_media_download)).assertIsDisplayed()
    }

    @Test
    fun mediaMetadataSheetHidesArchiveActionsWhenItemStatusIsUnknown() {
        val item = CameraMediaItem(
            id = "ccapi:IMG_0042.JPG",
            name = "IMG_0042.JPG",
            kind = "image",
            archived = null,
        )
        val preview = CameraUiState().withOfflinePreview()
        val state = preview.copy(previewMode = false, uiMode = UiMode.MEDIA, mediaItems = listOf(item))
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) { MediaScreen(state, noOpActions()) }
        }

        compose.onNodeWithContentDescription(resourceText(R.string.media_actions, item.name)).performClick()
        compose.waitForIdle()

        compose.onNodeWithContentDescription(resourceText(R.string.archive_media, item.name)).assertDoesNotExist()
        compose.onNodeWithContentDescription(resourceText(R.string.unarchive_media, item.name)).assertDoesNotExist()
    }

    @Test
    fun mediaUploadActionIsHiddenWithoutAdvertisedCapability() {
        val state = CameraUiState().withOfflinePreview().copy(uiMode = UiMode.MEDIA)
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) {
                MediaScreen(state, noOpActions())
            }
        }

        compose.onNodeWithContentDescription(resourceText(R.string.upload_media)).assertDoesNotExist()
    }

    @Test
    fun mediaUploadShowsProgressAndCancelActionWhenAdvertised() {
        val name = "EDITED_0001.JPG"
        val preview = CameraUiState().withOfflinePreview()
        val capabilities = requireNotNull(preview.capabilities)
        val state = preview.copy(
            previewMode = false,
            uiMode = UiMode.MEDIA,
            activeMediaUploadName = name,
            mediaUploadProgress = CameraMediaTransferProgress(
                bytesTransferred = 8L * 1024L * 1024L,
                totalBytes = 32L * 1024L * 1024L,
            ),
            pendingOperations = setOf(CameraOperation.MEDIA),
            capabilities = capabilities.copy(
                matrix = capabilities.matrix.copy(
                    supported = capabilities.matrix.supported + CameraFeature.MEDIA_UPLOAD,
                ),
            ),
        )
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) {
                MediaScreen(state, noOpActions())
            }
        }

        compose.onNodeWithContentDescription(resourceText(R.string.upload_media)).assertIsDisplayed().assertIsNotEnabled()
        compose.onNodeWithText(resourceText(R.string.uploading_media, name)).assertIsDisplayed()
        compose.onNodeWithText("8.0 MB / 32.0 MB (25%)").assertIsDisplayed()
        compose.onNodeWithContentDescription(resourceText(R.string.cancel_media_upload)).assertIsDisplayed()
    }

    @Test
    fun unknownUploadShowsInspectionActionWithoutSuccessOrAutomaticRetry() {
        var refreshes = 0
        var uploads = 0
        val state = CameraUiState().withOfflinePreview().copy(previewMode = false, uiMode = UiMode.MEDIA,
            mediaUploadStatus = dev.openeos.control.data.MediaUploadStatus.UNCERTAIN)
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) {
                MediaScreen(state, noOpActions().copy(refreshMedia = { refreshes++ }, uploadMedia = { uploads++ }))
            }
        }
        compose.onNodeWithText(resourceText(R.string.media_upload_uncertain)).assertIsDisplayed()
        compose.onNodeWithText(resourceText(R.string.media_upload_inspect)).performClick()
        compose.runOnIdle { assertEquals(1, refreshes); assertEquals(0, uploads) }
    }

    @Test
    fun locallyPreparingUploadIsNotPresentedAsSending() {
        val state = CameraUiState().withOfflinePreview().copy(previewMode = false, uiMode = UiMode.MEDIA,
            activeMediaUploadName = "SAME.JPG", mediaUploadStatus = dev.openeos.control.data.MediaUploadStatus.PREPARING)
        compose.setContent { MaterialTheme(colorScheme = OpenEosColorScheme) { MediaScreen(state, noOpActions()) } }
        compose.onNodeWithText(resourceText(R.string.preparing_media_upload, "SAME.JPG")).assertIsDisplayed()
        compose.onNodeWithText(resourceText(R.string.uploading_media, "SAME.JPG")).assertDoesNotExist()
    }

    @Test
    fun photoStateShowsModeSelectorAndExplainsMissingStillCaptureCapability() {
        var selectedMode: CaptureMode? = null
        compose.setContent {
            MaterialTheme {
                CameraControlScreen(
                    connectedState(),
                    noOpActions().copy(setCaptureMode = { selectedMode = it }),
                )
            }
        }
        compose.onNodeWithTag("capture-mode-PHOTO").assertIsDisplayed().assertIsSelected()
        compose.onNodeWithTag("capture-mode-VIDEO").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(null, selectedMode) }
        compose.onNodeWithTag("shooting-setting-apply-capture-mode").performClick()
        compose.runOnIdle { assertEquals(CaptureMode.VIDEO, selectedMode) }
        compose.onNodeWithText(resourceText(R.string.capture_not_supported)).assertIsDisplayed()
    }

    @Test
    fun captureModeSelectionRequiresApplyAndSameValueTapCreatesNewRevision() {
        val base = connectedState()
        val state = mutableStateOf(base.copy(capabilities = base.capabilities?.copy(
            advancedSettings = listOf(CameraSettingControl("moviemode", "Movie mode", "off", listOf("off", "on"))))))
        val submitted = mutableListOf<ShootingSettingDraft>()
        compose.setContent {
            MaterialTheme {
                CameraControlScreen(state.value, noOpActions().copy(submitShootingSetting = { submitted += it }))
            }
        }
        compose.onNodeWithTag("capture-mode-VIDEO").performClick()
        compose.runOnIdle {
            assertTrue(submitted.isEmpty())
            assertEquals(CaptureMode.PHOTO, state.value.captureMode)
        }
        compose.onNodeWithTag("shooting-setting-apply-capture-mode").performClick().assertIsNotEnabled()
        compose.runOnIdle {
            assertEquals(1, submitted.size)
            assertEquals("moviemode", submitted.single().request.key)
            assertEquals("on", submitted.single().request.requestedValue)
            assertEquals(CaptureMode.PHOTO, state.value.captureMode)
        }
        compose.onNodeWithTag("capture-mode-VIDEO").performClick()
        compose.onNodeWithTag("shooting-setting-apply-capture-mode").assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(2, submitted.size)
            assertTrue(submitted.last().revision > submitted.first().revision)
            assertEquals(submitted.first().token, submitted.last().token)
            state.value = state.value.copy(status = state.value.status?.copy(recording = true))
        }
        compose.onNodeWithTag("capture-mode-PHOTO").assertIsNotEnabled()
        compose.onNodeWithTag("shooting-setting-apply-capture-mode").assertIsNotEnabled()
    }

    @Test
    fun rtpAudioMonitorIsCapabilityGatedDefaultMutedAndDispatchesExplicitEnable() {
        var requested: Boolean? = null
        val state = connectedState().copy(
            activeSettingPicker = SettingPicker.LIVE_VIEW,
            liveViewSource = LiveViewSource.CCAPI_RTP,
            liveViewAudioStatus = NativeLiveViewAudioStatus(
                advertised = true,
                available = true,
                enabled = false,
                codec = "MP4A-LATM",
                rtpPort = 12_010,
                rtpClockRate = 48_000,
                channels = 2,
            ),
        )
        compose.setContent {
            MaterialTheme {
                CameraControlScreen(
                    state,
                    noOpActions().copy(setRtpAudioEnabled = { requested = it }),
                )
            }
        }

        compose.onNodeWithTag("rtp-audio-toggle")
            .performScrollTo()
            .assertIsDisplayed()
            .assertIsEnabled()
            .performClick()
        compose.runOnIdle { assertEquals(true, requested) }
    }

    @Test
    fun rtpAudioMonitorIsHiddenWhenSdpDoesNotAdvertiseAudio() {
        compose.setContent {
            MaterialTheme {
                CameraControlScreen(
                    connectedState().copy(
                        activeSettingPicker = SettingPicker.LIVE_VIEW,
                        liveViewSource = LiveViewSource.CCAPI_RTP,
                    ),
                    noOpActions(),
                )
            }
        }

        compose.onNodeWithTag("rtp-audio-toggle").assertDoesNotExist()
    }

    @Test
    fun advertisedButUnavailableRtpAudioShowsARealDisabledState() {
        val failure = "Unsupported Canon RTP audio format"
        compose.setContent {
            MaterialTheme {
                CameraControlScreen(
                    connectedState().copy(
                        activeSettingPicker = SettingPicker.LIVE_VIEW,
                        liveViewSource = LiveViewSource.CCAPI_RTP,
                        liveViewAudioStatus = NativeLiveViewAudioStatus(
                            advertised = true,
                            available = false,
                            codec = "AAC-HBR",
                            error = failure,
                        ),
                    ),
                    noOpActions(),
                )
            }
        }

        compose.onNodeWithTag("rtp-audio-toggle")
            .performScrollTo()
            .assertIsDisplayed()
            .assertIsNotEnabled()
        compose.onNodeWithText(failure).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun quarterTurnCapabilityWarningKeepsTheFullReadableMessage() {
        val message = resourceText(R.string.capture_not_supported)
        val base = connectedState()
        val state = base.copy(
            capabilities = base.capabilities?.copy(
                matrix = CapabilityMatrix(
                    supported = base.capabilities.matrix.supported +
                        CameraFeature.LIVE_VIEW_MAGNIFICATION,
                ),
                liveView = base.capabilities.liveView.copy(
                    magnifications = listOf(
                        LiveViewMagnification.X1,
                        LiveViewMagnification.X5,
                        LiveViewMagnification.X10,
                    ),
                    currentMagnification = LiveViewMagnification.X1,
                ),
            ),
        )
        compose.setContent {
            DeviceConfigurationOverride(
                DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 800.dp)),
            ) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(1.5f)) {
                    CompositionLocalProvider(
                        LocalCameraControlRotation provides -90f,
                        LocalCameraControlTargetRotation provides -90f,
                    ) {
                        MaterialTheme { CameraControlScreen(state, noOpActions()) }
                    }
                }
            }
        }

        compose.onNodeWithTag("capability-warning-surface", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText(message).assertIsDisplayed()
        compose.onNodeWithContentDescription(message).assertIsDisplayed()
        compose.onNodeWithTag("capability-warning-message", useUnmergedTree = true).assertIsDisplayed()
        compose.onAllNodesWithTag("capability-warning-message-overflow", useUnmergedTree = true)
            .assertCountEquals(0)
        val warningBounds = compose
            .onNodeWithTag("capability-warning-surface", useUnmergedTree = true)
            .fetchSemanticsNode()
            .boundsInRoot
        val warningSlotBounds = compose
            .onNodeWithTag("capability-warning-rotation", useUnmergedTree = true)
            .fetchSemanticsNode()
            .boundsInRoot
        val liveViewBounds = compose
            .onNodeWithTag("live-view-frame")
            .fetchSemanticsNode()
            .boundsInRoot
        val exposureBounds = compose
            .onNodeWithTag("exposure-control-ISO")
            .fetchSemanticsNode()
            .boundsInRoot
        val magnificationBounds = compose
            .onNodeWithTag("live-view-magnification")
            .fetchSemanticsNode()
            .boundsInRoot
        assertTrue(
            "Full rotated warning $warningBounds must stay inside the viewfinder $liveViewBounds",
            warningBounds.left >= liveViewBounds.left &&
                warningBounds.top >= liveViewBounds.top &&
                warningBounds.right <= liveViewBounds.right &&
                warningBounds.bottom <= liveViewBounds.bottom,
        )
        assertTrue(
            "A side-facing warning must retain a wide reading area from the user's viewpoint: $warningSlotBounds",
            warningSlotBounds.height > warningSlotBounds.width,
        )
        assertTrue(
            "Capability warning must not move or overlap the fixed exposure rail",
            warningBounds.bottom <= exposureBounds.top,
        )
        assertTrue(
            "Capability warning $warningBounds must not cover magnification $magnificationBounds",
            warningBounds.right <= magnificationBounds.left ||
                warningBounds.left >= magnificationBounds.right ||
                warningBounds.bottom <= magnificationBounds.top ||
                warningBounds.top >= magnificationBounds.bottom,
        )
    }

    @Test
    fun quarterTurnKeepsLongErrorsInsideACompactReadableNotice() {
        val message = "Camera request failed after checking every advertised CCAPI endpoint."
        compose.setContent {
            DeviceConfigurationOverride(
                DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 800.dp)),
            ) {
                CompositionLocalProvider(
                    LocalCameraControlRotation provides -90f,
                    LocalCameraControlTargetRotation provides -90f,
                ) {
                    MaterialTheme {
                        Box(Modifier.fillMaxSize()) {
                            Box(Modifier.align(Alignment.BottomCenter)) {
                                ErrorBanner(message, onDismiss = {})
                            }
                        }
                    }
                }
            }
        }

        compose.onNodeWithText(message).assertIsDisplayed()
        val notice = compose
            .onNodeWithTag("camera-error-rotation", useUnmergedTree = true)
            .fetchSemanticsNode()
            .boundsInRoot
        val copy = compose.onNodeWithText(message).fetchSemanticsNode().boundsInRoot
        assertTrue("Side-facing error notice should remain wide to the user: $notice", notice.height > notice.width)
        assertTrue(
            "Long error copy $copy must stay inside its stable notice $notice",
            copy.left >= notice.left && copy.top >= notice.top &&
                copy.right <= notice.right && copy.bottom <= notice.bottom,
        )
    }

    @Test
    fun socketTimeoutErrorShowsReadableLocalizedCopyInsteadOfExceptionChain() {
        val raw = "SocketTimeoutException: timeout\nCaused by: SocketException: socket closed"
        val expected = resourceText(R.string.camera_error_timeout)
        compose.setContent {
            MaterialTheme { ErrorBanner(raw, onDismiss = {}) }
        }

        compose.onNodeWithText(expected).assertIsDisplayed()
        compose.onNodeWithText(raw).assertDoesNotExist()
    }

    @Test
    fun recordingDisablesCaptureModeSelector() {
        val base = connectedState()
        val state = base.copy(
            captureMode = CaptureMode.VIDEO,
            status = base.status?.copy(recording = true),
        )
        compose.setContent { MaterialTheme { CameraControlScreen(state, noOpActions()) } }

        compose.onNodeWithTag("capture-mode-PHOTO").assertIsNotEnabled()
        compose.onNodeWithTag("capture-mode-VIDEO").assertIsSelected().assertIsNotEnabled()
    }

    @Test
    fun temperatureRestrictionDisablesStartsButKeepsRecordingStopAvailable() {
        val base = connectedState()
        var recordingToggleCount = 0
        val state = mutableStateOf(
            base.copy(
                status = base.status?.copy(temperature = CameraTemperatureStatus.DISABLE_RELEASE),
            ),
        )
        compose.setContent {
            MaterialTheme {
                CameraControlScreen(
                    state.value,
                    noOpActions().copy(toggleRecording = { recordingToggleCount += 1 }),
                )
            }
        }

        compose.onNodeWithTag("temperature-status-banner").assertIsDisplayed()
        compose.onNodeWithTag("capture-button", useUnmergedTree = true).assertIsNotEnabled()

        compose.runOnIdle {
            state.value = state.value.copy(
                captureMode = CaptureMode.VIDEO,
                status = state.value.status?.copy(
                    recording = true,
                    temperature = CameraTemperatureStatus.RESTRICTION_MOVIE_RECORDING,
                ),
            )
        }
        compose.onNodeWithTag("capture-button", useUnmergedTree = true)
            .assertIsEnabled()
            .performClick()
        compose.runOnIdle { assertEquals(1, recordingToggleCount) }
    }

    @Test
    fun bulbModeUsesTheCentralShutterForStartAndStop() {
        var toggleCount = 0
        val base = connectedState()
        val capabilities = requireNotNull(base.capabilities).copy(
            advancedSettings = listOf(
                CameraSettingControl("shootingmode", "Shooting mode", "Bulb", listOf("Manual", "Bulb")),
            ),
            matrix = CapabilityMatrix(supported = setOf(CameraFeature.BULB_EXPOSURE)),
        )
        val state = mutableStateOf(base.copy(capabilities = capabilities))
        compose.setContent {
            MaterialTheme {
                CameraControlScreen(
                    state.value,
                    noOpActions().copy(toggleBulbExposure = { toggleCount += 1 }),
                )
            }
        }

        compose.onNodeWithContentDescription(resourceText(R.string.start_bulb_exposure)).performClick()
        compose.runOnIdle {
            assertEquals(1, toggleCount)
            state.value = state.value.copy(
                status = state.value.status?.copy(bulbExposureActive = true),
                bulbStartedAtMillis = android.os.SystemClock.elapsedRealtime(),
            )
        }
        compose.onNodeWithContentDescription(resourceText(R.string.stop_bulb_exposure)).assertIsDisplayed()
        compose.onNodeWithText(resourceText(R.string.bulb_exposure_time, "00:00")).assertIsDisplayed()
        compose.onNodeWithTag("exposure-control-ISO").assertIsNotEnabled()
    }

    @Test
    fun cameraSupportIsAvailableBeforeConnectingWithoutOpeningAnyPage() {
        compose.setContent { MaterialTheme { ConnectionScreen(CameraUiState(), noOpActions()) } }
        compose.onNodeWithTag("camera-support").assertIsDisplayed().performClick()
        for (id in listOf(R.string.support_private, R.string.support_email, R.string.workshop_feedback,
            R.string.support_privacy, R.string.support_account_deletion)) {
            compose.onNodeWithText(resourceText(id)).performScrollTo().assertIsDisplayed()
        }
        compose.onNodeWithText(resourceText(R.string.compat_share)).assertDoesNotExist()
        compose.onNodeWithContentDescription(resourceText(R.string.cancel)).performClick()
        compose.onNodeWithTag("camera-support").assertIsDisplayed()
    }

    @Test
    fun unavailableBrowserShowsTheBlankSupportUrlWithoutSharingTheCameraSummary() {
        val opens = mutableListOf<Intent>()
        val noBrowser = object : ContextWrapper(compose.activity) {
            override fun startActivity(intent: Intent) {
                opens += intent
                throw ActivityNotFoundException()
            }
        }
        val state = connectedState()
        compose.setContent {
            CompositionLocalProvider(LocalContext provides noBrowser) {
                MaterialTheme { androidx.compose.foundation.layout.Column { CameraSupportContent(state) } }
            }
        }
        compose.runOnIdle { assertTrue(opens.isEmpty()) }
        compose.onNodeWithText(resourceText(R.string.support_private)).performClick()
        compose.onNodeWithText(resourceText(R.string.support_no_browser)).assertIsDisplayed()
        compose.onNodeWithText(resourceText(R.string.support_email)).assertIsDisplayed()
        val opened = compose.runOnIdle { opens.single() }
        assertEquals(Intent.ACTION_VIEW, opened.action)
        assertTrue(opened.hasCategory(Intent.CATEGORY_BROWSABLE))
        assertTrue(opened.extras == null && opened.clipData == null && opened.flags == 0)
        val url = requireNotNull(opened.dataString)
        assertTrue(url in listOf("https://guzzzi.com", "https://guzzzi.com/en").map {
            "$it/contact?from=software%3Aopen-eos-control&intent=support"
        })
        compose.onNodeWithText(url).assertIsDisplayed()
    }

    @Test
    fun failedConnectionShowsReportWithoutRetryOrDismissal() {
        val state = CameraUiState(connectionRecovery = ConnectionRecovery(
            ConnectionAttemptTarget.CCAPI, ConnectionFailureReason.TIMEOUT,
        ))
        compose.setContent { MaterialTheme { ConnectionScreen(state, noOpActions()) } }
        compose.onNodeWithText(resourceText(R.string.compat_report)).performScrollTo().performClick()
        compose.onNodeWithText(resourceText(R.string.compat_disconnected)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(resourceText(R.string.compat_show_details)).performScrollTo().performClick()
        compose.onNodeWithTag("report-preview").performScrollTo().assertTextContains("TIMEOUT", substring = true)
        compose.onNodeWithContentDescription(resourceText(R.string.cancel)).performClick()
        compose.onNodeWithTag("connection-recovery").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun compatibilityReportPreviewsChosenTopicAndCancelsWithoutLeavingDebug() {
        compose.setContent { MaterialTheme { DebugScreen(connectedState().copy(uiMode = UiMode.DEBUG), noOpActions()) } }
        compose.onNodeWithText(resourceText(R.string.compat_report)).performClick()
        compose.onNodeWithTag("report-topic").performScrollTo().performClick()
        compose.onNodeWithText(resourceText(R.string.compat_focus)).performClick()
        compose.onNodeWithTag("report-preview").assertDoesNotExist()
        compose.onNodeWithText(resourceText(R.string.compat_show_details)).performScrollTo().performClick()
        compose.onNodeWithTag("report-preview").performScrollTo().assertTextContains("AUTOFOCUS", substring = true)
        compose.onNodeWithText(resourceText(R.string.compat_share)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("report-topic").performScrollTo().performClick()
        compose.onNodeWithText(resourceText(R.string.compat_shutter)).performClick()
        compose.onNodeWithTag("report-preview").assertDoesNotExist()
        compose.onNodeWithText(resourceText(R.string.compat_share)).assertDoesNotExist()
        compose.onNodeWithContentDescription(resourceText(R.string.cancel)).performClick()
        compose.onNodeWithTag("report-preview").assertDoesNotExist()
        compose.onNodeWithText(resourceText(R.string.overview)).assertIsDisplayed()
    }

    @Test
    fun debugStateShowsDiagnosticSections() {
        compose.setContent { MaterialTheme { DebugScreen(connectedState().copy(uiMode = UiMode.DEBUG), noOpActions()) } }
        compose.onNodeWithText(resourceText(R.string.overview)).assertIsDisplayed()
        compose.onNodeWithText(resourceText(R.string.capability_evidence)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("GET /ccapi").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("POST /ccapi/ver100/shooting/control/shutterbutton")
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNodeWithText(resourceText(R.string.validation_coverage)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(resourceText(R.string.unverified_advertised_features))
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNodeWithText("CCAPI").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("USB / PTP").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun physicalValidationShowsOnlyObservedAdvertisedFeaturesAndCallsAction() {
        var confirmed: Pair<CameraFeature, Boolean>? = null
        val base = connectedState()
        val state = base.copy(
            uiMode = UiMode.DEBUG,
            capabilities = base.capabilities?.copy(
                matrix = CapabilityMatrix(
                    supported = setOf(CameraFeature.STILL_CAPTURE, CameraFeature.LIVE_VIEW),
                ),
                evidence = base.capabilities.evidence.copy(
                    observedFeatures = setOf(CameraFeature.STILL_CAPTURE),
                ),
            ),
        )
        compose.setContent {
            MaterialTheme {
                DebugScreen(
                    state,
                    noOpActions().copy(setOperatorConfirmation = { feature, value ->
                        confirmed = feature to value
                    }),
                )
            }
        }

        compose.onNodeWithTag("physical-confirmation-STILL_CAPTURE")
            .performScrollTo()
            .assertIsDisplayed()
            .assertHeightIsAtLeast(48.dp)
        compose.onAllNodesWithTag("physical-confirmation-LIVE_VIEW").assertCountEquals(0)
        compose.onNodeWithContentDescription(
            resourceText(R.string.physical_validation_confirmation_description, "STILL_CAPTURE"),
        ).performClick()
        compose.runOnIdle {
            assertEquals(CameraFeature.STILL_CAPTURE to true, confirmed)
        }
        compose.onNodeWithTag("copy-physical-validation-record").assertIsEnabled()
    }

    @Test
    fun simulatorCannotCreatePhysicalValidationRecord() {
        val base = connectedState()
        val state = base.copy(
            uiMode = UiMode.DEBUG,
            info = base.info?.copy(api = "simulated-ccapi"),
            capabilities = base.capabilities?.copy(
                matrix = CapabilityMatrix(supported = setOf(CameraFeature.STILL_CAPTURE)),
                evidence = base.capabilities.evidence.copy(
                    source = "simulator contract",
                    observedFeatures = setOf(CameraFeature.STILL_CAPTURE),
                ),
            ),
        )
        compose.setContent { MaterialTheme { DebugScreen(state, noOpActions()) } }

        compose.onNodeWithText(resourceText(R.string.physical_validation_simulator_unavailable))
            .performScrollTo()
            .assertIsDisplayed()
        compose.onAllNodesWithTag("physical-confirmation-STILL_CAPTURE").assertCountEquals(0)
        compose.onNodeWithTag("copy-physical-validation-record").assertIsNotEnabled()
    }

    @Test
    fun exposureDialStaysOpenForContinuousAdjustments() {
        val picker = mutableStateOf<SettingPicker?>(null)
        var selectedIso: String? = null
        var selectedShutter: String? = null
        val actions = noOpActions().copy(
            openPicker = { picker.value = it },
            closePicker = { picker.value = null },
            setIso = { selectedIso = it },
            setShutter = { selectedShutter = it },
        )
        compose.setContent {
            MaterialTheme {
                CameraControlScreen(
                    connectedState().copy(activeSettingPicker = picker.value),
                    actions,
                )
            }
        }

        compose.onNodeWithText("ISO").performClick()
        compose.onNodeWithText("1600").performClick()
        compose.runOnIdle { assertEquals(null, selectedIso) }
        compose.onNodeWithTag("shooting-setting-apply-iso").performClick()
        compose.runOnIdle { assertEquals("1600", selectedIso) }
        compose.onNodeWithTag("exposure-picker-SHUTTER").performClick()
        compose.onNodeWithText("1/60").performClick()
        compose.runOnIdle { assertEquals(null, selectedShutter) }
        compose.onNodeWithTag("shooting-setting-apply-shutter").performClick()
        compose.runOnIdle { assertEquals("1/60", selectedShutter) }
        compose.onNodeWithTag("exposure-picker-ISO").assertIsDisplayed()
    }

    @Test
    fun portraitExposurePickerKeepsTabsAndCompleteValuesInSeparateRows() {
        compose.setContent {
            DeviceConfigurationOverride(
                DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 800.dp)),
            ) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(1.5f)) {
                    DeviceConfigurationOverride(
                        DeviceConfigurationOverride.Locales(LocaleList("zh-TW")),
                    ) {
                        MaterialTheme {
                            CameraControlScreen(
                                connectedState().copy(activeSettingPicker = SettingPicker.ISO),
                                noOpActions(),
                            )
                        }
                    }
                }
            }
        }
        compose.waitForIdle()

        val tabs = compose.onNodeWithTag("exposure-picker-tabs").fetchSemanticsNode().boundsInRoot
        val track = compose.onNodeWithTag("exposure-value-track").fetchSemanticsNode().boundsInRoot
        val previous = compose.onNodeWithTag("exposure-option-2").fetchSemanticsNode().boundsInRoot
        val selected = compose.onNodeWithTag("exposure-option-3").fetchSemanticsNode().boundsInRoot
        val next = compose.onNodeWithTag("exposure-option-4").fetchSemanticsNode().boundsInRoot
        val frame = compose.onNodeWithTag("exposure-selection-frame").fetchSemanticsNode().boundsInRoot

        saveVisualSnapshot(stem = "exposure-picker-portrait-zh-TW-150pct")
        assertTrue("Exposure tabs $tabs must stay above the value track $track", tabs.bottom <= track.top + 1f)
        assertTrue(
            "The previous value must be fully visible at the left edge: $previous, $track",
            previous.left >= track.left - 1f && previous.right <= track.right + 1f,
        )
        assertTrue(
            "The next value must be fully visible at the right edge: $next, $track",
            next.left >= track.left - 1f && next.right <= track.right + 1f,
        )
        assertTrue(
            "A phone value track should contain exactly three complete slots: $selected, $track",
            kotlin.math.abs(selected.width * 3f - track.width) < 3f,
        )
        assertTrue(
            "The selection frame must remain inside the selected value: $frame, $selected",
            frame.left >= selected.left && frame.top >= selected.top &&
                frame.right <= selected.right && frame.bottom <= selected.bottom,
        )
    }

    @Test
    fun exposureDialLocksDuringWriteAndRetainsDraftAfterFailure() {
        val state = mutableStateOf(connectedState().copy(activeSettingPicker = SettingPicker.ISO))
        var selectedIso: String? = null
        compose.setContent {
            MaterialTheme {
                CameraControlScreen(
                    state.value,
                    noOpActions().copy(setIso = { selectedIso = it }),
                )
            }
        }

        compose.onNodeWithTag("exposure-option-3").assertIsSelected()
        compose.onNodeWithTag("exposure-option-4").performClick().assertIsSelected()
        compose.runOnIdle { assertEquals(null, selectedIso) }
        compose.onNodeWithTag("shooting-setting-apply-iso").performClick()
        compose.runOnIdle {
            assertEquals("1600", selectedIso)
            state.value = state.value.copy(pendingOperations = setOf(CameraOperation.SETTING))
        }
        compose.onNodeWithTag("exposure-applying").assertIsDisplayed()
        compose.onNodeWithTag("exposure-option-4").assertIsSelected().assertIsNotEnabled()

        compose.runOnIdle { state.value = state.value.copy(pendingOperations = emptySet()) }
        compose.waitForIdle()
        compose.onNodeWithTag("exposure-option-4").assertIsSelected()
        compose.onNodeWithTag("shooting-setting-apply-iso").assertIsNotEnabled()
    }

    @Test
    fun cleanViewHidesHudButKeepsRestoreControl() {
        compose.setContent {
            MaterialTheme {
                CameraControlScreen(connectedState().copy(hudVisible = false), noOpActions())
            }
        }

        compose.onAllNodesWithText("Canon EOS R6 Mark III").assertCountEquals(0)
        compose.onAllNodesWithText("ISO").assertCountEquals(0)
        compose.onNodeWithContentDescription(resourceText(R.string.show_hud)).assertIsDisplayed()
    }

    @Test
    fun gridOverlayIsExposedWhenEnabled() {
        compose.setContent {
            MaterialTheme {
                CameraControlScreen(connectedState().copy(showGrid = true), noOpActions())
            }
        }

        compose.onNodeWithContentDescription(resourceText(R.string.composition_grid)).assertIsDisplayed()
    }

    @Test
    fun decodedFrameRendersPixelAndGeometricMonitoringOverlays() {
        val width = 160
        val height = 90
        val pixels = IntArray(width * height) { index ->
            val x = index % width
            val level = x * 255 / (width - 1)
            0xff000000.toInt() or (level shl 16) or (level shl 8) or level
        }
        val frame = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
        compose.setContent {
            MaterialTheme {
                CameraControlScreen(
                    connectedState().copy(
                        liveViewBitmap = frame,
                        monitorSettings = LiveViewMonitorSettings(
                            histogramVisible = true,
                            waveformVisible = true,
                            zebraThresholdPercent = 90,
                            falseColorEnabled = true,
                            focusPeakingEnabled = true,
                            frameGuide = LiveViewFrameGuide.RATIO_2_39,
                            safeAreaVisible = true,
                            desqueeze = LiveViewDesqueeze.X1_33,
                        ),
                    ),
                    noOpActions(),
                )
            }
        }

        val histogramDescription = resourceText(R.string.histogram)
        compose.waitUntil(timeoutMillis = 10_000) {
            compose
                .onAllNodesWithContentDescription(histogramDescription)
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        compose.onNodeWithContentDescription(histogramDescription).assertIsDisplayed()
        compose.onNodeWithContentDescription(resourceText(R.string.luma_waveform)).assertIsDisplayed()
        compose.onNodeWithContentDescription(resourceText(R.string.monitor_guides)).assertIsDisplayed()
    }

    @Test
    fun monitoringAssistsExposeGuidesAndUpdateUserSelections() {
        val picker = mutableStateOf<SettingPicker?>(SettingPicker.LIVE_VIEW)
        var settings = LiveViewMonitorSettings()
        val actions = noOpActions().copy(
            openPicker = { picker.value = it },
            setHistogramVisible = {
                settings = settings.copy(
                    histogramVisible = it,
                    waveformVisible = if (it) false else settings.waveformVisible,
                )
            },
            setWaveformVisible = {
                settings = settings.copy(
                    waveformVisible = it,
                    histogramVisible = if (it) false else settings.histogramVisible,
                )
            },
            setZebraThreshold = { settings = settings.copy(zebraThresholdPercent = it) },
            setFalseColorEnabled = { settings = settings.copy(falseColorEnabled = it) },
            setFrameGuide = { settings = settings.copy(frameGuide = it) },
            setSafeAreaVisible = { settings = settings.copy(safeAreaVisible = it) },
            setDesqueeze = { settings = settings.copy(desqueeze = it) },
        )
        compose.setContent {
            MaterialTheme {
                CameraControlScreen(
                    connectedState().copy(activeSettingPicker = picker.value),
                    actions,
                )
            }
        }

        compose.onNodeWithText(resourceText(R.string.monitoring_assists)).performClick()
        compose.onNodeWithText(resourceText(R.string.histogram)).performScrollTo().performClick()
        compose.onNodeWithText(resourceText(R.string.luma_waveform)).performScrollTo().performClick()
        compose.onNodeWithTag("monitor-lut-options").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(resourceText(R.string.load_cube_lut)).assertIsEnabled()
        compose.onNodeWithTag("monitor-zebra-options").performScrollTo().performScrollToIndex(6)
        compose.onNodeWithText(resourceText(R.string.zebra_threshold, 95)).performClick()
        compose.onNodeWithText(resourceText(R.string.false_color)).performScrollTo().performClick()
        compose.onNodeWithTag("monitor-frame-guide-options").performScrollTo().performScrollToIndex(2)
        compose.onNodeWithText(resourceText(R.string.ratio_2_39)).performScrollTo().performClick()
        compose.onNodeWithText(resourceText(R.string.safe_area)).performScrollTo().performClick()
        compose.onNodeWithTag("monitor-desqueeze-options").performScrollTo().performScrollToIndex(4)
        compose.onNodeWithText(resourceText(R.string.desqueeze_value, 2f)).performScrollTo().performClick()
        compose.runOnIdle {
            assertFalse(settings.histogramVisible)
            assertTrue(settings.waveformVisible)
            assertEquals(95, settings.zebraThresholdPercent)
            assertTrue(settings.falseColorEnabled)
            assertEquals(LiveViewFrameGuide.RATIO_2_39, settings.frameGuide)
            assertTrue(settings.safeAreaVisible)
            assertEquals(LiveViewDesqueeze.X2, settings.desqueeze)
        }
    }

    @Test
    fun nativeRtpEnablesLutSelectionWithExplicitRuntimeFallbackContract() {
        val picker = mutableStateOf<SettingPicker?>(SettingPicker.LIVE_VIEW)
        val settings = mutableStateOf(LiveViewMonitorSettings())
        val actions = noOpActions().copy(
            openPicker = { picker.value = it },
            setHistogramVisible = {
                settings.value = settings.value.copy(
                    histogramVisible = it,
                    waveformVisible = if (it) false else settings.value.waveformVisible,
                )
            },
            setWaveformVisible = {
                settings.value = settings.value.copy(
                    waveformVisible = it,
                    histogramVisible = if (it) false else settings.value.histogramVisible,
                )
            },
            setZebraThreshold = { settings.value = settings.value.copy(zebraThresholdPercent = it) },
            setFalseColorEnabled = { settings.value = settings.value.copy(falseColorEnabled = it) },
            setFocusPeakingEnabled = { settings.value = settings.value.copy(focusPeakingEnabled = it) },
            setFrameGuide = { settings.value = settings.value.copy(frameGuide = it) },
            setSafeAreaVisible = { settings.value = settings.value.copy(safeAreaVisible = it) },
            setDesqueeze = { settings.value = settings.value.copy(desqueeze = it) },
        )
        compose.setContent {
            MaterialTheme {
                CameraControlScreen(
                    connectedState().copy(
                        activeSettingPicker = picker.value,
                        liveViewSource = LiveViewSource.CCAPI_RTP,
                        monitorSettings = settings.value,
                    ),
                    actions,
                )
            }
        }

        compose.onNodeWithText(resourceText(R.string.monitoring_assists)).performClick()
        compose.onNodeWithText(resourceText(R.string.native_lut_preview_contract)).assertExists()
        compose.onNodeWithText(resourceText(R.string.monitoring_assists_rtp_unavailable)).assertDoesNotExist()
        compose.onNodeWithText(resourceText(R.string.histogram))
            .performScrollTo().assertIsEnabled().performClick().assertIsOn()
        compose.onNodeWithText(resourceText(R.string.luma_waveform))
            .performScrollTo().assertIsEnabled().performClick().assertIsOn()
        compose.onNodeWithText(resourceText(R.string.histogram)).assertIsOff()
        compose.onNodeWithTag("monitor-lut-options").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(resourceText(R.string.load_cube_lut)).assertIsEnabled()
        compose.onNodeWithTag("monitor-zebra-options").performScrollTo().performScrollToIndex(6)
        compose.onNodeWithText(resourceText(R.string.zebra_threshold, 95))
            .assertIsEnabled().performClick().assertIsSelected()
        compose.onNodeWithText(resourceText(R.string.false_color))
            .performScrollTo().assertIsEnabled().performClick().assertIsOn()
        compose.onNodeWithText(resourceText(R.string.focus_peaking))
            .performScrollTo().assertIsEnabled().performClick().assertIsOn()
        compose.onNodeWithTag("monitor-frame-guide-options").performScrollTo().performScrollToIndex(2)
        compose.onNodeWithText(resourceText(R.string.ratio_2_39))
            .performScrollTo().assertIsEnabled().performClick().assertIsSelected()
        compose.onNodeWithText(resourceText(R.string.safe_area))
            .performScrollTo().assertIsEnabled().performClick().assertIsOn()
        compose.onNodeWithTag("monitor-desqueeze-options").performScrollTo().performScrollToIndex(4)
        compose.onNodeWithText(resourceText(R.string.desqueeze_value, 2f))
            .performScrollTo().assertIsEnabled().performClick().assertIsSelected()
        compose.runOnIdle {
            assertFalse(settings.value.histogramVisible)
            assertTrue(settings.value.waveformVisible)
            assertEquals(95, settings.value.zebraThresholdPercent)
            assertTrue(settings.value.falseColorEnabled)
            assertTrue(settings.value.focusPeakingEnabled)
            assertEquals(LiveViewFrameGuide.RATIO_2_39, settings.value.frameGuide)
            assertTrue(settings.value.safeAreaVisible)
            assertEquals(LiveViewDesqueeze.X2, settings.value.desqueeze)
        }
    }

    @Test
    fun offlinePreviewDisablesPixelAnalysisButKeepsGeometricAssists() {
        val picker = mutableStateOf<SettingPicker?>(SettingPicker.LIVE_VIEW)
        compose.setContent {
            MaterialTheme {
                CameraControlScreen(
                    connectedState().copy(
                        activeSettingPicker = picker.value,
                        previewMode = true,
                        liveViewSource = LiveViewSource.CCAPI_RTP,
                    ),
                    noOpActions().copy(openPicker = { picker.value = it }),
                )
            }
        }

        compose.onNodeWithText(resourceText(R.string.monitoring_assists)).performClick()
        compose.onNodeWithText(resourceText(R.string.monitoring_assists_rtp_unavailable)).assertExists()
        compose.onNodeWithText(resourceText(R.string.native_lut_preview_contract)).assertDoesNotExist()
        compose.onNodeWithText(resourceText(R.string.histogram)).performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText(resourceText(R.string.luma_waveform)).performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("monitor-lut-options").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(resourceText(R.string.load_cube_lut)).assertIsNotEnabled()
        compose.onNodeWithTag("monitor-zebra-options").performScrollTo().performScrollToIndex(6)
        compose.onNodeWithText(resourceText(R.string.zebra_threshold, 95)).assertIsNotEnabled()
        compose.onNodeWithText(resourceText(R.string.false_color)).performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText(resourceText(R.string.focus_peaking)).performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("monitor-frame-guide-options").performScrollTo().performScrollToIndex(2)
        compose.onNodeWithText(resourceText(R.string.ratio_2_39)).performScrollTo().assertIsEnabled()
        compose.onNodeWithText(resourceText(R.string.safe_area)).performScrollTo().assertIsEnabled()
        compose.onNodeWithTag("monitor-desqueeze-options").performScrollTo().performScrollToIndex(4)
        compose.onNodeWithText(resourceText(R.string.desqueeze_value, 2f)).performScrollTo().assertIsEnabled()
    }

    @Test
    fun frameRateControlIsVisibleAndChangesThePollingRate() {
        val picker = mutableStateOf<SettingPicker?>(null)
        val fps = mutableIntStateOf(6)
        val actions = noOpActions().copy(
            openPicker = { picker.value = it },
            closePicker = { picker.value = null },
            setFps = { fps.intValue = it },
        )
        compose.setContent {
            MaterialTheme {
                CameraControlScreen(
                    connectedState().copy(
                        activeSettingPicker = picker.value,
                        liveViewFrameRateFps = fps.intValue,
                    ),
                    actions,
                )
            }
        }

        compose.onNodeWithContentDescription(resourceText(R.string.fps_control_description, 6)).performClick()
        compose.onNodeWithContentDescription(resourceText(R.string.increase_fps)).performClick()
        compose.runOnIdle { assertEquals(7, fps.intValue) }
        compose.onAllNodesWithText(resourceText(R.string.fps_value, 7)).assertCountEquals(2)
    }

    @Test
    fun liveViewSettingsExposeOnlyAdvertisedStreamSources() {
        var selectedSource: LiveViewSource? = null
        val capabilities = connectedState().capabilities!!.let { current ->
            current.copy(
                liveView = current.liveView.copy(
                    sources = listOf(LiveViewSource.CCAPI_RTP, LiveViewSource.CCAPI_JPEG_POLLING),
                    defaultSource = LiveViewSource.CCAPI_RTP,
                )
            )
        }
        val actions = noOpActions().copy(setLiveViewSource = { selectedSource = it })
        compose.setContent {
            MaterialTheme {
                CameraControlScreen(
                    connectedState().copy(
                        capabilities = capabilities,
                        activeSettingPicker = SettingPicker.LIVE_VIEW,
                        liveViewSource = LiveViewSource.CCAPI_RTP,
                    ),
                    actions,
                )
            }
        }

        compose.onNodeWithText(resourceText(R.string.live_view_source_rtp)).assertIsDisplayed()
        compose.onNodeWithText(resourceText(R.string.live_view_source_jpeg)).performClick()
        compose.runOnIdle { assertEquals(LiveViewSource.CCAPI_JPEG_POLLING, selectedSource) }
        compose.onAllNodesWithText(resourceText(R.string.size)).assertCountEquals(0)
    }

    @Test
    fun liveViewMagnificationControlCyclesOnlyAdvertisedValuesIncludingTenTimes() {
        var selected: LiveViewMagnification? = null
        val base = connectedState()
        compose.setContent {
            MaterialTheme {
                CameraControlScreen(
                    base.copy(
                        capabilities = base.capabilities?.copy(
                            matrix = CapabilityMatrix(
                                supported = base.capabilities.matrix.supported +
                                    CameraFeature.LIVE_VIEW_MAGNIFICATION,
                            ),
                            liveView = base.capabilities.liveView.copy(
                                magnifications = listOf(
                                    LiveViewMagnification.X1,
                                    LiveViewMagnification.X5,
                                    LiveViewMagnification.X10,
                                ),
                                currentMagnification = LiveViewMagnification.X5,
                            ),
                        ),
                        liveViewMagnification = LiveViewMagnification.X5,
                    ),
                    noOpActions().copy(setLiveViewMagnification = { selected = it }),
                )
            }
        }

        compose.onNodeWithTag("live-view-magnification").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(LiveViewMagnification.X10, selected) }
    }

    @Test
    fun liveViewMagnificationControlIsHiddenWhenNotAdvertised() {
        val base = connectedState()
        compose.setContent {
            MaterialTheme { CameraControlScreen(base, noOpActions()) }
        }
        compose.onAllNodesWithTag("live-view-magnification").assertCountEquals(0)
    }

    @Test
    fun liveViewMagnificationControlIsHiddenInVideoMode() {
        val base = connectedState()
        compose.setContent {
            MaterialTheme {
                CameraControlScreen(
                    base.copy(
                        captureMode = CaptureMode.VIDEO,
                        capabilities = base.capabilities?.copy(
                            matrix = CapabilityMatrix(
                                supported = base.capabilities.matrix.supported +
                                    CameraFeature.LIVE_VIEW_MAGNIFICATION,
                            ),
                            liveView = base.capabilities.liveView.copy(
                                magnifications = listOf(
                                    LiveViewMagnification.X1,
                                    LiveViewMagnification.X5,
                                ),
                                currentMagnification = LiveViewMagnification.X1,
                            ),
                        ),
                    ),
                    noOpActions(),
                )
            }
        }

        compose.onAllNodesWithTag("live-view-magnification").assertCountEquals(0)
    }

    @Test
    fun languageSheetOffersAutomaticEnglishAndTraditionalChinese() {
        compose.setContent {
            MaterialTheme(colorScheme = OpenEosColorScheme) {
                LanguageSettingsSheet(
                    CameraUiState(activeSettingPicker = SettingPicker.LANGUAGE),
                    noOpActions(),
                )
            }
        }

        compose.onNodeWithText(resourceText(R.string.language_system)).assertIsDisplayed()
        compose.onNodeWithText(resourceText(R.string.language_english)).assertIsDisplayed()
        compose.onNodeWithText(resourceText(R.string.language_traditional_chinese)).assertIsDisplayed()
    }

    private fun connectedState() = CameraUiState(
        info = CameraInfo(true, "Canon EOS R6 Mark III", "test", "ccapi"),
        status = CameraStatus(
            connected = true,
            batteryLevel = 82,
            batteryStatus = "normal",
            recording = false,
            mode = "photo",
            mediaAvailable = true,
            remainingMinutes = 120,
            exposure = ExposureState("800", "1/50", "2.8", "auto"),
        ),
        capabilities = CameraCapabilities(
            iso = listOf("100", "200", "400", "800", "1600", "3200"),
            shutter = listOf("1/30", "1/50", "1/60"),
            aperture = listOf("2.8", "4.0", "5.6"),
            whiteBalance = listOf("auto", "daylight", "cloudy"),
            liveView = LiveViewCapabilities.ccapiNetwork(),
            evidence = CameraCapabilityEvidence(
                source = "GET /ccapi",
                protocolVersions = listOf("ver100"),
                advertisedCommands = listOf("POST /ccapi/ver100/shooting/control/shutterbutton"),
                writableSettings = listOf("iso", "tv", "av", "wb"),
            ),
        ),
    )

    private fun connectedStateWithFileNaming(): CameraUiState {
        val base = connectedState()
        val capabilities = requireNotNull(base.capabilities)
        return base.copy(
            capabilities = capabilities.copy(
                fileNaming = CameraFileNaming(
                    stillFilenameMode = "preset_code",
                    stillFilenameModeOptions = listOf("preset_code", "usersetting1", "usersetting2"),
                    stillUserSetting1 = "IMG_",
                    stillUserSetting2 = "EOS",
                    movieIndex = "A_",
                    movieReelNumber = 1,
                    movieReelRange = CameraIntegerRange(1, 9999, 1),
                    movieClipNumber = 1,
                    movieClipRange = CameraIntegerRange(1, 999, 1),
                    movieUserDefined = "EOS01",
                ),
                matrix = capabilities.matrix.copy(
                    supported = capabilities.matrix.supported + CameraFeature.FILE_NAMING_CONTROL,
                ),
            ),
        )
    }

    private fun assertPrimaryCameraControlsVisible() {
        compose.onNodeWithContentDescription(resourceText(R.string.capture_photo)).assertIsDisplayed()
        compose.onNodeWithTag("camera-action-menu-button").assertIsDisplayed()
        compose.onNodeWithContentDescription(resourceText(R.string.fps_control_description, 6))
            .assertIsDisplayed()
        compose.onNodeWithTag("exposure-control-ISO").assertIsDisplayed()
        compose.onNodeWithTag("exposure-control-SHUTTER").assertIsDisplayed()
        compose.onNodeWithTag("exposure-control-APERTURE").assertIsDisplayed()
        compose.onNodeWithTag("exposure-control-WHITE_BALANCE").assertIsDisplayed()
        compose.onNodeWithTag("capture-mode-selector").assertIsDisplayed()
    }

    private fun saveVisualSnapshot(
        stem: String,
        userViewRotationDegrees: Float = 0f,
        nodeTag: String? = null,
    ) {
        compose.waitForIdle()
        val snapshotNode = if (nodeTag == null) {
            compose.onRoot(useUnmergedTree = true)
        } else {
            compose.onNodeWithTag(nodeTag, useUnmergedTree = true)
        }
        val deviceFrame = snapshotNode.captureToImage().asAndroidBitmap()
        writeVisualSnapshot("$stem-device-frame.png", deviceFrame)
        if (userViewRotationDegrees == 0f) return

        val userView = Bitmap.createBitmap(
            deviceFrame,
            0,
            0,
            deviceFrame.width,
            deviceFrame.height,
            Matrix().apply { setRotate(-userViewRotationDegrees) },
            true,
        )
        writeVisualSnapshot("$stem-user-view.png", userView)
        if (kotlin.math.abs(userViewRotationDegrees) == 90f) {
            assertTrue("A side-facing user view must be wider than it is tall", userView.width > userView.height)
        }
    }

    private fun writeVisualSnapshot(name: String, bitmap: Bitmap) {
        val localOutput = androidx.test.platform.app.InstrumentationRegistry.getArguments()
            .getString("oecLocalScreenshots") == "true"
        val stream = if (localOutput) java.io.File(compose.activity.cacheDir, name).outputStream()
            else TestStorage().openOutputFile(name)
        stream.buffered().use { output ->
            assertTrue("Failed to encode visual snapshot $name", bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
        }
    }

    private fun openMoreSettings() {
        compose.onNodeWithTag("camera-action-menu-button").performClick()
        compose.onNodeWithTag("camera-action-settings").performClick()
    }

    private fun noOpActions() = CameraActions(
        setConnectionTarget = {}, setBaseUrl = {}, setUsername = {}, setPassword = {},
        setBridgeBaseUrl = {}, setBridgeToken = {}, scanDesktopBridge = {}, selectBridgeCamera = {},
        useHttpPreset = {}, useHttpsPreset = {}, useSimulatorPreset = {}, enterOfflinePreview = {},
        connect = {}, connectBridge = {}, disconnect = {}, refresh = {}, refreshUsb = {}, requestUsbPermission = {},
        connectUsb = { _, _, _ -> },
        setUiMode = {}, setCaptureMode = {}, setHudVisible = {}, setGridVisible = {}, setLiveViewTapAction = {},
        openPicker = {}, closePicker = {},
        setIso = {}, setShutter = {}, setAperture = {}, setWhiteBalance = {}, setCameraSetting = { _, _ -> },
        captureStill = {}, autofocus = {}, driveFocus = { _, _ -> }, setLiveViewMagnification = {},
        toggleRecording = {}, tapFocus = { _, _ -> },
        halfPressShutter = {},
        clickWhiteBalance = { _, _ -> },
        refreshMedia = {}, loadMediaThumbnail = {}, openMediaPreview = {}, closeMediaPreview = {},
        downloadMedia = {}, deleteMedia = {},
        cancelMediaDownload = {},
        refreshLiveView = {}, restartLiveView = {},
        setAutoRefresh = {}, setFps = {}, setLiveViewSize = {}, setLiveViewSource = {}, setAppLanguage = {}, clearError = {},
    )

    private fun resourceText(@StringRes resource: Int, vararg arguments: Any): String =
        compose.activity.getString(resource, *arguments)
}
