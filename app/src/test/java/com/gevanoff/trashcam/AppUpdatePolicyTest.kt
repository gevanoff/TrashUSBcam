package com.gevanoff.trashcam

import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.URI
import java.security.MessageDigest

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [29])
class AppUpdatePolicyTest {
    private val signer = "a".repeat(64)
    private val local = AppBuild("com.gevanoff.trashcam", 7, "1.0", signer)
    private val endpoint = updateEndpoint("https://updates.example/cobracam/latest.json")
    private fun manifest() = JSONObject(mapOf("package_name" to local.packageName,
        "version_code" to 8, "version_name" to "0.3.1", "certificate_sha256" to signer,
        "apk_sha256" to "b".repeat(64), "apk_bytes" to 100, "apk_url" to "/cobracam/8.apk",
        "release_notes" to "A useful improvement"))
    private fun reject(action: () -> Unit) {
        try { action(); fail("Expected rejection") } catch (_: UpdateProblem) {}
    }

    @Test fun exactValidNoticeAndNotes() {
        val r = parseAppRelease(manifest().toString(), local, endpoint)!!
        assertEquals(8L, r.build.versionCode)
        assertEquals("https://updates.example/cobracam/8.apk", r.apkUrl.toString())
        assertEquals("A useful improvement", r.notes)
    }
    @Test fun sameOrOlderIsNotAnUpdate() {
        listOf(6, 7).forEach { assertNull(parseAppRelease(manifest().put("version_code", it).toString(), local, endpoint)) }
    }
    @Test fun wrongIdentityRejected() {
        reject { parseAppRelease(manifest().put("package_name", "other.app").toString(), local, endpoint) }
        reject { parseAppRelease(manifest().put("certificate_sha256", "c".repeat(64)).toString(), local, endpoint) }
    }
    @Test fun numericCoercionAndSizeRejected() {
        for (bad in listOf("8", 8.5, -1, 2100000001L)) reject {
            parseAppRelease(manifest().put("version_code", bad).toString(), local, endpoint)
        }
        for (bad in listOf(0L, MAX_UPDATE_BYTES + 1, "100")) reject {
            parseAppRelease(manifest().put("apk_bytes", bad).toString(), local, endpoint)
        }
    }
    @Test fun unsafeLinksRejected() {
        for (bad in listOf("http://evil.example/1.apk", "//evil.example/app.apk", "https://updates.example/8.apk",
            "/../8.apk", "/foo%2f..%2f8.apk", "/a.apk?token=bad", "/a.apk#frag", "/\\evil.example/8.apk"))
            reject { parseAppRelease(manifest().put("apk_url", bad).toString(), local, endpoint) }
    }
    @Test fun endpointRejectsCredentialsUnsafeSchemeAndQuery() {
        for (bad in listOf("http://updates.example/latest.json","https://u:p@updates.example/latest.json",
            "https://updates.example/a/../latest.json", "https://updates.example/latest.json?token=x",
            "https://updates.example:1234/latest.json", "https://updates.example/latest.json#frag", "relative"))
            reject { updateEndpoint(bad) }
    }
    @Test fun signatureAndUpgradePolicy() {
        assertTrue(local.accepts(local.copy(versionCode = 8)))
        assertFalse(local.accepts(local.copy(versionCode = 7)))
        assertFalse(local.accepts(local.copy(versionCode = 8, certificateSha256 = "c".repeat(64))))
        assertFalse(local.accepts(local.copy(versionCode = 8, packageName = "other")))
    }
    @Test fun exactDigestAndBytes() {
        val bytes = "apk test bytes".toByteArray()
        val expected = MessageDigest.getInstance("SHA-256").digest(bytes).updateHex()
        val out = ByteArrayOutputStream()
        assertEquals(expected, copyUpdateBytes(ByteArrayInputStream(bytes), out, bytes.size.toLong(), expected))
        assertArrayEquals(bytes, out.toByteArray())
        reject { copyUpdateBytes(ByteArrayInputStream(bytes), ByteArrayOutputStream(), bytes.size.toLong(), "a".repeat(64)) }
        reject { copyUpdateBytes(ByteArrayInputStream(bytes), ByteArrayOutputStream(), bytes.size.toLong() + 1, expected) }
        reject { copyUpdateBytes(ByteArrayInputStream(bytes), ByteArrayOutputStream(), bytes.size.toLong() - 1, null) }
    }
    @Test fun boundedManifestAndLocalEmptyFile() {
        reject { readUpdateManifest(ByteArrayInputStream(ByteArray(MAX_MANIFEST_BYTES + 1))) }
        reject { copyUpdateBytes(ByteArrayInputStream(byteArrayOf()), ByteArrayOutputStream(), 100, null) }
    }
    @Test fun cachedUpdateNameCannotEscapeOrCoerce() {
        val digest = "d".repeat(64)
        assertEquals(digest, cachedUpdateDigest("$digest.apk"))
        for (bad in listOf(null, "../$digest.apk", "/$digest.apk", "$digest.APK", "incoming-$digest.apk", "$digest.apk/../a.apk"))
            assertNull(cachedUpdateDigest(bad))
    }
    @Test
    @org.robolectric.annotation.Config(sdk = [33])
    fun android13RequestsCombinedArchiveFlagsAndRefusesMissingModernSigner() {
        assertEquals(33, android.os.Build.VERSION.SDK_INT)
        val legacy = android.content.pm.PackageManager.GET_SIGNATURES
        val modern = android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES
        assertEquals(legacy, updateSigningFlags(21))
        assertEquals(legacy, updateSigningFlags(27))
        assertEquals(legacy or modern, updateSigningFlags(28))
        assertEquals(legacy or modern, updateSigningFlags(33))
        val info = android.content.pm.PackageInfo().apply {
            packageName = local.packageName
            versionName = "1.1"
            versionCode = 8
            signatures = arrayOf(android.content.pm.Signature(byteArrayOf(1, 2, 3)))
        }
        // A legacy signature is not a substitute for absent modern SigningInfo.
        reject { info.updateIdentity() }
    }

