package com.hyperhalo.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.hyperhalo.core.IntentCategory
import com.hyperhalo.core.IntentRouter
import com.hyperhalo.core.PortalPrefs
import com.hyperhalo.core.RouteRule
import com.hyperhalo.ui.BuiltInRuleIcons
import com.hyperhalo.ui.components.SegmentedOptionRow
import com.hyperhalo.ui.components.SelectablePillChip
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

private enum class RoutesTab(val label: String) {
    SIDEBAR_ORDER("侧边栏排序"),
    RULES_AND_SWITCHES("规则与开关")
}

@Composable
fun RoutesScreen(contentPadding: PaddingValues) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val settings by PortalPrefs.settings.collectAsState()
    val customRules by PortalPrefs.customRules.collectAsState()

    val installedPackages = remember(context) {
        runCatching {
            context.packageManager.getInstalledApplications(0).map { it.packageName }.toSet()
        }.getOrDefault(emptySet())
    }

    var activeTab by remember { mutableStateOf(RoutesTab.SIDEBAR_ORDER) }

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

    val orderedAllRules = remember(settings.ruleOrderIds, customRules, settings.disabledRuleIds) {
        IntentRouter.orderedRules(settings.ruleOrderIds)
    }
    val visibleOrderedRules = remember(orderedAllRules, settings.disabledRuleIds, installedPackages) {
        orderedAllRules.filter { rule ->
            rule.id !in IntentRouter.pinnedTextActionIds &&
                rule.id !in settings.disabledRuleIds &&
                (rule.id in IntentRouter.alwaysAvailableIds ||
                    rule.packageName.isBlank() ||
                    rule.packageName in installedPackages)
        }
    }

    val localOrder = remember { mutableStateListOf<RouteRule>() }
    val rowHeights = remember { mutableStateMapOf<String, Float>() }
    var draggingRuleId by remember { mutableStateOf<String?>(null) }
    var dragOffsetY by remember { mutableFloatStateOf(0f) }

    LaunchedEffect(visibleOrderedRules) {
        if (draggingRuleId == null) {
            localOrder.clear()
            localOrder.addAll(visibleOrderedRules)
        }
    }

    val latestAllRuleIds = rememberUpdatedState(orderedAllRules.map { it.id })
    val iconSizePx = with(density) { 36.dp.roundToPx() }
    val defaultRowHeightPx = with(density) { 60.dp.toPx() }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        userScrollEnabled = draggingRuleId == null,
        contentPadding = PaddingValues(
            top = contentPadding.calculateTopPadding() + 8.dp,
            bottom = contentPadding.calculateBottomPadding() + 24.dp,
            start = 12.dp,
            end = 12.dp
        ),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item(key = "mode_switcher") {
            Card(modifier = Modifier.fillMaxWidth()) {
                SegmentedOptionRow(
                    options = RoutesTab.entries.map { it to it.label },
                    selected = activeTab,
                    onSelect = { activeTab = it },
                    modifier = Modifier.padding(10.dp)
                )
            }
        }

        if (activeTab == RoutesTab.SIDEBAR_ORDER) {
            item(key = "sort_tip_card") {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = "按住右侧手柄上下拖动即可调整侧边栏上方应用顺序；「文字大爆炸」与「复制」已固定在侧边栏底部功能区，识别到网址、口令或地址时仍会智能临时置顶匹配应用。",
                            fontSize = 13.sp,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                        )
                        if (settings.ruleOrderIds.isNotEmpty()) {
                            Button(
                                onClick = {
                                    PortalPrefs.resetRuleOrder()
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(text = "恢复默认顺序")
                            }
                        }
                    }
                }
            }

            item(key = "sort_list_header") {
                SmallTitle(text = "侧边栏应用顺序（共 ${localOrder.size} 项）")
            }

            item(key = "sort_list_card") {
                Card(modifier = Modifier.fillMaxWidth()) {
                    if (localOrder.isEmpty()) {
                        Text(
                            text = "暂无已启用且已安装的应用规则，请切换到「规则与开关」启用。",
                            fontSize = 13.sp,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            modifier = Modifier.padding(16.dp)
                        )
                    } else {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp)
                        ) {
                            localOrder.forEachIndexed { index, rule ->
                                key(rule.id) {
                                    val isDragging = draggingRuleId == rule.id
                                    val iconCacheKey = BuiltInRuleIcons.cacheKey(context, rule)
                                    val iconBitmap = remember(iconCacheKey, iconSizePx) {
                                        BuiltInRuleIcons.loadRoundedIcon(context, rule, iconSizePx)
                                            .asImageBitmap()
                                    }
                                    val caps = buildList {
                                        if (rule.supportsText) add("文本")
                                        if (rule.supportsImage) add("图片")
                                    }.joinToString("/")

                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .zIndex(if (isDragging) 1f else 0f)
                                            .onGloballyPositioned { coords ->
                                                rowHeights[rule.id] = coords.size.height.toFloat()
                                            }
                                            .graphicsLayer {
                                                translationY = if (isDragging) dragOffsetY else 0f
                                                scaleX = if (isDragging) 1.02f else 1f
                                                scaleY = if (isDragging) 1.02f else 1f
                                                alpha = if (isDragging) 0.94f else 1f
                                            }
                                            .background(
                                                if (isDragging) {
                                                    MiuixTheme.colorScheme.primary.copy(alpha = 0.08f)
                                                } else {
                                                    Color.Transparent
                                                }
                                            )
                                            .padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = "${index + 1}",
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                            textAlign = TextAlign.Center,
                                            modifier = Modifier.width(24.dp)
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Image(
                                            bitmap = iconBitmap,
                                            contentDescription = rule.name,
                                            modifier = Modifier.size(36.dp)
                                        )
                                        Spacer(modifier = Modifier.width(12.dp))
                                        Column(
                                            modifier = Modifier.weight(1f),
                                            verticalArrangement = Arrangement.spacedBy(2.dp)
                                        ) {
                                            Text(
                                                text = rule.name,
                                                fontSize = 15.sp,
                                                fontWeight = FontWeight.Medium,
                                                color = MiuixTheme.colorScheme.onSurface,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Text(
                                                text = caps.ifBlank { "通用" },
                                                fontSize = 12.sp,
                                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                        if (index > 0) {
                                            Box(
                                                modifier = Modifier
                                                    .clip(RoundedCornerShape(999.dp))
                                                    .background(MiuixTheme.colorScheme.primary.copy(alpha = 0.12f))
                                                    .clickable {
                                                        val currentIdx = localOrder.indexOfFirst { it.id == rule.id }
                                                        if (currentIdx > 0) {
                                                            val moved = localOrder.removeAt(currentIdx)
                                                            localOrder.add(0, moved)
                                                            PortalPrefs.updateRuleOrder(
                                                                localOrder.map { it.id },
                                                                latestAllRuleIds.value
                                                            )
                                                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                        }
                                                    }
                                                    .padding(horizontal = 10.dp, vertical = 5.dp),
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Text(
                                                    text = "置顶",
                                                    fontSize = 12.sp,
                                                    fontWeight = FontWeight.Medium,
                                                    color = MiuixTheme.colorScheme.primary
                                                )
                                            }
                                            Spacer(modifier = Modifier.width(4.dp))
                                        }
                                        Box(
                                            modifier = Modifier
                                                .width(44.dp)
                                                .height(44.dp)
                                                .pointerInput(Unit) {
                                                    detectDragGestures(
                                                        onDragStart = {
                                                            draggingRuleId = rule.id
                                                            dragOffsetY = 0f
                                                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                                        },
                                                        onDragEnd = {
                                                            if (draggingRuleId == rule.id) {
                                                                draggingRuleId = null
                                                                dragOffsetY = 0f
                                                                PortalPrefs.updateRuleOrder(
                                                                    localOrder.map { it.id },
                                                                    latestAllRuleIds.value
                                                                )
                                                            }
                                                        },
                                                        onDragCancel = {
                                                            if (draggingRuleId == rule.id) {
                                                                draggingRuleId = null
                                                                dragOffsetY = 0f
                                                                PortalPrefs.updateRuleOrder(
                                                                    localOrder.map { it.id },
                                                                    latestAllRuleIds.value
                                                                )
                                                            }
                                                        },
                                                        onDrag = { change, dragAmount ->
                                                            change.consume()
                                                            if (draggingRuleId != rule.id) return@detectDragGestures
                                                            dragOffsetY += dragAmount.y
                                                            var currentIndex = localOrder.indexOfFirst { it.id == rule.id }
                                                            while (currentIndex in 0 until localOrder.lastIndex) {
                                                                val nextId = localOrder[currentIndex + 1].id
                                                                val nextHeight = rowHeights[nextId] ?: defaultRowHeightPx
                                                                if (dragOffsetY > nextHeight * 0.5f) {
                                                                    val item = localOrder.removeAt(currentIndex)
                                                                    localOrder.add(currentIndex + 1, item)
                                                                    dragOffsetY -= nextHeight
                                                                    currentIndex += 1
                                                                    haptic.performHapticFeedback(
                                                                        HapticFeedbackType.TextHandleMove
                                                                    )
                                                                } else {
                                                                    break
                                                                }
                                                            }
                                                            while (currentIndex > 0) {
                                                                val prevId = localOrder[currentIndex - 1].id
                                                                val prevHeight = rowHeights[prevId] ?: defaultRowHeightPx
                                                                if (dragOffsetY < -prevHeight * 0.5f) {
                                                                    val item = localOrder.removeAt(currentIndex)
                                                                    localOrder.add(currentIndex - 1, item)
                                                                    dragOffsetY += prevHeight
                                                                    currentIndex -= 1
                                                                    haptic.performHapticFeedback(
                                                                        HapticFeedbackType.TextHandleMove
                                                                    )
                                                                } else {
                                                                    break
                                                                }
                                                            }
                                                        }
                                                    )
                                                },
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Text(
                                                text = "≡",
                                                fontSize = 20.sp,
                                                fontWeight = FontWeight.Medium,
                                                color = if (isDragging) {
                                                    MiuixTheme.colorScheme.primary
                                                } else {
                                                    MiuixTheme.colorScheme.onSurfaceVariantSummary
                                                }
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } else {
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
                                    SelectablePillChip(
                                        label = cat.displayName,
                                        selected = selectedCategory == cat,
                                        onClick = { selectedCategory = cat }
                                    )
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
                                        cm?.setPrimaryClip(ClipData.newPlainText("HyperHaloRules", exported))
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
                                summary = "$statusTag · 支持 $caps · ${
                                    when {
                                        rule.id in IntentRouter.pinnedTextActionIds -> "底部固定"
                                        rule.id in IntentRouter.alwaysAvailableIds -> "内置功能"
                                        else -> rule.packageName.ifBlank { "通用" }
                                    }
                                }",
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
}
