package com.hyperhalo.xposed

import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.SystemClock
import android.view.MotionEvent
import android.widget.Toast
import com.hyperhalo.BuildConfig
import com.hyperhalo.core.HyperFreeformLauncher
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.WeakHashMap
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
    private const val HYPER_HALO_PKG = "com.hyperhalo"
    private const val BARD_PKG = "com.google.android.apps.bard"
    private const val GOOGLE_APP_PKG = "com.google.android.googlequicksearchbox"
    private const val WINDOWING_MODE_FREEFORM = 5

    const val ACTION_POINTER_SESSION = "com.hyperhalo.INTERNAL_POINTER_SESSION"
    const val ACTION_SYSTEM_TOAST = "com.hyperhalo.INTERNAL_SYSTEM_TOAST"

    @Volatile
    private var pendingGeminiFreeformUntilMs: Long = 0L

    @Volatile
    private var activePointerMessenger: Messenger? = null

    @Volatile
    private var systemClassLoader: ClassLoader? = null

    @Volatile
    private var xposedRef: XposedInterface? = null

    @Volatile
    private var wmsContext: Context? = null

    @Volatile
    private var lastMoveDispatchMs: Long = 0L

    @Volatile
    private var isFingerDown: Boolean = false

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
                    val intent = runCatching {
                        XposedReflect.getObjectField(request, "intent") as? Intent
                    }.getOrNull() ?: runCatching {
                        XposedReflect.getObjectField(request, "mIntent") as? Intent
                    }.getOrNull() ?: return@hookAllMethods chain.proceed()

                    val targetPkg = intent.`package` ?: intent.component?.packageName

                    val isDirectFreeform = runCatching {
                        intent.getBooleanExtra(HyperFreeformLauncher.EXTRA_HYPER_HALO_FREEFORM, false)
                    }.getOrDefault(false)
                    if (isDirectFreeform) {
                        runCatching { intent.removeExtra(HyperFreeformLauncher.EXTRA_HYPER_HALO_FREEFORM) }
                        if (targetPkg == BARD_PKG || targetPkg == GOOGLE_APP_PKG) {
                            pendingGeminiFreeformUntilMs = SystemClock.uptimeMillis() + 5000L
                        }
                    }

                    val callingPkg = runCatching {
                        XposedReflect.getObjectField(request, "callingPackage") as? String
                    }.getOrNull()

                    val relayWindowActive = !isDirectFreeform &&
                        SystemClock.uptimeMillis() <= pendingGeminiFreeformUntilMs &&
                        targetPkg == GOOGLE_APP_PKG
                    val isGeminiHop1 = relayWindowActive && callingPkg == BARD_PKG
                    val isGeminiHop2 = relayWindowActive && callingPkg == GOOGLE_APP_PKG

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
            XposedReflect.hookAllMethods(xposed, amsClass, "broadcastIntentWithFeature") { chain ->
                try {
                    val intent = chain.args.firstOrNull { it is Intent } as? Intent
                        ?: return@hookAllMethods chain.proceed()
                    val action = intent.action
                    if (action != ACTION_SYSTEM_TOAST && action != ACTION_POINTER_SESSION) {
                        return@hookAllMethods chain.proceed()
                    }

                    val callerAllowed = intent.`package` == HYPER_HALO_PKG ||
                        isCallingUidHyperHalo() ||
                        chain.args.any { it is String && it == HYPER_HALO_PKG }
                    if (!callerAllowed) {
                        return@hookAllMethods chain.proceed()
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
                        return@hookAllMethods defaultBroadcastReturn(chain.executable as? Method)
                    }

                    val active = runCatching { intent.getBooleanExtra("active", false) }.getOrDefault(false)
                    val pilfer = runCatching { intent.getBooleanExtra("pilfer", true) }.getOrDefault(true)
                    val requireFingerDown = runCatching {
                        intent.getBooleanExtra("require_finger_down", false)
                    }.getOrDefault(false)

                    if (active) {
                        val messenger = extractMessenger(intent)?.takeIf { it.binder?.isBinderAlive == true }
                        if (requireFingerDown && !isFingerDown) {
                            activePointerMessenger = null
                            if (messenger != null) {
                                runCatching {
                                    messenger.send(Message.obtain(null, MotionEvent.ACTION_UP, 0, 0))
                                }
                            }
                        } else {
                            activePointerMessenger = messenger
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
                        activePointerMessenger = null
                    }
                    return@hookAllMethods defaultBroadcastReturn(chain.executable as? Method)
                } catch (t: Throwable) {
                    XposedReflect.logWarn(xposed, TAG, "broadcastIntentWithFeature error: ${t.message}")
                }
                chain.proceed()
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

    private fun hookMiuiGestureDispatcher(xposed: XposedInterface, classLoader: ClassLoader) {
        val miuiHooked = runCatching {
            val dispatcherClass = XposedReflect.findClass(
                "com.miui.server.input.gesture.MiuiGestureEventDispatcher",
                classLoader
            )
            XposedReflect.hookAllMethods(xposed, dispatcherClass, "onInputEvent") { chain ->
                try {
                    val event = chain.args.firstOrNull() as? MotionEvent ?: return@hookAllMethods chain.proceed()
                    val dispatcher = chain.thisObject
                    if (dispatcher != null && isDispatcherIgnored(dispatcher) { it.endsWith("-1") }) {
                        return@hookAllMethods chain.proceed()
                    }
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> isFingerDown = true
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> isFingerDown = false
                    }
                    if (activePointerMessenger != null) {
                        dispatchGlobalPointerEvent(event)
                    }
                } catch (_: Throwable) {
                }
                chain.proceed()
            }
            XposedReflect.logInfo(xposed, TAG, "MiuiGestureEventDispatcher.onInputEvent hook installed")
            true
        }.getOrDefault(false)

        if (miuiHooked) return

        runCatching {
            val pedClass = XposedReflect.findClass(
                "com.android.server.wm.PointerEventDispatcher",
                classLoader
            )
            XposedReflect.hookAllMethods(xposed, pedClass, "onInputEvent") { chain ->
                try {
                    val event = chain.args.firstOrNull() as? MotionEvent ?: return@hookAllMethods chain.proceed()
                    val dispatcher = chain.thisObject
                    if (dispatcher != null &&
                        isDispatcherIgnored(dispatcher) { it.endsWith("1") || it.endsWith("Overlay1") }
                    ) {
                        return@hookAllMethods chain.proceed()
                    }
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> isFingerDown = true
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> isFingerDown = false
                    }
                    if (activePointerMessenger != null) {
                        dispatchGlobalPointerEvent(event)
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
        val messenger = activePointerMessenger ?: return
        val action = event.actionMasked
        if (action != MotionEvent.ACTION_MOVE &&
            action != MotionEvent.ACTION_UP &&
            action != MotionEvent.ACTION_CANCEL
        ) {
            return
        }

        if (action == MotionEvent.ACTION_MOVE) {
            val now = SystemClock.uptimeMillis()
            if (now - lastMoveDispatchMs < 6L) return
            lastMoveDispatchMs = now
        } else {
            activePointerMessenger = null
        }

        val msg = Message.obtain(null, action, event.rawX.toInt(), event.rawY.toInt())
        runCatching {
            messenger.send(msg)
        }.onFailure {
            activePointerMessenger = null
        }
    }

    private fun argsMentionHyperHaloOrGeminiRelay(args: List<Any?>): Boolean {
        val relayActive = SystemClock.uptimeMillis() <= pendingGeminiFreeformUntilMs
        return args.any { arg ->
            when (arg) {
                is String -> arg == HYPER_HALO_PKG || (relayActive && arg == BARD_PKG)
                is Intent -> {
                    val pkgMatch = arg.`package` == HYPER_HALO_PKG ||
                        arg.component?.packageName == HYPER_HALO_PKG ||
                        (relayActive && (arg.`package` == GOOGLE_APP_PKG || arg.component?.packageName == GOOGLE_APP_PKG))
                    pkgMatch || runCatching {
                        arg.getBooleanExtra(HyperFreeformLauncher.EXTRA_HYPER_HALO_FREEFORM, false)
                    }.getOrDefault(false)
                }
                else -> false
            }
        }
    }

    private fun argsTargetHyperHaloPackage(args: List<Any?>): Boolean {
        return args.any { arg ->
            if (arg == null || arg is Number || arg is Boolean) return@any false
            if (arg is String) return@any arg == HYPER_HALO_PKG

            val pkgByGetter = runCatching {
                XposedReflect.callMethod(arg, "getPackageName") as? String
            }.getOrNull()
            if (pkgByGetter == HYPER_HALO_PKG) return@any true

            val nameField = runCatching {
                XposedReflect.getObjectField(arg, "mName") as? String
            }.getOrNull()
            if (nameField == HYPER_HALO_PKG) return@any true

            val pkgFieldName = runCatching {
                val pkgObj = XposedReflect.getObjectField(arg, "pkg") ?: return@runCatching null
                XposedReflect.callMethod(pkgObj, "getPackageName") as? String
            }.getOrNull()
            if (pkgFieldName == HYPER_HALO_PKG) return@any true

            if (arg is Map<*, *> || arg is Collection<*>) return@any false
            val text = runCatching { arg.toString() }.getOrNull() ?: return@any false
            matchesHyperHaloBoundary(text)
        }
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
