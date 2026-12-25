package com.gevanoff.trashcam

import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.security.MessageDigest

internal const val MAX_UPDATE_BYTES = 80L * 1024 * 1024
internal const val MAX_MANIFEST_BYTES = 16 * 1024
private val digestPattern = Regex("[0-9a-f]{64}")
private val versionPattern = Regex("[0-9]+(?:[.][0-9A-Za-z-]+){1,3}(?:[-+][0-9A-Za-z.-]+)?")

internal class UpdateProblem(message: String) : IOException(message)
internal data class AppBuild(val packageName: String, val versionCode: Long, val versionName: String, val certificateSha256: String) {
    fun accepts(other: AppBuild): Boolean = packageName == other.packageName &&
        other.versionCode > versionCode && other.versionCode <= 2100000000L &&
        digestPattern.matches(certificateSha256) && certificateSha256 == other.certificateSha256
}
internal data class AppRelease(val build: AppBuild, val bytes: Long, val sha256: String, val apkUrl: URI, val notes: String)

internal fun updateEndpoint(value: String): URI {
    val uri = try { URI(value.trim()) } catch (_: Exception) { throw UpdateProblem("Enter an HTTPS manifest URL.") }
    if (uri.scheme != "https" || uri.host.isNullOrBlank() || uri.userInfo != null ||
        uri.query != null || uri.fragment != null || uri.port !in listOf(-1, 443) ||
        uri.rawPath.isNullOrBlank() || uri.rawPath.contains('%') || uri.rawPath.split('/').any { it == "." || it == ".." } || uri.normalize() != uri) {
        throw UpdateProblem("Enter an HTTPS manifest URL without credentials, query or fragment.")
    }
    return uri
}

internal fun parseAppRelease(json: String, local: AppBuild, endpoint: URI): AppRelease? {
    try {
        if (json.toByteArray(Charsets.UTF_8).size > MAX_MANIFEST_BYTES) throw IllegalArgumentException()
        val row = JSONObject(json)
        fun number(key: String): Long {
            val raw = row.get(key)
            require(raw is Int || raw is Long)
            return (raw as Number).toLong()
        }
        fun string(key: String) = row.get(key) as? String ?: throw IllegalArgumentException(key)
        val build = AppBuild(string("package_name"), number("version_code"), string("version_name"), string("certificate_sha256"))
        val bytes = number("apk_bytes")
        val hash = string("apk_sha256")
        val path = string("apk_url")
        val notes = if (!row.has("release_notes")) "" else string("release_notes")
        require(notes.length <= 2000 && notes.none { it == '\u0000' })
        require(build.packageName == local.packageName && build.certificateSha256 == local.certificateSha256)
        require(build.versionCode in 1..2100000000L && build.versionName.length <= 64 && versionPattern.matches(build.versionName))
        require(digestPattern.matches(build.certificateSha256) && digestPattern.matches(hash) && bytes in 1..MAX_UPDATE_BYTES)
        // Relative absolute paths only; the binary must stay on the configured HTTPS origin.
        require(path.startsWith("/") && !path.startsWith("//") && !path.contains('%') && !path.contains('\\') && path.split('/').none { it == "." || it == ".." })
        val relative = URI(path)
        require(!relative.isAbsolute && relative.rawAuthority == null && relative.rawQuery == null && relative.rawFragment == null && relative.normalize() == relative)
        val resolved = updateEndpoint(endpoint.resolve(relative).toASCIIString())
        require(resolved.host.equals(endpoint.host, ignoreCase = true) && resolved.port == endpoint.port)
        return AppRelease(build, bytes, hash, resolved, notes).takeIf { local.accepts(it.build) }
    } catch (_: Exception) {
        throw UpdateProblem("The update manifest is invalid or belongs to another build.")
    }
}

/** Cache names are only digest-addressed APKs; saved state cannot identify an arbitrary path. */
internal fun cachedUpdateDigest(name: String?): String? =
    name?.takeIf { it.matches(Regex("[0-9a-f]{64}[.]apk")) }?.removeSuffix(".apk")

internal fun ByteArray.updateHex() = joinToString("") { "%02x".format(it) }

internal fun readUpdateManifest(input: InputStream, check: () -> Unit = {}): String {
    val output = java.io.ByteArrayOutputStream()
    copyUpdateBytes(input, output, MAX_MANIFEST_BYTES.toLong(), null, check)
    return output.toString(Charsets.UTF_8.name())
}

/** Streaming, bounded integrity check for arbitrary signed local APKs and feed downloads. */
internal fun copyUpdateBytes(input: InputStream, output: OutputStream, limit: Long, expectedHash: String?, check: () -> Unit = {}): String {
    require(limit in 1..MAX_UPDATE_BYTES)
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(32 * 1024)
    var total = 0L
    while (true) {
        check()
        val count = input.read(buffer)
        if (count < 0) break
        total += count
        if (total > limit) throw UpdateProblem("The download exceeded its allowed size.")
        digest.update(buffer, 0, count)
        output.write(buffer, 0, count)
    }
    val hash = digest.digest().updateHex()
    if (total == 0L || (expectedHash != null && (total != limit || hash != expectedHash))) {
        throw UpdateProblem("The download failed its integrity check.")
    }
    return hash
}


/** Ask a document provider to truncate, then independently verify what it stored.
 * Some providers implement modes differently, so matching source bytes alone is
 * insufficient. If readback is unavailable, do not report a verified save.
 */
internal fun writeVerifiedExport(
    source: () -> InputStream,
    bytes: Long,
    digest: String,
    openOutput: (String) -> OutputStream?,
    openReadback: () -> InputStream?,
    check: () -> Unit = {}
) {
    val output = openOutput("wt") ?: throw UpdateProblem("Cannot open destination.")
    output.use { out ->
        source().use { input -> copyUpdateBytes(input, out, bytes, digest, check) }
    }
    val readback = openReadback() ?: throw UpdateProblem("Cannot verify saved destination.")
    readback.use { verifyUpdateBytes(it, bytes, digest, check) }
}

internal fun verifyUpdateBytes(input: InputStream, bytes: Long, digest: String, check: () -> Unit = {}) {
    copyUpdateBytes(input, object : OutputStream() {
        override fun write(b: Int) = Unit
        override fun write(b: ByteArray, off: Int, len: Int) = Unit
    }, bytes, digest, check)
}
