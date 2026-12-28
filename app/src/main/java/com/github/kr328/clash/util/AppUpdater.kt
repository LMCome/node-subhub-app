package com.github.kr328.clash.util

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.github.kr328.clash.BuildConfig
import com.github.kr328.clash.common.log.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext

object AppUpdater {
    private const val PREFS = "app_update"
    private const val KEY_PENDING_CODE = "pending_code"
    private const val KEY_PENDING_NAME = "pending_name"
    private const val KEY_PENDING_PATH = "pending_path"
    private const val KEY_PENDING_NOTES = "pending_notes"
    private const val KEY_AWAITING_PERMISSION = "awaiting_permission"

    private const val META_PRIMARY_URL =
        "https://gh-proxy.com/https://raw.githubusercontent.com/LMCome/node-subhub-app/update/update.json"
    private val META_FALLBACK_URLS = listOf(
        "https://ghproxy.net/https://raw.githubusercontent.com/LMCome/node-subhub-app/update/update.json",
    )

    private const val PROBE_BYTES = 256 * 1024
    private const val PROBE_TIMEOUT_MS = 2500
    private const val PART_COUNT = 4
    private const val MIN_PARALLEL_TOTAL = 4L * 1024 * 1024
    private const val SLOW_WINDOW_NS = 8_000_000_000L
    private const val MIN_PART_SPEED_BPS = 20L * 1024L
    private const val USER_AGENT = "clash-remove-updater"

    private val SHA256_REGEX = Regex("[0-9a-f]{64}")
    private val CONTENT_RANGE_REGEX = Regex("^bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)$", RegexOption.IGNORE_CASE)

    private data class UpdateInfo(
        val versionCode: Int,
        val versionName: String,
        val tag: String,
        val asset: String,
        val notes: String,
        val sha256: String = "",
        val size: Long = 0L,
    )

    private data class UpdateSource(
        val url: String,
        val speedBps: Long,
        val supportsRange: Boolean,
        val total: Long,
    )

    private data class ContentRange(
        val start: Long,
        val end: Long,
        val total: Long,
    )

    private class SlowSourceException(message: String) : IOException(message)

    private class RangeNotSupportedException : IOException("Range not supported")

    private class DialogUi(
        val activity: Activity,
        val dialog: AlertDialog,
        val progress: ProgressBar,
        val status: TextView,
        val info: UpdateInfo,
    )

    private val mutex = Mutex()
    private var currentUi: DialogUi? = null
    private var dialogActivity: WeakReference<Activity>? = null
    private var activeDownload: Job? = null

