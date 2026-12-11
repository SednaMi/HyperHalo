package com.hyperportal.overlay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.hyperportal.R
import com.hyperportal.core.AiActionCard
import com.hyperportal.core.AiAssistantEngine
import com.hyperportal.core.HyperFreeformLauncher
import com.hyperportal.core.IntentRouter
import com.hyperportal.core.PayloadType
import com.hyperportal.core.PortalPayload
import com.hyperportal.core.PortalPrefs
import com.hyperportal.core.PortalSide
import com.hyperportal.core.RouteMatch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Dual-edge floating portal supporting:
 * - Instant Stage-1 opening (< 30ms) on left or right edge
 * - Hover-to-pin (release finger and tap freely without holding screen)
 * - Async Stage-2 AI semantic refinement & Action Card preview
 */
class PortalOverlayService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var windowManager: WindowManager? = null
    private var overlayRoot: View? = null
    private var aiJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        ensureForeground()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_OPEN_PORTAL -> {
                if (!Settings.canDrawOverlays(this)) {
                    Toast.makeText(this, "请先在 HyperPortal 中授予悬浮窗权限", Toast.LENGTH_SHORT).show()
                    return START_NOT_STICKY
                }
                val payload = PortalPayload(
                    type = runCatching {
                        PayloadType.valueOf(intent.getStringExtra(EXTRA_TYPE) ?: PayloadType.TEXT.name)
                    }.getOrDefault(PayloadType.TEXT),
                    text = intent.getStringExtra(EXTRA_TEXT).orEmpty(),
                    imagePath = intent.getStringExtra(EXTRA_IMAGE_PATH),
                    sourcePackage = intent.getStringExtra(EXTRA_SOURCE_PKG).orEmpty(),
                    preferredSide = runCatching {
                        PortalSide.valueOf(intent.getStringExtra(EXTRA_SIDE) ?: PortalSide.RIGHT.name)
                    }.getOrDefault(PortalSide.RIGHT)
                )
                showPortal(payload)
            }

            ACTION_CLOSE_PORTAL -> dismissOverlay()
        }
        return START_NOT_STICKY
    }

    private fun showPortal(payload: PortalPayload) {
        dismissOverlay()
        val settings = PortalPrefs.settings.value
        val side = when {
            payload.preferredSide == PortalSide.LEFT && settings.enableLeftEdge -> PortalSide.LEFT
            payload.preferredSide == PortalSide.RIGHT && settings.enableRightEdge -> PortalSide.RIGHT
            settings.enableRightEdge -> PortalSide.RIGHT
            else -> PortalSide.LEFT
        }

        // Stage 1: Instant local rules
        val localMatches = IntentRouter.matchLocal(payload)

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(12)
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#EE1C1E22"))
                cornerRadius = dp(24).toFloat()
                setStroke(dp(1), Color.parseColor("#33FFFFFF"))
            }
            elevation = dp(12).toFloat()
        }

        // Header + Hover-pin badge + Close button
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleView = TextView(this).apply {
            text = if (settings.hoverToPin) "任意门 · 已悬停" else "任意门"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closeBtn = TextView(this).apply {
            text = "✕"
            setTextColor(Color.parseColor("#CCFFFFFF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(dp(8), dp(2), dp(4), dp(2))
            setOnClickListener { dismissOverlay() }
        }
        header.addView(titleView)
        header.addView(closeBtn)
        container.addView(header)

        // Payload preview pill
        val previewView = TextView(this).apply {
            text = when {
                payload.text.isNotBlank() -> payload.text.take(42)
                payload.imagePath != null -> "[已捕获原图 / 截屏]"
                else -> "等待内容..."
            }
            setTextColor(Color.parseColor("#B8C0CC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            maxLines = 2
            setPadding(0, dp(6), 0, dp(8))
        }
        container.addView(previewView)

        // AI Action Card slot (populated asynchronously in Stage 2)
        val aiCardContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        container.addView(aiCardContainer)

        // Route list container
        val listLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        renderMatches(listLayout, localMatches, payload)

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            addView(listLayout)
        }
        container.addView(scroll)

        val params = WindowManager.LayoutParams(
            dp(228),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = (if (side == PortalSide.LEFT) Gravity.START else Gravity.END) or Gravity.CENTER_VERTICAL
            x = dp(10)
        }

        overlayRoot = container
        windowManager?.addView(container, params)

        // Stage 2: Async AI semantic refinement
        if (settings.aiEnabled) {
            aiJob?.cancel()
            aiJob = serviceScope.launch {
                val aiResult = AiAssistantEngine.analyze(payload)
                aiResult.onSuccess { card ->
                    withContext(Dispatchers.Main) {
                        if (overlayRoot != null) {
                            renderAiCard(aiCardContainer, card, payload)
                            val merged = IntentRouter.mergeAiResult(localMatches, card)
                            renderMatches(listLayout, merged, payload)
                        }
                    }
                }
            }
        }
    }

    private fun renderAiCard(holder: LinearLayout, card: AiActionCard, payload: PortalPayload) {
        if (card.summary.isBlank() && card.etaText.isNullOrBlank()) return
        holder.removeAllViews()
        holder.visibility = View.VISIBLE
        holder.background = GradientDrawable().apply {
            setColor(Color.parseColor("#333482FF"))
            cornerRadius = dp(14).toFloat()
        }
        val pad = dp(8)
        holder.setPadding(pad, pad, pad, pad)
        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(8) }
        holder.layoutParams = lp

        val summaryTv = TextView(this).apply {
            text = buildString {
                if (!card.etaText.isNullOrBlank()) append("${card.etaText}\n")
                append(card.summary)
            }
            setTextColor(Color.parseColor("#E6F0FF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        holder.addView(summaryTv)

        if (!card.quickActionLabel.isNullOrBlank() && !card.quickActionUri.isNullOrBlank()) {
            val btn = TextView(this).apply {
                text = card.quickActionLabel
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(6), dp(8), dp(6))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#FF3482FF"))
                    cornerRadius = dp(10).toFloat()
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(6) }
                setOnClickListener {
                    val quickRule = IntentRouter.allRules().firstOrNull {
                        it.id == card.recommendedRuleIds.firstOrNull()
                    } ?: IntentRouter.builtInRules.first()
                    HyperFreeformLauncher.launchMatch(
                        this@PortalOverlayService,
                        RouteMatch(quickRule, card.entity.ifBlank { payload.text }, 1f, "AI 行动卡片"),
                        payload
                    )
                    dismissOverlay()
                }
            }
            holder.addView(btn)
        }
    }

    private fun renderMatches(listLayout: LinearLayout, matches: List<RouteMatch>, payload: PortalPayload) {
        listLayout.removeAllViews()
        for (match in matches) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), dp(8), dp(10), dp(8))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#1FFFFFFF"))
                    cornerRadius = dp(14).toFloat()
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6) }
                setOnClickListener {
                    if (match.rule.id == "ai_assistant") {
                        Toast.makeText(
                            this@PortalOverlayService,
                            "AI 正在深度解析当前内容…",
                            Toast.LENGTH_SHORT
                        ).show()
                    } else {
                        HyperFreeformLauncher.launchMatch(this@PortalOverlayService, match, payload)
                        dismissOverlay()
                    }
                }
            }

            val nameTv = TextView(this).apply {
                text = match.rule.name
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            }
            val subTv = TextView(this).apply {
                text = "${match.rule.category.displayName} · ${match.reason}"
                setTextColor(Color.parseColor("#9BA3AF"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            }
            row.addView(nameTv)
            row.addView(subTv)
            listLayout.addView(row)
        }
    }

    private fun dismissOverlay() {
        aiJob?.cancel()
        overlayRoot?.let { view ->
            runCatching { windowManager?.removeView(view) }
        }
        overlayRoot = null
    }

    private fun ensureForeground() {
        val channelId = "hyper_portal_overlay"
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                getString(R.string.channel_overlay_name),
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                description = getString(R.string.channel_overlay_desc)
            }
            nm.createNotificationChannel(channel)
        }
        val notification = Notification.Builder(this, channelId)
            .setContentTitle(getString(R.string.app_name))
            .setContentText("任意门双侧边栏服务运行中")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .build()
        startForeground(NOTIFICATION_ID, notification)
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()

    override fun onDestroy() {
        dismissOverlay()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val NOTIFICATION_ID = 4096
        const val ACTION_OPEN_PORTAL = "com.hyperportal.action.OPEN_PORTAL"
        const val ACTION_CLOSE_PORTAL = "com.hyperportal.action.CLOSE_PORTAL"
        const val EXTRA_TYPE = "extra_type"
        const val EXTRA_TEXT = "extra_text"
        const val EXTRA_IMAGE_PATH = "extra_image_path"
        const val EXTRA_SOURCE_PKG = "extra_source_pkg"
        const val EXTRA_SIDE = "extra_side"

        fun openDemo(context: Context, sampleText: String, side: PortalSide = PortalSide.RIGHT) {
            val intent = Intent(context, PortalOverlayService::class.java).apply {
                action = ACTION_OPEN_PORTAL
                putExtra(EXTRA_TYPE, PayloadType.TEXT.name)
                putExtra(EXTRA_TEXT, sampleText)
                putExtra(EXTRA_SOURCE_PKG, context.packageName)
                putExtra(EXTRA_SIDE, side.name)
            }
            context.startForegroundService(intent)
        }
    }
}
