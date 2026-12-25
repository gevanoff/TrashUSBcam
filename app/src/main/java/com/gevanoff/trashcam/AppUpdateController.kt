package com.gevanoff.trashcam

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.Toast
import android.widget.ScrollView
import android.os.Build
import androidx.appcompat.app.AlertDialog

/** One discoverable entry, explicit check/download/install and offline signed-file fallback. */
@Suppress("DEPRECATION")
internal class AppUpdateController(private val activity: androidx.appcompat.app.AppCompatActivity, savedState: Bundle?, private val canLeaveCamera: () -> Boolean) {
    private val prefs = activity.getSharedPreferences("app_update_settings", Activity.MODE_PRIVATE)
    private var available: AppRelease? = null
    private var pendingName: String? = savedState?.getString(PENDING_KEY)?.takeIf { cachedUpdateDigest(it) != null }
    private var worker: Thread? = null
    private var progressDialog: AlertDialog? = null
    private var generation = 0
    private var closed = false
    private var button: Button? = null
    fun bindButton(value: Button) {
        button = value
        value.setOnClickListener { show() }
        setButton()
    }
    fun unbindButton(value: Button) { if (button === value) { value.setOnClickListener(null); button = null } }
    private fun cameraReady(): Boolean {
        if (canLeaveCamera()) return true
        if (MediaUpdateGate.usbShutdownUncertain) message(activity.getString(R.string.usb_recording_uncertain))
        else message("Wait for capture, media saving/deletion, and live sharing to finish before updating.")
        return false
    }

    fun show() {
        if (!cameraReady()) return
        val client = try { AppUpdateClient(activity.applicationContext) } catch (_: Exception) {
            message("Android could not verify the installed Cobra Cam app."); return
        }
        if (worker != null) { message("An update operation is finishing. Try again shortly."); return }
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        available?.let { release -> actions += "Download version ${release.build.versionName}" to { download(client, release) } }
        pendingName?.let { actions += "Verify cached update" to { resumePending(client) } }
        actions += "Check online" to { check(client) }
        actions += "Choose signed APK from Files" to { choose() }
        actions += "Configure update feed" to { configure(client) }
        val status = if (available == null) "" else "\nUpdate available: ${available?.build?.versionName}."
        val info = "Installed version ${client.local.versionName} (build ${client.local.versionCode}).$status"
        val content = android.widget.LinearLayout(activity).apply { orientation = android.widget.LinearLayout.VERTICAL }
        content.setPadding(24.dpValue(), 8.dpValue(), 24.dpValue(), 8.dpValue())
        content.addView(android.widget.TextView(activity).apply { text = info })
        val scroll = ScrollView(activity).apply { addView(content) }
        val dialog = AlertDialog.Builder(activity).setTitle("App updates")
            .setView(scroll).setNegativeButton("Close", null).create()
        for ((label, action) in actions) {
            content.addView(Button(activity).apply { text = label; isAllCaps = false; minHeight = 48.dpValue(); setOnClickListener { dialog.dismiss(); if (cameraReady()) action() } })
        }
        dialog.show()
    }

    private fun Int.dpValue() = (this * activity.resources.displayMetrics.density + 0.5f).toInt()

