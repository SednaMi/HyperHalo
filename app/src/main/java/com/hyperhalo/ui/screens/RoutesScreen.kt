package com.hyperhalo.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.ApplicationInfo
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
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
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.zIndex
import com.hyperhalo.core.IntentCategory
import com.hyperhalo.core.IntentRouter
import com.hyperhalo.core.PortalPrefs
import com.hyperhalo.core.ProcessTextScanner
import com.hyperhalo.core.RegexRuleDescriber
import com.hyperhalo.core.RouteRule
import com.hyperhalo.core.RulesExportBundle
import com.hyperhalo.core.ShareTargetScanner
import com.hyperhalo.core.TargetKind
import com.hyperhalo.ui.BuiltInRuleIcons
import com.hyperhalo.ui.components.SearchClearButton
import com.hyperhalo.ui.components.SearchLeadingIcon
import com.hyperhalo.ui.components.SegmentedOptionRow
import com.hyperhalo.ui.components.SelectablePillChip
import com.hyperhalo.ui.components.StatusBadgeChip
import com.hyperhalo.ui.components.applePressScale
import com.hyperhalo.ui.theme.AppIcons
import com.hyperhalo.ui.theme.LocalReducedMotion
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic
import top.yukonga.miuix.kmp.window.WindowDialog

private enum class RoutesTab(val label: String) {
    SIDEBAR_ORDER("侧边栏排序"),
    RULES_AND_SWITCHES("应用与规则")
}

private enum class CustomEditorMode(val label: String) {
    WEB_SEARCH("网页直达"),
    INSTALLED_APP("已装应用"),
    ADVANCED_REGEX("高级正则")
}

private data class WebSearchPreset(
    val label: String,
    val name: String,
    val urlTemplate: String,
    val category: IntentCategory
)

private data class RegexPreset(
    val label: String,
    val name: String,
    val regex: String,
    val scheme: String,
    val pkg: String,
    val category: IntentCategory,
    val description: String
)

private data class PickerAppItem(
    val label: String,
    val packageName: String,
    val isShareable: Boolean
)

private val WEB_SEARCH_PRESETS = listOf(
    WebSearchPreset("豆瓣", "豆瓣搜索", "https://www.douban.com/search?q={q}", IntentCategory.MEDIA),
    WebSearchPreset("小红书", "小红书网页", "https://www.xiaohongshu.com/search_result?keyword={q}", IntentCategory.SOCIAL),
    WebSearchPreset("知乎", "知乎搜索", "https://www.zhihu.com/search?q={q}", IntentCategory.SEARCH),
    WebSearchPreset("维基百科", "维基百科", "https://zh.wikipedia.org/wiki/Special:Search?search={q}", IntentCategory.SEARCH),
    WebSearchPreset("GitHub", "GitHub 搜索", "https://github.com/search?q={q}", IntentCategory.SEARCH)
)

private val REGEX_PRESETS = listOf(
    RegexPreset(
        label = "B站 BV 号",
        name = "B站视频直达",
        regex = "BV[0-9A-Za-z]{10}",
        scheme = "bilibili://video/{0}",
        pkg = "tv.danmaku.bili",
        category = IntentCategory.MEDIA,
        description = "识别文字里的 B 站 BV 号并直接打开视频"
    ),
    RegexPreset(
        label = "GitHub 仓库",
        name = "GitHub 仓库",
        regex = "(?<![A-Za-z0-9_.-])([A-Za-z0-9_.-]{2,39})/([A-Za-z0-9_.-]{2,100})(?![A-Za-z0-9_.-])",
        scheme = "https://github.com/{1}/{2}",
        pkg = "",
        category = IntentCategory.SEARCH,
        description = "识别 owner/repo 格式并直接打开 GitHub 仓库"
    )
)

