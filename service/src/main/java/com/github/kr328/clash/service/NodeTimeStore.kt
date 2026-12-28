package com.github.kr328.clash.service

import android.content.Context
import com.github.kr328.clash.service.util.importedDir
import com.github.kr328.clash.service.util.processingDir
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.UUID

/**
 * 记录订阅 YAML 里标注的“节点创建/发布时间”（# 节点更新时间: yyyy-MM-dd HH:mm），
 * 首页用它显示“更新于 ...”，而不是 App 拉取配置的时间。
 */
object NodeTimeStore {
    private const val PREFS_NAME = "node_meta"
    private val NODE_TIME_REGEX =
        Regex("""(?m)^#\s*节点更新时间[:：]\s*(\d{4}-\d{2}-\d{2} \d{2}:\d{2})\s*$""")

    private fun parseFromFile(file: File): Long? {
        if (!file.isFile) return null
        val text = runCatching { file.readText() }.getOrNull() ?: return null
        val value = NODE_TIME_REGEX.find(text)?.groupValues?.getOrNull(1) ?: return null
        return runCatching {
            SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).parse(value)?.time
        }.getOrNull()
    }

    /** 拉取成功后调用：从刚下载到 processingDir 的 config.yaml 解析节点时间并保存 */
    fun record(context: Context, uuid: UUID) {
        val time = parseFromFile(File(context.processingDir, "config.yaml")) ?: return
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putLong(uuid.toString(), time).apply()
    }

    /** 首页读取：优先缓存；旧版本已拉取的配置兜底直接解析 imported 目录里的 config.yaml */
    suspend fun read(context: Context, uuid: UUID): Long? = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val cached = prefs.getLong(uuid.toString(), 0L)
        if (cached > 0L) return@withContext cached

        val parsed = parseFromFile(File(context.importedDir.resolve(uuid.toString()), "config.yaml"))
            ?: return@withContext null
        prefs.edit().putLong(uuid.toString(), parsed).apply()
        parsed
    }
}