package com.github.kr328.clash.service

object DefaultSubscription {
    const val PROFILE_NAME = "每日节点"

    const val PRIMARY_URL =
        "https://gh-proxy.com/https://raw.githubusercontent.com/LMCome/node-subhub/main/latest-mobile.yaml"

    val FALLBACK_URLS = listOf(
        "https://ghproxy.net/https://raw.githubusercontent.com/LMCome/node-subhub/main/latest-mobile.yaml",
        "https://testingcf.jsdelivr.net/gh/LMCome/node-subhub@main/latest-mobile.yaml",
        "https://gcore.jsdelivr.net/gh/LMCome/node-subhub@main/latest-mobile.yaml",
    )

    // 12 小时自动更新
    const val UPDATE_INTERVAL_MS = 12L * 60L * 60L * 1000L

    fun candidatesFor(source: String): List<String> =
        if (source == PRIMARY_URL) listOf(PRIMARY_URL) + FALLBACK_URLS else listOf(source)
}