package com.hyperhalo.ui.screens

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.hardware.Sensor
import android.hardware.SensorManager
import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import com.hyperhalo.BuildConfig
import com.hyperhalo.core.DiagnosticLogger
import com.hyperhalo.core.FxRateCache
import com.hyperhalo.core.HyperMaterialHelper
import com.hyperhalo.core.PortalPrefs
import com.hyperhalo.core.QuickConversionEngine
import com.hyperhalo.core.UpdateChecker
import com.hyperhalo.core.UpdateInfo
import com.hyperhalo.ui.components.SegmentedOptionRow
import com.hyperhalo.ui.components.SelectablePillChip
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
    scrollBehavior: ScrollBehavior
) {
    val context = LocalContext.current
    val layoutDirection = LocalLayoutDirection.current
    val haptic = LocalHapticFeedback.current
    val settings by PortalPrefs.settings.collectAsState()
    val scope = rememberCoroutineScope()
    val sectionSpring = remember {
        spring<IntSize>(dampingRatio = 0.86f, stiffness = Spring.StiffnessMediumLow)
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

    val pressureSensor = remember(context) {
        (context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager)
            ?.getDefaultSensor(Sensor.TYPE_PRESSURE)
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

    LaunchedEffect(Unit) {
        FxRateCache.refreshIfNeeded(context, force = false)
            .onSuccess { ts ->
                val fmt = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault())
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
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .animateContentSize(animationSpec = sectionSpring)
            ) {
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
                    enter = expandVertically(sectionSpring) + fadeIn(tween(180)),
                    exit = shrinkVertically(sectionSpring) + fadeOut(tween(130))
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
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .animateContentSize(animationSpec = sectionSpring)
            ) {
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
                    enter = expandVertically(sectionSpring) + fadeIn(tween(170)),
                    exit = shrinkVertically(sectionSpring) + fadeOut(tween(130))
                ) {
                    val thresholdOptions = remember {
                        listOf(
                            com.hyperhalo.xposed.BarometerPressTracker.LIGHT_THRESHOLD_HPA to "轻按",
                            com.hyperhalo.xposed.BarometerPressTracker.DEFAULT_THRESHOLD_HPA to "标准",
                            com.hyperhalo.xposed.BarometerPressTracker.HEAVY_THRESHOLD_HPA to "重按"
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
                    }?.first ?: com.hyperhalo.xposed.BarometerPressTracker.DEFAULT_THRESHOLD_HPA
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
                    }
                }
            }
        }

        item(key = "blacklist_header", contentType = "header") { SmallTitle(text = "防误触黑名单") }

        item(key = "blacklist_card", contentType = "card") {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .animateContentSize(animationSpec = sectionSpring)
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
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .animateContentSize(animationSpec = sectionSpring)
            ) {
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
                    enter = expandVertically(sectionSpring) + fadeIn(tween(160)),
                    exit = shrinkVertically(sectionSpring) + fadeOut(tween(120))
                ) {
                    val statusMsg = updateStatusText
                    if (statusMsg != null) {
                        Column(
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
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
                    enter = expandVertically(tween(160)) + fadeIn(tween(140)),
                    exit = shrinkVertically(tween(140)) + fadeOut(tween(120))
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
