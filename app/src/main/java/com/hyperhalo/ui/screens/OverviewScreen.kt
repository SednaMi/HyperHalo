package com.hyperhalo.ui.screens

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.hyperhalo.HyperHaloApp
import com.hyperhalo.core.HyperMaterialHelper
import com.hyperhalo.core.PortalPrefs
import com.hyperhalo.core.RootScreenCapture
import com.hyperhalo.core.UpdateChecker
import com.hyperhalo.core.UpdateInfo
import com.hyperhalo.overlay.PortalOverlayService
import com.hyperhalo.ui.components.SegmentedOptionRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
fun OverviewScreen(contentPadding: PaddingValues) {
    val context = LocalContext.current
    val settings by PortalPrefs.settings.collectAsState()
    val xposedService by HyperHaloApp.xposedService.collectAsState()
    val activated = xposedService != null
    val lifecycleOwner = LocalLifecycleOwner.current
    var canDrawOverlays by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                canDrawOverlays = Settings.canDrawOverlays(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    var rootAvailable by remember { mutableStateOf<Boolean?>(null) }
    var sfgSnapshot by remember { mutableStateOf<HyperMaterialHelper.SfgSnapshot?>(null) }
    var systemMaterialName by remember { mutableStateOf<String?>(null) }
    var updateInfo by remember { mutableStateOf<UpdateInfo?>(null) }

    LaunchedEffect(settings.useHyperLightSfg) {
        if (!settings.useHyperLightSfg) {
            systemMaterialName = withContext(Dispatchers.IO) {
                HyperMaterialHelper.resolveSystemMaterialMode(context).displayName
            }
        }
    }

    LaunchedEffect(Unit) {
        launch {
            UpdateChecker.checkLatestRelease().onSuccess { info ->
                if (info.hasUpdate) {
                    updateInfo = info
                }
            }
        }
        launch {
            sfgSnapshot = withContext(Dispatchers.IO) {
                HyperMaterialHelper.getSfgSnapshot(context, forceRefresh = true)
            }
        }
        val hasRoot = RootScreenCapture.checkRootAvailable()
        rootAvailable = hasRoot
        if (hasRoot) {
            RootScreenCapture.ensureMiuiAutoStartAllowed(context.packageName)
            RootScreenCapture.ensureMiuiAutoStartAllowed("com.kiminonawa.HyperLight")
            RootScreenCapture.ensureUsageStatsAllowed(context.packageName)
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            top = contentPadding.calculateTopPadding() + 8.dp,
            bottom = contentPadding.calculateBottomPadding() + 24.dp,
            start = 12.dp,
            end = 12.dp
        ),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = if (activated) "LSPosed 模块已激活" else "LSPosed 模块未激活",
                        fontSize = 18.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (activated) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurface
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = if (activated) {
                            "已接管系统传送门与自由小窗，任意页面长按文字、图片或动图即可拖拽直达常用应用、文字大爆炸或浏览器。"
                        } else {
                            "请在 LSPosed 中勾选 HyperHalo（系统框架、传送门及常用 App），重启后长按文字或图片即可触发。"
                        },
                        fontSize = 13.sp,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    val overlayLabel = if (canDrawOverlays) "悬浮窗：已授权" else "悬浮窗：未授权"
                    val rootLabel = when (rootAvailable) {
                        true -> "Root：已授权"
                        false -> "Root：未授权"
                        null -> "Root：检测中…"
                    }
                    val sfgLabel = when {
                        !settings.useHyperLightSfg -> {
                            systemMaterialName?.let { "  ·  材质：$it" }.orEmpty()
                        }
                        sfgSnapshot?.active == true -> "  ·  SFG：已联动"
                        sfgSnapshot?.connected == true -> "  ·  SFG：已接入(未开启)"
                        else -> ""
                    }
                    val service = xposedService
                    val fwLabel = if (service != null) {
                        "  ·  ${service.frameworkName} ${service.frameworkVersion} (API ${service.apiVersion})"
                    } else {
                        ""
                    }
                    Text(
                        text = "$overlayLabel  ·  $rootLabel$sfgLabel$fwLabel",
                        fontSize = 12.sp,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                    )
                }
            }
        }

        updateInfo?.let { info ->
            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "发现新版本 v${info.latestVersion}",
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MiuixTheme.colorScheme.primary
                        )
                        Text(
                            text = "当前版本 v${info.currentVersion}，点击下方前往下载最新签名安装包。",
                            fontSize = 13.sp,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                        )
                        if (info.releaseNotes.isNotBlank()) {
                            Text(
                                text = info.releaseNotes,
                                fontSize = 12.sp,
                                maxLines = 4,
                                overflow = TextOverflow.Ellipsis,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                            )
                        }
                        Button(
                            onClick = {
                                runCatching {
                                    context.startActivity(
                                        Intent(Intent.ACTION_VIEW, Uri.parse(info.downloadUrl))
                                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    )
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(text = "前往下载 v${info.latestVersion}")
                        }
                    }
                }
            }
        }

        if (!canDrawOverlays) {
            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    ArrowPreference(
                        title = "授予悬浮窗权限",
                        summary = "侧边拖拽图标栏需要悬浮窗权限",
                        onClick = {
                            val ok = runCatching {
                                val intent = Intent(
                                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    Uri.parse("package:${context.packageName}")
                                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                context.startActivity(intent)
                                true
                            }.getOrDefault(false)
                            if (!ok) {
                                Toast.makeText(context, "无法打开悬浮窗授权页", Toast.LENGTH_SHORT).show()
                            }
                        }
                    )
                }
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                ArrowPreference(
                    title = "打开小米原生传送门设置",
                    summary = "确保系统「传送门」长按开关已开启，即可直接借力系统长按抓取",
                    onClick = {
                        val ok = runCatching {
                            context.startActivity(
                                Intent("com.miui.contentextension.action.TAPLUS_SETTINGS")
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                            true
                        }.getOrDefault(false)
                        if (!ok) {
                            Toast.makeText(context, "未找到小米传送门设置页", Toast.LENGTH_SHORT).show()
                        }
                    }
                )
            }
        }

        item { SmallTitle(text = "交互与开门方式") }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                SwitchPreference(
                    title = "启用 HyperHalo 任意门",
                    summary = "总开关",
                    checked = settings.moduleEnabled,
                    onCheckedChange = { checked ->
                        PortalPrefs.update { it.copy(moduleEnabled = checked) }
                    }
                )
                SwitchPreference(
                    title = "接管小米传送门弹窗（推荐）",
                    summary = "长按触发传送门后，直接弹出 HyperHalo 侧边拖拽栏并隐藏系统弹窗",
                    checked = settings.takeoverTaplusPopup,
                    onCheckedChange = { checked ->
                        PortalPrefs.update { it.copy(takeoverTaplusPopup = checked) }
                    }
                )
                SwitchPreference(
                    title = "HyperOS 自由小窗直达",
                    summary = "拖到目标应用松手时，自动以系统小窗弹出，用完即走",
                    checked = settings.openInFreeform,
                    onCheckedChange = { checked -> PortalPrefs.update { it.copy(openInFreeform = checked) } }
                )
                SwitchPreference(
                    title = "打开应用时顺手复制文本",
                    summary = "拖到 Gemini / DeepSeek / 淘宝时同步写入剪贴板，方便随时粘贴",
                    checked = settings.autoCopyOnLaunch,
                    onCheckedChange = { checked -> PortalPrefs.update { it.copy(autoCopyOnLaunch = checked) } }
                )
                Column(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "侧边栏停靠模式",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        color = MiuixTheme.colorScheme.onSurface
                    )
                    val activeDockMode = if (settings.defaultDockSide == "AUTO") "SMART" else settings.defaultDockSide
                    SegmentedOptionRow(
                        options = listOf(
                            "SMART" to "智感握持",
                            "RIGHT" to "固定右侧",
                            "LEFT" to "固定左侧"
                        ),
                        selected = activeDockMode,
                        onSelect = { mode ->
                            PortalPrefs.update { it.copy(defaultDockSide = mode) }
                        }
                    )
                    Text(
                        text = when (activeDockMode) {
                            "SMART" -> "卡片浮起后，往左拖就展开左侧栏、往右拖就展开右侧栏，拖到一半跨过中线还能平滑换边。"
                            "LEFT" -> "始终在屏幕左侧展开图标栏，适合左手单手握持操作。"
                            else -> "始终在屏幕右侧展开图标栏，适合右手单手大拇指直接拖入。"
                        },
                        fontSize = 12.sp,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                    )
                }
                Column(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "长按判定时长（当前 ${settings.longPressDelayMs}ms）",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        color = MiuixTheme.colorScheme.onSurface
                    )
                    SegmentedOptionRow(
                        options = listOf(
                            500 to "500",
                            680 to "680",
                            900 to "900",
                            1200 to "1200"
                        ),
                        selected = settings.longPressDelayMs,
                        onSelect = { ms ->
                            PortalPrefs.update { it.copy(longPressDelayMs = ms) }
                        }
                    )
                    Text(
                        text = "调整模块长按防误触时长；若系统自带传送门触发太快，可在「系统设置 → 无障碍 → 触摸和按住延迟」中调成中/长。",
                        fontSize = 12.sp,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                    )
                }
            }
        }
    }
}
