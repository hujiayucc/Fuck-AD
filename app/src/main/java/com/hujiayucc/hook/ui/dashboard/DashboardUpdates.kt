package com.hujiayucc.hook.ui.dashboard

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import androidx.annotation.StringRes
import com.hujiayucc.hook.BuildConfig
import com.hujiayucc.hook.R
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.URL
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection

internal class UpdateProblem(@StringRes val messageId: Int) : IOException()
internal data class DashboardRelease(
    val versionCode: Long,
    val versionName: String,
    val url: URL,
    val sha256: String,
    val certificateSha256: String,
    val notes: String
)

internal class DashboardUpdates(context: Context, private val api: DashboardApi) {
    private val app = context.applicationContext
    private val manager = app.packageManager

    fun latest(channel: String): DashboardRelease? {
        val manifest = try {
            api.request("GET", "/v5/releases/latest?channel=$channel", authenticated = false)
        } catch (e: DashboardHttpException) {
            if (e.status == 404 && api.supported()) return null
            throw e
        }
        val version = manifest.optLong("versionCode", -1)
        if (version < 1) throw UpdateProblem(R.string.dashboard_invalid_package)
        if (version <= BuildConfig.VERSION_CODE) return null
        val release = parseRelease(manifest, version)
        if (installedCerts() != setOf(release.certificateSha256)) {
            throw UpdateProblem(R.string.dashboard_incompatible_cert)
        }
        return release
    }

    private fun parseRelease(value: JSONObject, version: Long): DashboardRelease {
        val sha = value.optString("sha256").lowercase()
        val certificate = value.optString("certificateSha256").lowercase()
        val url = runCatching { URL(value.optString("url")) }.getOrNull()
        if (url == null || !secureUrl(url) || !SHA256.matches(sha) || !SHA256.matches(certificate)) {
            throw UpdateProblem(R.string.dashboard_invalid_package)
        }
        return DashboardRelease(
            version, value.optString("versionName", version.toString()).take(160),
            url, sha, certificate, value.optString("notes").take(8000)
        )
    }

    fun download(release: DashboardRelease): File {
        val directory = File(app.cacheDir, "verified_updates").apply { mkdirs() }
        val cutoff = System.currentTimeMillis() - STALE_CACHE_MS
        directory.listFiles()?.filter { it.name.startsWith("update-") && it.lastModified() < cutoff }?.forEach { it.delete() }
        val file = File.createTempFile("update-", ".apk", directory)
        try {
            val sha = MessageDigest.getInstance("SHA-256")
            val connection = openDownload(release.url)
            try {
                require(connection.contentLengthLong <= MAX_APK_BYTES)
                connection.inputStream.use { input ->
                    file.outputStream().buffered().use { output ->
                        val buffer = ByteArray(65536)
                        var total = 0L
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            total += count
                            if (total > MAX_APK_BYTES || Thread.currentThread().isInterrupted) {
                                throw UpdateProblem(R.string.dashboard_invalid_package)
                            }
                            sha.update(buffer, 0, count)
                            output.write(buffer, 0, count)
                        }
                    }
                }
            } finally {
                connection.disconnect()
            }
            val apk = manager.getPackageArchiveInfo(file.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES)
            val certs = apk?.signingInfo?.apkContentsSigners?.map { digest(it.toByteArray()) }?.toSet()
            if (sha.digest().hex() != release.sha256 ||
                apk == null || apk.packageName != app.packageName ||
                apk.longVersionCode != release.versionCode ||
                apk.versionName != release.versionName ||
                certs != installedCerts() ||
                certs != setOf(release.certificateSha256)
            ) throw UpdateProblem(R.string.dashboard_invalid_package)
            return file
        } catch (error: Throwable) {
            file.delete()
            throw error
        }
    }

    fun save(file: File, destination: Uri) {
        check(file.canonicalFile.parentFile == File(app.cacheDir, "verified_updates").canonicalFile)
        app.contentResolver.openOutputStream(destination, "wt")?.use { output ->
            file.inputStream().use { it.copyTo(output) }
        } ?: throw IOException("Document is not writable")
    }

    private fun openDownload(initial: URL): HttpsURLConnection {
        var next = initial
        repeat(6) {
            if (!secureUrl(next)) throw UpdateProblem(R.string.dashboard_invalid_package)
            val connection = next.openConnection() as HttpsURLConnection
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 20_000
            connection.readTimeout = 30_000
            val status = try {
                connection.responseCode
            } catch (error: IOException) {
                connection.disconnect()
                throw error
            }
            if (status in 200..299) return connection
            val location = connection.getHeaderField("Location")
            connection.disconnect()
            if (status !in setOf(301, 302, 303, 307, 308) || location.isNullOrBlank()) {
                throw UpdateProblem(R.string.dashboard_invalid_package)
            }
            next = URL(next, location)
        }
        throw UpdateProblem(R.string.dashboard_invalid_package)
    }

    private fun installedCerts(): Set<String> =
        manager.getPackageInfo(app.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            .signingInfo?.apkContentsSigners?.map { digest(it.toByteArray()) }?.toSet().orEmpty()

    private fun secureUrl(url: URL) = url.protocol.equals("https", true) && url.userInfo == null && url.host.isNotBlank()
    private fun digest(value: ByteArray) = MessageDigest.getInstance("SHA-256").digest(value).hex()
    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

    companion object {
        private val SHA256 = Regex("[0-9a-f]{64}")
        private const val STALE_CACHE_MS = 86_400_000L
        private const val MAX_APK_BYTES = 256L * 1024 * 1024
    }
}
