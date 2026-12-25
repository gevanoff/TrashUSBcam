package com.gevanoff.trashcam

import android.Manifest
import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.os.Looper
import android.view.View
import androidx.recyclerview.widget.RecyclerView
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast
import org.robolectric.util.ReflectionHelpers

/** The actual USB native libraries are ARM-only and cannot load in the host JVM. */
@Implements(className = "com.serenegiant.usb.UVCCamera", isInAndroidSdk = false)
class ShadowUsbCamera {
    companion object {
        @JvmStatic @Implementation fun __staticInitializer__() = Unit
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 33], shadows = [ShadowUsbCamera::class], instrumentedPackages = ["com.serenegiant.usb"])
@LooperMode(LooperMode.Mode.PAUSED)
class UsbCameraStartupTest {
    private lateinit var application: Application
    private lateinit var serviceController: ServiceController<WifiCameraConnectionService>
    private lateinit var service: WifiCameraConnectionService

    @Before fun setUp() {
        application = RuntimeEnvironment.getApplication()
        shadowOf(application).grantPermissions(
            Manifest.permission.CAMERA,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.NEARBY_WIFI_DEVICES
        )
        serviceController = Robolectric.buildService(WifiCameraConnectionService::class.java).create()
        service = serviceController.get()
        shadowOf(application).setComponentNameAndServiceForBindService(
            ComponentName(application, WifiCameraConnectionService::class.java),
            service.onBind(Intent())
        )
        // A damaged saved profile acts as a sentinel: reading it shows an error toast.
        // Starting the UI must not read any saved profile or request its network.
        application.noBackupFilesDir.resolve("wifi-camera.enc").writeBytes(ByteArray(13))
    }

    @After fun tearDown() {
        application.noBackupFilesDir.resolve("wifi-camera.enc").delete()
        serviceController.destroy()
    }

    @Test fun `updates entry blocks external work during capture`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            shadowOf(Looper.getMainLooper()).idle()
            val fragment = activity.supportFragmentManager.findFragmentByTag(UsbCameraFragment.TAG) as UsbCameraFragment
            val button = activity.findViewById<android.widget.Button>(R.id.update_button)
            assertEquals(View.VISIBLE, button.visibility)
            assertTrue(fragment.canStartAppUpdate())
            ReflectionHelpers.setField(fragment, "isPhotoCapturing", true)
            assertFalse(fragment.canStartAppUpdate())
            assertTrue(button.performClick())
            assertTrue(ShadowToast.showedToast("Finish recording or capturing and stop live sharing before updating."))
            ReflectionHelpers.setField(fragment, "isPhotoCapturing", false)
            assertTrue(fragment.canStartAppUpdate())
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun `startup keeps gallery available without reading saved wifi until retry`() {
        val activityController = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = activityController.get()
        shadowOf(Looper.getMainLooper()).idle()

        assertNotNull(activity.supportFragmentManager.findFragmentByTag(UsbCameraFragment.TAG))
        val gallery = activity.findViewById<RecyclerView>(R.id.media_recycler)
        assertNotNull(gallery)
        assertEquals(View.VISIBLE, gallery.visibility)
        assertFalse(service.hasRequest)
        assertFalse(ShadowToast.showedToast("Saved Wi-Fi settings could not be read. Open Wi-Fi camera settings and save them again."))

        activityController.pause().stop().start().resume()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(View.VISIBLE, gallery.visibility)
        assertFalse(service.hasRequest)
        assertFalse(ShadowToast.showedToast("Saved Wi-Fi settings could not be read. Open Wi-Fi camera settings and save them again."))

        chooseCameraAction(activity, 1)
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(ShadowToast.showedToast("Saved Wi-Fi settings could not be read. Open Wi-Fi camera settings and save them again."))
        assertFalse(service.hasRequest)
        activityController.pause().stop().destroy()
    }

    @Test fun `cancel prevents a queued manual retry after a delayed service bind`() {
        shadowOf(application).setBindServiceCallsOnServiceConnectedDirectly(false)
        val activityController = Robolectric.buildActivity(MainActivity::class.java).create().start().resume()
        val activity = activityController.get()
        activity.supportFragmentManager.executePendingTransactions()
        val fragment = activity.supportFragmentManager.findFragmentByTag(UsbCameraFragment.TAG)!!
        assertNull(ReflectionHelpers.getField<WifiCameraConnectionService?>(fragment, "wifiService"))

        chooseCameraAction(activity, 1)
        chooseCameraAction(activity, 2)
        shadowOf(Looper.getMainLooper()).idle()

        assertSame(service, ReflectionHelpers.getField<WifiCameraConnectionService?>(fragment, "wifiService"))
        assertFalse(service.hasRequest)
        assertFalse(ShadowToast.showedToast("Saved Wi-Fi settings could not be read. Open Wi-Fi camera settings and save them again."))
        activityController.pause().stop().destroy()
    }

    private fun chooseCameraAction(activity: MainActivity, actionIndex: Int) {
        activity.findViewById<View>(R.id.wifi_camera_picker).performClick()
        val picker = ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        val position = picker.listView.adapter.count - 3 + actionIndex
        picker.listView.performItemClick(picker.listView.getChildAt(position), position, picker.listView.adapter.getItemId(position))
    }
}
