package com.gevanoff.trashcam

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import java.io.File
import java.io.InputStream
import java.net.URI
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection

internal data class VerifiedUpdate(val build: AppBuild, val file: File)

// Android 13 issue 243324820: some releases omit SigningInfo unless both
// flags are requested. Still require the modern single signer on API >= 28.
@Suppress("DEPRECATION")
internal fun updateSigningFlags(sdk: Int): Int = if (sdk >= 28)
    PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
else PackageManager.GET_SIGNATURES

internal fun requiresManualUpdateInstall(sdk: Int): Boolean = sdk < 24

internal fun verifiedSaveIntent(versionCode: Long): Intent = Intent(Intent.ACTION_CREATE_DOCUMENT)
    .addCategory(Intent.CATEGORY_OPENABLE)
    .setType("application/vnd.android.package-archive")
    .putExtra(Intent.EXTRA_TITLE, "Cobra-Cam-${versionCode}.apk")

@Suppress("DEPRECATION")
internal fun PackageInfo.updateIdentity(sdk: Int): AppBuild {
    val signer = if (sdk >= 28) signingInfo?.apkContentsSigners?.singleOrNull() else signatures?.singleOrNull()
    if (signer == null) throw UpdateProblem("Android could not verify this app's signing identity.")
    val code = if (sdk >= 28) longVersionCode else versionCode.toLong()
    return AppBuild(packageName, code, requireNotNull(versionName),
        MessageDigest.getInstance("SHA-256").digest(signer.toByteArray()).updateHex())
}

/** Separately configured update feed. No camera data or live-share credentials are sent. */
@Suppress("DEPRECATION")
internal class AppUpdateClient(private val context: Context) {
    private val packages = context.packageManager
    private val flags = updateSigningFlags(Build.VERSION.SDK_INT)
    val local = packages.getPackageInfo(context.packageName, flags).updateIdentity(Build.VERSION.SDK_INT)

    fun check(endpoint: URI): AppRelease? = request(endpoint, "application/json") { connection ->
        if (connection.responseCode == 204) return@request null
        requireResponse(connection)
        val start = System.nanoTime()
        connection.inputStream.use {
            parseAppRelease(readUpdateManifest(it) { checkDeadline(start) }, local, endpoint)
        }
    }

    fun download(release: AppRelease): VerifiedUpdate =
        request(release.apkUrl, "application/vnd.android.package-archive") { connection ->
            requireResponse(connection)
            val length = connection.contentLength.toLong()
            if (length != -1L && length != release.bytes) throw UpdateProblem("The update length changed.")
            connection.inputStream.use { verify(it, release) }
        }

    fun verifyFile(uri: Uri): VerifiedUpdate {
        if (uri.scheme != "content") throw UpdateProblem("Choose a signed APK in Files.")
        val input = context.contentResolver.openInputStream(uri) ?: throw UpdateProblem("Cannot open the chosen APK.")
        return input.use { verify(it, null) }
    }

    private fun verify(input: InputStream, release: AppRelease?): VerifiedUpdate {
        val directory = File(context.cacheDir, "verified_updates")
        check(directory.isDirectory || directory.mkdirs())
        val temp = File.createTempFile("incoming-", ".apk", directory)
        try {
            val start = System.nanoTime()
            val hash = temp.outputStream().use {
                copyUpdateBytes(input, it, release?.bytes ?: MAX_UPDATE_BYTES, release?.sha256) { checkDeadline(start) }
            }
            val build = packages.getPackageArchiveInfo(temp.path, flags)?.updateIdentity(Build.VERSION.SDK_INT)
                ?: throw UpdateProblem("Choose a valid signed Cobra Cam APK.")
            if (!local.accepts(build)) throw UpdateProblem("Choose a newer Cobra Cam APK signed by the same publisher.")
            if (release != null && release.build != build) throw UpdateProblem("The package differs from the update notice.")
            val previous = System.currentTimeMillis() - 24L * 60 * 60 * 1000
            directory.listFiles()?.filter { it.isFile && it.name.matches(Regex("[0-9a-f]{64}[.]apk")) && it.lastModified() < previous }
                ?.forEach { it.delete() }
            val target = File(directory, "$hash.apk")
            check(temp.renameTo(target))
            return VerifiedUpdate(build, target)
        } finally {
            temp.delete()
        }
    }

    /** Process or Activity recreation restores a cache key, never a trusted package identity. */
    fun verifyCached(name: String): VerifiedUpdate {
        val digest = cachedUpdateDigest(name) ?: throw UpdateProblem("The cached update is invalid.")
        val directory = File(context.cacheDir, "verified_updates")
        val file = File(directory, name)
        if (!file.isFile || file.canonicalFile.parentFile != directory.canonicalFile)
            throw UpdateProblem("The cached package is unavailable. Choose or download it again.")
        val bytes = file.length()
        if (bytes !in 1..MAX_UPDATE_BYTES) throw UpdateProblem("The cached package size is invalid.")
        val start = System.nanoTime()
        file.inputStream().use { input ->
            copyUpdateBytes(input, object : java.io.OutputStream() {
                override fun write(b: Int) = Unit
                override fun write(b: ByteArray, off: Int, len: Int) = Unit
            }, bytes, digest) { checkDeadline(start) }
        }
        val build = packages.getPackageArchiveInfo(file.path, flags)?.updateIdentity(Build.VERSION.SDK_INT)
            ?: throw UpdateProblem("The cached package is not a valid signed Cobra Cam APK.")
        if (!local.accepts(build)) throw UpdateProblem("The cached package is no longer a newer matching update.")
        return VerifiedUpdate(build, file)
    }

    /** On API 21–23, export the already verified package via the user's Files picker.
     * Verify the cache again before opening the destination, then hash during the copy.
     * No file:// URI, package session, or automatic installer invocation.
     */
    fun saveVerified(name: String, destination: Uri) {
        if (destination.scheme != "content") throw UpdateProblem("Choose a destination using Files.")
        val verified = verifyCached(name)
        val digest = cachedUpdateDigest(name) ?: throw UpdateProblem("The cached update is invalid.")
        val bytes = verified.file.length()
        val start = System.nanoTime()
        try {
            val output = context.contentResolver.openOutputStream(destination, "w")
                ?: throw UpdateProblem("Cannot open destination.")
            output.use { out ->
                verified.file.inputStream().use { input ->
                    copyUpdateBytes(input, out, bytes, digest) { checkDeadline(start) }
                }
            }
        } catch (_: Exception) {
            throw UpdateProblem("Could not finish saving the APK. Do not install the incomplete file; delete it and try again.")
        }
    }

    fun installer(update: VerifiedUpdate): Intent {
        require(!requiresManualUpdateInstall(Build.VERSION.SDK_INT))
        require(update.file.isFile && local.accepts(update.build))
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", update.file)
        return Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    private fun checkDeadline(start: Long) {
        if (Thread.currentThread().isInterrupted || System.nanoTime() - start > 120_000_000_000L)
            throw UpdateProblem("The update operation was cancelled or timed out.")
    }

    private fun requireResponse(connection: HttpsURLConnection) {
        if (connection.responseCode != 200) throw UpdateProblem("The update service returned HTTP ${connection.responseCode}.")
    }

    private fun <T> request(url: URI, accept: String, block: (HttpsURLConnection) -> T): T {
        val connection = updateEndpoint(url.toASCIIString()).toURL().openConnection() as HttpsURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 10000
            connection.readTimeout = 15000
            connection.useCaches = false
            connection.setRequestProperty("Accept", accept)
            return block(connection)
        } finally {
            connection.disconnect()
        }
    }
}
