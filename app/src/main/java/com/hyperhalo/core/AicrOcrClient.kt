package com.hyperhalo.core

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.os.Parcel
import com.hyperhalo.HyperHaloApp
import com.hyperhalo.xposed.SystemServerHook
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Zero-APK-footprint OCR client backed by HyperOS built-in AICR service
 * (`com.xiaomi.aicr.access.AiCrCoreService`).
 *
 * v0.4.0 scope: invoked only when dragging an image into the bottom BigBang slot.
 * Probes direct Binder binding first and records rich diagnostic feedback so real-device
 * ADB testing can immediately verify whether AiCrCoreService permits direct bind or requires
 * system_server / HyperAI permission bridging.
 */
object AicrOcrClient {

    private const val TAG = "HyperHalo.AICR"
    const val AICR_PACKAGE = "com.xiaomi.aicr"
    const val AICR_SERVICE_CLASS = "com.xiaomi.aicr.access.AiCrCoreService"
    const val AICR_ACTION = "com.xiaomi.aicr.access.AICR_ENGINE"
    private const val CORE_DESCRIPTOR = "com.xiaomi.aicr.IAiCrCoreService"
    private const val CALLBACK_DESCRIPTOR = "com.xiaomi.aicr.ICoreServiceCallback"
    private const val VISION_DESCRIPTOR = "com.xiaomi.aicr.plugin.IVisionService"
    internal val OCR_PLUGIN_CANDIDATES = listOf(
        VISION_DESCRIPTOR,
        "OCR_Plugin",
        "VisionPlugIn",
        "ocr",
        "OCR"
    )
    private const val MAX_OCR_SIDE = 1600
    private const val BIND_TIMEOUT_MS = 3500L
    private const val SYSTEM_PROXY_TIMEOUT_MS = 6500L
    private const val OCR_TIMEOUT_MS = 10000L

    private val requestSeq = AtomicLong(0L)
    private val activeRequestId = AtomicLong(0L)

    enum class Status {
        OK,
        SERVICE_NOT_INSTALLED,
        PERMISSION_DENIED,
        BIND_FAILED,
        NO_TEXT,
        INVOKE_FAILED
    }

    data class OcrResult(
        val status: Status,
        val text: String = "",
        val diagnostic: String = ""
    )

    suspend fun recognizeImageFile(context: Context, imagePath: String): OcrResult =
        withContext(Dispatchers.IO) {
            val file = File(imagePath)
            if (!file.exists() || !file.isFile) {
                return@withContext OcrResult(Status.INVOKE_FAILED, diagnostic = "image file missing")
            }

            val installed = runCatching {
                context.packageManager.getPackageInfo(AICR_PACKAGE, 0)
                true
            }.getOrDefault(false)
            if (!installed) {
                DiagnosticLogger.w(TAG, "AICR package not installed: $AICR_PACKAGE")
                return@withContext OcrResult(
                    Status.SERVICE_NOT_INSTALLED,
                    diagnostic = "未检测到系统澎湃 AICR 服务 ($AICR_PACKAGE)"
                )
            }

            val requestId = requestSeq.incrementAndGet()
            if (!activeRequestId.compareAndSet(0L, requestId)) {
                return@withContext OcrResult(Status.BIND_FAILED, diagnostic = "正在识字中，请稍候…")
            }

            val bitmap = decodeScaledBitmap(file)
                ?: run {
                    activeRequestId.compareAndSet(requestId, 0L)
                    return@withContext OcrResult(Status.INVOKE_FAILED, diagnostic = "无法解码待识别图片")
                }

            // Reference count guards bitmap.recycle() so a timed-out/cancelled coroutine
            // can immediately release activeRequestId without recycling a Bitmap still used
            // by an abandoned blocking Binder worker thread.
            val bitmapRefs = AtomicInteger(1)
            fun releaseBitmapRef() {
                if (bitmapRefs.decrementAndGet() == 0 && !bitmap.isRecycled) {
                    runCatching { bitmap.recycle() }
                }
            }

            try {
                val appCtx = context.applicationContext ?: context
                // Strategy 1: ALWAYS try system_server (uid=1000) proxy first.
                // Do NOT gate on HyperHaloApp.isModuleActivated() because XposedServiceHelper
                // may not be bound yet when HyperHalo is started in background after reboot.
                val sysResult = runInterruptibleOcrStage(
                    label = "HyperHalo-OcrSys-$requestId",
                    timeoutMs = SYSTEM_PROXY_TIMEOUT_MS + 500L,
                    acquireRef = { bitmapRefs.incrementAndGet() },
                    releaseRef = { releaseBitmapRef() }
                ) {
                    recognizeViaSystemServer(appCtx, bitmap)
                }
                if (sysResult != null) {
                    return@withContext sysResult
                }
                // Strategy 2: Direct Binder fallback (only when system_server hook did not reply).
                runInterruptibleOcrStage(
                    label = "HyperHalo-OcrDirect-$requestId",
                    timeoutMs = OCR_TIMEOUT_MS,
                    acquireRef = { bitmapRefs.incrementAndGet() },
                    releaseRef = { releaseBitmapRef() }
                ) {
                    bindAndRecognize(appCtx, bitmap, file)
                } ?: OcrResult(Status.BIND_FAILED, diagnostic = "调用 AICR 识字超时")
            } finally {
                releaseBitmapRef()
                activeRequestId.compareAndSet(requestId, 0L)
            }
        }

