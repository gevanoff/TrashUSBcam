package com.gevanoff.trashcam

import android.Manifest
import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.os.Looper
import android.os.Message
import android.view.View
import androidx.appcompat.app.AlertDialog
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.util.ReflectionHelpers

/** Cancellation exercises the actual Fragment/service; AndroidKeyStore is a separate boundary. */
@Implements(WifiCameraProfileStore::class, isInAndroidSdk = false)
internal class ShadowCancellationProfileStore {
    @Implementation fun load(): RememberedWifiCamera? = profile
    @Implementation fun forget() { profile = null }

    companion object {
        var profile: RememberedWifiCamera? = null
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 33], shadows = [ShadowUsbCamera::class, ShadowCancellationProfileStore::class],
    instrumentedPackages = ["com.serenegiant.usb", "com.gevanoff.trashcam.WifiCameraProfileStore"])
@LooperMode(LooperMode.Mode.PAUSED)
class WifiCameraCancellationTest {
    private lateinit var application: Application
    private lateinit var serviceController: ServiceController<WifiCameraConnectionService>
    private lateinit var service: WifiCameraConnectionService
    private var activityController: ActivityController<MainActivity>? = null
    private val profile = RememberedWifiCamera("RetainedCamera", "", RememberedWifiCamera.Security.OPEN, false)

    @Before fun setUp() {
        application = RuntimeEnvironment.getApplication()
        shadowOf(application).grantPermissions(
            Manifest.permission.CAMERA, Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.NEARBY_WIFI_DEVICES
        )
        ShadowCancellationProfileStore.profile = profile
        serviceController = Robolectric.buildService(WifiCameraConnectionService::class.java).create()
        service = serviceController.get()
        service.connect(profile, WifiCameraAttemptPolicy())
        assertTrue(service.hasRequest)
        shadowOf(application).setComponentNameAndServiceForBindService(
            ComponentName(application, WifiCameraConnectionService::class.java), service.onBind(Intent()))
        shadowOf(application).setBindServiceCallsOnServiceConnectedDirectly(false)
    }

    @After fun tearDown() {
        activityController?.pause()?.stop()?.destroy()
        activityController = null
        serviceController.destroy()
        ShadowCancellationProfileStore.profile = null
    }

    @Test fun `cancel before binding releases a retained request before replay`() {
        val activity = openBeforeBinding()
        chooseAction(activity, 2)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(service.hasRequest)
        deliverQueuedServiceCommands()
        assertFalse(service.hasRequest)
    }

    @Test fun `cancelled ready network is never replayed to an attaching observer`() {
        val manager = shadowOf(application.getSystemService(ConnectivityManager::class.java))
        val callback = manager.networkCallbacks.single()
        val network = ShadowNetwork.newInstance(71)
        val properties = LinkProperties()
        manager.setLinkProperties(network, properties)
        callback.onAvailable(network)
        callback.onLinkPropertiesChanged(network, properties)
        assertSame(network, service.network)

        val activity = openBeforeBinding()
        chooseAction(activity, 2)
        var readyCalls = 0
        val observer = object : WifiCameraConnection.Listener {
            override fun onNetworkReady(network: Network, properties: LinkProperties) { readyCalls++ }
            override fun onNetworkLost(network: Network) = Unit
            override fun onStatus(message: String) = Unit
            override fun onFailure() = Unit
        }
        service.attach(observer, WifiCameraAttemptPolicy())
        assertEquals(0, readyCalls)
        assertFalse(service.hasRequest)
        assertNull(service.network)
        callback.onLinkPropertiesChanged(network, properties)
        assertEquals(0, readyCalls)
        assertNull(service.network)
    }

    @Test fun `forget before binding releases the retained request and profile`() {
        val activity = openBeforeBinding()
        chooseAction(activity, 0)
        val settings = ShadowDialog.getLatestDialog() as AlertDialog
        val alert = ReflectionHelpers.getField<Any>(settings, "mAlert")
        val forget = ReflectionHelpers.getField<Message>(alert, "mButtonNeutralMessage")
        settings.getButton(AlertDialog.BUTTON_NEUTRAL).performClick()
        // Dispatch the real button action before Robolectric's queued binder callback.
        forget.target.removeMessages(forget.what)
        forget.target.dispatchMessage(Message.obtain(forget))
        assertNull(ShadowCancellationProfileStore.profile)
        val fragment = activity.supportFragmentManager.findFragmentByTag(UsbCameraFragment.TAG)!!
        assertNull(ReflectionHelpers.getField<WifiCameraConnectionService?>(fragment, "wifiService"))
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(service.hasRequest)
        deliverQueuedServiceCommands()
        assertFalse(service.hasRequest)
    }

    @Test fun `cancel is delivered even when the activity stops before binding`() {
        val activity = openBeforeBinding()
        chooseAction(activity, 2)
        activityController!!.pause().stop().destroy()
        activityController = null
        deliverQueuedServiceCommands()
        assertFalse(service.hasRequest)
    }

