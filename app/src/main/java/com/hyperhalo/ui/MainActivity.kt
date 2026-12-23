package com.hyperhalo.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import com.hyperhalo.core.PortalPrefs
import com.hyperhalo.core.TransferStationStore
import com.hyperhalo.ui.screens.OverviewScreen
import com.hyperhalo.ui.screens.RoutesScreen
import com.hyperhalo.ui.screens.SettingsScreen
import com.hyperhalo.ui.theme.AppIcons
import com.hyperhalo.ui.theme.HyperHaloTheme
import top.yukonga.miuix.kmp.basic.NavigationBar
import top.yukonga.miuix.kmp.basic.NavigationBarItem
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.TopAppBar

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PortalPrefs.init(applicationContext)
        TransferStationStore.init(applicationContext)
        enableEdgeToEdge()
        setContent {
            HyperHaloTheme {
                HyperHaloRoot()
            }
        }
    }
}

@Composable
private fun HyperHaloRoot() {
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    val titles = listOf("HyperHalo", "路由规则", "设置")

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
                    label = "设置"
                )
            }
        }
    ) { innerPadding ->
        Crossfade(
            targetState = selectedTab,
            animationSpec = tween(durationMillis = 180),
            label = "main_tab"
        ) { tab ->
            when (tab) {
                0 -> OverviewScreen(contentPadding = innerPadding)
                1 -> RoutesScreen(contentPadding = innerPadding)
                else -> SettingsScreen(contentPadding = innerPadding)
            }
        }
    }
}