    /**
     * Runs a blocking Binder OCR stage on a dedicated abandonable daemon thread so
     * [withTimeoutOrNull] and coroutine cancellation return promptly without leaving
     * [activeRequestId] stuck forever.
     */
    internal suspend fun <T> runInterruptibleOcrStage(
        label: String,
        timeoutMs: Long,
        acquireRef: () -> Unit = {},
        releaseRef: () -> Unit = {},
        block: () -> T
    ): T? {
        val deferred = CompletableDeferred<T>()
        acquireRef()
        val worker = Thread({
            try {
                deferred.complete(block())
            } catch (t: Throwable) {
                deferred.completeExceptionally(t)
            } finally {
                releaseRef()
            }
        }, label).apply {
            isDaemon = true
        }
        try {
            worker.start()
        } catch (t: Throwable) {
            releaseRef()
            throw t
        }
        return try {
            withTimeoutOrNull(timeoutMs) {
                deferred.await()
            }
        } finally {
            if (!deferred.isCompleted) {
                runCatching { worker.interrupt() }
            }
        }
    }

    private val sharedReplyThread: HandlerThread by lazy {
        HandlerThread("HyperHaloOcrReply").apply {
            isDaemon = true
            start()
        }
    }

    private fun recognizeViaSystemServer(context: Context, bitmap: Bitmap): OcrResult? {
        val jpegBytes = encodeJpegForBinder(bitmap) ?: return null
        val latch = CountDownLatch(1)
        val replyRef = AtomicReference<OcrResult?>(null)
        try {
            val handler = object : Handler(sharedReplyThread.looper) {
                override fun handleMessage(msg: Message) {
                    val data = msg.data
                    val ok = data.getBoolean("ok", msg.what == 1)
                    val text = data.getString("text").orEmpty().trim()
                    val diag = data.getString("diagnostic").orEmpty()
                    DiagnosticLogger.i(TAG, "system_server OCR reply: ok=$ok len=${text.length} diag=$diag")
                    replyRef.set(
                        when {
                            ok && text.isNotEmpty() -> OcrResult(Status.OK, text = text, diagnostic = diag)
                            ok -> OcrResult(Status.NO_TEXT, diagnostic = "未在图片中识别到文字")
                            else -> OcrResult(Status.INVOKE_FAILED, diagnostic = diag.ifBlank { "系统代理识字失败" })
                        }
                    )
                    latch.countDown()
                }
            }
            val intent = Intent(SystemServerHook.ACTION_SYSTEM_OCR).apply {
                setPackage(context.packageName)
                putExtra("messenger", Messenger(handler))
                putExtra("image_bytes", jpegBytes)
            }
            context.sendBroadcast(intent)
            val received = latch.await(SYSTEM_PROXY_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            return if (received) replyRef.get() else {
                DiagnosticLogger.w(TAG, "system_server OCR proxy timed out (reboot may be required to activate updated hook)")
                null
            }
        } catch (t: Throwable) {
            DiagnosticLogger.w(TAG, "system_server OCR proxy error: ${t.message}")
            return null
        }
    }

    private fun encodeJpegForBinder(bitmap: Bitmap): ByteArray? {
        val maxBinderBytes = 350 * 1024
        return runCatching {
            var current = bitmap
            var owned: Bitmap? = null
            try {
                var bytes = ByteArray(0)
                for (step in 0..3) {
                    var quality = 88
                    do {
                        val out = ByteArrayOutputStream()
                        current.compress(Bitmap.CompressFormat.JPEG, quality, out)
                        bytes = out.toByteArray()
                        quality -= 12
                    } while (bytes.size > maxBinderBytes && quality >= 40)
                    if (bytes.size <= maxBinderBytes || step == 3) break
                    val nextW = (current.width * 0.75f).roundToInt().coerceAtLeast(1)
                    val nextH = (current.height * 0.75f).roundToInt().coerceAtLeast(1)
                    val next = Bitmap.createScaledBitmap(current, nextW, nextH, true)
                    owned?.let { if (it !== next && !it.isRecycled) it.recycle() }
                    owned = if (next !== bitmap) next else null
                    current = next
                }
                bytes
            } finally {
                owned?.let { if (!it.isRecycled) it.recycle() }
            }
        }.getOrNull()
    }

    private fun bindAndRecognize(context: Context, bitmap: Bitmap, file: File): OcrResult {
        val latch = CountDownLatch(1)
        val binderRef = AtomicReference<IBinder?>(null)
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                binderRef.set(service)
                latch.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                binderRef.set(null)
            }

            override fun onBindingDied(name: ComponentName?) {
                latch.countDown()
            }

            override fun onNullBinding(name: ComponentName?) {
                latch.countDown()
            }
        }

