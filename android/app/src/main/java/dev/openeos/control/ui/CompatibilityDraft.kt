package dev.openeos.control.ui

import dev.openeos.control.R
import dev.openeos.control.data.CameraFeature
import dev.openeos.control.data.CameraTransport
import dev.openeos.control.data.CanonEosOperationCode
import dev.openeos.control.data.numericCameraVersion
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

internal enum class CompatibilityTopic(val label: Int, val feature: CameraFeature) {
    CONNECTION(R.string.compat_connection, CameraFeature.CAMERA_IDENTITY),
    LIVE_VIEW(R.string.live_view, CameraFeature.LIVE_VIEW),
    SHUTTER(R.string.compat_shutter, CameraFeature.STILL_CAPTURE),
    FOCUS(R.string.compat_focus, CameraFeature.AUTOFOCUS),
    VIDEO(R.string.video, CameraFeature.VIDEO_RECORDING),
    MEDIA(R.string.camera_media, CameraFeature.MEDIA_BROWSER),
}

internal fun CameraUiState.initialCompatibilityTopic(): CompatibilityTopic = when {
    !connected -> CompatibilityTopic.CONNECTION
    errorOperation == CameraOperation.FOCUS -> CompatibilityTopic.FOCUS
    errorOperation == CameraOperation.MEDIA -> CompatibilityTopic.MEDIA
    errorOperation == CameraOperation.RECORDING -> CompatibilityTopic.VIDEO
    errorOperation == CameraOperation.CAPTURE || errorOperation == CameraOperation.SHUTTER_RELEASE -> CompatibilityTopic.SHUTTER
    else -> CompatibilityTopic.LIVE_VIEW
}

// The camera can supply arbitrary strings (including a device path as the fallback model).
// Accept known EOS model shapes only. Do not redact a raw diagnostic or pass a free-form suffix.
private val eosName = Regex(
    """(?:Canon(?:[ .]Inc\.?)? )?(?:Canon )?(EOS (?:[RM]?\d{1,4}[A-Z]{0,2}|R[P]?|M)(?: [XSCR])?(?: Mark [IVX]{1,4})?)""",
    RegexOption.IGNORE_CASE,
)
private val version = Regex("""[0-9]{1,3}(?:\.[0-9]{1,3}){1,3}""")
private val reportableOps = with(CanonEosOperationCode) {
    setOf(SET_REMOTE_MODE, SET_EVENT_MODE, GET_EVENT, SET_DEVICE_PROP_VALUE_EX, GET_VIEWFINDER_DATA,
        REMOTE_RELEASE_ON, REMOTE_RELEASE_OFF, DO_AF, AF_CANCEL, TOUCH_AF_POSITION, DRIVE_LENS)
        .map { "0x%04X".format(Locale.US, it) }
}

internal enum class ReportSession(val label: Int) {
    PREVIEW(R.string.offline_preview),
    DISCONNECTED(R.string.compat_disconnected),
    SIMULATOR(R.string.preset_simulator),
    CONNECTED(R.string.compat_connected),
}

internal data class CompatibilityDraft(
    val title: String,
    val body: String,
    val session: ReportSession,
    val model: String?,
    val transport: CameraTransport?,
)

// Take a bounded snapshot once, before showing the preview. Never keep CameraUiState or bitmaps
// alive in a dialog and never substitute a newer camera's values when the operator presses Share.
internal fun CameraUiState.compatibilityDrafts(appVersion: String): Map<CompatibilityTopic, CompatibilityDraft> {
    val session = when {
        previewMode -> ReportSession.PREVIEW
        !connected -> ReportSession.DISCONNECTED
        transport == CameraTransport.CCAPI_NETWORK && ccapiSimulatorMode == true -> ReportSession.SIMULATOR
        isSimulatorSession() -> ReportSession.SIMULATOR
        else -> ReportSession.CONNECTED
    }
    val active = session == ReportSession.CONNECTED
    val recovery = connectionRecovery.takeIf { session == ReportSession.DISCONNECTED }
    val model = info?.model?.takeIf { active && it.length <= 64 }?.trim()
        ?.let { eosName.matchEntire(it)?.groupValues?.get(1) }
    val camera = capabilities.takeIf { active }
    val deviceVersion = info?.deviceVersion?.takeIf { active }?.numericCameraVersion()
    val route = transport.takeIf { active }
    val evidence = camera?.evidence
    val usb = evidence?.usbRemote?.takeIf { route == CameraTransport.USB_PTP }
    return CompatibilityTopic.entries.associateWith { topic ->
        val summary = JSONObject()
            .put("schema", "open-eos.compatibility/1")
            .put("platform", "android")
            .put("appVersion", appVersion.takeIf(version::matches))
            .put("session", session.name)
            .put("model", model)
            .put("deviceVersion", deviceVersion)
            .put("transport", route?.name)
            .put("feature", topic.feature.name)
            .put("offered", camera?.matrix?.supports(topic.feature))
            .put("observed", evidence?.observedFeatures?.contains(topic.feature))
        if (usb != null) {
            summary.put("extension", "0x%08X".format(Locale.US, usb.vendorExtensionId))
                .put("remoteGate", usb.gate.name)
                .put("operations", JSONArray(reportableOps.filter { it in evidence.advertisedCommands }))
                .put("truncated", evidence.truncated)
        }
        val attempt = recovery.takeIf { topic == CompatibilityTopic.CONNECTION }
        if (attempt != null) {
            summary.put("attempt", attempt.target.name).put("failure", attempt.reason.name)
            if (attempt.target == ConnectionAttemptTarget.DESKTOP_BRIDGE) {
                summary.put("cameraViaBridge", attempt.cameraViaBridge)
            }
        }
        val title = listOfNotNull(model, route?.name ?: attempt?.target?.name ?: session.name,
            topic.feature.name, attempt?.reason?.name).joinToString(" / ")
        CompatibilityDraft(title, summary.toString(2), session, model, route)
    }
}
