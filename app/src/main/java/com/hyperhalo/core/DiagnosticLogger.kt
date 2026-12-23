package com.hyperhalo.core

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.util.Log
import androidx.core.content.FileProvider
import com.hyperhalo.BuildConfig
import com.hyperhalo.HyperHaloApp
import com.hyperhalo.xposed.SystemServerHook
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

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

        sb.appendLine("----- Bridge & Hook Status -----")
        sb.appendLine(PortalBridgeProvider.snapshotDiagnosticInfo())
        sb.appendLine()

        val buffered = snapshotLines()
        sb.appendLine("----- In-App Ring Buffer (${buffered.size} lines) -----")
        if (buffered.isEmpty()) {
            sb.appendLine("(no in-app events recorded yet)")
        } else {
            buffered.forEach { sb.appendLine(it) }
        }
        sb.appendLine()

        sb.appendLine("----- Recent Logcat (HyperHalo) -----")
        val logcat = collectRecentLogcat(context)
        if (logcat.isBlank()) {
            sb.appendLine("(logcat unavailable in app sandbox)")
        } else {
            sb.appendLine(logcat)
        }
        return sb.toString()
    }

    private fun collectRecentLogcat(context: Context): String {
        val (sysText, sysStatus) = querySystemServerLogcat(context)
        if (sysText.isNotBlank()) {
            return "[source=system_server]\n$sysText"
        }

        var appExitCode = -1
        val watchdogHandler = Handler(Looper.getMainLooper())
        val appFiltered = runCatching {
            val proc = ProcessBuilder(
                "logcat",
                "-d",
                "-t",
                "200",
                "-b",
                "main",
                "--pid=${Process.myPid()}",
                "-v",
                "time"
            ).redirectErrorStream(true).start()
            val timedOut = AtomicBoolean(false)
            val killWatchdog = Runnable {
                timedOut.set(true)
                runCatching { proc.destroyForcibly() }
            }
            watchdogHandler.postDelayed(killWatchdog, 1200L)
            val tags = listOf(
                "HyperHalo.",
                "HyperFreeformLauncher",
                "HyperMaterialHelper",
                "PortalOverlayController",
                "PortalBridgeProvider",
                "TransferStation",
                "BigBangPanel"
            )
            val ring = ArrayDeque<String>(180)
            try {
                proc.inputStream.bufferedReader().use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        val trimmed = line.trimEnd()
                        if (trimmed.isBlank() ||
                            trimmed.startsWith("--------- beginning of ") ||
                            tags.none { tag -> trimmed.contains(tag) }
                        ) {
                            continue
                        }
                        if (ring.size >= 180) ring.removeFirst()
                        ring.addLast(trimmed)
                    }
                }
                val finished = proc.waitFor(300L, TimeUnit.MILLISECONDS)
                appExitCode = if (timedOut.get() || !finished) -2 else proc.exitValue()
            } finally {
                watchdogHandler.removeCallbacks(killWatchdog)
                runCatching { proc.destroyForcibly() }
            }
            ring.joinToString("\n")
        }.getOrDefault("")

        if (appFiltered.isNotBlank()) {
            return "[source=app_pid_fallback (system_server=$sysStatus; reboot needed for cross-process logcat)]\n$appFiltered"
        }
        return "(no matching logcat lines; system_server=$sysStatus, app_pid_exit=$appExitCode)"
    }

    private fun querySystemServerLogcat(context: Context): Pair<String, String> {
        val ht = HandlerThread("HyperHaloLogcatReply")
        return try {
            ht.start()
            val latch = CountDownLatch(1)
            val resultRef = AtomicReference("")
            val statusRef = AtomicReference("timed_out")
            val replyMessenger = Messenger(
                Handler(ht.looper) { msg: Message ->
                    if (msg.what == SystemServerHook.MSG_LOGCAT_RESULT) {
                        val text = msg.data?.getString("logcat").orEmpty().trim()
                        val exitCode = msg.data?.getInt("exit_code", -1) ?: -1
                        resultRef.set(text)
                        statusRef.set(if (text.isBlank()) "empty(exit=$exitCode)" else "ok(exit=$exitCode)")
                        latch.countDown()
                        true
                    } else {
                        false
                    }
                }
            )
            val appCtx = context.applicationContext ?: context
            val intent = Intent(SystemServerHook.ACTION_READ_HYPERHALO_LOGCAT).apply {
                setPackage(appCtx.packageName)
                putExtra("messenger", replyMessenger)
            }
            appCtx.sendBroadcast(intent)
            latch.await(2000L, TimeUnit.MILLISECONDS)
            resultRef.get() to statusRef.get()
        } catch (err: Throwable) {
            "" to "error(${err.javaClass.simpleName})"
        } finally {
            runCatching { ht.quitSafely() }
        }
    }

    fun exportToCacheFile(context: Context): Result<File> = runCatching {
        val dir = File(context.cacheDir, "logs").apply { mkdirs() }
        // Keep only the 5 most recent log files (drop down to 4 before creating the new one)
        dir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(4)?.forEach {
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