        val intent = Intent(AICR_ACTION).apply {
            component = ComponentName(AICR_PACKAGE, AICR_SERVICE_CLASS)
        }

        val bound = try {
            context.bindService(intent, conn, Context.BIND_AUTO_CREATE)
        } catch (se: SecurityException) {
            DiagnosticLogger.w(
                TAG,
                "AiCrCoreService bind SecurityException (needs system_server proxy or signature permission)",
                se
            )
            return OcrResult(
                Status.PERMISSION_DENIED,
                diagnostic = "AiCrCoreService 拒绝直连绑定（需要系统权限或 system_server 代理）：${se.message}"
            )
        } catch (t: Throwable) {
            DiagnosticLogger.w(TAG, "AiCrCoreService bind error", t)
            return OcrResult(Status.BIND_FAILED, diagnostic = "绑定 AICR 服务失败：${t.message}")
        }

        if (!bound) {
            runCatching { context.unbindService(conn) }
            DiagnosticLogger.w(TAG, "bindService returned false for $AICR_SERVICE_CLASS")
            return OcrResult(
                Status.BIND_FAILED,
                diagnostic = "无法绑定 AiCrCoreService（服务未导出或被系统拦截）"
            )
        }

        try {
            val connected = latch.await(BIND_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            val binder = binderRef.get()
            if (!connected || binder == null) {
                DiagnosticLogger.w(TAG, "AiCrCoreService bind timeout/null (connected=$connected)")
                return OcrResult(
                    Status.BIND_FAILED,
                    diagnostic = "等待 AiCrCoreService 响应超时"
                )
            }

            val descriptor = runCatching { binder.interfaceDescriptor }.getOrNull().orEmpty()
            DiagnosticLogger.i(TAG, "Connected AiCrCoreService descriptor=$descriptor")
            if (descriptor.isBlank()) {
                DiagnosticLogger.w(TAG, "AiCrCoreService denied onTransact for non-system UID")
                return OcrResult(
                    Status.PERMISSION_DENIED,
                    diagnostic = "澎湃 AICR 拒绝直连，请重启手机以激活系统服务识字代理"
                )
            }

            val extracted = invokeAicrBinder(context, binder, descriptor, bitmap, file)
            if (extracted != null) {
                val cleaned = extracted.trim()
                if (cleaned.isNotEmpty()) {
                    DiagnosticLogger.i(TAG, "AICR OCR succeeded (len=${cleaned.length})")
                    return OcrResult(Status.OK, text = cleaned, diagnostic = "descriptor=$descriptor")
                }
                return OcrResult(Status.NO_TEXT, diagnostic = "未在图片中识别到文字")
            }

            return OcrResult(
                Status.INVOKE_FAILED,
                diagnostic = "已连接 AiCrCoreService ($descriptor)，但当前 ROM 接口签名需实机抓包适配"
            )
        } finally {
            runCatching { context.unbindService(conn) }
        }
    }

