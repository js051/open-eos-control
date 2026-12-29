package dev.openeos.control.ui

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.lifecycleScope
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class ReferenceViewportTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun onlyTheLiveRegionCanRequestFocusAndKeepsItsCoordinates() {
        val workflow = PhotographyWorkflow(compose.activity.lifecycleScope)
        val current = mutableStateOf(CameraUiState().withOfflinePreview().copy(
            previewMode = false, liveViewAutoRefresh = true, hudVisible = false,
            liveViewBitmap = Bitmap.createBitmap(240, 160, Bitmap.Config.ARGB_8888),
        ))
        val calls = mutableListOf<FocusPoint>()
        val actions = connectionRecoveryTestActions().copy(tapFocus = { x, y -> calls += FocusPoint(x, y) })
        val rotation = mutableStateOf(0f)
        compose.setContent {
            CompositionLocalProvider(LocalPhotography provides workflow,
                LocalCameraControlTargetRotation provides rotation.value) {
                MaterialTheme(colorScheme = OpenEosColorScheme) { LiveViewFrame(current.value, actions, Modifier.fillMaxSize()) }
            }
        }
        fun verifyTap(count: Int) {
            compose.onNodeWithTag("live-view-decoded-frame").performTouchInput {
                click(Offset(width * 0.25f, height * 0.4f))
            }
            compose.runOnIdle {
                assertEquals(count, calls.size)
                assertEquals(0.25, calls.last().x, 0.012)
                assertEquals(0.4, calls.last().y, 0.012)
            }
        }
        verifyTap(1)
        val display = workflow.reference
        compose.runOnIdle {
            display.display(ReferencePhoto(Bitmap.createBitmap(100, 260, Bitmap.Config.ARGB_8888), ReferenceInfo()))
            display.crop = true
            rotation.value = 90f
            current.value = current.value.copy(monitorSettings = LiveViewMonitorSettings(desqueeze = LiveViewDesqueeze.X1_33))
        }
        compose.onNodeWithTag("reference-layer").assertExists()
        verifyTap(2)
        compose.runOnIdle { display.mode = ReferenceMode.COMPARE }
        compose.onNodeWithTag("reference-compare").performTouchInput { click(center) }
        compose.runOnIdle { assertEquals(2, calls.size) }
        verifyTap(3)
        compose.runOnIdle { workflow.enableReference(false) }
        compose.onNodeWithTag("reference-compare").assertDoesNotExist()
        verifyTap(4)
    }
}
