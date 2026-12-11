package com.hyperportal.xposed

import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Binder
import android.os.Build
import android.os.Message
import android.os.Messenger
import android.os.SystemClock
import android.view.MotionEvent
import com.hyperportal.core.HyperFreeformLauncher
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage

/**
 * Hooks inside system_server ("android"):
 * 1. Enforces WINDOWING_MODE_FREEFORM (5) for HyperPortal Intents & relays across both hops
 *    of Gemini (bard -> googlequicksearchbox deeplink -> robin MainActivity), including existing Tasks.
 * 2. Allows background activity starts initiated by com.hyperportal (and Gemini relay).
 * 3. Exempts com.hyperportal from AppsFilter package visibility filtering.
 * 4. Bridges global pointer events + InputMonitor.pilferPointers() during an active drag session
 *    so the underlying app stops scrolling immediately while one-finger dragging continues.
 */
object SystemServerHook {

    private const val TAG = "HyperPortal.SystemServer"
    private const val HYPER_PORTAL_PKG = "com.hyperportal"
    private const val BARD_PKG = "com.google.android.apps.bard"
    private const val GOOGLE_APP_PKG = "com.google.android.googlequicksearchbox"
    private const val WINDOWING_MODE_FREEFORM = 5

    const val ACTION_POINTER_SESSION = "com.hyperportal.INTERNAL_POINTER_SESSION"

    @Volatile
    private var pendingGeminiFreeformUntilMs: Long = 0L

    @Volatile
    private var activePointerMessenger: Messenger? = null

    @Volatile
    private var systemClassLoader: ClassLoader? = null

    @Volatile
    private var wmsContext: Context? = null

    @Volatile
    private var lastMoveDispatchMs: Long = 0L

    @Volatile
    private var isFingerDown: Boolean = false

    fun install(lpparam: XC_LoadPackage.LoadPackageParam) {
        systemClassLoader = lpparam.classLoader
        hookActivityStarter(lpparam)
        hookTaskMoveToFront(lpparam)
        hookBackgroundActivityStart(lpparam)
        hookAppsFilter(lpparam)
        hookPointerSessionBridge(lpparam)
    }

