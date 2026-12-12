package com.hyperportal.ui.screens

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hyperportal.HyperPortalApp
import com.hyperportal.core.PortalPrefs
import com.hyperportal.core.PortalSide
import com.hyperportal.core.RootScreenCapture
import com.hyperportal.overlay.PortalOverlayService
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
fun OverviewScreen(contentPadding: PaddingValues) {
    val context = LocalContext.current
    val settings by PortalPrefs.settings.collectAsState()
    val xposedService by HyperPortalApp.xposedService.collectAsState()
    val activated = xposedService != null
    val canDrawOverlays = Settings.canDrawOverlays(context)
    var rootAvailable by remember { mutableStateOf<Boolean?>(null) }
    var testInput by remember {
        mutableStateOf("帮我总结一下这段话的核心重点，并给出3条行动建议")
    }

    LaunchedEffect(Unit) {
        rootAvailable = RootScreenCapture.checkRootAvailable()
        if (canDrawOverlays && settings.moduleEnabled && settings.showEdgeHandle) {
            PortalOverlayService.syncEdgeHandle(context)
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
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = if (activated) "LSPosed 模块已激活" else "LSPosed 模块未激活",
                        fontSize = 18.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (activated) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurface
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = if (activated) {
                            "已接管系统传送门与自由小窗，任意页面长按文字或图片即可拖给 Gemini / 微信 / 高德。"
                        } else {
                            "请在 LSPosed 中勾选 HyperPortal（系统框架、传送门及常用 App），重启后长按即可触发。下方可先体验拖拽图标栏。"
                        },
                        fontSize = 13.sp,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    val overlayLabel = if (canDrawOverlays) "悬浮窗：已授权" else "悬浮窗：未授权"
                    val rootLabel = when (rootAvailable) {
                        true -> "Root：已授权"
                        false -> "Root：未授权"
                        null -> "Root：检测中…"
                    }
                    val service = xposedService
                    val fwLabel = if (service != null) {
                        "  ·  ${service.frameworkName} ${service.frameworkVersion} (API ${service.apiVersion})"
                    } else {
                        ""
                    }
                    Text(
                        text = "$overlayLabel  ·  $rootLabel$fwLabel",
                        fontSize = 12.sp,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                    )
                }
            }
        }

        if (!canDrawOverlays) {
            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    ArrowPreference(
                        title = "授予悬浮窗权限",
                        summary = "侧边拖拽图标栏需要悬浮窗权限",
                        onClick = {
                            val intent = Intent(
                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:${context.packageName}")
                            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            context.startActivity(intent)
                        }
                    )
                }
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                ArrowPreference(
                    title = "打开小米原生传送门设置",
                    summary = "确保系统「传送门」长按开关已开启，即可直接借力系统长按抓取",
                    onClick = {
                        val ok = runCatching {
                            context.startActivity(
                                Intent("com.miui.contentextension.action.TAPLUS_SETTINGS")
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                            true
                        }.getOrDefault(false)
                        if (!ok) {
                            Toast.makeText(context, "未找到小米传送门设置页", Toast.LENGTH_SHORT).show()
                        }
                    }
                )
            }
        }

        item { SmallTitle(text = "交互与开门方式") }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                SwitchPreference(
                    title = "启用 HyperPortal 任意门",
                    summary = "总开关",
                    checked = settings.moduleEnabled,
                    onCheckedChange = { checked ->
                        PortalPrefs.update { it.copy(moduleEnabled = checked) }
                        PortalOverlayService.syncEdgeHandle(context)
                    }
                )
                SwitchPreference(
                    title = "接管小米传送门弹窗（推荐）",
                    summary = "长按触发传送门后，直接弹出 HyperPortal 侧边拖拽栏并隐藏老旧卡片",
                    checked = settings.takeoverTaplusPopup,
                    onCheckedChange = { checked ->
                        PortalPrefs.update { it.copy(takeoverTaplusPopup = checked) }
                    }
                )
                SwitchPreference(
                    title = "HyperOS 自由小窗直达",
                    summary = "拖到目标应用松手时，自动以系统小窗弹出，用完即走",
                    checked = settings.openInFreeform,
                    onCheckedChange = { checked -> PortalPrefs.update { it.copy(openInFreeform = checked) } }
                )
                SwitchPreference(
                    title = "打开应用时顺手复制文本",
                    summary = "拖到 Gemini / DeepSeek / 淘宝时同步写入剪贴板，方便随时粘贴",
                    checked = settings.autoCopyOnLaunch,
                    onCheckedChange = { checked -> PortalPrefs.update { it.copy(autoCopyOnLaunch = checked) } }
                )
                Column(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "侧边栏默认停靠位置",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        color = MiuixTheme.colorScheme.onSurface
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        listOf(
                            "RIGHT" to "固定右侧",
                            "LEFT" to "固定左侧",
                            "AUTO" to "跟随按压"
                        ).forEach { (mode, label) ->
                            val selected = settings.defaultDockSide == mode
                            Button(
                                onClick = {
                                    PortalPrefs.update { it.copy(defaultDockSide = mode) }
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(text = if (selected) "✓ $label" else label)
                            }
                        }
                    }
                    Text(
                        text = "推荐固定右侧，方便右手单手大拇指直接拖入图标；侧边栏底部也随时可点 ⇄ 临时换边。",
                        fontSize = 12.sp,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                    )
                }
                SwitchPreference(
                    title = "显示备用边缘触发条",
                    summary = "仅在不用传送门时作为补充，轻点即可读取剪贴板或截屏",
                    checked = settings.showEdgeHandle,
                    onCheckedChange = { checked ->
                        PortalPrefs.update { it.copy(showEdgeHandle = checked) }
                        PortalOverlayService.syncEdgeHandle(context)
                    }
                )
                Column(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "长按判定时长（当前 ${settings.longPressDelayMs}ms）",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        color = MiuixTheme.colorScheme.onSurface
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        listOf(500, 680, 900, 1200).forEach { ms ->
                            val selected = settings.longPressDelayMs == ms
                            Button(
                                onClick = {
                                    PortalPrefs.update { it.copy(longPressDelayMs = ms) }
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(text = if (selected) "✓ $ms" else "$ms")
                            }
                        }
                    }
                    Text(
                        text = "调整模块长按防误触时长；若系统自带传送门触发太快，可在「系统设置 → 无障碍 → 触摸和按住延迟」中调成中/长。",
                        fontSize = 12.sp,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary
                    )
                }
            }
        }

        item { SmallTitle(text = "实时体验拖拽图标栏") }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = { testInput = "帮我总结一下这段英文的重点：HyperOS 4 Freeform Windowing" },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(text = "问 Gemini")
                        }
                        Button(
                            onClick = { testInput = "深圳湾万象城" },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(text = "查地址")
                        }
                        Button(
                            onClick = { testInput = "￥Ab12Cd34Ef￥ 降噪耳机" },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(text = "淘口令")
                        }
                    }
                    TextField(
                        value = testInput,
                        onValueChange = { testInput = it },
                        label = "测试内容（呼出后可按住卡片拖向侧边图标）",
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Button(
                            onClick = {
                                val dm = context.resources.displayMetrics
                                PortalOverlayService.openDemo(
                                    context,
                                    testInput,
                                    PortalSide.LEFT,
                                    touchX = dm.widthPixels * 0.54f,
                                    touchY = dm.heightPixels * 0.45f
                                )
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(text = "左侧呼出")
                        }
                        Button(
                            onClick = {
                                val dm = context.resources.displayMetrics
                                PortalOverlayService.openDemo(
                                    context,
                                    testInput,
                                    PortalSide.RIGHT,
                                    touchX = dm.widthPixels * 0.46f,
                                    touchY = dm.heightPixels * 0.45f
                                )
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(text = "右侧呼出")
                        }
                    }
                }
            }
        }
    }
}
