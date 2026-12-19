package com.hyperhalo.xposed

import android.app.ActivityOptions
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.hardware.HardwareBuffer
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Parcel
import android.os.SystemClock
import android.view.MotionEvent
import android.widget.Toast
import com.hyperhalo.BuildConfig
import com.hyperhalo.core.BackdropContrastResolver
import com.hyperhalo.core.HyperFreeformLauncher
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt
import org.json.JSONArray
import org.json.JSONObject

/**
 * Hooks inside system_server ("system"):
 * 1. Enforces WINDOWING_MODE_FREEFORM (5) for HyperHalo Intents & relays across both hops
 *    of Gemini (bard -> googlequicksearchbox deeplink -> robin MainActivity), including existing Tasks.
 * 2. Allows background activity starts initiated by com.hyperhalo (and Gemini relay).
 * 3. Exempts com.hyperhalo from AppsFilter package visibility filtering.
 * 4. Bridges global pointer events + InputMonitor.pilferPointers() during an active drag session
 *    so the underlying app stops scrolling immediately while one-finger dragging continues.
 */
object SystemServerHook {

    private const val TAG = "HyperHalo.SystemServer"
    private const val HYPER_HALO_PKG = "io.github.sednami.hyperhalo"
    private const val BARD_PKG = "com.google.android.apps.bard"
    private const val GOOGLE_APP_PKG = "com.google.android.googlequicksearchbox"
    private const val WINDOWING_MODE_FREEFORM = 5

    const val ACTION_POINTER_SESSION = "com.hyperhalo.INTERNAL_POINTER_SESSION"
    const val ACTION_SYSTEM_TOAST = "com.hyperhalo.INTERNAL_SYSTEM_TOAST"
    const val ACTION_SYSTEM_CLIPBOARD = "com.hyperhalo.INTERNAL_SYSTEM_CLIPBOARD"
    const val ACTION_SYSTEM_OCR = "com.hyperhalo.INTERNAL_SYSTEM_OCR"
    const val ACTION_SYSTEM_LUMA_MAP = "com.hyperhalo.INTERNAL_SYSTEM_LUMA_MAP"

    private val ocrExecutor = Executors.newSingleThreadExecutor()
    private val lumaExecutor = Executors.newSingleThreadExecutor()

    @Volatile
    private var pendingGeminiFreeformUntilMs: Long = 0L

    private val activePointerMessengerRef = AtomicReference<Messenger?>(null)

    @Volatile
    private var systemClassLoader: ClassLoader? = null

    @Volatile
    private var xposedRef: XposedInterface? = null

    @Volatile
    private var wmsContext: Context? = null

    @Volatile
    private var lastMoveDispatchMs: Long = 0L

    @Volatile
    private var lastMoveEventTime: Long = -1L

    @Volatile
    private var lastMiuiEventUptimeMs: Long = 0L

    @Volatile
    private var lastMiuiMoveEventTimeMs: Long = 0L

    @Volatile
    private var hasObservedInputEvent: Boolean = false

    @Volatile
    private var isFingerDown: Boolean = false

    @Volatile
    private var cachedHyperHaloUid: Int = -1

    @Volatile
    private var lastHyperHaloUidLookupMs: Long = 0L

    @Volatile
    private var allowedMiuiDispatcher: Any? = null

    @Volatile
    private var ignoredMiuiDispatcher: Any? = null

    @Volatile
    private var allowedPedDispatcher: Any? = null

    @Volatile
    private var ignoredPedDispatcher: Any? = null

    private sealed interface PkgExtractor {
        data class GetPackageName(val method: Method) : PkgExtractor
        data class NameField(val field: Field) : PkgExtractor
        data class PkgField(val field: Field, val getter: Method) : PkgExtractor
        data object None : PkgExtractor
    }

    private const val PKG_EXTRACTOR_CACHE_MAX = 256
    private val pkgExtractorCache = ConcurrentHashMap<Class<*>, PkgExtractor>()

    private val ignoredDispatchers: MutableMap<Any, Boolean> =
        Collections.synchronizedMap(WeakHashMap())

    fun install(xposed: XposedInterface, classLoader: ClassLoader) {
        xposedRef = xposed
        systemClassLoader = classLoader
        hookActivityStarter(xposed, classLoader)
        hookTaskMoveToFront(xposed, classLoader)
        hookBackgroundActivityStart(xposed, classLoader)
        hookAppsFilter(xposed, classLoader)
        hookPointerSessionBridge(xposed, classLoader)
        hookPassWindowBlurWhitelist(xposed, classLoader)
    }

    private fun hookPassWindowBlurWhitelist(xposed: XposedInterface, classLoader: ClassLoader) {
        runCatching {
            val serviceClass = XposedReflect.findClass(
                "com.android.server.cameracovered.MiuiCameraCoveredManagerService",
                classLoader
            )
            XposedReflect.hookAllMethods(xposed, serviceClass, "getPassWindowBlurFilterData") { chain ->
                val raw = chain.proceed() as? String
                runCatching { injectPassWindowBlurPackage(raw, HYPER_HALO_PKG) }
                    .getOrDefault(raw)
            }
            XposedReflect.logInfo(xposed, TAG, "MiuiCameraCoveredManagerService PassWindowBlur whitelist hook installed")
        }.onFailure {
            XposedReflect.logWarn(xposed, TAG, "PassWindowBlur whitelist hook failed: ${it.message}")
        }
    }

    internal fun injectPassWindowBlurPackage(rawJson: String?, packageName: String): String {
        val allMaterials = listOf("pass_blur", "blur_blend", "gradient_blur", "glass", "glass_bloom")
        val root = if (rawJson.isNullOrBlank()) {
            JSONObject()
        } else {
            runCatching { JSONObject(rawJson) }.getOrElse { JSONObject() }
        }
        val existing = root.opt("package_name")
        when (existing) {
            is JSONObject -> {
                existing.put(packageName, JSONArray(allMaterials))
            }
            is JSONArray -> {
                var present = false
                for (i in 0 until existing.length()) {
                    if (existing.optString(i) == packageName) {
                        present = true
                        break
                    }
                }
                if (!present) {
                    existing.put(packageName)
                }
            }
            else -> {
                root.put(
                    "package_name",
                    JSONObject().put(packageName, JSONArray(allMaterials))
                )
            }
        }
        return root.toString()
    }

