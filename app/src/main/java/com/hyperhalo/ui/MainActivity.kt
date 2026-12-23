package com.hyperhalo.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import com.hyperhalo.core.PortalPrefs
import com.hyperhalo.core.TransferStationStore
import com.hyperhalo.ui.screens.OverviewScreen
import com.hyperhalo.ui.screens.RoutesScreen
import com.hyperhalo.ui.screens.SettingsScreen
import com.hyperhalo.ui.theme.AppIcons
import com.hyperhalo.ui.theme.HyperHaloTheme
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.NavigationBar
import top.yukonga.miuix.kmp.basic.NavigationBarItem
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.basic.rememberTopAppBarState

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PortalPrefs.init(applicationContext)
        TransferStationStore.init(applicationContext)
        enableEdgeToEdge()
        window.isNavigationBarContrastEnforced = false
        setContent {
            HyperHaloTheme {
                HyperHaloRoot()
            }
        }
    }
}

@Composable
private fun HyperHaloRoot() {
    val pagerState = rememberPagerState(initialPage = 0, pageCount = { 3 })
    val scope = rememberCoroutineScope()
    val titles = listOf("HyperHalo", "路由规则", "设置")
    val scrollBehaviors = listOf(
        MiuixScrollBehavior(rememberTopAppBarState()),
        MiuixScrollBehavior(rememberTopAppBarState()),
        MiuixScrollBehavior(rememberTopAppBarState())
    )
    val selectedTab = pagerState.currentPage

    Scaffold(
        topBar = {
            TopAppBar(
                title = titles[selectedTab],
                scrollBehavior = scrollBehaviors[selectedTab]
            )
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = selectedTab == 0,
                    onClick = { scope.launch { pagerState.animateScrollToPage(0) } },
                    icon = AppIcons.Portal,
                    label = "总览"
                )
                NavigationBarItem(
                    selected = selectedTab == 1,
                    onClick = { scope.launch { pagerState.animateScrollToPage(1) } },
                    icon = AppIcons.Routes,
                    label = "路由规则"
                )
                NavigationBarItem(
                    selected = selectedTab == 2,
                    onClick = { scope.launch { pagerState.animateScrollToPage(2) } },
                    icon = AppIcons.Settings,
                    label = "设置"
                )
            }
        }
    ) { innerPadding ->
        HorizontalPager(
            state = pagerState,
            beyondViewportPageCount = 2,
            userScrollEnabled = false
        ) { page ->
            when (page) {
                0 -> OverviewScreen(contentPadding = innerPadding, scrollBehavior = scrollBehaviors[0])
                1 -> RoutesScreen(contentPadding = innerPadding, scrollBehavior = scrollBehaviors[1])
                else -> SettingsScreen(contentPadding = innerPadding, scrollBehavior = scrollBehaviors[2])
            }
        }
    }
}
