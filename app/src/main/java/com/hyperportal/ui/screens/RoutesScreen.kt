package com.hyperportal.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.hyperportal.core.IntentCategory
import com.hyperportal.core.IntentRouter
import com.hyperportal.core.PortalPrefs
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.preference.SwitchPreference

@Composable
fun RoutesScreen(contentPadding: PaddingValues) {
    val settings by PortalPrefs.settings.collectAsState()
    val allRules = IntentRouter.builtInRules + PortalPrefs.getCustomRules()
    val grouped = IntentCategory.entries.mapNotNull { cat ->
        val list = allRules.filter { it.category == cat }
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
        grouped.forEach { (category, rules) ->
            item(key = "header_${category.name}") {
                SmallTitle(text = category.displayName)
            }
            item(key = "card_${category.name}") {
                Card(modifier = Modifier.fillMaxWidth()) {
                    rules.forEach { rule ->
                        val enabled = rule.id !in settings.disabledRuleIds
                        val caps = buildList {
                            if (rule.supportsText) add("文本")
                            if (rule.supportsImage) add("图片")
                        }.joinToString(" / ")

                        SwitchPreference(
                            title = rule.name,
                            summary = "${rule.packageName} · 支持 $caps",
                            checked = enabled,
                            onCheckedChange = { checked ->
                                PortalPrefs.toggleRule(rule.id, checked)
                            }
                        )
                    }
                }
            }
        }
    }
}
