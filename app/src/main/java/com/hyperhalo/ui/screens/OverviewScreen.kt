package com.hyperhalo.ui.screens

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.hyperhalo.HyperHaloApp
import com.hyperhalo.core.HyperMaterialHelper
import com.hyperhalo.core.PortalPrefs
import com.hyperhalo.core.RootScreenCapture
import com.hyperhalo.core.SystemToastHelper
import com.hyperhalo.core.UpdateChecker
import com.hyperhalo.core.UpdateInfo
import com.hyperhalo.ui.components.SegmentedOptionRow
import com.hyperhalo.ui.components.StatusBadgeChip
import com.hyperhalo.ui.theme.LocalReducedMotion
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun OverviewScreen(
    contentPadding: PaddingValues,
    scrollBehavior: ScrollBehavior,
    scrollToTopTrigger: Int = 0
) {
    val context = LocalContext.current
    val layoutDirection = LocalLayoutDirection.current
    val listState = rememberLazyListState()
    val settings by PortalPrefs.settings.collectAsState()
    val xposedService by HyperHaloApp.xposedService.collectAsState()
    val activated = xposedService != null
    val lifecycleOwner = LocalLifecycleOwner.current
    val reducedMotion = LocalReducedMotion.current
    var canDrawOverlays by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    val isInspection = LocalInspectionMode.current

    val cardSizeSpec = remember(reducedMotion) {
        if (reducedMotion) snap<IntSize>() else spring(dampingRatio = 0.86f, stiffness = 650f)
    }
    val itemFadeInSpec = remember(reducedMotion) { if (reducedMotion) snap<Float>() else tween(200) }
    val itemPlaceSpec = remember(reducedMotion) { if (reducedMotion) snap<IntOffset>() else tween(220) }
    val itemFadeOutSpec = remember(reducedMotion) { if (reducedMotion) snap<Float>() else tween(160) }
    val dockModeOptions = remember {
        listOf(
            "SMART" to "智感握持",
            "RIGHT" to "固定右侧",
            "LEFT" to "固定左侧"
        )
    }
    val longPressOptions = remember {
        listOf(
            500 to "500ms",
            680 to "680ms",
            900 to "900ms",
            1200 to "1200ms"
        )
    }

    LaunchedEffect(scrollToTopTrigger) {
        if (scrollToTopTrigger > 0) {
            if (reducedMotion) {
                listState.scrollToItem(0)
            } else {
                listState.animateScrollToItem(0)
            }
        }
    }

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
        } else {
            sfgSnapshot = withContext(Dispatchers.IO) {
                HyperMaterialHelper.getSfgSnapshot(context, forceRefresh = true)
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
            val hasRoot = RootScreenCapture.checkRootAvailable()
            rootAvailable = hasRoot
            if (hasRoot) {
                RootScreenCapture.ensureMiuiAutoStartAllowed(context.packageName)
                RootScreenCapture.ensureMiuiAutoStartAllowed("com.kiminonawa.HyperLight")
                RootScreenCapture.ensureUsageStatsAllowed(context.packageName)
                RootScreenCapture.ensureMiuiBackgroundPopupAllowed(context.packageName)
            }
        }
    }

    LazyColumn(
        state = listState,
        modifier = Modifier
            .fillMaxSize()
            .imePadding()
            .nestedScroll(scrollBehavior.nestedScrollConnection)
            .overScrollVertical()
            .scrollEndHaptic(),
        contentPadding = PaddingValues(
            top = contentPadding.calculateTopPadding() + 8.dp,
            bottom = contentPadding.calculateBottomPadding() + 24.dp,
            start = contentPadding.calculateStartPadding(layoutDirection) + 12.dp,
            end = contentPadding.calculateEndPadding(layoutDirection) + 12.dp
        ),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item(key = "status_card", contentType = "card") {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .animateContentSize(animationSpec = cardSizeSpec)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        val beaconColor = if (activated) {
                            MiuixTheme.colorScheme.primary
                        } else {
                            MiuixTheme.colorScheme.error
                        }
                        Box(
                            modifier = Modifier.size(14.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            if (activated && !reducedMotion && !isInspection) {
                                val pulseTransition = rememberInfiniteTransition(label = "status_beacon")
                                val pulseScale by pulseTransition.animateFloat(
                                    initialValue = 1f,
                                    targetValue = 1.9f,
                                    animationSpec = infiniteRepeatable(
                                        animation = tween(durationMillis = 1650, easing = LinearOutSlowInEasing),
                                        repeatMode = RepeatMode.Restart
                                    ),
                                    label = "beacon_scale"
                                )
                                val pulseAlpha by pulseTransition.animateFloat(
                                    initialValue = 0.42f,
                                    targetValue = 0f,
                                    animationSpec = infiniteRepeatable(
                                        animation = tween(durationMillis = 1650, easing = LinearOutSlowInEasing),
                                        repeatMode = RepeatMode.Restart
                                    ),
                                    label = "beacon_alpha"
                                )
                                Box(
                                    modifier = Modifier
                                        .size(8.dp)
                                        .graphicsLayer {
                                            scaleX = pulseScale
                                            scaleY = pulseScale
                                            alpha = pulseAlpha
                                        }
                                        .clip(CircleShape)
                                        .background(beaconColor)
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(beaconColor)
                            )
                        }
                        Text(
                            text = if (activated) "LSPosed 模块已激活" else "LSPosed 模块未激活",
                            style = MiuixTheme.textStyles.title3,
                            fontWeight = FontWeight.SemiBold,
                            color = beaconColor
                        )
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = if (activated) {
                            "已接管系统传送门与自由小窗，任意页面长按文字、图片或动图即可拖拽直达常用应用、文字大爆炸或浏览器。"
                        } else {
                            "请在 LSPosed 中勾选 HyperHalo（系统框架、传送门及常用 App），重启后长按文字或图片即可触发。"
                        },
                        style = MiuixTheme.textStyles.body2.copy(lineHeight = 1.4.em),
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        StatusBadgeChip(
                            label = if (canDrawOverlays) "悬浮窗已授权" else "悬浮窗未授权",
                            isPositive = canDrawOverlays
                        )
                        StatusBadgeChip(
                            label = when (rootAvailable) {
                                true -> "Root 已授权"
                                false -> "Root 未授权"
                                null -> "Root 检测中"
                            },
                            isPositive = rootAvailable
                        )
                        when {
                            !settings.useHyperLightSfg -> {
                                systemMaterialName?.let { name ->
                                    StatusBadgeChip(label = "材质：$name", isPositive = true)
                                }
                            }
                            sfgSnapshot?.active == true -> {
                                StatusBadgeChip(label = "SFG 已联动", isPositive = true)
                            }
                            sfgSnapshot?.connected == true -> {
                                StatusBadgeChip(label = "SFG 未开启", isPositive = null)
                            }
                        }
                        xposedService?.let { service ->
                            StatusBadgeChip(
                                label = "${service.frameworkName} ${service.frameworkVersion} (API ${service.apiVersion})",
                                isPositive = true
                            )
                        }
                    }
                }
            }
        }

        updateInfo?.let { info ->
            item(key = "update_card", contentType = "card") {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .animateItem(
                            fadeInSpec = itemFadeInSpec,
                            placementSpec = itemPlaceSpec,
                            fadeOutSpec = itemFadeOutSpec
                        )
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "发现新版本 v${info.latestVersion}",
                            style = MiuixTheme.textStyles.title4,
                            fontWeight = FontWeight.SemiBold,
                            color = MiuixTheme.colorScheme.primary
                        )
                        Text(
                            text = "当前版本 v${info.currentVersion}，点击下方前往下载最新签名安装包。",
                            style = MiuixTheme.textStyles.body2.copy(lineHeight = 1.4.em),
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                        )
                        if (info.releaseNotes.isNotBlank()) {
                            Text(
                                text = info.releaseNotes,
                                style = MiuixTheme.textStyles.footnote1.copy(lineHeight = 1.4.em),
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
                            colors = ButtonDefaults.buttonColorsPrimary(),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = "前往下载 v${info.latestVersion}",
                                color = MiuixTheme.colorScheme.onPrimary
                            )
                        }
                    }
                }
            }
        }

        if (!canDrawOverlays) {
            item(key = "overlay_perm_card", contentType = "card") {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .animateItem(
                            fadeInSpec = itemFadeInSpec,
                            placementSpec = itemPlaceSpec,
                            fadeOutSpec = itemFadeOutSpec
                        )
                ) {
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
                                SystemToastHelper.show(context, "无法打开悬浮窗授权页")
                            }
                        }
                    )
                }
            }
        }

        item(key = "taplus_settings", contentType = "card") {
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
                            SystemToastHelper.show(context, "未找到小米传送门设置页")
                        }
                    }
                )
            }
        }

        item(key = "interaction_header", contentType = "header") { SmallTitle(text = "交互与开门方式") }

        item(key = "interaction_card", contentType = "card") {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .animateContentSize(animationSpec = cardSizeSpec)
            ) {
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
                HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                Column(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "侧边栏停靠模式",
                        style = MiuixTheme.textStyles.headline1,
                        fontWeight = FontWeight.Medium,
                        color = MiuixTheme.colorScheme.onSurface
                    )
                    val activeDockMode = if (settings.defaultDockSide == "AUTO") "SMART" else settings.defaultDockSide
                    SegmentedOptionRow(
                        options = dockModeOptions,
                        selected = activeDockMode,
                        onSelect = { mode ->
                            PortalPrefs.update { it.copy(defaultDockSide = mode) }
                        }
                    )
                    AnimatedContent(
                        targetState = activeDockMode,
                        transitionSpec = {
                            if (reducedMotion) {
                                (fadeIn(snap()) togetherWith fadeOut(snap()))
                                    .using(SizeTransform(clip = false) { _, _ -> snap() })
                            } else {
                                (fadeIn(tween(180)) + slideInVertically(tween(180)) { it / 6 })
                                    .togetherWith(fadeOut(tween(120)) + slideOutVertically(tween(120)) { -it / 6 })
                                    .using(SizeTransform(clip = false) { _, _ -> snap() })
                            }
                        },
                        label = "dock_mode_desc"
                    ) { mode ->
                        Text(
                            text = when (mode) {
                                "SMART" -> "卡片浮起后，往左拖就展开左侧栏、往右拖就展开右侧栏，拖到一半跨过中线还能平滑换边。"
                                "LEFT" -> "始终在屏幕左侧展开图标栏，适合左手单手握持操作。"
                                else -> "始终在屏幕右侧展开图标栏，适合右手单手大拇指直接拖入。"
                            },
                            style = MiuixTheme.textStyles.footnote1.copy(lineHeight = 1.4.em),
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                        )
                    }
                }
                HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                Column(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "长按判定时长（当前 ${settings.longPressDelayMs}ms）",
                        style = MiuixTheme.textStyles.headline1.copy(fontFeatureSettings = "tnum"),
                        fontWeight = FontWeight.Medium,
                        color = MiuixTheme.colorScheme.onSurface
                    )
                    SegmentedOptionRow(
                        options = longPressOptions,
                        selected = settings.longPressDelayMs,
                        onSelect = { ms ->
                            PortalPrefs.update { it.copy(longPressDelayMs = ms) }
                        }
                    )
                    Text(
                        text = "调整模块长按防误触时长；若系统自带传送门触发太快，可在「系统设置 → 无障碍 → 触摸和按住延迟」中调成中/长。",
                        style = MiuixTheme.textStyles.footnote1.copy(lineHeight = 1.4.em),
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                    )
                }
            }
        }
    }
}