    @Test fun `queued cancellation cannot tear down a newer explicit retry`() {
        val activity = openBeforeBinding()
        shadowOf(Looper.getMainLooper()).idle()
        // Return to the same Activity so the retained service and Retry share one policy.
        // Deferred cleanup must not mark that already-retried policy failed again.
        activityController!!.pause().stop().start().resume()
        val fragment = activity.supportFragmentManager.findFragmentByTag(UsbCameraFragment.TAG)!!
        assertNull(ReflectionHelpers.getField<WifiCameraConnectionService?>(fragment, "wifiService"))
        val oldConnection = ReflectionHelpers.getField<Any>(service, "connection")
        chooseAction(activity, 2)
        chooseAction(activity, 1)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(service.hasRequest)
        assertNotSame(oldConnection, ReflectionHelpers.getField<Any>(service, "connection"))
        val retryConnection = ReflectionHelpers.getField<Any>(service, "connection")
        deliverQueuedServiceCommands()
        assertTrue(service.hasRequest)
        assertSame(retryConnection, ReflectionHelpers.getField<Any>(service, "connection"))
    }

    @Test fun `ordinary pause and resume retains the manual request`() {
        val originalConnection = ReflectionHelpers.getField<Any>(service, "connection")
        openBeforeBinding()
        shadowOf(Looper.getMainLooper()).idle()
        activityController!!.pause().stop().start().resume()
        shadowOf(Looper.getMainLooper()).idle()
        deliverQueuedServiceCommands()
        assertTrue(service.hasRequest)
        assertSame(originalConnection, ReflectionHelpers.getField<Any>(service, "connection"))
    }

    @Test fun `old unavailable callback before binding cannot block an explicit retry`() {
        assertRetrySurvivesRetainedFailure(lost = false)
    }

    @Test fun `old lost callback before binding cannot block an explicit retry`() {
        assertRetrySurvivesRetainedFailure(lost = true)
    }

    @Test fun `current failure still blocks retry and preserves its terminal status`() {
        val policy = ReflectionHelpers.getField<WifiCameraAttemptPolicy>(service, "attemptPolicy")
        shadowOf(application.getSystemService(ConnectivityManager::class.java))
            .networkCallbacks.single().onUnavailable()
        assertFalse(service.hasRequest)
        assertFalse(policy.canAttempt(automatic = false, autoConnect = false))
        assertEquals("Camera connection unavailable or declined. Open Wi-Fi camera settings to retry.",
            policy.consumeFailureMessage())
    }

    @Test fun `cancellation from a prior process cannot release a current request`() {
        val currentConnection = ReflectionHelpers.getField<Any>(service, "connection")
        service.onStartCommand(Intent().setAction("com.gevanoff.trashcam.DISCONNECT_CAMERA_WIFI")
            .putExtra("cancel_epoch", Long.MAX_VALUE).putExtra("cancel_process", "previous-process"), 0, 1)
        assertTrue(service.hasRequest)
        assertSame(currentConnection, ReflectionHelpers.getField<Any>(service, "connection"))
    }

    private fun openBeforeBinding(): MainActivity {
        activityController = Robolectric.buildActivity(MainActivity::class.java).create().start().resume()
        val activity = activityController!!.get()
        activity.supportFragmentManager.executePendingTransactions()
        val fragment = activity.supportFragmentManager.findFragmentByTag(UsbCameraFragment.TAG)!!
        assertNull(ReflectionHelpers.getField<WifiCameraConnectionService?>(fragment, "wifiService"))
        return activity
    }

    private fun assertRetrySurvivesRetainedFailure(lost: Boolean) {
        val oldCallback = shadowOf(application.getSystemService(ConnectivityManager::class.java))
            .networkCallbacks.single()
        val activity = openBeforeBinding()
        shadowOf(Looper.getMainLooper()).idle()
        val oldConnection = ReflectionHelpers.getField<Any>(service, "connection")
        val network = ShadowNetwork.newInstance(72)
        if (lost) oldCallback.onAvailable(network)
        activityController!!.pause().stop().start().resume()
        val fragment = activity.supportFragmentManager.findFragmentByTag(UsbCameraFragment.TAG)!!
        assertNull(ReflectionHelpers.getField<WifiCameraConnectionService?>(fragment, "wifiService"))
        val policy = ReflectionHelpers.getField<WifiCameraAttemptPolicy>(service, "attemptPolicy")
        chooseAction(activity, 2)
        chooseAction(activity, 1)
        assertTrue(policy.canAttempt(automatic = false, autoConnect = false))

        // The old framework callback can arrive before either binding or queued cancellation.
        if (lost) oldCallback.onLost(network) else oldCallback.onUnavailable()
        assertTrue(policy.canAttempt(automatic = false, autoConnect = false))
        assertNull(policy.consumeFailureMessage())
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(service.hasRequest)
        assertNotSame(oldConnection, ReflectionHelpers.getField<Any>(service, "connection"))
        val retryConnection = ReflectionHelpers.getField<Any>(service, "connection")
        deliverQueuedServiceCommands()
        assertTrue(service.hasRequest)
        assertSame(retryConnection, ReflectionHelpers.getField<Any>(service, "connection"))
    }

    private fun chooseAction(activity: MainActivity, actionIndex: Int) {
        activity.findViewById<View>(R.id.wifi_camera_picker).performClick()
        val picker = ShadowDialog.getLatestDialog() as AlertDialog
        val position = picker.listView.adapter.count - 3 + actionIndex
        picker.listView.performItemClick(picker.listView.getChildAt(position), position,
            picker.listView.adapter.getItemId(position))
    }

    private fun deliverQueuedServiceCommands() {
        var startId = 1
        while (true) {
            val intent = shadowOf(application).nextStartedService ?: return
            service.onStartCommand(intent, 0, startId++)
        }
    }
}