private const val HYPERHALO_AI_REGEX_RULE_GUIDE = """你是一个 Android 规则配置生成器。请根据我的需求，为 HyperHalo（任意门）生成可直接批量导入的自定义规则 JSON。

【输出要求】
1. 只输出合法的纯 JSON（可放在 ```json 代码块中，不要夹杂注释或多余解释），支持批量生成多条规则。
2. 最外层支持两种格式：
   - 仅导入应用/正则规则：JSON 数组 `[ RouteRule, ... ]`
   - 同时导入规则与网址清洗规则：JSON 对象 `{ "rules": [ RouteRule, ... ], "urlCleanRules": [ UrlCleanRule, ... ] }`

【RouteRule 字段说明（区分大小写）】
- id (String, 必填): 唯一英文标识，建议 `regex_` 或 `custom_` 开头，同 id 导入时会覆盖更新。
- name (String, 必填): 侧边栏显示的简短名称（如 `"B站直达"`）。
- packageName (String, 必填): 目标 App 包名；用浏览器打开网页可留空 `""`。
- category (枚举, 必填): 仅限以下 8 个值之一：
  `"NAVIGATION"` | `"TRAVEL"` | `"MEDIA"` | `"SHOPPING"` | `"FOOD"` | `"SEARCH"` | `"SOCIAL"` | `"AI"`
- schemeTemplate (String, 必填): 跳转 URL、App DeepLink 模板，或 `"action://share"`（直接系统分享到指定包名）。
  - 占位符：`{0}` 完整正则匹配、`{1}`/`{2}` 正则捕获组、`{q}` 查询文本或主提取组。
- kind (枚举): `"REGEX"`（正则直达）| `"APP"`（普通应用/网页搜索）。
- matchRegex (String, 正则规则必填): Kotlin/Java 正则表达式（忽略大小写；JSON 中反斜杠需双写）。
- extractGroup (Int, 可选, 默认 0): `{q}` 对应的捕获组序号。
- hideWhenUnmatched (Boolean, 正则规则推荐 true): 未命中时在侧边栏隐藏，命中后自动置顶。
- openInFreeform (Boolean, 可选, 默认 true): 是否以 HyperOS 自由小窗拉起。
- description (String, 推荐填写): 一句话中文说明。
- supportsText (Boolean, 默认 true) / supportsImage (Boolean, 默认 false) / enabled (Boolean, 默认 true)。

【UrlCleanRule 字段说明（可选）】
- id (String, 必填) / name (String, 必填) / pattern (String, 必填) / replacement (String, 默认 `""`) / description (String) / enabled (Boolean, 默认 true)。

请根据我接下来描述的场景，生成符合以上规范的批量导入 JSON："""

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RoutesScreen(
    contentPadding: PaddingValues,
    scrollBehavior: ScrollBehavior,
    isActive: Boolean = true,
    scrollToTopTrigger: Int = 0
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
    val haptic = LocalHapticFeedback.current
    val reducedMotion = LocalReducedMotion.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val settings by PortalPrefs.settings.collectAsState()
    val customRules by PortalPrefs.customRules.collectAsState()
    val urlCleanRules by PortalPrefs.urlCleanRules.collectAsState()

    val routesTabOptions = remember { RoutesTab.entries.map { it to it.label } }
    val editorModeOptions = remember { CustomEditorMode.entries.map { it to it.label } }
    val itemFadeInSpec = remember(reducedMotion) { if (reducedMotion) snap<Float>() else tween(180) }
    val itemFadeOutSpec = remember(reducedMotion) { if (reducedMotion) snap<Float>() else tween(130) }
    val itemPlaceSpec = remember(reducedMotion) {
        if (reducedMotion) snap<IntOffset>() else spring(dampingRatio = 0.86f, stiffness = 650f)
    }
    val cardSizeSpec = remember(reducedMotion) {
        if (reducedMotion) snap<IntSize>() else tween(180)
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

    var hasVisitedRoutes by remember { mutableStateOf(isActive) }
    LaunchedEffect(isActive) {
        if (isActive) hasVisitedRoutes = true
    }

    var installedPackages by remember { mutableStateOf<Set<String>>(emptySet()) }
    var discoveredShareApps by remember {
        mutableStateOf<List<ShareTargetScanner.DiscoveredShareApp>>(emptyList())
    }
    var pickerApps by remember { mutableStateOf<List<PickerAppItem>>(emptyList()) }

    LaunchedEffect(context, hasVisitedRoutes) {
        if (!hasVisitedRoutes) return@LaunchedEffect
        val (pkgs, shareApps, appsForPicker) = withContext(Dispatchers.IO) {
            val pm = context.packageManager
            val appInfos = runCatching { pm.getInstalledApplications(0) }.getOrDefault(emptyList())
            val installed = appInfos.map { it.packageName }.toSet()
            val scanned = runCatching { ShareTargetScanner.scanNow(context).apps }.getOrDefault(emptyList())
            val sharePkgSet = scanned.map { it.packageName }.toSet()
            val pickList = appInfos
                .filter { info ->
                    info.packageName != context.packageName &&
                        (info.packageName in sharePkgSet ||
                            (info.flags and ApplicationInfo.FLAG_SYSTEM) == 0 ||
                            pm.getLaunchIntentForPackage(info.packageName) != null)
                }
                .map { info ->
                    PickerAppItem(
                        label = runCatching { pm.getApplicationLabel(info).toString() }.getOrDefault(info.packageName),
                        packageName = info.packageName,
                        isShareable = info.packageName in sharePkgSet
                    )
                }
                .sortedWith(compareByDescending<PickerAppItem> { it.isShareable }.thenBy { it.label.lowercase() })
            Triple(installed, scanned, pickList)
        }
        installedPackages = pkgs
        discoveredShareApps = shareApps
        pickerApps = appsForPicker
    }
    val shareAppsByPkg = remember(discoveredShareApps) {
        discoveredShareApps.associateBy { it.packageName }
    }

    var activeTab by remember { mutableStateOf(RoutesTab.SIDEBAR_ORDER) }

    // Guided custom-rule editor dialog state (supports both create and edit).
    var showCustomDialog by remember { mutableStateOf(false) }
    var editingRuleId by remember { mutableStateOf<String?>(null) }
    var editorMode by remember { mutableStateOf(CustomEditorMode.WEB_SEARCH) }
    var editorName by remember { mutableStateOf("") }
    var editorPkg by remember { mutableStateOf("") }
    var editorScheme by remember { mutableStateOf("") }
    var editorRegex by remember { mutableStateOf("") }
    var editorDescription by remember { mutableStateOf("") }
    var editorExtractGroup by remember { mutableStateOf("0") }
    var editorHideWhenUnmatched by remember { mutableStateOf(true) }
    var editorFreeform by remember { mutableStateOf(true) }
    var editorCategory by remember { mutableStateOf(IntentCategory.SEARCH) }
    var editorSupportsText by remember { mutableStateOf(true) }
    var editorSupportsImage by remember { mutableStateOf(false) }
    var editorShowAdvancedMore by remember { mutableStateOf(false) }
    var editorAppQuery by remember { mutableStateOf("") }
    var editorError by remember { mutableStateOf<String?>(null) }

    // Auxiliary dialogs.
    var showProcessTextDialog by remember { mutableStateOf(false) }
    var processTextScanTick by remember { mutableStateOf(0) }
    var showCapabilitiesDialog by remember { mutableStateOf(false) }
    var showExportDialog by remember { mutableStateOf(false) }
    var pendingImportBundle by remember { mutableStateOf<RulesExportBundle?>(null) }
    var pendingDeleteRule by remember { mutableStateOf<RouteRule?>(null) }

    // Built-in apps filter state.
    var onlyInstalledFilter by remember { mutableStateOf(true) }
    var selectedCategoryFilter by remember { mutableStateOf<IntentCategory?>(null) }
    var builtInSearchQuery by remember { mutableStateOf("") }

    var statusMessage by remember { mutableStateOf<String?>(null) }
    var statusIsError by remember { mutableStateOf(false) }

    LaunchedEffect(statusMessage, statusIsError) {
        val current = statusMessage ?: return@LaunchedEffect
        if (!statusIsError) {
            delay(3600L)
            if (statusMessage == current) {
                statusMessage = null
            }
        }
    }

    fun openNewCustomDialog(initialMode: CustomEditorMode = CustomEditorMode.WEB_SEARCH) {
        editingRuleId = null
        editorMode = initialMode
        editorName = ""
        editorPkg = ""
        editorScheme = ""
        editorRegex = ""
        editorDescription = ""
        editorExtractGroup = "0"
        editorHideWhenUnmatched = true
        editorFreeform = true
        editorCategory = if (initialMode == CustomEditorMode.INSTALLED_APP) IntentCategory.SOCIAL else IntentCategory.SEARCH
        editorSupportsText = true
        editorSupportsImage = initialMode == CustomEditorMode.INSTALLED_APP
        editorShowAdvancedMore = false
        editorAppQuery = ""
        editorError = null
        showCustomDialog = true
    }

    fun openEditCustomDialog(rule: RouteRule) {
        editingRuleId = rule.id
        editorMode = when {
            rule.kind == TargetKind.REGEX || !rule.matchRegex.isNullOrBlank() -> CustomEditorMode.ADVANCED_REGEX
            rule.schemeTemplate == "action://share" || rule.schemeTemplate == "action://share_text" -> CustomEditorMode.INSTALLED_APP
            else -> CustomEditorMode.WEB_SEARCH
        }
        editorName = rule.name
        editorPkg = rule.packageName
        editorScheme = rule.schemeTemplate
        editorRegex = rule.matchRegex.orEmpty()
        editorDescription = rule.description
        editorExtractGroup = rule.extractGroup.toString()
        editorHideWhenUnmatched = rule.hideWhenUnmatched
        editorFreeform = rule.openInFreeform ?: true
        editorCategory = rule.category
        editorSupportsText = rule.supportsText
        editorSupportsImage = rule.supportsImage
        editorShowAdvancedMore = false
        editorAppQuery = ""
        editorError = null
        showCustomDialog = true
    }

    fun tryOpenImportPreview(rawText: String, emptyMsg: String) {
        if (rawText.isBlank()) {
            statusIsError = true
            statusMessage = emptyMsg
            return
        }
        PortalPrefs.parseCustomRulesJson(rawText)
            .onSuccess { bundle ->
                pendingImportBundle = bundle
                statusMessage = null
            }
            .onFailure { err ->
                statusIsError = true
                statusMessage = "未识别到有效配置：${err.message ?: "格式不正确"}"
            }
    }

    val openJsonFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val content = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                }.getOrNull()
            }
            if (content == null) {
                statusIsError = true
                statusMessage = "读取文件失败，请重新选择 .json 文件"
            } else {
                tryOpenImportPreview(content, "选中的文件为空")
            }
        }
    }

    val createJsonFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val exported = PortalPrefs.exportCustomRulesJson()
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openOutputStream(uri)?.bufferedWriter()?.use { it.write(exported) }
                    true
                }.getOrDefault(false)
            }
            statusIsError = !ok
            statusMessage = if (ok) "配置已导出保存为文件" else "保存文件失败，请重试"
        }
    }

    val allRules = remember(customRules, discoveredShareApps) {
        IntentRouter.allRules(discoveredShareApps)
    }
    val customIds = remember(customRules) { customRules.map { it.id }.toSet() }
    var discoveredProcessTextServices by remember {
        mutableStateOf<List<ProcessTextScanner.ProcessTextServiceInfo>>(emptyList())
    }
    LaunchedEffect(showProcessTextDialog, processTextScanTick, allRules) {
        discoveredProcessTextServices = if (showProcessTextDialog) {
            withContext(Dispatchers.IO) {
                ProcessTextScanner.scanAvailableServices(context, allRules)
            }
        } else {
            emptyList()
        }
    }

    val builtInRegexRules = remember(allRules, customIds, installedPackages) {
        allRules.filter { it.kind == TargetKind.REGEX && it.id !in customIds }
            .sortedByDescending { it.packageName.isBlank() || it.packageName in installedPackages }
    }
    val builtInAppRules = remember(allRules, customIds, installedPackages) {
        allRules.filter { it.kind != TargetKind.REGEX && it.id !in customIds }
            .sortedWith(
                compareByDescending<RouteRule> { it.packageName.isBlank() || it.packageName in installedPackages }
                    .thenBy { it.category.ordinal }
                    .thenBy { it.name.lowercase() }
            )
    }
    val installedBuiltInCount = remember(builtInAppRules, installedPackages) {
        builtInAppRules.count { it.packageName.isBlank() || it.packageName in installedPackages }
    }
    val filteredBuiltInApps = remember(
        builtInAppRules,
        onlyInstalledFilter,
        selectedCategoryFilter,
        builtInSearchQuery,
        installedPackages
    ) {
        val q = builtInSearchQuery.trim()
        builtInAppRules.filter { rule ->
            val installedOk = !onlyInstalledFilter ||
                rule.packageName.isBlank() ||
                rule.packageName in installedPackages
            val catOk = selectedCategoryFilter == null || rule.category == selectedCategoryFilter
            val queryOk = q.isEmpty() ||
                rule.name.contains(q, ignoreCase = true) ||
                rule.category.displayName.contains(q, ignoreCase = true)
            installedOk && catOk && queryOk
        }
    }

    val orderedAllRules = remember(settings.ruleOrderIds, customRules, discoveredShareApps) {
        IntentRouter.orderedRules(settings.ruleOrderIds, discoveredShareApps)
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
    var dragSettling by remember { mutableStateOf(false) }
    val settleAnim = remember { Animatable(0f) }
    var dragPointerWindowY by remember { mutableFloatStateOf(-1f) }
    var listTopWindowY by remember { mutableFloatStateOf(0f) }
    var listBottomWindowY by remember { mutableFloatStateOf(0f) }
    val settleJobHolder = remember { arrayOfNulls<Job>(1) }
    val fallbackRowHeightPx = with(density) { 60.dp.toPx() }

    fun reorderDraggedRow(ruleId: String) {
        var currentIndex = localOrder.indexOfFirst { it.id == ruleId }
        while (currentIndex in 0 until localOrder.lastIndex) {
            val nextHeight = rowHeights[localOrder[currentIndex + 1].id]?.takeIf { it > 1f } ?: fallbackRowHeightPx
            if (dragOffsetY > nextHeight * 0.5f) {
                val item = localOrder.removeAt(currentIndex)
                localOrder.add(currentIndex + 1, item)
                dragOffsetY -= nextHeight
                currentIndex += 1
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            } else {
                break
            }
        }
        while (currentIndex > 0) {
            val prevHeight = rowHeights[localOrder[currentIndex - 1].id]?.takeIf { it > 1f } ?: fallbackRowHeightPx
            if (dragOffsetY < -prevHeight * 0.5f) {
                val item = localOrder.removeAt(currentIndex)
                localOrder.add(currentIndex - 1, item)
                dragOffsetY += prevHeight
                currentIndex -= 1
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            } else {
                break
            }
        }
    }

    fun settleDraggedRow(ruleId: String, allRuleIds: List<String>, performHaptic: Boolean) {
        if (draggingRuleId != ruleId) return
        val fromY = dragOffsetY
        dragSettling = true
        dragPointerWindowY = -1f
        if (performHaptic) {
            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        }
        PortalPrefs.updateRuleOrder(
            localOrder.map { it.id },
            allRuleIds
        )
        settleJobHolder[0]?.cancel()
        settleJobHolder[0] = scope.launch {
            if (reducedMotion) {
                settleAnim.snapTo(0f)
            } else {
                settleAnim.snapTo(fromY)
                settleAnim.animateTo(
                    targetValue = 0f,
                    animationSpec = spring(
                        dampingRatio = 0.86f,
                        stiffness = Spring.StiffnessMedium
                    )
                )
            }
            if (draggingRuleId == ruleId && dragSettling) {
                dragOffsetY = 0f
                dragSettling = false
                draggingRuleId = null
            }
        }
    }

    LaunchedEffect(activeTab) {
        settleJobHolder[0]?.cancel()
        settleJobHolder[0] = null
        settleAnim.snapTo(0f)
        draggingRuleId = null
        dragOffsetY = 0f
        dragSettling = false
        dragPointerWindowY = -1f
    }
    DisposableEffect(Unit) {
        onDispose {
            settleJobHolder[0]?.cancel()
            settleJobHolder[0] = null
            draggingRuleId = null
            dragOffsetY = 0f
            dragSettling = false
        }
    }

    val edgeZonePx = with(density) { 64.dp.toPx() }
    val autoScrollSpeedPxPerSec = with(density) { 540.dp.toPx() }
    LaunchedEffect(draggingRuleId, dragSettling) {
        if (draggingRuleId == null || dragSettling) return@LaunchedEffect
        var lastFrameNanos = 0L
        while (draggingRuleId != null && !dragSettling) {
            val frameNanos = withFrameNanos { it }
            val dtSec = if (lastFrameNanos == 0L) {
                0f
            } else {
                ((frameNanos - lastFrameNanos) / 1_000_000_000f).coerceIn(0f, 0.05f)
            }
            lastFrameNanos = frameNanos
            val py = dragPointerWindowY
            if (dtSec > 0f && py >= 0f && listBottomWindowY > listTopWindowY) {
                val delta = when {
                    py < listTopWindowY + edgeZonePx -> -autoScrollSpeedPxPerSec * dtSec
                    py > listBottomWindowY - edgeZonePx -> autoScrollSpeedPxPerSec * dtSec
                    else -> 0f
                }
                if (delta != 0f) {
                    val consumed = listState.scrollBy(delta)
                    if (consumed != 0f) {
                        dragOffsetY += consumed
                        draggingRuleId?.let { reorderDraggedRow(it) }
                    }
                }
            }
        }
    }

    val iconBitmaps = remember { mutableStateMapOf<String, ImageBitmap>() }
    val iconSizePx = with(density) { 36.dp.roundToPx() }
    val iconRulesToLoad = remember(activeTab, visibleOrderedRules, filteredBuiltInApps) {
        if (activeTab == RoutesTab.SIDEBAR_ORDER) visibleOrderedRules else filteredBuiltInApps
    }
    LaunchedEffect(iconRulesToLoad, iconSizePx, hasVisitedRoutes) {
        if (!hasVisitedRoutes) return@LaunchedEffect
        val existingIds = iconBitmaps.keys.toHashSet()
        val loaded = withContext(Dispatchers.IO) {
            val out = LinkedHashMap<String, ImageBitmap>(iconRulesToLoad.size)
            for (rule in iconRulesToLoad) {
                if (rule.id in existingIds) continue
                val fastKey = BuiltInRuleIcons.fastCacheKey(rule)
                val lruHit = BuiltInRuleIcons.getCachedImageBitmap(fastKey, iconSizePx)
                if (lruHit != null) {
                    out[rule.id] = lruHit
                    continue
                }
                val (_, img) = BuiltInRuleIcons.getOrLoadImageBitmap(context, rule, iconSizePx)
                out[rule.id] = img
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

    val orderedAllRuleIds = remember(orderedAllRules) { orderedAllRules.map { it.id } }
    val latestAllRuleIds = rememberUpdatedState(orderedAllRuleIds)
    val dialogInsideMargin = remember { PaddingValues(horizontal = 0.dp, vertical = 10.dp) }

    // 1. Delete confirmation dialog
    WindowDialog(
        show = pendingDeleteRule != null,
        title = "删除自定义规则",
        summary = pendingDeleteRule?.let { "确定要删除「${it.name}」吗？删除后无法撤销。" }.orEmpty(),
        onDismissRequest = { pendingDeleteRule = null }
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Button(
                onClick = { pendingDeleteRule = null },
                modifier = Modifier.weight(1f)
            ) {
                Text(text = "取消")
            }
            Button(
                onClick = {
                    val target = pendingDeleteRule
                    pendingDeleteRule = null
                    if (target != null) {
                        PortalPrefs.removeCustomRule(target.id)
                        statusIsError = false
                        statusMessage = "已删除：${target.name}"
                    }
                },
                colors = ButtonDefaults.buttonColors(color = MiuixTheme.colorScheme.errorContainer),
                modifier = Modifier.weight(1f)
            ) {
                Text(text = "确认删除", color = MiuixTheme.colorScheme.onErrorContainer)
            }
        }
    }

    // 2. Guided Custom Target / Rule Dialog (3 modes: Web Search, Installed App, Advanced Regex)
    WindowDialog(
        show = showCustomDialog,
        title = if (editingRuleId == null) "添加自定义目标" else "编辑自定义目标",
        onDismissRequest = { showCustomDialog = false }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 460.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            SegmentedOptionRow(
                options = editorModeOptions,
                selected = editorMode,
                onSelect = { mode ->
                    editorMode = mode
                    editorError = null
                    if (mode == CustomEditorMode.INSTALLED_APP) {
                        if (editorScheme.isBlank() || editorScheme.startsWith("http")) {
                            editorScheme = "action://share"
                        }
                        editorSupportsImage = true
                    } else if (mode == CustomEditorMode.WEB_SEARCH && editorScheme == "action://share") {
                        editorScheme = ""
                    }
                }
            )

            when (editorMode) {
                CustomEditorMode.WEB_SEARCH -> {
                    Text(
                        text = "点选常用网站快速填入，或直接输入任意搜索网址",
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                    )
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        WEB_SEARCH_PRESETS.forEach { preset ->
                            SelectablePillChip(
                                label = preset.label,
                                selected = editorScheme == preset.urlTemplate,
                                onClick = {
                                    editorName = preset.name
                                    editorScheme = preset.urlTemplate
                                    editorCategory = preset.category
                                    editorPkg = ""
                                    editorError = null
                                }
                            )
                        }
                    }
                    TextField(
                        value = editorName,
                        onValueChange = { editorName = it; editorError = null },
                        label = "侧边栏名称（如 豆瓣搜索）",
                        modifier = Modifier.fillMaxWidth()
                    )
                    TextField(
                        value = editorScheme,
                        onValueChange = { editorScheme = it; editorError = null },
                        label = "搜索网址（把关键词位置写成 {q}）",
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        text = "示例：https://www.douban.com/search?q={q}",
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                    )
                    SwitchPreference(
                        title = "以自由小窗打开",
                        checked = editorFreeform,
                        insideMargin = dialogInsideMargin,
                        onCheckedChange = { editorFreeform = it }
                    )
                }

                CustomEditorMode.INSTALLED_APP -> {
                    Text(
                        text = "选择手机上已安装的应用，拖入文字或图片后直接分享到该应用",
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                    )
                    TextField(
                        value = editorAppQuery,
                        onValueChange = { editorAppQuery = it },
                        label = "搜索应用名称",
                        singleLine = true,
                        leadingIcon = { SearchLeadingIcon() },
                        trailingIcon = {
                            SearchClearButton(
                                visible = editorAppQuery.isNotEmpty(),
                                onClear = { editorAppQuery = "" }
                            )
                        },
                        modifier = Modifier.fillMaxWidth()
                    )
                    val q = editorAppQuery.trim()
                    val filteredPickerApps = remember(pickerApps, q) {
                        val base = if (q.isEmpty()) pickerApps else pickerApps.filter {
                            it.label.contains(q, ignoreCase = true) || it.packageName.contains(q, ignoreCase = true)
                        }
                        base.take(24)
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 180.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(MiuixTheme.colorScheme.surfaceContainerHigh)
                            .verticalScroll(rememberScrollState())
                            .padding(vertical = 4.dp)
                    ) {
                        if (filteredPickerApps.isEmpty()) {
                            Text(
                                text = "未找到匹配应用",
                                style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                modifier = Modifier.padding(12.dp)
                            )
                        } else {
                            filteredPickerApps.forEachIndexed { idx, app ->
                                val selected = editorPkg == app.packageName
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            editorPkg = app.packageName
                                            if (editorName.isBlank() || pickerApps.any { it.label == editorName }) {
                                                editorName = app.label
                                            }
                                            editorScheme = "action://share"
                                            editorError = null
                                        }
                                        .background(
                                            if (selected) MiuixTheme.colorScheme.primary.copy(alpha = 0.14f)
                                            else MiuixTheme.colorScheme.surfaceContainerHigh
                                        )
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Text(
                                        text = app.label,
                                        style = MiuixTheme.textStyles.body2,
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                        color = if (selected) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    if (selected) {
                                        Text(
                                            text = "已选",
                                            style = MiuixTheme.textStyles.footnote1,
                                            fontWeight = FontWeight.Medium,
                                            color = MiuixTheme.colorScheme.primary
                                        )
                                    }
                                }
                                if (idx < filteredPickerApps.lastIndex) {
                                    HorizontalDivider(modifier = Modifier.padding(horizontal = 12.dp))
                                }
                            }
                        }
                    }
                    if (editorPkg.isNotBlank()) {
                        TextField(
                            value = editorName,
                            onValueChange = { editorName = it; editorError = null },
                            label = "侧边栏显示名称",
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    SwitchPreference(
                        title = "支持拖入文字",
                        checked = editorSupportsText,
                        insideMargin = dialogInsideMargin,
                        onCheckedChange = { editorSupportsText = it }
                    )
                    SwitchPreference(
                        title = "支持拖入图片",
                        checked = editorSupportsImage,
                        insideMargin = dialogInsideMargin,
                        onCheckedChange = { editorSupportsImage = it }
                    )
                    SwitchPreference(
                        title = "以自由小窗打开",
                        checked = editorFreeform,
                        insideMargin = dialogInsideMargin,
                        onCheckedChange = { editorFreeform = it }
                    )
                }

                CustomEditorMode.ADVANCED_REGEX -> {
                    Text(
                        text = "进阶模式：识别特定文本格式后自动置顶跳转（也可以用 AI 生成后一键导入）",
                        style = MiuixTheme.textStyles.footnote1.copy(lineHeight = 1.35.em),
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                    )
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        REGEX_PRESETS.forEach { preset ->
                            SelectablePillChip(
                                label = preset.label,
                                selected = editorRegex == preset.regex,
                                onClick = {
                                    editorName = preset.name
                                    editorRegex = preset.regex
                                    editorScheme = preset.scheme
                                    editorPkg = preset.pkg
                                    editorCategory = preset.category
                                    editorDescription = preset.description
                                    editorError = null
                                }
                            )
                        }
                    }
                    TextField(
                        value = editorName,
                        onValueChange = { editorName = it; editorError = null },
                        label = "规则名称",
                        modifier = Modifier.fillMaxWidth()
                    )
                    TextField(
                        value = editorRegex,
                        onValueChange = { editorRegex = it; editorError = null },
                        label = "匹配正则（如 BV[0-9A-Za-z]{10}）",
                        modifier = Modifier.fillMaxWidth()
                    )
                    TextField(
                        value = editorScheme,
                        onValueChange = { editorScheme = it; editorError = null },
                        label = "跳转链接模板（用 {0} / {1} 占位）",
                        modifier = Modifier.fillMaxWidth()
                    )
                    SwitchPreference(
                        title = "未命中时隐藏",
                        summary = "平时不占侧边栏，命中规则时自动浮现置顶",
                        checked = editorHideWhenUnmatched,
                        insideMargin = dialogInsideMargin,
                        onCheckedChange = { editorHideWhenUnmatched = it }
                    )
                    SwitchPreference(
                        title = "以自由小窗打开",
                        checked = editorFreeform,
                        insideMargin = dialogInsideMargin,
                        onCheckedChange = { editorFreeform = it }
                    )
                    ArrowPreference(
                        title = if (editorShowAdvancedMore) "收起更多设置" else "更多设置（包名 / 分组 / 说明）",
                        insideMargin = dialogInsideMargin,
                        onClick = { editorShowAdvancedMore = !editorShowAdvancedMore }
                    )
                    AnimatedVisibility(
                        visible = editorShowAdvancedMore,
                        enter = if (reducedMotion) fadeIn(snap()) else expandVertically(spring(dampingRatio = 0.86f, stiffness = 650f)) + fadeIn(tween(170)),
                        exit = if (reducedMotion) fadeOut(snap()) else shrinkVertically(tween(150)) + fadeOut(tween(120))
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextField(
                                value = editorPkg,
                                onValueChange = { editorPkg = it },
                                label = "目标应用包名（留空则走默认浏览器）",
                                modifier = Modifier.fillMaxWidth()
                            )
                            TextField(
                                value = editorExtractGroup,
                                onValueChange = { editorExtractGroup = it.filter { ch -> ch.isDigit() } },
                                label = "提取正则分组序号（默认 0）",
                                modifier = Modifier.fillMaxWidth()
                            )
                            TextField(
                                value = editorDescription,
                                onValueChange = { editorDescription = it },
                                label = "一句话说明（可选）",
                                modifier = Modifier.fillMaxWidth()
                            )
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                IntentCategory.entries.forEach { cat ->
                                    SelectablePillChip(
                                        label = cat.displayName,
                                        selected = editorCategory == cat,
                                        onClick = { editorCategory = cat }
                                    )
                                }
                            }
                        }
                    }
                }
            }

            editorError?.let { err ->
                Text(
                    text = err,
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.error
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Button(
                    onClick = { showCustomDialog = false },
                    modifier = Modifier.weight(1f)
                ) {
                    Text(text = "取消")
                }
                Button(
                    onClick = {
                        val cleanName = editorName.trim()
                        val cleanPkg = editorPkg.trim()
                        val cleanScheme = if (editorMode == CustomEditorMode.INSTALLED_APP) {
                            "action://share"
                        } else {
                            editorScheme.trim()
                        }
                        val cleanRegex = if (editorMode == CustomEditorMode.ADVANCED_REGEX) {
                            editorRegex.trim()
                        } else {
                            ""
                        }

                        when {
                            editorMode == CustomEditorMode.INSTALLED_APP && cleanPkg.isBlank() -> {
                                editorError = "请先在列表中选择一个已安装的应用"
                            }
                            cleanName.isBlank() -> {
                                editorError = "请填写侧边栏显示名称"
                            }
                            editorMode == CustomEditorMode.WEB_SEARCH &&
                                !(cleanScheme.startsWith("http://", ignoreCase = true) ||
                                    cleanScheme.startsWith("https://", ignoreCase = true)) -> {
                                editorError = "请输入以 https:// 或 http:// 开头的搜索网址"
                            }
                            editorMode == CustomEditorMode.INSTALLED_APP && !editorSupportsText && !editorSupportsImage -> {
                                editorError = "请至少开启「支持拖入文字」或「支持拖入图片」"
                            }
                            editorMode == CustomEditorMode.ADVANCED_REGEX && cleanRegex.isBlank() -> {
                                editorError = "请填写匹配正则表达式"
                            }
                            editorMode == CustomEditorMode.ADVANCED_REGEX && runCatching { Regex(cleanRegex) }.isFailure -> {
                                editorError = "正则表达式语法有误，请检查后重试"
                            }
                            cleanScheme.isBlank() || !PortalPrefs.isSafeImportedSchemeTemplate(cleanScheme) -> {
                                editorError = "跳转链接模板格式不受支持，请检查后重试"
                            }
                            else -> {
                                val isRegex = editorMode == CustomEditorMode.ADVANCED_REGEX
                                val id = editingRuleId ?: if (isRegex) {
                                    "regex_${System.currentTimeMillis()}"
                                } else {
                                    "custom_${System.currentTimeMillis()}"
                                }
                                PortalPrefs.addCustomRule(
                                    RouteRule(
                                        id = id,
                                        name = cleanName,
                                        packageName = if (editorMode == CustomEditorMode.WEB_SEARCH) "" else cleanPkg,
                                        category = editorCategory,
                                        schemeTemplate = cleanScheme,
                                        supportsText = if (editorMode == CustomEditorMode.INSTALLED_APP) editorSupportsText else true,
                                        supportsImage = if (editorMode == CustomEditorMode.INSTALLED_APP) editorSupportsImage else false,
                                        kind = if (isRegex) TargetKind.REGEX else TargetKind.APP,
                                        matchRegex = cleanRegex.ifEmpty { null },
                                        extractGroup = if (isRegex) (editorExtractGroup.toIntOrNull() ?: 0) else 0,
                                        openInFreeform = editorFreeform,
                                        hideWhenUnmatched = if (isRegex) editorHideWhenUnmatched else false,
                                        description = editorDescription.trim()
                                    )
                                )
                                showCustomDialog = false
                                statusIsError = false
                                statusMessage = if (editingRuleId == null) "已添加：$cleanName" else "已更新：$cleanName"
                            }
                        }
                    },
                    colors = ButtonDefaults.buttonColorsPrimary(),
                    modifier = Modifier.weight(1f)
                ) {
                    Text(text = "保存", color = MiuixTheme.colorScheme.onPrimary)
                }
            }
        }
    }

    // 3. System Process-Text Services Dialog
    WindowDialog(
        show = showProcessTextDialog,
        title = "添加系统文本服务",
        summary = "扫描已安装的翻译、词典等划词服务，拖入文字即可直达",
        onDismissRequest = { showProcessTextDialog = false }
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 280.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (discoveredProcessTextServices.isEmpty()) {
                    Text(
                        text = "未发现新的可添加文本服务（已自动过滤重复或已添加项）。",
                        style = MiuixTheme.textStyles.footnote1.copy(lineHeight = 1.4.em),
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.padding(vertical = 8.dp)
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
                                    style = MiuixTheme.textStyles.body2,
                                    fontWeight = FontWeight.Medium,
                                    color = MiuixTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = svc.appName,
                                    style = MiuixTheme.textStyles.footnote1,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Button(
                                onClick = {
                                    PortalPrefs.addCustomRule(svc.toRouteRule())
                                    processTextScanTick += 1
                                    statusIsError = false
                                    statusMessage = "已添加文本服务：${svc.label}"
                                }
                            ) {
                                Text(text = "添加")
                            }
                        }
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Button(
                    onClick = { processTextScanTick += 1 },
                    modifier = Modifier.weight(1f)
                ) {
                    Text(text = "重新扫描")
                }
                Button(
                    onClick = { showProcessTextDialog = false },
                    colors = ButtonDefaults.buttonColorsPrimary(),
                    modifier = Modifier.weight(1f)
                ) {
                    Text(text = "完成", color = MiuixTheme.colorScheme.onPrimary)
                }
            }
        }
    }

    // 4. Built-in Smart Capabilities Overview Dialog
    WindowDialog(
        show = showCapabilitiesDialog,
        title = "内置智能识别能力",
        summary = "抓取文本包含以下特征时，自动置顶对应直达操作",
        onDismissRequest = { showCapabilitiesDialog = false }
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                RegexRuleDescriber.capabilityGroups.forEach { (groupName, caps) ->
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = groupName,
                            style = MiuixTheme.textStyles.footnote1,
                            fontWeight = FontWeight.SemiBold,
                            color = MiuixTheme.colorScheme.primary
                        )
                        caps.forEach { cap ->
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = "${cap.title}（例：${cap.example}）",
                                    style = MiuixTheme.textStyles.body2,
                                    fontWeight = FontWeight.Medium,
                                    color = MiuixTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = cap.description,
                                    style = MiuixTheme.textStyles.footnote1.copy(lineHeight = 1.35.em),
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                                )
                            }
                        }
                    }
                }
            }
            Button(
                onClick = { showCapabilitiesDialog = false },
                colors = ButtonDefaults.buttonColorsPrimary(),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(text = "知道了", color = MiuixTheme.colorScheme.onPrimary)
            }
        }
    }

    // 5. Export Choice Dialog (no raw JSON editor box)
    WindowDialog(
        show = showExportDialog,
        title = "导出自定义配置",
        summary = "当前共有 ${customRules.size} 条自定义规则、${urlCleanRules.size} 条网址清洗规则",
        onDismissRequest = { showExportDialog = false }
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(
                onClick = {
                    showExportDialog = false
                    createJsonFileLauncher.launch("hyperhalo_rules.json")
                },
                colors = ButtonDefaults.buttonColorsPrimary(),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(text = "保存为配置文件 (.json)", color = MiuixTheme.colorScheme.onPrimary)
            }
            Button(
                onClick = {
                    showExportDialog = false
                    val exported = PortalPrefs.exportCustomRulesJson()
                    val ok = runCatching {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("HyperHaloRules", exported))
                        true
                    }.getOrDefault(false)
                    statusIsError = !ok
                    statusMessage = if (ok) "已将配置复制到剪贴板，可直接发给好友备份" else "复制失败，请尝试保存为文件"
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(text = "复制到剪贴板")
            }
            Button(
                onClick = { showExportDialog = false },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(text = "取消")
            }
        }
    }

    // 6. Human-Readable Import Preview & Confirmation Dialog
    val previewBundle = pendingImportBundle
    WindowDialog(
        show = previewBundle != null,
        title = "确认导入配置",
        summary = previewBundle?.let { bundle ->
            val existingRuleIds = customRules.map { it.id }.toSet()
            val existingCleanIds = urlCleanRules.map { it.id }.toSet()
            val total = bundle.rules.size + bundle.urlCleanRules.size
            val updates = bundle.rules.count { it.id in existingRuleIds } +
                bundle.urlCleanRules.count { it.id in existingCleanIds }
            val additions = total - updates
            "共解析到 $total 条规则（$additions 条新增 · $updates 条更新）"
        }.orEmpty(),
        onDismissRequest = { pendingImportBundle = null }
    ) {
        if (previewBundle != null) {
            val existingRuleIds = remember(customRules) { customRules.map { it.id }.toSet() }
            val existingCleanIds = remember(urlCleanRules) { urlCleanRules.map { it.id }.toSet() }
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 280.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    previewBundle.rules.forEach { rule ->
                        val isUpdate = rule.id in existingRuleIds
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(MiuixTheme.colorScheme.surfaceContainerHigh)
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = rule.name,
                                    style = MiuixTheme.textStyles.body2,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MiuixTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                StatusBadgeChip(
                                    label = if (isUpdate) "更新" else "新增",
                                    isPositive = !isUpdate
                                )
                            }
                            Text(
                                text = describeRuleSimply(rule),
                                style = MiuixTheme.textStyles.footnote1.copy(lineHeight = 1.35.em),
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    previewBundle.urlCleanRules.forEach { clean ->
                        val isUpdate = clean.id in existingCleanIds
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(MiuixTheme.colorScheme.surfaceContainerHigh)
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = "${clean.name}（网址清洗）",
                                    style = MiuixTheme.textStyles.body2,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MiuixTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                StatusBadgeChip(
                                    label = if (isUpdate) "更新" else "新增",
                                    isPositive = !isUpdate
                                )
                            }
                            Text(
                                text = RegexRuleDescriber.describeUrlCleanRule(clean),
                                style = MiuixTheme.textStyles.footnote1.copy(lineHeight = 1.35.em),
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Button(
                        onClick = { pendingImportBundle = null },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(text = "取消")
                    }
                    Button(
                        onClick = {
                            val count = PortalPrefs.applyImportedBundle(previewBundle)
                            pendingImportBundle = null
                            statusIsError = false
                            statusMessage = "已成功导入 $count 条规则"
                        },
                        colors = ButtonDefaults.buttonColorsPrimary(),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            text = "确认导入 ${previewBundle.rules.size + previewBundle.urlCleanRules.size} 条",
                            color = MiuixTheme.colorScheme.onPrimary
                        )
                    }
                }
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .imePadding()
    ) {
    LazyColumn(
        state = listState,
        modifier = Modifier
            .fillMaxSize()
            .nestedScroll(scrollBehavior.nestedScrollConnection)
            .overScrollVertical()
            .scrollEndHaptic()
            .onGloballyPositioned { coords ->
                val b = coords.boundsInWindow()
                listTopWindowY = b.top
                listBottomWindowY = b.bottom
            },
        userScrollEnabled = draggingRuleId == null,
        contentPadding = PaddingValues(
            top = contentPadding.calculateTopPadding() + 8.dp,
            bottom = contentPadding.calculateBottomPadding() + 24.dp,
            start = contentPadding.calculateStartPadding(layoutDirection) + 12.dp,
            end = contentPadding.calculateEndPadding(layoutDirection) + 12.dp
        ),
        verticalArrangement = Arrangement.spacedBy(0.dp)
    ) {
        item(key = "mode_switcher", contentType = "mode_switcher") {
            SegmentedOptionRow(
                options = routesTabOptions,
                selected = activeTab,
                onSelect = { activeTab = it },
                modifier = Modifier.padding(bottom = 10.dp)
            )
        }

        if (activeTab == RoutesTab.SIDEBAR_ORDER) {
            item(key = "sort_tip_card", contentType = "card") {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 10.dp)
                        .animateItem(
                            fadeInSpec = itemFadeInSpec,
                            placementSpec = itemPlaceSpec,
                            fadeOutSpec = itemFadeOutSpec
                        )
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = "按住右侧手柄拖动即可调整侧边栏顺序；识别到网址、口令或地址时仍会自动置顶对应应用。",
                            style = MiuixTheme.textStyles.body2.copy(lineHeight = 1.4.em),
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                        )
                        AnimatedVisibility(
                            visible = settings.ruleOrderIds.isNotEmpty(),
                            enter = if (reducedMotion) fadeIn(snap()) else expandVertically(tween(180)) + fadeIn(tween(160)),
                            exit = if (reducedMotion) fadeOut(snap()) else shrinkVertically(tween(160)) + fadeOut(tween(120))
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

            item(key = "sort_list_header", contentType = "header") {
                SmallTitle(text = "侧边栏应用顺序（共 ${localOrder.size} 项）")
            }

            if (localOrder.isEmpty()) {
                item(key = "sort_empty_card", contentType = "empty_card") {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = "暂无已启用且已安装的应用，请切换到「应用与规则」启用。",
                            style = MiuixTheme.textStyles.body2.copy(lineHeight = 1.4.em),
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            modifier = Modifier.padding(16.dp)
                        )
                    }
                }
            } else {
                itemsIndexed(
                    items = localOrder,
                    key = { _, rule -> "sort_${rule.id}" },
                    contentType = { _, _ -> "sort_row" }
                ) { index, rule ->
                    val isDragging = draggingRuleId == rule.id
                    val isElevated = isDragging && !dragSettling
                    val isFirst = index == 0
                    val isLast = index == localOrder.lastIndex
                    val cardRadius = 16.dp
                    val topCornerRadius by animateDpAsState(
                        targetValue = if (isFirst || isElevated) cardRadius else 0.dp,
                        animationSpec = if (reducedMotion) {
                            snap()
                        } else {
                            spring(
                                dampingRatio = Spring.DampingRatioNoBouncy,
                                stiffness = 650f
                            )
                        },
                        label = "slice_top_r"
                    )
                    val bottomCornerRadius by animateDpAsState(
                        targetValue = if (isLast || isElevated) cardRadius else 0.dp,
                        animationSpec = if (reducedMotion) {
                            snap()
                        } else {
                            spring(
                                dampingRatio = Spring.DampingRatioNoBouncy,
                                stiffness = 650f
                            )
                        },
                        label = "slice_bottom_r"
                    )
                    val safeTopCorner = topCornerRadius.coerceAtLeast(0.dp)
                    val safeBottomCorner = bottomCornerRadius.coerceAtLeast(0.dp)
                    val sliceShape = remember(safeTopCorner, safeBottomCorner) {
                        RoundedCornerShape(
                            topStart = safeTopCorner,
                            topEnd = safeTopCorner,
                            bottomStart = safeBottomCorner,
                            bottomEnd = safeBottomCorner
                        )
                    }
                    val dragScale by animateFloatAsState(
                        targetValue = if (isElevated && !reducedMotion) 1.025f else 1f,
                        animationSpec = if (reducedMotion) snap() else spring(dampingRatio = 0.86f, stiffness = 750f),
                        label = "drag_scale"
                    )
                    val handleTint by animateColorAsState(
                        targetValue = if (isElevated) {
                            MiuixTheme.colorScheme.primary
                        } else {
                            MiuixTheme.colorScheme.onSurfaceVariantSummary
                        },
                        animationSpec = if (reducedMotion) snap() else tween(140),
                        label = "drag_handle_tint"
                    )
                    val handleScale by animateFloatAsState(
                        targetValue = if (isElevated && !reducedMotion) 1.12f else 1f,
                        animationSpec = if (reducedMotion) snap() else spring(dampingRatio = 0.86f, stiffness = Spring.StiffnessMedium),
                        label = "drag_handle_scale"
                    )
                    val dragElevation by animateDpAsState(
                        targetValue = if (isElevated) 8.dp else 0.dp,
                        animationSpec = if (reducedMotion) snap() else tween(140),
                        label = "drag_elevation"
                    )
                    val rowBg by animateColorAsState(
                        targetValue = if (isElevated) {
                            MiuixTheme.colorScheme.surfaceContainerHigh
                        } else {
                            MiuixTheme.colorScheme.surfaceContainer
                        },
                        animationSpec = if (reducedMotion) snap() else tween(130),
                        label = "drag_bg"
                    )
                    val iconBitmap = iconBitmaps[rule.id]
                        ?: BuiltInRuleIcons.getCachedImageBitmap(BuiltInRuleIcons.fastCacheKey(rule), iconSizePx)
                    val shareSubCount = shareAppsByPkg[rule.packageName]?.let {
                        maxOf(it.imageActivities.size, it.textActivities.size)
                    } ?: 0
                    val caps = remember(rule, shareSubCount) { buildCapabilityTags(rule, shareSubCount) }

                    var rowTopWindowY by remember { mutableFloatStateOf(0f) }

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .zIndex(if (isDragging) 2f else 0f)
                            .animateItem(
                                fadeInSpec = itemFadeInSpec,
                                placementSpec = if (isDragging) {
                                    null
                                } else {
                                    itemPlaceSpec
                                },
                                fadeOutSpec = itemFadeOutSpec
                            )
                            .onGloballyPositioned { coords ->
                                rowHeights[rule.id] = coords.size.height.toFloat()
                                rowTopWindowY = coords.boundsInWindow().top
                            }
                            .graphicsLayer {
                                translationY = when {
                                    isDragging && dragSettling -> settleAnim.value
                                    isDragging -> dragOffsetY
                                    else -> 0f
                                }
                                scaleX = dragScale
                                scaleY = dragScale
                            }
                            .shadow(elevation = dragElevation.coerceAtLeast(0.dp), shape = sliceShape)
                            .clip(sliceShape)
                            .background(rowBg)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "${index + 1}",
                                style = MiuixTheme.textStyles.body2.copy(fontFeatureSettings = "tnum"),
                                fontWeight = FontWeight.Medium,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.width(24.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            RoundedRuleIcon(bitmap = iconBitmap, contentDescription = rule.name)
                            Spacer(modifier = Modifier.width(12.dp))
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Text(
                                    text = rule.name,
                                    style = MiuixTheme.textStyles.headline1,
                                    fontWeight = FontWeight.Medium,
                                    color = MiuixTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = caps.ifBlank { "通用" },
                                    style = MiuixTheme.textStyles.footnote1,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            if (index > 0) {
                                Box(
                                    modifier = Modifier
                                        .height(32.dp)
                                        .applePressScale(0.97f)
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
                                        .padding(horizontal = 12.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = "置顶",
                                        style = MiuixTheme.textStyles.footnote1,
                                        fontWeight = FontWeight.Medium,
                                        color = MiuixTheme.colorScheme.primary
                                    )
                                }
                                Spacer(modifier = Modifier.width(8.dp))
                            }
                            Box(
                                modifier = Modifier
                                    .size(44.dp)
                                    .pointerInput(rule.id) {
                                        var dragStartPointerWindowY = -1f
                                        var rawDragAccumY = 0f
                                        detectDragGestures(
                                            onDragStart = { offset ->
                                                settleJobHolder[0]?.cancel()
                                                settleJobHolder[0] = null
                                                val resumeFromY = if (draggingRuleId == rule.id && dragSettling) {
                                                    settleAnim.value
                                                } else {
                                                    0f
                                                }
                                                dragSettling = false
                                                draggingRuleId = rule.id
                                                dragOffsetY = resumeFromY
                                                rawDragAccumY = 0f
                                                dragStartPointerWindowY = rowTopWindowY + offset.y
                                                dragPointerWindowY = dragStartPointerWindowY
                                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                            },
                                            onDragEnd = {
                                                settleDraggedRow(rule.id, latestAllRuleIds.value, performHaptic = true)
                                            },
                                            onDragCancel = {
                                                settleDraggedRow(rule.id, latestAllRuleIds.value, performHaptic = false)
                                            },
                                            onDrag = { change, dragAmount ->
                                                change.consume()
                                                if (draggingRuleId != rule.id || dragSettling) return@detectDragGestures
                                                dragOffsetY += dragAmount.y
                                                rawDragAccumY += dragAmount.y
                                                dragPointerWindowY = dragStartPointerWindowY + rawDragAccumY
                                                reorderDraggedRow(rule.id)
                                            }
                                        )
                                    },
                                contentAlignment = Alignment.Center
                            ) {
                                Image(
                                    imageVector = AppIcons.DragHandle,
                                    contentDescription = "拖动排序",
                                    colorFilter = ColorFilter.tint(handleTint),
                                    modifier = Modifier
                                        .size(20.dp)
                                        .graphicsLayer {
                                            scaleX = handleScale
                                            scaleY = handleScale
                                        }
                                )
                            }
                        }
                        if (!isLast && !isElevated) {
                            HorizontalDivider(modifier = Modifier.padding(start = 92.dp, end = 16.dp))
                        }
                    }
                }
            }
        } else {
            // Section 1: Quick Add
            item(key = "quick_add_header", contentType = "header") {
                SmallTitle(text = "添加目标")
            }

            item(key = "quick_add_card", contentType = "card") {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 12.dp)
                ) {
                    ArrowPreference(
                        title = "添加自定义目标",
                        summary = "网页搜索、已装应用或高级正则，向导式一步添加",
                        onClick = { openNewCustomDialog(CustomEditorMode.WEB_SEARCH) }
                    )
                    ArrowPreference(
                        title = "添加系统文本服务",
                        summary = "把手机里的翻译、词典等划词服务加入侧边栏",
                        onClick = {
                            processTextScanTick += 1
                            showProcessTextDialog = true
                        }
                    )
                }
            }

            // Section 2: User's Custom Rules (consolidated in one clear place)
            if (customRules.isNotEmpty() || urlCleanRules.isNotEmpty()) {
                item(key = "my_custom_header", contentType = "header") {
                    SmallTitle(text = "我的自定义（${customRules.size + urlCleanRules.size}）")
                }

                item(key = "my_custom_card", contentType = "card") {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 12.dp)
                            .animateContentSize(animationSpec = cardSizeSpec)
                    ) {
                        customRules.forEachIndexed { idx, rule ->
                            val enabled = rule.id !in settings.disabledRuleIds
                            Column {
                                SwitchPreference(
                                    title = rule.name,
                                    summary = describeRuleSimply(rule),
                                    checked = enabled,
                                    onCheckedChange = { checked -> PortalPrefs.toggleRule(rule.id, checked) }
                                )
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(start = 16.dp, end = 16.dp, bottom = 10.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)
                                ) {
                                    if (rule.kind != TargetKind.PROCESS_TEXT) {
                                        Box(
                                            modifier = Modifier
                                                .height(32.dp)
                                                .applePressScale(0.97f)
                                                .clip(RoundedCornerShape(999.dp))
                                                .background(MiuixTheme.colorScheme.primary.copy(alpha = 0.12f))
                                                .clickable {
                                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                    openEditCustomDialog(rule)
                                                }
                                                .padding(horizontal = 12.dp),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Text(
                                                text = "编辑",
                                                style = MiuixTheme.textStyles.footnote1,
                                                fontWeight = FontWeight.Medium,
                                                color = MiuixTheme.colorScheme.primary
                                            )
                                        }
                                    }
                                    Box(
                                        modifier = Modifier
                                            .height(32.dp)
                                            .applePressScale(0.97f)
                                            .clip(RoundedCornerShape(999.dp))
                                            .background(MiuixTheme.colorScheme.errorContainer)
                                            .clickable {
                                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                pendingDeleteRule = rule
                                            }
                                            .padding(horizontal = 12.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            text = "删除",
                                            style = MiuixTheme.textStyles.footnote1,
                                            fontWeight = FontWeight.Medium,
                                            color = MiuixTheme.colorScheme.onErrorContainer
                                        )
                                    }
                                }
                                if (idx < customRules.lastIndex || urlCleanRules.isNotEmpty()) {
                                    HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                                }
                            }
                        }

                        urlCleanRules.forEachIndexed { idx, cleanRule ->
                            Column {
                                SwitchPreference(
                                    title = "${cleanRule.name}（网址清洗）",
                                    summary = RegexRuleDescriber.describeUrlCleanRule(cleanRule),
                                    checked = cleanRule.enabled,
                                    onCheckedChange = { checked ->
                                        val updated = urlCleanRules.map {
                                            if (it.id == cleanRule.id) it.copy(enabled = checked) else it
                                        }
                                        PortalPrefs.saveUrlCleanRules(updated)
                                    }
                                )
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(start = 16.dp, end = 16.dp, bottom = 10.dp),
                                    horizontalArrangement = Arrangement.End
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .height(32.dp)
                                            .applePressScale(0.97f)
                                            .clip(RoundedCornerShape(999.dp))
                                            .background(MiuixTheme.colorScheme.errorContainer)
                                            .clickable {
                                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                PortalPrefs.saveUrlCleanRules(
                                                    urlCleanRules.filterNot { it.id == cleanRule.id }
                                                )
                                                statusIsError = false
                                                statusMessage = "已删除网址清洗规则：${cleanRule.name}"
                                            }
                                            .padding(horizontal = 12.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            text = "删除",
                                            style = MiuixTheme.textStyles.footnote1,
                                            fontWeight = FontWeight.Medium,
                                            color = MiuixTheme.colorScheme.onErrorContainer
                                        )
                                    }
                                }
                                if (idx < urlCleanRules.lastIndex) {
                                    HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                                }
                            }
                        }
                    }
                }
            }

            // Section 3: Smart Recognition
            item(key = "smart_header", contentType = "header") {
                SmallTitle(text = "智能识别")
            }

            item(key = "smart_card", contentType = "card") {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 12.dp)
                ) {
                    ArrowPreference(
                        title = "查看内置智能识别能力",
                        summary = "视频号、口令、快递、电话、日程等 ${RegexRuleDescriber.builtInCapabilities.size} 项自动识别",
                        onClick = { showCapabilitiesDialog = true }
                    )
                    if (builtInRegexRules.isNotEmpty()) {
                        HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                        builtInRegexRules.forEach { rule ->
                            SwitchPreference(
                                title = rule.name,
                                summary = RegexRuleDescriber.describeRouteRule(rule),
                                checked = rule.id !in settings.disabledRuleIds,
                                onCheckedChange = { checked -> PortalPrefs.toggleRule(rule.id, checked) }
                            )
                        }
                    }
                }
            }

            // Section 4: Built-in Apps (clean, filterable, installed-first by default)
            item(key = "builtin_apps_header", contentType = "header") {
                SmallTitle(text = "内置应用（已安装 $installedBuiltInCount / 共 ${builtInAppRules.size} 项）")
            }

            item(key = "builtin_apps_filter", contentType = "filter") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    TextField(
                        value = builtInSearchQuery,
                        onValueChange = { builtInSearchQuery = it },
                        label = "搜索应用或分类…",
                        singleLine = true,
                        leadingIcon = { SearchLeadingIcon() },
                        trailingIcon = {
                            SearchClearButton(
                                visible = builtInSearchQuery.isNotEmpty(),
                                onClear = { builtInSearchQuery = "" }
                            )
                        },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        SelectablePillChip(
                            label = "仅已安装",
                            selected = onlyInstalledFilter,
                            onClick = { onlyInstalledFilter = true }
                        )
                        SelectablePillChip(
                            label = "全部应用",
                            selected = !onlyInstalledFilter,
                            onClick = { onlyInstalledFilter = false }
                        )
                        SelectablePillChip(
                            label = "全部分类",
                            selected = selectedCategoryFilter == null,
                            onClick = { selectedCategoryFilter = null }
                        )
                        IntentCategory.entries.forEach { cat ->
                            SelectablePillChip(
                                label = cat.displayName,
                                selected = selectedCategoryFilter == cat,
                                onClick = {
                                    selectedCategoryFilter = if (selectedCategoryFilter == cat) null else cat
                                }
                            )
                        }
                    }
                }
            }

            if (filteredBuiltInApps.isEmpty()) {
                item(key = "builtin_apps_empty", contentType = "empty_card") {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .animateItem(
                                fadeInSpec = itemFadeInSpec,
                                placementSpec = itemPlaceSpec,
                                fadeOutSpec = itemFadeOutSpec
                            )
                            .padding(bottom = 12.dp)
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                text = "当前筛选条件下没有匹配的应用，可一键重置筛选查看全部。",
                                style = MiuixTheme.textStyles.body2.copy(lineHeight = 1.4.em),
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                            )
                            Button(
                                onClick = {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    builtInSearchQuery = ""
                                    selectedCategoryFilter = null
                                    onlyInstalledFilter = false
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(text = "重置筛选")
                            }
                        }
                    }
                }
            } else {
                itemsIndexed(
                    items = filteredBuiltInApps,
                    key = { _, rule -> "builtin_${rule.id}" },
                    contentType = { _, _ -> "builtin_app_row" }
                ) { idx, rule ->
                    val enabled = rule.id !in settings.disabledRuleIds
                    val installed = rule.packageName.isBlank() || rule.packageName in installedPackages
                    val isFirst = idx == 0
                    val isLast = idx == filteredBuiltInApps.lastIndex
                    val sliceShape = remember(isFirst, isLast) {
                        when {
                            isFirst && isLast -> RoundedCornerShape(16.dp)
                            isFirst -> RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp)
                            isLast -> RoundedCornerShape(bottomStart = 16.dp, bottomEnd = 16.dp)
                            else -> RoundedCornerShape(0.dp)
                        }
                    }
                    val shareSubCount = shareAppsByPkg[rule.packageName]?.let {
                        maxOf(it.imageActivities.size, it.textActivities.size)
                    } ?: 0
                    val iconBitmap = iconBitmaps[rule.id]
                        ?: BuiltInRuleIcons.getCachedImageBitmap(BuiltInRuleIcons.fastCacheKey(rule), iconSizePx)
                    val subtitle = remember(rule, installed, shareSubCount) {
                        buildList {
                            if (!installed) add("未安装")
                            if (rule.id in IntentRouter.pinnedTextActionIds) add("底部固定")
                            val caps = buildCapabilityTags(rule, shareSubCount)
                            if (caps.isNotBlank()) add(caps)
                        }.joinToString(" · ")
                    }

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .animateItem(
                                fadeInSpec = itemFadeInSpec,
                                placementSpec = itemPlaceSpec,
                                fadeOutSpec = itemFadeOutSpec
                            )
                            .padding(bottom = if (isLast) 12.dp else 0.dp)
                            .clip(sliceShape)
                            .background(MiuixTheme.colorScheme.surfaceContainer)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .alpha(if (installed) 1f else 0.56f)
                                .clickable {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    PortalPrefs.toggleRule(rule.id, !enabled)
                                }
                                .padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RoundedRuleIcon(bitmap = iconBitmap, contentDescription = rule.name)
                            Spacer(modifier = Modifier.width(12.dp))
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Text(
                                    text = rule.name,
                                    style = MiuixTheme.textStyles.headline1,
                                    fontWeight = FontWeight.Medium,
                                    color = MiuixTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = subtitle.ifBlank { rule.category.displayName },
                                    style = MiuixTheme.textStyles.footnote1,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Spacer(modifier = Modifier.width(10.dp))
                            Switch(
                                checked = enabled,
                                onCheckedChange = { checked -> PortalPrefs.toggleRule(rule.id, checked) }
                            )
                        }
                        if (!isLast) {
                            HorizontalDivider(modifier = Modifier.padding(start = 64.dp, end = 16.dp))
                        }
                    }
                }
            }

            // Section 5: Backup & Share (Action-first, zero raw JSON editing)
            item(key = "backup_header", contentType = "header") {
                SmallTitle(text = "配置备份与分享")
            }

            item(key = "backup_card", contentType = "card") {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 12.dp)
                ) {
                    ArrowPreference(
                        title = "从剪贴板导入",
                        summary = "自动识别剪贴板里的配置文件或 AI 生成结果，导入前可预览确认",
                        onClick = {
                            val clipText = runCatching {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                            }.getOrDefault("")
                            tryOpenImportPreview(clipText, "剪贴板里还没有规则配置")
                        }
                    )
                    ArrowPreference(
                        title = "从文件导入 (.json)",
                        summary = "选择本地备份文件，解析后预览再确认导入",
                        onClick = {
                            openJsonFileLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                        }
                    )
                    ArrowPreference(
                        title = "导出当前自定义配置",
                        summary = "当前 ${customRules.size + urlCleanRules.size} 条，支持保存文件或复制到剪贴板",
                        onClick = {
                            if (customRules.isEmpty() && urlCleanRules.isEmpty()) {
                                statusIsError = false
                                statusMessage = "目前还没有可导出的自定义规则"
                            } else {
                                showExportDialog = true
                            }
                        }
                    )
                    ArrowPreference(
                        title = "复制给 AI 的规则生成说明",
                        summary = "发给任意 AI 描述想要的效果，复制回复后点上方「从剪贴板导入」即可",
                        onClick = {
                            val ok = runCatching {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                cm?.setPrimaryClip(
                                    ClipData.newPlainText("HyperHaloAiRegexGuide", HYPERHALO_AI_REGEX_RULE_GUIDE)
                                )
                                true
                            }.getOrDefault(false)
                            statusIsError = !ok
                            statusMessage = if (ok) {
                                "已复制 AI 规则生成说明，发给 AI 后复制回复再点「从剪贴板导入」即可"
                            } else {
                                "复制失败，请稍后重试"
                            }
                        }
                    )
                }
            }
        }
    }

        // Floating status banner visible at any scroll depth (fixes off-screen feedback for bottom actions)
        AnimatedVisibility(
            visible = statusMessage != null,
            enter = if (reducedMotion) fadeIn(snap()) else fadeIn(tween(160)) + slideInVertically(tween(200)) { it / 2 },
            exit = if (reducedMotion) fadeOut(snap()) else fadeOut(tween(130)) + slideOutVertically(tween(150)) { it / 2 },
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(
                    start = contentPadding.calculateStartPadding(layoutDirection) + 12.dp,
                    end = contentPadding.calculateEndPadding(layoutDirection) + 12.dp,
                    bottom = contentPadding.calculateBottomPadding() + 10.dp
                )
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .shadow(elevation = 6.dp, shape = StatusBannerShape)
                    .clip(StatusBannerShape)
                    .background(MiuixTheme.colorScheme.surfaceContainerHigh)
                    .border(
                        width = 0.5.dp,
                        color = if (statusIsError) {
                            MiuixTheme.colorScheme.error.copy(alpha = 0.45f)
                        } else {
                            MiuixTheme.colorScheme.outline.copy(alpha = 0.25f)
                        },
                        shape = StatusBannerShape
                    )
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = statusMessage.orEmpty(),
                    style = MiuixTheme.textStyles.footnote1.copy(lineHeight = 1.4.em),
                    color = if (statusIsError) MiuixTheme.colorScheme.error else MiuixTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = "关闭",
                    style = MiuixTheme.textStyles.footnote1,
                    fontWeight = FontWeight.Medium,
                    color = MiuixTheme.colorScheme.primary,
                    modifier = Modifier
                        .applePressScale(0.95f)
                        .clip(RoundedCornerShape(999.dp))
                        .clickable {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            statusMessage = null
                        }
                        .padding(horizontal = 8.dp, vertical = 4.dp)
                )
            }
        }
    }
}

