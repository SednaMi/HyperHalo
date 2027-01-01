package com.hyperhalo.core

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Discovers installed Android ACTION_SEND share targets (images and text/plain),
 * groups them by package for sidebar app discovery, and keeps each app's registered
 * share activities ordered for secondary hover menu actions.
 */
object ShareTargetScanner {

    data class ShareActivityTarget(
        val packageName: String,
        val activityName: String,
        val label: String,
        val appName: String,
        val supportsText: Boolean,
        val supportsImage: Boolean
    )

    data class DiscoveredShareApp(
        val packageName: String,
        val appName: String,
        val ruleId: String,
        val supportsText: Boolean,
        val supportsImage: Boolean,
        val textActivities: List<ShareActivityTarget>,
        val imageActivities: List<ShareActivityTarget>
    ) {
        fun toRouteRule(): RouteRule = RouteRule(
            id = ruleId,
            name = appName.ifBlank { packageName },
            packageName = packageName,
            category = IntentCategory.SOCIAL,
            schemeTemplate = "action://share",
            supportsText = supportsText,
            supportsImage = supportsImage,
            enabled = true,
            kind = TargetKind.APP
        )
    }

    data class ShareDiscoverySnapshot(
        val apps: List<DiscoveredShareApp>,
        val activitiesByPackage: Map<String, DiscoveredShareApp>
    ) {
        companion object {
            val EMPTY = ShareDiscoverySnapshot(emptyList(), emptyMap())
        }
    }

    internal data class RawShareEntry(
        val packageName: String,
        val activityName: String,
        val label: String,
        val appName: String,
        val supportsText: Boolean,
        val supportsImage: Boolean
    )

    private const val CACHE_TTL_MS = 60_000L

    private val EXCLUDED_PACKAGES = setOf(
        "com.android.bluetooth",
        "com.android.printspooler",
        "com.google.android.gms",
        "com.google.android.marvin.talkback",
        "com.android.nfc",
        "com.android.shell",
        "com.android.systemui",
        "android",
        "com.miui.bugreport"
    )

    private val POPULAR_DISCOVERED_ORDER = listOf(
        "com.miui.voiceassist",
        "com.xiaomi.subscreencenter",
        "com.miui.mishare.connectivity",
        "com.android.mms",
        "com.miui.newmidrive",
        "com.xiaomi.scanner",
        "com.google.android.apps.antigravity",
        "com.discord",
        "com.instagram.android",
        "notion.id",
        "com.tencent.androidqqmail",
        "com.tencent.wetype",
        "ceui.pixiv.pshaft",
        "bin.mt.plus",
        "com.microsoft.office.outlook",
        "com.microsoft.teams",
        "com.android.email",
        "com.google.android.googlequicksearchbox"
    )

    private val popularRankByPackage: Map<String, Int> =
        POPULAR_DISCOVERED_ORDER.withIndex().associate { (index, pkg) -> pkg to index }

    private val nonIdCharRegex = Regex("[^A-Za-z0-9_]")
    private val whitespaceRegex = Regex("""\s+""")

