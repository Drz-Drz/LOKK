package io.github.lovkem1.okk.core.hooks

import java.util.concurrent.ConcurrentHashMap

/**
 * 被防撤回拦截的消息 id 记录。
 *
 * RT WeChat 的做法：源头拦截撤回指令后，把 msgSvrId 记入 q2.t(Set)，
 * 消息行 bind 时命中即贴「已撤回」胶囊（e53 自定义 Drawable）。
 *
 * OKK 对应：AntiRevokeHook 源头 BLOCKED source revoke 时 mark(serverId)，
 * RevokeBadgeHook 在消息行 bind 时查 contains(msgSvrId/msgId)。
 *
 * 用 TTL 防止无限增长；rollback 场景（同一 serverId 再次出现）由 Set 语义天然去重。
 */
internal object RevokeBadgeRegistry {
    private const val TTL_MS = 7L * 24L * 60L * 60L * 1000L
    private val ids = ConcurrentHashMap<Long, Long>()

    fun mark(vararg messageIds: Long, now: Long = System.currentTimeMillis()) {
        prune(now)
        messageIds
            .asSequence()
            .filter { it > 0L }
            .forEach { ids[it] = now }
    }

    fun contains(vararg messageIds: Long, now: Long = System.currentTimeMillis()): Boolean {
        prune(now)
        return messageIds.any { it > 0L && ids.containsKey(it) }
    }

    private fun prune(now: Long) {
        ids.entries.removeIf { (_, timestamp) -> now - timestamp > TTL_MS }
    }

    fun clearForTest() {
        ids.clear()
    }

    fun sizeForDebug(): Int = ids.size
}
