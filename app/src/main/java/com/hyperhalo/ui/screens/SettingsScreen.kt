package com.hyperhalo.ui.screens

import android.content.Intent
import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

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
fun SettingsScreen(contentPadding: PaddingValues) {
    val context = LocalContext.current
    val settings by PortalPrefs.settings.collectAsState()
    val scope = rememberCoroutineScope()

    var checkingUpdate by remember { mutableStateOf(false) }
    var updateStatusText by remember { mutableStateOf<String?>(null) }
    var latestUpdateInfo by remember { mutableStateOf<UpdateInfo?>(null) }
    var logExportStatus by remember { mutableStateOf<String?>(null) }
    var exportingLog by remember { mutableStateOf(false) }

    var newBlacklistPkg by remember { mutableStateOf("") }
    var refreshingFx by remember { mutableStateOf(false) }
    var fxStatusText by remember { mutableStateOf<String?>(null) }
    var currencyPickerExpanded by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        FxRateCache.refreshIfNeeded(context, force = false)
            .onSuccess { ts ->
                val fmt = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault())
                fxStatusText = "汇率缓存已更新（${fmt.format(java.util.Date(ts))}）"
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
        item { SmallTitle(text = "外观与模糊材质") }

        item {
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

        item { SmallTitle(text = "顺手换算") }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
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
                AnimatedVisibility(visible = currencyPickerExpanded) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "点击切换顺手换算的目标货币（拖拽卡片上方气泡展示，最多 2 种）",
                            fontSize = 12.sp,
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

        item { SmallTitle(text = "底层 Hook 与抓取能力") }

        item {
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
                    title = "应用内动图与图片抓取（GIF）",
                    summary = "在抖音、QQ、TIM、微信等已勾选作用域的应用中自动提取原版 GIF 动图，并支持长按横滑抓取",
                    checked = settings.bypassAppLongPressBlock,
                    onCheckedChange = { checked ->
                        PortalPrefs.update { it.copy(bypassAppLongPressBlock = checked) }
                    }
                )
            }
        }

        item { SmallTitle(text = "防误触黑名单应用") }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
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

                val customBlacklisted = settings.blacklistedPackages
                    .filterNot { pkg -> BLACKLIST_PRESETS.any { it.second == pkg } }
                    .sorted()

                customBlacklisted.forEach { pkg ->
                    SwitchPreference(
                        title = "已屏蔽应用",
                        summary = pkg,
                        checked = true,
                        onCheckedChange = { checked ->
                            PortalPrefs.setPackageBlacklisted(pkg, checked)
                        }
                    )
                }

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
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(text = "加入防误触黑名单")
                    }
                }
            }
        }

        item { SmallTitle(text = "关于与更新") }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                ArrowPreference(
                    title = if (checkingUpdate) "正在检查更新…" else "检查更新",
                    summary = "当前版本 v${BuildConfig.VERSION_NAME}",
                    onClick = {
                        if (checkingUpdate) return@ArrowPreference
                        checkingUpdate = true
                        updateStatusText = "正在连接 GitHub Releases 检查更新…"
                        scope.launch {
                            try {
                                UpdateChecker.checkLatestRelease(forceRefresh = true)
                                    .onSuccess { info ->
                                        latestUpdateInfo = info
                                        updateStatusText = if (info.hasUpdate) {
                                            "发现新版本 v${info.latestVersion}"
                                        } else {
                                            "当前已是最新版本（v${info.latestVersion}）"
                                        }
                                    }
                                    .onFailure { err ->
                                        updateStatusText = "检查更新失败：${err.message ?: "请检查网络"}"
                                    }
                            } finally {
                                checkingUpdate = false
                            }
                        }
                    }
                )

                val statusMsg = updateStatusText
                if (statusMsg != null) {
                    Column(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = statusMsg,
                            fontSize = 12.sp,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary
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
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(text = "前往下载 v${info.latestVersion}")
                            }
                        }
                    }
                }

                ArrowPreference(
                    title = "导出运行日志",
                    summary = "一键打包设备信息、规则状态与最近运行日志，便于排查问题与反馈",
                    onClick = {
                        if (exportingLog) return@ArrowPreference
                        exportingLog = true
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
                                                logExportStatus = "已导出：${file.name}"
                                            }
                                            .onFailure { err ->
                                                logExportStatus = "调起分享失败：${err.message}"
                                            }
                                    }
                                    .onFailure { err ->
                                        logExportStatus = "导出日志失败：${err.message}"
                                    }
                            } finally {
                                exportingLog = false
                            }
                        }
                    }
                )

                logExportStatus?.let { logMsg ->
                    Text(
                        text = logMsg,
                        fontSize = 12.sp,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                    )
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
