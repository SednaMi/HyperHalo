package com.hyperhalo.core

import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.content.FileProvider
import com.hyperhalo.BuildConfig
import com.hyperhalo.HyperHaloApp
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Lightweight in-memory ring-buffer diagnostic logger + one-click log exporter for SettingsScreen.
 * Zero continuous disk I/O; writes only when the user explicitly exports runtime logs.
 */
object DiagnosticLogger {

    private const val MAX_ENTRIES = 400
    private val lock = Any()
    private val entries = ArrayDeque<String>(MAX_ENTRIES)
    private val timeFormat = ThreadLocal.withInitial {
        SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    }
    private val fileTimeFormat = ThreadLocal.withInitial {
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
    }

    fun i(tag: String, message: String) {
        Log.i(tag, message)
        append("I", tag, message)
    }

    fun w(tag: String, message: String, throwable: Throwable? = null) {
        if (throwable != null) {
            Log.w(tag, message, throwable)
            append("W", tag, "$message | ${throwable.javaClass.simpleName}: ${throwable.message}")
        } else {
            Log.w(tag, message)
            append("W", tag, message)
        }
    }

    fun e(tag: String, message: String, throwable: Throwable? = null) {
        if (throwable != null) {
            Log.e(tag, message, throwable)
            append("E", tag, "$message | ${throwable.javaClass.simpleName}: ${throwable.message}")
        } else {
            Log.e(tag, message)
            append("E", tag, message)
        }
    }

    private fun append(level: String, tag: String, message: String) {
        val ts = timeFormat.get()?.format(Date()) ?: "00:00:00.000"
        val line = "$ts $level/$tag: $message"
        synchronized(lock) {
            if (entries.size >= MAX_ENTRIES) {
                entries.removeFirst()
            }
            entries.addLast(line)
        }
    }

    fun snapshotLines(): List<String> = synchronized(lock) { entries.toList() }

    fun buildExportContent(context: Context): String {
        val sb = StringBuilder(4096)
        val settings = PortalPrefs.settings.value
        val xposed = HyperHaloApp.xposedService.value

        sb.appendLine("===== HyperHalo Diagnostic Log =====")
        sb.appendLine("ExportedAt: ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(Date())}")
        sb.appendLine("AppVersion: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) debug=${BuildConfig.DEBUG}")
        sb.appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})")
        sb.appendLine("Android: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
        sb.appendLine("XposedActive: ${xposed != null} ${xposed?.let { "${it.frameworkName} ${it.frameworkVersion} API ${it.apiVersion}" } ?: ""}")
        sb.appendLine("Settings: enabled=${settings.moduleEnabled}, dockSide=${settings.defaultDockSide}, freeform=${settings.openInFreeform}, taplus=${settings.hookMiuiContentExtension}, takeover=${settings.takeoverTaplusPopup}, bypassCloudBlacklist=${settings.bypassTaplusCloudBlacklist}, longPress=${settings.bypassAppLongPressBlock}")
        sb.appendLine("Rules: custom=${PortalPrefs.getCustomRules().size}, disabled=${settings.disabledRuleIds.size}, blacklist=${settings.blacklistedPackages.size}")
        sb.appendLine()

        sb.appendLine("----- In-App Ring Buffer (${snapshotLines().size} lines) -----")
        val buffered = snapshotLines()
        if (buffered.isEmpty()) {
            sb.appendLine("(no in-app events recorded yet)")
        } else {
            buffered.forEach { sb.appendLine(it) }
        }
        sb.appendLine()

        sb.appendLine("----- Recent Logcat (HyperHalo) -----")
        val logcat = collectRecentLogcat()
        if (logcat.isBlank()) {
            sb.appendLine("(logcat unavailable in app sandbox)")
        } else {
            sb.appendLine(logcat)
        }
        return sb.toString()
    }

    private fun collectRecentLogcat(): String {
        return runCatching {
            val proc = ProcessBuilder(
                "logcat",
                "-d",
                "-t",
                "300",
                "-v",
                "time",
                "-s",
                "HyperHalo.Entry:V",
                "HyperHalo.Capture:V",
                "HyperHalo.ContentExt:V",
                "HyperHalo.SystemServer:V",
                "HyperHalo.Extractor:V",
                "HyperHalo.AICR:V",
                "HyperFreeformLauncher:V",
                "HyperMaterialHelper:V",
                "PortalOverlayController:V",
                "BigBangPanel:V"
            ).redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader().use { it.readText() }
            proc.waitFor()
            out.trim()
        }.getOrDefault("")
    }

    fun exportToCacheFile(context: Context): Result<File> = runCatching {
        val dir = File(context.cacheDir, "logs").apply { mkdirs() }
        // Keep only the 5 most recent log files
        dir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(5)?.forEach {
            runCatching { it.delete() }
        }
        val stamp = fileTimeFormat.get()?.format(Date()) ?: System.currentTimeMillis().toString()
        val file = File(dir, "hyperhalo_log_$stamp.txt")
        file.writeText(buildExportContent(context), Charsets.UTF_8)
        file
    }

    fun shareExportedLog(context: Context, file: File): Result<Unit> = runCatching {
        val uri = FileProvider.getUriForFile(context, "${BuildConfig.APPLICATION_ID}.fileprovider", file)
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "HyperHalo 运行日志 (${file.name})")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val chooser = Intent.createChooser(shareIntent, "导出 HyperHalo 运行日志").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(chooser)
    }
}
