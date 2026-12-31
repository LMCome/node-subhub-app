package com.github.kr328.clash.service

import android.content.Context
import com.github.kr328.clash.service.util.importedDir
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.UUID

/**
 * 读取订阅 YAML 里标注的“节点创建/发布时间”（# 节点更新时间: yyyy-MM-dd HH:mm），
 * 首页用它显示“更新于 ...”，而不是 App 拉取配置的时间。
 *
 * 每次都从已导入的 config.yaml 读取，不跨进程缓存：更新的 Worker/RemoteService 在
 * :background 进程，首页在主进程，SharedPreferences 不能跨进程同步，缓存会停在旧时间。
 */
object NodeTimeStore {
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

    /** 首页读取：直接解析 imported 目录里最新的 config.yaml */
    suspend fun read(context: Context, uuid: UUID): Long? = withContext(Dispatchers.IO) {
        val config = context.importedDir.resolve(uuid.toString()).resolve("config.yaml")
        parseFromFile(config)
    }
}
