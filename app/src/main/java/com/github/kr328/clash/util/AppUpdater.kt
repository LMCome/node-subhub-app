package com.github.kr328.clash.util

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import com.github.kr328.clash.BuildConfig
import com.github.kr328.clash.common.log.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

object AppUpdater {
    private const val PREFS = "app_update"
    private const val KEY_LAST_AT = "last_check_at"
    private const val KEY_PENDING_CODE = "pending_code"
    private const val KEY_PENDING_NAME = "pending_name"
    private const val KEY_PENDING_PATH = "pending_path"
    private const val KEY_SETTINGS_PROMPTED = "settings_prompted"

    private const val CHECK_INTERVAL_MS = 10L * 60L * 1000L

    private const val META_PRIMARY_URL =
        "https://gh-proxy.com/https://raw.githubusercontent.com/LMCome/node-subhub-app/update/update.json"
    private val META_FALLBACK_URLS = listOf(
        "https://ghproxy.net/https://raw.githubusercontent.com/LMCome/node-subhub-app/update/update.json",
        "https://testingcf.jsdelivr.net/gh/LMCome/node-subhub-app@update/update.json",
        "https://gcore.jsdelivr.net/gh/LMCome/node-subhub-app@update/update.json",
    )

    private data class UpdateInfo(
        val versionCode: Int,
        val versionName: String,
        val tag: String,
        val asset: String,
    )

    private val mutex = Mutex()

    suspend fun checkAndUpdate(activity: Activity) {
        mutex.withLock {
            withContext<Unit>(Dispatchers.IO) {
            try {
                val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

                if (handlePendingLocked(activity, prefs, allowPromptSettings = true)) return@withContext

                val now = System.currentTimeMillis()
                if (now - prefs.getLong(KEY_LAST_AT, 0L) < CHECK_INTERVAL_MS) return@withContext

                val info = fetchUpdateInfo()
                prefs.edit().putLong(KEY_LAST_AT, now).apply()

                if (info == null || info.versionCode <= BuildConfig.VERSION_CODE) return@withContext

                toast(activity, "发现新版本 ${info.versionName}，正在下载…")

                val file = downloadApk(activity, info)
                if (file == null) {
                    toast(activity, "新版本下载失败，请稍后再试")
                    return@withContext
                }

                prefs.edit()
                    .putInt(KEY_PENDING_CODE, info.versionCode)
                    .putString(KEY_PENDING_NAME, info.versionName)
                    .putString(KEY_PENDING_PATH, file.absolutePath)
                    .putBoolean(KEY_SETTINGS_PROMPTED, false)
                    .commit()

                handlePendingLocked(activity, prefs, allowPromptSettings = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("App update failed: $e", e)
            }
        }
        }
    }

    suspend fun handlePendingInstall(activity: Activity) {
        mutex.withLock {
            withContext<Unit>(Dispatchers.IO) {
            try {
                val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

                if (!prefs.getBoolean(KEY_SETTINGS_PROMPTED, false)) return@withContext

                handlePendingLocked(activity, prefs, allowPromptSettings = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("Handle pending install failed: $e", e)
            }
        }
        }
    }

    // 返回 true 表示已有待安装版本并已处理/无需继续检查远程
    private suspend fun handlePendingLocked(
        activity: Activity,
        prefs: SharedPreferences,
        allowPromptSettings: Boolean,
    ): Boolean {
        val code = prefs.getInt(KEY_PENDING_CODE, 0)
        val path = prefs.getString(KEY_PENDING_PATH, null)

        if (code <= 0 || path == null) return false

        if (code <= BuildConfig.VERSION_CODE) {
            clearPending(activity, prefs)
            return false
        }

        val file = File(path)
        if (!file.exists()) {
            clearPending(activity, prefs)
            return false
        }

        val canInstall = Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            activity.packageManager.canRequestPackageInstalls()

        if (canInstall) {
            launchInstaller(activity, prefs, file)
            return true
        }

        val prompted = prefs.getBoolean(KEY_SETTINGS_PROMPTED, false)

        if (allowPromptSettings && !prompted) {
            prefs.edit().putBoolean(KEY_SETTINGS_PROMPTED, true).apply()
            toast(activity, "已下载新版本，请允许本应用安装未知应用，返回后自动安装")
            withContext(Dispatchers.Main) {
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
        } else if (prompted) {
            prefs.edit().putBoolean(KEY_SETTINGS_PROMPTED, false).apply()
            toast(activity, "尚未允许安装未知应用，本次未完成更新")
        }

        return true
    }

    private suspend fun launchInstaller(activity: Activity, prefs: SharedPreferences, file: File) {
        withContext(Dispatchers.Main) {
            try {
                val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", file)
                val intent = Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)

                activity.startActivity(intent)
            } catch (e: Exception) {
                Log.w("Launch installer failed: $e", e)
                Toast.makeText(activity, "无法启动安装界面", Toast.LENGTH_LONG).show()
            }
        }

        prefs.edit().putBoolean(KEY_SETTINGS_PROMPTED, false).apply()
    }

    private fun clearPending(activity: Activity, prefs: SharedPreferences) {
        prefs.edit()
            .remove(KEY_PENDING_CODE)
            .remove(KEY_PENDING_NAME)
            .remove(KEY_PENDING_PATH)
            .remove(KEY_SETTINGS_PROMPTED)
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

                if (code > 0 && name.isNotEmpty() && tag.isNotEmpty() && asset.isNotEmpty()) {
                    return UpdateInfo(code, name, tag, asset)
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

    private fun downloadApk(activity: Activity, info: UpdateInfo): File? {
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
                conn.readTimeout = 25000
                conn.instanceFollowRedirects = true
                conn.setRequestProperty("User-Agent", "clash-remove-updater")

                try {
                    if (conn.responseCode != 200) continue

                    conn.inputStream.use { input ->
                        tmp.outputStream().use { output -> input.copyTo(output) }
                    }
                } finally {
                    conn.disconnect()
                }

                if (tmp.length() < 20L * 1024 * 1024) continue

                val archive = activity.packageManager.getPackageArchiveInfo(tmp.absolutePath, 0) ?: continue

                if (archive.packageName != activity.packageName) continue

                val archiveCode = PackageInfoCompat.getLongVersionCode(archive).toInt()

                if (archiveCode != info.versionCode) continue

                target.delete()
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                }

                return target
            } catch (e: Exception) {
                Log.w("Download apk failed ($url): $e", e)
            } finally {
                tmp.delete()
            }
        }

        return null
    }

    private suspend fun toast(activity: Activity, text: String) {
        withContext(Dispatchers.Main) {
            try {
                Toast.makeText(activity, text, Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
            }
        }
    }
}