    /**
     * Invokes HyperOS 4 `com.xiaomi.aicr.IAiCrCoreService` -> `getPluginBinder(...)` ->
     * `com.xiaomi.aicr.plugin.IVisionService` (`setImage(Bitmap)` -> `doOCRRecognize(int)`),
     * loading AICR's AIDL stubs directly from `com.xiaomi.aicr`'s package ClassLoader
     * so HyperHalo stays zero-dependency and zero-APK-bloat.
     */
    private fun invokeAicrBinder(
        context: Context,
        binder: IBinder,
        descriptor: String,
        bitmap: Bitmap,
        file: File
    ): String? {
        val pkgCtx = runCatching {
            context.createPackageContext(
                AICR_PACKAGE,
                Context.CONTEXT_INCLUDE_CODE or Context.CONTEXT_IGNORE_SECURITY
            )
        }.onFailure { err ->
            DiagnosticLogger.w(TAG, "createPackageContext($AICR_PACKAGE) failed: ${err.message}")
        }.getOrNull() ?: return null

        val cl = pkgCtx.classLoader
        val coreStubName = if (descriptor.isNotBlank()) "$descriptor\$Stub" else "$CORE_DESCRIPTOR\$Stub"
        val coreProxy = runCatching {
            val stubClass = Class.forName(coreStubName, false, cl)
            stubClass.getDeclaredMethod("asInterface", IBinder::class.java).invoke(null, binder)
        }.onFailure { err ->
            DiagnosticLogger.w(TAG, "IAiCrCoreService.Stub.asInterface failed: ${err.message}")
        }.getOrNull() ?: return null

        val clientKey = "${context.packageName}:${android.os.Process.myPid()}"
        try {
            val callbackInterface = Class.forName(CALLBACK_DESCRIPTOR, false, cl)
            val callbackBinder = object : Binder() {
                override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                    if (code == INTERFACE_TRANSACTION) {
                        reply?.writeString(CALLBACK_DESCRIPTOR)
                        return true
                    }
                    return super.onTransact(code, data, reply, flags)
                }
            }
            val callbackProxy = Proxy.newProxyInstance(
                cl,
                arrayOf(callbackInterface)
            ) { _, method, _ ->
                when (method.name) {
                    "asBinder" -> callbackBinder
                    "toString" -> "HyperHaloAicrCallback"
                    "hashCode" -> System.identityHashCode(callbackBinder)
                    "equals" -> false
                    else -> null
                }
            }

            val isSupportMethod = runCatching {
                coreProxy.javaClass.getMethod("isSupport", String::class.java)
            }.getOrNull()
            val getPluginMethod = coreProxy.javaClass.getMethod(
                "getPluginBinder",
                callbackInterface,
                String::class.java,
                String::class.java,
                String::class.java,
                Bundle::class.java
            )

            var visionBinder: IBinder? = null
            var matchedPlugin: String? = null
            for (pluginName in OCR_PLUGIN_CANDIDATES) {
                val supported = runCatching {
                    isSupportMethod?.invoke(coreProxy, pluginName) as? Boolean
                }.getOrNull()
                val minVersions = if (pluginName == VISION_DESCRIPTOR) listOf("", "V2", "1.0.0") else listOf("1.0.0", "")
                var candidate: IBinder? = null
                var lastOutBundle = Bundle()
                for (minVer in minVersions) {
                    val outBundle = Bundle()
                    val probed = runCatching {
                        getPluginMethod.invoke(
                            coreProxy,
                            callbackProxy,
                            clientKey,
                            pluginName,
                            minVer,
                            outBundle
                        ) as? IBinder
                    }.onFailure { err ->
                        DiagnosticLogger.w(TAG, "getPluginBinder($pluginName,$minVer) error: ${err.cause?.message ?: err.message}")
                    }.getOrNull()
                    lastOutBundle = outBundle
                    if (probed != null) {
                        candidate = probed
                        break
                    }
                }
                DiagnosticLogger.i(
                    TAG,
                    "probe plugin=$pluginName supported=$supported binder=${candidate != null} out=$lastOutBundle"
                )
                if (candidate != null) {
                    visionBinder = candidate
                    matchedPlugin = pluginName
                    break
                }
            }

            if (visionBinder == null) {
                DiagnosticLogger.w(TAG, "No OCR plugin binder returned by AiCrCoreService")
                return null
            }

            val visionDesc = runCatching { visionBinder.interfaceDescriptor }.getOrNull().orEmpty()
            val visionStubName = if (visionDesc.isNotBlank()) "$visionDesc\$Stub" else "$VISION_DESCRIPTOR\$Stub"
            val visionProxy = Class.forName(visionStubName, false, cl)
                .getDeclaredMethod("asInterface", IBinder::class.java)
                .invoke(null, visionBinder) ?: return null

            val setImageMethod = visionProxy.javaClass.getMethod("setImage", Bitmap::class.java)
            val imageId = (setImageMethod.invoke(visionProxy, bitmap) as? Int) ?: 0
            val detectMethod = visionProxy.javaClass.getMethod("doOCRDetect", Int::class.javaPrimitiveType)
            val locations = detectMethod.invoke(visionProxy, imageId) as? Array<*>
            val ocrRes = if (!locations.isNullOrEmpty()) {
                val recognizeMethod = visionProxy.javaClass.getMethod("doOCRRecognize", Int::class.javaPrimitiveType)
                recognizeMethod.invoke(visionProxy, imageId)
            } else {
                null
            }
            val text = extractOcrResultText(ocrRes)
            DiagnosticLogger.i(
                TAG,
                "AICR $matchedPlugin setImage=$imageId locs=${locations?.size ?: 0} resultClass=${ocrRes?.javaClass?.name} len=${text?.length ?: 0}"
            )
            return text ?: ""
        } catch (t: Throwable) {
            DiagnosticLogger.w(TAG, "AICR plugin invocation failed: ${t.cause?.message ?: t.message}", t)
            return null
        } finally {
            runCatching {
                coreProxy.javaClass.getMethod("releaseConnect", String::class.java)
                    .invoke(coreProxy, clientKey)
            }
        }
    }

    private data class OcrLineRecord(
        val text: String,
        val top: Float?,
        val bottom: Float?,
        val paraGroup: Int
    )

    private val ocrListPrefixRegex = Regex("""^\s*(?:\d+[.、)）]|[（(]\d+[)）]|[•·●○▪■◆▶\-—*#])\s*""")

    private fun extractOcrLineBounds(lineObj: Any): Pair<Float, Float>? {
        val loc = runCatching { lineObj.javaClass.getField("location").get(lineObj) }.getOrNull() ?: return null
        val box = runCatching { loc.javaClass.getField("box").get(loc) as? FloatArray }.getOrNull()
        if (box != null && box.size >= 4) {
            val top = minOf(box[1], box[3])
            val bottom = maxOf(box[1], box[3])
            if (bottom > top) return top to bottom
        }
        val poly = runCatching { loc.javaClass.getField("poly").get(loc) as? FloatArray }.getOrNull()
        if (poly != null && poly.size >= 8) {
            val ys = listOf(poly[1], poly[3], poly[5], poly[7])
            val top = ys.minOrNull() ?: return null
            val bottom = ys.maxOrNull() ?: return null
            if (bottom > top) return top to bottom
        }
        return null
    }

    private fun formatOcrLineRecords(records: List<OcrLineRecord>): String {
        if (records.isEmpty()) return ""
        val sb = StringBuilder()
        var prev: OcrLineRecord? = null
        for (curr in records) {
            val text = curr.text.trim()
            if (text.isEmpty()) continue
            if (prev != null) {
                val isNewParagraph = shouldBreakOcrParagraph(prev, curr)
                if (isNewParagraph) {
                    sb.append('\n')
                } else if (needsOcrInlineSpace(prev.text, text)) {
                    sb.append(' ')
                }
            }
            sb.append(text)
            prev = curr.copy(text = text)
        }
        return sb.toString()
    }

    private fun shouldBreakOcrParagraph(prev: OcrLineRecord, curr: OcrLineRecord): Boolean {
        if (ocrListPrefixRegex.containsMatchIn(curr.text)) return true
        if (prev.paraGroup >= 0 && curr.paraGroup == prev.paraGroup) return false
        if (prev.top != null && prev.bottom != null && curr.top != null && curr.bottom != null) {
            val prevH = (prev.bottom - prev.top).coerceAtLeast(1f)
            val currH = (curr.bottom - curr.top).coerceAtLeast(1f)
            val avgH = (prevH + currH) * 0.5f
            val vGap = curr.top - prev.bottom
            if (vGap > avgH * 1.05f) return true
            val sizeRatio = maxOf(prevH, currH) / minOf(prevH, currH)
            if (sizeRatio > 1.55f) return true
        }
        val lastChar = prev.text.lastOrNull() ?: return false
        return lastChar in "。！？!?；;：:"
    }

    private fun needsOcrInlineSpace(left: String, right: String): Boolean {
        val l = left.lastOrNull() ?: return false
        val r = right.firstOrNull() ?: return false
        val lAscii = l in 'A'..'Z' || l in 'a'..'z' || l in '0'..'9' || l in ",.;:!?)]}"
        val rAscii = r in 'A'..'Z' || r in 'a'..'z' || r in '0'..'9'
        return lAscii && rAscii
    }

    private fun extractOcrResultText(result: Any?): String? {
        if (result == null) return null
        if (result is CharSequence) return result.toString()

        // Prefer structured paragraphs + lines so visual line wraps inside a continuous sentence
        // don't turn into hard paragraph breaks in BigBang.
        val records = mutableListOf<OcrLineRecord>()
        val paragraphs = runCatching {
            result.javaClass.getField("paragraphs").get(result) as? Array<*>
        }.getOrNull()
        if (!paragraphs.isNullOrEmpty()) {
            paragraphs.forEachIndexed { pIdx, p ->
                if (p == null) return@forEachIndexed
                val pLines = runCatching { p.javaClass.getField("lines").get(p) as? Array<*> }.getOrNull()
                if (!pLines.isNullOrEmpty()) {
                    for (line in pLines) {
                        if (line == null) continue
                        val lt = runCatching { line.javaClass.getField("line_text").get(line) as? String }
                            .getOrNull()?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                        val bounds = extractOcrLineBounds(line)
                        records += OcrLineRecord(lt, bounds?.first, bounds?.second, pIdx)
                    }
                } else {
                    val pText = runCatching { p.javaClass.getField("paragraph_text").get(p) as? String }
                        .getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
                    if (pText != null) {
                        pText.lines().map { it.trim() }.filter { it.isNotEmpty() }.forEach { lt ->
                            records += OcrLineRecord(lt, null, null, pIdx)
                        }
                    }
                }
            }
            if (records.isNotEmpty()) {
                return formatOcrLineRecords(records)
            }
        }

        val lines = runCatching {
            result.javaClass.getField("lines").get(result) as? Array<*>
        }.getOrNull()
        if (!lines.isNullOrEmpty()) {
            for (line in lines) {
                if (line == null) continue
                val lt = runCatching { line.javaClass.getField("line_text").get(line) as? String }
                    .getOrNull()?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                val bounds = extractOcrLineBounds(line)
                records += OcrLineRecord(lt, bounds?.first, bounds?.second, -1)
            }
            if (records.isNotEmpty()) {
                return formatOcrLineRecords(records)
            }
        }

        val totalText = runCatching {
            result.javaClass.getField("total_text").get(result) as? String
        }.getOrNull()
        if (!totalText.isNullOrBlank()) {
            val fallbackRecords = totalText.lines()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .map { OcrLineRecord(it, null, null, -1) }
            return formatOcrLineRecords(fallbackRecords)
        }

        for (getter in listOf("getText", "getContent", "getResult", "getOcrText")) {
            val v = runCatching { result.javaClass.getMethod(getter).invoke(result) as? CharSequence }
                .getOrNull()
            if (!v.isNullOrBlank()) return v.toString()
        }
        return null
    }

    private fun decodeScaledBitmap(file: File): Bitmap? {
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            val maxDim = max(bounds.outWidth, bounds.outHeight)
            if (maxDim <= 0) return null
            var sample = 1
            while (maxDim / (sample * 2) >= MAX_OCR_SIDE) {
                sample *= 2
            }
            val raw = BitmapFactory.decodeFile(
                file.absolutePath,
                BitmapFactory.Options().apply { inSampleSize = sample }
            ) ?: return null
            val curMax = max(raw.width, raw.height)
            if (curMax > MAX_OCR_SIDE) {
                try {
                    val ratio = MAX_OCR_SIDE.toFloat() / curMax.toFloat()
                    val scaled = Bitmap.createScaledBitmap(
                        raw,
                        (raw.width * ratio).roundToInt().coerceAtLeast(1),
                        (raw.height * ratio).roundToInt().coerceAtLeast(1),
                        true
                    )
                    if (scaled !== raw && !raw.isRecycled) raw.recycle()
                    scaled
                } catch (t: Throwable) {
                    if (!raw.isRecycled) raw.recycle()
                    throw t
                }
            } else {
                raw
            }
        }.getOrNull()
    }
}