    /**
     * 打开/切回 App 时调用：发现新版本就弹不可关闭的强制更新弹窗（仅一个「立即更新」按钮）。
     * @return true 表示有新版正在强制更新（调用方应跳过节点更新）
     */
    suspend fun checkAndUpdate(activity: Activity): Boolean {
        try {
            return mutex.withLock {
                if (activity.isFinishing || activity.isDestroyed) return@withLock false
                if (currentUi?.dialog?.isShowing == true) return@withLock true

                val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                val currentCode = BuildConfig.VERSION_CODE

                val oldPending = prefs.getInt(KEY_PENDING_CODE, 0)
                if (oldPending in 1..currentCode) {
                    clearPending(activity, prefs)
                }
                // 清理旧版更新器遗留的节流/权限标记（现在每次打开 App 都检查一次）
                prefs.edit().remove("last_check_at").remove("settings_prompted").apply()

                val info = withContext(Dispatchers.IO) { fetchUpdateInfo() }

                val pendingCode = prefs.getInt(KEY_PENDING_CODE, 0)
                val pendingPath = prefs.getString(KEY_PENDING_PATH, null)
                val pendingName = prefs.getString(KEY_PENDING_NAME, "") ?: ""
                val pendingNotes = prefs.getString(KEY_PENDING_NOTES, "") ?: ""

                val target = when {
                    info != null && info.versionCode > currentCode -> info
                    pendingCode > currentCode && pendingPath != null && File(pendingPath).isFile ->
                        UpdateInfo(pendingCode, pendingName, "", "", pendingNotes)
                    else -> null
                } ?: return@withLock false

                withContext(Dispatchers.Main) {
                    showUpdateDialog(activity, target)
                }
                currentUi?.dialog?.isShowing == true
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("App update check failed: $e", e)
            return false
        }
    }

    /**
     * 从系统"允许安装未知应用"设置页返回时调用：已授权则自动进入系统安装界面。
     */
    suspend fun handlePendingInstall(activity: Activity) {
        try {
            val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (!prefs.getBoolean(KEY_AWAITING_PERMISSION, false)) return

            prefs.edit().putBoolean(KEY_AWAITING_PERMISSION, false).apply()

            val code = prefs.getInt(KEY_PENDING_CODE, 0)
            val path = prefs.getString(KEY_PENDING_PATH, null)

            if (code <= BuildConfig.VERSION_CODE || path == null || !File(path).isFile) {
                if (code in 1..BuildConfig.VERSION_CODE) clearPending(activity, prefs)
                return
            }

            val canInstall = Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
                activity.packageManager.canRequestPackageInstalls()

            withContext(Dispatchers.Main) {
                val ui = currentUi
                if (canInstall) {
                    ui?.status?.let {
                        it.visibility = View.VISIBLE
                        it.text = "下载完成，请在系统安装界面点击“安装”"
                    }
                    launchInstaller(activity, File(path))
                } else {
                    ui?.status?.let {
                        it.visibility = View.VISIBLE
                        it.text = "尚未允许安装未知应用，请点击“立即更新”重新授权"
                    }
                    ui?.dialog?.let { dialog ->
                        runCatching {
                            dialog.getButton(AlertDialog.BUTTON_POSITIVE).apply {
                                isEnabled = true
                                text = "立即更新"
                            }
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("Handle pending install failed: $e", e)
        }
    }

    fun onActivityDestroyed(activity: Activity) {
        activeDownload?.cancel()
        activeDownload = null

        val ui = currentUi
        if (ui != null && (ui.activity === activity || dialogActivity?.get() === activity)) {
            try {
                ui.dialog.dismiss()
            } catch (_: Exception) {
            }
            currentUi = null
            dialogActivity = null
        }
    }

    private fun showUpdateDialog(activity: Activity, info: UpdateInfo) {
        if (activity.isFinishing || activity.isDestroyed) return

        val density = activity.resources.displayMetrics.density
        val horizontal = (24 * density).toInt()

        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(horizontal, (8 * density).toInt(), horizontal, 0)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val progress = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            isIndeterminate = false
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (16 * density).toInt()
            }
        }

        val status = TextView(activity).apply {
            textSize = 13f
            visibility = View.GONE
            resolveColorStateList(activity, android.R.attr.textColorSecondary)?.let { setTextColor(it) }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (8 * density).toInt()
            }
        }

        container.addView(progress)
        container.addView(status)

        val dialog = AlertDialog.Builder(activity)
            .setTitle("发现新版本 v${info.versionName}")
            .setMessage(buildMessage(info))
            .setView(container)
            .setCancelable(false)
            .setPositiveButton("立即更新", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                startUpdateClick(activity, dialog, progress, status, info)
            }
        }
        dialog.setOnDismissListener {
            if (currentUi?.dialog === dialog) {
                currentUi = null
                dialogActivity = null
            }
        }

        currentUi = DialogUi(activity, dialog, progress, status, info)
        dialogActivity = WeakReference(activity)

        try {
            dialog.show()
        } catch (e: Exception) {
            Log.w("Show update dialog failed: $e", e)
            currentUi = null
            dialogActivity = null
        }
    }

    private fun buildMessage(info: UpdateInfo): String {
        val notes = info.notes.trim()
        val builder = StringBuilder()
        builder.append("当前版本：v${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}）\n")
        builder.append("新版本：v${info.versionName}（${info.versionCode}）")
        builder.append("\n\n更新内容：\n")
        if (notes.isNotEmpty()) {
            builder.append(notes)
        } else {
            builder.append("稳定性与体验优化")
        }
        return builder.toString()
    }

    private fun startUpdateClick(
        activity: Activity,
        dialog: AlertDialog,
        progress: ProgressBar,
        status: TextView,
        info: UpdateInfo,
    ) {
        if (activeDownload?.isActive == true) return
        val owner = activity as? LifecycleOwner ?: return

        val button = runCatching { dialog.getButton(AlertDialog.BUTTON_POSITIVE) }.getOrNull() ?: return
        button.isEnabled = false
        button.text = "正在下载…"

        activeDownload = owner.lifecycleScope.launch {
            try {
                val dir = File(activity.cacheDir, "update")
                val cached = File(dir, "clash-remove-${info.versionCode}.apk")

                if (cached.isFile) {
                    val valid = withContext(Dispatchers.IO) {
                        isValidApk(activity, cached, info.versionCode) && verifySha256(cached, info.sha256)
                    }
                    if (valid) {
                        onApkReady(activity, dialog, progress, status, button, info, cached)
                        return@launch
                    }
                    withContext(Dispatchers.IO) { cached.delete() }
                }

                progress.visibility = View.VISIBLE
                progress.isIndeterminate = true
                status.visibility = View.VISIBLE
                status.text = "正在选择最快下载线路…"

                var lastUiAt = 0L
                val file = withContext(Dispatchers.IO) {
                    downloadApk(activity, info) { downloaded, total ->
                        val now = System.currentTimeMillis()
                        if (now - lastUiAt >= 120 || (total > 0L && downloaded >= total)) {
                            lastUiAt = now
                            activity.runOnUiThread {
                                val ui = currentUi
                                if (ui == null || ui.dialog !== dialog || !dialog.isShowing) return@runOnUiThread
                                if (total > 0L) {
                                    val percent = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                                    progress.isIndeterminate = false
                                    progress.progress = percent
                                    status.text = String.format(
                                        Locale.getDefault(),
                                        "正在下载… %d%%（%.1f / %.1f MB）",
                                        percent,
                                        downloaded / 1048576.0,
                                        total / 1048576.0
                                    )
                                } else {
                                    progress.isIndeterminate = true
                                    status.text = String.format(
                                        Locale.getDefault(),
                                        "正在下载… %.1f MB",
                                        downloaded / 1048576.0
                                    )
                                }
                            }
                        }
                    }
                }

                if (file == null) {
                    progress.visibility = View.GONE
                    status.visibility = View.VISIBLE
                    status.text = "下载失败，请检查网络后点击重试"
                    button.isEnabled = true
                    button.text = "重试"
                    return@launch
                }

                val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                prefs.edit()
                    .putInt(KEY_PENDING_CODE, info.versionCode)
                    .putString(KEY_PENDING_NAME, info.versionName)
                    .putString(KEY_PENDING_PATH, file.absolutePath)
                    .putString(KEY_PENDING_NOTES, info.notes)
                    .commit()

                onApkReady(activity, dialog, progress, status, button, info, file)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("App update download failed: $e", e)
                progress.visibility = View.GONE
                status.visibility = View.VISIBLE
                status.text = "更新出错，请点击重试"
                button.isEnabled = true
                button.text = "重试"
            } finally {
                activeDownload = null
            }
        }
    }

    private fun onApkReady(
        activity: Activity,
        dialog: AlertDialog,
        progress: ProgressBar,
        status: TextView,
        button: Button,
        info: UpdateInfo,
        file: File,
    ) {
        progress.visibility = View.GONE
        progress.isIndeterminate = false
        status.visibility = View.VISIBLE
        button.isEnabled = true
        button.text = "立即更新"

        val canInstall = Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            activity.packageManager.canRequestPackageInstalls()

        if (!canInstall) {
            status.text = "请先允许本应用安装未知应用，返回后自动继续安装"
            val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            prefs.edit().putBoolean(KEY_AWAITING_PERMISSION, true).commit()
            openInstallPermissionSettings(activity)
            return
        }

        status.text = "下载完成，请在系统安装界面点击“安装”"
        launchInstaller(activity, file)
    }

    private fun openInstallPermissionSettings(activity: Activity) {
        try {
            activity.startActivity(
                Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${activity.packageName}")
                )
            )
        } catch (e: Exception) {
            Log.w("Open install permission settings failed: $e", e)
        }
    }

