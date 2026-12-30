package dev.sendspintv.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import dev.sendspintv.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

data class OtaReleaseInfo(
    val tagName: String,
    val versionName: String,
    val downloadUrl: String,
    val assetName: String,
    val sizeBytes: Long,
)

sealed interface OtaUiState {
    data object Idle : OtaUiState
    data object Checking : OtaUiState
    data class UpToDate(val currentVersion: String) : OtaUiState
    data class UpdateAvailable(val release: OtaReleaseInfo) : OtaUiState
    data class Downloading(val release: OtaReleaseInfo, val progressPercent: Int) : OtaUiState
    data class PermissionRequired(val apkFile: File, val release: OtaReleaseInfo) : OtaUiState
    data class Installing(val release: OtaReleaseInfo) : OtaUiState
    data class Error(val message: String) : OtaUiState
}

object OtaVersionComparator {
    /**
     * Returns true if [remoteTag] (e.g. "v1.3.0") represents a strictly newer semver
     * than [currentVersion] (e.g. "1.2.0").
     */
    fun isNewer(remoteTag: String, currentVersion: String): Boolean {
        val remote = parseNumericParts(remoteTag)
        val current = parseNumericParts(currentVersion)
        if (remote.isEmpty() || current.isEmpty()) return false
        val maxLen = maxOf(remote.size, current.size)
        for (i in 0 until maxLen) {
            val r = remote.getOrElse(i) { 0 }
            val c = current.getOrElse(i) { 0 }
            if (r != c) return r > c
        }
        return false
    }

    fun normalizeVersion(tag: String): String =
        tag.trim().removePrefix("v").removePrefix("V")

    private fun parseNumericParts(raw: String): List<Int> {
        val cleaned = normalizeVersion(raw).substringBefore('-').substringBefore('+')
        if (cleaned.isEmpty()) return emptyList()
        return cleaned.split('.').mapNotNull { it.toIntOrNull() }
    }
}

/**
 * Checks `kevingailey/sendspin-tv` GitHub Releases for newer signed APKs, downloads with
 * progress streaming into private app cache, and launches Android's package installer via FileProvider.
 */
class OtaUpdater(
    private val context: Context,
    private val repoSlug: String = DEFAULT_REPO,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    fun cleanupCachedUpdates() {
        try {
            val dir = File(context.cacheDir, UPDATES_DIR)
            if (dir.exists()) {
                dir.listFiles()?.forEach { it.delete() }
            }
        } catch (_: Exception) {
        }
    }

    suspend fun checkForUpdate(
        currentVersion: String = BuildConfig.VERSION_NAME,
    ): OtaUiState = withContext(Dispatchers.IO) {
        try {
            val request = Request.Builder()
                .url("https://api.github.com/repos/$repoSlug/releases?per_page=10")
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "SendspinTV/$currentVersion")
                .build()

            httpClient.newCall(request).execute().use { response ->
                if (response.code == 404) {
                    return@withContext OtaUiState.UpToDate(currentVersion)
                }
                if (!response.isSuccessful) {
                    return@withContext OtaUiState.Error("GitHub returned HTTP ${response.code}")
                }
                val bodyStr = response.body?.string()
                    ?: return@withContext OtaUiState.Error("Empty response from GitHub")
                val releases = json.parseToJsonElement(bodyStr).jsonArray

                // Pick the highest-semver non-draft, non-prerelease release with a signed APK
                var newestSigned: OtaReleaseInfo? = null
                for (elem in releases) {
                    val obj = elem as? JsonObject ?: continue
                    if (obj["draft"]?.jsonPrimitive?.booleanOrNull == true) continue
                    if (obj["prerelease"]?.jsonPrimitive?.booleanOrNull == true) continue
                    val tag = obj["tag_name"]?.jsonPrimitive?.content ?: continue
                    val assets = obj["assets"] as? JsonArray ?: continue
                    val candidate = parseReleaseAsset(tag, assets) ?: continue
                    if (newestSigned == null || OtaVersionComparator.isNewer(candidate.versionName, newestSigned.versionName)) {
                        newestSigned = candidate
                    }
                }

                val best = newestSigned ?: return@withContext OtaUiState.UpToDate(currentVersion)
                if (OtaVersionComparator.isNewer(best.versionName, currentVersion)) {
                    OtaUiState.UpdateAvailable(best)
                } else {
                    OtaUiState.UpToDate(currentVersion)
                }
            }
        } catch (e: Exception) {
            OtaUiState.Error(e.message ?: "Update check failed")
        }
    }

    suspend fun downloadApk(
        release: OtaReleaseInfo,
        onProgress: (Int) -> Unit,
    ): Result<File> = withContext(Dispatchers.IO) {
        try {
            val updatesDir = File(context.cacheDir, UPDATES_DIR).apply { mkdirs() }
            val tempFile = File(updatesDir, "sendspin-tv-update.apk.part")
            val finalFile = File(updatesDir, "sendspin-tv-update.apk")
            if (tempFile.exists()) tempFile.delete()

            val request = Request.Builder()
                .url(release.downloadUrl)
                .header("User-Agent", "SendspinTV/${BuildConfig.VERSION_NAME}")
                .build()

            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext Result.failure(IllegalStateException("Download failed (HTTP ${response.code})"))
                }
                val body = response.body
                    ?: return@withContext Result.failure(IllegalStateException("Empty download body"))
                val totalBytes = body.contentLength().takeIf { it > 0L } ?: release.sizeBytes

                body.byteStream().use { input ->
                    FileOutputStream(tempFile).use { output ->
                        val buffer = ByteArray(16 * 1024)
                        var downloaded = 0L
                        var lastReportedPct = -1
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            if (totalBytes > 0L) {
                                val pct = ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                                if (pct != lastReportedPct) {
                                    lastReportedPct = pct
                                    onProgress(pct)
                                }
                            }
                        }
                        output.flush()
                    }
                }
            }

            if (finalFile.exists()) finalFile.delete()
            if (!tempFile.renameTo(finalFile)) {
                tempFile.copyTo(finalFile, overwrite = true)
                tempFile.delete()
            }
            onProgress(100)
            Result.success(finalFile)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun canInstallPackages(): Boolean = try {
        context.packageManager.canRequestPackageInstalls()
    } catch (_: Exception) {
        true
    }

    fun openInstallPermissionSettings() {
        try {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}"),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        } catch (_: Exception) {
        }
    }

    fun launchInstaller(apkFile: File): Boolean {
        if (!canInstallPackages()) return false
        return try {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile,
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    internal fun parseReleaseAsset(tag: String, assets: JsonArray): OtaReleaseInfo? {
        val apkAssets = assets.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            val name = obj["name"]?.jsonPrimitive?.content ?: return@mapNotNull null
            val url = obj["browser_download_url"]?.jsonPrimitive?.content ?: return@mapNotNull null
            val size = obj["size"]?.jsonPrimitive?.longOrNull ?: 0L
            if (!name.endsWith(".apk", ignoreCase = true)) return@mapNotNull null
            OtaReleaseInfo(
                tagName = tag,
                versionName = OtaVersionComparator.normalizeVersion(tag),
                downloadUrl = url,
                assetName = name,
                sizeBytes = size,
            )
        }
        // Prefer signed release APK over any *-unsigned.apk
        return apkAssets.firstOrNull { !it.assetName.contains("unsigned", ignoreCase = true) }
    }

    companion object {
        const val DEFAULT_REPO = "kevingailey/sendspin-tv"
        private const val UPDATES_DIR = "updates"
    }
}