    private fun hookActivityStarter(xposed: XposedInterface, classLoader: ClassLoader) {
        runCatching {
            val starterClass = XposedReflect.findClass(
                "com.android.server.wm.ActivityStarter",
                classLoader
            )
            val safeOptionsClass = runCatching {
                XposedReflect.findClass(
                    "com.android.server.wm.SafeActivityOptions",
                    classLoader
                )
            }.getOrNull()

            XposedReflect.hookAllMethods(xposed, starterClass, "executeRequest") { chain ->
                try {
                    val request = chain.args.firstOrNull() ?: return@hookAllMethods chain.proceed()
                    val callingPkg = runCatching {
                        XposedReflect.getObjectField(request, "callingPackage") as? String
                    }.getOrNull()
                    val nowUptime = SystemClock.uptimeMillis()
                    val relayWindowActive = nowUptime <= pendingGeminiFreeformUntilMs
                    if (!relayWindowActive && callingPkg != null && callingPkg != HYPER_HALO_PKG) {
                        return@hookAllMethods chain.proceed()
                    }

                    val intent = runCatching {
                        XposedReflect.getObjectField(request, "intent") as? Intent
                    }.getOrNull() ?: runCatching {
                        XposedReflect.getObjectField(request, "mIntent") as? Intent
                    }.getOrNull() ?: return@hookAllMethods chain.proceed()

                    val targetPkg = intent.`package` ?: intent.component?.packageName

                    val isDirectFreeform = if (callingPkg == HYPER_HALO_PKG || callingPkg == null) {
                        runCatching {
                            intent.getBooleanExtra(HyperFreeformLauncher.EXTRA_HYPER_HALO_FREEFORM, false)
                        }.getOrDefault(false)
                    } else {
                        false
                    }
                    if (isDirectFreeform) {
                        runCatching { intent.removeExtra(HyperFreeformLauncher.EXTRA_HYPER_HALO_FREEFORM) }
                        if (targetPkg == BARD_PKG || targetPkg == GOOGLE_APP_PKG) {
                            pendingGeminiFreeformUntilMs = nowUptime + 5000L
                        }
                    }

                    val isGeminiHop1 = !isDirectFreeform && relayWindowActive &&
                        targetPkg == GOOGLE_APP_PKG && callingPkg == BARD_PKG
                    val isGeminiHop2 = !isDirectFreeform && relayWindowActive &&
                        targetPkg == GOOGLE_APP_PKG && callingPkg == GOOGLE_APP_PKG

                    if (isGeminiHop1) {
                        runCatching {
                            XposedReflect.setBooleanField(request, "allowBackgroundActivityStart", true)
                        }
                        if (BuildConfig.DEBUG) {
                            XposedReflect.logInfo(
                                xposed,
                                TAG,
                                "preserved Gemini hop1 caller identity to ${intent.component?.shortClassName ?: GOOGLE_APP_PKG}"
                            )
                        }
                        return@hookAllMethods chain.proceed()
                    }

                    if (!isDirectFreeform && !isGeminiHop2) {
                        return@hookAllMethods chain.proceed()
                    }

                    val safeOptions = runCatching {
                        XposedReflect.getObjectField(request, "activityOptions")
                    }.getOrNull()

                    val existingOptions = if (safeOptions != null) {
                        runCatching {
                            XposedReflect.callMethod(safeOptions, "getOriginalOptions") as? ActivityOptions
                        }.getOrNull()
                    } else {
                        null
                    }

                    val options = if (isGeminiHop2) {
                        createMiuiFreeformOptions(GOOGLE_APP_PKG)
                            ?: (existingOptions ?: ActivityOptions.makeBasic())
                    } else {
                        existingOptions ?: ActivityOptions.makeBasic()
                    }
                    applyFreeformToOptions(options)

                    if ((existingOptions == null || isGeminiHop2) && safeOptionsClass != null) {
                        val callingPid = runCatching {
                            XposedReflect.getIntField(request, "callingPid")
                        }.getOrElse { Binder.getCallingPid() }
                        val callingUid = runCatching {
                            XposedReflect.getIntField(request, "callingUid")
                        }.getOrElse { Binder.getCallingUid() }

                        val newSafeOptions = runCatching {
                            XposedReflect.newInstance(safeOptionsClass, options, callingPid, callingUid)
                        }.recoverCatching {
                            XposedReflect.callStaticMethod(
                                safeOptionsClass,
                                "fromBundle",
                                options.toBundle(),
                                callingPid,
                                callingUid
                            )
                        }.recoverCatching {
                            XposedReflect.newInstance(safeOptionsClass, options)
                        }.getOrNull()

                        if (newSafeOptions != null) {
                            runCatching {
                                XposedReflect.setObjectField(request, "activityOptions", newSafeOptions)
                            }.onFailure {
                                XposedReflect.logWarn(xposed, TAG, "failed to write back SafeActivityOptions: ${it.message}")
                            }
                        }
                    }

                    if (BuildConfig.DEBUG) {
                        if (isGeminiHop2) {
                            XposedReflect.logInfo(
                                xposed,
                                TAG,
                                "relayed Gemini hop2 freeform to ${intent.component?.shortClassName ?: GOOGLE_APP_PKG}"
                            )
                        } else {
                            XposedReflect.logInfo(
                                xposed,
                                TAG,
                                "upgraded intent to freeform (pkg=$targetPkg, action=${intent.action})"
                            )
                        }
                    }

                    runCatching {
                        XposedReflect.setBooleanField(request, "allowPendingRemoteAnimationRegistryLookup", true)
                    }
                    runCatching {
                        XposedReflect.setBooleanField(request, "allowBackgroundActivityStart", true)
                    }
                } catch (t: Throwable) {
                    XposedReflect.logWarn(xposed, TAG, "executeRequest error: ${t.message}")
                }
                chain.proceed()
            }
            XposedReflect.logInfo(xposed, TAG, "ActivityStarter freeform hook installed")
        }.onFailure {
            XposedReflect.logWarn(xposed, TAG, "ActivityStarter hook failed: ${it.message}")
        }
    }

    private fun hookTaskMoveToFront(xposed: XposedInterface, classLoader: ClassLoader) {
        runCatching {
            val taskClass = XposedReflect.findClass("com.android.server.wm.Task", classLoader)
            XposedReflect.hookAllMethods(xposed, taskClass, "moveTaskToFront") { chain ->
                try {
                    if (SystemClock.uptimeMillis() <= pendingGeminiFreeformUntilMs) {
                        val task = chain.thisObject
                        val pkg = task?.let { extractTaskPackage(it) }
                        if (pkg == GOOGLE_APP_PKG) {
                            val currentMode = runCatching {
                                XposedReflect.callMethod(task, "getWindowingMode") as? Int
                            }.getOrNull()
                            if (currentMode != null && currentMode != WINDOWING_MODE_FREEFORM) {
                                runCatching {
                                    XposedReflect.callMethod(task, "setWindowingMode", WINDOWING_MODE_FREEFORM)
                                    XposedReflect.callMethod(task, "setBounds", computeDefaultFreeformBounds())
                                    if (BuildConfig.DEBUG) {
                                        XposedReflect.logInfo(xposed, TAG, "forced existing Gemini Task to freeform")
                                    }
                                }
                            }
                        }
                    }
                } catch (t: Throwable) {
                    XposedReflect.logWarn(xposed, TAG, "moveTaskToFront error: ${t.message}")
                }
                chain.proceed()
            }
            XposedReflect.logInfo(xposed, TAG, "Task.moveTaskToFront Gemini hook installed")
        }.onFailure {
            XposedReflect.logWarn(xposed, TAG, "Task.moveTaskToFront hook skipped (${it.message})")
        }
    }

    private fun extractTaskPackage(task: Any): String? {
        runCatching {
            val realAct = XposedReflect.getObjectField(task, "realActivity") as? ComponentName
            if (realAct != null) return realAct.packageName
        }
        runCatching {
            val origAct = XposedReflect.getObjectField(task, "origActivity") as? ComponentName
            if (origAct != null) return origAct.packageName
        }
        runCatching {
            val baseIntent = XposedReflect.getObjectField(task, "intent") as? Intent
            val pkg = baseIntent?.`package` ?: baseIntent?.component?.packageName
            if (!pkg.isNullOrBlank()) return pkg
        }
        return null
    }

