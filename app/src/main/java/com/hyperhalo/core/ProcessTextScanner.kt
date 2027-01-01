package com.hyperhalo.core

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build

/**
 * Discovers installed Android ACTION_PROCESS_TEXT services (e.g. translators, dictionaries,
 * note/AI helpers) and filters out entries that duplicate HyperHalo's own built-in drag targets.
 */
object ProcessTextScanner {

    data class ProcessTextServiceInfo(
        val id: String,
        val label: String,
        val appName: String,
        val packageName: String,
        val activityName: String
    ) {
        fun toRouteRule(): RouteRule = RouteRule(
            id = id,
            name = label.ifBlank { appName },
            packageName = packageName,
            category = IntentCategory.SEARCH,
            schemeTemplate = "action://process_text",
            supportsText = true,
            supportsImage = false,
            enabled = true,
            kind = TargetKind.PROCESS_TEXT,
            activityName = activityName
        )
    }

    private val REDUNDANT_KEYWORDS = listOf(
        "复制", "copy", "分享", "share", "搜索", "web search", "bing", "google search"
    )

    fun scanAvailableServices(
        context: Context,
        existingRules: List<RouteRule> = IntentRouter.allRules()
    ): List<ProcessTextServiceInfo> {
        val pm = context.packageManager ?: return emptyList()
        val queryIntent = Intent(Intent.ACTION_PROCESS_TEXT).apply {
            type = "text/plain"
        }
        val resolveInfos = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(
                    queryIntent,
                    PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_ALL.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(queryIntent, PackageManager.MATCH_ALL)
            }
        }.getOrDefault(emptyList())

        val existingComponentKeys = existingRules.mapNotNull { rule ->
            val act = rule.activityName?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            "${rule.packageName}/$act"
        }.toSet()

        val existingProcessTextPkgs = existingRules
            .filter { it.schemeTemplate == "action://process_text" || it.id == "gemini" }
            .map { it.packageName }
            .filter { it.isNotBlank() }
            .toSet()

        val existingRuleIds = existingRules.mapTo(HashSet(existingRules.size)) { it.id }
        val seenComponents = HashSet<String>()
        val results = mutableListOf<ProcessTextServiceInfo>()

        for (info in resolveInfos) {
            val actInfo = info.activityInfo ?: continue
            val pkg = actInfo.packageName.orEmpty()
            val act = actInfo.name.orEmpty()
            if (pkg.isBlank() || act.isBlank()) continue
            if (pkg == context.packageName) continue
            if (!actInfo.exported || !actInfo.enabled || !actInfo.applicationInfo.enabled) continue
            if (!actInfo.permission.isNullOrBlank()) continue

            val compKey = "$pkg/$act"
            if (!seenComponents.add(compKey)) continue
            if (compKey in existingComponentKeys) continue

            val rawLabel = runCatching { info.loadLabel(pm)?.toString()?.trim().orEmpty() }
                .getOrDefault("")
            val appName = runCatching {
                pm.getApplicationLabel(actInfo.applicationInfo)?.toString()?.trim().orEmpty()
            }.getOrDefault(pkg)

            if (isDuplicateOfBuiltIn(pkg, rawLabel, existingProcessTextPkgs)) continue

            val stableId = buildServiceRuleId(pkg, act)
            if (stableId in existingRuleIds) continue

            results += ProcessTextServiceInfo(
                id = stableId,
                label = rawLabel.ifBlank { appName },
                appName = appName,
                packageName = pkg,
                activityName = act
            )
        }

        return results.sortedWith(compareBy<ProcessTextServiceInfo> { it.label }.thenBy { it.appName })
    }

    internal fun isDuplicateOfBuiltIn(
        packageName: String,
        label: String,
        existingProcessTextPackages: Set<String>
    ): Boolean {
        if (packageName in existingProcessTextPackages) return true
        // Skip Google Search / Gemini gateway already covered by built-in Gemini & Browser targets
        if (packageName == "com.google.android.googlequicksearchbox") return true
        val lower = label.lowercase()
        if (lower.isNotBlank() && REDUNDANT_KEYWORDS.any { lower == it }) return true
        return false
    }

    private val nonIdCharRegex = Regex("[^A-Za-z0-9_]")

    internal fun buildServiceRuleId(packageName: String, activityName: String): String {
        val shortAct = activityName.substringAfterLast('.').ifBlank { "act" }
        val sanitizedPkg = packageName.replace(nonIdCharRegex, "_")
        val sanitizedAct = shortAct.replace(nonIdCharRegex, "_")
        val full = "pt_${sanitizedPkg}_$sanitizedAct"
        if (full.length <= 64) return full
        val hash = ((packageName + "/" + activityName).hashCode() and Int.MAX_VALUE).toString(16)
        return full.take(64 - hash.length - 1) + "_" + hash
    }
}
