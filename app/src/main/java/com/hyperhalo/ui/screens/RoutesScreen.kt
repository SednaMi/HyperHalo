package com.hyperhalo.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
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
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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
import com.hyperhalo.core.ProcessTextScanner
import com.hyperhalo.core.RouteRule
import com.hyperhalo.core.TargetKind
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

private const val HYPERHALO_AI_REGEX_RULE_GUIDE = """你是一个 Android 规则配置生成器。请根据我的需求，为 HyperHalo（任意门）生成可直接批量导入的自定义正则规则 JSON。

【输出要求】
1. 只输出合法的纯 JSON（可放在 ```json 代码块中，不要夹杂注释或多余解释），支持批量生成多条规则。
2. 最外层支持两种格式：
   - 仅导入正则/应用规则：JSON 数组 `[ RouteRule, ... ]`
   - 同时导入正则规则与网址清洗规则：JSON 对象 `{ "rules": [ RouteRule, ... ], "urlCleanRules": [ UrlCleanRule, ... ] }`

【RouteRule 字段说明（区分大小写）】
- id (String, 必填): 唯一英文标识，建议 `regex_` 开头（如 `"regex_bvid"`），同 id 导入时会覆盖更新。
- name (String, 必填): 侧边栏显示的简短名称（如 `"B站直达"`）。
- packageName (String, 必填): 目标 App 包名；若用默认浏览器打开网页可留空 `""`。
- category (枚举, 必填): 仅限以下 8 个值之一：
  `"NAVIGATION"` | `"TRAVEL"` | `"MEDIA"` | `"SHOPPING"` | `"FOOD"` | `"SEARCH"` | `"SOCIAL"` | `"AI"`
- schemeTemplate (String, 必填): 跳转 URL 或 App DeepLink 模板。
  - 支持占位符：`{0}` 完整正则匹配、`{1}`/`{2}` 对应正则捕获组、`{match}` 等价于 `extractGroup` 指定的组、`{q}` 同样等价于主提取组。
  - 若正则提取本身就是完整链接，可直接写 `"{0}"` 或 `"{1}"`。
- kind (枚举, 正则规则必填 `"REGEX"`): `"REGEX"`（正则直达）| `"APP"`（普通应用）。
- matchRegex (String, 正则规则必填): Kotlin/Java 正则表达式（匹配时自动忽略大小写；JSON 中反斜杠必须双写，如 `\\d`、`\\w`）。
- extractGroup (Int, 可选, 默认 0): `{match}` / `{q}` 对应的捕获组序号。
- hideWhenUnmatched (Boolean, 推荐 true): 为 `true` 时未命中正则在侧边栏隐藏，命中后自动置顶出现。
- openInFreeform (Boolean, 可选, 默认 true): 是否以 HyperOS 自由小窗拉起。
- supportsText (Boolean, 可选, 默认 true) / supportsImage (Boolean, 可选, 默认 false) / enabled (Boolean, 可选, 默认 true)。

【UrlCleanRule 字段说明（可选，用于清洗网址中的防和谐字符）】
- id (String, 必填): 唯一标识，如 `"clean_custom_1"`。
- name (String, 必填): 规则名称。
- pattern (String, 必填): Kotlin/Java 正则表达式。
- replacement (String, 可选, 默认 `""`): 替换文本。
- enabled (Boolean, 可选, 默认 true)。

【批量导入 JSON 示例】
```json
[
  {
    "id": "regex_bvid",
    "name": "B站视频直达",
    "packageName": "tv.danmaku.bili",
    "category": "MEDIA",
    "schemeTemplate": "bilibili://video/{0}",
    "kind": "REGEX",
    "matchRegex": "BV[0-9A-Za-z]{10}",
    "extractGroup": 0,
    "hideWhenUnmatched": true,
    "openInFreeform": true
  },
  {
    "id": "regex_github_repo",
    "name": "GitHub 仓库",
    "packageName": "",
    "category": "SEARCH",
    "schemeTemplate": "https://github.com/{1}/{2}",
    "kind": "REGEX",
    "matchRegex": "(?<![A-Za-z0-9_.-])([A-Za-z0-9_.-]{2,39})/([A-Za-z0-9_.-]{2,100})(?![A-Za-z0-9_.-])",
    "extractGroup": 0,
    "hideWhenUnmatched": true,
    "openInFreeform": true
  }
]
```

请根据我接下来描述的场景，生成符合以上规范的批量导入 JSON："""

