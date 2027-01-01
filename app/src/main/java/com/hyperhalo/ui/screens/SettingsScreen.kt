package com.hyperhalo.ui.screens

import android.content.Context
import android.content.Intent
import android.hardware.Sensor
import android.hardware.SensorManager
import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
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
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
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

private val BLACKLIST_PRESETS = listOf(
    "MT 管理器" to "bin.mt.plus",
    "MT 管理器 (Canary)" to "bin.mt.plus.canary",
    "王者荣耀" to "com.tencent.tmgp.sgame",
    "原神" to "com.miHoYo.Yuanshen",
    "和平精英" to "com.tencent.tmgp.pubgmhd",
    "崩坏：星穹铁道" to "com.miHoYo.hkrpg"
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    contentPadding: PaddingValues,
    scrollBehavior: ScrollBehavior
) {
    val context = LocalContext.current
    val layoutDirection = LocalLayoutDirection.current
    val settings by PortalPrefs.settings.collectAsState()
    val scope = rememberCoroutineScope()

    var checkingUpdate by remember { mutableStateOf(false) }
    var updateStatusText by remember { mutableStateOf<String?>(null) }
    var updateStatusError by remember { mutableStateOf(false) }
    var latestUpdateInfo by remember { mutableStateOf<UpdateInfo?>(null) }
    var logExportStatus by remember { mutableStateOf<String?>(null) }
    var logExportError by remember { mutableStateOf(false) }
    var exportingLog by remember { mutableStateOf(false) }

    var newBlacklistPkg by remember { mutableStateOf("") }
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

    LaunchedEffect(Unit) {
        FxRateCache.refreshIfNeeded(context, force = false)
            .onSuccess { ts ->
                val fmt = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault())
                fxStatusText = "汇率缓存已更新（${fmt.format(java.util.Date(ts))}）"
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
        item(key = "material_header") { SmallTitle(text = "外观与模糊材质") }

        item(key = "material_card") {
            Card(modifier = Modifier.fillMaxWidth()) {
                SwitchPreference(
                    title = "HyperLight 柔光玻璃（SFG）",
                    summary = "开启后联动 HyperLight SFG 自定义参数；关闭则跟随系统「材质风格」（柔光玻璃 / 轻透磨砂）",
                    checked = settings.useHyperLightSfg,
                    onCheckedChange = { checked ->
                        PortalPrefs.update { it.copy(useHyperLightSfg = checked) }
                        HyperMaterialHelper.reapplyForSettingsChange(context)
                    }
                )
            }
        }

        item(key = "fx_header") { SmallTitle(text = "顺手换算") }

        item(key = "fx_card") {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .animateContentSize(animationSpec = tween(180))
            ) {
                val selectedCurrencySummary = settings.targetCurrencies
                    .map { code ->
                        QuickConversionEngine.SUPPORTED_TARGET_CURRENCIES
                            .firstOrNull { it.first == code }?.second ?: code
                    }
                    .joinToString(" · ")
                    .ifBlank { "人民币 (CNY)" }
                ArrowPreference(
                    title = "换算目标货币",
                    summary = "$selectedCurrencySummary（最多选 2 种）",
                    onClick = { currencyPickerExpanded = !currencyPickerExpanded }
                )
                AnimatedVisibility(
                    visible = currencyPickerExpanded,
                    enter = expandVertically(tween(200)) + fadeIn(tween(160)),
                    exit = shrinkVertically(tween(160)) + fadeOut(tween(120))
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "点击切换顺手换算的目标货币（拖拽卡片上方气泡展示，最多 2 种）",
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
                    title = if (refreshingFx) "正在刷新汇率缓存…" else "静默更新离线汇率缓存",
                    summary = fxStatusText ?: "抓取时零网络请求；仅在此处或空闲时静默刷新基准汇率",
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

        item(key = "hooks_header") { SmallTitle(text = "底层 Hook 与抓取能力") }

        item(key = "hooks_card") {
            Card(modifier = Modifier.fillMaxWidth()) {
                SwitchPreference(
                    title = "联动小米原生传送门",
                    summary = "直接接收系统传送门 (com.miui.contentextension) 提取的文本与图片",
                    checked = settings.hookMiuiContentExtension,
                    onCheckedChange = { checked ->
                        PortalPrefs.update { it.copy(hookMiuiContentExtension = checked) }
                    }
                )
                SwitchPreference(
                    title = "解除系统传送门云控黑名单",
                    summary = "放开小米云控对部分应用的传送门屏蔽（仍遵守下方自定义防误触黑名单，重启传送门生效）",
                    checked = settings.bypassTaplusCloudBlacklist,
                    onCheckedChange = { checked ->
                        PortalPrefs.update { it.copy(bypassTaplusCloudBlacklist = checked) }
                    }
                )
                SwitchPreference(
                    title = "接管时自动关闭原生长按菜单",
                    summary = "关闭后不会发送返回键收起宿主应用的长按分享/操作菜单（适合短视频应用）",
                    checked = settings.autoDismissNativePopup,
                    onCheckedChange = { checked ->
                        PortalPrefs.update { it.copy(autoDismissNativePopup = checked) }
                    }
                )
                SwitchPreference(
                    title = "长按手势提示线识屏（接管小爱）",
                    summary = "长按底部小白条触发流光过渡并震动定格画面，划一道线即可自动框选卡片（保留双击与电源键呼出小爱）",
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
                    title = "重按屏幕快捷触发（实验性·气压计）",
                    summary = if (pressureSensor != null) {
                        "重按屏幕通过气压峰值触发识屏或直抓当前图文（已检测：${pressureSensor.name}；仅按住时短暂采样、不常驻耗电，仅支持 IP68 密封机型，首次启用需重启系统框架生效）"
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
                    enter = expandVertically(tween(180)) + fadeIn(tween(140)),
                    exit = shrinkVertically(tween(150)) + fadeOut(tween(120))
                ) {
                    val thresholdOptions = listOf(
                        com.hyperhalo.xposed.BarometerPressTracker.LIGHT_THRESHOLD_HPA to "轻按 (0.30 hPa)",
                        com.hyperhalo.xposed.BarometerPressTracker.DEFAULT_THRESHOLD_HPA to "标准 (0.45 hPa)",
                        com.hyperhalo.xposed.BarometerPressTracker.HEAVY_THRESHOLD_HPA to "重按 (0.70 hPa)"
                    )
                    val actionModeOptions = listOf(
                        com.hyperhalo.core.PortalPrefs.BAROMETER_MODE_REGION_CAPTURE to "呼出识屏框",
                        com.hyperhalo.core.PortalPrefs.BAROMETER_MODE_DIRECT_CAPTURE to "直抓当前图文（免长按）"
                    )
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "触发动作（直抓模式免长按，未命中或未勾选作用域时自动回退识屏框）",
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
                            text = "按压触发灵敏度（越低越容易触发，若易误触可调高）",
                            style = MiuixTheme.textStyles.footnote1.copy(lineHeight = 1.4.em),
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                        )
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            thresholdOptions.forEach { (value, label) ->
                                val selected = kotlin.math.abs(settings.barometerPressThresholdHpa - value) < 0.02f
                                SelectablePillChip(
                                    label = label,
                                    selected = selected,
                                    onClick = {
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
                SwitchPreference(
                    title = "应用内动图与图片抓取（GIF）",
                    summary = "在抖音、微信等已勾选作用域的应用中自动提取原版 GIF 动图，并支持长按横滑抓取",
                    checked = settings.bypassAppLongPressBlock,
                    onCheckedChange = { checked ->
                        PortalPrefs.update { it.copy(bypassAppLongPressBlock = checked) }
                    }
                )
            }
        }

        item(key = "blacklist_header") { SmallTitle(text = "防误触黑名单应用") }

        item(key = "blacklist_card") {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .animateContentSize(animationSpec = tween(180))
            ) {
                BLACKLIST_PRESETS.forEach { (appName, pkg) ->
                    SwitchPreference(
                        title = appName,
                        summary = pkg,
                        checked = pkg in settings.blacklistedPackages,
                        onCheckedChange = { checked ->
                            PortalPrefs.setPackageBlacklisted(pkg, checked)
                        }
                    )
                }

                customBlacklisted.forEach { pkg ->
                    SwitchPreference(
                        title = customAppLabels[pkg] ?: "已屏蔽应用",
                        summary = pkg,
                        checked = true,
                        onCheckedChange = { checked ->
                            PortalPrefs.setPackageBlacklisted(pkg, checked)
                        }
                    )
                }

                HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    TextField(
                        value = newBlacklistPkg,
                        onValueChange = { newBlacklistPkg = it },
                        label = "添加屏蔽包名（如 com.netease.cloudmusic）",
                        modifier = Modifier.fillMaxWidth()
                    )
                    Button(
                        onClick = {
                            if (newBlacklistPkg.isNotBlank()) {
                                PortalPrefs.setPackageBlacklisted(newBlacklistPkg, true)
                                newBlacklistPkg = ""
                            }
                        },
                        enabled = newBlacklistPkg.isNotBlank(),
                        colors = ButtonDefaults.buttonColorsPrimary(),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "加入防误触黑名单",
                            color = if (newBlacklistPkg.isNotBlank()) {
                                MiuixTheme.colorScheme.onPrimary
                            } else {
                                MiuixTheme.colorScheme.disabledOnPrimaryButton
                            }
                        )
                    }
                }
            }
        }

        item(key = "about_header") { SmallTitle(text = "关于与更新") }

        item(key = "about_card") {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .animateContentSize(animationSpec = tween(180))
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
                    enter = expandVertically(tween(180)) + fadeIn(tween(160)),
                    exit = shrinkVertically(tween(150)) + fadeOut(tween(120))
                ) {
                    val statusMsg = updateStatusText
                    if (statusMsg != null) {
                        Column(
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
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
                    summary = "一键打包设备信息、规则状态与最近运行日志，便于排查问题与反馈",
                    endActions = {
                        if (exportingLog) {
                            InfiniteProgressIndicator(modifier = Modifier.size(18.dp))
                        }
                    },
                    onClick = {
                        if (exportingLog) return@ArrowPreference
                        exportingLog = true
                        logExportError = false
                        logExportStatus = "正在打包运行日志..."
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
