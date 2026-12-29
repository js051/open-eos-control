package dev.openeos.control

import android.content.Intent
import android.database.ContentObserver
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.OrientationEventListener
import android.view.Surface
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.core.view.WindowCompat
import dev.openeos.control.ui.CameraOrientationPolicy
import dev.openeos.control.ui.OpenEosControlApp
import dev.openeos.control.ui.isSystemAutoRotationSettingEnabled
import dev.openeos.control.ui.nearestEquivalentCameraRotation

class MainActivity : AppCompatActivity() {
    private val incomingWorkshop = mutableStateOf<String?>(null)
    private val controlRotationDegrees = mutableFloatStateOf(0f)
    private val animateControlRotation = mutableStateOf(true)
    private val systemAutoRotationEnabled = mutableStateOf(false)
    private val orientationPolicy = CameraOrientationPolicy()
    private lateinit var orientationListener: OrientationEventListener
    private lateinit var autoRotationObserver: ContentObserver
    private var activityStarted = false
    private var orientationListenerEnabled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) acceptWorkshopLink(intent)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        applySystemAutoRotationSetting(isSystemAutoRotationEnabled(), updateListener = false)
        orientationListener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(orientation: Int) {
                handleDeviceOrientationChanged(orientation)
            }
        }
        autoRotationObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                onSystemRotationSettingObserved()
            }

            override fun onChange(selfChange: Boolean, uri: Uri?) {
                onSystemRotationSettingObserved()
            }
        }
        setContent {
            OpenEosControlApp(
                controlRotationDegrees = controlRotationDegrees.floatValue,
                animateControlRotation = animateControlRotation.value,
                systemAutoRotationEnabled = systemAutoRotationEnabled.value,
                incomingWorkshop = incomingWorkshop.value,
                onWorkshopHandled = { incomingWorkshop.value = null },
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        acceptWorkshopLink(intent)
    }

    private fun acceptWorkshopLink(source: Intent) {
        if (source.action != WorkshopShareActivity.SHARED_WORK) return
        val value = runCatching { source.getStringExtra(Intent.EXTRA_TEXT) }.getOrNull() ?: return
        incomingWorkshop.value = dev.openeos.control.data.WorkshopLink.parse(value)?.discussion
    }

    override fun onStart() {
        super.onStart()
        activityStarted = true
        contentResolver.registerContentObserver(
            Settings.System.getUriFor(Settings.System.ACCELEROMETER_ROTATION),
            false,
            autoRotationObserver,
        )
        refreshSystemAutoRotationSetting()
    }

    override fun onResume() {
        super.onResume()
        refreshSystemAutoRotationSetting()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!::orientationListener.isInitialized) return
        if (hasFocus) {
            refreshSystemAutoRotationSetting()
        }
    }

    override fun onStop() {
        activityStarted = false
        setOrientationListenerEnabled(false)
        contentResolver.unregisterContentObserver(autoRotationObserver)
        super.onStop()
    }

    internal fun refreshSystemAutoRotationSetting() {
        applySystemAutoRotationSetting(isSystemAutoRotationEnabled())
    }

    private fun applySystemAutoRotationSetting(
        systemEnabled: Boolean,
        updateListener: Boolean = true,
    ) {
        systemAutoRotationEnabled.value = systemEnabled
        animateControlRotation.value = systemEnabled
        orientationPolicy.setSystemAutoRotation(systemEnabled)
        if (updateListener && ::orientationListener.isInitialized) {
            setOrientationListenerEnabled(
                orientationPolicy.shouldListen(activityStarted, orientationListener.canDetectOrientation()),
            )
        }
        updateControlRotation()
    }

    internal fun handleDeviceOrientationChanged(orientation: Int) {
        if (orientation == OrientationEventListener.ORIENTATION_UNKNOWN) return
        val systemEnabled = isSystemAutoRotationEnabled()
        if (systemEnabled != systemAutoRotationEnabled.value) {
            applySystemAutoRotationSetting(systemEnabled)
        }
        orientationPolicy.onSensorOrientation(orientation, systemEnabled)
        setOrientationListenerEnabled(
            orientationPolicy.shouldListen(activityStarted, orientationListener.canDetectOrientation()),
        )
        updateControlRotation()
    }

    internal fun isOrientationListenerRunning(): Boolean = orientationListenerEnabled

    internal fun currentControlRotationDegrees(): Float = controlRotationDegrees.floatValue

    internal fun isSystemAutoRotationCurrentlyEnabled(): Boolean = systemAutoRotationEnabled.value

    private fun setOrientationListenerEnabled(enabled: Boolean) {
        if (orientationListenerEnabled == enabled) return
        orientationListenerEnabled = enabled
        if (enabled) orientationListener.enable() else orientationListener.disable()
    }

    private fun onSystemRotationSettingObserved() {
        if (activityStarted) {
            refreshSystemAutoRotationSetting()
        }
    }

    private fun updateControlRotation() {
        val target = orientationPolicy.resolveControlRotation(currentDisplayRotationDegrees())
        controlRotationDegrees.floatValue = nearestEquivalentCameraRotation(
            currentDegrees = controlRotationDegrees.floatValue,
            targetDegrees = target,
        )
    }

    private fun isSystemAutoRotationEnabled(): Boolean = Settings.System.getInt(
        contentResolver,
        Settings.System.ACCELEROMETER_ROTATION,
        0,
    ).let(::isSystemAutoRotationSettingEnabled)

    @Suppress("DEPRECATION")
    private fun currentDisplayRotationDegrees(): Int = when (windowManager.defaultDisplay.rotation) {
        Surface.ROTATION_90 -> 90
        Surface.ROTATION_180 -> 180
        Surface.ROTATION_270 -> 270
        else -> 0
    }

}