@Composable
fun RoutesScreen(contentPadding: PaddingValues) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val settings by PortalPrefs.settings.collectAsState()
    val customRules by PortalPrefs.customRules.collectAsState()

    var installedPackages by remember { mutableStateOf<Set<String>>(emptySet()) }
    LaunchedEffect(context) {
        installedPackages = withContext(Dispatchers.IO) {
            runCatching {
                context.packageManager.getInstalledApplications(0).map { it.packageName }.toSet()
            }.getOrDefault(emptySet())
        }
    }

    var activeTab by remember { mutableStateOf(RoutesTab.SIDEBAR_ORDER) }

    var showEditor by remember { mutableStateOf(false) }
    var ruleName by remember { mutableStateOf("") }
    var rulePkg by remember { mutableStateOf("") }
    var ruleScheme by remember { mutableStateOf("") }
    var ruleMatchRegex by remember { mutableStateOf("") }
    var ruleExtractGroup by remember { mutableStateOf("0") }
    var ruleHideWhenUnmatched by remember { mutableStateOf(true) }
    var ruleOpenInFreeform by remember { mutableStateOf(true) }
    var selectedCategory by remember { mutableStateOf(IntentCategory.SEARCH) }
    var supportsImage by remember { mutableStateOf(false) }

    var showProcessTextPanel by remember { mutableStateOf(false) }
    var processTextScanTick by remember { mutableStateOf(0) }

    var showJsonPanel by remember { mutableStateOf(false) }
    var jsonText by remember { mutableStateOf("") }
    var statusMessage by remember { mutableStateOf<String?>(null) }

    val allRules = remember(customRules) { IntentRouter.builtInRules + customRules }
    val customIds = remember(customRules) { customRules.map { it.id }.toSet() }
    var discoveredProcessTextServices by remember {
        mutableStateOf<List<ProcessTextScanner.ProcessTextServiceInfo>>(emptyList())
    }
    LaunchedEffect(showProcessTextPanel, processTextScanTick, allRules) {
        discoveredProcessTextServices = if (showProcessTextPanel) {
            withContext(Dispatchers.IO) {
                ProcessTextScanner.scanAvailableServices(context, allRules)
            }
        } else {
            emptyList()
        }
    }
    val grouped = remember(allRules, installedPackages) {
        IntentCategory.entries.mapNotNull { cat ->
            val list = allRules.filter { it.category == cat }
                .sortedByDescending { it.packageName.isBlank() || it.packageName in installedPackages }
            if (list.isEmpty()) null else cat to list
        }
    }

    val orderedAllRules = remember(settings.ruleOrderIds, customRules) {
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
    val rowHeights = remember { HashMap<String, Float>() }
    var draggingRuleId by remember { mutableStateOf<String?>(null) }
    var dragOffsetY by remember { mutableFloatStateOf(0f) }

    LaunchedEffect(activeTab) {
        draggingRuleId = null
        dragOffsetY = 0f
    }
    DisposableEffect(Unit) {
        onDispose {
            draggingRuleId = null
            dragOffsetY = 0f
        }
    }

    val iconBitmaps = remember { mutableStateMapOf<String, ImageBitmap>() }
    val iconSizePx = with(density) { 36.dp.roundToPx() }
    LaunchedEffect(visibleOrderedRules, iconSizePx) {
        val loaded = withContext(Dispatchers.IO) {
            val out = LinkedHashMap<String, ImageBitmap>(visibleOrderedRules.size)
            for (rule in visibleOrderedRules) {
                val k = BuiltInRuleIcons.cacheKey(context, rule)
                if (k !in iconBitmaps) {
                    out[k] = BuiltInRuleIcons.loadRoundedIcon(context, rule, iconSizePx).asImageBitmap()
                }
            }
            out
        }
        if (loaded.isNotEmpty()) {
            iconBitmaps.putAll(loaded)
        }
    }

    LaunchedEffect(visibleOrderedRules) {
        if (draggingRuleId == null) {
            localOrder.clear()
            localOrder.addAll(visibleOrderedRules)
        }
    }

    val latestAllRuleIds = rememberUpdatedState(orderedAllRules.map { it.id })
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
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .animateItem(
                            fadeInSpec = tween(180),
                            placementSpec = tween(220),
                            fadeOutSpec = tween(140)
                        )
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = "按住右侧手柄上下拖动即可调整侧边栏上方应用顺序；「文字大爆炸」与「复制」已固定在侧边栏底部功能区，识别到网址、口令或地址时仍会智能临时置顶匹配应用。",
                            fontSize = 13.sp,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                        )
                        AnimatedVisibility(
                            visible = settings.ruleOrderIds.isNotEmpty(),
                            enter = expandVertically(tween(180)) + fadeIn(tween(160)),
                            exit = shrinkVertically(tween(160)) + fadeOut(tween(120))
                        ) {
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
                Box(
                    modifier = Modifier.animateItem(
                        fadeInSpec = tween(180),
                        placementSpec = tween(220),
                        fadeOutSpec = tween(140)
                    )
                ) {
                    SmallTitle(text = "侧边栏应用顺序（共 ${localOrder.size} 项）")
                }
            }

            item(key = "sort_list_card") {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .animateItem(
                            fadeInSpec = tween(180),
                            placementSpec = tween(220),
                            fadeOutSpec = tween(140)
                        )
                ) {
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
                                    val dragScale by animateFloatAsState(
                                        targetValue = if (isDragging) 1.02f else 1f,
                                        animationSpec = tween(130),
                                        label = "drag_scale"
                                    )
                                    val dragAlpha by animateFloatAsState(
                                        targetValue = if (isDragging) 0.94f else 1f,
                                        animationSpec = tween(130),
                                        label = "drag_alpha"
                                    )
                                    val dragBg by animateColorAsState(
                                        targetValue = if (isDragging) {
                                            MiuixTheme.colorScheme.primary.copy(alpha = 0.08f)
                                        } else {
                                            Color.Transparent
                                        },
                                        animationSpec = tween(130),
                                        label = "drag_bg"
                                    )
                                    val iconCacheKey = remember(rule.id, rule.packageName) {
                                        BuiltInRuleIcons.cacheKey(context, rule)
                                    }
                                    val iconBitmap = iconBitmaps[iconCacheKey] ?: remember(iconCacheKey, iconSizePx) {
                                        BuiltInRuleIcons.loadRoundedIcon(context, rule, iconSizePx).asImageBitmap()
                                    }
                                    val caps = buildList {
                                        if (rule.supportsText) add("文本")
                                        if (rule.supportsImage) add("图片")
                                        if (!rule.matchRegex.isNullOrBlank()) {
                                            add(if (rule.hideWhenUnmatched) "正则静默待命" else "正则直达")
                                        }
                                        if (rule.kind == TargetKind.PROCESS_TEXT) add("文本服务")
                                    }.joinToString(" · ")

                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .zIndex(if (isDragging) 1f else 0f)
                                            .onGloballyPositioned { coords ->
                                                rowHeights[rule.id] = coords.size.height.toFloat()
                                            }
                                            .graphicsLayer {
                                                translationY = if (isDragging) dragOffsetY else 0f
                                                scaleX = dragScale
                                                scaleY = dragScale
                                                alpha = dragAlpha
                                            }
                                            .background(dragBg)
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
                                                                val nextHeight = rowHeights[nextId]?.takeIf { it > 1f } ?: defaultRowHeightPx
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
                                                                val prevHeight = rowHeights[prevId]?.takeIf { it > 1f } ?: defaultRowHeightPx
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
            item(key = "custom_header") {
                Box(
                    modifier = Modifier.animateItem(
                        fadeInSpec = tween(180),
                        placementSpec = tween(220),
                        fadeOutSpec = tween(140)
                    )
                ) {
                    SmallTitle(text = "自定义应用与规则管理")
                }
            }

            item(key = "custom_card") {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .animateItem(
                            fadeInSpec = tween(180),
                            placementSpec = tween(220),
                            fadeOutSpec = tween(140)
                        )
                ) {
                    ArrowPreference(
                        title = if (showEditor) "收起新增目标" else "新增自定义目标 / 正则直达",
                        summary = "统一支持普通应用、正则直达（用 {q} / {1} 占位）与小窗设置",
                        onClick = { showEditor = !showEditor }
                    )

                    AnimatedVisibility(
                        visible = showEditor,
                        enter = expandVertically(tween(200)) + fadeIn(tween(180)),
                        exit = shrinkVertically(tween(180)) + fadeOut(tween(140))
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            TextField(
                                value = ruleName,
                                onValueChange = { ruleName = it },
                                label = "目标名称（如 豆瓣搜索 / 夸克网盘）",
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
                                label = "跳转模板（如 bilibili://video/{1} 或 douban://...?q={q}）",
                                modifier = Modifier.fillMaxWidth()
                            )
                            TextField(
                                value = ruleMatchRegex,
                                onValueChange = { ruleMatchRegex = it },
                                label = "匹配正则（可选，如 (BV[0-9A-Za-z]{10})；留空为常驻应用）",
                                modifier = Modifier.fillMaxWidth()
                            )
                            AnimatedVisibility(
                                visible = ruleMatchRegex.isNotBlank(),
                                enter = expandVertically(tween(180)) + fadeIn(tween(160)),
                                exit = shrinkVertically(tween(160)) + fadeOut(tween(120))
                            ) {
                                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    TextField(
                                        value = ruleExtractGroup,
                                        onValueChange = { ruleExtractGroup = it.filter { ch -> ch.isDigit() } },
                                        label = "提取正则分组序号（默认 0 为完整匹配，1 为首个括号组）",
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    SwitchPreference(
                                        title = "未命中时静默隐藏",
                                        summary = "平时不占侧边栏常驻位，仅文字命中正则时自动浮现并置顶",
                                        checked = ruleHideWhenUnmatched,
                                        onCheckedChange = { ruleHideWhenUnmatched = it }
                                    )
                                }
                            }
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
                                title = "以自由小窗拉起",
                                summary = "覆盖此目标的默认拉起方式",
                                checked = ruleOpenInFreeform,
                                onCheckedChange = { ruleOpenInFreeform = it }
                            )
                            SwitchPreference(
                                title = "支持图片直达（ACTION_SEND）",
                                checked = supportsImage,
                                onCheckedChange = { supportsImage = it }
                            )
                            Button(
                                onClick = {
                                    val regexTrimmed = ruleMatchRegex.trim()
                                    if (ruleName.isBlank() || ruleScheme.isBlank()) {
                                        statusMessage = "请填写目标名称与跳转模板"
                                    } else if (regexTrimmed.isNotEmpty() && runCatching { Regex(regexTrimmed) }.isFailure) {
                                        statusMessage = "正则表达式语法无效，请检查后重试"
                                    } else {
                                        val isRegexRule = regexTrimmed.isNotEmpty()
                                        val generatedId = if (isRegexRule) {
                                            "regex_${System.currentTimeMillis()}"
                                        } else {
                                            "custom_${System.currentTimeMillis()}"
                                        }
                                        PortalPrefs.addCustomRule(
                                            RouteRule(
                                                id = generatedId,
                                                name = ruleName,
                                                packageName = rulePkg,
                                                category = selectedCategory,
                                                schemeTemplate = ruleScheme,
                                                supportsText = true,
                                                supportsImage = supportsImage && !isRegexRule,
                                                kind = if (isRegexRule) TargetKind.REGEX else TargetKind.APP,
                                                matchRegex = regexTrimmed.ifEmpty { null },
                                                extractGroup = ruleExtractGroup.toIntOrNull() ?: 0,
                                                openInFreeform = ruleOpenInFreeform,
                                                hideWhenUnmatched = if (isRegexRule) ruleHideWhenUnmatched else false
                                            )
                                        )
                                        ruleName = ""
                                        rulePkg = ""
                                        ruleScheme = ""
                                        ruleMatchRegex = ""
                                        ruleExtractGroup = "0"
                                        ruleHideWhenUnmatched = true
                                        ruleOpenInFreeform = true
                                        supportsImage = false
                                        showEditor = false
                                        statusMessage = if (isRegexRule) "已添加正则直达目标" else "已添加自定义目标"
                                    }
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(text = "保存目标")
                            }
                        }
                    }

                    ArrowPreference(
                        title = if (showProcessTextPanel) "收起系统文本服务" else "添加系统文本服务（ACTION_PROCESS_TEXT）",
                        summary = "扫描已安装的翻译、词典等文本处理服务，拖词直达并支持自由小窗",
                        onClick = {
                            showProcessTextPanel = !showProcessTextPanel
                            if (showProcessTextPanel) {
                                processTextScanTick += 1
                            }
                        }
                    )

                    AnimatedVisibility(
                        visible = showProcessTextPanel,
                        enter = expandVertically(tween(200)) + fadeIn(tween(180)),
                        exit = shrinkVertically(tween(180)) + fadeOut(tween(140))
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            if (discoveredProcessTextServices.isEmpty()) {
                                Text(
                                    text = "未发现新的系统文本服务（已自动过滤与现有拖拽功能重复或已添加的项）。",
                                    fontSize = 12.sp,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                                )
                            } else {
                                discoveredProcessTextServices.forEach { svc ->
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = svc.label,
                                                fontSize = 14.sp,
                                                fontWeight = FontWeight.Medium,
                                                color = MiuixTheme.colorScheme.onSurface,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Text(
                                                text = "${svc.appName} · ${svc.packageName}",
                                                fontSize = 11.sp,
                                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                        Button(
                                            onClick = {
                                                PortalPrefs.addCustomRule(svc.toRouteRule())
                                                processTextScanTick += 1
                                                statusMessage = "已添加文本服务：${svc.label}"
                                            }
                                        ) {
                                            Text(text = "添加")
                                        }
                                    }
                                }
                            }
                            Button(
                                onClick = { processTextScanTick += 1 },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(text = "重新扫描系统文本服务")
                            }
                        }
                    }

                    ArrowPreference(
                        title = if (showJsonPanel) "收起 JSON 导入 / 导出" else "JSON 批量导入 / 导出",
                        summary = "统一分享自定义应用、正则直达、文本服务与网址清洗规则（当前 ${customRules.size} 条）",
                        onClick = {
                            showJsonPanel = !showJsonPanel
                            if (showJsonPanel && jsonText.isBlank()) {
                                jsonText = PortalPrefs.exportCustomRulesJson()
                            }
                        }
                    )

                    AnimatedVisibility(
                        visible = showJsonPanel,
                        enter = expandVertically(tween(200)) + fadeIn(tween(180)),
                        exit = shrinkVertically(tween(180)) + fadeOut(tween(140))
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                text = "支持直接粘贴纯 JSON 或 AI 输出的 ```json 代码块，点击下方按钮可一键复制给 AI 的完整正则规则规范说明。",
                                fontSize = 12.sp,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                            )
                            Button(
                                onClick = {
                                    val ok = runCatching {
                                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                        cm?.setPrimaryClip(
                                            ClipData.newPlainText("HyperHaloAiRegexGuide", HYPERHALO_AI_REGEX_RULE_GUIDE)
                                        )
                                        true
                                    }.getOrDefault(false)
                                    statusMessage = if (ok) {
                                        "已复制 AI 规则生成说明，直接发给 AI 即可生成批量导入 JSON"
                                    } else {
                                        "复制失败，请稍后重试"
                                    }
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(text = "复制 AI 正则规则说明（供 AI 批量生成）")
                            }
                            TextField(
                                value = jsonText,
                                onValueChange = { jsonText = it },
                                label = "自定义规则 JSON 数组或对象",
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
                                        val ok = runCatching {
                                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                            cm?.setPrimaryClip(ClipData.newPlainText("HyperHaloRules", exported))
                                            true
                                        }.getOrDefault(false)
                                        statusMessage = if (ok) {
                                            "已导出并复制到剪贴板"
                                        } else {
                                            "已导出到文本框，但复制到剪贴板失败（内容可能过大）"
                                        }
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

                    AnimatedVisibility(
                        visible = statusMessage != null,
                        enter = expandVertically(tween(160)) + fadeIn(tween(160)),
                        exit = shrinkVertically(tween(140)) + fadeOut(tween(120))
                    ) {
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
            }

            grouped.forEach { (category, rules) ->
                item(key = "header_${category.name}") {
                    Box(
                        modifier = Modifier.animateItem(
                            fadeInSpec = tween(180),
                            placementSpec = tween(220),
                            fadeOutSpec = tween(140)
                        )
                    ) {
                        SmallTitle(text = category.displayName)
                    }
                }
                item(key = "card_${category.name}") {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .animateItem(
                                fadeInSpec = tween(180),
                                placementSpec = tween(220),
                                fadeOutSpec = tween(140)
                            )
                            .animateContentSize(animationSpec = tween(200))
                    ) {
                        rules.forEach { rule ->
                            val enabled = rule.id !in settings.disabledRuleIds
                            val isCustom = rule.id in customIds
                            val installed = rule.packageName.isBlank() || rule.packageName in installedPackages
                            val statusTag = if (installed) "已安装" else "未安装"
                            val caps = buildList {
                                if (rule.supportsText) add("文本")
                                if (rule.supportsImage) add("图片")
                                if (!rule.matchRegex.isNullOrBlank()) {
                                    add(if (rule.hideWhenUnmatched) "正则静默待命" else "正则直达")
                                }
                                if (rule.kind == TargetKind.PROCESS_TEXT) add("文本服务")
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
