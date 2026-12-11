package com.hyperportal.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hyperportal.core.IntentCategory
import com.hyperportal.core.IntentRouter
import com.hyperportal.core.PortalPrefs
import com.hyperportal.core.RouteRule
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
fun RoutesScreen(contentPadding: PaddingValues) {
    val context = LocalContext.current
    val settings by PortalPrefs.settings.collectAsState()
    val customRules by PortalPrefs.customRules.collectAsState()

    val installedPackages = remember(context) {
        runCatching {
            context.packageManager.getInstalledApplications(0).map { it.packageName }.toSet()
        }.getOrDefault(emptySet())
    }

    var showEditor by remember { mutableStateOf(false) }
    var ruleName by remember { mutableStateOf("") }
    var rulePkg by remember { mutableStateOf("") }
    var ruleScheme by remember { mutableStateOf("") }
    var selectedCategory by remember { mutableStateOf(IntentCategory.SEARCH) }
    var supportsImage by remember { mutableStateOf(false) }

    var showJsonPanel by remember { mutableStateOf(false) }
    var jsonText by remember { mutableStateOf("") }
    var statusMessage by remember { mutableStateOf<String?>(null) }

    val allRules = IntentRouter.builtInRules + customRules
    val customIds = customRules.map { it.id }.toSet()
    val grouped = IntentCategory.entries.mapNotNull { cat ->
        val list = allRules.filter { it.category == cat }
            .sortedByDescending { it.packageName.isBlank() || it.packageName in installedPackages }
        if (list.isEmpty()) null else cat to list
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            top = contentPadding.calculateTopPadding() + 8.dp,
            bottom = contentPadding.calculateBottomPadding() + 24.dp,
            start = 12.dp,
            end = 12.dp
        ),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item { SmallTitle(text = "自定义应用与规则管理") }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                ArrowPreference(
                    title = if (showEditor) "收起新增规则" else "新增自定义应用规则",
                    summary = "支持任意 Scheme 模板（用 {q} 占位内容）",
                    onClick = { showEditor = !showEditor }
                )

                if (showEditor) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        TextField(
                            value = ruleName,
                            onValueChange = { ruleName = it },
                            label = "规则名称（如 豆瓣搜索）",
                            modifier = Modifier.fillMaxWidth()
                        )
                        TextField(
                            value = rulePkg,
                            onValueChange = { rulePkg = it },
                            label = "目标应用包名（可留空，如 com.douban.frodo）",
                            modifier = Modifier.fillMaxWidth()
                        )
                        TextField(
                            value = ruleScheme,
                            onValueChange = { ruleScheme = it },
                            label = "Scheme 模板（如 douban://douban.com/search?q={q}）",
                            modifier = Modifier.fillMaxWidth()
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            IntentCategory.entries.forEach { cat ->
                                Button(onClick = { selectedCategory = cat }) {
                                    Text(
                                        text = if (selectedCategory == cat) "✓ ${cat.displayName}" else cat.displayName
                                    )
                                }
                            }
                        }
                        SwitchPreference(
                            title = "支持图片直达（ACTION_SEND）",
                            checked = supportsImage,
                            onCheckedChange = { supportsImage = it }
                        )
                        Button(
                            onClick = {
                                if (ruleName.isBlank() || ruleScheme.isBlank()) {
                                    statusMessage = "请填写规则名称与 Scheme 模板"
                                } else {
                                    val generatedId = "custom_${System.currentTimeMillis()}"
                                    PortalPrefs.addCustomRule(
                                        RouteRule(
                                            id = generatedId,
                                            name = ruleName,
                                            packageName = rulePkg,
                                            category = selectedCategory,
                                            schemeTemplate = ruleScheme,
                                            supportsText = true,
                                            supportsImage = supportsImage
                                        )
                                    )
                                    ruleName = ""
                                    rulePkg = ""
                                    ruleScheme = ""
                                    supportsImage = false
                                    showEditor = false
                                    statusMessage = "已添加自定义规则"
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(text = "保存自定义规则")
                        }
                    }
                }

                ArrowPreference(
                    title = if (showJsonPanel) "收起 JSON 导入 / 导出" else "JSON 批量导入 / 导出",
                    summary = "当前共有 ${customRules.size} 条自定义规则",
                    onClick = {
                        showJsonPanel = !showJsonPanel
                        if (showJsonPanel && jsonText.isBlank()) {
                            jsonText = PortalPrefs.exportCustomRulesJson()
                        }
                    }
                )

                if (showJsonPanel) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        TextField(
                            value = jsonText,
                            onValueChange = { jsonText = it },
                            label = "自定义规则 JSON 数组",
                            modifier = Modifier.fillMaxWidth()
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Button(
                                onClick = {
                                    val exported = PortalPrefs.exportCustomRulesJson()
                                    jsonText = exported
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                    cm?.setPrimaryClip(ClipData.newPlainText("HyperPortalRules", exported))
                                    statusMessage = "已导出并复制到剪贴板"
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(text = "导出并复制")
                            }
                            Button(
                                onClick = {
                                    PortalPrefs.importCustomRulesJson(jsonText)
                                        .onSuccess { count -> statusMessage = "成功导入 $count 条规则" }
                                        .onFailure { err -> statusMessage = "导入失败：${err.message}" }
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(text = "导入 JSON")
                            }
                        }
                    }
                }

                statusMessage?.let { msg ->
                    Text(
                        text = msg,
                        fontSize = 12.sp,
                        color = MiuixTheme.colorScheme.primary,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
                    )
                }
            }
        }

        grouped.forEach { (category, rules) ->
            item(key = "header_${category.name}") {
                SmallTitle(text = category.displayName)
            }
            item(key = "card_${category.name}") {
                Card(modifier = Modifier.fillMaxWidth()) {
                    rules.forEach { rule ->
                        val enabled = rule.id !in settings.disabledRuleIds
                        val isCustom = rule.id in customIds
                        val installed = rule.packageName.isBlank() || rule.packageName in installedPackages
                        val statusTag = if (installed) "已安装" else "未安装"
                        val caps = buildList {
                            if (rule.supportsText) add("文本")
                            if (rule.supportsImage) add("图片")
                        }.joinToString("/")

                        SwitchPreference(
                            title = if (isCustom) "${rule.name}（自定义）" else rule.name,
                            summary = "$statusTag · 支持 $caps · ${rule.packageName.ifBlank { "通用" }}",
                            checked = enabled,
                            onCheckedChange = { checked ->
                                PortalPrefs.toggleRule(rule.id, checked)
                            }
                        )
                        if (isCustom) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 16.dp, end = 16.dp, bottom = 10.dp),
                                horizontalArrangement = Arrangement.End
                            ) {
                                Button(onClick = {
                                    PortalPrefs.removeCustomRule(rule.id)
                                    statusMessage = "已删除自定义规则：${rule.name}"
                                }) {
                                    Text(text = "删除此规则")
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