    private fun hookActivityStarter(lpparam: XC_LoadPackage.LoadPackageParam) {
        runCatching {
            val starterClass = XposedHelpers.findClass(
                "com.android.server.wm.ActivityStarter",
                lpparam.classLoader
            )
            val safeOptionsClass = runCatching {
                XposedHelpers.findClass(
                    "com.android.server.wm.SafeActivityOptions",
                    lpparam.classLoader
                )
            }.getOrNull()

            XposedBridge.hookAllMethods(starterClass, "executeRequest", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val request = param.args.firstOrNull() ?: return
                    val intent = XposedHelpers.getObjectField(request, "intent") as? Intent ?: return
                    val targetPkg = intent.`package` ?: intent.component?.packageName

                    val isDirectFreeform = intent.getBooleanExtra(
                        HyperFreeformLauncher.EXTRA_HYPER_PORTAL_FREEFORM,
                        false
                    )
                    if (isDirectFreeform) {
                        intent.removeExtra(HyperFreeformLauncher.EXTRA_HYPER_PORTAL_FREEFORM)
                        if (targetPkg == BARD_PKG || targetPkg == GOOGLE_APP_PKG) {
                            pendingGeminiFreeformUntilMs = SystemClock.uptimeMillis() + 5000L
                        }
                    }

                    val callingPkg = runCatching {
                        XposedHelpers.getObjectField(request, "callingPackage") as? String
                    }.getOrNull()

                    val relayWindowActive = !isDirectFreeform &&
                        SystemClock.uptimeMillis() <= pendingGeminiFreeformUntilMs &&
                        targetPkg == GOOGLE_APP_PKG
                    val isGeminiHop1 = relayWindowActive && callingPkg == BARD_PKG
                    val isGeminiHop2 = relayWindowActive && callingPkg == GOOGLE_APP_PKG

                    if (isGeminiHop1) {
                        runCatching {
                            XposedHelpers.setBooleanField(request, "allowBackgroundActivityStart", true)
                        }
                        XposedBridge.log(
                            "$TAG: preserved Gemini hop1 caller identity to ${intent.component?.shortClassName ?: GOOGLE_APP_PKG}"
                        )
                        return
                    }

                    if (!isDirectFreeform && !isGeminiHop2) return

                    val safeOptions = runCatching {
                        XposedHelpers.getObjectField(request, "activityOptions")
                    }.getOrNull()

                    val existingOptions = if (safeOptions != null) {
                        runCatching {
                            XposedHelpers.callMethod(safeOptions, "getOriginalOptions") as? ActivityOptions
                        }.getOrNull()
                    } else {
                        null
                    }

                    val options = if (isGeminiHop2) {
                        createMiuiFreeformOptions(GOOGLE_APP_PKG) ?: (existingOptions ?: ActivityOptions.makeBasic())
                    } else {
                        existingOptions ?: ActivityOptions.makeBasic()
                    }
                    applyFreeformToOptions(options)

                    if ((existingOptions == null || isGeminiHop2) && safeOptionsClass != null) {
                        val callingPid = runCatching {
                            XposedHelpers.getIntField(request, "callingPid")
                        }.getOrElse { Binder.getCallingPid() }
                        val callingUid = runCatching {
                            XposedHelpers.getIntField(request, "callingUid")
                        }.getOrElse { Binder.getCallingUid() }

                        val newSafeOptions = runCatching {
                            XposedHelpers.newInstance(safeOptionsClass, options, callingPid, callingUid)
                        }.recoverCatching {
                            XposedHelpers.callStaticMethod(
                                safeOptionsClass,
                                "fromBundle",
                                options.toBundle(),
                                callingPid,
                                callingUid
                            )
                        }.recoverCatching {
                            XposedHelpers.newInstance(safeOptionsClass, options)
                        }.getOrNull()

                        if (newSafeOptions != null) {
                            runCatching {
                                XposedHelpers.setObjectField(request, "activityOptions", newSafeOptions)
                            }.onFailure {
                                XposedBridge.log("$TAG: failed to write back SafeActivityOptions: ${it.message}")
                            }
                        }
                    }

                    if (isGeminiHop2) {
                        XposedBridge.log(
                            "$TAG: relayed Gemini hop2 freeform to ${intent.component?.shortClassName ?: GOOGLE_APP_PKG}"
                        )
                    } else {
                        XposedBridge.log("$TAG: upgraded intent to freeform (pkg=$targetPkg, action=${intent.action})")
                    }

                    runCatching {
                        XposedHelpers.setBooleanField(request, "allowPendingRemoteAnimationRegistryLookup", true)
                    }
                    runCatching {
                        XposedHelpers.setBooleanField(request, "allowBackgroundActivityStart", true)
                    }
                }
            })
            XposedBridge.log("$TAG: ActivityStarter freeform hook installed")
        }.onFailure {
            XposedBridge.log("$TAG: ActivityStarter hook failed: ${it.message}")
        }
    }

    private fun hookTaskMoveToFront(lpparam: XC_LoadPackage.LoadPackageParam) {
        runCatching {
            val taskClass = XposedHelpers.findClass("com.android.server.wm.Task", lpparam.classLoader)
            XposedBridge.hookAllMethods(taskClass, "moveTaskToFront", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (SystemClock.uptimeMillis() > pendingGeminiFreeformUntilMs) return
                    val task = param.thisObject ?: return
                    val pkg = extractTaskPackage(task) ?: return
                    if (pkg != GOOGLE_APP_PKG) return

                    val currentMode = runCatching {
                        XposedHelpers.callMethod(task, "getWindowingMode") as? Int
                    }.getOrNull() ?: return

                    if (currentMode != WINDOWING_MODE_FREEFORM) {
                        runCatching {
                            XposedHelpers.callMethod(task, "setWindowingMode", WINDOWING_MODE_FREEFORM)
                            XposedHelpers.callMethod(task, "setBounds", Rect(120, 260, 960, 1520))
                            XposedBridge.log("$TAG: forced existing Gemini Task to freeform")
                        }
                    }
                }
            })
            XposedBridge.log("$TAG: Task.moveTaskToFront Gemini hook installed")
        }.onFailure {
            XposedBridge.log("$TAG: Task.moveTaskToFront hook skipped (${it.message})")
        }
    }

    private fun extractTaskPackage(task: Any): String? {
        runCatching {
            val realAct = XposedHelpers.getObjectField(task, "realActivity") as? ComponentName
            if (realAct != null) return realAct.packageName
        }
        runCatching {
            val origAct = XposedHelpers.getObjectField(task, "origActivity") as? ComponentName
            if (origAct != null) return origAct.packageName
        }
        runCatching {
            val baseIntent = XposedHelpers.getObjectField(task, "intent") as? Intent
            val pkg = baseIntent?.`package` ?: baseIntent?.component?.packageName
            if (!pkg.isNullOrBlank()) return pkg
        }
        return null
    }

    private fun createMiuiFreeformOptions(targetPkg: String): ActivityOptions? {
        val ctx = wmsContext ?: return null
        return runCatching {
            val clazz = Class.forName("android.util.MiuiMultiWindowUtils")
            clazz.getMethod(
                "getActivityOptions",
                Context::class.java,
                String::class.java,
                Boolean::class.javaPrimitiveType
            ).invoke(null, ctx, targetPkg, true) as? ActivityOptions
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
                options.launchBounds = Rect(120, 260, 960, 1520)
            }
        }
    }

    private fun hookBackgroundActivityStart(lpparam: XC_LoadPackage.LoadPackageParam) {
        runCatching {
            val balClass = XposedHelpers.findClass(
                "com.android.server.wm.BackgroundActivityStartController",
                lpparam.classLoader
            )

            XposedBridge.hookAllMethods(balClass, "shouldAbortBackgroundActivityStart", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (argsMentionHyperPortalOrGeminiRelay(param.args)) {
                        param.result = false
                    }
                }
            })

            XposedBridge.hookAllMethods(balClass, "checkBackgroundActivityStart", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!argsMentionHyperPortalOrGeminiRelay(param.args)) return
                    val method = param.method as? java.lang.reflect.Method ?: return
                    val returnType = method.returnType
                    when {
                        returnType == Int::class.javaPrimitiveType || returnType == Int::class.javaObjectType -> {
                            param.result = 2
                        }

                        returnType.name.endsWith("BalVerdict") -> {
                            val verdict = listOf("ALLOW_PRIVILEGED", "ALLOW_BY_DEFAULT", "ALLOW_BY_OPT_IN")
                                .firstNotNullOfOrNull { fieldName ->
                                    runCatching {
                                        XposedHelpers.getStaticObjectField(returnType, fieldName)
                                    }.getOrNull()
                                } ?: returnType.fields.firstOrNull { field ->
                                java.lang.reflect.Modifier.isStatic(field.modifiers) &&
                                    field.type == returnType &&
                                    field.name.startsWith("ALLOW_")
                            }?.let { field ->
                                runCatching { field.get(null) }.getOrNull()
                            }
                            if (verdict != null) {
                                param.result = verdict
                            }
                        }
                    }
                }
            })
            XposedBridge.log("$TAG: BackgroundActivityStartController hook installed")
        }.onFailure {
            XposedBridge.log("$TAG: BAL hook skipped (${it.message})")
        }
    }

    private fun hookAppsFilter(lpparam: XC_LoadPackage.LoadPackageParam) {
        val candidates = listOf(
            "com.android.server.pm.AppsFilterBase",
            "com.android.server.pm.AppsFilterImpl"
        )
        for (className in candidates) {
            val hooked = runCatching {
                val clazz = XposedHelpers.findClass(className, lpparam.classLoader)
                XposedBridge.hookAllMethods(clazz, "shouldFilterApplication", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (param.result == true && argsTargetHyperPortalPackage(param.args)) {
                            param.result = false
                        }
                    }
                })
                XposedBridge.log("$TAG: $className visibility hook installed")
                true
            }.getOrDefault(false)
            if (hooked) break
        }
    }

    private fun hookPointerSessionBridge(lpparam: XC_LoadPackage.LoadPackageParam) {
        runCatching {
            val wmsClass = XposedHelpers.findClass(
                "com.android.server.wm.WindowManagerService",
                lpparam.classLoader
            )
            XposedBridge.hookAllMethods(wmsClass, "systemReady", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val wms = param.thisObject ?: return
                    wmsContext = runCatching {
                        XposedHelpers.getObjectField(wms, "mContext") as? Context
                    }.getOrNull()
                }
            })
        }.onFailure {
            XposedBridge.log("$TAG: WMS context hook skipped (${it.message})")
        }

        hookMiuiGestureDispatcher(lpparam)

        runCatching {
            val amsClass = XposedHelpers.findClass(
                "com.android.server.am.ActivityManagerService",
                lpparam.classLoader
            )
            XposedBridge.hookAllMethods(amsClass, "broadcastIntentWithFeature", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val intent = param.args?.firstOrNull { it is Intent } as? Intent ?: return
                    if (intent.action != ACTION_POINTER_SESSION) return
                    val active = intent.getBooleanExtra("active", false)
                    val pilfer = intent.getBooleanExtra("pilfer", true)
                    val requireFingerDown = intent.getBooleanExtra("require_finger_down", false)
                    if (active) {
                        val messenger = extractMessenger(intent)
                        if (requireFingerDown && !isFingerDown) {
                            activePointerMessenger = null
                            if (messenger != null) {
                                runCatching {
                                    messenger.send(Message.obtain(null, MotionEvent.ACTION_UP, 0, 0))
                                }
                            }
                        } else {
                            activePointerMessenger = messenger
                            XposedBridge.log("$TAG: pointer session started (messenger=${messenger != null}, pilfer=$pilfer)")
                            if (pilfer) {
                                pilferActiveGesture()
                            }
                        }
                    } else {
                        activePointerMessenger = null
                    }
                    param.result = 0
                }
            })
            XposedBridge.log("$TAG: AMS pointer session hook installed")
        }.onFailure {
            XposedBridge.log("$TAG: AMS pointer session hook skipped (${it.message})")
        }
    }

    private fun hookMiuiGestureDispatcher(lpparam: XC_LoadPackage.LoadPackageParam) {
        val miuiHooked = runCatching {
            val dispatcherClass = XposedHelpers.findClass(
                "com.miui.server.input.gesture.MiuiGestureEventDispatcher",
                lpparam.classLoader
            )
            XposedBridge.hookAllMethods(dispatcherClass, "onInputEvent", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val event = param.args?.firstOrNull() as? MotionEvent ?: return
                    val chName = runCatching {
                        val ch = XposedHelpers.getObjectField(param.thisObject, "mInputChannel")
                        ch?.let { XposedHelpers.callMethod(it, "getName") as? String }
                    }.getOrNull()
                    if (chName != null && chName.endsWith("-1")) return
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> isFingerDown = true
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> isFingerDown = false
                    }
                    if (activePointerMessenger == null) return
                    dispatchGlobalPointerEvent(event)
                }
            })
            XposedBridge.log("$TAG: MiuiGestureEventDispatcher.onInputEvent hook installed")
            true
        }.getOrDefault(false)

        if (miuiHooked) return

        runCatching {
            val pedClass = XposedHelpers.findClass(
                "com.android.server.wm.PointerEventDispatcher",
                lpparam.classLoader
            )
            XposedBridge.hookAllMethods(pedClass, "onInputEvent", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val event = param.args?.firstOrNull() as? MotionEvent ?: return
                    val chName = runCatching {
                        val ch = XposedHelpers.getObjectField(param.thisObject, "mInputChannel")
                        ch?.let { XposedHelpers.callMethod(it, "getName") as? String }
                    }.getOrNull()
                    if (chName != null && (chName.endsWith("1") || chName.endsWith("Overlay1"))) return
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> isFingerDown = true
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> isFingerDown = false
                    }
                    if (activePointerMessenger == null) return
                    dispatchGlobalPointerEvent(event)
                }
            })
            XposedBridge.log("$TAG: PointerEventDispatcher.onInputEvent fallback hook installed")
        }.onFailure {
            XposedBridge.log("$TAG: pointer dispatcher hook failed: ${it.message}")
        }
    }

    private fun pilferActiveGesture() {
        val cl = systemClassLoader ?: return
        val identity = Binder.clearCallingIdentity()
        try {
            val primaryOk = runCatching {
                val holderClass = XposedHelpers.findClass(
                    "com.miui.server.input.gesture.MiuiGestureMonitor\$MiuiGestureMonitorHolder",
                    cl
                )
                val holder = XposedHelpers.callStaticMethod(holderClass, "getMiuiGestureMonitorHolder", 0)
                    ?: error("holder null")
                XposedHelpers.callMethod(holder, "pilferPointers")
                XposedBridge.log("$TAG: pilfered active gesture via MiuiGestureMonitor(0)")
                true
            }.getOrDefault(false)

            if (!primaryOk) {
                runCatching {
                    val monitorClass = XposedHelpers.findClass(
                        "com.miui.server.input.gesture.MiuiGestureMonitor",
                        cl
                    )
                    val monitor = XposedHelpers.getStaticObjectField(monitorClass, "sMiuiGestureMonitor")
                        ?: wmsContext?.let { XposedHelpers.callStaticMethod(monitorClass, "getInstance", it) }
                        ?: error("MiuiGestureMonitor null")
                    XposedHelpers.callMethod(monitor, "pilferPointers", 0)
                    XposedBridge.log("$TAG: pilfered active gesture via MiuiGestureMonitor(0)")
                }.onFailure {
                    XposedBridge.log("$TAG: pilferActiveGesture failed: ${it.message}")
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

    private fun argsMentionHyperPortalOrGeminiRelay(args: Array<Any?>?): Boolean {
        if (args == null) return false
        val relayActive = SystemClock.uptimeMillis() <= pendingGeminiFreeformUntilMs
        return args.any { arg ->
            when (arg) {
                is String -> arg == HYPER_PORTAL_PKG || (relayActive && arg == BARD_PKG)
                is Intent -> arg.`package` == HYPER_PORTAL_PKG ||
                    arg.component?.packageName == HYPER_PORTAL_PKG ||
                    arg.getBooleanExtra(HyperFreeformLauncher.EXTRA_HYPER_PORTAL_FREEFORM, false) ||
                    (relayActive && (arg.`package` == GOOGLE_APP_PKG || arg.component?.packageName == GOOGLE_APP_PKG))
                else -> false
            }
        }
    }

    private fun argsTargetHyperPortalPackage(args: Array<Any?>?): Boolean {
        if (args == null) return false
        return args.any { arg ->
            if (arg == null) return@any false
            if (arg is String) return@any arg == HYPER_PORTAL_PKG
            val pkg = runCatching { XposedHelpers.callMethod(arg, "getPackageName") as? String }.getOrNull()
            pkg == HYPER_PORTAL_PKG
        }
    }
}