    @Test
    @org.robolectric.annotation.Config(sdk = [23])
    fun androidSixUsesLegacySignerAndVersionCode() {
        assertEquals(23, android.os.Build.VERSION.SDK_INT)
        val info = android.content.pm.PackageInfo().apply {
            packageName = local.packageName
            versionName = "1.1"
            versionCode = 8
            signatures = arrayOf(android.content.pm.Signature(byteArrayOf(1, 2, 3)))
        }
        assertEquals(8L, info.updateIdentity().versionCode)
        assertEquals(MessageDigest.getInstance("SHA-256").digest(byteArrayOf(1, 2, 3)).updateHex(),
            info.updateIdentity().certificateSha256)
        info.signatures = arrayOf()
        reject { info.updateIdentity() }
    }

    @Test fun legacyFileSaveRouteDoesNotUsePrivateInstaller() {
        for (sdk in 21..23) assertTrue(requiresManualUpdateInstall(sdk))
        for (sdk in listOf(24, 26, 33, 35)) assertFalse(requiresManualUpdateInstall(sdk))
        val save = verifiedSaveIntent(8)
        assertEquals(android.content.Intent.ACTION_CREATE_DOCUMENT, save.action)
        assertTrue(save.hasCategory(android.content.Intent.CATEGORY_OPENABLE))
        assertEquals("application/vnd.android.package-archive", save.type)
        assertEquals("Cobra-Cam-8.apk", save.getStringExtra(android.content.Intent.EXTRA_TITLE))
        assertNull(save.data)
    }

    @Test fun exportRequestsTruncationAndReadsExactDestinationAfterClose() {
        val bytes = "verified APK".toByteArray()
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).updateHex()
        val saved = ByteArrayOutputStream()
        var closed = false
        val output = object : java.io.OutputStream() {
            override fun write(value: Int) { saved.write(value) }
            override fun close() { closed = true }
        }
        writeVerifiedExport({ ByteArrayInputStream(bytes) }, bytes.size.toLong(), hash,
            { mode -> assertEquals("wt", mode); output },
            { assertTrue("provider output must be closed first", closed); ByteArrayInputStream(saved.toByteArray()) })
        assertArrayEquals(bytes, saved.toByteArray())
    }

    @Test fun exportRejectsProviderThatKeepsTrailingBytesOrCorruptsOutput() {
        val bytes = "verified APK".toByteArray()
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).updateHex()
        for (bad in listOf(bytes + byteArrayOf(0), ByteArray(bytes.size), bytes.copyOf(bytes.size - 1))) {
            reject {
                writeVerifiedExport({ ByteArrayInputStream(bytes) }, bytes.size.toLong(), hash,
                    { mode -> assertEquals("wt", mode); ByteArrayOutputStream() },
                    { ByteArrayInputStream(bad) })
            }
        }
        reject {
            writeVerifiedExport({ ByteArrayInputStream(bytes) }, bytes.size.toLong(), hash,
                { null }, { fail("must not reopen after failed truncation"); null })
        }
        reject {
            writeVerifiedExport({ ByteArrayInputStream(bytes) }, bytes.size.toLong(), hash,
                { ByteArrayOutputStream() }, { null })
        }
    }

    @Test fun schemaAndNotesMustBeBounded() {
        reject { parseAppRelease("{}", local, endpoint) }
        reject { parseAppRelease(manifest().put("release_notes", "x".repeat(2001)).toString(), local, endpoint) }
        reject { parseAppRelease(manifest().put("apk_sha256", "z".repeat(64)).toString(), local, endpoint) }
    }
}