private val RuleIconShape = RoundedCornerShape(8.5.dp)
private val StatusBannerShape = RoundedCornerShape(16.dp)

@Composable
private fun RoundedRuleIcon(
    bitmap: ImageBitmap?,
    contentDescription: String
) {
    val reducedMotion = LocalReducedMotion.current
    val iconAlphaState = animateFloatAsState(
        targetValue = if (bitmap != null) 1f else 0f,
        animationSpec = if (reducedMotion) snap() else tween(durationMillis = 140),
        label = "rule_icon_alpha"
    )
    Box(
        modifier = Modifier
            .size(36.dp)
            .clip(RuleIconShape)
            .border(
                width = 0.5.dp,
                color = MiuixTheme.colorScheme.outline.copy(alpha = 0.25f),
                shape = RuleIconShape
            )
            .background(MiuixTheme.colorScheme.surfaceContainerHigh)
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap,
                contentDescription = contentDescription,
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer { alpha = iconAlphaState.value }
            )
        }
    }
}

private fun buildCapabilityTags(rule: RouteRule, shareSubCount: Int): String = buildList {
    if (rule.supportsText) add("文本")
    if (rule.supportsImage) add("图片")
    if (!rule.matchRegex.isNullOrBlank()) {
        add(if (rule.hideWhenUnmatched) "命中时置顶" else "正则直达")
    }
    if (rule.kind == TargetKind.PROCESS_TEXT) add("文本服务")
    if (rule.id.startsWith("share_")) add("系统分享")
    if (shareSubCount >= 2) add("二级转发 · $shareSubCount 项")
}.joinToString(" · ")

private fun describeRuleSimply(rule: RouteRule): String {
    if (rule.description.isNotBlank()) return rule.description
    if (rule.kind == TargetKind.REGEX || !rule.matchRegex.isNullOrBlank()) {
        return RegexRuleDescriber.describeRouteRule(rule)
    }
    if (rule.kind == TargetKind.PROCESS_TEXT) {
        return "系统文本服务 · 拖词直达"
    }
    if (rule.schemeTemplate == "action://share" || rule.schemeTemplate == "action://share_text") {
        val caps = buildList {
            if (rule.supportsText) add("文本")
            if (rule.supportsImage) add("图片")
        }.joinToString("、").ifBlank { "内容" }
        return "已装应用直达 · 支持$caps"
    }
    val host = runCatching { android.net.Uri.parse(rule.schemeTemplate).host.orEmpty() }
        .getOrDefault("")
        .removePrefix("www.")
    return if (host.isNotBlank()) "网页直达 · $host" else rule.schemeTemplate
}
