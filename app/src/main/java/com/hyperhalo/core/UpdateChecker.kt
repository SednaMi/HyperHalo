package com.hyperhalo.core

import com.hyperhalo.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

data class UpdateInfo(
    val currentVersion: String,
    val latestVersion: String,
    val hasUpdate: Boolean,
    val releaseNotes: String,
    val releaseUrl: String,
    val downloadUrl: String
)

/**
 * Checks GitHub Releases (SednaMi/HyperHalo) for newer signed APK releases.
 */
object UpdateChecker {

    const val REPO_URL = "https://github.com/SednaMi/HyperHalo"
    private const val LATEST_RELEASE_API = "https://api.github.com/repos/SednaMi/HyperHalo/releases/latest"

    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build()

    private val json = Json { ignoreUnknownKeys = true }

    @Volatile
    private var cachedUpdate: UpdateInfo? = null

    suspend fun checkLatestRelease(
        currentVersion: String = BuildConfig.VERSION_NAME,
        forceRefresh: Boolean = false
    ): Result<UpdateInfo> = withContext(Dispatchers.IO) {
        if (!forceRefresh) {
            cachedUpdate?.let { return@withContext Result.success(it) }
        }
        runCatching {
            val request = Request.Builder()
                .url(LATEST_RELEASE_API)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "HyperHalo/$currentVersion")
                .build()

            client.newCall(request).execute().use { resp ->
                val rawBody = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    error("HTTP ${resp.code}")
                }
                val root = json.parseToJsonElement(rawBody).jsonObject
                val tagName = root["tag_name"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                require(tagName.isNotBlank()) { "未获取到最新版本号" }

                val htmlUrl = root["html_url"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    .ifBlank { "$REPO_URL/releases/latest" }
                val notes = root["body"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                val apkAssets = root["assets"]?.jsonArray
                    ?.mapNotNull { element ->
                        val asset = element.jsonObject
                        val name = asset["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        val url = asset["browser_download_url"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        if (name.endsWith(".apk", ignoreCase = true) && url.isNotBlank()) {
                            name to url
                        } else {
                            null
                        }
                    }.orEmpty()
                val apkUrl = apkAssets
                    .firstOrNull { (name, _) -> !name.contains("demo", ignoreCase = true) }
                    ?.second
                    ?: apkAssets.firstOrNull()?.second
                    ?: htmlUrl

                val cleanLatest = tagName.removePrefix("v").removePrefix("V")
                val info = UpdateInfo(
                    currentVersion = currentVersion.removePrefix("v").removePrefix("V"),
                    latestVersion = cleanLatest,
                    hasUpdate = isNewerVersion(tagName, currentVersion),
                    releaseNotes = notes,
                    releaseUrl = htmlUrl,
                    downloadUrl = apkUrl
                )
                cachedUpdate = info
                info
            }
        }
    }

    internal fun isNewerVersion(remoteTag: String, currentVersion: String): Boolean {
        val remoteParts = parseVersionParts(remoteTag)
        val currentParts = parseVersionParts(currentVersion)
        val maxLen = maxOf(remoteParts.size, currentParts.size)
        for (i in 0 until maxLen) {
            val r = remoteParts.getOrElse(i) { 0 }
            val c = currentParts.getOrElse(i) { 0 }
            if (r != c) return r > c
        }
        return false
    }

    private fun parseVersionParts(raw: String): List<Int> {
        val cleaned = raw.trim()
            .removePrefix("v")
            .removePrefix("V")
            .substringBefore('-')
        return cleaned.split('.')
            .mapNotNull { it.trim().toIntOrNull() }
    }
}
