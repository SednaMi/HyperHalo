package com.hyperhalo.core

import android.net.Uri
import com.hyperhalo.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import java.util.concurrent.TimeUnit

data class UpdateInfo(
    val currentVersion: String,
    val latestVersion: String,
    val hasUpdate: Boolean,
    val releaseNotes: String,
    val releaseUrl: String,
    val downloadUrl: String
)

internal class HttpStatusException(val code: Int) : IOException("HTTP $code")

/**
 * Checks GitHub Releases (SednaMi/HyperHalo) for newer signed APK releases.
 */
object UpdateChecker {

    const val REPO_URL = "https://github.com/SednaMi/HyperHalo"
    private const val LATEST_RELEASE_API = "https://api.github.com/repos/SednaMi/HyperHalo/releases/latest"
    private const val LATEST_RELEASE_WEB_URL = "$REPO_URL/releases/latest"
    private const val RELEASE_TAG_PATH_PREFIX = "/SednaMi/HyperHalo/releases/tag/"
    private const val MAX_RESPONSE_BYTES = 256L * 1024L
    private val ALLOWED_HOSTS = setOf(
        "github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com"
    )

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .callTimeout(12, TimeUnit.SECONDS)
            .build()
    }

    private val noRedirectClient: OkHttpClient by lazy {
        client.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    private fun sanitizeGitHubUrl(raw: String, fallback: String): String {
        val candidate = raw.trim()
        if (candidate.isEmpty()) return fallback
        val uri = runCatching { Uri.parse(candidate) }.getOrNull() ?: return fallback
        val scheme = uri.scheme?.lowercase().orEmpty()
        val host = uri.host?.lowercase().orEmpty()
        return if (scheme == "https" && (host in ALLOWED_HOSTS || host.endsWith(".githubusercontent.com"))) {
            candidate
        } else {
            fallback
        }
    }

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
        val result = checkLatestReleaseWithFetchers(
            currentVersion = currentVersion,
            fetchApiJson = {
                val request = Request.Builder()
                    .url(LATEST_RELEASE_API)
                    .header("Accept", "application/vnd.github+json")
                    .header("User-Agent", "HyperHalo/$currentVersion")
                    .build()
                executeCancellable(request)
            },
            fetchLatestRedirectLocation = {
                fetchLatestReleaseRedirectLocation(currentVersion)
            }
        )
        result.onSuccess { cachedUpdate = it }
        result
    }

    internal suspend fun checkLatestReleaseWithFetchers(
        currentVersion: String,
        fetchApiJson: suspend () -> String,
        fetchLatestRedirectLocation: suspend () -> String?
    ): Result<UpdateInfo> {
        return try {
            val rawBody = fetchApiJson()
            val root = json.parseToJsonElement(rawBody).jsonObject
            val tagName = root["tag_name"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            require(tagName.isNotBlank()) { "未获取到最新版本号" }

            val defaultReleaseUrl = "$REPO_URL/releases/latest"
            val htmlUrl = sanitizeGitHubUrl(
                root["html_url"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                defaultReleaseUrl
            )
            val notes = root["body"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            val apkAssets = root["assets"]?.jsonArray
                ?.mapNotNull { element ->
                    val asset = element.jsonObject
                    val name = asset["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val url = asset["browser_download_url"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    if (name.endsWith(".apk", ignoreCase = true) && url.isNotBlank()) {
                        name to sanitizeGitHubUrl(url, htmlUrl)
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
            Result.success(info)
        } catch (e: CancellationException) {
            throw e
        } catch (e: HttpStatusException) {
            if (e.code == 403 || e.code == 429) {
                try {
                    val location = fetchLatestRedirectLocation()
                    val tag = extractTagFromReleaseRedirect(location) ?: throw e
                    Result.success(buildFallbackUpdateInfo(currentVersion, tag))
                } catch (ce: CancellationException) {
                    throw ce
                } catch (fallbackError: Throwable) {
                    Result.failure(fallbackError)
                }
            } else {
                Result.failure(e)
            }
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    internal fun extractTagFromReleaseRedirect(location: String?): String? {
        val raw = location?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val withoutFragmentOrQuery = raw.substringBefore('#').substringBefore('?')
        val path = if (withoutFragmentOrQuery.startsWith("/")) {
            withoutFragmentOrQuery
        } else {
            val uri = runCatching { URI(withoutFragmentOrQuery) }.getOrNull() ?: return null
            val scheme = uri.scheme?.lowercase().orEmpty()
            val host = uri.host?.lowercase().orEmpty()
            if (scheme != "https" || host != "github.com") return null
            uri.rawPath.orEmpty()
        }
        if (!path.startsWith(RELEASE_TAG_PATH_PREFIX)) return null
        val encodedTag = path.removePrefix(RELEASE_TAG_PATH_PREFIX).trim()
        if (encodedTag.isEmpty() || encodedTag.contains('/')) return null
        val decoded = runCatching {
            URLDecoder.decode(encodedTag, Charsets.UTF_8.name())
        }.getOrNull()?.trim().orEmpty()
        return decoded.takeIf { it.isNotEmpty() && !it.contains('/') }
    }

    internal fun buildFallbackUpdateInfo(currentVersion: String, tagName: String): UpdateInfo {
        val trimmedTag = tagName.trim()
        val tagUrl = "$REPO_URL/releases/tag/$trimmedTag"
        return UpdateInfo(
            currentVersion = currentVersion.removePrefix("v").removePrefix("V"),
            latestVersion = trimmedTag.removePrefix("v").removePrefix("V"),
            hasUpdate = isNewerVersion(trimmedTag, currentVersion),
            releaseNotes = "",
            releaseUrl = tagUrl,
            downloadUrl = tagUrl
        )
    }

    private suspend fun fetchLatestReleaseRedirectLocation(currentVersion: String): String? {
        val request = Request.Builder()
            .url(LATEST_RELEASE_WEB_URL)
            .header("User-Agent", "HyperHalo/$currentVersion")
            .build()
        return suspendCancellableCoroutine { cont ->
            val call = noRedirectClient.newCall(request)
            cont.invokeOnCancellation { runCatching { call.cancel() } }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWith(Result.failure(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = runCatching {
                        response.use { resp ->
                            if (resp.code in 300..399) {
                                resp.header("Location")
                            } else {
                                throw HttpStatusException(resp.code)
                            }
                        }
                    }
                    if (cont.isActive) cont.resumeWith(result)
                }
            })
        }
    }

    private suspend fun executeCancellable(request: Request): String =
        suspendCancellableCoroutine { cont ->
            val call = client.newCall(request)
            cont.invokeOnCancellation { runCatching { call.cancel() } }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWith(Result.failure(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = runCatching {
                        response.use { resp ->
                            if (!resp.isSuccessful) throw HttpStatusException(resp.code)
                            val source = resp.body?.source() ?: error("empty response")
                            source.request(MAX_RESPONSE_BYTES)
                            val readLen = minOf(source.buffer.size, MAX_RESPONSE_BYTES)
                            source.buffer.readUtf8(readLen)
                        }
                    }
                    if (cont.isActive) cont.resumeWith(result)
                }
            })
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
        val remoteIsPre = remoteTag.contains('-')
        val currentIsPre = currentVersion.contains('-')
        return currentIsPre && !remoteIsPre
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
