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
            assertEquals("Check for updates", button.contentDescription.toString())
            assertTrue(fragment.canStartAppUpdate())
            ReflectionHelpers.setField(fragment, "isPhotoCapturing", true)
            assertFalse(fragment.canStartAppUpdate())
            assertTrue(button.performClick())
            assertTrue(ShadowToast.showedToast("Wait for capture, media saving/deletion, and live sharing to finish before updating."))
            ReflectionHelpers.setField(fragment, "isPhotoCapturing", false)
            assertTrue(fragment.canStartAppUpdate())
            // User has tapped Stop; UI recording state is now false, but the
            // recorder's callback has queued an unfinished MediaStore copy.
            val lease = MediaUpdateGate.begin()
            var queued: Runnable? = null
            try {
                lease.submit(java.util.concurrent.Executor { queued = it }) {
                    assertFalse(fragment.canStartAppUpdate())
                }
                assertFalse(fragment.canStartAppUpdate())
                assertTrue(button.performClick())
                assertTrue(ShadowToast.showedToast("Wait for capture, media saving/deletion, and live sharing to finish before updating."))
                queued!!.run()
                assertTrue(fragment.canStartAppUpdate())
            } finally { lease.finish() }
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun `gallery update header stays outside long wifi selector at compact widths`() {
        val context = android.view.ContextThemeWrapper(application, R.style.Theme_TrashUSBcam_NoActionBar)
        val layout = android.view.LayoutInflater.from(context)
            .inflate(R.layout.fragment_camera, null) as android.view.ViewGroup
        val wifi = layout.findViewById<android.widget.Button>(R.id.wifi_camera_picker)
        val update = layout.findViewById<android.widget.Button>(R.id.update_button)
        val rail = layout.findViewById<View>(R.id.gallery_rail)
        val media = layout.findViewById<RecyclerView>(R.id.media_recycler)
        val recording = layout.findViewById<View>(R.id.recording_indicator)
        wifi.visibility = View.VISIBLE
        wifi.text = "Long camera SSID with an extended name for the layout regression"
        recording.visibility = View.VISIBLE
        update.text = "Update!"
        val density = context.resources.displayMetrics.density
        fun dp(value: Int) = (value * density + 0.5f).toInt()
        fun rect(view: View) = android.graphics.Rect(0, 0, view.width, view.height).also {
            layout.offsetDescendantRectToMyCoords(view, it)
        }
        for (widthDp in listOf(320, 480, 720)) {
            val width = dp(widthDp)
            val height = dp(320)
            layout.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            layout.layout(0, 0, width, height)
            val header = rect(update)
            val picker = rect(wifi)
            assertTrue("update tap target", header.height() >= dp(48) && header.width() >= dp(48))
            assertTrue("update inside gallery at ${widthDp}dp", rect(rail).contains(header))
            assertTrue("gallery scroll area below header", rect(media).top >= header.bottom && media.height > 0)
            assertTrue("picker remains visible", picker.width() >= dp(48))
            assertTrue("center preserved", kotlin.math.abs(picker.centerX() - width / 2) <= 1)
            assertFalse("header vs Wi-Fi overlap at ${widthDp}dp", android.graphics.Rect.intersects(header, picker))
            assertFalse("header vs recording overlap", android.graphics.Rect.intersects(header, rect(recording)))
        }
        assertEquals("Check for updates", update.contentDescription.toString())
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
