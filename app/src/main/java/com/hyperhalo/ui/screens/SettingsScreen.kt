package com.hyperhalo.ui.screens

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.Uri
import android.os.SystemClock
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.hyperhalo.BuildConfig
import com.hyperhalo.core.DiagnosticLogger
import com.hyperhalo.core.FxRateCache
import com.hyperhalo.core.HyperMaterialHelper
import com.hyperhalo.core.PortalPrefs
import com.hyperhalo.core.QuickConversionEngine
import com.hyperhalo.core.UpdateChecker
import com.hyperhalo.core.UpdateInfo
import com.hyperhalo.ui.components.SearchClearButton
import com.hyperhalo.ui.components.SearchLeadingIcon
import com.hyperhalo.ui.components.SegmentedOptionRow
import com.hyperhalo.ui.components.SelectablePillChip
import com.hyperhalo.ui.theme.LocalReducedMotion
import com.hyperhalo.xposed.BarometerPressTracker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.hypot
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic
import top.yukonga.miuix.kmp.window.WindowDialog

private val BLACKLIST_PRESETS = listOf(
    "MT 管理器" to "bin.mt.plus",
    "MT 管理器 (Canary)" to "bin.mt.plus.canary",
    "王者荣耀" to "com.tencent.tmgp.sgame",
    "原神" to "com.miHoYo.Yuanshen",
    "和平精英" to "com.tencent.tmgp.pubgmhd",
    "崩坏：星穹铁道" to "com.miHoYo.hkrpg"
)

