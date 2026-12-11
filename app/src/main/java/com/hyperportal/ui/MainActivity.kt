package com.hyperportal.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import com.hyperportal.ui.screens.OverviewScreen
import com.hyperportal.ui.screens.RoutesScreen
import com.hyperportal.ui.screens.SettingsScreen
import com.hyperportal.ui.theme.AppIcons
import com.hyperportal.ui.theme.HyperPortalTheme
import top.yukonga.miuix.kmp.basic.NavigationBar
import top.yukonga.miuix.kmp.basic.NavigationBarItem
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.TopAppBar

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            HyperPortalTheme {
                HyperPortalRoot()
            }
        }
    }
}

@Composable
private fun HyperPortalRoot() {
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    val titles = listOf("HyperPortal", "路由规则", "AI 与设置")

    Scaffold(
        topBar = {
            TopAppBar(title = titles[selectedTab])
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    icon = AppIcons.Portal,
                    label = "总览"
                )
                NavigationBarItem(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    icon = AppIcons.Routes,
                    label = "路由规则"
                )
                NavigationBarItem(
                    selected = selectedTab == 2,
                    onClick = { selectedTab = 2 },
                    icon = AppIcons.Settings,
                    label = "AI 与设置"
                )
            }
        }
    ) { innerPadding ->
        when (selectedTab) {
            0 -> OverviewScreen(contentPadding = innerPadding)
            1 -> RoutesScreen(contentPadding = innerPadding)
            else -> SettingsScreen(contentPadding = innerPadding)
        }
    }
}