    private fun configure(client: AppUpdateClient) {
        val input = EditText(activity).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            hint = "https://your-server.example/latest.json"
            setText(prefs.getString("manifest_url", ""))
            setSingleLine(true)
        }
        val dialog = AlertDialog.Builder(activity).setTitle("Update feed")
            .setMessage("Choose your trusted HTTPS update manifest. It is separate from camera and live-share settings. Leave blank to use signed APK files only.")
            .setView(input).setPositiveButton("Save", null).setNegativeButton("Cancel", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val value = input.text.toString().trim()
                try {
                    if (value.isNotEmpty()) updateEndpoint(value)
                    if (!prefs.edit().putString("manifest_url", value).commit()) throw UpdateProblem("Could not save update feed.")
                    available = null
                    setButton()
                    dialog.dismiss()
                    if (value.isNotEmpty()) check(client) else message("Online update feed cleared. You can still choose an APK from Files.")
                } catch (failure: Exception) {
                    input.error = (failure as? UpdateProblem)?.message ?: "Invalid update feed."
                }
            }
        }
        dialog.show()
    }

    private fun check(client: AppUpdateClient) {
        val value = prefs.getString("manifest_url", "").orEmpty()
        if (value.isBlank()) { configure(client); return }
        // Clear old availability rather than displaying stale data as current after a failed check.
        available = null
        setButton()
        background("Checking for updates…", { client.check(updateEndpoint(value)) }) { release ->
            available = release
            setButton()
            if (release == null) message("Cobra Cam is up to date.")
            else {
                val info = "Version ${release.build.versionName} is available (${(release.bytes + 1048575) / 1048576} MiB). " +
                    "The download will be verified before Android offers to install it."
                AlertDialog.Builder(activity).setTitle("Update available")
                    .setMessage(info + if (release.notes.isBlank()) "" else "\n\n${release.notes}")
                    .setPositiveButton("Download") { _, _ -> download(client, release) }.setNegativeButton("Later", null).show()
            }
        }
    }

    private fun download(client: AppUpdateClient, release: AppRelease) =
        background("Downloading and verifying…", { client.download(release) }) {
            pendingName = it.file.name
            confirmInstall(client, it)
        }

    private fun choose() {
        try {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("application/vnd.android.package-archive")
                .putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/vnd.android.package-archive", "application/octet-stream"))
            activity.startActivityForResult(intent, CHOOSE_APK)
        } catch (_: Exception) { message("Open Files and select a newer signed Cobra Cam APK.") }
    }

    private fun confirmInstall(client: AppUpdateClient, update: VerifiedUpdate) {
        if (requiresManualUpdateInstall(Build.VERSION.SDK_INT)) {
            offerManualSave(update)
            return
        }
        AlertDialog.Builder(activity).setTitle("Update verified")
            .setMessage("Version ${update.build.versionName} matches the installed app and publisher. Android will ask to confirm the update.")
            .setPositiveButton("Install update") { _, _ ->
                try {
                    if (!cameraReady()) return@setPositiveButton
                    if (Build.VERSION.SDK_INT < 26 || activity.packageManager.canRequestPackageInstalls()) {
                        activity.startActivity(client.installer(update))
                    } else {
                        activity.startActivityForResult(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:${activity.packageName}")), GRANT_INSTALL)
                    }
                } catch (_: Exception) { offerManualSave(update) }
            }.setNegativeButton("Later", null).show()
    }

    private fun offerManualSave(update: VerifiedUpdate) {
        AlertDialog.Builder(activity).setTitle("Save verified update")
            .setMessage("This Android installer cannot reliably open the private APK. Save the verified version ${update.build.versionName} to Files, then open it yourself and confirm Update in Android. Only install after the app reports a successful save; a cancelled or failed copy may be incomplete.")
            .setPositiveButton("Save APK to Files") { _, _ ->
                if (!cameraReady()) return@setPositiveButton
                try {
                    val intent = verifiedSaveIntent(update.build.versionCode)
                    pendingName = update.file.name
                    activity.startActivityForResult(intent, SAVE_APK)
                } catch (_: Exception) { message("Files could not open. No update installed.") }
            }.setNegativeButton("Later", null).show()
    }

    fun handleResult(request: Int, result: Int, data: Intent?) {
        if (closed || request !in listOf(CHOOSE_APK, GRANT_INSTALL, SAVE_APK) || !cameraReady()) return
        val client = try { AppUpdateClient(activity.applicationContext) } catch (_: Exception) {
            message("Android could not verify the installed app."); return
        }
        if (request == CHOOSE_APK && result == Activity.RESULT_OK) {
            val uri = data?.data ?: return
            background("Verifying package and publisher…", { client.verifyFile(uri) }) {
                pendingName = it.file.name
                confirmInstall(client, it)
            }
        } else if (request == SAVE_APK && result == Activity.RESULT_OK) {
            val uri = data?.data ?: return
            val name = pendingName ?: return
            background("Verifying and saving APK…", { client.saveVerified(name, uri) }) {
                message("Verified APK saved. Open it in Files and confirm Update in Android.")
            }
        } else if (request == GRANT_INSTALL) {
            if (Build.VERSION.SDK_INT < 26 || activity.packageManager.canRequestPackageInstalls()) resumePending(client)
            else message("Android did not grant install permission. No update was installed.")
        }
    }

    private fun resumePending(client: AppUpdateClient) {
        val name = pendingName ?: return
        background("Verifying cached package…", { client.verifyCached(name) }) { verified -> confirmInstall(client, verified) }
    }

    fun saveState(out: Bundle) {
        pendingName?.let { out.putString(PENDING_KEY, it) }
    }

    private fun setButton() {
        button?.apply {
            text = if (available != null) "Update!" else activity.getString(R.string.app_updates)
            contentDescription = available?.let { "Update available, version ${it.build.versionName}" } ?: activity.getString(R.string.check_for_updates)
        }
    }

    private fun <T> background(label: String, run: () -> T, success: (T) -> Unit) {
        if (closed || worker != null || !cameraReady()) return
        val id = ++generation
        val progress = AlertDialog.Builder(activity).setTitle(label).setMessage("Please wait…")
            .setNegativeButton("Cancel", null).create()
        val job = Thread {
            val result = runCatching { run() }
            activity.runOnUiThread {
                worker = null
                progressDialog = null
                if (!closed && !activity.isFinishing && id == generation) {
                    progress.dismiss()
                    result.fold(success, { problem ->
                        message((problem as? UpdateProblem)?.message ?: "Could not verify the update. Check your connection or choose an APK.")
                    })
                }
            }
        }
        worker = job
        progressDialog = progress
        progress.setOnCancelListener { generation++; job.interrupt() }
        progress.setOnShowListener { progress.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener { progress.cancel() } }
        progress.show()
        job.start()
    }

    private fun message(value: String) {
        if (!closed && !activity.isFinishing) Toast.makeText(activity, value, Toast.LENGTH_LONG).show()
    }

    fun close() {
        closed = true
        generation++
        worker?.interrupt()
        progressDialog?.dismiss()
        progressDialog = null
    }
    private companion object { const val CHOOSE_APK = 4401; const val GRANT_INSTALL = 4402; const val SAVE_APK = 4403; const val PENDING_KEY = "trashcam.pending_update" }
}