private data class InstalledAppEntry(
    val label: String,
    val packageName: String
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    contentPadding: PaddingValues,
    scrollBehavior: ScrollBehavior,
    isActive: Boolean = true,
    scrollToTopTrigger: Int = 0
) {
    val context = LocalContext.current
    val layoutDirection = LocalLayoutDirection.current
    val haptic = LocalHapticFeedback.current
    val reducedMotion = LocalReducedMotion.current
    val listState = rememberLazyListState()
    val settings by PortalPrefs.settings.collectAsState()
    val scope = rememberCoroutineScope()
    val sectionEnterSpring = remember(reducedMotion) {
        if (reducedMotion) snap<IntSize>() else spring(dampingRatio = 0.86f, stiffness = 650f)
    }
    val sectionExitSpec = remember(reducedMotion) {
        if (reducedMotion) snap<IntSize>() else tween(durationMillis = 160)
    }
    val sectionFadeIn = remember(reducedMotion) {
        if (reducedMotion) fadeIn(snap()) else fadeIn(tween(170))
    }
    val sectionFadeOut = remember(reducedMotion) {
        if (reducedMotion) fadeOut(snap()) else fadeOut(tween(120))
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

    var checkingUpdate by remember { mutableStateOf(false) }
    var updateStatusText by remember { mutableStateOf<String?>(null) }
    var updateStatusError by remember { mutableStateOf(false) }
    var latestUpdateInfo by remember { mutableStateOf<UpdateInfo?>(null) }
    var logExportStatus by remember { mutableStateOf<String?>(null) }
    var logExportError by remember { mutableStateOf(false) }
    var exportingLog by remember { mutableStateOf(false) }

    var showBlacklistPicker by remember { mutableStateOf(false) }
    var blacklistQuery by remember { mutableStateOf("") }
    var manualBlacklistPkg by remember { mutableStateOf("") }
    var installedApps by remember { mutableStateOf<List<InstalledAppEntry>>(emptyList()) }
    var refreshingFx by remember { mutableStateOf(false) }
    var fxStatusText by remember { mutableStateOf<String?>(null) }
    var currencyPickerExpanded by remember { mutableStateOf(false) }

    val sensorManager = remember(context) {
        context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    }
    val pressureSensor = remember(sensorManager) {
        sensorManager?.getDefaultSensor(Sensor.TYPE_PRESSURE)
    }

    fun sendCapturePrefsBroadcast(
        gestureBarEnabled: Boolean,
        barometerEnabled: Boolean,
        barometerThreshold: Float,
        barometerActionMode: String
    ) {
        runCatching {
            context.sendBroadcast(
                Intent(com.hyperhalo.xposed.SystemServerHook.ACTION_CAPTURE_PREFS).apply {
                    setPackage(context.packageName)
                    putExtra(
                        com.hyperhalo.xposed.SystemServerHook.KEY_GESTURE_BAR_CAPTURE,
                        gestureBarEnabled
                    )
                    putExtra(
                        com.hyperhalo.xposed.SystemServerHook.KEY_BAROMETER_PRESS_CAPTURE,
                        barometerEnabled
                    )
                    putExtra(
                        com.hyperhalo.xposed.SystemServerHook.KEY_BAROMETER_THRESHOLD_HPA,
                        barometerThreshold
                    )
                    putExtra(
                        com.hyperhalo.xposed.SystemServerHook.KEY_BAROMETER_ACTION_MODE,
                        barometerActionMode
                    )
                }
            )
        }
    }

    val customBlacklisted = remember(settings.blacklistedPackages) {
        settings.blacklistedPackages
            .filterNot { pkg -> BLACKLIST_PRESETS.any { it.second == pkg } }
            .sorted()
    }
    var customAppLabels by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    LaunchedEffect(customBlacklisted) {
        if (customBlacklisted.isNotEmpty()) {
            customAppLabels = withContext(Dispatchers.IO) {
                val pm = context.packageManager
                buildMap {
                    for (pkg in customBlacklisted) {
                        val label = runCatching {
                            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
                        }.getOrNull()
                        if (!label.isNullOrBlank()) put(pkg, label)
                    }
                }
            }
        }
    }

    LaunchedEffect(showBlacklistPicker) {
        if (showBlacklistPicker && installedApps.isEmpty()) {
            installedApps = withContext(Dispatchers.IO) {
                val pm = context.packageManager
                runCatching {
                    pm.getInstalledApplications(0)
                        .filter { app ->
                            app.packageName != context.packageName &&
                                ((app.flags and ApplicationInfo.FLAG_SYSTEM) == 0 ||
                                    pm.getLaunchIntentForPackage(app.packageName) != null)
                        }
                        .map { app ->
                            InstalledAppEntry(
                                label = runCatching { pm.getApplicationLabel(app).toString() }
                                    .getOrDefault(app.packageName),
                                packageName = app.packageName
                            )
                        }
                        .sortedBy { it.label.lowercase() }
                }.getOrDefault(emptyList())
            }
        }
    }

    var hasVisitedSettings by remember { mutableStateOf(isActive) }
    LaunchedEffect(isActive) {
        if (isActive) hasVisitedSettings = true
    }

    LaunchedEffect(hasVisitedSettings) {
        if (!hasVisitedSettings) return@LaunchedEffect
        FxRateCache.refreshIfNeeded(context, force = false)
            .onSuccess { ts ->
                val fmt = java.text.SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
                fxStatusText = "汇率缓存已更新（${fmt.format(java.util.Date(ts))}）"
            }
    }

    val dialogMargin = remember { PaddingValues(horizontal = 0.dp, vertical = 10.dp) }
    WindowDialog(
        show = showBlacklistPicker,
        title = "添加防误触应用",
        summary = "选中的应用内将暂停长按抓取",
        onDismissRequest = { showBlacklistPicker = false }
    ) {
        val trimmedQuery = blacklistQuery.trim()
        val filteredApps = remember(installedApps, trimmedQuery) {
            if (trimmedQuery.isEmpty()) {
                installedApps.take(40)
            } else {
                installedApps.filter {
                    it.label.contains(trimmedQuery, ignoreCase = true) ||
                        it.packageName.contains(trimmedQuery, ignoreCase = true)
                }.take(40)
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            TextField(
                value = blacklistQuery,
                onValueChange = { blacklistQuery = it },
                label = "搜索应用名称",
                singleLine = true,
                leadingIcon = { SearchLeadingIcon() },
                trailingIcon = {
                    SearchClearButton(
                        visible = blacklistQuery.isNotEmpty(),
                        onClear = { blacklistQuery = "" }
                    )
                },
                modifier = Modifier.fillMaxWidth()
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 260.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                if (filteredApps.isEmpty()) {
                    Text(
                        text = "未找到匹配的已安装应用",
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.padding(vertical = 12.dp)
                    )
                } else {
                    filteredApps.forEach { app ->
                        SwitchPreference(
                            title = app.label,
                            summary = app.packageName,
                            checked = app.packageName in settings.blacklistedPackages,
                            insideMargin = dialogMargin,
                            onCheckedChange = { checked ->
                                PortalPrefs.setPackageBlacklisted(app.packageName, checked)
                            }
                        )
                    }
                }
            }
            HorizontalDivider()
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                TextField(
                    value = manualBlacklistPkg,
                    onValueChange = { manualBlacklistPkg = it },
                    label = "或手动输入包名",
                    modifier = Modifier.weight(1f)
                )
                Button(
                    onClick = {
                        if (manualBlacklistPkg.isNotBlank()) {
                            PortalPrefs.setPackageBlacklisted(manualBlacklistPkg, true)
                            manualBlacklistPkg = ""
                        }
                    },
                    enabled = manualBlacklistPkg.isNotBlank()
                ) {
                    Text(text = "添加")
                }
            }
            Button(
                onClick = { showBlacklistPicker = false },
                colors = ButtonDefaults.buttonColorsPrimary(),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(text = "完成", color = MiuixTheme.colorScheme.onPrimary)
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
        item(key = "material_header", contentType = "header") { SmallTitle(text = "外观与模糊材质") }

        item(key = "material_card", contentType = "card") {
            Card(modifier = Modifier.fillMaxWidth()) {
                SwitchPreference(
                    title = "HyperLight 柔光玻璃（SFG）",
                    summary = "开启后联动 HyperLight 材质参数；关闭则跟随系统默认材质风格",
                    checked = settings.useHyperLightSfg,
                    onCheckedChange = { checked ->
                        PortalPrefs.update { it.copy(useHyperLightSfg = checked) }
                        HyperMaterialHelper.reapplyForSettingsChange(context)
                    }
                )
            }
        }

        item(key = "fx_header", contentType = "header") { SmallTitle(text = "顺手换算") }

        item(key = "fx_card", contentType = "card") {
            Card(modifier = Modifier.fillMaxWidth()) {
                val selectedCurrencySummary = remember(settings.targetCurrencies) {
                    settings.targetCurrencies
                        .map { code ->
                            QuickConversionEngine.SUPPORTED_TARGET_CURRENCIES
                                .firstOrNull { it.first == code }?.second ?: code
                        }
                        .joinToString(" · ")
                        .ifBlank { "人民币 (CNY)" }
                }
                ArrowPreference(
                    title = "换算目标货币",
                    summary = "$selectedCurrencySummary（最多选 2 种）",
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        currencyPickerExpanded = !currencyPickerExpanded
                    }
                )
                AnimatedVisibility(
                    visible = currencyPickerExpanded,
                    enter = expandVertically(sectionEnterSpring) + sectionFadeIn,
                    exit = shrinkVertically(sectionExitSpec) + sectionFadeOut
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        HorizontalDivider(modifier = Modifier.padding(bottom = 4.dp))
                        Text(
                            text = "拖拽外币金额时在卡片上方显示换算气泡（最多 2 种）",
                            style = MiuixTheme.textStyles.footnote1.copy(lineHeight = 1.4.em),
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                        )
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            QuickConversionEngine.SUPPORTED_TARGET_CURRENCIES.forEach { (code, label) ->
                                val selected = code in settings.targetCurrencies
                                val shortLabel = label.substringBefore(" (") + " " + code
                                SelectablePillChip(
                                    label = shortLabel,
                                    selected = selected,
                                    onClick = {
                                        PortalPrefs.update { cur ->
                                            val next = if (!selected) {
                                                (cur.targetCurrencies + code).distinct().takeLast(2)
                                            } else {
                                                cur.targetCurrencies.filterNot { it == code }.ifEmpty { listOf("CNY") }
                                            }
                                            cur.copy(targetCurrencies = next)
                                        }
                                    }
                                )
                            }
                        }
                    }
                }
                ArrowPreference(
                    title = if (refreshingFx) "正在刷新汇率缓存…" else "更新离线汇率",
                    summary = fxStatusText ?: "抓取时不联网，仅在此处或空闲时静默刷新",
                    endActions = {
                        if (refreshingFx) {
                            InfiniteProgressIndicator(modifier = Modifier.size(18.dp))
                        }
                    },
                    onClick = {
                        if (refreshingFx) return@ArrowPreference
                        refreshingFx = true
                        fxStatusText = "正在静默刷新汇率…"
                        scope.launch {
                            try {
                                FxRateCache.refreshIfNeeded(context.applicationContext, force = true)
                                    .onSuccess { ts ->
                                        val fmt = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault())
                                        fxStatusText = "汇率缓存已更新（${fmt.format(java.util.Date(ts))}）"
                                    }
                                    .onFailure { err ->
                                        fxStatusText = "刷新失败，将继续使用离线基准表（${err.message ?: "网络不可用"}）"
                                    }
                            } finally {
                                refreshingFx = false
                            }
                        }
                    }
                )
            }
        }

        item(key = "triggers_header", contentType = "header") { SmallTitle(text = "快捷识屏与触发") }

        item(key = "triggers_card", contentType = "card") {
            Card(modifier = Modifier.fillMaxWidth()) {
                SwitchPreference(
                    title = "长按底部小白条识屏",
                    summary = "长按手势提示线触发流光框选，保留双击与电源键呼出小爱",
                    checked = settings.gestureBarScreenCapture,
                    onCheckedChange = { checked ->
                        PortalPrefs.update { it.copy(gestureBarScreenCapture = checked) }
                        sendCapturePrefsBroadcast(
                            gestureBarEnabled = checked,
                            barometerEnabled = settings.barometerPressScreenCapture,
                            barometerThreshold = settings.barometerPressThresholdHpa,
                            barometerActionMode = settings.barometerPressActionMode
                        )
                    }
                )
                SwitchPreference(
                    title = "重按屏幕快捷触发（实验性）",
                    summary = if (pressureSensor != null) {
                        "通过气压计检测重按触发，仅按住时短暂采样（需 IP68 密封机型，首次开启需重启系统框架）"
                    } else {
                        "当前设备未检测到气压传感器，无法启用"
                    },
                    enabled = pressureSensor != null,
                    checked = pressureSensor != null && settings.barometerPressScreenCapture,
                    onCheckedChange = { checked ->
                        PortalPrefs.update { it.copy(barometerPressScreenCapture = checked) }
                        sendCapturePrefsBroadcast(
                            gestureBarEnabled = settings.gestureBarScreenCapture,
                            barometerEnabled = checked,
                            barometerThreshold = settings.barometerPressThresholdHpa,
                            barometerActionMode = settings.barometerPressActionMode
                        )
                    }
                )
                AnimatedVisibility(
                    visible = pressureSensor != null && settings.barometerPressScreenCapture,
                    enter = expandVertically(sectionEnterSpring) + sectionFadeIn,
                    exit = shrinkVertically(sectionExitSpec) + sectionFadeOut
                ) {
                    val thresholdOptions = remember {
                        listOf(
                            BarometerPressTracker.LIGHT_THRESHOLD_HPA to "轻按",
                            BarometerPressTracker.DEFAULT_THRESHOLD_HPA to "标准",
                            BarometerPressTracker.HEAVY_THRESHOLD_HPA to "重按"
                        )
                    }
                    val actionModeOptions = remember {
                        listOf(
                            PortalPrefs.BAROMETER_MODE_REGION_CAPTURE to "呼出识屏框",
                            PortalPrefs.BAROMETER_MODE_DIRECT_CAPTURE to "直抓当前图文（按住可连抓）"
                        )
                    }
                    val activeThreshold = thresholdOptions.minByOrNull { (v, _) ->
                        kotlin.math.abs(settings.barometerPressThresholdHpa - v)
                    }?.first ?: BarometerPressTracker.DEFAULT_THRESHOLD_HPA
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        HorizontalDivider(modifier = Modifier.padding(bottom = 4.dp))
                        Text(
                            text = "触发动作（直抓未命中时自动回退识屏框）",
                            style = MiuixTheme.textStyles.footnote1.copy(lineHeight = 1.4.em),
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                        )
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            actionModeOptions.forEach { (mode, label) ->
                                SelectablePillChip(
                                    label = label,
                                    selected = settings.barometerPressActionMode == mode,
                                    onClick = {
                                        PortalPrefs.update { it.copy(barometerPressActionMode = mode) }
                                        sendCapturePrefsBroadcast(
                                            gestureBarEnabled = settings.gestureBarScreenCapture,
                                            barometerEnabled = settings.barometerPressScreenCapture,
                                            barometerThreshold = settings.barometerPressThresholdHpa,
                                            barometerActionMode = mode
                                        )
                                    }
                                )
                            }
                        }
                        Text(
                            text = "按压灵敏度（易误触可调为重按）",
                            style = MiuixTheme.textStyles.footnote1.copy(lineHeight = 1.4.em),
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                        )
                        SegmentedOptionRow(
                            options = thresholdOptions,
                            selected = activeThreshold,
                            onSelect = { value ->
                                PortalPrefs.update { it.copy(barometerPressThresholdHpa = value) }
                                sendCapturePrefsBroadcast(
                                    gestureBarEnabled = settings.gestureBarScreenCapture,
                                    barometerEnabled = settings.barometerPressScreenCapture,
                                    barometerThreshold = value,
                                    barometerActionMode = settings.barometerPressActionMode
                                )
                            }
                        )
                        if (sensorManager != null && pressureSensor != null) {
                            BarometerCalibrationPad(
                                sensorManager = sensorManager,
                                pressureSensor = pressureSensor,
                                activeThresholdHpa = activeThreshold,
                                isActive = isActive
                            )
                        }
                    }
                }
            }
        }

        item(key = "blacklist_header", contentType = "header") { SmallTitle(text = "防误触黑名单") }

        item(key = "blacklist_card", contentType = "card") {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .animateContentSize(animationSpec = sectionEnterSpring)
            ) {
                BLACKLIST_PRESETS.forEach { (appName, pkg) ->
                    SwitchPreference(
                        title = appName,
                        checked = pkg in settings.blacklistedPackages,
                        onCheckedChange = { checked ->
                            PortalPrefs.setPackageBlacklisted(pkg, checked)
                        }
                    )
                }

                customBlacklisted.forEach { pkg ->
                    SwitchPreference(
                        title = customAppLabels[pkg] ?: pkg,
                        summary = if (customAppLabels[pkg] != null) pkg else null,
                        checked = true,
                        onCheckedChange = { checked ->
                            PortalPrefs.setPackageBlacklisted(pkg, checked)
                        }
                    )
                }

                HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                ArrowPreference(
                    title = "添加其他屏蔽应用",
                    summary = "从已安装应用中直接勾选，无需手输包名",
                    onClick = {
                        blacklistQuery = ""
                        showBlacklistPicker = true
                    }
                )
            }
        }

        item(key = "about_header", contentType = "header") { SmallTitle(text = "关于与更新") }

        item(key = "about_card", contentType = "card") {
            Card(modifier = Modifier.fillMaxWidth()) {
                ArrowPreference(
                    title = if (checkingUpdate) "正在检查更新…" else "检查更新",
                    summary = "当前版本 v${BuildConfig.VERSION_NAME}",
                    endActions = {
                        if (checkingUpdate) {
                            InfiniteProgressIndicator(modifier = Modifier.size(18.dp))
                        }
                    },
                    onClick = {
                        if (checkingUpdate) return@ArrowPreference
                        checkingUpdate = true
                        updateStatusError = false
                        updateStatusText = "正在连接 GitHub Releases 检查更新…"
                        scope.launch {
                            try {
                                UpdateChecker.checkLatestRelease(forceRefresh = true)
                                    .onSuccess { info ->
                                        latestUpdateInfo = info
                                        updateStatusError = false
                                        updateStatusText = if (info.hasUpdate) {
                                            "发现新版本 v${info.latestVersion}"
                                        } else {
                                            "当前已是最新版本（v${info.latestVersion}）"
                                        }
                                    }
                                    .onFailure { err ->
                                        updateStatusError = true
                                        updateStatusText = "检查更新失败：${err.message ?: "请检查网络"}"
                                    }
                            } finally {
                                checkingUpdate = false
                            }
                        }
                    }
                )

                AnimatedVisibility(
                    visible = updateStatusText != null,
                    enter = expandVertically(sectionEnterSpring) + sectionFadeIn,
                    exit = shrinkVertically(sectionExitSpec) + sectionFadeOut
                ) {
                    val statusMsg = updateStatusText
                    if (statusMsg != null) {
                        Column(
                            modifier = Modifier
                                .animateContentSize(animationSpec = sectionEnterSpring)
                                .padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            HorizontalDivider(modifier = Modifier.padding(bottom = 2.dp))
                            Text(
                                text = statusMsg,
                                style = MiuixTheme.textStyles.footnote1.copy(lineHeight = 1.4.em),
                                color = if (updateStatusError) {
                                    MiuixTheme.colorScheme.error
                                } else {
                                    MiuixTheme.colorScheme.onSurfaceVariantSummary
                                }
                            )
                            val info = latestUpdateInfo
                            if (info != null && info.hasUpdate) {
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

                ArrowPreference(
                    title = "导出运行日志",
                    summary = "一键打包设备信息与最近日志，方便反馈排查",
                    endActions = {
                        if (exportingLog) {
                            InfiniteProgressIndicator(modifier = Modifier.size(18.dp))
                        }
                    },
                    onClick = {
                        if (exportingLog) return@ArrowPreference
                        exportingLog = true
                        logExportError = false
                        logExportStatus = "正在打包运行日志…"
                        scope.launch {
                            val appCtx = context.applicationContext ?: context
                            try {
                                val result = withContext(Dispatchers.IO) {
                                    DiagnosticLogger.exportToCacheFile(appCtx)
                                }
                                result
                                    .onSuccess { file ->
                                        DiagnosticLogger.shareExportedLog(context, file)
                                            .onSuccess {
                                                logExportError = false
                                                logExportStatus = "已导出：${file.name}"
                                            }
                                            .onFailure { err ->
                                                logExportError = true
                                                logExportStatus = "调起分享失败：${err.message}"
                                            }
                                    }
                                    .onFailure { err ->
                                        logExportError = true
                                        logExportStatus = "导出日志失败：${err.message}"
                                    }
                            } finally {
                                exportingLog = false
                            }
                        }
                    }
                )

                AnimatedVisibility(
                    visible = logExportStatus != null,
                    enter = expandVertically(sectionEnterSpring) + sectionFadeIn,
                    exit = shrinkVertically(sectionExitSpec) + sectionFadeOut
                ) {
                    logExportStatus?.let { logMsg ->
                        Text(
                            text = logMsg,
                            style = MiuixTheme.textStyles.footnote1.copy(lineHeight = 1.4.em),
                            color = if (logExportError) {
                                MiuixTheme.colorScheme.error
                            } else {
                                MiuixTheme.colorScheme.onSurfaceVariantSummary
                            },
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                        )
                    }
                }

                ArrowPreference(
                    title = "GitHub 项目主页",
                    summary = UpdateChecker.REPO_URL,
                    onClick = {
                        runCatching {
                            context.startActivity(
                                Intent(Intent.ACTION_VIEW, Uri.parse(UpdateChecker.REPO_URL))
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        }
                    }
                )
            }
        }
    }
}

private val CalibrationPadShape = RoundedCornerShape(14.dp)
private const val CALIBRATION_BAR_MAX_HPA = 1.00f
private const val CALIBRATION_MAX_SANE_DELTA_HPA = 15.0f
private const val CALIBRATION_MIN_HOLD_MS = 45L
private const val CALIBRATION_SAFETY_TIMEOUT_MS = 6000L

/**
 * Touch-gated live barometer press calibration pad.
 * Registers [Sensor.TYPE_PRESSURE] ONLY while the user holds a finger on the pad (matching
 * [BarometerPressTracker]'s zero-idle-battery model) and guarantees cleanup on gesture end,
 * tab switch, lifecycle pause/stop, and disposal.
 */
@Composable
private fun BarometerCalibrationPad(
    sensorManager: SensorManager,
    pressureSensor: Sensor,
    activeThresholdHpa: Float,
    isActive: Boolean
) {
    val haptic = LocalHapticFeedback.current
    val reducedMotion = LocalReducedMotion.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val latestThreshold by rememberUpdatedState(activeThresholdHpa)

    var isPressing by remember { mutableStateOf(false) }
    var liveDeltaHpa by remember { mutableFloatStateOf(0f) }
    var reachedThreshold by remember { mutableStateOf(false) }
    var lastPeakDeltaHpa by remember { mutableFloatStateOf(-1f) }
    var lastPressTriggered by remember { mutableStateOf(false) }

    val sessionHolder = remember {
        object {
            var registered: Boolean = false
            var downTimeMs: Long = 0L
            var sampleCount: Int = 0
            var baselineHpa: Float = Float.NaN
            var consecutiveAbove: Int = 0
            var prevDelta: Float = 0f
            var sessionPeak: Float = 0f
            var engagedTickFired: Boolean = false
            var triggered: Boolean = false
        }
    }

    val sensorListener = remember(haptic) {
        object : SensorEventListener {
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

            override fun onSensorChanged(event: SensorEvent) {
                if (!sessionHolder.registered || event.values.isEmpty()) return
                val hPa = event.values[0]
                if (!hPa.isFinite() || hPa <= 0f) return

                sessionHolder.sampleCount += 1
                if (sessionHolder.sampleCount == 1) {
                    sessionHolder.baselineHpa = hPa
                    return
                }
                if (!sessionHolder.triggered && sessionHolder.consecutiveAbove == 0 && hPa < sessionHolder.baselineHpa) {
                    sessionHolder.baselineHpa = hPa
                }

                val delta = (hPa - sessionHolder.baselineHpa).coerceAtLeast(0f)
                if (delta > CALIBRATION_MAX_SANE_DELTA_HPA) return

                liveDeltaHpa = delta
                if (delta > sessionHolder.sessionPeak) {
                    sessionHolder.sessionPeak = delta
                    lastPeakDeltaHpa = delta
                }

                val threshold = latestThreshold.coerceIn(0.20f, 1.50f)
                if (!sessionHolder.engagedTickFired && delta >= threshold * 0.28f) {
                    sessionHolder.engagedTickFired = true
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                }

                if (delta >= threshold) {
                    sessionHolder.consecutiveAbove += 1
                    val elapsed = SystemClock.uptimeMillis() - sessionHolder.downTimeMs
                    val fastSpike = delta >= threshold * 1.25f && sessionHolder.prevDelta >= threshold * 0.20f
                    if (!sessionHolder.triggered &&
                        elapsed >= CALIBRATION_MIN_HOLD_MS &&
                        (sessionHolder.consecutiveAbove >= 2 || fastSpike)
                    ) {
                        sessionHolder.triggered = true
                        reachedThreshold = true
                        lastPressTriggered = true
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    }
                } else {
                    sessionHolder.consecutiveAbove = 0
                }
                sessionHolder.prevDelta = delta
            }
        }
    }

    val stopSampling = remember(sensorManager, sensorListener) {
        {
            if (sessionHolder.registered) {
                sessionHolder.registered = false
                runCatching { sensorManager.unregisterListener(sensorListener) }
            }
            isPressing = false
            liveDeltaHpa = 0f
            reachedThreshold = false
        }
    }

    val startSampling = remember(sensorManager, pressureSensor, sensorListener, stopSampling) {
        {
            stopSampling()
            sessionHolder.downTimeMs = SystemClock.uptimeMillis()
            sessionHolder.sampleCount = 0
            sessionHolder.baselineHpa = Float.NaN
            sessionHolder.consecutiveAbove = 0
            sessionHolder.prevDelta = 0f
            sessionHolder.sessionPeak = 0f
            sessionHolder.engagedTickFired = false
            sessionHolder.triggered = false
            lastPressTriggered = false
            reachedThreshold = false
            liveDeltaHpa = 0f
            val ok = runCatching {
                sensorManager.registerListener(
                    sensorListener,
                    pressureSensor,
                    10_000
                )
            }.getOrDefault(false)
            if (ok) {
                sessionHolder.registered = true
                isPressing = true
            }
        }
    }

    LaunchedEffect(isActive) {
        if (!isActive) stopSampling()
    }

    LaunchedEffect(isPressing) {
        if (!isPressing) return@LaunchedEffect
        delay(CALIBRATION_SAFETY_TIMEOUT_MS)
        stopSampling()
    }

    DisposableEffect(lifecycleOwner, sensorManager, pressureSensor, stopSampling) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) {
                stopSampling()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            stopSampling()
        }
    }

    val borderColor by animateColorAsState(
        targetValue = when {
            reachedThreshold -> MiuixTheme.colorScheme.primary
            isPressing -> MiuixTheme.colorScheme.primary.copy(alpha = 0.45f)
            else -> MiuixTheme.colorScheme.outline.copy(alpha = 0.25f)
        },
        animationSpec = if (reducedMotion) snap() else tween(140),
        label = "calib_border"
    )
    val fillRatioState = animateFloatAsState(
        targetValue = if (isPressing) (liveDeltaHpa / CALIBRATION_BAR_MAX_HPA).coerceIn(0f, 1f) else 0f,
        animationSpec = if (reducedMotion) snap() else spring(dampingRatio = 0.90f, stiffness = 900f),
        label = "calib_fill"
    )
    val thresholdRatioState = animateFloatAsState(
        targetValue = (activeThresholdHpa / CALIBRATION_BAR_MAX_HPA).coerceIn(0.05f, 0.95f),
        animationSpec = if (reducedMotion) snap() else spring(dampingRatio = 0.86f, stiffness = 700f),
        label = "calib_threshold"
    )

    val primaryColor = MiuixTheme.colorScheme.primary
    val trackColor = MiuixTheme.colorScheme.secondaryContainer
    val markerColor = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.65f)
    val peakDotColor = MiuixTheme.colorScheme.primary.copy(alpha = 0.55f)

    val peakMeetsCurrentThreshold = lastPeakDeltaHpa >= activeThresholdHpa
    val statusTitle = when {
        reachedThreshold -> "已达到触发阈值"
        isPressing -> "正在感应按压…"
        lastPeakDeltaHpa >= 0f && (lastPressTriggered || peakMeetsCurrentThreshold) -> "当前档位可触发"
        lastPeakDeltaHpa >= 0f -> "未达当前档位阈值"
        else -> "按住此处测试按压力度"
    }
    val readoutText = if (isPressing) {
        String.format(Locale.US, "+%.2f / %.2f hPa", liveDeltaHpa, activeThresholdHpa)
    } else if (lastPeakDeltaHpa >= 0f) {
        String.format(Locale.US, "峰值 +%.2f / %.2f hPa", lastPeakDeltaHpa, activeThresholdHpa)
    } else {
        String.format(Locale.US, "阈值 %.2f hPa", activeThresholdHpa)
    }
    val hintText = when {
        isPressing -> "持续用力按压屏幕并观察进度条越过刻度线"
        lastPeakDeltaHpa < 0f -> "手指按住此区域轻重施压，即可实时校准「轻按 / 标准 / 重按」"
        lastPeakDeltaHpa < 0.12f -> "气压几乎无变化，请用力按压屏幕中部，或确认机身气密性"
        peakMeetsCurrentThreshold && lastPeakDeltaHpa >= BarometerPressTracker.HEAVY_THRESHOLD_HPA ->
            "力度充足，三档均可稳定触发（防误触推荐「标准」或「重按」）"
        peakMeetsCurrentThreshold ->
            "上次峰值已超过当前刻度，可直接切换档位对比触发余量"
        lastPeakDeltaHpa >= BarometerPressTracker.LIGHT_THRESHOLD_HPA ->
            "上次峰值适配「轻按」，当前档位需稍加按压力度"
        else -> "未达当前阈值，可切换「轻按」或稍微加大按压力度"
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(CalibrationPadShape)
            .background(MiuixTheme.colorScheme.surfaceContainerHigh)
            .border(width = 1.dp, color = borderColor, shape = CalibrationPadShape)
            .pointerInput(startSampling, stopSampling) {
                val touchSlop = viewConfiguration.touchSlop
                awaitPointerEventScope {
                    while (true) {
                        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Main)
                        val downPos = down.position
                        startSampling()
                        try {
                            while (true) {
                                val event = awaitPointerEvent(pass = PointerEventPass.Main)
                                val changes = event.changes
                                val active = changes.firstOrNull { it.id == down.id }
                                if (active == null || !active.pressed || changes.count { it.pressed } > 1) {
                                    break
                                }
                                val dx = active.position.x - downPos.x
                                val dy = active.position.y - downPos.y
                                if (hypot(dx, dy) > touchSlop) {
                                    break
                                }
                            }
                        } finally {
                            stopSampling()
                        }
                    }
                }
            }
            .padding(horizontal = 12.dp, vertical = 11.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = statusTitle,
                style = MiuixTheme.textStyles.body2,
                fontWeight = FontWeight.Medium,
                color = if (reachedThreshold || (!isPressing && lastPeakDeltaHpa >= 0f && (lastPressTriggered || peakMeetsCurrentThreshold))) {
                    primaryColor
                } else {
                    MiuixTheme.colorScheme.onSurface
                }
            )
            Text(
                text = readoutText,
                style = MiuixTheme.textStyles.footnote1.copy(fontFeatureSettings = "tnum"),
                fontWeight = FontWeight.Medium,
                color = if (reachedThreshold) primaryColor else MiuixTheme.colorScheme.onSurfaceVariantSummary
            )
        }

        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(14.dp)
        ) {
            val barHeight = 6.dp.toPx()
            val barTop = (size.height - barHeight) * 0.5f
            val corner = CornerRadius(barHeight * 0.5f, barHeight * 0.5f)
            drawRoundRect(
                color = trackColor,
                topLeft = Offset(0f, barTop),
                size = Size(size.width, barHeight),
                cornerRadius = corner
            )
            val fillWidth = size.width * fillRatioState.value
            if (fillWidth > 0.5f) {
                drawRoundRect(
                    color = if (reachedThreshold) primaryColor else primaryColor.copy(alpha = 0.72f),
                    topLeft = Offset(0f, barTop),
                    size = Size(fillWidth.coerceAtMost(size.width), barHeight),
                    cornerRadius = corner
                )
            }
            if (!isPressing && lastPeakDeltaHpa > 0.01f) {
                val peakX = (size.width * (lastPeakDeltaHpa / CALIBRATION_BAR_MAX_HPA).coerceIn(0f, 1f))
                    .coerceIn(barHeight * 0.5f, size.width - barHeight * 0.5f)
                drawCircle(
                    color = peakDotColor,
                    radius = barHeight * 0.55f,
                    center = Offset(peakX, size.height * 0.5f)
                )
            }
            val tickX = size.width * thresholdRatioState.value
            drawLine(
                color = if (reachedThreshold) primaryColor else markerColor,
                start = Offset(tickX, 1.dp.toPx()),
                end = Offset(tickX, size.height - 1.dp.toPx()),
                strokeWidth = 2.dp.toPx(),
                cap = StrokeCap.Round
            )
        }

        Text(
            text = hintText,
            style = MiuixTheme.textStyles.footnote1.copy(lineHeight = 1.35.em),
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary
        )
    }
}