    private fun computeDefaultFreeformBounds(): Rect {
        val dm = wmsContext?.resources?.displayMetrics
        if (dm != null && dm.widthPixels > 0 && dm.heightPixels > 0) {
            val w = (dm.widthPixels * 0.78f).roundToInt()
            val h = (dm.heightPixels * 0.56f).roundToInt()
            val left = (dm.widthPixels - w) / 2
            val top = (dm.heightPixels * 0.14f).roundToInt()
            return Rect(left, top, left + w, top + h)
        }
        return Rect(120, 260, 960, 1520)
    }

    private fun createMiuiFreeformOptions(targetPkg: String): ActivityOptions? {
        val ctx = wmsContext ?: return null
        return runCatching {
            val clazz = runCatching {
                Class.forName("android.util.MiuiMultiWindowUtils")
            }.getOrElse {
                Class.forName("android.util.MiuiMultiWindowUtils", false, systemClassLoader)
            }
            runCatching {
                clazz.getMethod(
                    "getActivityOptions",
                    Context::class.java,
                    String::class.java,
                    Boolean::class.javaPrimitiveType
                ).invoke(null, ctx, targetPkg, true) as? ActivityOptions
            }.getOrNull() ?: runCatching {
                clazz.getMethod(
                    "getActivityOptions",
                    Context::class.java,
                    String::class.java,
                    Boolean::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType
                ).invoke(null, ctx, targetPkg, true, false) as? ActivityOptions
            }.getOrNull() ?: runCatching {
                clazz.getMethod(
                    "getActivityOptions",
                    Context::class.java,
                    String::class.java
                ).invoke(null, ctx, targetPkg) as? ActivityOptions
            }.getOrNull()
        }.getOrNull()
    }

    private fun applyFreeformToOptions(options: ActivityOptions) {
        runCatching {
            val setMode = ActivityOptions::class.java.getMethod(
                "setLaunchWindowingMode",
                Int::class.javaPrimitiveType
            )
            setMode.invoke(options, WINDOWING_MODE_FREEFORM)
        }
        runCatching {
            if (options.launchBounds == null) {
                options.launchBounds = computeDefaultFreeformBounds()
            }
        }
    }

    private fun hookBackgroundActivityStart(xposed: XposedInterface, classLoader: ClassLoader) {
        val balClass = runCatching {
            XposedReflect.findClass(
                "com.android.server.wm.BackgroundActivityStartController",
                classLoader
            )
        }.onFailure {
            XposedReflect.logWarn(xposed, TAG, "BAL class not found (${it.message})")
        }.getOrNull() ?: return

        val abortHooked = runCatching {
            XposedReflect.hookAllMethods(xposed, balClass, "shouldAbortBackgroundActivityStart") { chain ->
                try {
                    if (argsMentionHyperHaloOrGeminiRelay(chain.args)) {
                        return@hookAllMethods false
                    }
                } catch (t: Throwable) {
                    XposedReflect.logWarn(xposed, TAG, "BAL shouldAbort error: ${t.message}")
                }
                chain.proceed()
            }
            true
        }.getOrDefault(false)

        val checkHooked = runCatching {
            XposedReflect.hookAllMethods(xposed, balClass, "checkBackgroundActivityStart") { chain ->
                try {
                    if (!argsMentionHyperHaloOrGeminiRelay(chain.args)) {
                        return@hookAllMethods chain.proceed()
                    }
                    val method = chain.executable as? Method ?: return@hookAllMethods chain.proceed()
                    val returnType = method.returnType
                    when {
                        returnType == Int::class.javaPrimitiveType || returnType == Int::class.javaObjectType -> {
                            return@hookAllMethods 2
                        }

                        returnType.name.endsWith("BalVerdict") -> {
                            val verdict = listOf("ALLOW_PRIVILEGED", "ALLOW_BY_DEFAULT", "ALLOW_BY_OPT_IN")
                                .firstNotNullOfOrNull { fieldName ->
                                    runCatching {
                                        XposedReflect.getStaticObjectField(returnType, fieldName)
                                    }.getOrNull()
                                } ?: returnType.fields.firstOrNull { field ->
                                Modifier.isStatic(field.modifiers) &&
                                    field.type == returnType &&
                                    field.name.startsWith("ALLOW_")
                            }?.let { field ->
                                runCatching { field.get(null) }.getOrNull()
                            } ?: returnType.enumConstants?.firstOrNull { constant ->
                                constant.toString().startsWith("ALLOW_")
                            }
                            if (verdict != null) {
                                return@hookAllMethods verdict
                            }
                        }
                    }
                } catch (t: Throwable) {
                    XposedReflect.logWarn(xposed, TAG, "BAL check error: ${t.message}")
                }
                chain.proceed()
            }
            true
        }.getOrDefault(false)

        if (abortHooked || checkHooked) {
            XposedReflect.logInfo(
                xposed,
                TAG,
                "BackgroundActivityStartController hook installed (abort=$abortHooked, check=$checkHooked)"
            )
        } else {
            XposedReflect.logWarn(xposed, TAG, "BAL hook skipped: no target methods matched")
        }
    }

    private fun hookAppsFilter(xposed: XposedInterface, classLoader: ClassLoader) {
        val candidates = listOf(
            "com.android.server.pm.AppsFilterSnapshotImpl",
            "com.android.server.pm.AppsFilterImpl",
            "com.android.server.pm.AppsFilterBase"
        )
        var hookedAny = false
        for (className in candidates) {
            val clazz = runCatching {
                XposedReflect.findClass(className, classLoader)
            }.getOrNull() ?: continue

            runCatching {
                XposedReflect.hookAllMethods(xposed, clazz, "shouldFilterApplication") { chain ->
                    val res = chain.proceed()
                    try {
                        if (res == true && argsTargetHyperHaloPackage(chain.args)) {
                            return@hookAllMethods false
                        }
                    } catch (_: Throwable) {
                    }
                    res
                }
                hookedAny = true
                XposedReflect.logInfo(xposed, TAG, "$className.shouldFilterApplication visibility hook installed")
            }

            runCatching {
                XposedReflect.hookAllMethods(xposed, clazz, "shouldFilterApplicationUid") { chain ->
                    val res = chain.proceed()
                    try {
                        if (res == true && argsTargetHyperHaloPackage(chain.args)) {
                            return@hookAllMethods false
                        }
                    } catch (_: Throwable) {
                    }
                    res
                }
                hookedAny = true
                XposedReflect.logInfo(xposed, TAG, "$className.shouldFilterApplicationUid visibility hook installed")
            }
        }
        if (!hookedAny) {
            XposedReflect.logWarn(xposed, TAG, "AppsFilter visibility hook not installed on any candidate class")
        }
    }

