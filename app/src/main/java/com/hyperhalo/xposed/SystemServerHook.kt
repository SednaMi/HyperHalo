package com.hyperhalo.xposed

import android.app.ActivityOptions
import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.graphics.Region
import android.hardware.HardwareBuffer
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceControl
import android.view.WindowManager
import android.widget.Toast
import com.hyperhalo.BuildConfig
import com.hyperhalo.core.BackdropContrastResolver
import com.hyperhalo.core.HyperFreeformLauncher
import com.hyperhalo.core.NativeSidebarGeometry
import com.hyperhalo.core.PortalBridgeProvider
import com.hyperhalo.core.PortalContentFilter
import com.hyperhalo.overlay.PortalOverlayService
import io.github.libxposed.api.XposedInterface
import java.io.FileOutputStream
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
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
    const val ACTION_STASH_OBSERVER = "com.hyperhalo.INTERNAL_STASH_OBSERVER"
    const val ACTION_CAPTURE_PREFS = "com.hyperhalo.INTERNAL_CAPTURE_PREFS"
    const val KEY_GESTURE_BAR_CAPTURE = "gesture_bar_capture"
    const val KEY_BAROMETER_PRESS_CAPTURE = "barometer_press_capture"
    const val KEY_BAROMETER_THRESHOLD_HPA = "barometer_threshold_hpa"
    const val KEY_BAROMETER_ACTION_MODE = "barometer_action_mode"
    const val ACTION_STASH_TRIGGER_BOUNDS = "com.hyperhalo.INTERNAL_STASH_TRIGGER_BOUNDS"
    const val ACTION_DISMISS_NATIVE_SIDEBAR = "com.hyperhalo.INTERNAL_DISMISS_NATIVE_SIDEBAR"
    const val ACTION_LUMA_WATCH = "com.hyperhalo.INTERNAL_LUMA_WATCH"
    const val ACTION_INJECT_BACK = "com.hyperhalo.INTERNAL_INJECT_BACK"
    const val ACTION_INJECT_SCROLL = "com.hyperhalo.INTERNAL_INJECT_SCROLL"
    const val ACTION_TRANSFER_SECONDARY_TOUCH = "com.hyperhalo.INTERNAL_TRANSFER_SECONDARY_TOUCH"
    const val ACTION_DISMISS_RECENT_APP_POPUP = "com.hyperhalo.INTERNAL_DISMISS_RECENT_APP_POPUP"
    const val ACTION_READ_HYPERHALO_LOGCAT = "com.hyperhalo.INTERNAL_READ_HYPERHALO_LOGCAT"
    const val ACTION_SCHEDULE_TEMP_MEDIA_CLEANUP = "com.hyperhalo.INTERNAL_SCHEDULE_TEMP_MEDIA_CLEANUP"
    const val ACTION_HOST_BRIDGE_CALL = "com.hyperhalo.INTERNAL_HOST_BRIDGE_CALL"
    const val ACTION_REPLAY_HOST_MESSENGER = "com.hyperhalo.INTERNAL_REPLAY_HOST_MESSENGER"

    const val KEY_RELAY_METHOD = "relay_method"
    const val KEY_RELAY_ARG = "relay_arg"
    const val KEY_RELAY_EXTRAS = "relay_extras"
    const val KEY_RELAY_WITH_PFD = "relay_with_pfd"
    const val KEY_RELAY_PFD = "relay_pfd"
    const val KEY_RELAY_REPLY_BUNDLE = "relay_reply_bundle"

    const val MSG_SIDEBAR_SHOWN = 101
    const val MSG_SIDEBAR_HIDDEN = 102
    const val MSG_OPEN_TRANSFER_STATION = 103
    const val MSG_LUMA_SAMPLE = 201
    const val MSG_SECONDARY_TAP = 1001
    const val MSG_SECONDARY_SWIPE_START = 1002
    const val MSG_SECONDARY_SWIPE_MOVE = 1003
    const val MSG_SECONDARY_SWIPE_END = 1004
    const val MSG_SECONDARY_SWIPE_CANCEL = 1005
    const val MSG_TRANSFER_RESULT = 1006
    const val MSG_BAROMETER_COLLECT = 1007
    const val MSG_BAROMETER_REPRESS_PROGRESS = 1008
    const val MSG_BAROMETER_REPRESS_CANCEL = 1009
    const val MSG_LOGCAT_RESULT = 5101
    const val MSG_BRIDGE_CALL_REPLY = 5201

    internal const val BAROMETER_SAMPLING_PERIOD_US = 10_000

    private data class CachedHostMessenger(
        val messenger: Messenger,
        val isResumed: Boolean,
        val updatedAtMs: Long
    )

    internal data class AppWindowCandidate(
        val identityHash: Int,
        val type: Int,
        val flags: Int,
        val isFocused: Boolean = false
    )

    private val ALLOWED_HOST_RELAY_METHODS = setOf(
        PortalBridgeProvider.METHOD_REGISTER_HOST_MESSENGER,
        PortalBridgeProvider.METHOD_COLLECT_ITEM,
        PortalBridgeProvider.METHOD_ALLOC_CAPTURE,
        PortalBridgeProvider.METHOD_OPEN_PORTAL,
        PortalBridgeProvider.METHOD_BEGIN_RECENT_MEDIA,
        PortalBridgeProvider.METHOD_ABORT_RECENT_MEDIA,
        PortalBridgeProvider.METHOD_CLEAR_RECENT_MEDIA,
        PortalBridgeProvider.METHOD_CACHE_RECENT_MEDIA,
        PortalBridgeProvider.METHOD_BAROMETER_DIRECT_CAPTURE_MISS
    )

    internal fun isAllowedHostRelayMethod(method: String?): Boolean =
        method != null && method in ALLOWED_HOST_RELAY_METHODS

    private data class WindowIdentity(
        val pkg: String?,
        val title: String?,
        val windowType: Int,
        val windowGravity: Int
    )

    private data class SidebarWindowSnapshot(
        val winRef: WeakReference<Any>,
        val identity: WindowIdentity,
        val visible: Boolean,
        val alphaVisible: Boolean,
        val touchableWindow: Boolean,
        val frame: NativeSidebarGeometry.ScreenRect?,
        val touchable: NativeSidebarGeometry.ScreenRect?,
        val displayWidth: Int,
        val displayHeight: Int
    )

    private data class PointerSession(
        val sessionId: Long,
        val messenger: Messenger
    )

    private data class LumaWatchEntry(
        val watchId: Int,
        val epoch: Long,
        val sampler: SystemLumaSampler,
        val messenger: Messenger,
        val deathRecipient: IBinder.DeathRecipient?,
        val stopTitle: String = "",
        val stopLayer: SurfaceControl? = null
    )

    private const val MAX_LUMA_WATCHES = 16
    private const val MAX_OCR_IMAGE_BYTES = 8 * 1024 * 1024
    private const val MAX_OCR_SIDE = 1600
    private const val MAX_OCR_PIXELS = 1600 * 1600
    private const val SYSTEM_OCR_HARD_TIMEOUT_MS = 6_000L
    private const val HYPER_HALO_UID_TTL_MS = 60_000L

    private fun newDaemonSingleThreadExecutor(name: String) =
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, name).apply { isDaemon = true }
        }

    private val ocrExecutor = newDaemonSingleThreadExecutor("HyperHalo-OCR")
    private val lumaExecutor = newDaemonSingleThreadExecutor("HyperHalo-Luma")
    private val lumaWatchExecutor = newDaemonSingleThreadExecutor("HyperHalo-LumaWatch")
    private val inputInjectExecutor = newDaemonSingleThreadExecutor("HyperHalo-InputInject")
    private val bridgeIpcExecutor = newDaemonSingleThreadExecutor("HyperHalo-BridgeIPC")
    private val barometerFeedbackExecutor = newDaemonSingleThreadExecutor("HyperHalo-BarometerIPC")
    private val diagnosticExecutor = newDaemonSingleThreadExecutor("HyperHalo-Diag")
    private val hostBridgeRelayExecutor = Executors.newFixedThreadPool(2) { runnable ->
        Thread(runnable, "HyperHalo-HostRelay").apply { isDaemon = true }
    }
    private val cachedHostMessengers = ConcurrentHashMap<String, CachedHostMessenger>()
    private val downBaselineLock = Any()
    private var downBaselineWindowHashes: Set<Int> = emptySet()
    private var downBaselineAtMs: Long = 0L
    private var downBaselineDismissed: Boolean = false
    private var transferMethodLookupDone: Boolean = false
    private var cachedTransferTarget: Any? = null
    private var cachedTransferMethod: Method? = null
    private var cachedTransferPassBool: Boolean = false
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val activeLumaWatches = HashMap<Int, LumaWatchEntry>()
    private val lumaWatchSeq = ConcurrentHashMap<Int, Int>()
    private val lumaClearEpoch = AtomicLong(0L)
    private val pendingTempMediaCleanups = ConcurrentHashMap<String, Runnable>()
    private val logcatInFlight = AtomicBoolean(false)
    private val aicrCtxLock = Any()
    @Volatile
    private var cachedAicrPkgCtx: Context? = null
    @Volatile
    private var cachedAicrVersionCode: Long = -1L
    @Volatile
    private var cachedAicrLastUpdateTime: Long = -1L

    @Volatile
    private var lumaSamplerUnavailable: Boolean = false

    @Volatile
    private var cachedInputManager: Any? = null
    @Volatile
    private var cachedInjectInputMethod: Method? = null
    @Volatile
    private var inputMgrLookupDone: Boolean = false

    private fun executeSafe(executor: Executor, label: String, block: () -> Unit) {
        executor.execute {
            try {
                block()
            } catch (t: Throwable) {
                runCatching {
                    xposedRef?.let {
                        XposedReflect.logWarn(it, TAG, "$label failed: ${t.javaClass.simpleName}: ${t.message}")
                    }
                }
            }
        }
    }

    @Volatile
    private var pendingGeminiFreeformUntilMs: Long = 0L
    @Volatile
    private var cachedActReqClass: Class<*>? = null
    @Volatile
    private var cachedActReqCallingPkgField: java.lang.reflect.Field? = null
    @Volatile
    private var cachedActReqIntentField: java.lang.reflect.Field? = null
    @Volatile
    private var cachedDisplayW: Int = 0
    @Volatile
    private var cachedDisplayH: Int = 0
    @Volatile
    private var cachedDisplayDensity: Float = 0f
    @Volatile
    private var cachedDisplayBoundsAtMs: Long = 0L
    @Volatile
    private var cachedBarometerSm: SensorManager? = null
    @Volatile
    private var cachedBarometerSensor: Sensor? = null
    @Volatile
    private var cachedBarometerSensorResolved: Boolean = false
    @Volatile
    private var cachedVibratorResolved: Boolean = false
    @Volatile
    private var cachedVibrator: Vibrator? = null

    private val pointerSessionSeq = AtomicLong(0L)
    private val activePointerSessionRef = AtomicReference<PointerSession?>(null)
    private val activeStashMessengerRef = AtomicReference<Messenger?>(null)
    private val stashDeathLock = Any()
    private var activeStashDeathRecipient: Pair<IBinder, IBinder.DeathRecipient>? = null

    @Volatile
    private var stashActiveHint: Boolean = false

    @Volatile
    private var stashLikelyHasItems: Boolean = false

    @Volatile
    private var wmsInstanceRef: WeakReference<Any>? = null

    @Volatile
    private var activeNativeSidebarRef: WeakReference<Any>? = null

    @Volatile
    private var lastSidebarVisible: Boolean = false

    @Volatile
    private var lastSidebarRect: NativeSidebarGeometry.ScreenRect? = null

    @Volatile
    private var lastSidebarNotifyMs: Long = 0L

    private val sidebarCheckLock = Any()
    private val sidebarCheckPending = AtomicBoolean(false)
    private var sidebarCheckFirstScheduledMs: Long = 0L

    private val sidebarMidRescanRunnable = Runnable {
        executeSafe(bridgeIpcExecutor, "sidebarMidRescan") {
            scanCurrentNativeSidebar(wmsInstanceRef?.get())
        }
    }

    @Volatile
    private var lastEdgeTouchSide: Int = 0

    @Volatile
    private var lastEdgeTouchY: Int = -1

    @Volatile
    private var lastEdgeTouchUptimeMs: Long = 0L

    @Volatile
    private var lastForegroundUserAppPkg: String = ""

    @Volatile
    private var lastSyntheticMoveMs: Long = 0L

    @Volatile
    private var activeTriggerBounds: Rect? = null

    @Volatile
    private var triggerTapDown: Boolean = false

    @Volatile
    private var triggerDownX: Float = 0f

    @Volatile
    private var triggerDownY: Float = 0f

    @Volatile
    private var triggerDownMs: Long = 0L

    private val sidebarRescanRunnable = Runnable {
        executeSafe(bridgeIpcExecutor, "sidebarRescan") {
            scanCurrentNativeSidebar(wmsInstanceRef?.get())
        }
    }

    private val sidebarLateRescanRunnable = Runnable {
        executeSafe(bridgeIpcExecutor, "sidebarLateRescan") {
            scanCurrentNativeSidebar(wmsInstanceRef?.get())
        }
    }

    private val sidebarCheckRunnable = Runnable {
        synchronized(sidebarCheckLock) {
            sidebarCheckPending.set(false)
            sidebarCheckFirstScheduledMs = 0L
        }
        executeSafe(bridgeIpcExecutor, "sidebarStateCheck") {
            scanCurrentNativeSidebar(wmsInstanceRef?.get())
        }
    }

    @Volatile
    private var activeSystemToastRef: WeakReference<Toast>? = null

    @Volatile
    private var systemClassLoader: ClassLoader? = null

    @Volatile
    private var xposedRef: XposedInterface? = null

    @Volatile
    private var wmsContext: Context? = null

    @Volatile
    private var cachedDisplayWidthPx: Int = 0

    @Volatile
    private var lastMoveDispatchMs: Long = 0L

    @Volatile
    private var lastMoveEventTime: Long = -1L

    @Volatile
    private var primaryDragPointerId: Int = -1

    @Volatile
    private var primaryLastX: Float = -1f

    @Volatile
    private var primaryLastY: Float = -1f

    @Volatile
    private var secondaryTapPointerId: Int = -1

    @Volatile
    private var secondaryBarometerConsumed: Boolean = false

    @Volatile
    private var secondaryDownX: Float = 0f

    @Volatile
    private var secondaryDownY: Float = 0f

    @Volatile
    private var secondaryDownMs: Long = 0L

    @Volatile
    private var secondaryMovedTooFar: Boolean = false

    @Volatile
    private var secondarySwiping: Boolean = false

    @Volatile
    private var secondaryLastX: Float = 0f

    @Volatile
    private var secondaryLastY: Float = 0f

    @Volatile
    private var lastSecondaryMoveDispatchMs: Long = 0L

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
    private var allowedMiuiDispatcher: WeakReference<Any>? = null

    @Volatile
    private var ignoredMiuiDispatcher: WeakReference<Any>? = null

    @Volatile
    private var allowedPedDispatcher: WeakReference<Any>? = null

    @Volatile
    private var ignoredPedDispatcher: WeakReference<Any>? = null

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

    @Volatile
    private var xposedInstance: XposedInterface? = null
    private val gestureBarLock = Any()
    private val gestureBarTracker = GestureBarHoldTracker(
        graceMs = 110L,
        transitionDurationMs = 290L
    )
    @Volatile
    private var gestureBarGraceRunnable: Runnable? = null
    @Volatile
    private var gestureBarHoldCompleteRunnable: Runnable? = null
    @Volatile
    private var gestureBarTransitionSent: Boolean = false
    @Volatile
    private var gestureBarLastTriggerUptimeMs: Long = 0L

    @Volatile
    private var gestureBarCaptureEnabled: Boolean = true
    private val barometerLock = Any()
    private val barometerTracker = BarometerPressTracker()
    private val barometerRepressTracker = BarometerRepressTracker()
    @Volatile
    private var barometerPressCaptureEnabled: Boolean = false
    @Volatile
    private var barometerThresholdHpa: Float = BarometerPressTracker.DEFAULT_THRESHOLD_HPA
    @Volatile
    private var barometerActionMode: String = BarometerPressTracker.MODE_REGION_CAPTURE
    @Volatile
    private var barometerSensorRegistered: Boolean = false
    @Volatile
    private var barometerSamplingForRepress: Boolean = false
    @Volatile
    private var barometerSamplingGeneration: Int = 0
    @Volatile
    private var barometerTimeoutRunnable: Runnable? = null
    @Volatile
    private var barometerRepressArmRunnable: Runnable? = null
    @Volatile
    private var barometerSensorManagerRef: WeakReference<SensorManager>? = null
    @Volatile
    private var barometerFeedbackActiveGen: Int = 0
    @Volatile
    private var barometerFeedbackSourcePkg: String = ""
    @Volatile
    private var barometerRepressFeedbackGen: Int = 0

    private sealed class PendingBarometerFeedback {
        data class Progress(
            val generation: Int,
            val progress: Float,
            val x: Float,
            val y: Float,
            val sourcePkg: String
        ) : PendingBarometerFeedback()

        data class Cancel(
            val generation: Int,
            val animate: Boolean
        ) : PendingBarometerFeedback()
    }

    private val pendingBarometerFeedbackRef = AtomicReference<PendingBarometerFeedback?>(null)
    private val barometerFeedbackDrainScheduled = AtomicBoolean(false)

    private fun scheduleBarometerFeedbackDrain() {
        if (!barometerFeedbackDrainScheduled.compareAndSet(false, true)) return
        executeSafe(barometerFeedbackExecutor, "barometerFeedbackDrain") {
            try {
                while (true) {
                    val item = pendingBarometerFeedbackRef.getAndSet(null) ?: break
                    val ctx = wmsContext ?: resolveSystemContext() ?: continue
                    val identity = Binder.clearCallingIdentity()
                    try {
                        when (item) {
                            is PendingBarometerFeedback.Progress -> {
                                val extras = Bundle().apply {
                                    putFloat(PortalBridgeProvider.KEY_PRESS_PROGRESS, item.progress)
                                    putFloat(PortalOverlayService.EXTRA_TOUCH_X, item.x)
                                    putFloat(PortalOverlayService.EXTRA_TOUCH_Y, item.y)
                                    putInt(PortalBridgeProvider.KEY_PRESS_GENERATION, item.generation)
                                    putBoolean(PortalBridgeProvider.KEY_IS_REPRESS, false)
                                    if (item.sourcePkg.isNotBlank()) {
                                        putString(PortalOverlayService.EXTRA_SOURCE_PKG, item.sourcePkg)
                                    }
                                }
                                val res = runCatching {
                                    ctx.contentResolver.call(
                                        PortalBridgeProvider.CONTENT_URI,
                                        PortalBridgeProvider.METHOD_BAROMETER_PRESS_FEEDBACK,
                                        null,
                                        extras
                                    )
                                }.getOrNull()
                                if (res?.getBoolean(PortalBridgeProvider.KEY_ALLOWED, true) == false &&
                                    barometerFeedbackActiveGen == item.generation
                                ) {
                                    barometerFeedbackActiveGen = 0
                                }
                            }
                            is PendingBarometerFeedback.Cancel -> {
                                val extras = Bundle().apply {
                                    putInt(PortalBridgeProvider.KEY_PRESS_GENERATION, item.generation)
                                    putBoolean(PortalBridgeProvider.KEY_ANIMATE, item.animate)
                                }
                                runCatching {
                                    ctx.contentResolver.call(
                                        PortalBridgeProvider.CONTENT_URI,
                                        PortalBridgeProvider.METHOD_BAROMETER_PRESS_CANCEL,
                                        null,
                                        extras
                                    )
                                }
                            }
                        }
                    } finally {
                        Binder.restoreCallingIdentity(identity)
                    }
                }
            } finally {
                barometerFeedbackDrainScheduled.set(false)
                if (pendingBarometerFeedbackRef.get() != null) {
                    scheduleBarometerFeedbackDrain()
                }
            }
        }
    }

    private fun enqueueBarometerPressProgress(
        generation: Int,
        progress: Float,
        x: Float,
        y: Float,
        sourcePkg: String
    ) {
        barometerFeedbackActiveGen = generation
        pendingBarometerFeedbackRef.set(
            PendingBarometerFeedback.Progress(
                generation = generation,
                progress = progress,
                x = x,
                y = y,
                sourcePkg = sourcePkg
            )
        )
        scheduleBarometerFeedbackDrain()
    }

    private fun enqueueBarometerPressCancelIfNeeded(animate: Boolean = true) {
        val gen = barometerFeedbackActiveGen
        if (gen == 0) return
        barometerFeedbackActiveGen = 0
        barometerFeedbackSourcePkg = ""
        pendingBarometerFeedbackRef.set(PendingBarometerFeedback.Cancel(gen, animate))
        scheduleBarometerFeedbackDrain()
    }

    private fun sendRepressFeedbackProgress(
        session: PointerSession,
        generation: Int,
        progress: Float,
        x: Float,
        y: Float,
        isSecondary: Boolean
    ) {
        barometerRepressFeedbackGen = generation
        val msg = Message.obtain(
            null,
            MSG_BAROMETER_REPRESS_PROGRESS,
            x.roundToInt(),
            y.roundToInt()
        ).apply {
            data = Bundle().apply {
                putFloat(PortalBridgeProvider.KEY_PRESS_PROGRESS, progress)
                putInt(PortalBridgeProvider.KEY_PRESS_GENERATION, generation)
                putBoolean(PortalBridgeProvider.KEY_IS_SECONDARY, isSecondary)
            }
        }
        runCatching { session.messenger.send(msg) }.onFailure {
            activePointerSessionRef.compareAndSet(session, null)
            cancelBarometerRepressTracking()
        }
    }

    private fun sendRepressFeedbackCancelIfNeeded(animate: Boolean = true) {
        val gen = barometerRepressFeedbackGen
        if (gen == 0) return
        barometerRepressFeedbackGen = 0
        val session = activePointerSessionRef.get() ?: return
        if (session.messenger.binder?.isBinderAlive != true) return
        val msg = Message.obtain(
            null,
            MSG_BAROMETER_REPRESS_CANCEL,
            gen,
            if (animate) 1 else 0
        )
        runCatching { session.messenger.send(msg) }.onFailure {
            activePointerSessionRef.compareAndSet(session, null)
            cancelBarometerRepressTracking()
        }
    }
    private fun performBarometerPressHaptic(ctx: Context, heavy: Boolean) {
        val vibrator = if (cachedVibratorResolved) {
            cachedVibrator
        } else {
            val resolved = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    (ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
                } else {
                    @Suppress("DEPRECATION")
                    ctx.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                }
            }.getOrNull()
            cachedVibrator = resolved
            cachedVibratorResolved = true
            resolved
        } ?: return
        val identity = Binder.clearCallingIdentity()
        try {
            val effect = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                VibrationEffect.createPredefined(
                    if (heavy) VibrationEffect.EFFECT_HEAVY_CLICK else VibrationEffect.EFFECT_CLICK
                )
            } else {
                VibrationEffect.createOneShot(if (heavy) 20L else 12L, if (heavy) 210 else 150)
            }
            runCatching { vibrator.vibrate(effect) }
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    private val barometerSensorListener = object : SensorEventListener {
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

        override fun onSensorChanged(event: SensorEvent) {
            if (!barometerPressCaptureEnabled || event.values.isEmpty()) return
            val hPa = event.values[0]
            val nowMs = SystemClock.uptimeMillis()
            if (barometerSamplingForRepress) {
                val repressAction = synchronized(barometerLock) {
                    barometerRepressTracker.onPressureSample(
                        generation = barometerSamplingGeneration,
                        hPa = hPa,
                        thresholdHpa = barometerThresholdHpa,
                        nowMs = nowMs
                    )
                }
                when (repressAction) {
                    is BarometerRepressTracker.Action.PressProgress -> {
                        val session = activePointerSessionRef.get()
                        if (session != null && session.messenger.binder?.isBinderAlive == true) {
                            sendRepressFeedbackProgress(
                                session = session,
                                generation = repressAction.generation,
                                progress = repressAction.progress,
                                x = repressAction.x,
                                y = repressAction.y,
                                isSecondary = repressAction.isSecondary
                            )
                        } else {
                            cancelBarometerRepressTracking()
                        }
                    }
                    is BarometerRepressTracker.Action.PressCancel -> {
                        sendRepressFeedbackCancelIfNeeded(animate = true)
                    }
                    is BarometerRepressTracker.Action.StopSampling -> {
                        sendRepressFeedbackCancelIfNeeded(animate = true)
                        stopBarometerSampling()
                    }
                    is BarometerRepressTracker.Action.FireCollect -> {
                        barometerRepressFeedbackGen = 0
                        stopBarometerSampling()
                        val session = activePointerSessionRef.get()
                        if (session != null && session.messenger.binder?.isBinderAlive == true) {
                            (wmsContext ?: resolveSystemContext())?.let { vibCtx ->
                                performBarometerPressHaptic(vibCtx, heavy = true)
                            }
                            val msgWhat = if (repressAction.isSecondary) {
                                secondaryBarometerConsumed = true
                                MSG_SECONDARY_TAP
                            } else {
                                MSG_BAROMETER_COLLECT
                            }
                            xposedInstance?.let {
                                XposedReflect.logInfo(
                                    it,
                                    TAG,
                                    "barometer repress collect fired delta=${"%.2f".format(repressAction.deltaHpa)}hPa secondary=${repressAction.isSecondary}"
                                )
                            }
                            val msg = Message.obtain(
                                null,
                                msgWhat,
                                repressAction.x.roundToInt(),
                                repressAction.y.roundToInt()
                            )
                            runCatching { session.messenger.send(msg) }.onFailure {
                                activePointerSessionRef.compareAndSet(session, null)
                                cancelBarometerRepressTracking()
                            }
                            scheduleBarometerRepressArmCheck()
                        } else {
                            cancelBarometerRepressTracking()
                        }
                    }
                    is BarometerRepressTracker.Action.StartSampling,
                    is BarometerRepressTracker.Action.None -> Unit
                }
                return
            }
            val action = synchronized(barometerLock) {
                barometerTracker.onPressureSample(
                    generation = barometerSamplingGeneration,
                    hPa = hPa,
                    thresholdHpa = barometerThresholdHpa,
                    nowMs = nowMs
                )
            }
            when (action) {
                is BarometerPressTracker.Action.PressProgress -> {
                    if (action.isInitial) {
                        val curCtx = wmsContext ?: resolveSystemContext()
                        val curKm = curCtx?.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
                        val curTopPkg = resolveTopFocusedPackage()
                        val allowed = curCtx != null &&
                            curKm?.isKeyguardLocked != true &&
                            curTopPkg != HYPER_HALO_PKG &&
                            !overlayBackInterceptActive &&
                            activePointerSessionRef.get() == null &&
                            !isInputMethodVisible() &&
                            nowMs - gestureBarLastTriggerUptimeMs >= 900L
                        if (allowed) {
                            barometerFeedbackSourcePkg = curTopPkg
                            enqueueBarometerPressProgress(
                                generation = action.generation,
                                progress = action.progress,
                                x = action.anchorX,
                                y = action.anchorY,
                                sourcePkg = curTopPkg
                            )
                        } else {
                            barometerFeedbackSourcePkg = ""
                        }
                    } else if (barometerFeedbackActiveGen == action.generation) {
                        enqueueBarometerPressProgress(
                            generation = action.generation,
                            progress = action.progress,
                            x = action.anchorX,
                            y = action.anchorY,
                            sourcePkg = barometerFeedbackSourcePkg
                        )
                    }
                }
                is BarometerPressTracker.Action.PressCancel -> {
                    enqueueBarometerPressCancelIfNeeded(animate = true)
                }
                is BarometerPressTracker.Action.StopSampling -> {
                    enqueueBarometerPressCancelIfNeeded(animate = true)
                    stopBarometerSampling()
                }
                is BarometerPressTracker.Action.FireTrigger -> {
                    stopBarometerSampling()
                    val curCtx = wmsContext ?: resolveSystemContext() ?: run {
                        enqueueBarometerPressCancelIfNeeded(animate = true)
                        return
                    }
                    val curKm = curCtx.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
                    val curTopPkg = resolveTopFocusedPackage()
                    if (curKm?.isKeyguardLocked == true ||
                        curTopPkg == HYPER_HALO_PKG ||
                        overlayBackInterceptActive ||
                        activePointerSessionRef.get() != null ||
                        isInputMethodVisible() ||
                        nowMs - gestureBarLastTriggerUptimeMs < 900L
                    ) {
                        enqueueBarometerPressCancelIfNeeded(animate = true)
                        return
                    }
                    barometerFeedbackActiveGen = 0
                    barometerFeedbackSourcePkg = ""
                    val queued = pendingBarometerFeedbackRef.get()
                    if (queued is PendingBarometerFeedback.Progress) {
                        pendingBarometerFeedbackRef.compareAndSet(queued, null)
                    }
                    gestureBarLastTriggerUptimeMs = nowMs
                    performBarometerPressHaptic(curCtx, heavy = true)
                    val actionMode = barometerActionMode
                    xposedInstance?.let {
                        XposedReflect.logInfo(
                            it,
                            TAG,
                            "barometer press trigger fired delta=${"%.2f".format(action.deltaHpa)}hPa mode=$actionMode top=$curTopPkg"
                        )
                        pilferActiveGesture(it)
                    }
                    if (actionMode == BarometerPressTracker.MODE_DIRECT_CAPTURE) {
                        triggerBarometerDirectCaptureFromHook(curTopPkg, action.anchorX, action.anchorY, allowRegionFallback = true)
                    } else {
                        triggerGestureBarScreenCaptureFromHook()
                    }
                }
                is BarometerPressTracker.Action.StartSampling,
                is BarometerPressTracker.Action.None -> Unit
            }
        }
    }
    @Volatile
    private var overlayBackInterceptActive: Boolean = false
    @Volatile
    private var overlayBackInterceptUpdatedAtMs: Long = 0L
    @Volatile
    private var lastSelfInjectBackUptimeMs: Long = 0L

    private var edgeBackActive = false
    private var edgeBackFromLeft = true
    private var edgeBackStartX = 0f
    private var edgeBackStartY = 0f

    internal fun shouldTriggerOverlayEdgeBack(
        fromLeft: Boolean,
        startX: Float,
        startY: Float,
        curX: Float,
        curY: Float,
        triggerPx: Float
    ): Boolean {
        val inwardDx = if (fromLeft) curX - startX else startX - curX
        val absDy = kotlin.math.abs(curY - startY)
        return inwardDx >= triggerPx && inwardDx > absDy * 1.3f
    }

    private fun handleOverlayEdgeBackGesture(
        xposed: XposedInterface,
        event: MotionEvent,
        screenW: Int,
        screenH: Int,
        density: Float
    ) {
        if (!overlayBackInterceptActive || activePointerSessionRef.get() != null) {
            edgeBackActive = false
            return
        }
        if (screenW <= 0 || screenH <= 0) return
        val edgeZonePx = 28f * density
        val triggerPx = 28f * density
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (event.pointerCount != 1) {
                    edgeBackActive = false
                    return
                }
                val x = rawXAt(event, 0)
                val y = rawYAt(event, 0)
                val inSafeVertical = y in (screenH * 0.10f)..(screenH * 0.88f)
                when {
                    inSafeVertical && x <= edgeZonePx -> {
                        edgeBackActive = true
                        edgeBackFromLeft = true
                        edgeBackStartX = x
                        edgeBackStartY = y
                    }
                    inSafeVertical && x >= screenW - edgeZonePx -> {
                        edgeBackActive = true
                        edgeBackFromLeft = false
                        edgeBackStartX = x
                        edgeBackStartY = y
                    }
                    else -> edgeBackActive = false
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (!edgeBackActive || event.pointerCount != 1) {
                    edgeBackActive = false
                    return
                }
                val x = rawXAt(event, 0)
                val y = rawYAt(event, 0)
                if (shouldTriggerOverlayEdgeBack(edgeBackFromLeft, edgeBackStartX, edgeBackStartY, x, y, triggerPx)) {
                    edgeBackActive = false
                    dispatchOverlayBackDismissAsync(xposed)
                }
            }
            MotionEvent.ACTION_POINTER_DOWN,
            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_CANCEL -> {
                edgeBackActive = false
            }
        }
    }
    @Volatile
    private var lastOverlayBackDispatchUptimeMs: Long = 0L

    internal fun shouldInterceptOverlayBackKey(
        overlayActive: Boolean,
        updatedAtMs: Long,
        nowMs: Long,
        lastSelfInjectMs: Long,
        keyCode: Int
    ): Boolean {
        if (keyCode != KeyEvent.KEYCODE_BACK || !overlayActive) return false
        if (lastSelfInjectMs > 0L && (nowMs - lastSelfInjectMs) < 180L) return false
        val age = nowMs - updatedAtMs
        return age in 0L..120_000L
    }

    internal fun isGestureBarLongPressVoiceIntent(
        action: String?,
        componentPkg: String?,
        componentClass: String?,
        triggerType: String?,
        startFromKey: String?
    ): Boolean {
        if (componentPkg != "com.miui.voiceassist" ||
            componentClass != "com.xiaomi.voiceassistant.VoiceService"
        ) {
            return false
        }
        val fromKey = startFromKey?.trim().orEmpty()
        val fromKeyLower = fromKey.lowercase()
        if (fromKeyLower.contains("double_click") ||
            fromKeyLower.contains("power_key") ||
            fromKeyLower.contains("mi_ai_key")
        ) {
            return false
        }
        return triggerType.equals("NavLongPress", ignoreCase = true) ||
            fromKeyLower in setOf(
                "long_press_fullscreen_gesture_line",
                "long_press_full_screen_gesture_line"
            )
    }

    private fun resolveTopFocusedPackage(): String {
        val wms = wmsInstanceRef?.get() ?: return ""
        return withWmsGlobalLock(wms) {
            val focusedWin = runCatching { XposedReflect.callMethod(wms, "getFocusedWindow") }.getOrNull()
                ?: runCatching { XposedReflect.getObjectField(wms, "mCurrentFocus") }.getOrNull()
            if (focusedWin != null) readWindowIdentity(focusedWin).pkg else null
        }.orEmpty()
    }

    private fun isInputMethodVisible(): Boolean {
        val wms = wmsInstanceRef?.get() ?: return false
        return withWmsGlobalLock(wms) {
            val windowMap = XposedReflect.getObjectField(wms, "mWindowMap") as? Map<*, *>
                ?: return@withWmsGlobalLock false
            for (winState in windowMap.values) {
                if (winState == null) continue
                val attrs = runCatching { XposedReflect.getObjectField(winState, "mAttrs") }.getOrNull() ?: continue
                val type = runCatching { XposedReflect.getIntField(attrs, "type") }.getOrDefault(-1)
                if (type != WindowManager.LayoutParams.TYPE_INPUT_METHOD) continue
                if (readWindowVisibility(winState, emptyList()) != 0) continue
                val isVis = runCatching { XposedReflect.callMethod(winState, "isVisible") as? Boolean }.getOrNull()
                if (isVis == true) return@withWmsGlobalLock true
                val hasSurface = runCatching { XposedReflect.getObjectField(winState, "mHasSurface") as? Boolean }.getOrNull()
                if (isVis == null && hasSurface == true) return@withWmsGlobalLock true
            }
            false
        } ?: false
    }

    private fun resolveDisplayMetricsCached(ctx: Context): Triple<Int, Int, Float> {
        val now = SystemClock.uptimeMillis()
        val prevW = cachedDisplayW
        val prevH = cachedDisplayH
        val prevD = cachedDisplayDensity
        if (prevW > 0 && prevH > 0 && prevD > 0f && (now - cachedDisplayBoundsAtMs) in 0L..500L) {
            return Triple(prevW, prevH, prevD)
        }
        val dm = ctx.resources.displayMetrics
        val density = dm.density.coerceAtLeast(1f)
        val maxBounds = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                (ctx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager)
                    ?.maximumWindowMetrics?.bounds
            }.getOrNull()
        } else {
            null
        }
        val rawW = maxBounds?.width()?.takeIf { it > 0 }
            ?: cachedDisplayWidthPx.takeIf { it > 0 }
            ?: dm.widthPixels
        val rawH = maxBounds?.height()?.takeIf { it > 0 }
            ?: dm.heightPixels
        cachedDisplayW = rawW
        cachedDisplayH = rawH
        cachedDisplayDensity = density
        cachedDisplayBoundsAtMs = now
        return Triple(rawW, rawH, density)
    }

    private fun resolveDisplayBoundsPx(ctx: Context): Pair<Int, Int> {
        val (w, h, _) = resolveDisplayMetricsCached(ctx)
        return w to h
    }

    private fun sendGestureBarChargeCancelAsync() {
        executeSafe(bridgeIpcExecutor, "gestureBarChargeCancel") {
            val ctx = wmsContext ?: resolveSystemContext() ?: return@executeSafe
            val identity = Binder.clearCallingIdentity()
            try {
                runCatching {
                    ctx.contentResolver.call(
                        PortalBridgeProvider.CONTENT_URI,
                        PortalBridgeProvider.METHOD_GESTURE_BAR_CHARGE_CANCEL,
                        null,
                        null
                    )
                }.onFailure { err ->
                    xposedInstance?.let {
                        XposedReflect.logWarn(it, TAG, "gestureBar charge_cancel failed: ${err.message}")
                    }
                }
            } finally {
                Binder.restoreCallingIdentity(identity)
            }
        }
    }

    private fun cancelGestureBarHold() {
        val (pendingGrace, pendingHold, shouldCancelCharge) = synchronized(gestureBarLock) {
            val g = gestureBarGraceRunnable
            val h = gestureBarHoldCompleteRunnable
            val sent = gestureBarTransitionSent
            gestureBarGraceRunnable = null
            gestureBarHoldCompleteRunnable = null
            gestureBarTransitionSent = false
            gestureBarTracker.reset()
            Triple(g, h, sent)
        }
        pendingGrace?.let { mainHandler.removeCallbacks(it) }
        pendingHold?.let { mainHandler.removeCallbacks(it) }
        if (shouldCancelCharge) {
            sendGestureBarChargeCancelAsync()
        }
    }

    private fun consumeGestureBarHoldForTrigger() {
        val (pendingGrace, pendingHold) = synchronized(gestureBarLock) {
            val g = gestureBarGraceRunnable
            val h = gestureBarHoldCompleteRunnable
            gestureBarGraceRunnable = null
            gestureBarHoldCompleteRunnable = null
            gestureBarTransitionSent = false
            gestureBarTracker.onTriggerIntercepted()
            g to h
        }
        pendingGrace?.let { mainHandler.removeCallbacks(it) }
        pendingHold?.let { mainHandler.removeCallbacks(it) }
    }

    private fun isTrackingGestureBarHold(): Boolean = gestureBarTracker.isTracking()

    private fun isTrackingBarometerPress(): Boolean = barometerTracker.isTracking()

    private fun startBarometerSampling(
        ctx: Context,
        generation: Int,
        maxHoldMs: Long,
        forRepress: Boolean = false
    ) {
        val sm: SensorManager
        val sensor: Sensor
        if (cachedBarometerSensorResolved) {
            sm = cachedBarometerSm ?: run {
                if (forRepress) cancelBarometerRepressTracking() else cancelBarometerPressTracking()
                return
            }
            sensor = cachedBarometerSensor ?: run {
                if (forRepress) cancelBarometerRepressTracking() else cancelBarometerPressTracking()
                return
            }
        } else {
            val resolvedSm = ctx.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
            val resolvedSensor = resolvedSm?.let {
                runCatching { it.getDefaultSensor(Sensor.TYPE_PRESSURE) }.getOrNull()
            }
            cachedBarometerSm = resolvedSm
            cachedBarometerSensor = resolvedSensor
            cachedBarometerSensorResolved = true
            if (resolvedSm == null || resolvedSensor == null) {
                if (forRepress) cancelBarometerRepressTracking() else cancelBarometerPressTracking()
                return
            }
            sm = resolvedSm
            sensor = resolvedSensor
        }
        stopBarometerSampling()
        barometerSamplingForRepress = forRepress
        barometerSamplingGeneration = generation
        barometerSensorManagerRef = WeakReference(sm)
        val identity = Binder.clearCallingIdentity()
        val registered = try {
            runCatching {
                sm.registerListener(
                    barometerSensorListener,
                    sensor,
                    BAROMETER_SAMPLING_PERIOD_US,
                    mainHandler
                )
            }.getOrDefault(false)
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
        if (!registered) {
            synchronized(barometerLock) {
                if (forRepress) barometerRepressTracker.onTimeout(generation) else barometerTracker.reset()
            }
            barometerSamplingForRepress = false
            return
        }
        barometerSensorRegistered = true
        val timeout = Runnable {
            val stop = synchronized(barometerLock) {
                if (forRepress) {
                    barometerRepressTracker.onTimeout(generation) is BarometerRepressTracker.Action.StopSampling
                } else {
                    barometerTracker.onTimeout(generation) is BarometerPressTracker.Action.StopSampling
                }
            }
            if (stop) {
                if (forRepress) {
                    sendRepressFeedbackCancelIfNeeded(animate = true)
                } else {
                    enqueueBarometerPressCancelIfNeeded(animate = true)
                }
                stopBarometerSampling()
            }
        }
        barometerTimeoutRunnable = timeout
        mainHandler.postDelayed(timeout, maxHoldMs + 80L)
    }

    private fun stopBarometerSampling() {
        barometerTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        barometerTimeoutRunnable = null
        barometerSamplingForRepress = false
        if (!barometerSensorRegistered) return
        barometerSensorRegistered = false
        val sm = barometerSensorManagerRef?.get() ?: return
        val identity = Binder.clearCallingIdentity()
        try {
            runCatching { sm.unregisterListener(barometerSensorListener) }
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    private fun cancelBarometerPressTracking() {
        synchronized(barometerLock) {
            barometerTracker.reset()
        }
        enqueueBarometerPressCancelIfNeeded(animate = true)
        if (!barometerSamplingForRepress) {
            stopBarometerSampling()
        }
    }

    private fun cancelBarometerRepressTracking() {
        barometerRepressArmRunnable?.let { mainHandler.removeCallbacks(it) }
        barometerRepressArmRunnable = null
        secondaryBarometerConsumed = false
        sendRepressFeedbackCancelIfNeeded(animate = true)
        synchronized(barometerLock) {
            barometerRepressTracker.reset()
        }
        if (barometerSamplingForRepress) {
            stopBarometerSampling()
        }
    }

    private fun handleBarometerRepressAction(action: BarometerRepressTracker.Action) {
        when (action) {
            is BarometerRepressTracker.Action.StartSampling -> {
                val ctx = wmsContext ?: resolveSystemContext()
                if (ctx != null) {
                    startBarometerSampling(ctx, action.generation, action.maxHoldMs, forRepress = true)
                } else {
                    synchronized(barometerLock) { barometerRepressTracker.onTimeout(action.generation) }
                }
            }
            is BarometerRepressTracker.Action.PressCancel -> {
                sendRepressFeedbackCancelIfNeeded(animate = true)
            }
            is BarometerRepressTracker.Action.StopSampling -> {
                sendRepressFeedbackCancelIfNeeded(animate = true)
                if (barometerSamplingForRepress) {
                    stopBarometerSampling()
                }
            }
            is BarometerRepressTracker.Action.PressProgress,
            is BarometerRepressTracker.Action.FireCollect,
            is BarometerRepressTracker.Action.None -> Unit
        }
    }

    private fun scheduleBarometerRepressArmCheck() {
        barometerRepressArmRunnable?.let { mainHandler.removeCallbacks(it) }
        barometerRepressArmRunnable = null
        if (!barometerPressCaptureEnabled || activePointerSessionRef.get() == null) return
        val delayMs = synchronized(barometerLock) {
            barometerRepressTracker.nextArmDelayMs(SystemClock.uptimeMillis())
        }
        if (delayMs < 0L) return
        val runnable = Runnable {
            barometerRepressArmRunnable = null
            if (!barometerPressCaptureEnabled || activePointerSessionRef.get() == null) return@Runnable
            val act = synchronized(barometerLock) {
                barometerRepressTracker.checkStationaryArm(SystemClock.uptimeMillis())
            }
            handleBarometerRepressAction(act)
        }
        barometerRepressArmRunnable = runnable
        mainHandler.postDelayed(runnable, delayMs)
    }

    private fun handleBarometerPressEvent(
        ctx: Context,
        event: MotionEvent,
        screenW: Int,
        screenH: Int,
        density: Float
    ) {
        if (barometerSamplingForRepress || barometerRepressTracker.isSessionActive()) {
            cancelBarometerRepressTracking()
        }
        if (!barometerPressCaptureEnabled ||
            overlayBackInterceptActive ||
            activePointerSessionRef.get() != null
        ) {
            if (barometerSensorRegistered || barometerTracker.isTracking()) {
                cancelBarometerPressTracking()
            }
            return
        }
        if (screenW <= 0 || screenH <= 0) return
        val x = rawXAt(event, 0)
        val y = rawYAt(event, 0)
        val bottomExcludePx = if (gestureBarCaptureEnabled) {
            (if (screenH >= screenW) 38f else 26f) * density
        } else {
            0f
        }
        val slopPx = 26f * density
        val action = synchronized(barometerLock) {
            barometerTracker.onTouch(
                actionMasked = event.actionMasked,
                pointerCount = event.pointerCount,
                x = x,
                y = y,
                screenW = screenW,
                screenH = screenH,
                bottomExcludePx = bottomExcludePx,
                slopPx = slopPx,
                nowMs = SystemClock.uptimeMillis()
            )
        }
        when (action) {
            is BarometerPressTracker.Action.StartSampling -> {
                startBarometerSampling(ctx, action.generation, action.maxHoldMs, forRepress = false)
            }
            is BarometerPressTracker.Action.StopSampling -> {
                enqueueBarometerPressCancelIfNeeded(animate = true)
                if (!barometerSamplingForRepress) stopBarometerSampling()
            }
            is BarometerPressTracker.Action.PressProgress,
            is BarometerPressTracker.Action.PressCancel,
            is BarometerPressTracker.Action.FireTrigger,
            is BarometerPressTracker.Action.None -> Unit
        }
    }

    private fun handleGestureBarHoldEvent(
        event: MotionEvent,
        screenW: Int,
        screenH: Int,
        density: Float
    ) {
        if (!gestureBarCaptureEnabled) {
            cancelGestureBarHold()
            return
        }
        if (screenW <= 0 || screenH <= 0) return
        val x = rawXAt(event, 0)
        val y = rawYAt(event, 0)
        // Portrait uses a forgiving 38dp bottom edge strip so hidden gesture lines and
        // full-bleed bottom-tab apps (e.g. Douyin) trigger reliably without colliding with
        // higher chat voice buttons; landscape stays compact at 26dp.
        val barHeightPx = (if (screenH >= screenW) 38f else 26f) * density
        val slopPx = 18f * density

        var toRemoveGrace: Runnable? = null
        var toRemoveHold: Runnable? = null
        var toPost: Pair<Runnable, Long>? = null
        var shouldCancelCharge = false
        synchronized(gestureBarLock) {
            val action = gestureBarTracker.onTouch(
                actionMasked = event.actionMasked,
                pointerCount = event.pointerCount,
                x = x,
                y = y,
                screenW = screenW,
                screenH = screenH,
                barHeightPx = barHeightPx,
                slopPx = slopPx
            )
            when (action) {
                is GestureBarHoldTracker.Action.Cancel -> {
                    toRemoveGrace = gestureBarGraceRunnable
                    toRemoveHold = gestureBarHoldCompleteRunnable
                    gestureBarGraceRunnable = null
                    gestureBarHoldCompleteRunnable = null
                    if (action.wasTransitioning || gestureBarTransitionSent) {
                        gestureBarTransitionSent = false
                        shouldCancelCharge = true
                    }
                }
                is GestureBarHoldTracker.Action.ScheduleGrace -> {
                    toRemoveGrace = gestureBarGraceRunnable
                    toRemoveHold = gestureBarHoldCompleteRunnable
                    gestureBarHoldCompleteRunnable = null
                    val gen = action.generation
                    val graceRunnable = object : Runnable {
                        override fun run() {
                            val startAction = synchronized(gestureBarLock) {
                                if (gestureBarGraceRunnable !== this) return@synchronized null
                                gestureBarGraceRunnable = null
                                gestureBarTracker.onGraceTimeout(gen)
                            } ?: return
                            if (startAction !is GestureBarHoldTracker.Action.StartTransition) return

                            val sysCtx = wmsContext ?: resolveSystemContext()
                            val km = sysCtx?.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
                            val topPkg = resolveTopFocusedPackage()
                            if (sysCtx == null ||
                                km?.isKeyguardLocked == true ||
                                topPkg == HYPER_HALO_PKG ||
                                isInputMethodVisible()
                            ) {
                                cancelGestureBarHold()
                                return
                            }

                            val durationMs = startAction.durationMs
                            val holdCompleteRunnable = object : Runnable {
                                override fun run() {
                                    val fireAction = synchronized(gestureBarLock) {
                                        if (gestureBarHoldCompleteRunnable !== this) return@synchronized null
                                        gestureBarHoldCompleteRunnable = null
                                        val act = gestureBarTracker.onHoldTimeout(gen)
                                        if (act is GestureBarHoldTracker.Action.FireTrigger) {
                                            gestureBarTransitionSent = false
                                        }
                                        act
                                    } ?: return
                                    if (fireAction !is GestureBarHoldTracker.Action.FireTrigger) return
                                    if (!gestureBarCaptureEnabled) return

                                    val curCtx = wmsContext ?: resolveSystemContext() ?: return
                                    val curKm = curCtx.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
                                    val curTopPkg = resolveTopFocusedPackage()
                                    val fireMs = SystemClock.uptimeMillis()
                                    if (curKm?.isKeyguardLocked == true ||
                                        curTopPkg == HYPER_HALO_PKG ||
                                        isInputMethodVisible() ||
                                        fireMs - gestureBarLastTriggerUptimeMs < 900L
                                    ) {
                                        sendGestureBarChargeCancelAsync()
                                        return
                                    }
                                    gestureBarLastTriggerUptimeMs = fireMs
                                    xposedInstance?.let { pilferActiveGesture(it) }
                                    triggerGestureBarScreenCaptureFromHook()
                                }
                            }

                            var prevHold: Runnable? = null
                            val scheduled = synchronized(gestureBarLock) {
                                if (!gestureBarTracker.isTransitioning()) return@synchronized false
                                prevHold = gestureBarHoldCompleteRunnable
                                gestureBarHoldCompleteRunnable = holdCompleteRunnable
                                gestureBarTransitionSent = true
                                true
                            }
                            prevHold?.let { mainHandler.removeCallbacks(it) }
                            if (!scheduled) return
                            mainHandler.postDelayed(holdCompleteRunnable, durationMs)

                            executeSafe(bridgeIpcExecutor, "gestureBarChargeStart") {
                                val extras = Bundle().apply {
                                    putString(PortalOverlayService.EXTRA_SOURCE_PKG, topPkg)
                                    putLong(PortalBridgeProvider.KEY_CHARGE_DURATION_MS, durationMs)
                                }
                                val identity = Binder.clearCallingIdentity()
                                val res = try {
                                    runCatching {
                                        sysCtx.contentResolver.call(
                                            PortalBridgeProvider.CONTENT_URI,
                                            PortalBridgeProvider.METHOD_GESTURE_BAR_CHARGE_START,
                                            null,
                                            extras
                                        )
                                    }.onFailure { err ->
                                        xposedInstance?.let {
                                            XposedReflect.logWarn(it, TAG, "gestureBar charge_start failed: ${err.message}")
                                        }
                                    }.getOrNull()
                                } finally {
                                    Binder.restoreCallingIdentity(identity)
                                }
                                if (res?.getBoolean(PortalBridgeProvider.KEY_ALLOWED, false) != true) {
                                    cancelGestureBarHold()
                                }
                            }
                        }
                    }
                    gestureBarGraceRunnable = graceRunnable
                    toPost = graceRunnable to action.delayMs
                }
                is GestureBarHoldTracker.Action.StartTransition,
                is GestureBarHoldTracker.Action.FireTrigger,
                is GestureBarHoldTracker.Action.None -> Unit
            }
        }
        toRemoveGrace?.let { mainHandler.removeCallbacks(it) }
        toRemoveHold?.let { mainHandler.removeCallbacks(it) }
        if (shouldCancelCharge) {
            sendGestureBarChargeCancelAsync()
        }
        toPost?.let { (r, delayMs) -> mainHandler.postDelayed(r, delayMs) }
    }

    private fun triggerBarometerDirectCaptureFromHook(
        topPkg: String,
        touchX: Float,
        touchY: Float,
        allowRegionFallback: Boolean = true
    ) {
        executeSafe(barometerFeedbackExecutor, "barometerDirectCapture") {
            val ctx = wmsContext ?: resolveSystemContext() ?: return@executeSafe
            val extras = Bundle().apply {
                putString(PortalOverlayService.EXTRA_SOURCE_PKG, topPkg)
                putFloat(PortalOverlayService.EXTRA_TOUCH_X, touchX)
                putFloat(PortalOverlayService.EXTRA_TOUCH_Y, touchY)
            }
            val identity = Binder.clearCallingIdentity()
            val res = try {
                runCatching {
                    ctx.contentResolver.call(
                        PortalBridgeProvider.CONTENT_URI,
                        PortalBridgeProvider.METHOD_BAROMETER_DIRECT_CAPTURE,
                        null,
                        extras
                    )
                }.getOrNull()
            } finally {
                Binder.restoreCallingIdentity(identity)
            }
            val ok = res?.getBoolean("ok", false) == true
            val allowed = res?.getBoolean(PortalBridgeProvider.KEY_ALLOWED, false) == true
            if (ok && !allowed) {
                // Explicitly rejected (e.g., blacklisted package or overlay already active);
                // dismiss any lingering press glow cleanly and do NOT fall back to region capture.
                val cancelIdentity = Binder.clearCallingIdentity()
                try {
                    runCatching {
                        ctx.contentResolver.call(
                            PortalBridgeProvider.CONTENT_URI,
                            PortalBridgeProvider.METHOD_BAROMETER_PRESS_CANCEL,
                            null,
                            Bundle().apply {
                                putInt(PortalBridgeProvider.KEY_PRESS_GENERATION, -1)
                                putBoolean(PortalBridgeProvider.KEY_ANIMATE, true)
                            }
                        )
                    }
                } finally {
                    Binder.restoreCallingIdentity(cancelIdentity)
                }
            } else if (allowRegionFallback && !ok) {
                triggerGestureBarScreenCaptureFromHook()
            }
        }
    }

    private fun triggerGestureBarScreenCaptureFromHook() {
        executeSafe(bridgeIpcExecutor, "gestureBarScreenCapture") {
            val ctx = wmsContext ?: resolveSystemContext() ?: return@executeSafe
            val km = ctx.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            if (km?.isKeyguardLocked == true) return@executeSafe

            val topPkg = resolveTopFocusedPackage()
            if (topPkg == HYPER_HALO_PKG) {
                return@executeSafe
            }

            val allocExtras = Bundle().apply {
                putString(PortalOverlayService.EXTRA_SOURCE_PKG, topPkg)
            }
            val identity = Binder.clearCallingIdentity()
            val allocRes = try {
                runCatching {
                    ctx.contentResolver.call(
                        PortalBridgeProvider.CONTENT_URI,
                        PortalBridgeProvider.METHOD_ALLOC_SCREEN_CAPTURE,
                        null,
                        allocExtras
                    )
                }.onFailure { err ->
                    xposedInstance?.let {
                        XposedReflect.logWarn(it, TAG, "gestureBar alloc_screen_capture failed: ${err.message}")
                    }
                }.getOrNull()
            } finally {
                Binder.restoreCallingIdentity(identity)
            }
            if (allocRes?.getBoolean(PortalBridgeProvider.KEY_ALLOWED, false) != true) {
                return@executeSafe
            }
            val writeUriStr = allocRes.getString(PortalBridgeProvider.KEY_WRITE_URI).orEmpty()
            val allocatedPath = allocRes.getString(PortalBridgeProvider.KEY_PATH).orEmpty()

            var writeSucceeded = false
            if (writeUriStr.isNotBlank()) {
                val cl = systemClassLoader
                val (rawW, rawH) = resolveDisplayBoundsPx(ctx)
                if (rawW > 0 && rawH > 0) {
                    val maxSide = max(rawW, rawH)
                    val scale = if (maxSide > 2560) 2560f / maxSide.toFloat() else 1f
                    val capW = (rawW * scale).roundToInt().coerceAtLeast(1)
                    val capH = (rawH * scale).roundToInt().coerceAtLeast(1)
                    val token = resolvePrimaryDisplayToken(cl)
                    if (token == null) {
                        xposedInstance?.let {
                            XposedReflect.logWarn(it, TAG, "gestureBarScreenCapture: resolvePrimaryDisplayToken returned null")
                        }
                    } else {
                        val captured = captureDisplayViaSystem(cl, token, capW, capH)
                        if (captured == null) {
                            xposedInstance?.let {
                                XposedReflect.logWarn(it, TAG, "gestureBarScreenCapture: captureDisplayViaSystem returned null (${capW}x${capH})")
                            }
                        } else {
                            val rawBmp = captured.first
                            val hwBuf = captured.second
                            var softBmp: Bitmap? = null
                            val writeIdentity = Binder.clearCallingIdentity()
                            try {
                                val bmpToCompress = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                                    rawBmp.config == Bitmap.Config.HARDWARE
                                ) {
                                    softBmp = rawBmp.copy(Bitmap.Config.ARGB_8888, false)
                                    softBmp ?: rawBmp
                                } else {
                                    rawBmp
                                }
                                ctx.contentResolver.openFileDescriptor(Uri.parse(writeUriStr), "wt")?.use { pfd ->
                                    FileOutputStream(pfd.fileDescriptor).use { fos ->
                                        writeSucceeded = bmpToCompress.compress(Bitmap.CompressFormat.JPEG, 95, fos)
                                        fos.flush()
                                    }
                                }
                            } catch (t: Throwable) {
                                xposedInstance?.let {
                                    XposedReflect.logWarn(it, TAG, "gestureBarScreenCapture compress failed: ${t.message}")
                                }
                            } finally {
                                Binder.restoreCallingIdentity(writeIdentity)
                                runCatching { if (softBmp != null && !softBmp.isRecycled) softBmp.recycle() }
                                runCatching { if (!rawBmp.isRecycled) rawBmp.recycle() }
                                runCatching { hwBuf?.close() }
                            }
                        }
                    }
                }
            }

            val openExtras = Bundle().apply {
                putString(PortalOverlayService.EXTRA_IMAGE_PATH, allocatedPath)
                putString(PortalOverlayService.EXTRA_SOURCE_PKG, topPkg)
                putBoolean(PortalBridgeProvider.KEY_CAPTURED, writeSucceeded)
            }
            val openIdentity = Binder.clearCallingIdentity()
            try {
                runCatching {
                    ctx.contentResolver.call(
                        PortalBridgeProvider.CONTENT_URI,
                        PortalBridgeProvider.METHOD_OPEN_SCREEN_CAPTURE,
                        null,
                        openExtras
                    )
                }.onFailure { err ->
                    xposedInstance?.let {
                        XposedReflect.logWarn(it, TAG, "gestureBar open_screen_capture failed: ${err.message}")
                    }
                }
            } finally {
                Binder.restoreCallingIdentity(openIdentity)
            }
        }
    }

    fun install(xposed: XposedInterface, classLoader: ClassLoader) {
        xposedRef = xposed
        xposedInstance = xposed
        systemClassLoader = classLoader
        hookActivityStarter(xposed, classLoader)
        hookTaskMoveToFront(xposed, classLoader)
        hookBackgroundActivityStart(xposed, classLoader)
        hookAppsFilter(xposed, classLoader)
        hookPointerSessionBridge(xposed, classLoader)
        hookDragStateMove(xposed, classLoader)
        hookPassWindowBlurWhitelist(xposed, classLoader)
        hookNativeSidebarWindows(xposed, classLoader)
        hookOverlayBackIntercept(xposed, classLoader)
    }

    private fun isFocusedWindowHyperHalo(): Boolean {
        val wms = wmsInstanceRef?.get() ?: return false
        return runCatching {
            val focused = runCatching { XposedReflect.callMethod(wms, "getFocusedWindow") }.getOrNull()
                ?: runCatching { XposedReflect.getObjectField(wms, "mCurrentFocus") }.getOrNull()
                ?: return false
            val attrs = XposedReflect.getObjectFieldOrNull(focused, "mAttrs")
            val title = attrs?.let { XposedReflect.callMethodOrNull(it, "getTitle")?.toString() }.orEmpty()
            val pkg = attrs?.let { XposedReflect.getObjectFieldOrNull(it, "packageName")?.toString() }.orEmpty()
            pkg == PortalBridgeProvider.AUTHORITY.substringBefore(".bridge") ||
                title.contains("HyperHaloRegionCrop") ||
                title.contains("HyperHaloBackdrop")
        }.getOrDefault(false)
    }

    private fun dispatchOverlayBackDismissAsync(xposed: XposedInterface) {
        val now = SystemClock.uptimeMillis()
        if (now - lastOverlayBackDispatchUptimeMs < 200L) return
        lastOverlayBackDispatchUptimeMs = now
        val ctx = wmsContext ?: return
        executeSafe(bridgeIpcExecutor, "overlayBackDismiss") {
            val identity = Binder.clearCallingIdentity()
            try {
                val res = runCatching {
                    ctx.contentResolver.call(
                        PortalBridgeProvider.CONTENT_URI,
                        PortalBridgeProvider.METHOD_DISMISS_ACTIVE_OVERLAY,
                        null,
                        null
                    )
                }.onFailure { err ->
                    XposedReflect.logWarn(xposed, TAG, "dismiss_active_overlay failed: ${err.message}")
                }.getOrNull()
                if (res != null && !res.getBoolean("handled", false)) {
                    overlayBackInterceptActive = false
                }
            } finally {
                Binder.restoreCallingIdentity(identity)
            }
        }
    }

    private fun hookOverlayBackIntercept(xposed: XposedInterface, classLoader: ClassLoader) {
        runCatching {
            val pwmClass = XposedReflect.findClass(
                "com.android.server.policy.PhoneWindowManager",
                classLoader
            )
            XposedReflect.hookAllMethods(xposed, pwmClass, "interceptKeyBeforeQueueing") { chain ->
                if (!overlayBackInterceptActive) return@hookAllMethods chain.proceed()
                val event = chain.getArg(0) as? KeyEvent ?: return@hookAllMethods chain.proceed()
                val now = SystemClock.uptimeMillis()
                if (!shouldInterceptOverlayBackKey(
                        overlayActive = overlayBackInterceptActive,
                        updatedAtMs = overlayBackInterceptUpdatedAtMs,
                        nowMs = now,
                        lastSelfInjectMs = lastSelfInjectBackUptimeMs,
                        keyCode = event.keyCode
                    )
                ) {
                    return@hookAllMethods chain.proceed()
                }
                if (event.action == KeyEvent.ACTION_DOWN) {
                    return@hookAllMethods 0
                }
                if (event.action == KeyEvent.ACTION_UP) {
                    if (!event.isCanceled) {
                        dispatchOverlayBackDismissAsync(xposed)
                    }
                    return@hookAllMethods 0
                }
                chain.proceed()
            }
            XposedReflect.logInfo(xposed, TAG, "PhoneWindowManager.interceptKeyBeforeQueueing hook installed")
        }.onFailure {
            XposedReflect.logWarn(xposed, TAG, "PhoneWindowManager back hook skipped (${it.message})")
        }

        // Best-effort predictive back intercept when system attempts to route edge-back to the underlying app
        runCatching {
            val bncClass = XposedReflect.findClass(
                "com.android.server.wm.BackNavigationController",
                classLoader
            )
            XposedReflect.hookAllMethods(xposed, bncClass, "startBackNavigation") { chain ->
                if (!overlayBackInterceptActive) return@hookAllMethods chain.proceed()
                val now = SystemClock.uptimeMillis()
                if (!shouldInterceptOverlayBackKey(
                        overlayActive = overlayBackInterceptActive,
                        updatedAtMs = overlayBackInterceptUpdatedAtMs,
                        nowMs = now,
                        lastSelfInjectMs = lastSelfInjectBackUptimeMs,
                        keyCode = KeyEvent.KEYCODE_BACK
                    )
                ) {
                    return@hookAllMethods chain.proceed()
                }
                dispatchOverlayBackDismissAsync(xposed)
                null
            }
            XposedReflect.logInfo(xposed, TAG, "BackNavigationController.startBackNavigation hook installed")
        }.onFailure {
            XposedReflect.logWarn(xposed, TAG, "BackNavigationController hook skipped (${it.message})")
        }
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
                    val reqClass = request.javaClass
                    if (cachedActReqClass !== reqClass) {
                        cachedActReqCallingPkgField = XposedReflect.findFieldOrNull(reqClass, "callingPackage")
                        cachedActReqIntentField = XposedReflect.findFieldOrNull(reqClass, "intent")
                            ?: XposedReflect.findFieldOrNull(reqClass, "mIntent")
                        cachedActReqClass = reqClass
                    }
                    val callingPkg = cachedActReqCallingPkgField?.let { f ->
                        runCatching { f.get(request) as? String }.getOrNull()
                    }
                    val nowUptime = SystemClock.uptimeMillis()
                    val relayWindowActive = nowUptime <= pendingGeminiFreeformUntilMs
                    if (!relayWindowActive && callingPkg != null && callingPkg != HYPER_HALO_PKG) {
                        return@hookAllMethods chain.proceed()
                    }

                    val intent = cachedActReqIntentField?.let { f ->
                        runCatching { f.get(request) as? Intent }.getOrNull()
                    } ?: return@hookAllMethods chain.proceed()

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
                    val task = chain.thisObject
                    val pkg = task?.let { extractTaskPackage(it) }
                    if (!pkg.isNullOrBlank() &&
                        pkg != HYPER_HALO_PKG &&
                        pkg != NativeSidebarGeometry.SECURITY_CENTER_PKG &&
                        pkg != "com.android.systemui" &&
                        pkg != "android"
                    ) {
                        lastForegroundUserAppPkg = pkg
                    }
                    if (SystemClock.uptimeMillis() <= pendingGeminiFreeformUntilMs) {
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

        val miuiAllowedHooked = runCatching {
            val miuiStarterClass = XposedReflect.findClass(
                "com.android.server.wm.ActivityStarterImpl",
                classLoader
            )
            XposedReflect.hookAllMethods(xposed, miuiStarterClass, "isAllowedStartActivity") { chain ->
                try {
                    if (chain.args.any { it is String && it == HYPER_HALO_PKG }) {
                        return@hookAllMethods true
                    }
                } catch (t: Throwable) {
                    XposedReflect.logWarn(xposed, TAG, "ActivityStarterImpl.isAllowedStartActivity error: ${t.message}")
                }
                chain.proceed()
            }
            true
        }.onFailure {
            XposedReflect.logWarn(xposed, TAG, "ActivityStarterImpl.isAllowedStartActivity hook skipped (${it.message})")
        }.getOrDefault(false)
        XposedReflect.logInfo(xposed, TAG, "ActivityStarterImpl.isAllowedStartActivity hook installed=$miuiAllowedHooked")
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
                        wmsInstanceRef = WeakReference(wms)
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
                        if (action == null || !action.startsWith("com.hyperhalo.INTERNAL_")) {
                            return@intercept chain.proceed()
                        }
                        if (action == ACTION_HOST_BRIDGE_CALL) {
                            val callingUid = Binder.getCallingUid()
                            handleHostBridgeRelayBroadcast(xposed, intent, callingUid)
                            return@intercept defaultBroadcastReturn(chain.executable as? Method)
                        }
                        if (action != ACTION_SYSTEM_TOAST &&
                            action != ACTION_POINTER_SESSION &&
                            action != ACTION_SYSTEM_CLIPBOARD &&
                            action != ACTION_SYSTEM_OCR &&
                            action != ACTION_SYSTEM_LUMA_MAP &&
                            action != ACTION_STASH_OBSERVER &&
                            action != ACTION_CAPTURE_PREFS &&
                            action != ACTION_STASH_TRIGGER_BOUNDS &&
                            action != ACTION_DISMISS_NATIVE_SIDEBAR &&
                            action != ACTION_LUMA_WATCH &&
                            action != ACTION_INJECT_BACK &&
                            action != ACTION_INJECT_SCROLL &&
                            action != ACTION_TRANSFER_SECONDARY_TOUCH &&
                            action != ACTION_DISMISS_RECENT_APP_POPUP &&
                            action != ACTION_READ_HYPERHALO_LOGCAT &&
                            action != ACTION_SCHEDULE_TEMP_MEDIA_CLEANUP &&
                            action != ACTION_REPLAY_HOST_MESSENGER &&
                            action != PortalBridgeProvider.ACTION_OVERLAY_BACK_STATE
                        ) {
                            return@intercept chain.proceed()
                        }

                        val callerAllowed = isCallingUidHyperHalo()
                        if (!callerAllowed) {
                            return@intercept chain.proceed()
                        }

                        if (action == ACTION_REPLAY_HOST_MESSENGER) {
                            val targetPkg = runCatching {
                                intent.getStringExtra("target_pkg").orEmpty().trim()
                            }.getOrDefault("")
                            if (targetPkg.isNotBlank()) {
                                replayCachedHostMessenger(xposed, targetPkg)
                            }
                            return@intercept defaultBroadcastReturn(chain.executable as? Method)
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
                            val imageUriStr = runCatching {
                                intent.getStringExtra("image_uri")?.takeIf { it.isNotBlank() }
                            }.getOrNull()
                            if (text != null) {
                                writeSystemClipboard(xposed, text)
                            } else if (imageUriStr != null) {
                                writeSystemClipboardUri(xposed, imageUriStr)
                            }
                            return@intercept defaultBroadcastReturn(chain.executable as? Method)
                        }

                        if (action == ACTION_CAPTURE_PREFS) {
                            if (intent.hasExtra(KEY_GESTURE_BAR_CAPTURE)) {
                                gestureBarCaptureEnabled = runCatching {
                                    intent.getBooleanExtra(KEY_GESTURE_BAR_CAPTURE, true)
                                }.getOrDefault(true)
                            }
                            if (intent.hasExtra(KEY_BAROMETER_PRESS_CAPTURE)) {
                                val nextEnabled = runCatching {
                                    intent.getBooleanExtra(KEY_BAROMETER_PRESS_CAPTURE, false)
                                }.getOrDefault(false)
                                barometerPressCaptureEnabled = nextEnabled
                                if (!nextEnabled) {
                                    cancelBarometerPressTracking()
                                }
                            }
                            if (intent.hasExtra(KEY_BAROMETER_THRESHOLD_HPA)) {
                                val nextThreshold = runCatching {
                                    intent.getFloatExtra(
                                        KEY_BAROMETER_THRESHOLD_HPA,
                                        BarometerPressTracker.DEFAULT_THRESHOLD_HPA
                                    )
                                }.getOrDefault(BarometerPressTracker.DEFAULT_THRESHOLD_HPA)
                                if (nextThreshold.isFinite()) {
                                    barometerThresholdHpa = nextThreshold.coerceIn(0.20f, 1.50f)
                                }
                            }
                            if (intent.hasExtra(KEY_BAROMETER_ACTION_MODE)) {
                                val nextMode = runCatching {
                                    intent.getStringExtra(KEY_BAROMETER_ACTION_MODE)
                                }.getOrNull()
                                barometerActionMode = if (
                                    nextMode?.equals(BarometerPressTracker.MODE_DIRECT_CAPTURE, ignoreCase = true) == true
                                ) {
                                    BarometerPressTracker.MODE_DIRECT_CAPTURE
                                } else {
                                    BarometerPressTracker.MODE_REGION_CAPTURE
                                }
                            }
                            return@intercept defaultBroadcastReturn(chain.executable as? Method)
                        }

                        if (action == ACTION_STASH_OBSERVER) {
                            val active = runCatching { intent.getBooleanExtra("active", false) }.getOrDefault(false)
                            val rescan = runCatching { intent.getBooleanExtra("rescan", false) }.getOrDefault(false)
                            if (active || rescan) {
                                if (active) {
                                    stashLikelyHasItems = true
                                }
                                val messenger = extractMessenger(intent)?.takeIf { it.binder?.isBinderAlive == true }
                                val registered = if (messenger != null) {
                                    registerStashMessenger(messenger)
                                } else {
                                    activeStashMessengerRef.get()?.binder?.isBinderAlive == true
                                }
                                stashActiveHint = active && registered
                                if (stashActiveHint || stashLikelyHasItems || rescan) {
                                    scheduleSidebarStateCheck()
                                }
                            } else {
                                clearStashObserverState()
                            }
                            return@intercept defaultBroadcastReturn(chain.executable as? Method)
                        }

                        if (action == ACTION_STASH_TRIGGER_BOUNDS) {
                            val active = runCatching { intent.getBooleanExtra("active", false) }.getOrDefault(false)
                            if (active) {
                                val l = runCatching { intent.getIntExtra("left", 0) }.getOrDefault(0)
                                val t = runCatching { intent.getIntExtra("top", 0) }.getOrDefault(0)
                                val r = runCatching { intent.getIntExtra("right", 0) }.getOrDefault(0)
                                val b = runCatching { intent.getIntExtra("bottom", 0) }.getOrDefault(0)
                                activeTriggerBounds = if (r > l && b > t) Rect(l, t, r, b) else null
                            } else {
                                activeTriggerBounds = null
                                triggerTapDown = false
                            }
                            return@intercept defaultBroadcastReturn(chain.executable as? Method)
                        }

                        if (action == ACTION_DISMISS_NATIVE_SIDEBAR) {
                            executeSafe(bridgeIpcExecutor, "dismissNativeSidebar") {
                                dismissFocusedNativeSidebar(xposed)
                            }
                            return@intercept defaultBroadcastReturn(chain.executable as? Method)
                        }

                        if (action == ACTION_SCHEDULE_TEMP_MEDIA_CLEANUP) {
                            val uriStr = runCatching { intent.getStringExtra("uri")?.trim() }.getOrNull().orEmpty()
                            val cancel = runCatching { intent.getBooleanExtra("cancel", false) }.getOrDefault(false)
                            if (cancel && uriStr.isNotEmpty()) {
                                pendingTempMediaCleanups.compute(uriStr) { _, old ->
                                    old?.let { mainHandler.removeCallbacks(it) }
                                    null
                                }
                                return@intercept defaultBroadcastReturn(chain.executable as? Method)
                            }
                            val delayMs = runCatching { intent.getLongExtra("delay_ms", 60_000L) }
                                .getOrDefault(60_000L)
                                .coerceIn(200L, 300_000L)
                            if (uriStr.startsWith("content://media/external/images/media/")) {
                                lateinit var r: Runnable
                                r = Runnable {
                                    if (!pendingTempMediaCleanups.remove(uriStr, r)) return@Runnable
                                    executeSafe(bridgeIpcExecutor, "cleanupTempMedia") {
                                        val ctx = wmsContext ?: resolveSystemContext() ?: return@executeSafe
                                        val identity = Binder.clearCallingIdentity()
                                        try {
                                            ctx.contentResolver.call(
                                                com.hyperhalo.core.PortalBridgeProvider.CONTENT_URI,
                                                com.hyperhalo.core.PortalBridgeProvider.METHOD_CLEANUP_TEMP_MEDIA,
                                                uriStr,
                                                null
                                            )
                                        } finally {
                                            Binder.restoreCallingIdentity(identity)
                                        }
                                    }
                                }
                                pendingTempMediaCleanups.compute(uriStr) { _, old ->
                                    old?.let { mainHandler.removeCallbacks(it) }
                                    mainHandler.postDelayed(r, delayMs)
                                    r
                                }
                            }
                            return@intercept defaultBroadcastReturn(chain.executable as? Method)
                        }

                        if (action == ACTION_LUMA_WATCH) {
                            handleLumaWatchBroadcast(xposed, intent)
                            return@intercept defaultBroadcastReturn(chain.executable as? Method)
                        }

                        if (action == PortalBridgeProvider.ACTION_OVERLAY_BACK_STATE) {
                            overlayBackInterceptActive = runCatching {
                                intent.getBooleanExtra("active", false)
                            }.getOrDefault(false)
                            overlayBackInterceptUpdatedAtMs = SystemClock.uptimeMillis()
                            return@intercept defaultBroadcastReturn(chain.executable as? Method)
                        }

                        if (action == ACTION_INJECT_BACK) {
                            executeSafe(inputInjectExecutor, "injectBack") {
                                injectSystemBackPress(xposed)
                            }
                            return@intercept defaultBroadcastReturn(chain.executable as? Method)
                        }

                        if (action == ACTION_INJECT_SCROLL) {
                            val sx = runCatching { intent.getFloatExtra("x", -1f) }.getOrDefault(-1f)
                            val sy = runCatching { intent.getFloatExtra("y", -1f) }.getOrDefault(-1f)
                            val vscroll = runCatching { intent.getFloatExtra("vscroll", 0f) }.getOrDefault(0f)
                            val hscroll = runCatching { intent.getFloatExtra("hscroll", 0f) }.getOrDefault(0f)
                            if (sx >= 0f && sy >= 0f && (vscroll != 0f || hscroll != 0f)) {
                                executeSafe(inputInjectExecutor, "injectScroll") {
                                    injectSystemMouseScroll(xposed, sx, sy, vscroll, hscroll)
                                }
                            }
                            return@intercept defaultBroadcastReturn(chain.executable as? Method)
                        }

                        if (action == ACTION_TRANSFER_SECONDARY_TOUCH) {
                            val sx = runCatching { intent.getFloatExtra("raw_x", -1f) }.getOrDefault(-1f)
                            val sy = runCatching { intent.getFloatExtra("raw_y", -1f) }.getOrDefault(-1f)
                            val targetPkg = runCatching { intent.getStringExtra("target_pkg").orEmpty() }.getOrDefault("")
                            val replyMessenger = extractMessenger(intent)
                            executeSafe(inputInjectExecutor, "transferSecondaryTouch") {
                                val wms = wmsInstanceRef?.get()
                                val ok = if (wms != null) {
                                    val tokens = snapshotTransferTokens(
                                        wms = wms,
                                        mode = "backdrop_to_app",
                                        targetPkg = targetPkg,
                                        atX = sx,
                                        atY = sy
                                    )
                                    tokens != null && invokeTransferTouch(wms, tokens.first, tokens.second)
                                } else {
                                    false
                                }
                                if (replyMessenger != null) {
                                    runCatching {
                                        replyMessenger.send(Message.obtain(null, MSG_TRANSFER_RESULT, if (ok) 1 else 0, 0))
                                    }
                                }
                            }
                            return@intercept defaultBroadcastReturn(chain.executable as? Method)
                        }

                        if (action == ACTION_DISMISS_RECENT_APP_POPUP) {
                            val targetPkg = runCatching { intent.getStringExtra("target_pkg").orEmpty() }.getOrDefault("")
                            executeSafe(inputInjectExecutor, "dismissRecentAppPopup") {
                                dismissRecentAppPopupFromSystem(xposed, targetPkg)
                            }
                            return@intercept defaultBroadcastReturn(chain.executable as? Method)
                        }

                        if (action == ACTION_READ_HYPERHALO_LOGCAT) {
                            val replyMessenger = extractMessenger(intent)
                            if (replyMessenger != null) {
                                handleReadHyperHaloLogcat(replyMessenger)
                            }
                            return@intercept defaultBroadcastReturn(chain.executable as? Method)
                        }

                        if (action == ACTION_SYSTEM_OCR) {
                            val replyMessenger = extractMessenger(intent)
                            val imageBytes = runCatching { intent.getByteArrayExtra("image_bytes") }.getOrNull()
                            if (replyMessenger != null && imageBytes != null && imageBytes.isNotEmpty()) {
                                if (imageBytes.size > MAX_OCR_IMAGE_BYTES) {
                                    sendOcrReply(replyMessenger, ok = false, text = "", diagnostic = "image too large")
                                } else {
                                    handleSystemAicrOcr(xposed, imageBytes, replyMessenger)
                                }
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
                        val preferTransferToCard = runCatching {
                            intent.getBooleanExtra("prefer_transfer_to_card", false)
                        }.getOrDefault(false)
                        val targetPkg = runCatching { intent.getStringExtra("target_pkg").orEmpty() }.getOrDefault("")
                        val touchX = runCatching { intent.getFloatExtra("touch_x", -1f) }.getOrDefault(-1f)
                        val touchY = runCatching { intent.getFloatExtra("touch_y", -1f) }.getOrDefault(-1f)

                        if (active) {
                            primaryDragPointerId = -1
                            primaryLastX = touchX
                            primaryLastY = touchY
                            secondaryTapPointerId = -1
                            secondaryBarometerConsumed = false
                            secondaryMovedTooFar = false
                            secondarySwiping = false
                            lastSecondaryMoveDispatchMs = 0L
                            val messenger = extractMessenger(intent)?.takeIf { it.binder?.isBinderAlive == true }
                            if (requireFingerDown && hasObservedInputEvent && !isFingerDown) {
                                activePointerSessionRef.set(null)
                                cancelBarometerRepressTracking()
                                if (messenger != null) {
                                    runCatching {
                                        messenger.send(Message.obtain(null, MotionEvent.ACTION_UP, 0, 0))
                                    }
                                }
                            } else {
                                val newSession = messenger?.let {
                                    PointerSession(pointerSessionSeq.incrementAndGet(), it)
                                }
                                activePointerSessionRef.set(newSession)
                                cancelBarometerPressTracking()
                                if (newSession != null && barometerPressCaptureEnabled) {
                                    synchronized(barometerLock) {
                                        barometerRepressTracker.onSessionStarted(
                                            x = primaryLastX,
                                            y = primaryLastY,
                                            nowMs = SystemClock.uptimeMillis()
                                        )
                                    }
                                    scheduleBarometerRepressArmCheck()
                                } else {
                                    cancelBarometerRepressTracking()
                                }
                                if (BuildConfig.DEBUG) {
                                    XposedReflect.logInfo(
                                        xposed,
                                        TAG,
                                        "pointer session started (sid=${newSession?.sessionId ?: 0L}, messenger=${messenger != null}, pilfer=$pilfer, transfer=$preferTransferToCard)"
                                    )
                                }
                                if (preferTransferToCard && pilfer) {
                                    val sid = newSession?.sessionId ?: 0L
                                    scheduleTransferPrimaryToCard(xposed, sid, targetPkg, touchX, touchY, attempt = 0)
                                } else if (pilfer) {
                                    pilferActiveGesture(xposed)
                                }
                            }
                        } else {
                            primaryDragPointerId = -1
                            primaryLastX = -1f
                            primaryLastY = -1f
                            secondaryTapPointerId = -1
                            secondaryBarometerConsumed = false
                            secondaryMovedTooFar = false
                            secondarySwiping = false
                            lastSecondaryMoveDispatchMs = 0L
                            activePointerSessionRef.set(null)
                            cancelBarometerRepressTracking()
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

            runCatching {
                XposedReflect.hookAllMethods(xposed, amsClass, "startService") { chain ->
                    try {
                        if (gestureBarCaptureEnabled && chain.args.size == 7) {
                            val service = chain.getArg(1) as? Intent
                            if (service != null && isGestureBarLongPressVoiceIntent(
                                    action = service.action,
                                    componentPkg = service.component?.packageName,
                                    componentClass = service.component?.className,
                                    triggerType = runCatching { service.getStringExtra("triggerType") }.getOrNull(),
                                    startFromKey = runCatching {
                                        service.getStringExtra("voice_assist_start_from_key")
                                    }.getOrNull()
                                )
                            ) {
                                val ctx = wmsContext ?: resolveSystemContext()
                                val km = ctx?.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
                                val topPkg = resolveTopFocusedPackage()
                                val fireMs = SystemClock.uptimeMillis()
                                if (km?.isKeyguardLocked != true &&
                                    topPkg != HYPER_HALO_PKG
                                ) {
                                    if (fireMs - gestureBarLastTriggerUptimeMs >= 900L) {
                                        gestureBarLastTriggerUptimeMs = fireMs
                                        consumeGestureBarHoldForTrigger()
                                        triggerGestureBarScreenCaptureFromHook()
                                    }
                                    return@hookAllMethods service.component
                                }
                            }
                        }
                    } catch (t: Throwable) {
                        XposedReflect.logWarn(xposed, TAG, "AMS startService gestureBar hook error: ${t.message}")
                    }
                    chain.proceed()
                }
                XposedReflect.logInfo(xposed, TAG, "AMS startService gesture-bar hook installed")
            }.onFailure {
                XposedReflect.logWarn(xposed, TAG, "AMS startService gesture-bar hook skipped (${it.message})")
            }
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
            MotionEvent.ACTION_DOWN -> {
                isFingerDown = true
                val downMs = SystemClock.uptimeMillis()
                synchronized(downBaselineLock) {
                    downBaselineDismissed = false
                    downBaselineAtMs = 0L
                    downBaselineWindowHashes = emptySet()
                }
                executeSafe(inputInjectExecutor, "captureDownBaseline") {
                    captureActionDownWindowBaseline(downMs)
                }
                val tb = activeTriggerBounds
                if (tb != null &&
                    event.rawX >= tb.left - 16f &&
                    event.rawX <= tb.right + 16f &&
                    event.rawY >= tb.top - 16f &&
                    event.rawY <= tb.bottom + 16f
                ) {
                    triggerTapDown = true
                    triggerDownX = event.rawX
                    triggerDownY = event.rawY
                    triggerDownMs = SystemClock.uptimeMillis()
                } else {
                    triggerTapDown = false
                }
                val screenW = cachedDisplayWidthPx.takeIf { it > 0 }
                    ?: (wmsContext?.resources?.displayMetrics?.widthPixels ?: 0)
                if (screenW > 0) {
                    val edgePx = (screenW * 0.11f).coerceIn(72f, 140f)
                    when {
                        event.rawX <= edgePx -> {
                            lastEdgeTouchSide = -1
                            lastEdgeTouchY = event.rawY.roundToInt()
                            lastEdgeTouchUptimeMs = SystemClock.uptimeMillis()
                        }
                        event.rawX >= screenW - edgePx -> {
                            lastEdgeTouchSide = 1
                            lastEdgeTouchY = event.rawY.roundToInt()
                            lastEdgeTouchUptimeMs = SystemClock.uptimeMillis()
                        }
                    }
                }
            }
            MotionEvent.ACTION_MOVE -> {
                isFingerDown = true
                if (stashActiveHint && lastEdgeTouchUptimeMs > 0L && (SystemClock.uptimeMillis() - lastEdgeTouchUptimeMs) <= 350L) {
                    lastEdgeTouchY = event.rawY.roundToInt()
                }
            }
            MotionEvent.ACTION_UP -> {
                isFingerDown = false
                if (triggerTapDown) {
                    triggerTapDown = false
                    val dist = kotlin.math.hypot(
                        (event.rawX - triggerDownX).toDouble(),
                        (event.rawY - triggerDownY).toDouble()
                    )
                    val dt = SystemClock.uptimeMillis() - triggerDownMs
                    if (dist <= 48.0 && dt <= 700L) {
                        activeTriggerBounds = null
                        triggerOpenTransferStationFromHook()
                    }
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                isFingerDown = false
                triggerTapDown = false
            }
        }
        if (activePointerSessionRef.get() != null) {
            edgeBackActive = false
            cancelGestureBarHold()
            cancelBarometerPressTracking()
            dispatchGlobalPointerEvent(event)
        } else {
            val needEdgeBack = xposedInstance != null && overlayBackInterceptActive
            val needGestureBar = gestureBarCaptureEnabled
            val needBarometer = barometerPressCaptureEnabled
            if (!needEdgeBack && !needGestureBar && !needBarometer) {
                edgeBackActive = false
                if (barometerSensorRegistered || barometerTracker.isTracking()) {
                    cancelBarometerPressTracking()
                }
                return
            }
            val ctx = wmsContext ?: resolveSystemContext()
            if (ctx == null) {
                if (!needGestureBar) cancelGestureBarHold()
                return
            }
            val (screenW, screenH, density) = resolveDisplayMetricsCached(ctx)
            xposedInstance?.let { xp ->
                if (needEdgeBack) {
                    handleOverlayEdgeBackGesture(xp, event, screenW, screenH, density)
                } else {
                    edgeBackActive = false
                }
            }
            handleGestureBarHoldEvent(event, screenW, screenH, density)
            handleBarometerPressEvent(ctx, event, screenW, screenH, density)
        }
    }

    private fun isTrackingEdgeMoveForSidebar(): Boolean {
        val downMs = lastEdgeTouchUptimeMs
        return stashActiveHint && downMs > 0L && (SystemClock.uptimeMillis() - downMs) <= 350L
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
                        if (dispatcher === ignoredMiuiDispatcher?.get()) {
                            return@hookAllMethods chain.proceed()
                        }
                        if (dispatcher !== allowedMiuiDispatcher?.get()) {
                            if (isDispatcherIgnored(dispatcher) { it.endsWith("-1") }) {
                                ignoredMiuiDispatcher = WeakReference(dispatcher)
                                return@hookAllMethods chain.proceed()
                            }
                            allowedMiuiDispatcher = WeakReference(dispatcher)
                        }
                    }
                    if (activePointerSessionRef.get() == null &&
                        event.actionMasked == MotionEvent.ACTION_MOVE &&
                        !isTrackingEdgeMoveForSidebar() &&
                        !isTrackingGestureBarHold() &&
                        !isTrackingBarometerPress()
                    ) {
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
                    if (activePointerSessionRef.get() == null &&
                        event.actionMasked == MotionEvent.ACTION_MOVE &&
                        !isTrackingEdgeMoveForSidebar() &&
                        !isTrackingGestureBarHold() &&
                        !isTrackingBarometerPress()
                    ) {
                        return@hookAllMethods chain.proceed()
                    }
                    val dispatcher = chain.thisObject
                    if (dispatcher != null) {
                        if (dispatcher === ignoredPedDispatcher?.get()) {
                            return@hookAllMethods chain.proceed()
                        }
                        if (dispatcher !== allowedPedDispatcher?.get()) {
                            if (isDispatcherIgnored(dispatcher) { it.endsWith("1") || it.endsWith("Overlay1") }) {
                                ignoredPedDispatcher = WeakReference(dispatcher)
                                return@hookAllMethods chain.proceed()
                            }
                            allowedPedDispatcher = WeakReference(dispatcher)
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
        val cached = getHyperHaloUidCached()
        if (cached > 0) return uid == cached
        val pm = (wmsContext ?: resolveSystemContext())?.packageManager ?: return false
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
            mainHandler.post {
                runCatching {
                    activeSystemToastRef?.get()?.cancel()
                    val toast = Toast.makeText(ctx, message, duration)
                    activeSystemToastRef = WeakReference(toast)
                    toast.show()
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
            mainHandler.post {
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

    private fun writeSystemClipboardUri(xposed: XposedInterface, uriString: String) {
        val identity = Binder.clearCallingIdentity()
        try {
            val ctx = resolveSystemContext() ?: return
            val uri = runCatching { Uri.parse(uriString) }.getOrNull() ?: return
            mainHandler.post {
                val innerIdentity = Binder.clearCallingIdentity()
                try {
                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    val clip = ClipData(
                        ClipDescription("HyperHalo Image", arrayOf("image/*")),
                        ClipData.Item(uri)
                    )
                    cm?.setPrimaryClip(clip)
                } catch (t: Throwable) {
                    XposedReflect.logWarn(xposed, TAG, "system clipboard URI write failed: ${t.message}")
                } finally {
                    Binder.restoreCallingIdentity(innerIdentity)
                }
            }
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    private fun registerStashMessenger(messenger: Messenger): Boolean {
        val binder = messenger.binder ?: return false
        if (!binder.isBinderAlive) return false
        val recipient = IBinder.DeathRecipient {
            if (activeStashMessengerRef.compareAndSet(messenger, null)) {
                stashActiveHint = false
                lastSidebarVisible = false
                lastSidebarRect = null
                activeNativeSidebarRef = null
            }
        }
        return synchronized(stashDeathLock) {
            activeStashDeathRecipient?.let { (oldBinder, oldRecipient) ->
                runCatching { oldBinder.unlinkToDeath(oldRecipient, 0) }
            }
            activeStashDeathRecipient = null
            // Publish BEFORE linkToDeath so a concurrent DeathRecipient firing immediately
            // matches activeStashMessengerRef.compareAndSet(messenger, null).
            activeStashMessengerRef.set(messenger)
            val linked = runCatching {
                binder.linkToDeath(recipient, 0)
                true
            }.getOrDefault(false)
            if (linked && binder.isBinderAlive) {
                activeStashDeathRecipient = binder to recipient
                true
            } else {
                if (activeStashMessengerRef.compareAndSet(messenger, null)) {
                    stashActiveHint = false
                    lastSidebarVisible = false
                    lastSidebarRect = null
                    activeNativeSidebarRef = null
                }
                if (linked) runCatching { binder.unlinkToDeath(recipient, 0) }
                false
            }
        }
    }

    private fun clearStashObserverState() {
        synchronized(stashDeathLock) {
            activeStashDeathRecipient?.let { (oldBinder, oldRecipient) ->
                runCatching { oldBinder.unlinkToDeath(oldRecipient, 0) }
            }
            activeStashDeathRecipient = null
        }
        stashActiveHint = false
        stashLikelyHasItems = false
        synchronized(sidebarCheckLock) {
            sidebarCheckPending.set(false)
            sidebarCheckFirstScheduledMs = 0L
            mainHandler.removeCallbacks(sidebarCheckRunnable)
        }
        mainHandler.removeCallbacks(sidebarRescanRunnable)
        mainHandler.removeCallbacks(sidebarMidRescanRunnable)
        mainHandler.removeCallbacks(sidebarLateRescanRunnable)
        activeStashMessengerRef.set(null)
        lastSidebarVisible = false
        lastSidebarRect = null
        activeNativeSidebarRef = null
    }

    private fun isStashObservationActive(): Boolean {
        val messenger = activeStashMessengerRef.get()
        if (messenger != null && messenger.binder?.isBinderAlive != true) {
            if (activeStashMessengerRef.compareAndSet(messenger, null)) {
                stashActiveHint = false
                lastSidebarVisible = false
                lastSidebarRect = null
                activeNativeSidebarRef = null
            }
        }
        return stashActiveHint || stashLikelyHasItems || activeStashMessengerRef.get() != null
    }

    private fun hookNativeSidebarWindows(xposed: XposedInterface, classLoader: ClassLoader) {
        val wmsClass = runCatching {
            XposedReflect.findClass("com.android.server.wm.WindowManagerService", classLoader)
        }.onFailure { err ->
            XposedReflect.logWarn(xposed, TAG, "WMS class lookup failed for sidebar hook: ${err.message}")
        }.getOrNull()

        val wsClass = runCatching {
            XposedReflect.findClass("com.android.server.wm.WindowState", classLoader)
        }.onFailure { err ->
            XposedReflect.logWarn(xposed, TAG, "WindowState class lookup failed for sidebar hook: ${err.message}")
        }.getOrNull()

        var relayoutHooked = false
        var surfaceShownHooked = false
        var removeClientHooked = false
        var wsRemoveHooked = false

        if (wmsClass != null) {
            relayoutHooked = runCatching {
                XposedReflect.hookAllMethods(xposed, wmsClass, "relayoutWindow") { chain ->
                    val result = chain.proceed()
                    if (!isStashObservationActive()) return@hookAllMethods result
                    val wms = chain.thisObject ?: return@hookAllMethods result
                    wmsInstanceRef = WeakReference(wms)
                    runCatching {
                        val winState = findWindowStateFromArgs(wms, chain.args) ?: return@runCatching
                        if (!isSecurityCenterWindowFast(winState)) return@runCatching
                        scheduleSidebarStateCheck()
                    }
                    result
                }
                true
            }.onFailure { err ->
                XposedReflect.logWarn(xposed, TAG, "WMS.relayoutWindow sidebar hook failed: ${err.message}")
            }.getOrDefault(false)

            removeClientHooked = runCatching {
                XposedReflect.hookAllMethods(xposed, wmsClass, "removeClientToken") { chain ->
                    if (isStashObservationActive()) {
                        val wms = chain.thisObject
                        if (wms != null) {
                            runCatching {
                                val winState = findWindowStateFromArgs(wms, chain.args) ?: return@runCatching
                                if (isSecurityCenterWindowFast(winState)) {
                                    scheduleSidebarStateCheck()
                                }
                            }
                        }
                    }
                    chain.proceed()
                }
                true
            }.onFailure { err ->
                XposedReflect.logWarn(xposed, TAG, "WMS.removeClientToken sidebar hook skipped: ${err.message}")
            }.getOrDefault(false)
        }

        if (wsClass != null) {
            surfaceShownHooked = runCatching {
                XposedReflect.hookAllMethods(xposed, wsClass, "onSurfaceShownChanged") { chain ->
                    val res = chain.proceed()
                    if (!isStashObservationActive()) return@hookAllMethods res
                    val winState = chain.thisObject ?: return@hookAllMethods res
                    runCatching {
                        if (isSecurityCenterWindowFast(winState)) {
                            scheduleSidebarStateCheck()
                        }
                    }
                    res
                }
                true
            }.onFailure { err ->
                XposedReflect.logWarn(xposed, TAG, "WindowState.onSurfaceShownChanged sidebar hook skipped: ${err.message}")
            }.getOrDefault(false)

            val wsRemoveIfPossible = runCatching {
                XposedReflect.hookAllMethods(xposed, wsClass, "removeIfPossible") { chain ->
                    if (isStashObservationActive()) {
                        val winState = chain.thisObject
                        if (winState != null) {
                            runCatching {
                                if (isSecurityCenterWindowFast(winState)) {
                                    scheduleSidebarStateCheck()
                                }
                            }
                        }
                    }
                    chain.proceed()
                }
                true
            }.getOrDefault(false)

            val wsRemoveImmediately = runCatching {
                XposedReflect.hookAllMethods(xposed, wsClass, "removeImmediately") { chain ->
                    if (isStashObservationActive()) {
                        val winState = chain.thisObject
                        if (winState != null) {
                            runCatching {
                                if (isSecurityCenterWindowFast(winState)) {
                                    scheduleSidebarStateCheck()
                                }
                            }
                        }
                    }
                    chain.proceed()
                }
                true
            }.getOrDefault(false)
            wsRemoveHooked = wsRemoveIfPossible || wsRemoveImmediately
        }

        XposedReflect.logInfo(
            xposed,
            TAG,
            "Native sidebar hooks installed (relayout=$relayoutHooked, surfaceShown=$surfaceShownHooked, removeClient=$removeClientHooked, wsRemove=$wsRemoveHooked)"
        )
    }

    private fun isNativeToolBoxShowing(ctx: Context): Boolean = runCatching {
        Settings.Global.getInt(ctx.contentResolver, "tool_box_show_state", 0) != 0
    }.getOrDefault(false)

    private fun isWindowAttrAlphaVisible(winState: Any): Boolean {
        val alpha = runCatching {
            val attrs = XposedReflect.getObjectField(winState, "mAttrs") ?: return@runCatching 1f
            XposedReflect.getObjectField(attrs, "alpha") as? Float ?: 1f
        }.getOrDefault(1f)
        return alpha > 0.05f
    }

    private fun scanCurrentNativeSidebar(wms: Any?) {
        if (wms == null || !isStashObservationActive()) return
        val ctx = wmsContext ?: resolveSystemContext() ?: return
        val toolBoxShowing = isNativeToolBoxShowing(ctx)
        val (fallbackW, fallbackH, density) = readRealDisplaySize(null, ctx)
        val (snapshots, topAppPkg) = snapshotSidebarWindowsAndTopApp(wms)
        var bestSnap: SidebarWindowSnapshot? = null
        var bestRank = -1
        var bestWidthDelta = Int.MAX_VALUE
        val targetPillW = (66f * density).toInt()
        val minW = (44f * density).toInt()
        val minH = (120f * density).toInt()
        for (snap in snapshots) {
            if (!snap.visible || !snap.alphaVisible) continue
            val screenW = snap.displayWidth.takeIf { it > 0 } ?: fallbackW
            val screenH = snap.displayHeight.takeIf { it > 0 } ?: fallbackH
            if (NativeSidebarGeometry.isCompactLandscape(screenW, screenH, density)) continue
            val frame = snap.frame
            val touchable = snap.touchable
            val exactCandidate = when {
                touchable != null && NativeSidebarGeometry.isExpandedSidebarRect(touchable, screenW, screenH, density) -> touchable
                frame != null && NativeSidebarGeometry.isExpandedSidebarRect(frame, screenW, screenH, density) -> frame
                else -> null
            }
            val collapsedCandidate = if (snap.touchableWindow) {
                when {
                    touchable != null && NativeSidebarGeometry.isCollapsedToolboxButtonRect(touchable, screenW, screenH, density) -> touchable
                    frame != null && NativeSidebarGeometry.isCollapsedToolboxButtonRect(frame, screenW, screenH, density) -> frame
                    else -> null
                }
            } else {
                null
            }
            if (!toolBoxShowing && collapsedCandidate == null && !(snap.touchableWindow && exactCandidate != null)) {
                continue
            }
            val isLargeContainer = toolBoxShowing && frame != null && frame.width >= minW && frame.height >= minH
            val rank = when {
                exactCandidate != null -> 3
                collapsedCandidate != null -> 2
                isLargeContainer -> 1
                else -> 0
            }
            if (rank == 0) continue
            val widthDelta = if (exactCandidate != null) kotlin.math.abs(exactCandidate.width - targetPillW) else Int.MAX_VALUE
            if (bestSnap == null || rank > bestRank || (rank == bestRank && widthDelta < bestWidthDelta)) {
                bestSnap = snap
                bestRank = rank
                bestWidthDelta = widthDelta
            }
        }
        if (bestSnap != null) {
            handleNativeSidebarSnapshot(wms, ctx, bestSnap, fallbackW, fallbackH, density, topAppPkg)
        } else if (lastSidebarVisible) {
            notifySidebarHidden()
        }
    }

    private fun readRealDisplaySize(winState: Any?, ctx: Context): Triple<Int, Int, Float> {
        val density = ctx.resources.displayMetrics.density
        if (winState != null) {
            val dc = runCatching { XposedReflect.callMethod(winState, "getDisplayContent") }.getOrNull()
            if (dc != null) {
                val bounds = runCatching { XposedReflect.callMethod(dc, "getBounds") as? Rect }.getOrNull()
                if (bounds != null && bounds.width() > 0 && bounds.height() > 0) {
                    cachedDisplayWidthPx = bounds.width()
                    return Triple(bounds.width(), bounds.height(), density)
                }
                val info = runCatching { XposedReflect.getObjectField(dc, "mDisplayInfo") }.getOrNull()
                if (info != null) {
                    val lw = runCatching { XposedReflect.getIntField(info, "logicalWidth") }.getOrDefault(0)
                    val lh = runCatching { XposedReflect.getIntField(info, "logicalHeight") }.getOrDefault(0)
                    if (lw > 0 && lh > 0) {
                        cachedDisplayWidthPx = lw
                        return Triple(lw, lh, density)
                    }
                }
            }
        }
        val wm = runCatching { ctx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager }.getOrNull()
        val maxBounds = runCatching { wm?.maximumWindowMetrics?.bounds }.getOrNull()
        if (maxBounds != null && maxBounds.width() > 0 && maxBounds.height() > 0) {
            cachedDisplayWidthPx = maxBounds.width()
            return Triple(maxBounds.width(), maxBounds.height(), density)
        }
        val dm = ctx.resources.displayMetrics
        if (dm.widthPixels > 0) cachedDisplayWidthPx = dm.widthPixels
        return Triple(dm.widthPixels, dm.heightPixels, density)
    }

    private fun readWindowTouchableRect(
        winState: Any,
        windowFrame: NativeSidebarGeometry.ScreenRect? = null
    ): NativeSidebarGeometry.ScreenRect? {
        val region = Region()
        val gotViaMethod = runCatching {
            val m = winState.javaClass.methods.firstOrNull {
                it.name == "getTouchableRegion" && it.parameterTypes.size == 1 && it.parameterTypes[0] == Region::class.java
            } ?: return@runCatching false
            m.invoke(winState, region)
            true
        }.getOrDefault(false)
        if (!gotViaMethod || region.isEmpty) {
            val fieldRegion = runCatching {
                XposedReflect.getObjectField(winState, "mGivenTouchableRegion") as? Region
            }.getOrNull()
            if (fieldRegion != null && !fieldRegion.isEmpty) {
                region.set(fieldRegion)
                if (windowFrame != null) {
                    region.translate(windowFrame.left, windowFrame.top)
                }
            }
        }
        if (region.isEmpty) return null
        val b = region.bounds
        if (b.right <= b.left || b.bottom <= b.top) return null
        return NativeSidebarGeometry.ScreenRect(b.left, b.top, b.right, b.bottom)
    }

    private fun resolveTopUserAppPackage(wms: Any?): String {
        val excluded = setOf(
            HYPER_HALO_PKG,
            NativeSidebarGeometry.SECURITY_CENTER_PKG,
            "com.android.systemui",
            "android"
        )
        if (wms != null) {
            val resolved = withWmsGlobalLock(wms) {
                val focused = runCatching { XposedReflect.callMethod(wms, "getFocusedWindow") }.getOrNull()
                    ?: runCatching { XposedReflect.getObjectField(wms, "mCurrentFocus") }.getOrNull()
                if (focused != null) {
                    val id = readWindowIdentity(focused)
                    if (!id.pkg.isNullOrBlank() && id.pkg !in excluded) {
                        return@withWmsGlobalLock id.pkg
                    }
                }
                val windowMap = XposedReflect.getObjectField(wms, "mWindowMap") as? Map<*, *>
                var candidate = ""
                if (windowMap != null) {
                    for (ws in windowMap.values) {
                        if (ws == null) continue
                        val vis = readWindowVisibility(ws, emptyList())
                        if (vis != 0) continue
                        val id = readWindowIdentity(ws)
                        if (id.windowType == 1 && !id.pkg.isNullOrBlank() && id.pkg !in excluded) {
                            candidate = id.pkg
                        }
                    }
                }
                candidate
            }
            if (!resolved.isNullOrBlank()) {
                return resolved
            }
        }
        return lastForegroundUserAppPkg
    }

    private fun hookDragStateMove(xposed: XposedInterface, classLoader: ClassLoader) {
        val hooked = runCatching {
            val dragStateClass = XposedReflect.findClass("com.android.server.wm.DragState", classLoader)
            var count = 0
            for (method in dragStateClass.declaredMethods) {
                if (method.name != "notifyMoveLocked") continue
                val floatIndices = method.parameterTypes.mapIndexedNotNull { idx, cls ->
                    if (cls == Float::class.javaPrimitiveType || cls == Float::class.javaObjectType) idx else null
                }
                if (floatIndices.size < 2) continue
                xposed.hook(method).intercept { chain ->
                    val res = chain.proceed()
                    try {
                        val session = activePointerSessionRef.get()
                        if (session != null) {
                            val now = SystemClock.uptimeMillis()
                            if (now - maxOf(lastMoveDispatchMs, lastSyntheticMoveMs) >= 8L) {
                                val x = (chain.getArg(floatIndices[0]) as? Number)?.toFloat()
                                val y = (chain.getArg(floatIndices[1]) as? Number)?.toFloat()
                                if (x != null && y != null) {
                                    lastSyntheticMoveMs = now
                                    val msg = Message.obtain(null, MotionEvent.ACTION_MOVE, x.roundToInt(), y.roundToInt())
                                    runCatching { session.messenger.send(msg) }.onFailure {
                                        activePointerSessionRef.compareAndSet(session, null)
                                    }
                                }
                            }
                        }
                    } catch (_: Throwable) {
                    }
                    res
                }
                count++
            }
            count > 0
        }.onFailure { err ->
            XposedReflect.logWarn(xposed, TAG, "DragState.notifyMoveLocked hook skipped: ${err.message}")
        }.getOrDefault(false)
        XposedReflect.logInfo(xposed, TAG, "DragState.notifyMoveLocked hook installed=$hooked")
    }

    /**
     * Executes a microsecond-scale read-only snapshot under WMS.mGlobalLock.
     * NEVER perform Binder IPC, Settings queries, broadcasts, or disk/log IO inside [block].
     */
    private inline fun <T> withWmsGlobalLock(wms: Any, crossinline block: () -> T): T? {
        return runCatching {
            val lock = runCatching { XposedReflect.getObjectField(wms, "mGlobalLock") }.getOrNull()
            if (lock != null) {
                synchronized(lock) { block() }
            } else {
                block()
            }
        }.getOrNull()
    }

    private fun readWindowDisplaySizeLocked(winState: Any): Pair<Int, Int> {
        val dc = runCatching { XposedReflect.callMethod(winState, "getDisplayContent") }.getOrNull()
            ?: return 0 to 0
        val bounds = runCatching { XposedReflect.callMethod(dc, "getBounds") as? Rect }.getOrNull()
        if (bounds != null && bounds.width() > 0 && bounds.height() > 0) {
            cachedDisplayWidthPx = bounds.width()
            return bounds.width() to bounds.height()
        }
        val info = runCatching { XposedReflect.getObjectField(dc, "mDisplayInfo") }.getOrNull()
        if (info != null) {
            val lw = runCatching { XposedReflect.getIntField(info, "logicalWidth") }.getOrDefault(0)
            val lh = runCatching { XposedReflect.getIntField(info, "logicalHeight") }.getOrDefault(0)
            if (lw > 0 && lh > 0) {
                cachedDisplayWidthPx = lw
                return lw to lh
            }
        }
        return 0 to 0
    }

    private fun snapshotSidebarWindowsAndTopApp(wms: Any): Pair<List<SidebarWindowSnapshot>, String> {
        val excluded = setOf(
            HYPER_HALO_PKG,
            NativeSidebarGeometry.SECURITY_CENTER_PKG,
            "com.android.systemui",
            "android"
        )
        val result = withWmsGlobalLock(wms) {
            val windowMap = XposedReflect.getObjectField(wms, "mWindowMap") as? Map<*, *>
                ?: return@withWmsGlobalLock emptyList<SidebarWindowSnapshot>() to ""
            val out = ArrayList<SidebarWindowSnapshot>(4)
            var topPkg = ""
            val focused = runCatching { XposedReflect.callMethod(wms, "getFocusedWindow") }.getOrNull()
                ?: runCatching { XposedReflect.getObjectField(wms, "mCurrentFocus") }.getOrNull()
            if (focused != null) {
                val fid = readWindowIdentity(focused)
                if (!fid.pkg.isNullOrBlank() && fid.pkg !in excluded) {
                    topPkg = fid.pkg
                }
            }
            for (ws in windowMap.values) {
                if (ws == null) continue
                if (isSecurityCenterWindowFast(ws)) {
                    val id = readWindowIdentity(ws, onlyPkg = NativeSidebarGeometry.SECURITY_CENTER_PKG)
                    if (NativeSidebarGeometry.isNativeSidebarWindow(id.pkg, id.title, id.windowType)) {
                        val vis = readWindowVisibility(ws, emptyList())
                        val alphaVisible = isWindowAttrAlphaVisible(ws)
                        val frame = readWindowFrame(ws)
                        val touchable = readWindowTouchableRect(ws, frame)
                        val (dw, dh) = readWindowDisplaySizeLocked(ws)
                        out += SidebarWindowSnapshot(
                            winRef = WeakReference(ws),
                            identity = id,
                            visible = (vis == 0),
                            alphaVisible = alphaVisible,
                            touchableWindow = isWindowTouchableLocked(ws),
                            frame = frame,
                            touchable = touchable,
                            displayWidth = dw,
                            displayHeight = dh
                        )
                    }
                } else if (topPkg.isEmpty()) {
                    val vis = readWindowVisibility(ws, emptyList())
                    if (vis == 0) {
                        val id = readWindowIdentity(ws)
                        if (id.windowType == 1 && !id.pkg.isNullOrBlank() && id.pkg !in excluded) {
                            topPkg = id.pkg
                        }
                    }
                }
            }
            out to topPkg
        } ?: (emptyList<SidebarWindowSnapshot>() to "")
        return result.first to result.second.ifBlank { lastForegroundUserAppPkg }
    }

    private fun scheduleSidebarStateCheck() {
        synchronized(sidebarCheckLock) {
            val now = SystemClock.uptimeMillis()
            if (!sidebarCheckPending.get()) {
                sidebarCheckPending.set(true)
                sidebarCheckFirstScheduledMs = now
                mainHandler.postDelayed(sidebarCheckRunnable, 40L)
            } else if (now - sidebarCheckFirstScheduledMs < 110L) {
                mainHandler.removeCallbacks(sidebarCheckRunnable)
                mainHandler.postDelayed(sidebarCheckRunnable, 40L)
            }
        }
    }

    private fun readWindowIdentity(winState: Any, onlyPkg: String? = null): WindowIdentity {
        val attrs = runCatching { XposedReflect.getObjectField(winState, "mAttrs") }.getOrNull()
        val pkg = runCatching {
            attrs?.let { XposedReflect.getObjectField(it, "packageName") as? String }
        }.getOrNull() ?: runCatching {
            XposedReflect.callMethod(winState, "getOwningPackage") as? String
        }.getOrNull()
        if (onlyPkg != null && pkg != onlyPkg) {
            return WindowIdentity(pkg, null, -1, 0)
        }
        val rawTitle = runCatching {
            attrs?.let { XposedReflect.callMethod(it, "getTitle")?.toString() }
        }.getOrNull()
        val windowTag = runCatching {
            XposedReflect.callMethod(winState, "getWindowTag")?.toString()
        }.getOrNull()
        val surfaceTag = runCatching {
            val sc = XposedReflect.callMethod(winState, "getSurfaceControl") as? SurfaceControl
            sc?.toString()
        }.getOrNull()
        val resolvedTitle = when {
            !rawTitle.isNullOrBlank() && NativeSidebarGeometry.NATIVE_SIDEBAR_TITLES.any { rawTitle.contains(it) } -> rawTitle
            !windowTag.isNullOrBlank() && NativeSidebarGeometry.NATIVE_SIDEBAR_TITLES.any { windowTag.contains(it) } -> windowTag
            !surfaceTag.isNullOrBlank() && NativeSidebarGeometry.NATIVE_SIDEBAR_TITLES.any { surfaceTag.contains(it) } -> {
                NativeSidebarGeometry.NATIVE_SIDEBAR_TITLES.first { surfaceTag.contains(it) }
            }
            else -> rawTitle ?: windowTag ?: surfaceTag
        }
        val windowType = runCatching {
            attrs?.let { XposedReflect.getIntField(it, "type") } ?: -1
        }.getOrDefault(-1)
        val windowGravity = runCatching {
            attrs?.let { XposedReflect.getIntField(it, "gravity") } ?: 0
        }.getOrDefault(0)
        return WindowIdentity(pkg, resolvedTitle, windowType, windowGravity)
    }

    private fun readWindowVisibility(winState: Any, args: List<Any?>): Int {
        val fieldVis = runCatching {
            XposedReflect.getObjectField(winState, "mViewVisibility") as? Int
        }.getOrNull()
        if (fieldVis != null) return fieldVis
        for (arg in args) {
            if (arg is Int && (arg == 0 || arg == 4 || arg == 8)) {
                return arg
            }
        }
        return 8
    }

    private fun readWindowFrame(winState: Any): NativeSidebarGeometry.ScreenRect? {
        val rect = runCatching {
            XposedReflect.callMethod(winState, "getFrame") as? Rect
        }.getOrNull() ?: runCatching {
            val frames = XposedReflect.getObjectField(winState, "mWindowFrames")
            frames?.let { XposedReflect.getObjectField(it, "mFrame") as? Rect }
        }.getOrNull() ?: return null
        if (rect.right <= rect.left || rect.bottom <= rect.top) return null
        return NativeSidebarGeometry.ScreenRect(rect.left, rect.top, rect.right, rect.bottom)
    }

    private fun findWindowStateFromArgs(wms: Any, args: List<Any?>): Any? {
        for (arg in args) {
            if (arg == null) continue
            if (arg.javaClass.name.endsWith(".WindowState")) {
                return arg
            }
        }
        val lock = runCatching { XposedReflect.getObjectField(wms, "mGlobalLock") }.getOrNull()
        val lookup: () -> Any? = {
            val windowMap = runCatching {
                XposedReflect.getObjectField(wms, "mWindowMap") as? Map<*, *>
            }.getOrNull()
            var found: Any? = null
            if (windowMap != null) {
                for (arg in args) {
                    if (arg == null) continue
                    if (arg is IBinder) {
                        val hit = runCatching { windowMap[arg] }.getOrNull()
                        if (hit != null) {
                            found = hit
                            break
                        }
                    }
                    val binder = runCatching {
                        val m = XposedReflect.findMethodExact(arg.javaClass, "asBinder")
                        m.invoke(arg) as? IBinder
                    }.getOrNull() ?: continue
                    val hit = runCatching { windowMap[binder] }.getOrNull()
                    if (hit != null) {
                        found = hit
                        break
                    }
                }
            }
            found
        }
        return runCatching {
            if (lock != null) synchronized(lock) { lookup() } else lookup()
        }.getOrNull()
    }

    private fun isSecurityCenterWindowFast(winState: Any): Boolean {
        val attrs = runCatching { XposedReflect.getObjectField(winState, "mAttrs") }.getOrNull() ?: return false
        val pkg = runCatching { XposedReflect.getObjectField(attrs, "packageName") as? String }.getOrNull()
        return pkg == NativeSidebarGeometry.SECURITY_CENTER_PKG
    }

    private fun handleNativeSidebarSnapshot(
        wms: Any?,
        ctx: Context,
        snap: SidebarWindowSnapshot,
        fallbackScreenW: Int,
        fallbackScreenH: Int,
        density: Float,
        topAppPkg: String = ""
    ) {
        val targetId = snap.identity
        if (targetId.windowType == NativeSidebarGeometry.TYPE_SIDEBAR_HANDLE) {
            return
        }
        val targetWin = snap.winRef.get()
        if (!snap.visible || !snap.alphaVisible) {
            if (lastSidebarVisible && (targetWin == null || activeNativeSidebarRef?.get() === targetWin)) {
                notifySidebarHidden()
            }
            return
        }
        val screenW = snap.displayWidth.takeIf { it > 0 } ?: fallbackScreenW
        val screenH = snap.displayHeight.takeIf { it > 0 } ?: fallbackScreenH
        if (NativeSidebarGeometry.isCompactLandscape(screenW, screenH, density)) {
            if (lastSidebarVisible) {
                notifySidebarHidden()
            }
            return
        }
        val frameRect = snap.frame
        val touchableRect = snap.touchable

        val rawBounds = runCatching {
            Settings.Secure.getString(ctx.contentResolver, "sidebar_bounds")
        }.getOrNull()
        val dockLineLocation = runCatching {
            Settings.Global.getInt(ctx.contentResolver, "dock_line_location", 0)
        }.getOrDefault(0)

        val now = SystemClock.uptimeMillis()
        val recentEdgeSide = if (now - lastEdgeTouchUptimeMs <= 3000L) {
            when (lastEdgeTouchSide) {
                -1 -> com.hyperhalo.core.PortalSide.LEFT
                1 -> com.hyperhalo.core.PortalSide.RIGHT
                else -> null
            }
        } else {
            null
        }
        val recentEdgeTouchY = if (now - lastEdgeTouchUptimeMs <= 3000L && lastEdgeTouchY > 0) {
            lastEdgeTouchY
        } else {
            null
        }
        val handleBounds = NativeSidebarGeometry.selectHandleBounds(
            raw = rawBounds,
            screenW = screenW,
            preferredSide = recentEdgeSide,
            preferredY = recentEdgeTouchY,
            dockLineLocation = dockLineLocation
        )
        val collapsedFallback = if (snap.touchableWindow) {
            when {
                touchableRect != null && NativeSidebarGeometry.isCollapsedToolboxButtonRect(touchableRect, screenW, screenH, density) -> touchableRect
                frameRect != null && NativeSidebarGeometry.isCollapsedToolboxButtonRect(frameRect, screenW, screenH, density) -> frameRect
                else -> null
            }
        } else {
            null
        }
        val visualRect = collapsedFallback ?: NativeSidebarGeometry.resolveVisualSidebarRect(
            windowFrame = frameRect,
            windowType = targetId.windowType,
            windowGravity = targetId.windowGravity,
            handleBounds = handleBounds,
            dockLineLocation = dockLineLocation,
            screenW = screenW,
            screenH = screenH,
            density = density,
            recentEdgeSide = recentEdgeSide,
            touchableRect = touchableRect,
            recentEdgeTouchY = recentEdgeTouchY
        )

        if (visualRect == null) {
            if (lastSidebarVisible && (targetWin == null || activeNativeSidebarRef?.get() === targetWin)) {
                notifySidebarHidden()
            }
            return
        }

        val isExactNarrow =
            (touchableRect != null && NativeSidebarGeometry.isExpandedSidebarRect(touchableRect, screenW, screenH, density)) ||
                (frameRect != null && NativeSidebarGeometry.isExpandedSidebarRect(frameRect, screenW, screenH, density))

        val wasVisible = lastSidebarVisible
        val rectChanged = lastSidebarRect != visualRect
        if (wasVisible && !rectChanged && (now - lastSidebarNotifyMs) < 80L) {
            return
        }
        lastSidebarVisible = true
        lastSidebarRect = visualRect
        lastSidebarNotifyMs = now
        activeNativeSidebarRef = targetWin?.let { WeakReference(it) }

        val resolvedTopAppPkg = topAppPkg.ifBlank { resolveTopUserAppPackage(wms) }
        if (!wasVisible || rectChanged) {
            xposedRef?.let { xp ->
                XposedReflect.logInfo(
                    xp,
                    TAG,
                    "sidebar title=${targetId.title} frame=$frameRect touchable=$touchableRect resolved=$visualRect wmsNarrow=$isExactNarrow edgeSide=$recentEdgeSide edgeY=$recentEdgeTouchY topApp=$resolvedTopAppPkg"
                )
            }
        }
        if (!wasVisible) {
            mainHandler.removeCallbacks(sidebarRescanRunnable)
            mainHandler.removeCallbacks(sidebarMidRescanRunnable)
            mainHandler.removeCallbacks(sidebarLateRescanRunnable)
            mainHandler.postDelayed(sidebarRescanRunnable, 80L)
            mainHandler.postDelayed(sidebarMidRescanRunnable, 170L)
            mainHandler.postDelayed(sidebarLateRescanRunnable, 260L)
        }

        val extras = Bundle().apply {
            putInt("left", visualRect.left)
            putInt("top", visualRect.top)
            putInt("right", visualRect.right)
            putInt("bottom", visualRect.bottom)
            putString("title", targetId.title.orEmpty())
            putString("top_app_pkg", resolvedTopAppPkg)
            putBoolean("exact", false)
            putBoolean("wms_narrow", isExactNarrow)
        }
        executeSafe(bridgeIpcExecutor, "nativeSidebarShown") {
            val identity = Binder.clearCallingIdentity()
            val bridgeReply = try {
                runCatching {
                    ctx.contentResolver.call(
                        com.hyperhalo.core.PortalBridgeProvider.CONTENT_URI,
                        com.hyperhalo.core.PortalBridgeProvider.METHOD_NATIVE_SIDEBAR_SHOWN,
                        null,
                        extras
                    )
                }.getOrNull()
            } finally {
                Binder.restoreCallingIdentity(identity)
            }
            if (bridgeReply != null) {
                if (!bridgeReply.getBoolean(com.hyperhalo.core.PortalBridgeProvider.KEY_HAS_STASH, true)) {
                    stashActiveHint = false
                    stashLikelyHasItems = false
                    lastSidebarVisible = false
                    lastSidebarRect = null
                    activeNativeSidebarRef = null
                }
                return@executeSafe
            }
            val fallbackMessenger = activeStashMessengerRef.get() ?: return@executeSafe
            val msg = Message.obtain(null, MSG_SIDEBAR_SHOWN).apply { data = extras }
            runCatching { fallbackMessenger.send(msg) }.onFailure {
                activeStashMessengerRef.compareAndSet(fallbackMessenger, null)
            }
        }
    }

    private fun triggerOpenTransferStationFromHook() {
        val ctx = wmsContext ?: resolveSystemContext()
        executeSafe(bridgeIpcExecutor, "openTransferStation") {
            val bridgeOk = if (ctx != null) {
                val identity = Binder.clearCallingIdentity()
                try {
                    runCatching {
                        ctx.contentResolver.call(
                            com.hyperhalo.core.PortalBridgeProvider.CONTENT_URI,
                            com.hyperhalo.core.PortalBridgeProvider.METHOD_OPEN_TRANSFER_STATION,
                            null,
                            null
                        )
                    }.getOrNull() != null
                } finally {
                    Binder.restoreCallingIdentity(identity)
                }
            } else {
                false
            }
            if (bridgeOk) return@executeSafe
            val fallbackMessenger = activeStashMessengerRef.get() ?: return@executeSafe
            runCatching {
                fallbackMessenger.send(Message.obtain(null, MSG_OPEN_TRANSFER_STATION))
            }.onFailure {
                activeStashMessengerRef.compareAndSet(fallbackMessenger, null)
            }
        }
    }

    private fun notifySidebarHidden() {
        synchronized(sidebarCheckLock) {
            sidebarCheckPending.set(false)
            sidebarCheckFirstScheduledMs = 0L
            mainHandler.removeCallbacks(sidebarCheckRunnable)
        }
        mainHandler.removeCallbacks(sidebarRescanRunnable)
        mainHandler.removeCallbacks(sidebarMidRescanRunnable)
        mainHandler.removeCallbacks(sidebarLateRescanRunnable)
        if (!lastSidebarVisible) return
        lastSidebarVisible = false
        lastSidebarRect = null
        activeNativeSidebarRef = null
        lastSidebarNotifyMs = SystemClock.uptimeMillis()
        val ctx = wmsContext ?: resolveSystemContext()
        executeSafe(bridgeIpcExecutor, "nativeSidebarHidden") {
            val bridgeOk = if (ctx != null) {
                val identity = Binder.clearCallingIdentity()
                try {
                    runCatching {
                        ctx.contentResolver.call(
                            com.hyperhalo.core.PortalBridgeProvider.CONTENT_URI,
                            com.hyperhalo.core.PortalBridgeProvider.METHOD_NATIVE_SIDEBAR_HIDDEN,
                            null,
                            null
                        )
                    }.getOrNull() != null
                } finally {
                    Binder.restoreCallingIdentity(identity)
                }
            } else {
                false
            }
            if (bridgeOk) return@executeSafe
            val fallbackMessenger = activeStashMessengerRef.get() ?: return@executeSafe
            runCatching {
                fallbackMessenger.send(Message.obtain(null, MSG_SIDEBAR_HIDDEN))
            }.onFailure {
                activeStashMessengerRef.compareAndSet(fallbackMessenger, null)
            }
        }
    }

    private fun dismissFocusedNativeSidebar(xposed: XposedInterface) {
        val identity = Binder.clearCallingIdentity()
        try {
            val ctx = wmsContext ?: resolveSystemContext()
            val wms = wmsInstanceRef?.get()
            val focusedIsSidebar = if (wms != null) {
                withWmsGlobalLock(wms) {
                    val focusedWin = runCatching { XposedReflect.callMethod(wms, "getFocusedWindow") }.getOrNull()
                        ?: runCatching { XposedReflect.getObjectField(wms, "mCurrentFocus") }.getOrNull()
                        ?: return@withWmsGlobalLock false
                    val id = readWindowIdentity(focusedWin)
                    NativeSidebarGeometry.isNativeSidebarWindow(id.pkg, id.title, id.windowType)
                } ?: false
            } else {
                false
            }
            val toolBoxShown = ctx?.let {
                runCatching {
                    Settings.Global.getInt(it.contentResolver, "tool_box_show_state", 0) != 0
                }.getOrDefault(false)
            } ?: false

            if (!focusedIsSidebar && !lastSidebarVisible && !toolBoxShown) {
                return
            }

            if (ctx != null) {
                runCatching {
                    val hideIntent = Intent("com.android.systemui.fsgesture").apply {
                        setPackage(NativeSidebarGeometry.SECURITY_CENTER_PKG)
                    }
                    ctx.sendBroadcast(hideIntent)
                }.onFailure { err ->
                    XposedReflect.logWarn(xposed, TAG, "dismissNativeSidebar broadcast failed: ${err.message}")
                }
            }

            if (!focusedIsSidebar) {
                return
            }
            val now = SystemClock.uptimeMillis()
            lastSelfInjectBackUptimeMs = now
            val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK, 0)
            val up = KeyEvent(now, now + 16L, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK, 0)
            injectSystemInputEvent(xposed, down)
            injectSystemInputEvent(xposed, up)
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    private fun injectSystemInputEvent(xposed: XposedInterface, event: InputEvent): Boolean {
        if (!inputMgrLookupDone) {
            synchronized(this) {
                if (!inputMgrLookupDone) {
                    val mgr = runCatching {
                        val cls = XposedReflect.findClass("android.hardware.input.InputManagerGlobal", systemClassLoader)
                        XposedReflect.callStaticMethod(cls, "getInstance")
                    }.getOrNull() ?: runCatching {
                        val cls = XposedReflect.findClass("android.hardware.input.InputManager", systemClassLoader)
                        XposedReflect.callStaticMethod(cls, "getInstance")
                    }.getOrNull()
                    if (mgr != null) {
                        cachedInputManager = mgr
                        cachedInjectInputMethod = runCatching {
                            XposedReflect.findMethodExact(
                                mgr.javaClass,
                                "injectInputEvent",
                                InputEvent::class.java,
                                Int::class.javaPrimitiveType!!
                            )
                        }.getOrNull() ?: mgr.javaClass.methods.firstOrNull {
                            it.name == "injectInputEvent" && it.parameterTypes.size == 2
                        }
                    }
                    inputMgrLookupDone = true
                }
            }
        }
        val inputMgr = cachedInputManager ?: return false
        val injectMethod = cachedInjectInputMethod ?: return false
        return runCatching {
            injectMethod.invoke(inputMgr, event, 0)
            true
        }.onFailure { err ->
            XposedReflect.logWarn(xposed, TAG, "injectSystemInputEvent failed: ${err.message}")
        }.getOrDefault(false)
    }

    private fun injectSystemBackPress(xposed: XposedInterface) {
        val identity = Binder.clearCallingIdentity()
        try {
            val now = SystemClock.uptimeMillis()
            lastSelfInjectBackUptimeMs = now
            val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK, 0)
            val up = KeyEvent(now, now + 16L, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK, 0)
            injectSystemInputEvent(xposed, down)
            injectSystemInputEvent(xposed, up)
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    private fun injectSystemMouseScroll(
        xposed: XposedInterface,
        x: Float,
        y: Float,
        vscroll: Float,
        hscroll: Float
    ) {
        val identity = Binder.clearCallingIdentity()
        var event: MotionEvent? = null
        try {
            val now = SystemClock.uptimeMillis()
            val props = arrayOf(
                MotionEvent.PointerProperties().apply {
                    id = 0
                    toolType = MotionEvent.TOOL_TYPE_MOUSE
                }
            )
            val coords = arrayOf(
                MotionEvent.PointerCoords().apply {
                    this.x = x
                    this.y = y
                    setAxisValue(MotionEvent.AXIS_VSCROLL, vscroll)
                    setAxisValue(MotionEvent.AXIS_HSCROLL, hscroll)
                }
            )
            event = MotionEvent.obtain(
                now,
                now,
                MotionEvent.ACTION_SCROLL,
                1,
                props,
                coords,
                0,
                0,
                1f,
                1f,
                0,
                0,
                InputDevice.SOURCE_MOUSE,
                0
            )
            injectSystemInputEvent(xposed, event)
        } finally {
            runCatching { event?.recycle() }
            Binder.restoreCallingIdentity(identity)
        }
    }

    private fun handleReadHyperHaloLogcat(replyMessenger: Messenger) {
        if (!logcatInFlight.compareAndSet(false, true)) {
            val busyReply = Message.obtain(null, MSG_LOGCAT_RESULT).apply {
                data = Bundle().apply {
                    putString("logcat", "logcat busy")
                    putInt("exit_code", -3)
                }
            }
            runCatching { replyMessenger.send(busyReply) }
            return
        }
        executeSafe(diagnosticExecutor, "readHyperHaloLogcat") {
            try {
                val identity = Binder.clearCallingIdentity()
                var exitCode = -1
                val logText = try {
                    val proc = ProcessBuilder(
                        "logcat",
                        "-d",
                        "-t",
                        "200",
                        "-b",
                        "main",
                        "-v",
                        "time",
                        "-s",
                        "HyperHalo.Entry:V",
                        "HyperHalo.Capture:V",
                        "HyperHalo.ContentExt:V",
                        "HyperHalo.SystemServer:V",
                        "HyperHalo.Extractor:V",
                        "HyperHalo.AICR:V",
                        "HyperFreeformLauncher:V",
                        "HyperMaterialHelper:V",
                        "PortalOverlayController:V",
                        "PortalBridgeProvider:V",
                        "TransferStation:V",
                        "BigBangPanel:V"
                    ).redirectErrorStream(true).start()
                    val timedOut = AtomicBoolean(false)
                    val killWatchdog = Runnable {
                        timedOut.set(true)
                        runCatching { proc.destroyForcibly() }
                    }
                    mainHandler.postDelayed(killWatchdog, 1500L)
                    val ring = ArrayDeque<String>(180)
                    var totalChars = 0
                    try {
                        proc.inputStream.bufferedReader().use { reader ->
                            while (true) {
                                val line = reader.readLine() ?: break
                                val trimmed = line.trimEnd()
                                if (trimmed.isBlank() || trimmed.startsWith("--------- beginning of ")) continue
                                if (ring.size >= 180) {
                                    totalChars -= ring.removeFirst().length + 1
                                }
                                ring.addLast(trimmed)
                                totalChars += trimmed.length + 1
                                while (totalChars > 24_000 && ring.size > 1) {
                                    totalChars -= ring.removeFirst().length + 1
                                }
                            }
                        }
                        val finished = proc.waitFor(300L, TimeUnit.MILLISECONDS)
                        exitCode = if (timedOut.get() || !finished) -2 else proc.exitValue()
                    } finally {
                        mainHandler.removeCallbacks(killWatchdog)
                        runCatching { proc.destroyForcibly() }
                    }
                    val joined = ring.joinToString("\n")
                    if (joined.length > 24_000) joined.takeLast(24_000) else joined
                } catch (err: Throwable) {
                    "logcat error: ${err.javaClass.simpleName}: ${err.message}"
                } finally {
                    Binder.restoreCallingIdentity(identity)
                }
                val reply = Message.obtain(null, MSG_LOGCAT_RESULT).apply {
                    data = Bundle().apply {
                        putString("logcat", logText)
                        putInt("exit_code", exitCode)
                    }
                }
                runCatching { replyMessenger.send(reply) }
            } finally {
                logcatInFlight.set(false)
            }
        }
    }

    private fun destroyLumaWatchEntry(entry: LumaWatchEntry) {
        entry.deathRecipient?.let { recipient ->
            runCatching { entry.messenger.binder?.unlinkToDeath(recipient, 0) }
        }
        runCatching { entry.sampler.destroy() }
    }

    private fun handleLumaWatchBroadcast(xposed: XposedInterface, intent: Intent) {
        val op = runCatching { intent.getStringExtra("op") }.getOrNull().orEmpty()
        when (op) {
            "remove" -> {
                val watchId = runCatching { intent.getIntExtra("watch_id", -1) }.getOrDefault(-1)
                if (watchId > 0) {
                    val removeSeq = lumaWatchSeq.compute(watchId) { _, v -> (v ?: 0) + 1 } ?: 1
                    val removeEpoch = lumaClearEpoch.get()
                    executeSafe(lumaWatchExecutor, "lumaWatchRemove") {
                        if (lumaClearEpoch.get() == removeEpoch && lumaWatchSeq[watchId] == removeSeq) {
                            activeLumaWatches.remove(watchId)?.let { destroyLumaWatchEntry(it) }
                            lumaWatchSeq.remove(watchId, removeSeq)
                        }
                    }
                }
            }
            "clear_all" -> {
                val clearEpoch = lumaClearEpoch.incrementAndGet()
                executeSafe(lumaWatchExecutor, "lumaWatchClearAll") {
                    val staleKeys = activeLumaWatches.entries
                        .filter { it.value.epoch < clearEpoch }
                        .map { it.key }
                    for (key in staleKeys) {
                        activeLumaWatches.remove(key)?.let { destroyLumaWatchEntry(it) }
                    }
                }
            }
            "upsert" -> {
                if (lumaSamplerUnavailable) return
                val watchId = runCatching { intent.getIntExtra("watch_id", -1) }.getOrDefault(-1)
                val left = runCatching { intent.getIntExtra("left", 0) }.getOrDefault(0)
                val top = runCatching { intent.getIntExtra("top", 0) }.getOrDefault(0)
                val right = runCatching { intent.getIntExtra("right", 0) }.getOrDefault(0)
                val bottom = runCatching { intent.getIntExtra("bottom", 0) }.getOrDefault(0)
                val stopTitle = runCatching { intent.getStringExtra("stop_title").orEmpty() }.getOrDefault("")
                val messenger = extractMessenger(intent)?.takeIf { it.binder?.isBinderAlive == true }
                if (watchId <= 0 || right <= left || bottom <= top || messenger == null) return
                val rect = Rect(left, top, right, bottom)
                val epoch = lumaClearEpoch.get()
                val seq = lumaWatchSeq.compute(watchId) { _, v -> (v ?: 0) + 1 } ?: 1
                executeSafe(lumaWatchExecutor, "lumaWatchUpsert") {
                    upsertLumaWatch(xposed, watchId, rect, stopTitle, messenger, epoch, seq, attempt = 0)
                }
            }
        }
    }

    private fun upsertLumaWatch(
        xposed: XposedInterface,
        watchId: Int,
        rect: Rect,
        stopTitle: String,
        messenger: Messenger,
        epoch: Long,
        seq: Int,
        attempt: Int
    ) {
        if (lumaSamplerUnavailable) return
        if (lumaClearEpoch.get() != epoch || lumaWatchSeq[watchId] != seq) return
        if (messenger.binder?.isBinderAlive != true) {
            activeLumaWatches.remove(watchId)?.let { destroyLumaWatchEntry(it) }
            return
        }
        val existing = activeLumaWatches[watchId]
        val wms = wmsInstanceRef?.get()
        val cachedStopLayer = if (existing != null &&
            existing.stopTitle == stopTitle &&
            existing.stopLayer != null &&
            runCatching { existing.stopLayer.isValid }.getOrDefault(false)
        ) {
            existing.stopLayer
        } else {
            null
        }
        val stopLayer = cachedStopLayer ?: if (wms != null) findStopLayerForTitle(wms, stopTitle) else null
        if (stopLayer == null) {
            if (attempt < 4) {
                mainHandler.postDelayed({
                    executeSafe(lumaWatchExecutor, "lumaWatchRetry") {
                        upsertLumaWatch(xposed, watchId, rect, stopTitle, messenger, epoch, seq, attempt + 1)
                    }
                }, 25L)
            }
            return
        }
        if (lumaClearEpoch.get() != epoch || lumaWatchSeq[watchId] != seq) return
        val entry = if (existing != null && existing.messenger.binder === messenger.binder) {
            if (existing.epoch != epoch || existing.stopTitle != stopTitle || existing.stopLayer !== stopLayer) {
                existing.copy(epoch = epoch, stopTitle = stopTitle, stopLayer = stopLayer).also {
                    activeLumaWatches[watchId] = it
                }
            } else {
                existing
            }
        } else {
            if (existing == null && activeLumaWatches.size >= MAX_LUMA_WATCHES) {
                val oldestKey = activeLumaWatches.keys.firstOrNull()
                if (oldestKey != null) {
                    activeLumaWatches.remove(oldestKey)?.let { destroyLumaWatchEntry(it) }
                }
            }
            existing?.let { destroyLumaWatchEntry(it) }
            val sampler = try {
                SystemLumaSampler(lumaWatchExecutor) { medianLuma ->
                    val cur = activeLumaWatches[watchId] ?: return@SystemLumaSampler
                    if (cur.messenger.binder?.isBinderAlive != true) {
                        activeLumaWatches.remove(watchId)?.let { destroyLumaWatchEntry(it) }
                        return@SystemLumaSampler
                    }
                    val scaled = (medianLuma.coerceIn(0f, 1f) * 10000f).roundToInt()
                    runCatching {
                        cur.messenger.send(Message.obtain(null, MSG_LUMA_SAMPLE, watchId, scaled))
                    }.onFailure {
                        activeLumaWatches.remove(watchId)?.let { destroyLumaWatchEntry(it) }
                    }
                }
            } catch (err: LinkageError) {
                lumaSamplerUnavailable = true
                XposedReflect.logWarn(xposed, TAG, "SystemLumaSampler unavailable: ${err.message}")
                return
            }
            val deathRecipient = IBinder.DeathRecipient {
                executeSafe(lumaWatchExecutor, "lumaWatchBinderDied") {
                    val cur = activeLumaWatches[watchId]
                    if (cur != null && cur.messenger.binder === messenger.binder) {
                        activeLumaWatches.remove(watchId)?.let { destroyLumaWatchEntry(it) }
                        lumaWatchSeq.remove(watchId, seq)
                    }
                }
            }
            val linked = runCatching {
                messenger.binder?.linkToDeath(deathRecipient, 0)
                true
            }.getOrDefault(false)
            LumaWatchEntry(
                watchId = watchId,
                epoch = epoch,
                sampler = sampler,
                messenger = messenger,
                deathRecipient = if (linked) deathRecipient else null,
                stopTitle = stopTitle,
                stopLayer = stopLayer
            ).also {
                activeLumaWatches[watchId] = it
            }
        }
        if (lumaClearEpoch.get() != epoch || lumaWatchSeq[watchId] != seq) {
            activeLumaWatches.remove(watchId)?.let { destroyLumaWatchEntry(it) }
            return
        }
        val ok = runCatching { entry.sampler.update(stopLayer, rect) }.getOrDefault(false)
        if (!ok && BuildConfig.DEBUG) {
            XposedReflect.logWarn(xposed, TAG, "lumaWatch($watchId) register failed for stop=$stopTitle rect=$rect")
        }
    }

    private fun findStopLayerForTitle(wms: Any, stopTitle: String): SurfaceControl? {
        return withWmsGlobalLock(wms) {
            val windowMap = XposedReflect.getObjectField(wms, "mWindowMap") as? Map<*, *>
                ?: return@withWmsGlobalLock null
            var exactMatch: Any? = null
            var backdropMatch: Any? = null
            var dockMatch: Any? = null
            var fallbackMatch: Any? = null
            for (winState in windowMap.values) {
                if (winState == null) continue
                val id = readWindowIdentity(winState, onlyPkg = HYPER_HALO_PKG)
                if (id.pkg != HYPER_HALO_PKG) continue
                val vis = readWindowVisibility(winState, emptyList())
                if (vis != 0) continue
                val title = id.title.orEmpty()
                if (stopTitle.isNotEmpty() && title.contains(stopTitle)) {
                    exactMatch = winState
                    break
                }
                if (backdropMatch == null && title.contains("HyperHaloBackdrop")) {
                    backdropMatch = winState
                }
                if (dockMatch == null && title.contains("HyperHaloDock")) {
                    dockMatch = winState
                }
                if (fallbackMatch == null) {
                    fallbackMatch = winState
                }
            }
            val chosen = if (stopTitle.contains("HyperHaloBackdrop") || stopTitle.contains("HyperHaloDock")) {
                exactMatch ?: backdropMatch ?: dockMatch
            } else {
                exactMatch ?: backdropMatch ?: fallbackMatch
            } ?: return@withWmsGlobalLock null
            val sc = runCatching { XposedReflect.callMethod(chosen, "getSurfaceControl") as? SurfaceControl }.getOrNull()
            sc?.takeIf { it.isValid }
        }
    }

    private fun decodeScaledOcrBitmap(imageBytes: ByteArray): Bitmap? {
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size, bounds)
            val srcW = bounds.outWidth
            val srcH = bounds.outHeight
            if (srcW <= 0 || srcH <= 0) return@runCatching null
            var sample = 1
            while (
                (srcW / sample > MAX_OCR_SIDE) ||
                (srcH / sample > MAX_OCR_SIDE) ||
                ((srcW / sample).toLong() * (srcH / sample).toLong() > MAX_OCR_PIXELS.toLong())
            ) {
                sample *= 2
            }
            val raw = BitmapFactory.decodeByteArray(
                imageBytes,
                0,
                imageBytes.size,
                BitmapFactory.Options().apply { inSampleSize = sample }
            ) ?: return@runCatching null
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

    private fun resolveAicrPackageContext(ctx: Context): Context? {
        val pkgInfo = runCatching { ctx.packageManager.getPackageInfo("com.xiaomi.aicr", 0) }.getOrNull()
        val currentVersion = pkgInfo?.longVersionCode ?: -1L
        val currentUpdateTime = pkgInfo?.lastUpdateTime ?: -1L
        synchronized(aicrCtxLock) {
            val cached = cachedAicrPkgCtx
            if (cached != null &&
                currentVersion > 0L &&
                cachedAicrVersionCode == currentVersion &&
                cachedAicrLastUpdateTime == currentUpdateTime
            ) {
                return cached
            }
            val fresh = runCatching {
                ctx.createPackageContext(
                    "com.xiaomi.aicr",
                    Context.CONTEXT_INCLUDE_CODE or Context.CONTEXT_IGNORE_SECURITY
                )
            }.getOrNull()
            if (fresh != null) {
                cachedAicrPkgCtx = fresh
                cachedAicrVersionCode = currentVersion
                cachedAicrLastUpdateTime = currentUpdateTime
            }
            return fresh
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
        val replied = AtomicBoolean(false)
        fun replyOnce(ok: Boolean, text: String, diagnostic: String) {
            if (replied.compareAndSet(false, true)) {
                sendOcrReply(replyMessenger, ok = ok, text = text, diagnostic = diagnostic)
            }
        }
        ocrExecutor.execute {
            val bitmap = decodeScaledOcrBitmap(imageBytes)
            if (bitmap == null) {
                replyOnce(ok = false, text = "", diagnostic = "bitmap decode failed in system_server")
                return@execute
            }

            val latch = CountDownLatch(1)
            val binderRef = AtomicReference<IBinder?>(null)
            val boundFlag = AtomicBoolean(false)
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
            fun unbindOnce() {
                if (boundFlag.compareAndSet(true, false)) {
                    runCatching { ctx.unbindService(conn) }
                }
            }

            val worker = Thread({
                val identity = Binder.clearCallingIdentity()
                try {
                    val bindIntent = Intent("com.xiaomi.aicr.access.AICR_ENGINE").apply {
                        component = ComponentName("com.xiaomi.aicr", "com.xiaomi.aicr.access.AiCrCoreService")
                    }
                    val bound = ctx.bindService(bindIntent, conn, Context.BIND_AUTO_CREATE)
                    boundFlag.set(true)
                    if (!bound || !latch.await(4000L, TimeUnit.MILLISECONDS)) {
                        replyOnce(ok = false, text = "", diagnostic = "system_server bind AiCrCoreService timeout (bound=$bound)")
                        return@Thread
                    }
                    val binder = binderRef.get()
                    if (binder == null) {
                        replyOnce(ok = false, text = "", diagnostic = "system_server AiCrCoreService binder null")
                        return@Thread
                    }
                    val descriptor = runCatching { binder.interfaceDescriptor }.getOrNull().orEmpty()
                    val pkgCtx = resolveAicrPackageContext(ctx)
                    if (pkgCtx == null) {
                        replyOnce(ok = false, text = "", diagnostic = "createPackageContext(com.xiaomi.aicr) failed")
                        return@Thread
                    }
                    val cl = pkgCtx.classLoader
                    val coreStub = Class.forName(
                        if (descriptor.isNotBlank()) "$descriptor\$Stub" else "com.xiaomi.aicr.IAiCrCoreService\$Stub",
                        false,
                        cl
                    )
                    val coreProxy = coreStub.getDeclaredMethod("asInterface", IBinder::class.java)
                        .invoke(null, binder)
                    if (coreProxy == null) {
                        replyOnce(ok = false, text = "", diagnostic = "IAiCrCoreService proxy null")
                        return@Thread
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
                            replyOnce(ok = false, text = "", diagnostic = "system_server no vision binder ($lastDiag)")
                            return@Thread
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
                            replyOnce(ok = false, text = "", diagnostic = "IVisionService proxy null")
                            return@Thread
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
                        replyOnce(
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
                    replyOnce(ok = false, text = "", diagnostic = "system_server error: ${t.cause?.message ?: t.message}")
                } finally {
                    unbindOnce()
                    if (!bitmap.isRecycled) bitmap.recycle()
                    Binder.restoreCallingIdentity(identity)
                }
            }, "HyperHalo-OCR-Worker").apply { isDaemon = true }

            worker.start()
            runCatching { worker.join(SYSTEM_OCR_HARD_TIMEOUT_MS) }
            if (worker.isAlive) {
                XposedReflect.logWarn(xposed, TAG, "system_server AICR OCR hard timeout (${SYSTEM_OCR_HARD_TIMEOUT_MS}ms)")
                replyOnce(ok = false, text = "", diagnostic = "system_server AICR OCR hard timeout")
                unbindOnce()
                runCatching { worker.interrupt() }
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

    private fun extractRelayMessengerFromBundle(bundle: Bundle): Messenger? {
        return runCatching {
            bundle.classLoader = SystemServerHook::class.java.classLoader
            @Suppress("DEPRECATION")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                bundle.getParcelable(PortalBridgeProvider.KEY_HOST_MESSENGER, Messenger::class.java)
            } else {
                bundle.getParcelable(PortalBridgeProvider.KEY_HOST_MESSENGER) as? Messenger
            }
        }.getOrNull()
    }

    private fun sendBridgeRelayReply(
        replyMessenger: Messenger?,
        replyBundle: Bundle?,
        pfd: ParcelFileDescriptor? = null
    ) {
        if (replyMessenger == null || replyMessenger.binder?.isBinderAlive != true) return
        val msg = Message.obtain(null, MSG_BRIDGE_CALL_REPLY).apply {
            data = Bundle().apply {
                if (replyBundle != null) putBundle(KEY_RELAY_REPLY_BUNDLE, replyBundle)
                if (pfd != null) putParcelable(KEY_RELAY_PFD, pfd)
            }
        }
        runCatching { replyMessenger.send(msg) }
    }

    private fun handleHostBridgeRelayBroadcast(
        xposed: XposedInterface,
        intent: Intent,
        callingUid: Int
    ) {
        val method = runCatching { intent.getStringExtra(KEY_RELAY_METHOD) }.getOrNull()
        val arg = runCatching { intent.getStringExtra(KEY_RELAY_ARG) }.getOrNull()
        val rawExtras = runCatching { intent.getBundleExtra(KEY_RELAY_EXTRAS) }.getOrNull()
        val withPfd = runCatching { intent.getBooleanExtra(KEY_RELAY_WITH_PFD, false) }.getOrDefault(false)
        val replyMessenger = extractMessenger(intent)

        if (callingUid <= 0 || !isAllowedHostRelayMethod(method)) {
            sendBridgeRelayReply(replyMessenger, null)
            return
        }

        executeSafe(hostBridgeRelayExecutor, "hostBridgeRelay") {
            val identity = Binder.clearCallingIdentity()
            try {
                val ctx = wmsContext ?: run {
                    sendBridgeRelayReply(replyMessenger, null)
                    return@executeSafe
                }
                val isPrivileged = callingUid == Process.SYSTEM_UID || callingUid == 0
                val callerPkgs = if (isPrivileged) {
                    emptySet()
                } else {
                    runCatching {
                        ctx.packageManager.getPackagesForUid(callingUid)?.toSet().orEmpty()
                    }.getOrDefault(emptySet())
                }
                if (!isPrivileged && callerPkgs.isEmpty()) {
                    sendBridgeRelayReply(replyMessenger, null)
                    return@executeSafe
                }

                val safeExtras = rawExtras?.let { Bundle(it) } ?: Bundle()
                safeExtras.classLoader = SystemServerHook::class.java.classLoader

                if (method == PortalBridgeProvider.METHOD_REGISTER_HOST_MESSENGER) {
                    val pkg = safeExtras.getString(PortalBridgeProvider.KEY_HOST_PKG).orEmpty().trim()
                        .ifEmpty { callerPkgs.firstOrNull().orEmpty() }
                    if (!isPrivileged && pkg !in callerPkgs) {
                        XposedReflect.logWarn(xposed, TAG, "hostBridgeRelay rejected spoofed register pkg=$pkg uid=$callingUid")
                        sendBridgeRelayReply(replyMessenger, null)
                        return@executeSafe
                    }
                    if (pkg.isNotBlank()) {
                        safeExtras.putString(PortalBridgeProvider.KEY_HOST_PKG, pkg)
                        val hostMessenger = extractRelayMessengerFromBundle(safeExtras)
                        if (hostMessenger != null && hostMessenger.binder?.isBinderAlive == true) {
                            cachedHostMessengers[pkg] = CachedHostMessenger(
                                messenger = hostMessenger,
                                isResumed = safeExtras.getBoolean(PortalBridgeProvider.KEY_RESUMED, false),
                                updatedAtMs = SystemClock.uptimeMillis()
                            )
                        }
                    }
                } else if (!isPrivileged && (
                        method == PortalBridgeProvider.METHOD_COLLECT_ITEM ||
                            method == PortalBridgeProvider.METHOD_OPEN_PORTAL ||
                            method == PortalBridgeProvider.METHOD_BEGIN_RECENT_MEDIA ||
                            method == PortalBridgeProvider.METHOD_ABORT_RECENT_MEDIA ||
                            method == PortalBridgeProvider.METHOD_CACHE_RECENT_MEDIA
                        )
                ) {
                    val srcPkg = safeExtras.getString(PortalOverlayService.EXTRA_SOURCE_PKG).orEmpty().trim()
                        .ifEmpty { callerPkgs.first() }
                    if (srcPkg !in callerPkgs) {
                        XposedReflect.logWarn(xposed, TAG, "hostBridgeRelay rejected spoofed srcPkg=$srcPkg uid=$callingUid method=$method")
                        sendBridgeRelayReply(replyMessenger, null)
                        return@executeSafe
                    }
                    safeExtras.putString(PortalOverlayService.EXTRA_SOURCE_PKG, srcPkg)
                }

                val result = runCatching {
                    ctx.contentResolver.call(PortalBridgeProvider.CONTENT_URI, method!!, arg, safeExtras)
                }.onFailure { err ->
                    XposedReflect.logWarn(xposed, TAG, "hostBridgeRelay call($method) failed: ${err.message}")
                }.getOrNull()

                if (method == PortalBridgeProvider.METHOD_ALLOC_CAPTURE && withPfd && result != null) {
                    var pfd: ParcelFileDescriptor? = null
                    try {
                        val writeUriStr = result.getString(PortalBridgeProvider.KEY_WRITE_URI)
                        if (!writeUriStr.isNullOrBlank()) {
                            pfd = runCatching {
                                ctx.contentResolver.openFileDescriptor(Uri.parse(writeUriStr), "wt")
                            }.onFailure { err ->
                                XposedReflect.logWarn(xposed, TAG, "hostBridgeRelay openFileDescriptor failed: ${err.message}")
                            }.getOrNull()
                        }
                        sendBridgeRelayReply(replyMessenger, result, pfd)
                    } finally {
                        runCatching { pfd?.close() }
                    }
                } else {
                    sendBridgeRelayReply(replyMessenger, result)
                }
            } finally {
                Binder.restoreCallingIdentity(identity)
            }
        }
    }

    private fun replayCachedHostMessenger(xposed: XposedInterface, targetPkg: String) {
        executeSafe(hostBridgeRelayExecutor, "replayHostMessenger") {
            val cached = cachedHostMessengers[targetPkg] ?: return@executeSafe
            if (cached.messenger.binder?.isBinderAlive != true) {
                cachedHostMessengers.remove(targetPkg, cached)
                return@executeSafe
            }
            val identity = Binder.clearCallingIdentity()
            try {
                val ctx = wmsContext ?: return@executeSafe
                val extras = Bundle().apply {
                    putString(PortalBridgeProvider.KEY_HOST_PKG, targetPkg)
                    putParcelable(PortalBridgeProvider.KEY_HOST_MESSENGER, cached.messenger)
                    putBoolean(PortalBridgeProvider.KEY_RESUMED, true)
                }
                val res = runCatching {
                    ctx.contentResolver.call(
                        PortalBridgeProvider.CONTENT_URI,
                        PortalBridgeProvider.METHOD_REGISTER_HOST_MESSENGER,
                        null,
                        extras
                    )
                }.onFailure { err ->
                    XposedReflect.logWarn(xposed, TAG, "replayCachedHostMessenger($targetPkg) failed: ${err.message}")
                }.getOrNull()
                if (res?.getBoolean("ok", false) == true && BuildConfig.DEBUG) {
                    XposedReflect.logInfo(xposed, TAG, "replayed cached host messenger for $targetPkg")
                }
            } finally {
                Binder.restoreCallingIdentity(identity)
            }
        }
    }

    private fun captureActionDownWindowBaseline(downMs: Long) {
        val wms = wmsInstanceRef?.get() ?: return
        val hashes = withWmsGlobalLock(wms) {
            val windowMap = XposedReflect.getObjectField(wms, "mWindowMap") as? Map<*, *>
                ?: return@withWmsGlobalLock emptySet<Int>()
            val out = HashSet<Int>(windowMap.size.coerceAtLeast(8))
            for (winState in windowMap.values) {
                if (winState == null) continue
                val vis = readWindowVisibility(winState, emptyList())
                if (vis != 0) continue
                out += System.identityHashCode(winState)
            }
            out
        }.orEmpty()
        synchronized(downBaselineLock) {
            downBaselineWindowHashes = hashes
            downBaselineAtMs = downMs
            downBaselineDismissed = false
        }
    }

    private fun isWindowExitingOrDestroying(winState: Any): Boolean {
        return runCatching { XposedReflect.getObjectField(winState, "mAnimatingExit") as? Boolean == true }.getOrDefault(false) ||
            runCatching { XposedReflect.getObjectField(winState, "mRemoveOnExit") as? Boolean == true }.getOrDefault(false) ||
            runCatching { XposedReflect.getObjectField(winState, "mDestroying") as? Boolean == true }.getOrDefault(false) ||
            runCatching { XposedReflect.getObjectField(winState, "mRemoved") as? Boolean == true }.getOrDefault(false)
    }

    internal fun isLikelyDismissiblePopupType(type: Int): Boolean =
        type == WindowManager.LayoutParams.TYPE_APPLICATION_PANEL ||
            type == WindowManager.LayoutParams.TYPE_APPLICATION_SUB_PANEL ||
            type == WindowManager.LayoutParams.TYPE_APPLICATION_ATTACHED_DIALOG

    internal fun isFocusableTouchableWindow(flags: Int): Boolean =
        (flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) == 0 &&
            (flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) == 0

    internal fun hasNewlyAppearedDismissiblePopup(
        currentWindows: List<AppWindowCandidate>,
        baselineWindowHashes: Set<Int>,
        hasFreshBaseline: Boolean,
        focusedWindowHash: Int = 0,
        targetPkg: String = ""
    ): Boolean {
        if (!hasFreshBaseline) return false
        if (focusedWindowHash == 0) return false
        val hasBaseActivity = currentWindows.any {
            it.type == WindowManager.LayoutParams.TYPE_BASE_APPLICATION &&
                it.identityHash in baselineWindowHashes
        }
        if (!hasBaseActivity) return false
        val isShortVideoApp = targetPkg in PortalContentFilter.VIDEO_SPEED_APPS
        return currentWindows.any { win ->
            win.identityHash == focusedWindowHash &&
                win.identityHash !in baselineWindowHashes &&
                isFocusableTouchableWindow(win.flags) &&
                if (isShortVideoApp) {
                    isLikelyDismissiblePopupType(win.type)
                } else {
                    isLikelyDismissiblePopupType(win.type) ||
                        win.type == WindowManager.LayoutParams.TYPE_APPLICATION
                }
        }
    }

    internal fun hasDismissibleAppPopup(windowTypes: List<Int>): Boolean {
        var hasBaseActivity = false
        var hasPopupOrDialog = false
        for (type in windowTypes) {
            if (type == 1) {
                hasBaseActivity = true
            } else if (type == 2 || type in 1000..1999) {
                hasPopupOrDialog = true
            }
            if (hasBaseActivity && hasPopupOrDialog) return true
        }
        return false
    }

    private fun dismissRecentAppPopupFromSystem(xposed: XposedInterface, targetPkg: String) {
        if (targetPkg.isBlank()) return
        val baselineHashes: Set<Int>
        val baselineMs: Long
        val alreadyDismissed: Boolean
        synchronized(downBaselineLock) {
            baselineHashes = downBaselineWindowHashes
            baselineMs = downBaselineAtMs
            alreadyDismissed = downBaselineDismissed
        }
        val now = SystemClock.uptimeMillis()
        val hasFreshBaseline = baselineMs > 0L && (now - baselineMs) in 0L..5000L
        if (!hasFreshBaseline || alreadyDismissed) return

        val wms = wmsInstanceRef?.get() ?: return
        val snapshot = withWmsGlobalLock(wms) {
            val windowMap = XposedReflect.getObjectField(wms, "mWindowMap") as? Map<*, *>
                ?: return@withWmsGlobalLock (0 to emptyList<AppWindowCandidate>())
            val focusedWin = runCatching { XposedReflect.callMethod(wms, "getFocusedWindow") }.getOrNull()
                ?: runCatching { XposedReflect.getObjectField(wms, "mCurrentFocus") }.getOrNull()
            val focusedHash = focusedWin?.let { System.identityHashCode(it) } ?: 0
            val out = ArrayList<AppWindowCandidate>(4)
            for (winState in windowMap.values) {
                if (winState == null) continue
                val vis = readWindowVisibility(winState, emptyList())
                if (vis != 0 || !isWindowAttrAlphaVisible(winState) || isWindowExitingOrDestroying(winState)) continue
                val attrs = XposedReflect.getObjectField(winState, "mAttrs") ?: continue
                val pkg = XposedReflect.getObjectField(attrs, "packageName") as? String ?: continue
                if (pkg != targetPkg) continue
                val type = runCatching { XposedReflect.getIntField(attrs, "type") }.getOrDefault(-1)
                val flags = runCatching { XposedReflect.getIntField(attrs, "flags") }.getOrDefault(0)
                if (type > 0) {
                    val idHash = System.identityHashCode(winState)
                    out += AppWindowCandidate(idHash, type, flags, isFocused = idHash == focusedHash)
                }
            }
            focusedHash to out
        } ?: (0 to emptyList())
        val focusedHash = snapshot.first
        val candidates = snapshot.second
        if (!hasNewlyAppearedDismissiblePopup(candidates, baselineHashes, hasFreshBaseline, focusedHash, targetPkg)) return

        val shouldInject = synchronized(downBaselineLock) {
            if (downBaselineDismissed || downBaselineAtMs != baselineMs) {
                false
            } else {
                downBaselineDismissed = true
                true
            }
        }
        if (shouldInject) {
            if (BuildConfig.DEBUG) {
                XposedReflect.logInfo(xposed, TAG, "dismissRecentAppPopupFromSystem injecting back for $targetPkg candidates=$candidates")
            }
            injectSystemBackPress(xposed)
        }
    }

    private fun extractWindowInputChannelToken(winState: Any): IBinder? {
        runCatching {
            val tok = XposedReflect.callMethod(winState, "getInputChannelToken") as? IBinder
            if (tok != null) return tok
        }
        return runCatching {
            val ch = XposedReflect.getObjectField(winState, "mInputChannel") ?: return@runCatching null
            XposedReflect.callMethod(ch, "getToken") as? IBinder
        }.getOrNull()
    }

    private fun isWindowTouchableLocked(winState: Any): Boolean {
        val attrs = runCatching { XposedReflect.getObjectField(winState, "mAttrs") }.getOrNull() ?: return false
        val flags = runCatching { XposedReflect.getIntField(attrs, "flags") }.getOrDefault(0)
        return (flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) == 0
    }

    private fun snapshotTransferTokens(
        wms: Any,
        mode: String,
        targetPkg: String,
        atX: Float,
        atY: Float
    ): Pair<IBinder, IBinder>? {
        val excludedAppPkgs = setOf(
            HYPER_HALO_PKG,
            NativeSidebarGeometry.SECURITY_CENTER_PKG,
            "com.android.systemui",
            "android"
        )
        return withWmsGlobalLock(wms) {
            val windowMap = XposedReflect.getObjectField(wms, "mWindowMap") as? Map<*, *>
                ?: return@withWmsGlobalLock null
            val focusedWin = runCatching { XposedReflect.callMethod(wms, "getFocusedWindow") }.getOrNull()
                ?: runCatching { XposedReflect.getObjectField(wms, "mCurrentFocus") }.getOrNull()
            var cardToken: IBinder? = null
            var backdropToken: IBinder? = null
            var focusedAppToken: IBinder? = null
            var targetPkgPointToken: IBinder? = null
            var anyAppPointToken: IBinder? = null
            var targetPkgFallbackToken: IBinder? = null
            var anyAppFallbackToken: IBinder? = null
            val hasPoint = atX >= 0f && atY >= 0f

            for (winState in windowMap.values) {
                if (winState == null) continue
                val vis = readWindowVisibility(winState, emptyList())
                if (vis != 0) continue
                val id = readWindowIdentity(winState)
                val pkg = id.pkg.orEmpty()
                val title = id.title.orEmpty()
                if (pkg == HYPER_HALO_PKG || title.startsWith("HyperHalo")) {
                    if (title.contains("HyperHaloDragCard")) {
                        cardToken = extractWindowInputChannelToken(winState)
                    } else if (title.contains("HyperHaloBackdrop")) {
                        backdropToken = extractWindowInputChannelToken(winState)
                    }
                    continue
                }
                if (pkg in excludedAppPkgs || !isWindowAttrAlphaVisible(winState) || !isWindowTouchableLocked(winState)) {
                    continue
                }
                val tok = extractWindowInputChannelToken(winState) ?: continue
                if (winState === focusedWin) {
                    focusedAppToken = tok
                }
                val frame = readWindowFrame(winState)
                val containsPoint = hasPoint && frame != null &&
                    atX >= frame.left && atX <= frame.right &&
                    atY >= frame.top && atY <= frame.bottom
                if (targetPkg.isNotBlank() && pkg == targetPkg) {
                    if (containsPoint && (id.windowType == 2 || id.windowType in 1000..1999 || targetPkgPointToken == null)) {
                        targetPkgPointToken = tok
                    }
                    if (id.windowType == 2 || id.windowType in 1000..1999 || targetPkgFallbackToken == null) {
                        targetPkgFallbackToken = tok
                    }
                } else {
                    if (containsPoint && (id.windowType == 2 || id.windowType in 1000..1999 || anyAppPointToken == null)) {
                        anyAppPointToken = tok
                    }
                    if (anyAppFallbackToken == null) {
                        anyAppFallbackToken = tok
                    }
                }
            }
            when (mode) {
                "primary_to_card" -> {
                    val toTok = cardToken ?: return@withWmsGlobalLock null
                    val fromTok = targetPkgPointToken ?: focusedAppToken ?: targetPkgFallbackToken ?: anyAppPointToken ?: anyAppFallbackToken
                        ?: return@withWmsGlobalLock null
                    fromTok to toTok
                }
                "backdrop_to_app" -> {
                    val fromTok = backdropToken ?: return@withWmsGlobalLock null
                    val toTok = targetPkgPointToken ?: anyAppPointToken ?: focusedAppToken ?: targetPkgFallbackToken ?: anyAppFallbackToken
                        ?: return@withWmsGlobalLock null
                    fromTok to toTok
                }
                else -> null
            }
        }
    }

    private fun invokeTransferTouch(wms: Any, fromToken: IBinder, toToken: IBinder): Boolean {
        val identity = Binder.clearCallingIdentity()
        try {
            if (!transferMethodLookupDone) {
                synchronized(this) {
                    if (!transferMethodLookupDone) {
                        val im = runCatching { XposedReflect.getObjectField(wms, "mInputManager") }.getOrNull()
                        val candidates = listOfNotNull(
                            im?.let { Triple(it, "transferTouchGesture", false) },
                            im?.let { Triple(it, "transferTouchGesture", true) },
                            im?.let { Triple(it, "transferTouchFocus", false) },
                            im?.let { Triple(it, "transferTouchFocus", true) },
                            Triple(wms, "transferTouchGesture", false),
                            Triple(wms, "transferTouchFocus", true)
                        )
                        for ((target, name, withBool) in candidates) {
                            val m = runCatching {
                                if (withBool) {
                                    target.javaClass.getMethod(
                                        name,
                                        IBinder::class.java,
                                        IBinder::class.java,
                                        Boolean::class.javaPrimitiveType
                                    )
                                } else {
                                    target.javaClass.getMethod(
                                        name,
                                        IBinder::class.java,
                                        IBinder::class.java
                                    )
                                }
                            }.getOrNull()
                            if (m != null) {
                                cachedTransferTarget = target
                                cachedTransferMethod = m
                                cachedTransferPassBool = withBool
                                break
                            }
                        }
                        transferMethodLookupDone = true
                    }
                }
            }
            val target = cachedTransferTarget ?: return false
            val method = cachedTransferMethod ?: return false
            val res = runCatching {
                if (cachedTransferPassBool) {
                    method.invoke(target, fromToken, toToken, false)
                } else {
                    method.invoke(target, fromToken, toToken)
                }
            }.getOrNull()
            return when (res) {
                is Boolean -> res
                null -> false
                else -> true
            }
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    private fun scheduleTransferPrimaryToCard(
        xposed: XposedInterface,
        sessionId: Long,
        targetPkg: String,
        touchX: Float,
        touchY: Float,
        attempt: Int
    ) {
        executeSafe(inputInjectExecutor, "transferPrimaryToCard") {
            val active = activePointerSessionRef.get()
            if (active == null || (sessionId != 0L && active.sessionId != sessionId)) return@executeSafe
            val wms = wmsInstanceRef?.get()
            val ok = if (wms != null) {
                val tokens = snapshotTransferTokens(wms, "primary_to_card", targetPkg, touchX, touchY)
                tokens != null && invokeTransferTouch(wms, tokens.first, tokens.second)
            } else {
                false
            }
            if (ok) {
                if (BuildConfig.DEBUG) {
                    XposedReflect.logInfo(xposed, TAG, "transferred primary gesture to HyperHaloDragCard (attempt=$attempt)")
                }
                return@executeSafe
            }
            if (attempt < 2) {
                mainHandler.postDelayed({
                    scheduleTransferPrimaryToCard(xposed, sessionId, targetPkg, touchX, touchY, attempt + 1)
                }, 16L)
                return@executeSafe
            }
            val stillActive = activePointerSessionRef.get()
            if (stillActive != null && (sessionId == 0L || stillActive.sessionId == sessionId)) {
                pilferActiveGesture(xposed)
            }
        }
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
                if (grid == null) {
                    sendLumaReply(replyMessenger, ok = false)
                    return@execute
                }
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

    private fun rawXAt(event: MotionEvent, index: Int): Float =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) event.getRawX(index) else event.getX(index)

    private fun rawYAt(event: MotionEvent, index: Int): Float =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) event.getRawY(index) else event.getY(index)

    private fun dispatchGlobalPointerEvent(event: MotionEvent) {
        val action = event.actionMasked
        if (action != MotionEvent.ACTION_MOVE &&
            action != MotionEvent.ACTION_POINTER_DOWN &&
            action != MotionEvent.ACTION_POINTER_UP &&
            action != MotionEvent.ACTION_UP &&
            action != MotionEvent.ACTION_CANCEL
        ) {
            return
        }

        val session = activePointerSessionRef.get() ?: return

        if (primaryDragPointerId == -1 && event.pointerCount > 0) {
            primaryDragPointerId = event.getPointerId(0)
        }

        if (action == MotionEvent.ACTION_POINTER_DOWN) {
            val active = session.messenger
            val idx = event.actionIndex
            val pid = event.getPointerId(idx)
            if (pid != primaryDragPointerId && secondaryTapPointerId == -1 && active.binder?.isBinderAlive == true) {
                secondaryTapPointerId = pid
                secondaryBarometerConsumed = false
                secondaryDownX = rawXAt(event, idx)
                secondaryDownY = rawYAt(event, idx)
                secondaryLastX = secondaryDownX
                secondaryLastY = secondaryDownY
                secondaryDownMs = SystemClock.uptimeMillis()
                secondaryMovedTooFar = false
                secondarySwiping = false
                lastSecondaryMoveDispatchMs = 0L
                if (barometerPressCaptureEnabled) {
                    barometerRepressArmRunnable?.let { mainHandler.removeCallbacks(it) }
                    barometerRepressArmRunnable = null
                    val act = synchronized(barometerLock) {
                        barometerRepressTracker.onSecondaryDown(secondaryDownX, secondaryDownY, secondaryDownMs)
                    }
                    handleBarometerRepressAction(act)
                }
            }
            return
        }

        if (action == MotionEvent.ACTION_POINTER_UP) {
            val idx = event.actionIndex
            val pid = event.getPointerId(idx)
            val ux = rawXAt(event, idx)
            val uy = rawYAt(event, idx)
            if (pid == secondaryTapPointerId) {
                val now = SystemClock.uptimeMillis()
                val dt = now - secondaryDownMs
                val dist = kotlin.math.hypot(
                    (ux - secondaryDownX).toDouble(),
                    (uy - secondaryDownY).toDouble()
                )
                val wasSwiping = secondarySwiping
                val consumedByBarometer = secondaryBarometerConsumed
                secondaryTapPointerId = -1
                secondaryBarometerConsumed = false
                secondarySwiping = false
                secondaryMovedTooFar = false
                lastSecondaryMoveDispatchMs = 0L
                if (barometerPressCaptureEnabled) {
                    val pIdx = event.findPointerIndex(primaryDragPointerId).takeIf { it >= 0 }
                    if (pIdx != null) {
                        primaryLastX = rawXAt(event, pIdx)
                        primaryLastY = rawYAt(event, pIdx)
                    }
                    val act = synchronized(barometerLock) {
                        barometerRepressTracker.onSecondaryUp(
                            currentPrimaryX = primaryLastX,
                            currentPrimaryY = primaryLastY,
                            nowMs = now,
                            contentMayHaveMoved = wasSwiping
                        )
                    }
                    handleBarometerRepressAction(act)
                    scheduleBarometerRepressArmCheck()
                }
                val messenger = session.messenger
                if (wasSwiping) {
                    val msg = Message.obtain(null, MSG_SECONDARY_SWIPE_END, ux.roundToInt(), uy.roundToInt())
                    runCatching { messenger.send(msg) }.onFailure {
                        activePointerSessionRef.compareAndSet(session, null)
                        cancelBarometerRepressTracking()
                    }
                } else if (!consumedByBarometer && dt <= 650L && dist <= 64.0) {
                    val msg = Message.obtain(null, MSG_SECONDARY_TAP, ux.roundToInt(), uy.roundToInt())
                    runCatching { messenger.send(msg) }.onFailure {
                        activePointerSessionRef.compareAndSet(session, null)
                        cancelBarometerRepressTracking()
                    }
                }
                return
            }
            if (pid == primaryDragPointerId) {
                val wasSwiping = secondarySwiping
                val cancelX = secondaryLastX.roundToInt()
                val cancelY = secondaryLastY.roundToInt()
                primaryDragPointerId = -1
                primaryLastX = -1f
                primaryLastY = -1f
                secondaryTapPointerId = -1
                secondaryBarometerConsumed = false
                secondaryMovedTooFar = false
                secondarySwiping = false
                lastSecondaryMoveDispatchMs = 0L
                lastMoveEventTime = -1L
                cancelBarometerRepressTracking()
                if (!activePointerSessionRef.compareAndSet(session, null)) return
                val messenger = session.messenger
                if (wasSwiping) {
                    runCatching {
                        messenger.send(Message.obtain(null, MSG_SECONDARY_SWIPE_CANCEL, cancelX, cancelY))
                    }
                }
                val msg = Message.obtain(null, MotionEvent.ACTION_UP, ux.roundToInt(), uy.roundToInt())
                runCatching { messenger.send(msg) }
                return
            }
            return
        }

        if (action == MotionEvent.ACTION_MOVE) {
            val active = session.messenger
            val now = SystemClock.uptimeMillis()
            val pIdxNow = event.findPointerIndex(primaryDragPointerId).takeIf { it >= 0 } ?: 0
            val pRawX = rawXAt(event, pIdxNow)
            val pRawY = rawYAt(event, pIdxNow)
            primaryLastX = pRawX
            primaryLastY = pRawY
            if (secondaryTapPointerId != -1) {
                val sIdx = event.findPointerIndex(secondaryTapPointerId)
                if (sIdx >= 0) {
                    val sx = rawXAt(event, sIdx)
                    val sy = rawYAt(event, sIdx)
                    secondaryLastX = sx
                    secondaryLastY = sy
                    val dist = kotlin.math.hypot(
                        (sx - secondaryDownX).toDouble(),
                        (sy - secondaryDownY).toDouble()
                    )
                    if (barometerPressCaptureEnabled && dist > 20.0) {
                        val act = synchronized(barometerLock) {
                            barometerRepressTracker.onSecondaryMove(sx, sy, 20f)
                        }
                        handleBarometerRepressAction(act)
                    }
                    if (!secondarySwiping && dist > 20.0) {
                        secondarySwiping = true
                        secondaryMovedTooFar = true
                        lastSecondaryMoveDispatchMs = now
                        runCatching {
                            active.send(
                                Message.obtain(
                                    null,
                                    MSG_SECONDARY_SWIPE_START,
                                    secondaryDownX.roundToInt(),
                                    secondaryDownY.roundToInt()
                                )
                            )
                            active.send(
                                Message.obtain(
                                    null,
                                    MSG_SECONDARY_SWIPE_MOVE,
                                    sx.roundToInt(),
                                    sy.roundToInt()
                                )
                            )
                        }.onFailure {
                            activePointerSessionRef.compareAndSet(session, null)
                            cancelBarometerRepressTracking()
                            return
                        }
                    } else if (secondarySwiping && now - lastSecondaryMoveDispatchMs >= 6L) {
                        lastSecondaryMoveDispatchMs = now
                        runCatching {
                            active.send(
                                Message.obtain(
                                    null,
                                    MSG_SECONDARY_SWIPE_MOVE,
                                    sx.roundToInt(),
                                    sy.roundToInt()
                                )
                            )
                        }.onFailure {
                            activePointerSessionRef.compareAndSet(session, null)
                            cancelBarometerRepressTracking()
                            return
                        }
                    } else if (dist > 76.0) {
                        secondaryMovedTooFar = true
                    }
                }
            } else if (barometerPressCaptureEnabled) {
                val density = (wmsContext ?: resolveSystemContext())?.let { resolveDisplayMetricsCached(it).third } ?: 3f
                val act = synchronized(barometerLock) {
                    barometerRepressTracker.onPrimaryTouch(
                        x = pRawX,
                        y = pRawY,
                        slopPx = 22f * density,
                        nowMs = now,
                        relocationSlopPx = 32f * density
                    )
                }
                handleBarometerRepressAction(act)
                if (act !is BarometerRepressTracker.Action.StartSampling && !barometerRepressTracker.isArmed()) {
                    scheduleBarometerRepressArmCheck()
                }
            }
            if (event.eventTime == lastMoveEventTime) return
            if (now - lastMoveDispatchMs < 6L) return
            lastMoveEventTime = event.eventTime
            lastMoveDispatchMs = now
            val msg = Message.obtain(null, action, pRawX.roundToInt(), pRawY.roundToInt())
            runCatching {
                active.send(msg)
            }.onFailure {
                activePointerSessionRef.compareAndSet(session, null)
                cancelBarometerRepressTracking()
            }
            return
        }

        val wasSwiping = secondarySwiping
        val cancelX = secondaryLastX.roundToInt()
        val cancelY = secondaryLastY.roundToInt()
        primaryDragPointerId = -1
        primaryLastX = -1f
        primaryLastY = -1f
        secondaryTapPointerId = -1
        secondaryBarometerConsumed = false
        secondaryMovedTooFar = false
        secondarySwiping = false
        lastSecondaryMoveDispatchMs = 0L
        lastMoveEventTime = -1L
        cancelBarometerRepressTracking()
        if (!activePointerSessionRef.compareAndSet(session, null)) return
        val messenger = session.messenger
        if (wasSwiping) {
            runCatching {
                messenger.send(Message.obtain(null, MSG_SECONDARY_SWIPE_CANCEL, cancelX, cancelY))
            }
        }
        val msg = Message.obtain(null, action, event.rawX.roundToInt(), event.rawY.roundToInt())
        runCatching {
            messenger.send(msg)
        }
    }

    private fun getHyperHaloUidCached(): Int {
        val now = SystemClock.uptimeMillis()
        val cached = cachedHyperHaloUid
        if (cached > 0 && lastHyperHaloUidLookupMs != 0L && now - lastHyperHaloUidLookupMs < HYPER_HALO_UID_TTL_MS) {
            return cached
        }
        if (cached <= 0 && lastHyperHaloUidLookupMs != 0L && now - lastHyperHaloUidLookupMs < 30_000L) {
            return -1
        }
        val pm = (wmsContext ?: resolveSystemContext())?.packageManager ?: return cached
        lastHyperHaloUidLookupMs = now
        val uid = runCatching { pm.getPackageUid(HYPER_HALO_PKG, 0) }.getOrDefault(-1)
        cachedHyperHaloUid = if (uid > 0) uid else -1
        return cachedHyperHaloUid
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