    private val scanExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "HyperHalo-ShareScan").apply { isDaemon = true }
    }
    private val scanInFlight = AtomicBoolean(false)

    @Volatile
    private var cachedSnapshot: ShareDiscoverySnapshot = ShareDiscoverySnapshot.EMPTY

    @Volatile
    private var lastScanUptimeMs: Long = 0L

    internal fun buildShareRuleId(packageName: String): String {
        val sanitizedPkg = packageName.replace(nonIdCharRegex, "_").trim('_').ifBlank { "app" }
        val full = "share_$sanitizedPkg"
        if (full.length <= 64) return full
        val hash = (packageName.hashCode() and Int.MAX_VALUE).toString(16)
        return full.take(64 - hash.length - 1) + "_" + hash
    }

    internal fun aggregateRawEntries(
        entries: List<RawShareEntry>,
        selfPackage: String = ""
    ): ShareDiscoverySnapshot {
        if (entries.isEmpty()) return ShareDiscoverySnapshot.EMPTY

        val mergedByComponent = LinkedHashMap<String, RawShareEntry>()
        for (entry in entries) {
            val pkg = entry.packageName.trim()
            val act = entry.activityName.trim()
            if (pkg.isBlank() || act.isBlank()) continue
            if (selfPackage.isNotBlank() && pkg == selfPackage) continue
            if (pkg in EXCLUDED_PACKAGES) continue
            if (!entry.supportsText && !entry.supportsImage) continue

            val key = "$pkg/$act"
            val cleanLabel = entry.label.replace(whitespaceRegex, " ").trim()
            val cleanAppName = entry.appName.replace(whitespaceRegex, " ").trim()
            val existing = mergedByComponent[key]
            if (existing == null) {
                mergedByComponent[key] = RawShareEntry(
                    packageName = pkg,
                    activityName = act,
                    label = cleanLabel,
                    appName = cleanAppName,
                    supportsText = entry.supportsText,
                    supportsImage = entry.supportsImage
                )
            } else {
                mergedByComponent[key] = existing.copy(
                    label = existing.label.ifBlank { cleanLabel },
                    appName = existing.appName.ifBlank { cleanAppName },
                    supportsText = existing.supportsText || entry.supportsText,
                    supportsImage = existing.supportsImage || entry.supportsImage
                )
            }
        }

        if (mergedByComponent.isEmpty()) return ShareDiscoverySnapshot.EMPTY

        val grouped = LinkedHashMap<String, MutableList<ShareActivityTarget>>()
        for (raw in mergedByComponent.values) {
            val resolvedAppName = raw.appName.ifBlank { raw.packageName }
            val resolvedLabel = raw.label.ifBlank { resolvedAppName }
            grouped.getOrPut(raw.packageName) { mutableListOf() }.add(
                ShareActivityTarget(
                    packageName = raw.packageName,
                    activityName = raw.activityName,
                    label = resolvedLabel,
                    appName = resolvedAppName,
                    supportsText = raw.supportsText,
                    supportsImage = raw.supportsImage
                )
            )
        }

        val apps = grouped.map { (pkg, allTargets) ->
            val appName = allTargets.firstOrNull { it.appName.isNotBlank() }?.appName ?: pkg
            val textTargets = orderAndDedupeActivities(pkg, allTargets.filter { it.supportsText })
            val imageTargets = orderAndDedupeActivities(pkg, allTargets.filter { it.supportsImage })
            DiscoveredShareApp(
                packageName = pkg,
                appName = appName,
                ruleId = buildShareRuleId(pkg),
                supportsText = textTargets.isNotEmpty(),
                supportsImage = imageTargets.isNotEmpty(),
                textActivities = textTargets,
                imageActivities = imageTargets
            )
        }.sortedWith(
            compareBy<DiscoveredShareApp> { popularRankByPackage[it.packageName] ?: Int.MAX_VALUE }
                .thenBy { it.appName.lowercase() }
                .thenBy { it.packageName }
        )

        return ShareDiscoverySnapshot(
            apps = apps,
            activitiesByPackage = apps.associateBy { it.packageName }
        )
    }

    private fun orderAndDedupeActivities(
        packageName: String,
        targets: List<ShareActivityTarget>
    ): List<ShareActivityTarget> {
        if (targets.isEmpty()) return emptyList()
        val primaryName = pickPrimaryShareActivity(
            targetPkg = packageName,
            candidateActivities = targets.map { it.activityName }
        )
        val ordered = if (primaryName != null) {
            val primary = targets.firstOrNull { it.activityName == primaryName }
            if (primary != null) {
                buildList(targets.size) {
                    add(primary)
                    for (t in targets) {
                        if (t.activityName != primaryName) add(t)
                    }
                }
            } else {
                targets
            }
        } else {
            targets
        }

        val seenLabels = HashSet<String>(ordered.size)
        val deduped = ArrayList<ShareActivityTarget>(ordered.size)
        for (target in ordered) {
            val labelKey = target.label.replace(whitespaceRegex, " ").trim().lowercase()
            if (labelKey.isBlank() || seenLabels.add(labelKey)) {
                deduped.add(target)
            }
        }
        return deduped
    }

    fun getSnapshotCached(context: Context): ShareDiscoverySnapshot {
        val appContext = context.applicationContext ?: context
        val now = SystemClock.uptimeMillis()
        val cached = cachedSnapshot
        if (lastScanUptimeMs == 0L || now - lastScanUptimeMs >= CACHE_TTL_MS) {
            warmUpAsync(appContext)
        }
        return cached
    }

    fun warmUpAsync(context: Context) {
        val appContext = context.applicationContext ?: context
        if (!scanInFlight.compareAndSet(false, true)) return
        runCatching {
            scanExecutor.execute {
                try {
                    scanNow(appContext)
                } finally {
                    scanInFlight.set(false)
                }
            }
        }.onFailure {
            scanInFlight.set(false)
        }
    }

    fun scanNow(context: Context): ShareDiscoverySnapshot {
        val appContext = context.applicationContext ?: context
        val pm = appContext.packageManager ?: return cachedSnapshot
        val entries = mutableListOf<RawShareEntry>()
        val selfPkg = appContext.packageName
        queryMimeEntries(pm, "image/*", supportsText = false, supportsImage = true, selfPackage = selfPkg, out = entries)
        queryMimeEntries(pm, "text/plain", supportsText = true, supportsImage = false, selfPackage = selfPkg, out = entries)
        val snapshot = aggregateRawEntries(entries, selfPackage = selfPkg)
        cachedSnapshot = snapshot
        lastScanUptimeMs = SystemClock.uptimeMillis()
        return snapshot
    }

    fun invalidateCache() {
        cachedSnapshot = ShareDiscoverySnapshot.EMPTY
        lastScanUptimeMs = 0L
    }

    private fun queryMimeEntries(
        pm: PackageManager,
        mimeType: String,
        supportsText: Boolean,
        supportsImage: Boolean,
        selfPackage: String,
        out: MutableList<RawShareEntry>
    ) {
        val queryIntent = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
        }
        val resolveInfos = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(
                    queryIntent,
                    PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(queryIntent, PackageManager.MATCH_DEFAULT_ONLY)
            }
        }.getOrDefault(emptyList())

        for (info in resolveInfos) {
            val actInfo = info.activityInfo ?: continue
            val pkg = actInfo.packageName.orEmpty()
            val act = actInfo.name.orEmpty()
            if (pkg.isBlank() || act.isBlank()) continue
            if (selfPackage.isNotBlank() && pkg == selfPackage) continue
            if (pkg in EXCLUDED_PACKAGES) continue
            if (!actInfo.exported || !actInfo.applicationInfo.enabled) continue
            if (!actInfo.permission.isNullOrBlank()) continue

            val enabledSetting = runCatching {
                pm.getComponentEnabledSetting(ComponentName(pkg, act))
            }.getOrDefault(PackageManager.COMPONENT_ENABLED_STATE_DEFAULT)
            val isEffectivelyEnabled = when (enabledSetting) {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER,
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED -> false
                else -> actInfo.enabled
            }
            if (!isEffectivelyEnabled) continue

            val rawLabel = runCatching { info.loadLabel(pm)?.toString()?.trim().orEmpty() }
                .getOrDefault("")
            val appName = runCatching {
                pm.getApplicationLabel(actInfo.applicationInfo)?.toString()?.trim().orEmpty()
            }.getOrDefault(pkg)

            out += RawShareEntry(
                packageName = pkg,
                activityName = act,
                label = rawLabel,
                appName = appName,
                supportsText = supportsText,
                supportsImage = supportsImage
            )
        }
    }
}
