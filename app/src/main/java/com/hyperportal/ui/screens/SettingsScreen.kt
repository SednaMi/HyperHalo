package com.hyperportal.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hyperportal.core.AiAssistantEngine
import com.hyperportal.core.PortalPrefs
import kotlinx.coroutines.launch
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

@Composable
fun SettingsScreen(contentPadding: PaddingValues) {
    val settings by PortalPrefs.settings.collectAsState()
    val scope = rememberCoroutineScope()

    var baseUrl by remember(settings.aiBaseUrl) { mutableStateOf(settings.aiBaseUrl) }
    var apiKey by remember(settings.aiApiKey) { mutableStateOf(settings.aiApiKey) }
    var model by remember(settings.aiModel) { mutableStateOf(settings.aiModel) }
    var savedHint by remember { mutableStateOf(false) }
    var testStatus by remember { mutableStateOf<String?>(null) }
    var testing by remember { mutableStateOf(false) }
    var showAiAdvanced by remember { mutableStateOf(false) }

    var newBlacklistPkg by remember { mutableStateOf("") }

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
                    title = "备用：长按横滑突破保存限制",
                    summary = "在小红书、微信等应用中长按 0.4s 横滑直接抓内存图 / 动图 / 文本",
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

        item { SmallTitle(text = "云端 AI API（可选，默认关闭）") }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                ArrowPreference(
                    title = if (showAiAdvanced) "收起云端 API 配置" else "展开云端 API 配置（不填完全可用）",
                    summary = "无需 API 费用，直接把内容拖给侧边栏 Gemini / DeepSeek 即可",
                    onClick = { showAiAdvanced = !showAiAdvanced }
                )

                if (showAiAdvanced) {
                    SwitchPreference(
                        title = "启用异步 AI 语义提纯",
                        summary = "仅在填写 API Key 后生效",
                        checked = settings.aiEnabled,
                        onCheckedChange = { checked ->
                            PortalPrefs.update { it.copy(aiEnabled = checked) }
                        }
                    )
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        TextField(
                            value = baseUrl,
                            onValueChange = { baseUrl = it; savedHint = false; testStatus = null },
                            label = "OpenAI 兼容 Base URL",
                            modifier = Modifier.fillMaxWidth()
                        )
                        TextField(
                            value = model,
                            onValueChange = { model = it; savedHint = false; testStatus = null },
                            label = "模型名称",
                            modifier = Modifier.fillMaxWidth()
                        )
                        TextField(
                            value = apiKey,
                            onValueChange = { apiKey = it; savedHint = false; testStatus = null },
                            label = "API Key",
                            modifier = Modifier.fillMaxWidth()
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Button(
                                onClick = {
                                    PortalPrefs.update {
                                        it.copy(
                                            aiBaseUrl = baseUrl.trim(),
                                            aiModel = model.trim(),
                                            aiApiKey = apiKey.trim()
                                        )
                                    }
                                    savedHint = true
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(text = if (savedHint) "已保存" else "保存配置")
                            }
                            Button(
                                onClick = {
                                    if (testing) return@Button
                                    PortalPrefs.update {
                                        it.copy(
                                            aiBaseUrl = baseUrl.trim(),
                                            aiModel = model.trim(),
                                            aiApiKey = apiKey.trim()
                                        )
                                    }
                                    testing = true
                                    testStatus = "正在测试连接…"
                                    scope.launch {
                                        AiAssistantEngine.testConnection()
                                            .onSuccess { msg -> testStatus = msg }
                                            .onFailure { err -> testStatus = "连接失败：${err.message}" }
                                        testing = false
                                    }
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(text = if (testing) "测试中…" else "测试连接")
                            }
                        }
                        testStatus?.let { status ->
                            Text(
                                text = status,
                                fontSize = 12.sp,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                            )
                        }
                    }
                }
            }
        }
    }
}
