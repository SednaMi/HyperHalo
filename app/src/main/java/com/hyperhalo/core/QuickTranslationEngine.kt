package com.hyperhalo.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume

/**
 * Lightweight, ephemeral quick-translation engine for foreign text snippets.
 * Never persists history to disk; keeps only a small in-memory LRU cache (max 64 entries).
 */
object QuickTranslationEngine {

    private const val MAX_CACHE_ENTRIES = 64
    private const val MAX_TEXT_LENGTH = 180
    private const val MAX_NON_EMPTY_LINES = 4
    private const val GOOGLE_AT_UA =
        "AndroidTranslate/5.3.0.RC02.130475354-53000263 5.1 phone TRANSLATE_OPM5_TEST_1"
    private const val MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 15; Xiaomi 18 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Mobile Safari/537.36"

    private val whitespaceRegex = Regex("""\s+""")
    private val emailRegex = Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}""")
    private val packageNameRegex = Regex("""^[a-z][a-z0-9_]*(\.[a-z][a-z0-9_]*)+$""")
    private val versionRegex = Regex("""^v?\d+(\.\d+)+$""", RegexOption.IGNORE_CASE)
    private val shortAcronymRegex = Regex("""^[A-Z0-9]{1,4}$""")
    private val camelCaseRegex = Regex("""^[a-z]+[A-Z][A-Za-z0-9]*$""")
    private val bilibiliBvRegex = Regex("""^BV[0-9A-Za-z]{10}$""")
    private val unixOrWinPathRegex = Regex("""^(?:/[\w.\-]+)+/?$|^[A-Za-z]:\\""")
    private val youdaoUlRegex = Regex(
        """<ul\s+id=["']translateResult["'][^>]*>(.*?)</ul>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )
    private val youdaoLiRegex = Regex(
        """<li[^>]*>(.*?)</li>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )
    private val htmlTagRegex = Regex("""<[^>]+>""")
    private val htmlEntityRegex = Regex(
        """&(?:#(\d+)|#x([0-9a-fA-F]+)|(amp|lt|gt|quot|apos|nbsp));""",
        RegexOption.IGNORE_CASE
    )
    private val youdaoBlockedMarkers = listOf(
        "请求过于频繁",
        "访问过于频繁",
        "翻译失败",
        "系统繁忙",
        "服务异常",
        "请输入要翻译的内容"
    )
    private val myMemoryErrorMarkers = listOf(
        "MYMEMORY WARNING",
        "PLEASE SELECT TWO DISTINCT LANGUAGES",
        "INVALID LANGUAGE PAIR",
        "QUERY LENGTH LIMIT EXCEEDED"
    )
    private val latinWordRegex = Regex("""\p{L}+""")
    private val frenchWords = setOf("bonjour", "merci", "avec", "pour", "dans", "vous", "nous", "mais", "très", "cette", "sont", "être", "avoir", "une", "les", "des")
    private val germanWords = setOf("hallo", "danke", "nicht", "und", "oder", "aber", "bitte", "ich", "wir", "sie", "der", "die", "das", "ein", "eine", "ist", "sind", "mit", "für", "auf")
    private val spanishWords = setOf("hola", "gracias", "buenos", "buenas", "para", "como", "está", "están", "pero", "porque", "también", "los", "las", "una", "unos", "muy", "con", "por")
    private val portugueseWords = setOf("olá", "obrigado", "obrigada", "você", "não", "muito", "para", "uma", "isso", "também", "estou", "com")
    private val italianWords = setOf("ciao", "grazie", "perché", "buongiorno", "sono", "questo", "questa", "degli", "della", "molto", "anche", "tutto")

    private val cacheLock = Any()
    private val memoryCache = object : LinkedHashMap<String, String>(MAX_CACHE_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean {
            return size > MAX_CACHE_ENTRIES
        }
    }

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(2500, TimeUnit.MILLISECONDS)
            .readTimeout(3500, TimeUnit.MILLISECONDS)
            .callTimeout(4500, TimeUnit.MILLISECONDS)
            .build()
    }

    private data class ScriptCounts(
        val han: Int,
        val kana: Int,
        val hangul: Int,
        val cyrillic: Int,
        val arabic: Int,
        val thai: Int,
        val latin: Int
    ) {
        fun preferredSourceLang(text: String): String = when {
            kana >= 2 -> "ja"
            hangul >= 2 -> "ko"
            cyrillic >= 2 -> "ru"
            arabic >= 2 -> "ar"
            thai >= 2 -> "th"
            else -> detectLatinSourceLang(text)
        }
    }

    internal fun detectSourceLang(text: String): String =
        countScripts(text).preferredSourceLang(text)

    private fun detectLatinSourceLang(text: String): String {
        if (text.any { it in "ăâđêôơưĂÂĐÊÔƠƯảạấầẩẫậắằẳẵặẻẽẹếềểễệỉĩịỏọốồổỗộớờởỡợủũụứừửữựỷỹỵ" }) {
            return "vi"
        }
        val lower = text.lowercase()
        val words = latinWordRegex.findAll(lower).map { it.value }.toList()
        var deScore = if (lower.any { it == 'ß' }) 3 else 0
        var esScore = if (lower.any { it == 'ñ' || it == '¿' || it == '¡' }) 3 else 0
        var ptScore = if (lower.any { it == 'ã' || it == 'õ' }) 3 else 0
        var frScore = if (lower.any { it == 'œ' || it == 'ê' || it == 'è' || it == 'à' }) 1 else 0
        var itScore = 0
        if (lower.any { it == 'ä' || it == 'ö' || it == 'ü' }) deScore += 1
        if (lower.any { it == 'ç' }) {
            frScore += 1
            ptScore += 1
        }
        for (w in words) {
            if (w in frenchWords) frScore += 2
            if (w in germanWords) deScore += 2
            if (w in spanishWords) esScore += 2
            if (w in portugueseWords) ptScore += 2
            if (w in italianWords) itScore += 2
        }
        val best = listOf("fr" to frScore, "de" to deScore, "es" to esScore, "pt" to ptScore, "it" to itScore)
            .maxByOrNull { it.second }
        return if (best != null && best.second >= 2) best.first else "en"
    }

    private fun countScripts(text: String): ScriptCounts {
        var han = 0
        var kana = 0
        var hangul = 0
        var cyrillic = 0
        var arabic = 0
        var thai = 0
        var latin = 0
        for (ch in text) {
            when (ch) {
                in '\u4E00'..'\u9FFF', in '\u3400'..'\u4DBF' -> han++
                in '\u3040'..'\u30FF' -> kana++
                in '\uAC00'..'\uD7AF' -> hangul++
                in '\u0400'..'\u04FF' -> cyrillic++
                in '\u0600'..'\u06FF' -> arabic++
                in '\u0E00'..'\u0E7F' -> thai++
                in 'A'..'Z', in 'a'..'z' -> latin++
            }
        }
        return ScriptCounts(han, kana, hangul, cyrillic, arabic, thai, latin)
    }

    fun shouldTranslate(
        rawText: String,
        customCleanRules: List<UrlCleanRule> = emptyList()
    ): Boolean {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return false
        val nonEmptyLines = trimmed.lines().count { it.isNotBlank() }
        if (nonEmptyLines > MAX_NON_EMPTY_LINES) return false
        val normalized = normalizeWhitespace(trimmed)
        if (normalized.length < 2 || normalized.length > MAX_TEXT_LENGTH) return false

        // Reject URLs, emails, paths, hex literals, pure digits/symbols
        if (normalized.startsWith("http://", ignoreCase = true) ||
            normalized.startsWith("https://", ignoreCase = true) ||
            normalized.startsWith("www.", ignoreCase = true) ||
            normalized.startsWith("0x", ignoreCase = true) ||
            UrlExtractor.resolveDirectUrl(trimmed, customCleanRules) != null
        ) {
            return false
        }
        if (emailRegex.matches(normalized) || unixOrWinPathRegex.containsMatchIn(normalized)) {
            return false
        }
        if (normalized.none { it.isLetter() }) return false

        // Reject single-token code identifiers / package names / versions / acronyms / BV IDs
        val isSingleToken = !normalized.any { it.isWhitespace() }
        if (isSingleToken) {
            if (normalized.contains('_') ||
                normalized.contains('/') ||
                normalized.contains('\\') ||
                normalized.contains("::") ||
                packageNameRegex.matches(normalized) ||
                versionRegex.matches(normalized) ||
                shortAcronymRegex.matches(normalized) ||
                camelCaseRegex.matches(normalized) ||
                bilibiliBvRegex.matches(normalized)
            ) {
                return false
            }
        }

        val counts = countScripts(normalized)
        if (counts.kana >= 2 || counts.hangul >= 2 || (counts.cyrillic + counts.arabic + counts.thai) >= 2) {
            return true
        }
        return counts.latin >= 3 && (counts.han == 0 || (counts.latin >= 6 && counts.han * 3 <= counts.latin))
    }

    suspend fun translateToZh(rawText: String): String? {
        val normalized = normalizeWhitespace(rawText.trim())
        if (normalized.isEmpty()) return null

        synchronized(cacheLock) {
            memoryCache[normalized]?.let { return it }
        }

        val raced = withContext(Dispatchers.IO) {
            val winner = CompletableDeferred<String?>()
            val remaining = AtomicInteger(2)
            val firstResult = coroutineScope {
                val youdaoJob = launch {
                    val res = try {
                        fetchYoudaoMobile(normalized)?.let { sanitizeResult(it, normalized) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        null
                    }
                    if (res != null) {
                        winner.complete(res)
                    } else if (remaining.decrementAndGet() == 0) {
                        winner.complete(null)
                    }
                }
                val googleJob = launch {
                    val res = try {
                        fetchGoogleAt(normalized)?.let { sanitizeResult(it, normalized) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        null
                    }
                    if (res != null) {
                        winner.complete(res)
                    } else if (remaining.decrementAndGet() == 0) {
                        winner.complete(null)
                    }
                }
                val first = winner.await()
                youdaoJob.cancel()
                googleJob.cancel()
                first
            }
            firstResult ?: try {
                val srcLang = detectSourceLang(normalized)
                fetchMyMemory(normalized, srcLang)?.let { sanitizeResult(it, normalized) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            }
        }

        if (raced != null) {
            synchronized(cacheLock) {
                memoryCache[normalized] = raced
            }
        }
        return raced
    }

    private const val MAX_RESPONSE_BYTES = 256L * 1024L

    private suspend fun executeCancellable(request: Request): String? =
        suspendCancellableCoroutine { cont ->
            val call = client.newCall(request)
            cont.invokeOnCancellation {
                runCatching { call.cancel() }
            }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resume(null)
                }

                override fun onResponse(call: Call, response: Response) {
                    val bodyText = try {
                        response.use { resp ->
                            if (!resp.isSuccessful) return@use null
                            val source = resp.body?.source() ?: return@use null
                            source.request(MAX_RESPONSE_BYTES)
                            val readLen = minOf(source.buffer.size, MAX_RESPONSE_BYTES)
                            source.buffer.readUtf8(readLen)
                        }
                    } catch (_: Throwable) {
                        null
                    }
                    if (cont.isActive) cont.resume(bodyText)
                }
            })
        }

    private suspend fun fetchYoudaoMobile(text: String): String? {
        val body = FormBody.Builder()
            .add("inputtext", text)
            .add("type", "AUTO")
            .build()
        val request = Request.Builder()
            .url("https://m.youdao.com/translate")
            .header("User-Agent", MOBILE_UA)
            .post(body)
            .build()
        val html = executeCancellable(request) ?: return null
        return parseYoudaoMobileHtml(html)
    }

    private suspend fun fetchGoogleAt(text: String): String? {
        val encoded = URLEncoder.encode(text, Charsets.UTF_8.name())
        val request = Request.Builder()
            .url("https://translate.googleapis.com/translate_a/single?client=at&sl=auto&tl=zh-CN&dt=t&q=$encoded")
            .header("User-Agent", GOOGLE_AT_UA)
            .get()
            .build()
        val body = executeCancellable(request) ?: return null
        return parseGoogleAtResponse(body)
    }

    private suspend fun fetchMyMemory(text: String, sourceLang: String): String? {
        val encoded = URLEncoder.encode(text, Charsets.UTF_8.name())
        val pair = URLEncoder.encode("$sourceLang|zh-CN", Charsets.UTF_8.name())
        val request = Request.Builder()
            .url("https://api.mymemory.translated.net/get?q=$encoded&langpair=$pair")
            .header("User-Agent", MOBILE_UA)
            .get()
            .build()
        val body = executeCancellable(request) ?: return null
        return parseMyMemoryResponse(body)
    }

    private val json = Json { ignoreUnknownKeys = true }

    internal fun parseGoogleAtResponse(body: String): String? {
        if (body.isBlank()) return null
        return runCatching {
            val root = json.parseToJsonElement(body) as? JsonArray ?: return null
            val segments = root.getOrNull(0) as? JsonArray ?: return null
            val sb = StringBuilder()
            for (elem in segments) {
                val seg = elem as? JsonArray ?: continue
                val piece = (seg.getOrNull(0) as? JsonPrimitive)?.contentOrNull.orEmpty()
                if (piece.isNotEmpty() && piece != "null") {
                    sb.append(piece)
                }
            }
            sb.toString().takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    internal fun parseYoudaoMobileHtml(html: String): String? {
        if (html.isBlank()) return null
        val ulBody = youdaoUlRegex.find(html)?.groupValues?.getOrNull(1) ?: return null
        val parts = youdaoLiRegex.findAll(ulBody)
            .map { m ->
                val stripped = htmlTagRegex.replace(m.groupValues[1], "")
                decodeHtmlEntities(stripped).trim()
            }
            .filter { it.isNotEmpty() }
            .toList()
        if (parts.isEmpty()) return null
        val joined = parts.joinToString("\n").trim()
        if (youdaoBlockedMarkers.any { joined.contains(it, ignoreCase = true) }) {
            return null
        }
        return joined
    }

    internal fun parseMyMemoryResponse(body: String): String? {
        if (body.isBlank()) return null
        return runCatching {
            val root = json.parseToJsonElement(body) as? JsonObject ?: return null
            val status = root["responseStatus"]?.jsonPrimitive?.intOrNull ?: 200
            if (status != 200) return null
            if (root["quotaFinished"]?.jsonPrimitive?.contentOrNull?.equals("true", ignoreCase = true) == true) {
                return null
            }
            val data = root["responseData"]?.jsonObject ?: return null
            val text = data["translatedText"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (text.isEmpty() || text.equals("null", ignoreCase = true)) return null
            if (myMemoryErrorMarkers.any { text.contains(it, ignoreCase = true) }) return null
            decodeHtmlEntities(text).takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    private fun sanitizeResult(raw: String, sourceNormalized: String): String? {
        val clean = normalizeWhitespace(raw.trim())
        if (clean.isEmpty()) return null
        if (clean.equals(sourceNormalized, ignoreCase = true)) return null
        return clean
    }

    private fun normalizeWhitespace(text: String): String =
        whitespaceRegex.replace(text, " ").trim()

    internal fun decodeHtmlEntities(input: String): String {
        if (!input.contains('&')) return input
        return htmlEntityRegex.replace(input) { m ->
            val dec = m.groupValues[1]
            if (dec.isNotEmpty()) {
                val code = dec.toIntOrNull()
                return@replace if (code != null && code in 1..0xFFFF) code.toChar().toString() else m.value
            }
            val hex = m.groupValues[2]
            if (hex.isNotEmpty()) {
                val code = hex.toIntOrNull(16)
                return@replace if (code != null && code in 1..0xFFFF) code.toChar().toString() else m.value
            }
            when (m.groupValues[3].lowercase()) {
                "amp" -> "&"
                "lt" -> "<"
                "gt" -> ">"
                "quot" -> "\""
                "apos" -> "'"
                "nbsp" -> " "
                else -> m.value
            }
        }
    }
}