    private fun hookPointerSessionBridge(xposed: XposedInterface, classLoader: ClassLoader) {
        runCatching {
            val wmsClass = XposedReflect.findClass(
                "com.android.server.wm.WindowManagerService",
                classLoader
            )
            XposedReflect.hookAllMethods(xposed, wmsClass, "systemReady") { chain ->
                val res = chain.proceed()
                try {
                    val wms = chain.thisObject
                    if (wms != null) {
                        wmsContext = runCatching {
                            XposedReflect.getObjectField(wms, "mContext") as? Context
                        }.getOrNull()
                    }
                } catch (_: Throwable) {
                }
                res
            }
        }.onFailure {
            XposedReflect.logWarn(xposed, TAG, "WMS context hook skipped (${it.message})")
        }

        hookMiuiGestureDispatcher(xposed, classLoader)

        runCatching {
            val amsClass = XposedReflect.findClass(
                "com.android.server.am.ActivityManagerService",
                classLoader
            )
            var hookedAnyBroadcast = false
            for (method in amsClass.declaredMethods) {
                if (method.name != "broadcastIntentWithFeature" || Modifier.isAbstract(method.modifiers)) continue
                val intentArgIdx = method.parameterTypes.indexOfFirst { it == Intent::class.java }
                if (intentArgIdx < 0) continue
                xposed.hook(method).intercept { chain ->
                    try {
                        val intent = chain.getArg(intentArgIdx) as? Intent
                            ?: return@intercept chain.proceed()
                        val action = intent.action
                        if (action != ACTION_SYSTEM_TOAST &&
                            action != ACTION_POINTER_SESSION &&
                            action != ACTION_SYSTEM_CLIPBOARD &&
                            action != ACTION_SYSTEM_OCR &&
                            action != ACTION_SYSTEM_LUMA_MAP
                        ) {
                            return@intercept chain.proceed()
                        }

                        val callerAllowed = intent.`package` == HYPER_HALO_PKG ||
                            isCallingUidHyperHalo() ||
                            chain.args.any { it is String && it == HYPER_HALO_PKG }
                        if (!callerAllowed) {
                            return@intercept chain.proceed()
                        }

                        if (action == ACTION_SYSTEM_TOAST) {
                            val message = runCatching {
                                intent.getStringExtra("message")?.takeIf { it.isNotBlank() }
                            }.getOrNull()
                            val duration = runCatching {
                                intent.getIntExtra("duration", Toast.LENGTH_SHORT)
                            }.getOrDefault(Toast.LENGTH_SHORT)
                            if (message != null) {
                                showSystemToast(xposed, message, duration)
                            }
                            return@intercept defaultBroadcastReturn(chain.executable as? Method)
                        }

                        if (action == ACTION_SYSTEM_CLIPBOARD) {
                            val text = runCatching {
                                intent.getStringExtra("text")?.takeIf { it.isNotBlank() }
                            }.getOrNull()
                            if (text != null) {
                                writeSystemClipboard(xposed, text)
                            }
                            return@intercept defaultBroadcastReturn(chain.executable as? Method)
                        }

                        if (action == ACTION_SYSTEM_OCR) {
                            val replyMessenger = extractMessenger(intent)
                            val imageBytes = runCatching { intent.getByteArrayExtra("image_bytes") }.getOrNull()
                            if (replyMessenger != null && imageBytes != null && imageBytes.isNotEmpty()) {
                                handleSystemAicrOcr(xposed, imageBytes, replyMessenger)
                            }
                            return@intercept defaultBroadcastReturn(chain.executable as? Method)
                        }

                        if (action == ACTION_SYSTEM_LUMA_MAP) {
                            val replyMessenger = extractMessenger(intent)
                            if (replyMessenger != null) {
                                handleSystemLumaMap(xposed, replyMessenger)
                            }
                            return@intercept defaultBroadcastReturn(chain.executable as? Method)
                        }

                        val active = runCatching { intent.getBooleanExtra("active", false) }.getOrDefault(false)
                        val pilfer = runCatching { intent.getBooleanExtra("pilfer", true) }.getOrDefault(true)
                        val requireFingerDown = runCatching {
                            intent.getBooleanExtra("require_finger_down", false)
                        }.getOrDefault(false)

                        if (active) {
                            val messenger = extractMessenger(intent)?.takeIf { it.binder?.isBinderAlive == true }
                            if (requireFingerDown && hasObservedInputEvent && !isFingerDown) {
                                activePointerMessengerRef.set(null)
                                if (messenger != null) {
                                    runCatching {
                                        messenger.send(Message.obtain(null, MotionEvent.ACTION_UP, 0, 0))
                                    }
                                }
                            } else {
                                activePointerMessengerRef.set(messenger)
                                if (BuildConfig.DEBUG) {
                                    XposedReflect.logInfo(
                                        xposed,
                                        TAG,
                                        "pointer session started (messenger=${messenger != null}, pilfer=$pilfer)"
                                    )
                                }
                                if (pilfer) {
                                    pilferActiveGesture(xposed)
                                }
                            }
                        } else {
                            activePointerMessengerRef.set(null)
                        }
                        return@intercept defaultBroadcastReturn(chain.executable as? Method)
                    } catch (t: Throwable) {
                        XposedReflect.logWarn(xposed, TAG, "broadcastIntentWithFeature error: ${t.message}")
                    }
                    chain.proceed()
                }
                hookedAnyBroadcast = true
            }
            if (!hookedAnyBroadcast) {
                throw NoSuchMethodException("${amsClass.name}#broadcastIntentWithFeature")
            }
            XposedReflect.logInfo(xposed, TAG, "AMS pointer session hook installed")
        }.onFailure {
            XposedReflect.logWarn(xposed, TAG, "AMS pointer session hook skipped (${it.message})")
        }
    }

    private fun defaultBroadcastReturn(method: Method?): Any? {
        val rt = method?.returnType ?: return 0
        return when (rt) {
            Boolean::class.javaPrimitiveType, Boolean::class.javaObjectType -> true
            Void.TYPE -> null
            else -> 0
        }
    }

    private fun isDispatcherIgnored(dispatcher: Any, suffixMatcher: (String) -> Boolean): Boolean {
        ignoredDispatchers[dispatcher]?.let { return it }
        val chName = runCatching {
            val ch = XposedReflect.getObjectField(dispatcher, "mInputChannel")
            ch?.let { XposedReflect.callMethod(it, "getName") as? String }
        }.getOrNull()
        val ignored = chName != null && suffixMatcher(chName)
        ignoredDispatchers[dispatcher] = ignored
        return ignored
    }

