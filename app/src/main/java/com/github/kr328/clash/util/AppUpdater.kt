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
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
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

    private data class UpdateInfo(
        val versionCode: Int,
        val versionName: String,
        val tag: String,
        val asset: String,
        val notes: String,
    )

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
                    val valid = withContext(Dispatchers.IO) { isValidApk(activity, cached, info.versionCode) }
                    if (valid) {
                        onApkReady(activity, dialog, progress, status, button, info, cached)
                        return@launch
                    }
                    withContext(Dispatchers.IO) { cached.delete() }
                }

                progress.visibility = View.VISIBLE
                progress.isIndeterminate = true
                status.visibility = View.VISIBLE
                status.text = "正在下载 v${info.versionName}…"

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

                if (code > 0 && name.isNotEmpty() && tag.isNotEmpty() && asset.isNotEmpty()) {
                    return UpdateInfo(code, name, tag, asset, notes)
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

    private suspend fun downloadApk(
        activity: Activity,
        info: UpdateInfo,
        onProgress: (downloaded: Long, total: Long) -> Unit,
    ): File? {
        val dir = File(activity.cacheDir, "update").apply { mkdirs() }
        val target = File(dir, "clash-remove-${info.versionCode}.apk")
        val tmp = File(dir, "download.tmp")

        val urls = listOf(
            "https://gh-proxy.com/https://github.com/LMCome/node-subhub-app/releases/download/${info.tag}/${info.asset}",
            "https://ghproxy.net/https://github.com/LMCome/node-subhub-app/releases/download/${info.tag}/${info.asset}",
            "https://github.com/LMCome/node-subhub-app/releases/download/${info.tag}/${info.asset}",
        )

        for (url in urls) {
            try {
                tmp.delete()

                val conn = URL(url).openConnection() as HttpURLConnection

                conn.connectTimeout = 10000
                conn.readTimeout = 30000
                conn.instanceFollowRedirects = true
                conn.setRequestProperty("User-Agent", "clash-remove-updater")

                try {
                    if (conn.responseCode != 200) continue

                    val total = conn.getHeaderField("Content-Length")?.trim()?.toLongOrNull() ?: -1L
                    var downloaded = 0L

                    conn.inputStream.use { input ->
                        tmp.outputStream().use { output ->
                            val buffer = ByteArray(64 * 1024)

                            while (true) {
                                coroutineContext.ensureActive()
                                val read = input.read(buffer)
                                if (read < 0) break
                                output.write(buffer, 0, read)
                                downloaded += read
                                onProgress(downloaded, total)
                            }
                            output.flush()
                        }
                    }

                    if (!isValidApk(activity, tmp, info.versionCode)) continue

                    target.delete()
                    if (!tmp.renameTo(target)) {
                        tmp.copyTo(target, overwrite = true)
                    }

                    return target
                } finally {
                    conn.disconnect()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("Download apk failed ($url): $e", e)
            } finally {
                tmp.delete()
            }
        }

        return null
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