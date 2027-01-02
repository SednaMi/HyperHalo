package com.hyperhalo.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.core.spring
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import com.hyperhalo.ui.screens.OverviewScreen
import com.hyperhalo.ui.screens.RoutesScreen
import com.hyperhalo.ui.screens.SettingsScreen
import com.hyperhalo.ui.theme.AppIcons
import com.hyperhalo.ui.theme.HyperHaloTheme
import com.hyperhalo.ui.theme.LocalReducedMotion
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
    val haptic = LocalHapticFeedback.current
    val reducedMotion = LocalReducedMotion.current
    val titles = remember { listOf("HyperHalo", "路由规则", "设置") }
    val sb0 = MiuixScrollBehavior(rememberTopAppBarState())
    val sb1 = MiuixScrollBehavior(rememberTopAppBarState())
    val sb2 = MiuixScrollBehavior(rememberTopAppBarState())
    val scrollBehaviors = remember(sb0, sb1, sb2) { listOf(sb0, sb1, sb2) }
    val selectedTab by remember { derivedStateOf { pagerState.targetPage } }
    val pageSpring = remember { spring<Float>(dampingRatio = 0.88f, stiffness = 700f) }

    var overviewScrollTopTick by remember { mutableIntStateOf(0) }
    var routesScrollTopTick by remember { mutableIntStateOf(0) }
    var settingsScrollTopTick by remember { mutableIntStateOf(0) }

    fun navigateToTab(index: Int) {
        if (selectedTab != index) {
            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            scope.launch {
                if (reducedMotion) {
                    pagerState.scrollToPage(index)
                } else {
                    pagerState.animateScrollToPage(index, animationSpec = pageSpring)
                }
            }
        } else {
            // Re-tapping the active tab smoothly returns its list to the top (iOS / HyperOS convention)
            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            when (index) {
                0 -> overviewScrollTopTick += 1
                1 -> routesScrollTopTick += 1
                else -> settingsScrollTopTick += 1
            }
        }
    }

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
                    onClick = { navigateToTab(0) },
                    icon = AppIcons.Portal,
                    label = "总览"
                )
                NavigationBarItem(
                    selected = selectedTab == 1,
                    onClick = { navigateToTab(1) },
                    icon = AppIcons.Routes,
                    label = "路由规则"
                )
                NavigationBarItem(
                    selected = selectedTab == 2,
                    onClick = { navigateToTab(2) },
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
                0 -> OverviewScreen(
                    contentPadding = innerPadding,
                    scrollBehavior = scrollBehaviors[0],
                    scrollToTopTrigger = overviewScrollTopTick
                )
                1 -> RoutesScreen(
                    contentPadding = innerPadding,
                    scrollBehavior = scrollBehaviors[1],
                    isActive = selectedTab == 1,
                    scrollToTopTrigger = routesScrollTopTick
                )
                else -> SettingsScreen(
                    contentPadding = innerPadding,
                    scrollBehavior = scrollBehaviors[2],
                    isActive = selectedTab == 2,
                    scrollToTopTrigger = settingsScrollTopTick
                )
            }
        }
    }
}
