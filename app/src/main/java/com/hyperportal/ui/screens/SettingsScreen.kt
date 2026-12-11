package com.hyperportal.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.hyperportal.core.PortalPrefs
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.preference.SwitchPreference

@Composable
fun SettingsScreen(contentPadding: PaddingValues) {
    val settings by PortalPrefs.settings.collectAsState()

    var baseUrl by remember(settings.aiBaseUrl) { mutableStateOf(settings.aiBaseUrl) }
    var apiKey by remember(settings.aiApiKey) { mutableStateOf(settings.aiApiKey) }
    var model by remember(settings.aiModel) { mutableStateOf(settings.aiModel) }
    var savedHint by remember { mutableStateOf(false) }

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
                    title = "突破 App 长按保存限制",
                    summary = "在小红书、微信等应用中直接读取内存 Bitmap / 文本",
                    checked = settings.bypassAppLongPressBlock,
                    onCheckedChange = { checked ->
                        PortalPrefs.update { it.copy(bypassAppLongPressBlock = checked) }
                    }
                )
                SwitchPreference(
                    title = "联动 HyperOS 原生传送门",
                    summary = "复用系统传送门 (com.miui.contentextension) 视图适配能力",
                    checked = settings.hookMiuiContentExtension,
                    onCheckedChange = { checked ->
                        PortalPrefs.update { it.copy(hookMiuiContentExtension = checked) }
                    }
                )
            }
        }

        item { SmallTitle(text = "多模态 AI 语义引擎（Stage 2）") }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                SwitchPreference(
                    title = "启用异步 AI 语义提纯与行动卡片",
                    summary = "自动识别多地址真实目的地、模糊购物需求及整屏截图解析",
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
                        onValueChange = { baseUrl = it; savedHint = false },
                        label = "OpenAI 兼容 Base URL",
                        modifier = Modifier.fillMaxWidth()
                    )
                    TextField(
                        value = model,
                        onValueChange = { model = it; savedHint = false },
                        label = "模型名称（如 gemini-2.5-flash / gpt-4o-mini / deepseek-chat）",
                        modifier = Modifier.fillMaxWidth()
                    )
                    TextField(
                        value = apiKey,
                        onValueChange = { apiKey = it; savedHint = false },
                        label = "API Key（留空则仅使用本地规则与离线启发式）",
                        modifier = Modifier.fillMaxWidth()
                    )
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
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(text = if (savedHint) "已保存配置" else "保存 AI 配置")
                    }
                }
            }
        }
    }
}