    private fun launchInstaller(activity: Activity, file: File) {
        try {
            val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", file)
            val intent = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
            intent.clipData = ClipData.newRawUri("apk", uri)
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)

            activity.startActivity(intent)
        } catch (e: Exception) {
            Log.w("Launch installer failed: $e", e)
            Toast.makeText(activity, "无法启动安装界面", Toast.LENGTH_LONG).show()
        }
    }

    private fun clearPending(activity: Activity, prefs: SharedPreferences) {
        prefs.edit()
            .remove(KEY_PENDING_CODE)
            .remove(KEY_PENDING_NAME)
            .remove(KEY_PENDING_PATH)
            .remove(KEY_PENDING_NOTES)
            .remove(KEY_AWAITING_PERMISSION)
            .apply()

        try {
            File(activity.cacheDir, "update").deleteRecursively()
        } catch (e: Exception) {
            Log.w("Clean update cache failed: $e", e)
        }
    }

    private fun fetchUpdateInfo(): UpdateInfo? {
        for (url in listOf(META_PRIMARY_URL) + META_FALLBACK_URLS) {
            try {
                val text = readSmallText(url) ?: continue
                val obj = JSONObject(text)

                val code = obj.optInt("versionCode", 0)
                val name = obj.optString("versionName", "")
                val tag = obj.optString("tag", "")
                val asset = obj.optString("asset", "")
                val notes = obj.optString("notes", "")
                val sha256 = obj.optString("sha256", "").trim().lowercase()
                    .takeIf { SHA256_REGEX.matches(it) } ?: ""
                val size = obj.optLong("size", 0L).coerceAtLeast(0L)

                if (code > 0 && name.isNotEmpty() && tag.isNotEmpty() && asset.isNotEmpty()) {
                    return UpdateInfo(code, name, tag, asset, notes, sha256, size)
                }
            } catch (e: Exception) {
                Log.w("Fetch update meta failed ($url): $e", e)
            }
        }

        return null
    }

    private fun readSmallText(url: String): String? {
        val conn = URL(url).openConnection() as HttpURLConnection

        conn.connectTimeout = 8000
        conn.readTimeout = 10000
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("User-Agent", "clash-remove-updater")

        try {
            if (conn.responseCode != 200) return null

            val bytes = conn.inputStream.use { it.readBytes() }

            if (bytes.size > 64 * 1024) return null

            return String(bytes)
        } finally {
            conn.disconnect()
        }
    }

    private fun isValidApk(activity: Activity, file: File, versionCode: Int): Boolean {
        if (!file.isFile || file.length() < 20L * 1024 * 1024) return false
        val archive = activity.packageManager.getPackageArchiveInfo(file.absolutePath, 0) ?: return false
        if (archive.packageName != activity.packageName) return false
        return PackageInfoCompat.getLongVersionCode(archive) == versionCode.toLong()
    }

    private fun buildDownloadUrls(info: UpdateInfo): List<String> {
        val path = "LMCome/node-subhub-app/releases/download/${info.tag}/${info.asset}"
        return listOf(
            "https://github.com/$path",
            "https://ghproxy.net/https://github.com/$path",
            "https://gh-proxy.com/https://github.com/$path",
        )
    }

    private suspend fun probeSources(urls: List<String>, expectedSize: Long): List<UpdateSource> = coroutineScope {
        urls.map { url ->
            async(Dispatchers.IO) {
                try {
                    probeSource(url, expectedSize)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w("Probe update source failed ($url): $e", e)
                    null
                }
            }
        }.awaitAll().filterNotNull().sortedByDescending { it.speedBps }
    }

    private fun probeSource(url: String, expectedSize: Long): UpdateSource? {
        return try {
            probeSourceOnce(url, expectedSize, useRange = true)
        } catch (e: RangeNotSupportedException) {
            probeSourceOnce(url, expectedSize, useRange = false)
        }
    }

    private fun probeSourceOnce(url: String, expectedSize: Long, useRange: Boolean): UpdateSource? {
        val conn = URL(url).openConnection() as HttpURLConnection

        conn.connectTimeout = PROBE_TIMEOUT_MS
        conn.readTimeout = PROBE_TIMEOUT_MS
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("User-Agent", USER_AGENT)
        conn.setRequestProperty("Accept-Encoding", "identity")
        if (useRange) {
            conn.setRequestProperty("Range", "bytes=0-${PROBE_BYTES - 1}")
        }

        try {
            val code = conn.responseCode
            if (code != 200 && code != 206) {
                if (useRange && (code == 400 || code == 405 || code == 416)) {
                    throw RangeNotSupportedException()
                }
                return null
            }

            val contentType = conn.contentType ?: ""
            if (contentType.contains("text/html", ignoreCase = true)) return null

            val total = if (code == 206) {
                val range = parseContentRange(conn.getHeaderField("Content-Range")) ?: return null
                if (range.start != 0L) return null
                range.total
            } else {
                parseContentLength(conn)
            }

            if (expectedSize > 0 && total > 0 && total != expectedSize) return null

            val buffer = ByteArray(16 * 1024)
            val prefix = ByteArray(4)
            var prefixLength = 0
            var readTotal = 0
            val startNs = System.nanoTime()
            val deadlineNs = startNs + PROBE_TIMEOUT_MS * 1_000_000L

            conn.inputStream.use { input ->
                while (readTotal < PROBE_BYTES && System.nanoTime() < deadlineNs) {
                    val want = minOf(buffer.size, PROBE_BYTES - readTotal)
                    val read = input.read(buffer, 0, want)
                    if (read < 0) break
                    if (prefixLength < 4) {
                        val copyLength = minOf(read, 4 - prefixLength)
                        System.arraycopy(buffer, 0, prefix, prefixLength, copyLength)
                        prefixLength += copyLength
                    }
                    readTotal += read
                }
            }

            if (prefixLength < 4) return null
            val isZip = prefix[0] == 0x50.toByte() && prefix[1] == 0x4B.toByte() &&
                prefix[2] == 0x03.toByte() && prefix[3] == 0x04.toByte()
            if (!isZip || readTotal <= 0) return null

            val elapsedNs = (System.nanoTime() - startNs).coerceAtLeast(1_000_000L)
            val speedBps = readTotal * 1_000_000_000L / elapsedNs
            return UpdateSource(
                url = url,
                speedBps = speedBps,
                supportsRange = code == 206,
                total = if (total > 0) total else expectedSize,
            )
        } catch (e: RangeNotSupportedException) {
            throw e
        } catch (e: Exception) {
            Log.w("Probe attempt failed ($url): $e", e)
            return null
        } finally {
            conn.disconnect()
        }
    }

    private suspend fun downloadApk(
        activity: Activity,
        info: UpdateInfo,
        onProgress: (downloaded: Long, total: Long) -> Unit,
    ): File? {
        val dir = File(activity.cacheDir, "update").apply { mkdirs() }
        val target = File(dir, "clash-remove-${info.versionCode}.apk")
        val tmp = File(dir, "download-${info.versionCode}.tmp")
        val partsDir = File(dir, "parts-${info.versionCode}")
        tmp.delete()
        partsDir.deleteRecursively()

        val ranked = try {
            probeSources(buildDownloadUrls(info), info.size)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("Probe update sources failed: $e", e)
            emptyList()
        }

        if (ranked.isEmpty()) {
            Log.w("No usable update download source")
            return null
        }

        val total = info.size.takeIf { it > 0 } ?: ranked.first().total
        val progress = AtomicLong(0L)

        try {
            val downloadedOk = coroutineScope {
                val reporter = launch(Dispatchers.IO) {
                    while (isActive) {
                        onProgress(progress.get(), total)
                        delay(150)
                    }
                }

                try {
                    var done = false
                    val rangeSources = ranked.filter {
                        it.supportsRange && (it.total <= 0 || total <= 0 || it.total == total)
                    }

                    if (rangeSources.isNotEmpty() && total >= MIN_PARALLEL_TOTAL) {
                        done = downloadParallel(rangeSources, total, partsDir, progress)
                        if (done) {
                            done = assembleParts(partsDir, tmp, total)
                        }
                        if (!done) {
                            partsDir.deleteRecursively()
                            tmp.delete()
                            progress.set(0L)
                        }
                    }

                    if (!done) {
                        done = downloadSingle(ranked.map { it.url }, total, tmp, progress)
                    }

                    done
                } finally {
                    reporter.cancel()
                }
            }

            if (!downloadedOk) {
                Log.w("Download apk failed from all sources")
                return null
            }

            onProgress(progress.get(), total)

            val actualLength = tmp.length()
            if (total > 0 && actualLength != total) {
                Log.w("APK size mismatch: expected=$total actual=$actualLength")
                return null
            }
            if (!verifySha256(tmp, info.sha256)) {
                Log.w("APK sha256 mismatch")
                return null
            }
            if (!isValidApk(activity, tmp, info.versionCode)) {
                Log.w("Downloaded file is not a valid APK for version ${info.versionCode}")
                return null
            }

            target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }

            return target
        } finally {
            tmp.delete()
            partsDir.deleteRecursively()
        }
    }

    private suspend fun downloadParallel(
        sources: List<UpdateSource>,
        total: Long,
        partsDir: File,
        progress: AtomicLong,
    ): Boolean = coroutineScope {
        if (sources.isEmpty() || total < PART_COUNT) return@coroutineScope false

        partsDir.deleteRecursively()
        if (!partsDir.mkdirs() && !partsDir.isDirectory) return@coroutineScope false

        val urls = sources.map { it.url }

        try {
            val results = (0 until PART_COUNT).map { index ->
                val start = total * index / PART_COUNT
                val endExclusive = total * (index + 1) / PART_COUNT
                async(Dispatchers.IO) {
                    try {
                        downloadPart(
                            urls = urls,
                            start = start,
                            end = endExclusive - 1,
                            total = total,
                            partFile = File(partsDir, "part-$index"),
                            progress = progress,
                        )
                        true
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w("Part $index download failed: $e", e)
                        false
                    }
                }
            }.awaitAll()
            results.all { it }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("Parallel download failed: $e", e)
            false
        }
    }

    private suspend fun downloadPart(
        urls: List<String>,
        start: Long,
        end: Long,
        total: Long,
        partFile: File,
        progress: AtomicLong,
    ) {
        val segmentLength = end - start + 1
        var written = 0L
        var sourceIndex = 0
        var slowSwitches = 0
        var failuresWithoutProgress = 0
        var lastFailureWritten = -1L

        while (written < segmentLength) {
            coroutineContext.ensureActive()
            val url = urls[sourceIndex % urls.size]
            val requestStart = start + written
            var conn: HttpURLConnection? = null

            try {
                conn = openDownloadConnection(url, "bytes=$requestStart-$end")
                val code = conn.responseCode
                if (code != 206) throw IOException("Expected 206 but got $code")

                val range = parseContentRange(conn.getHeaderField("Content-Range"))
                    ?: throw IOException("Missing Content-Range")
                if (range.start != requestStart) {
                    throw IOException("Unexpected Content-Range start ${range.start}")
                }
                if (range.end > end) throw IOException("Unexpected Content-Range end ${range.end}")
                if (range.total > 0 && total > 0 && range.total != total) {
                    throw IOException("Content-Range size mismatch ${range.total}")
                }

                val input = conn.inputStream
                try {
                    RandomAccessFile(partFile, "rw").use { raf ->
                        raf.seek(written)
                        val buffer = ByteArray(64 * 1024)
                        var windowStartNs = System.nanoTime()
                        var windowBytes = 0L

                        while (written < segmentLength) {
                            coroutineContext.ensureActive()
                            val maxRead = minOf(buffer.size.toLong(), segmentLength - written).toInt()
                            val read = input.read(buffer, 0, maxRead)
                            if (read < 0) break

                            raf.write(buffer, 0, read)
                            written += read
                            progress.addAndGet(read.toLong())
                            failuresWithoutProgress = 0
                            windowBytes += read

                            val elapsedNs = System.nanoTime() - windowStartNs
                            if (elapsedNs >= SLOW_WINDOW_NS) {
                                val speedBps = windowBytes * 1_000_000_000L / elapsedNs
                                if (speedBps < MIN_PART_SPEED_BPS && slowSwitches < urls.size - 1) {
                                    slowSwitches++
                                    sourceIndex++
                                    throw SlowSourceException("Slow source ($speedBps B/s)")
                                }
                                windowStartNs = System.nanoTime()
                                windowBytes = 0L
                            }
                        }
                    }
                } finally {
                    runCatching { input.close() }
                }

                if (written < segmentLength) {
                    throw IOException("Connection ended early ($written/$segmentLength)")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (written == lastFailureWritten) {
                    failuresWithoutProgress++
                } else {
                    lastFailureWritten = written
                    failuresWithoutProgress = 1
                }
                if (failuresWithoutProgress >= urls.size) {
                    throw IOException("All sources failed for ${partFile.name}", e)
                }
                if (e !is SlowSourceException) {
                    sourceIndex++
                }
                Log.w("Part ${partFile.name} attempt failed ($url): $e", e)
            } finally {
                conn?.disconnect()
            }
        }
    }

    private suspend fun downloadSingle(
        urls: List<String>,
        total: Long,
        tmp: File,
        progress: AtomicLong,
    ): Boolean {
        if (urls.isEmpty()) return false

        tmp.delete()
        var downloaded = 0L
        var sourceIndex = 0
        var slowSwitches = 0
        var failuresWithoutProgress = 0
        var lastFailureDownloaded = -1L

        while (true) {
            coroutineContext.ensureActive()
            val url = urls[sourceIndex % urls.size]
            var conn: HttpURLConnection? = null
            var progressedThisAttempt = false

            try {
                conn = openDownloadConnection(url, if (downloaded > 0) "bytes=$downloaded-" else null)
                val code = conn.responseCode

                if (code == 206) {
                    val range = parseContentRange(conn.getHeaderField("Content-Range"))
                        ?: throw IOException("Missing Content-Range")
                    if (range.start != downloaded) {
                        throw IOException("Unexpected Content-Range start ${range.start}")
                    }
                    if (total > 0 && range.total > 0 && range.total != total) {
                        throw IOException("Content-Range size mismatch ${range.total}")
                    }
                } else if (code == 200) {
                    if (downloaded > 0) {
                        downloaded = 0L
                        progress.set(0L)
                    }
                    val contentLength = parseContentLength(conn)
                    if (total > 0 && contentLength > 0 && contentLength != total) {
                        throw IOException("Content-Length mismatch $contentLength")
                    }
                } else {
                    throw IOException("HTTP $code")
                }

                val input = conn.inputStream
                try {
                    RandomAccessFile(tmp, "rw").use { raf ->
                        if (downloaded == 0L) raf.setLength(0L)
                        raf.seek(downloaded)
                        val buffer = ByteArray(64 * 1024)
                        var windowStartNs = System.nanoTime()
                        var windowBytes = 0L

                        while (true) {
                            coroutineContext.ensureActive()
                            val read = input.read(buffer)
                            if (read < 0) break
                            if (total > 0 && downloaded + read > total) {
                                throw IOException("Source returned more data than expected")
                            }

                            raf.write(buffer, 0, read)
                            downloaded += read
                            progress.set(downloaded)
                            progressedThisAttempt = true
                            failuresWithoutProgress = 0
                            windowBytes += read

                            val elapsedNs = System.nanoTime() - windowStartNs
                            if (elapsedNs >= SLOW_WINDOW_NS) {
                                val speedBps = windowBytes * 1_000_000_000L / elapsedNs
                                if (speedBps < MIN_PART_SPEED_BPS && slowSwitches < urls.size - 1) {
                                    slowSwitches++
                                    sourceIndex++
                                    throw SlowSourceException("Slow source ($speedBps B/s)")
                                }
                                windowStartNs = System.nanoTime()
                                windowBytes = 0L
                            }
                        }
                    }
                } finally {
                    runCatching { input.close() }
                }

                if (total > 0) {
                    if (downloaded == total) return true
                    throw IOException("Connection ended early ($downloaded/$total)")
                }
                if (downloaded > 0) return true
                throw IOException("Empty download")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (progressedThisAttempt) {
                    lastFailureDownloaded = downloaded
                    failuresWithoutProgress = 0
                } else {
                    if (downloaded == lastFailureDownloaded) {
                        failuresWithoutProgress++
                    } else {
                        lastFailureDownloaded = downloaded
                        failuresWithoutProgress = 1
                    }
                    if (failuresWithoutProgress >= urls.size) {
                        Log.w("All single-stream sources failed: $e", e)
                        return false
                    }
                }
                if (e !is SlowSourceException) {
                    sourceIndex++
                }
                Log.w("Single download attempt failed ($url): $e", e)
            } finally {
                conn?.disconnect()
            }
        }
    }

    private fun assembleParts(partsDir: File, out: File, total: Long): Boolean {
        out.delete()

        try {
            FileOutputStream(out).use { output ->
                val buffer = ByteArray(64 * 1024)

                for (index in 0 until PART_COUNT) {
                    val start = total * index / PART_COUNT
                    val endExclusive = total * (index + 1) / PART_COUNT
                    val expectedLength = endExclusive - start
                    if (expectedLength <= 0) continue

                    val part = File(partsDir, "part-$index")
                    if (!part.isFile || part.length() != expectedLength) {
                        Log.w("Part ${part.name} size mismatch: expected=$expectedLength actual=${part.length()}")
                        return false
                    }

                    FileInputStream(part).use { input ->
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.w("Assemble APK parts failed: $e", e)
            return false
        }

        return total <= 0 || out.length() == total
    }

    private fun openDownloadConnection(url: String, rangeHeader: String?): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 6000
        conn.readTimeout = 12000
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("User-Agent", USER_AGENT)
        conn.setRequestProperty("Accept-Encoding", "identity")
        if (rangeHeader != null) {
            conn.setRequestProperty("Range", rangeHeader)
        }
        return conn
    }

    private fun parseContentRange(header: String?): ContentRange? {
        val value = header?.trim() ?: return null
        val match = CONTENT_RANGE_REGEX.matchEntire(value) ?: return null
        val start = match.groupValues[1].toLongOrNull() ?: return null
        val end = match.groupValues[2].toLongOrNull() ?: return null
        val totalText = match.groupValues[3]
        val total = if (totalText == "*") -1L else totalText.toLongOrNull() ?: return null
        if (start < 0 || end < start) return null
        return ContentRange(start, end, total)
    }

    private fun parseContentLength(conn: HttpURLConnection): Long {
        return conn.getHeaderField("Content-Length")?.trim()?.toLongOrNull() ?: -1L
    }

    private fun verifySha256(file: File, expected: String): Boolean {
        val normalized = expected.trim().lowercase()
        if (!SHA256_REGEX.matches(normalized)) return true

        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
            val actual = digest.digest().joinToString("") {
                (it.toInt() and 0xff).toString(16).padStart(2, '0')
            }
            actual == normalized
        } catch (e: Exception) {
            Log.w("Verify APK sha256 failed: $e", e)
            false
        }
    }

    private fun resolveColorStateList(context: Context, attr: Int): ColorStateList? {
        val value = TypedValue()
        if (!context.theme.resolveAttribute(attr, value, true)) return null
        return if (value.resourceId != 0) {
            ContextCompat.getColorStateList(context, value.resourceId)
        } else {
            ColorStateList.valueOf(value.data)
        }
    }
}