package io.github.hyperisland.quickreply

import io.github.hyperisland.xposed.ConfigManager

/**
 * 「该 APP 的超级岛通知是否开启」的判定，只用于两种「轻回」形态的互斥择一：
 *
 * - 开启 → 通知以超级岛形式呈现，回复按钮挂在超级岛展开卡片上（[IslandReply] 那一种）；
 * - 未开启 → 通知正常出现在通知栏，回复按钮挂在通知横幅 / 面板行上（[ReplyBanner] 那一种）。
 *
 * 判定与 HyperIsland 自身「这条通知会不会上岛」的依据保持一致：
 * 1. 应用级：包名出现在「应用上岛」白名单 `pref_generic_whitelist` 里；
 * 2. 渠道级：`pref_channel_island_enabled_<pkg>_<channel>` 不为 `"false"`；
 * 3. 媒体岛额外看 `pref_media_island_enabled_<pkg>` 与 `pref_media_island_show_island_<pkg>`。
 *
 * 本对象只在 SystemUI 进程内被调用（与 [QuickReplyPolicy] 相同的作用域约束），
 * 不触碰任何第三方 APP 进程。
 */
object QuickReplyIslands {

    private const val KEY_APPS = "pref_generic_whitelist"
    private const val CHANNEL_PREFIX = "pref_channel_island_enabled_"
    private const val MEDIA_ENABLED_PREFIX = "pref_media_island_enabled_"
    private const val MEDIA_SHOW_PREFIX = "pref_media_island_show_island_"

    @Volatile
    private var apps: Set<String>? = null

    /** 配置变更时由 [QuickReplyHook.onConfigChanged] 调用，丢弃缓存。 */
    @JvmStatic
    fun invalidate() {
        apps = null
    }

    private fun apps(): Set<String> {
        apps?.let { return it }
        val csv = runCatching { ConfigManager.getString(KEY_APPS, "") }.getOrDefault("")
        val set = csv.split(',').asSequence().map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        apps = set
        return set
    }

    /**
     * @param pkg       源通知所属包名（已由调用方完成包名形态与 SystemUI 自身的排除）
     * @param channelId 源通知渠道；为空时只按应用级判定
     */
    @JvmStatic
    fun enabled(pkg: String?, channelId: String?): Boolean {
        if (pkg.isNullOrBlank()) return false
        val whitelist = apps()
        if (whitelist.isEmpty() || pkg !in whitelist) return false
        val channel = channelId.orEmpty().trim()
        if (channel.isEmpty()) return true
        // 该应用的「上岛渠道」白名单（`pref_channels_<pkg>`）：非空时只放行列出的渠道，
        // 与 NotificationHook.loadWhitelist() 的判定保持一致。
        val only = channelsOf(pkg)
        if (only.isNotEmpty() && channel !in only) return false
        val value = runCatching {
            ConfigManager.getString(CHANNEL_PREFIX + pkg + "_" + channel, "true")
        }.getOrDefault("true")
        if (value == "false") return false
        if (channel == "media") return mediaEnabled(pkg)
        return true
    }

    private fun channelsOf(pkg: String): Set<String> = runCatching {
        ConfigManager.getString("pref_channels_$pkg", "")
            .split(',')
            .asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()
    }.getOrDefault(emptySet())

    private fun mediaEnabled(pkg: String): Boolean = runCatching {
        ConfigManager.getBoolean(MEDIA_ENABLED_PREFIX + pkg, true) &&
            ConfigManager.getBoolean(MEDIA_SHOW_PREFIX + pkg, true)
    }.getOrDefault(true)
}
