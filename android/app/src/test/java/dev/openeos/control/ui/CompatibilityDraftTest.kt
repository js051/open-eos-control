package dev.openeos.control.ui

import android.content.Intent
import dev.openeos.control.data.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class CompatibilityDraftTest {
    private val state = CameraUiState(
        transport = CameraTransport.USB_PTP,
        info = CameraInfo(true, "Canon Inc. Canon EOS 5D Mark III", "PRIVATE-serial", "PRIVATE-api",
            deviceVersion = "1.3.4"),
        status = CameraStatus(true, null, "-", false, "-", null, null, ExposureState("-", "-", "-", "-"),
            rawTransportJson = "PRIVATE-raw"),
        capabilities = CameraCapabilities(
            emptyList(), emptyList(), emptyList(), emptyList(),
            matrix = CapabilityMatrix(supported = setOf(CameraFeature.LIVE_VIEW)),
            evidence = CameraCapabilityEvidence(
                advertisedCommands = listOf("0x9153", "0xFFFF", "PRIVATE-op", "0x9114"),
                usbRemote = UsbRemoteEvidence(6, UsbRemoteGate.PREPARED),
                observedFeatures = setOf(CameraFeature.CAMERA_IDENTITY),
                truncated = true,
            ),
        ),
        baseUrl = "https://private.invalid/PRIVATE-url",
        username = "PRIVATE-user",
        password = "PRIVATE-password",
        lastDownloadedMediaName = "PRIVATE-photo.jpg",
        error = "PRIVATE-error",
    )

    @Test
    fun publicSummaryIsAnAllowlistNotAnEditedDebugLog() {
        val drafts = state.compatibilityDrafts("0.12.0")
        assertEquals(CompatibilityTopic.entries.toSet(), drafts.keys)
        val body = JSONObject(drafts.getValue(CompatibilityTopic.LIVE_VIEW).body)
        assertEquals("open-eos.compatibility/1", body.getString("schema"))
        assertEquals("EOS 5D Mark III", body.getString("model"))
        assertEquals("1.3.4", body.getString("deviceVersion"))
        assertEquals("0x00000006", body.getString("extension"))
        assertEquals("PREPARED", body.getString("remoteGate"))
        assertTrue(body.getBoolean("truncated"))
        assertTrue(body.getBoolean("offered"))
        assertFalse(body.getBoolean("observed"))
        assertTrue(body.getJSONArray("operations").toString().contains("0x9153"))
        for (draft in drafts.values) {
            assertFalse(draft.toString().contains("PRIVATE"))
            assertFalse(draft.toString().contains("0xFFFF"))
        }
    }

    @Test
    fun onlyTheTextChooserReceivesTheReviewedSnapshotWithoutAnyUriOrGrants() {
        val draft = state.compatibilityDrafts("0.12.0").getValue(CompatibilityTopic.SHUTTER)
        val share = draft.shareIntent()
        assertEquals(Intent.ACTION_SEND, share.action)
        assertEquals("text/plain", share.type)
        assertEquals(setOf(Intent.EXTRA_TEXT, Intent.EXTRA_SUBJECT), share.extras!!.keySet())
        assertEquals(draft.body, share.getStringExtra(Intent.EXTRA_TEXT))
        assertEquals(draft.title, share.getStringExtra(Intent.EXTRA_SUBJECT))
        assertNull(share.clipData)
        assertNull(share.data)
        assertNull(share.component)
        assertNull(share.`package`)
        assertEquals(0, share.flags)
    }

    @Test
    fun neverPassThroughFreeTextOrModelSuffixes() {
        for (model in listOf("USB PRIVATE", "EOS R6 Mark III PRIVATE", "EOS R6\n&labels=PRIVATE", "PRIVATE".repeat(500))) {
            val unknown = state.copy(info = state.info!!.copy(model = model, deviceVersion = "1.3.4 PRIVATE"))
            val draft = unknown.compatibilityDrafts("0.12.0&PRIVATE").getValue(CompatibilityTopic.CONNECTION)
            assertFalse(draft.toString().contains("PRIVATE"))
            assertFalse(JSONObject(draft.body).has("model"))
            assertFalse(JSONObject(draft.body).has("appVersion"))
            assertFalse(JSONObject(draft.body).has("deviceVersion"))
        }
        assertNull("192.0.2.1".numericCameraVersion())
    }

    @Test
    fun failedConnectionUsesOnlyTheCurrentAttemptAndOnlyForConnectionReports() {
        val failed = state.copy(status = null, connectionRecovery = ConnectionRecovery(
            ConnectionAttemptTarget.DESKTOP_BRIDGE, ConnectionFailureReason.TIMEOUT, cameraViaBridge = true,
        ))
        val drafts = failed.compatibilityDrafts("0.12.0")
        val connection = drafts.getValue(CompatibilityTopic.CONNECTION)
        val body = JSONObject(connection.body)
        assertEquals("DESKTOP_BRIDGE", body.getString("attempt"))
        assertEquals("TIMEOUT", body.getString("failure"))
        assertTrue(body.getBoolean("cameraViaBridge"))
        assertFalse(body.has("model") || body.has("deviceVersion") || body.has("transport") || body.has("extension"))
        assertFalse(connection.toString().contains("PRIVATE"))
        assertFalse(JSONObject(drafts.getValue(CompatibilityTopic.MEDIA).body).has("failure"))
        val reconnected = failed.copy(status = state.status).compatibilityDrafts("0.12.0")
        assertFalse(JSONObject(reconnected.getValue(CompatibilityTopic.CONNECTION).body).has("attempt"))
    }

    @Test
    fun disconnectedSimulatedAndNetworkSessionsDoNotInheritUsbEvidence() {
        val preview = state.copy(previewMode = true)
        val offline = state.copy(status = null)
        val simulator = state.copy(transport = CameraTransport.CCAPI_NETWORK, ccapiSimulatorMode = true)
        for ((s, session) in listOf(preview to "PREVIEW", offline to "DISCONNECTED", simulator to "SIMULATOR")) {
            val body = JSONObject(s.compatibilityDrafts("0.12.0").getValue(CompatibilityTopic.LIVE_VIEW).body)
            assertEquals(session, body.getString("session"))
            assertFalse(body.has("model") || body.has("deviceVersion") || body.has("extension") ||
                body.has("observed") || body.has("transport"))
        }
        val network = state.copy(transport = CameraTransport.CCAPI_NETWORK)
        assertFalse(network.compatibilityDrafts("0.12.0").values.any { "remoteGate" in it.body })
        assertEquals(CompatibilityTopic.CONNECTION, offline.initialCompatibilityTopic())
        assertEquals(CompatibilityTopic.MEDIA, network.copy(errorOperation = CameraOperation.MEDIA).initialCompatibilityTopic())
    }
}