    private fun onGlobalMotionEvent(event: MotionEvent) {
        hasObservedInputEvent = true
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> isFingerDown = true
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> isFingerDown = false
        }
        if (activePointerMessengerRef.get() != null) {
            dispatchGlobalPointerEvent(event)
        }
    }

    private fun hookMiuiGestureDispatcher(xposed: XposedInterface, classLoader: ClassLoader) {
        runCatching {
            val dispatcherClass = XposedReflect.findClass(
                "com.miui.server.input.gesture.MiuiGestureEventDispatcher",
                classLoader
            )
            XposedReflect.hookAllMethods(xposed, dispatcherClass, "onInputEvent") { chain ->
                try {
                    val event = chain.getArg(0) as? MotionEvent ?: return@hookAllMethods chain.proceed()
                    val dispatcher = chain.thisObject
                    if (dispatcher != null) {
                        if (dispatcher === ignoredMiuiDispatcher) {
                            return@hookAllMethods chain.proceed()
                        }
                        if (dispatcher !== allowedMiuiDispatcher) {
                            if (isDispatcherIgnored(dispatcher) { it.endsWith("-1") }) {
                                ignoredMiuiDispatcher = dispatcher
                                return@hookAllMethods chain.proceed()
                            }
                            allowedMiuiDispatcher = dispatcher
                        }
                    }
                    if (activePointerMessengerRef.get() == null && event.actionMasked == MotionEvent.ACTION_MOVE) {
                        if (event.eventTime - lastMiuiMoveEventTimeMs >= 800L) {
                            lastMiuiMoveEventTimeMs = event.eventTime
                            lastMiuiEventUptimeMs = SystemClock.uptimeMillis()
                        }
                        return@hookAllMethods chain.proceed()
                    }
                    lastMiuiEventUptimeMs = SystemClock.uptimeMillis()
                    lastMiuiMoveEventTimeMs = event.eventTime
                    onGlobalMotionEvent(event)
                } catch (_: Throwable) {
                }
                chain.proceed()
            }
            XposedReflect.logInfo(xposed, TAG, "MiuiGestureEventDispatcher.onInputEvent hook installed")
        }.onFailure {
            XposedReflect.logWarn(xposed, TAG, "MiuiGestureEventDispatcher hook skipped (${it.message})")
        }

        // Always hook AOSP PointerEventDispatcher as a live fallback (e.g. 3-button nav or ROMs where
        // MiuiGestureEventDispatcher exists in bytecode but receives no touch events). When MIUI gesture
        // dispatcher has seen an event within 2s, PointerEventDispatcher yields so pilferPointers()
        // cannot emit a spurious ACTION_CANCEL into an active drag.
        runCatching {
            val pedClass = XposedReflect.findClass(
                "com.android.server.wm.PointerEventDispatcher",
                classLoader
            )
            XposedReflect.hookAllMethods(xposed, pedClass, "onInputEvent") { chain ->
                try {
                    val event = chain.getArg(0) as? MotionEvent ?: return@hookAllMethods chain.proceed()
                    if (activePointerMessengerRef.get() == null && event.actionMasked == MotionEvent.ACTION_MOVE) {
                        return@hookAllMethods chain.proceed()
                    }
                    val dispatcher = chain.thisObject
                    if (dispatcher != null) {
                        if (dispatcher === ignoredPedDispatcher) {
                            return@hookAllMethods chain.proceed()
                        }
                        if (dispatcher !== allowedPedDispatcher) {
                            if (isDispatcherIgnored(dispatcher) { it.endsWith("1") || it.endsWith("Overlay1") }) {
                                ignoredPedDispatcher = dispatcher
                                return@hookAllMethods chain.proceed()
                            }
                            allowedPedDispatcher = dispatcher
                        }
                    }
                    val miuiActive = lastMiuiEventUptimeMs > 0L &&
                        (SystemClock.uptimeMillis() - lastMiuiEventUptimeMs) < 2000L
                    if (!miuiActive) {
                        onGlobalMotionEvent(event)
                    }
                } catch (_: Throwable) {
                }
                chain.proceed()
            }
            XposedReflect.logInfo(xposed, TAG, "PointerEventDispatcher.onInputEvent fallback hook installed")
        }.onFailure {
            XposedReflect.logWarn(xposed, TAG, "pointer dispatcher hook failed: ${it.message}")
        }
    }

    private fun pilferActiveGesture(xposed: XposedInterface) {
        val miuiActive = lastMiuiEventUptimeMs > 0L &&
            (SystemClock.uptimeMillis() - lastMiuiEventUptimeMs) < 2000L
        if (!miuiActive) return
        val cl = systemClassLoader ?: return
        val identity = Binder.clearCallingIdentity()
        try {
            val primaryOk = runCatching {
                val holderClass = XposedReflect.findClass(
                    "com.miui.server.input.gesture.MiuiGestureMonitor\$MiuiGestureMonitorHolder",
                    cl
                )
                val holder = XposedReflect.callStaticMethod(holderClass, "getMiuiGestureMonitorHolder", 0)
                    ?: error("holder null")
                XposedReflect.callMethod(holder, "pilferPointers")
                if (BuildConfig.DEBUG) {
                    XposedReflect.logInfo(xposed, TAG, "pilfered active gesture via MiuiGestureMonitor(0)")
                }
                true
            }.getOrDefault(false)

            if (!primaryOk) {
                runCatching {
                    val monitorClass = XposedReflect.findClass(
                        "com.miui.server.input.gesture.MiuiGestureMonitor",
                        cl
                    )
                    val monitor = XposedReflect.getStaticObjectField(monitorClass, "sMiuiGestureMonitor")
                        ?: wmsContext?.let { XposedReflect.callStaticMethod(monitorClass, "getInstance", it) }
                        ?: error("MiuiGestureMonitor null")
                    XposedReflect.callMethod(monitor, "pilferPointers", 0)
                    if (BuildConfig.DEBUG) {
                        XposedReflect.logInfo(xposed, TAG, "pilfered active gesture via MiuiGestureMonitor(0)")
                    }
                }.onFailure {
                    XposedReflect.logWarn(xposed, TAG, "pilferActiveGesture failed: ${it.message}")
                }
            }
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    private fun isCallingUidHyperHalo(): Boolean {
        val uid = Binder.getCallingUid()
        if (uid <= 0) return false
        val pm = wmsContext?.packageManager ?: return false
        return runCatching {
            pm.getPackagesForUid(uid)?.contains(HYPER_HALO_PKG) == true
        }.getOrDefault(false)
    }

    private fun showSystemToast(xposed: XposedInterface, message: String, duration: Int) {
        val identity = Binder.clearCallingIdentity()
        try {
            val ctx = runCatching {
                val atClass = XposedReflect.findClass("android.app.ActivityThread", systemClassLoader)
                val thread = XposedReflect.callStaticMethod(atClass, "currentActivityThread")
                thread?.let { XposedReflect.callMethod(it, "getSystemUiContext") as? Context }
            }.getOrNull() ?: wmsContext ?: runCatching {
                val atClass = XposedReflect.findClass("android.app.ActivityThread", systemClassLoader)
                XposedReflect.callStaticMethod(atClass, "currentApplication") as? Context
            }.getOrNull() ?: return
            Handler(Looper.getMainLooper()).post {
                runCatching {
                    Toast.makeText(ctx, message, duration).show()
                    if (BuildConfig.DEBUG) {
                        XposedReflect.logInfo(xposed, TAG, "shown system toast")
                    }
                }.onFailure {
                    XposedReflect.logWarn(xposed, TAG, "system toast failed: ${it.message}")
                }
            }
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    private fun resolveSystemContext(): Context? {
        return wmsContext ?: runCatching {
            val atClass = XposedReflect.findClass("android.app.ActivityThread", systemClassLoader)
            val thread = XposedReflect.callStaticMethod(atClass, "currentActivityThread")
            thread?.let { XposedReflect.callMethod(it, "getSystemContext") as? Context }
        }.getOrNull() ?: runCatching {
            val atClass = XposedReflect.findClass("android.app.ActivityThread", systemClassLoader)
            XposedReflect.callStaticMethod(atClass, "currentApplication") as? Context
        }.getOrNull()
    }

    private fun writeSystemClipboard(xposed: XposedInterface, text: String) {
        val identity = Binder.clearCallingIdentity()
        try {
            val ctx = resolveSystemContext() ?: return
            Handler(Looper.getMainLooper()).post {
                val innerIdentity = Binder.clearCallingIdentity()
                try {
                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("HyperHalo", text))
                } catch (t: Throwable) {
                    XposedReflect.logWarn(xposed, TAG, "system clipboard write failed: ${t.message}")
                } finally {
                    Binder.restoreCallingIdentity(innerIdentity)
                }
            }
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    private fun handleSystemAicrOcr(
        xposed: XposedInterface,
        imageBytes: ByteArray,
        replyMessenger: Messenger
    ) {
        val ctx = resolveSystemContext()
        if (ctx == null) {
            sendOcrReply(replyMessenger, ok = false, text = "", diagnostic = "systemContext unavailable")
            return
        }
        ocrExecutor.execute {
            val identity = Binder.clearCallingIdentity()
            val bitmap = runCatching {
                BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size)
            }.getOrNull()
            if (bitmap == null) {
                Binder.restoreCallingIdentity(identity)
                sendOcrReply(replyMessenger, ok = false, text = "", diagnostic = "bitmap decode failed in system_server")
                return@execute
            }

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

            var bound = false
            try {
                val bindIntent = Intent("com.xiaomi.aicr.access.AICR_ENGINE").apply {
                    component = ComponentName("com.xiaomi.aicr", "com.xiaomi.aicr.access.AiCrCoreService")
                }
                bound = ctx.bindService(bindIntent, conn, Context.BIND_AUTO_CREATE)
                if (!bound || !latch.await(4000L, TimeUnit.MILLISECONDS)) {
                    sendOcrReply(replyMessenger, ok = false, text = "", diagnostic = "system_server bind AiCrCoreService timeout (bound=$bound)")
                    return@execute
                }
                val binder = binderRef.get()
                if (binder == null) {
                    sendOcrReply(replyMessenger, ok = false, text = "", diagnostic = "system_server AiCrCoreService binder null")
                    return@execute
                }
                val descriptor = runCatching { binder.interfaceDescriptor }.getOrNull().orEmpty()
                val pkgCtx = ctx.createPackageContext(
                    "com.xiaomi.aicr",
                    Context.CONTEXT_INCLUDE_CODE or Context.CONTEXT_IGNORE_SECURITY
                )
                val cl = pkgCtx.classLoader
                val coreStub = Class.forName(
                    if (descriptor.isNotBlank()) "$descriptor\$Stub" else "com.xiaomi.aicr.IAiCrCoreService\$Stub",
                    false,
                    cl
                )
                val coreProxy = coreStub.getDeclaredMethod("asInterface", IBinder::class.java)
                    .invoke(null, binder)
                if (coreProxy == null) {
                    sendOcrReply(replyMessenger, ok = false, text = "", diagnostic = "IAiCrCoreService proxy null")
                    return@execute
                }

                val clientKey = "android:hyperhalo"
                try {
                    val cbInterface = Class.forName("com.xiaomi.aicr.ICoreServiceCallback", false, cl)
                    val cbBinder = object : Binder() {
                        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                            if (code == INTERFACE_TRANSACTION) {
                                reply?.writeString("com.xiaomi.aicr.ICoreServiceCallback")
                                return true
                            }
                            return super.onTransact(code, data, reply, flags)
                        }
                    }
                    val cbProxy = Proxy.newProxyInstance(cl, arrayOf(cbInterface)) { _, method, _ ->
                        when (method.name) {
                            "asBinder" -> cbBinder
                            "toString" -> "SystemHyperHaloAicrCb"
                            "hashCode" -> System.identityHashCode(cbBinder)
                            "equals" -> false
                            else -> null
                        }
                    }
                    val getPluginMethod = coreProxy.javaClass.getMethod(
                        "getPluginBinder",
                        cbInterface,
                        String::class.java,
                        String::class.java,
                        String::class.java,
                        Bundle::class.java
                    )
                    var visionBinder: IBinder? = null
                    var lastDiag = "descriptor=$descriptor"
                    val candidates = listOf(
                        "com.xiaomi.aicr.plugin.IVisionService" to "",
                        "com.xiaomi.aicr.plugin.IVisionService" to "V2",
                        "OCR_Plugin" to "",
                        "VisionPlugIn" to ""
                    )
                    for ((pluginName, minVersion) in candidates) {
                        val outBundle = Bundle()
                        val candidate = runCatching {
                            getPluginMethod.invoke(coreProxy, cbProxy, clientKey, pluginName, minVersion, outBundle) as? IBinder
                        }.getOrNull()
                        val outInfo = runCatching {
                            outBundle.keySet().joinToString(",") { key ->
                                "$key=${@Suppress("DEPRECATION") outBundle.get(key)}"
                            }
                        }.getOrDefault(outBundle.toString())
                        lastDiag = "plugin=$pluginName ver=$minVersion binder=${candidate != null} out={$outInfo}"
                        if (candidate != null) {
                            visionBinder = candidate
                            break
                        }
                    }
                    if (visionBinder == null) {
                        sendOcrReply(replyMessenger, ok = false, text = "", diagnostic = "system_server no vision binder ($lastDiag)")
                        return@execute
                    }
                    val visionDesc = runCatching { visionBinder.interfaceDescriptor }.getOrNull().orEmpty()
                    val visionStub = Class.forName(
                        if (visionDesc.isNotBlank()) "$visionDesc\$Stub" else "com.xiaomi.aicr.plugin.IVisionService\$Stub",
                        false,
                        cl
                    )
                    val visionProxy = visionStub.getDeclaredMethod("asInterface", IBinder::class.java)
                        .invoke(null, visionBinder)
                    if (visionProxy == null) {
                        sendOcrReply(replyMessenger, ok = false, text = "", diagnostic = "IVisionService proxy null")
                        return@execute
                    }
                    val imgId = (visionProxy.javaClass.getMethod("setImage", android.graphics.Bitmap::class.java)
                        .invoke(visionProxy, bitmap) as? Int) ?: 0
                    val locations = visionProxy.javaClass.getMethod("doOCRDetect", Int::class.javaPrimitiveType)
                        .invoke(visionProxy, imgId) as? Array<*>
                    val ocrRes = if (!locations.isNullOrEmpty()) {
                        visionProxy.javaClass.getMethod("doOCRRecognize", Int::class.javaPrimitiveType)
                            .invoke(visionProxy, imgId)
                    } else {
                        null
                    }
                    val text = extractSystemOcrText(ocrRes).orEmpty().trim()
                    XposedReflect.logInfo(
                        xposed,
                        TAG,
                        "system_server AICR OCR done (imgId=$imgId, locs=${locations?.size ?: 0}, len=${text.length})"
                    )
                    sendOcrReply(
                        replyMessenger,
                        ok = true,
                        text = text,
                        diagnostic = "system_server ok (imgId=$imgId, locs=${locations?.size ?: 0}, len=${text.length})"
                    )
                } finally {
                    runCatching {
                        coreProxy.javaClass.getMethod("releaseConnect", String::class.java)
                            .invoke(coreProxy, clientKey)
                    }
                }
            } catch (t: Throwable) {
                XposedReflect.logWarn(xposed, TAG, "system_server AICR OCR error: ${t.cause?.message ?: t.message}")
                sendOcrReply(replyMessenger, ok = false, text = "", diagnostic = "system_server error: ${t.cause?.message ?: t.message}")
            } finally {
                if (bound) runCatching { ctx.unbindService(conn) }
                if (!bitmap.isRecycled) bitmap.recycle()
                Binder.restoreCallingIdentity(identity)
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
        // Lines inside the same OCRParagraph represent visual line wraps of a single paragraph.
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

    private fun extractSystemOcrText(result: Any?): String? {
        if (result == null) return null
        if (result is CharSequence) return result.toString()

        val records = mutableListOf<OcrLineRecord>()
        val paragraphs = runCatching { result.javaClass.getField("paragraphs").get(result) as? Array<*> }.getOrNull()
        if (!paragraphs.isNullOrEmpty()) {
            paragraphs.forEachIndexed { pIdx, p ->
                if (p == null) return@forEachIndexed
                val pLines = runCatching { p.javaClass.getField("lines").get(p) as? Array<*> }.getOrNull()
                if (!pLines.isNullOrEmpty()) {
                    for (l in pLines) {
                        if (l == null) continue
                        val lt = runCatching { l.javaClass.getField("line_text").get(l) as? String }
                            .getOrNull()?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                        val bounds = extractOcrLineBounds(l)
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

        val lines = runCatching { result.javaClass.getField("lines").get(result) as? Array<*> }.getOrNull()
        if (!lines.isNullOrEmpty()) {
            for (l in lines) {
                if (l == null) continue
                val lt = runCatching { l.javaClass.getField("line_text").get(l) as? String }
                    .getOrNull()?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                val bounds = extractOcrLineBounds(l)
                records += OcrLineRecord(lt, bounds?.first, bounds?.second, -1)
            }
            if (records.isNotEmpty()) {
                return formatOcrLineRecords(records)
            }
        }

        val total = runCatching { result.javaClass.getField("total_text").get(result) as? String }.getOrNull()
        if (!total.isNullOrBlank()) {
            val fallbackRecords = total.lines()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .map { OcrLineRecord(it, null, null, -1) }
            return formatOcrLineRecords(fallbackRecords)
        }
        return null
    }

    private fun sendOcrReply(messenger: Messenger, ok: Boolean, text: String, diagnostic: String) {
        val msg = Message.obtain().apply {
            what = if (ok) 1 else 0
            data = Bundle().apply {
                putBoolean("ok", ok)
                putString("text", text)
                putString("diagnostic", diagnostic)
            }
        }
        runCatching { messenger.send(msg) }
    }

    private fun handleSystemLumaMap(xposed: XposedInterface, replyMessenger: Messenger) {
        lumaExecutor.execute {
            val identity = Binder.clearCallingIdentity()
            var hwBuf: HardwareBuffer? = null
            var rawBmp: Bitmap? = null
            var swBmp: Bitmap? = null
            try {
                val cl = systemClassLoader ?: javaClass.classLoader
                val token = resolvePrimaryDisplayToken(cl)
                if (token == null) {
                    sendLumaReply(replyMessenger, ok = false)
                    return@execute
                }
                val dm = wmsContext?.resources?.displayMetrics
                val screenW = (dm?.widthPixels ?: 1080).coerceAtLeast(1)
                val screenH = (dm?.heightPixels ?: 2400).coerceAtLeast(1)
                val targetW = 64
                val targetH = (64f * screenH / screenW).roundToInt().coerceIn(64, 160)

                val captureResult = captureDisplayViaSystem(cl, token, targetW, targetH)
                if (captureResult == null) {
                    sendLumaReply(replyMessenger, ok = false)
                    return@execute
                }
                val (capturedBmp, capturedHwBuf) = captureResult
                rawBmp = capturedBmp
                hwBuf = capturedHwBuf

                val readableBmp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                    capturedBmp.config == Bitmap.Config.HARDWARE
                ) {
                    capturedBmp.copy(Bitmap.Config.ARGB_8888, false).also { swBmp = it }
                } else {
                    capturedBmp
                }
                if (readableBmp == null) {
                    sendLumaReply(replyMessenger, ok = false)
                    return@execute
                }

                val grid = BackdropContrastResolver.bitmapToLumaGrid(readableBmp, screenW, screenH)
                sendLumaReply(
                    messenger = replyMessenger,
                    ok = true,
                    width = grid.width,
                    height = grid.height,
                    screenW = grid.screenWidth,
                    screenH = grid.screenHeight,
                    luma = grid.luma
                )
            } catch (t: Throwable) {
                if (BuildConfig.DEBUG) {
                    XposedReflect.logWarn(xposed, TAG, "handleSystemLumaMap failed: ${t.message}")
                }
                sendLumaReply(replyMessenger, ok = false)
            } finally {
                runCatching { swBmp?.recycle() }
                runCatching { rawBmp?.recycle() }
                runCatching { hwBuf?.close() }
                Binder.restoreCallingIdentity(identity)
            }
        }
    }

    private fun resolvePrimaryDisplayToken(cl: ClassLoader?): IBinder? {
        runCatching {
            val dcClass = XposedReflect.findClass("com.android.server.display.DisplayControl", cl)
            val ids = XposedReflect.callStaticMethod(dcClass, "getPhysicalDisplayIds") as? LongArray
            if (ids != null && ids.isNotEmpty()) {
                val token = XposedReflect.callStaticMethod(dcClass, "getPhysicalDisplayToken", ids[0]) as? IBinder
                if (token != null) return token
            }
        }
        return runCatching {
            val scClass = XposedReflect.findClass("android.view.SurfaceControl", cl)
            XposedReflect.callStaticMethod(scClass, "getInternalDisplayToken") as? IBinder
        }.getOrNull()
    }

    private fun captureDisplayViaSystem(
        cl: ClassLoader?,
        displayToken: IBinder,
        width: Int,
        height: Int
    ): Pair<Bitmap, HardwareBuffer?>? {
        val classNames = listOf("android.window.ScreenCaptureInternal", "android.window.ScreenCapture")
        for (baseName in classNames) {
            val result = runCatching {
                val scClass = Class.forName(baseName, false, cl)
                val builderClass = Class.forName("$baseName\$DisplayCaptureArgs\$Builder", false, cl)
                val argsClass = Class.forName("$baseName\$DisplayCaptureArgs", false, cl)
                val builder = builderClass.getConstructor(IBinder::class.java).newInstance(displayToken)
                builderClass.getMethod("setSize", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                    .invoke(builder, width, height)
                val args = builderClass.getMethod("build").invoke(builder)
                val shb = scClass.getMethod("captureDisplay", argsClass).invoke(null, args) ?: return@runCatching null
                val bmp = shb.javaClass.getMethod("asBitmap").invoke(shb) as? Bitmap ?: return@runCatching null
                val hwBuf = runCatching {
                    shb.javaClass.getMethod("getHardwareBuffer").invoke(shb) as? HardwareBuffer
                }.getOrNull()
                bmp to hwBuf
            }.getOrNull()
            if (result != null) return result
        }
        return null
    }

    private fun sendLumaReply(
        messenger: Messenger,
        ok: Boolean,
        width: Int = 0,
        height: Int = 0,
        screenW: Int = 0,
        screenH: Int = 0,
        luma: ByteArray? = null
    ) {
        val msg = Message.obtain().apply {
            what = if (ok) 1 else 0
            data = Bundle().apply {
                putBoolean("ok", ok)
                if (ok && luma != null) {
                    putInt("width", width)
                    putInt("height", height)
                    putInt("screen_w", screenW)
                    putInt("screen_h", screenH)
                    putByteArray("luma", luma)
                }
            }
        }
        runCatching { messenger.send(msg) }
    }

    @Suppress("DEPRECATION")
    private fun extractMessenger(intent: Intent): Messenger? {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra("messenger", Messenger::class.java)
            } else {
                intent.getParcelableExtra("messenger") as? Messenger
            }
        }.getOrNull()
    }

    private fun dispatchGlobalPointerEvent(event: MotionEvent) {
        val action = event.actionMasked
        if (action != MotionEvent.ACTION_MOVE &&
            action != MotionEvent.ACTION_UP &&
            action != MotionEvent.ACTION_CANCEL
        ) {
            return
        }

        val messenger = if (action == MotionEvent.ACTION_MOVE) {
            val active = activePointerMessengerRef.get() ?: return
            if (event.eventTime == lastMoveEventTime) return
            val now = SystemClock.uptimeMillis()
            if (now - lastMoveDispatchMs < 6L) return
            lastMoveEventTime = event.eventTime
            lastMoveDispatchMs = now
            active
        } else {
            lastMoveEventTime = -1L
            activePointerMessengerRef.getAndSet(null) ?: return
        }

        val msg = Message.obtain(null, action, event.rawX.toInt(), event.rawY.toInt())
        runCatching {
            messenger.send(msg)
        }.onFailure {
            activePointerMessengerRef.compareAndSet(messenger, null)
        }
    }

    private fun getHyperHaloUidCached(): Int {
        val cached = cachedHyperHaloUid
        if (cached > 0) return cached
        val now = SystemClock.uptimeMillis()
        if (lastHyperHaloUidLookupMs != 0L && now - lastHyperHaloUidLookupMs < 30_000L) {
            return -1
        }
        val pm = wmsContext?.packageManager ?: return -1
        lastHyperHaloUidLookupMs = now
        val uid = runCatching { pm.getPackageUid(HYPER_HALO_PKG, 0) }.getOrDefault(-1)
        if (uid > 0) cachedHyperHaloUid = uid
        return uid
    }

    private fun argsMentionHyperHaloOrGeminiRelay(args: List<Any?>): Boolean {
        val relayActive = SystemClock.uptimeMillis() <= pendingGeminiFreeformUntilMs
        var hasOtherCallingPkg = false
        for (arg in args) {
            if (arg is String) {
                if (arg == HYPER_HALO_PKG || (relayActive && arg == BARD_PKG)) return true
                if (arg.contains('.')) hasOtherCallingPkg = true
            }
        }
        for (arg in args) {
            if (arg is Intent) {
                val pkg = arg.`package`
                val compPkg = arg.component?.packageName
                if (pkg == HYPER_HALO_PKG || compPkg == HYPER_HALO_PKG) return true
                if (relayActive && (pkg == GOOGLE_APP_PKG || compPkg == GOOGLE_APP_PKG)) return true
                if (!hasOtherCallingPkg && runCatching {
                        arg.getBooleanExtra(HyperFreeformLauncher.EXTRA_HYPER_HALO_FREEFORM, false)
                    }.getOrDefault(false)
                ) {
                    return true
                }
            }
        }
        return false
    }

    private fun resolvePkgExtractor(clazz: Class<*>): PkgExtractor {
        pkgExtractorCache[clazz]?.let { return it }
        val clsName = clazz.name
        val extractor: PkgExtractor = if (clsName.contains("Computer") || clsName.contains("Snapshot")) {
            PkgExtractor.None
        } else {
            val getter = runCatching { XposedReflect.findMethodExact(clazz, "getPackageName") }
                .getOrNull()?.takeIf { it.returnType == String::class.java }
            if (getter != null) {
                PkgExtractor.GetPackageName(getter)
            } else {
                val nameField = runCatching {
                    var cur: Class<*>? = clazz
                    var found: Field? = null
                    while (cur != null && cur != Any::class.java) {
                        try {
                            found = cur.getDeclaredField("mName")
                            found.isAccessible = true
                            break
                        } catch (_: NoSuchFieldException) {
                            cur = cur.superclass
                        }
                    }
                    found
                }.getOrNull()?.takeIf { it.type == String::class.java }
                if (nameField != null) {
                    PkgExtractor.NameField(nameField)
                } else {
                    val pkgField = runCatching {
                        var cur: Class<*>? = clazz
                        var found: Field? = null
                        while (cur != null && cur != Any::class.java) {
                            try {
                                found = cur.getDeclaredField("pkg")
                                found.isAccessible = true
                                break
                            } catch (_: NoSuchFieldException) {
                                cur = cur.superclass
                            }
                        }
                        found
                    }.getOrNull()
                    val pkgGetter = pkgField?.type?.let { pkgType ->
                        runCatching { XposedReflect.findMethodExact(pkgType, "getPackageName") }
                            .getOrNull()?.takeIf { it.returnType == String::class.java }
                    }
                    if (pkgField != null && pkgGetter != null) {
                        PkgExtractor.PkgField(pkgField, pkgGetter)
                    } else {
                        PkgExtractor.None
                    }
                }
            }
        }
        if (pkgExtractorCache.size >= PKG_EXTRACTOR_CACHE_MAX) pkgExtractorCache.clear()
        pkgExtractorCache[clazz] = extractor
        return extractor
    }

    internal fun extractPackageNameFromArg(arg: Any?): String? {
        if (arg == null || arg is Number || arg is Boolean || arg is Map<*, *> || arg is Collection<*>) {
            return null
        }
        if (arg is String) return arg
        return when (val extractor = resolvePkgExtractor(arg.javaClass)) {
            is PkgExtractor.GetPackageName -> runCatching { extractor.method.invoke(arg) as? String }.getOrNull()
            is PkgExtractor.NameField -> runCatching { extractor.field.get(arg) as? String }.getOrNull()
            is PkgExtractor.PkgField -> runCatching {
                val pkgObj = extractor.field.get(arg) ?: return@runCatching null
                extractor.getter.invoke(pkgObj) as? String
            }.getOrNull()
            PkgExtractor.None -> null
        }
    }

    private fun argsTargetHyperHaloPackage(args: List<Any?>): Boolean {
        val targetUid = getHyperHaloUidCached()
        for (arg in args) {
            if (arg == null || arg is Boolean) continue
            if (arg is Int) {
                if (targetUid > 0 && arg == targetUid) return true
                continue
            }
            if (arg is Number) continue
            if (arg is String) {
                if (arg == HYPER_HALO_PKG) return true
                continue
            }
            if (extractPackageNameFromArg(arg) == HYPER_HALO_PKG) return true
        }
        return false
    }

    private fun matchesHyperHaloBoundary(text: String): Boolean {
        if (text == HYPER_HALO_PKG) return true
        if (!text.contains(" $HYPER_HALO_PKG ") &&
            !text.contains(" $HYPER_HALO_PKG/") &&
            !text.contains("{$HYPER_HALO_PKG}") &&
            !text.contains("packageName=$HYPER_HALO_PKG")
        ) {
            return false
        }
        var idx = text.indexOf(HYPER_HALO_PKG)
        while (idx >= 0) {
            val beforeOk = idx == 0 || !isPackageNameChar(text[idx - 1])
            val end = idx + HYPER_HALO_PKG.length
            val afterOk = end == text.length || !isPackageNameChar(text[end])
            if (beforeOk && afterOk) return true
            idx = text.indexOf(HYPER_HALO_PKG, idx + 1)
        }
        return false
    }

    private fun isPackageNameChar(c: Char): Boolean =
        c.isLetterOrDigit() || c == '.' || c == '_'
}
