package com.gevanoff.trashcam

import android.Manifest
import android.content.Intent
import android.widget.Button
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.PermissionChecker
import com.gevanoff.trashcam.databinding.ActivityMainBinding

/**
 * Host activity for the USB camera viewer.
 * Handles runtime permissions and hosts [CameraFragment].
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var updates: AppUpdateController

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        updates = AppUpdateController(this, savedInstanceState) {
            (supportFragmentManager.findFragmentByTag(UsbCameraFragment.TAG) as? UsbCameraFragment)
                ?.canStartAppUpdate() == true
        }
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        requestPermissionsAndLoadFragment()
    }

    private fun requestPermissionsAndLoadFragment() {
        val cameraGranted = PermissionChecker.checkSelfPermission(this, Manifest.permission.CAMERA)
        if (cameraGranted != PermissionChecker.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.CAMERA),
                REQUEST_CAMERA
            )
        } else {
            showCameraFragment()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_CAMERA) {
            val granted = PermissionChecker.checkSelfPermission(this, Manifest.permission.CAMERA)
            if (granted == PermissionChecker.PERMISSION_GRANTED) {
                showCameraFragment()
            } else {
                Toast.makeText(this, R.string.permission_required, Toast.LENGTH_LONG).show()
                // Wi-Fi cameras do not need Android's CAMERA permission.
                showCameraFragment()
            }
        }
    }

    private fun showCameraFragment() {
        if (supportFragmentManager.findFragmentByTag(UsbCameraFragment.TAG) == null) {
            supportFragmentManager.beginTransaction()
                .replace(R.id.fragment_container, UsbCameraFragment(), UsbCameraFragment.TAG)
                .commitAllowingStateLoss()
        }
    }

    internal fun bindUpdateButton(button: Button) = updates.bindButton(button)
    internal fun unbindUpdateButton(button: Button) = updates.unbindButton(button)

    @Deprecated("Android activity-result compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        updates.handleResult(requestCode, resultCode, data)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        updates.saveState(outState)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        updates.close()
        super.onDestroy()
    }

    companion object {
        private const val REQUEST_CAMERA = 0
    }
}
