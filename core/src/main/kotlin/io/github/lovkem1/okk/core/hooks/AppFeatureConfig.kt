package io.github.lovkem1.okk.core.hooks

data class AppFeatureOptions(
    val antiRevoke: Boolean = false,
    /** 防撤回时在气泡旁显示「已撤回」橙色胶囊（RT WeChat 样式） */
    val revokeBadge: Boolean = false,
    val revokeNotice: Boolean = false,
    /** anti_recall_keep_self：自己撤回的消息是否也拦截保留 */
    val keepSelfRevoke: Boolean = false,
    /** anti_recall_notice_text，变量 {name} {content} */
    val revokeNoticeTemplate: String = "{name}撤回了一条消息",
    val mediaProtect: Boolean = false,
    val antiMomentsDelete: Boolean = false,
    val swipeQuote: Boolean = false,
    val swipeRepeat: Boolean = false,
    val customBubble: Boolean = false,
    val settingsEntry: Boolean = true
)

object AppFeatureConfig {
    @Volatile
    private var lastLoadTime = 0L

    @Volatile
    private var cached = AppFeatureOptions()

    @Volatile
    private var listenerRegistered = false

    /** 注册配置变化监听（保存即生效）：任一相关 key 变化后立即失效缓存，下次 load 重读。 */
    private fun ensureListener() {
        if (listenerRegistered) return
        listenerRegistered = true
        val keys = listOf(
            "anti_revoke", "revoke_badge", "revoke_notice_enabled", "anti_revoke_keep_self",
            "anti_revoke_notice_text", "media_protect_enabled", "anti_moments_delete",
            "swipe_quote", "bubble_enabled", "settings_entry_enabled"
        )
        keys.forEach { k ->
            PublicConfigStore.addListener(k) { lastLoadTime = 0L }
        }
    }

    fun load(now: Long = System.currentTimeMillis()): AppFeatureOptions {
        ensureListener()
        if (now - lastLoadTime < 5_000L) return cached
        lastLoadTime = now
        // 微信进程优先公共 properties；XSP 常读不到
        val badge = cfgBool("revoke_badge", false)
        cached = AppFeatureOptions(
            antiRevoke = cfgBool("anti_revoke", false),
            revokeBadge = badge,
            // 「已撤回胶囊」开启时用 RT 样式替代 OKK 系统提示文字：
            // 关掉 revokeNotice → 不再插入「XX撤回了一条消息[已阻止]」灰色系统行，
            // 只保留原消息气泡 + 气泡旁的橙色胶囊。两者互斥，胶囊优先。
            revokeNotice = cfgBool("revoke_notice_enabled", false) && !badge,
            keepSelfRevoke = cfgBool("anti_revoke_keep_self", false),
            revokeNoticeTemplate = cfgStr(
                "anti_revoke_notice_text",
                "{name}撤回了一条消息"
            ),
            mediaProtect = cfgBool("media_protect_enabled", false),
            antiMomentsDelete = cfgBool("anti_moments_delete", false),
            swipeQuote = cfgBool("swipe_quote", false),
            swipeRepeat = false,
            customBubble = cfgBool("bubble_enabled", false),
            settingsEntry = cfgBool("settings_entry_enabled", true)
        )
        return cached
    }

    private fun cfgBool(key: String, default: Boolean): Boolean {
        // 公共 properties 优先（微信进程 XSP 常读不到）
        // PublicConfigStore 的 defaults 会补全缺键，settings_entry 默认 true
        return PublicConfigStore.getBoolean(key, default)
    }

    private fun cfgStr(key: String, default: String): String {
        return PublicConfigStore.getString(key, default)
    }
}
