package com.hyperportal.ui.screens

import android.content.Intent
import android.net.Uri
import android.provider.Settings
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
    val activated = remember { HyperPortalApp.isModuleActivated() }
    val canDrawOverlays = Settings.canDrawOverlays(context)
    var testInput by remember {
        mutableStateOf("公司在坂田万科，我一会儿先去公司，再去深圳市民中心")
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
                            "HyperOS 4 自由小窗与跨应用底层抓取钩子已就绪。"
                        } else {
                            "请在 LSPosed 中勾选 HyperPortal 及其默认作用域，重启后生效。当前仍可在下方测试悬浮任意门。"
                        },
                        fontSize = 13.sp,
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
                        summary = "双侧任意门与悬停面板需要悬浮窗权限",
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

        item { SmallTitle(text = "开门与交互") }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                SwitchPreference(
                    title = "启用 HyperPortal 任意门",
                    summary = "总开关，关闭后停止响应长按拖拽抓取",
                    checked = settings.moduleEnabled,
                    onCheckedChange = { checked -> PortalPrefs.update { it.copy(moduleEnabled = checked) } }
                )
                SwitchPreference(
                    title = "右侧边缘开门",
                    summary = "右手长按内容向右滑呼出任意门",
                    checked = settings.enableRightEdge,
                    onCheckedChange = { checked -> PortalPrefs.update { it.copy(enableRightEdge = checked) } }
                )
                SwitchPreference(
                    title = "左侧边缘开门",
                    summary = "左手长按内容向左滑呼出任意门",
                    checked = settings.enableLeftEdge,
                    onCheckedChange = { checked -> PortalPrefs.update { it.copy(enableLeftEdge = checked) } }
                )
                SwitchPreference(
                    title = "支持松手悬停",
                    summary = "拖入侧边栏后可松手自由点击，无需死按屏幕",
                    checked = settings.hoverToPin,
                    onCheckedChange = { checked -> PortalPrefs.update { it.copy(hoverToPin = checked) } }
                )
                SwitchPreference(
                    title = "HyperOS 自由小窗直达",
                    summary = "跳转目标 App 时自动以小窗弹出，用完即走",
                    checked = settings.openInFreeform,
                    onCheckedChange = { checked -> PortalPrefs.update { it.copy(openInFreeform = checked) } }
                )
            }
        }

        item { SmallTitle(text = "实时体验测试") }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    TextField(
                        value = testInput,
                        onValueChange = { testInput = it },
                        label = "输入测试文案（地址 / 淘口令 / 剧名 / 问吃什么）",
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Button(
                            onClick = {
                                PortalOverlayService.openDemo(context, testInput, PortalSide.LEFT)
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(text = "左侧呼出")
                        }
                        Button(
                            onClick = {
                                PortalOverlayService.openDemo(context, testInput, PortalSide.RIGHT)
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
