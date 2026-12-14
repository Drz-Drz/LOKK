package io.github.lovkem1.okk.core.startup

object WeChatProcessPolicy {
    private const val WECHAT_PACKAGE = "com.tencent.mm"

    /** 小程序子进程（广告逻辑跑在这里，不在主进程） */
    private const val APPBRAND_PREFIX = ":appbrand"
    private val APPBRAND_RANGE = 0..4

    /** 当前是否在小程序子进程（:appbrand0..4） */
    fun isAppBrandProcess(processName: String): Boolean {
        if (!processName.startsWith(APPBRAND_PREFIX)) return false
        val suffix = processName.removePrefix(APPBRAND_PREFIX).toIntOrNull() ?: return false
        return suffix in APPBRAND_RANGE
    }

    /**
     * 主进程 + 小程序子进程都处理。
     * 主进程：UI / 聊天 / 钱包等 30+ 功能
     * 小程序子进程：仅广告拦截（AppBrandSplashAd / AppBrandAdUI 跑在这里）
     */
    fun shouldHandle(
        packageName: String,
        processName: String,
        isFirstApplication: Boolean
    ): Boolean {
        if (packageName != WECHAT_PACKAGE) return false
        // 主进程：processName 等于包名
        if (processName == WECHAT_PACKAGE) return true
        // 小程序子进程：广告逻辑在这里运行
        if (isAppBrandProcess(processName)) return true
        // 兼容极少数 ROM 上报 processName 为空
        if (processName.isBlank()) return isFirstApplication
        return false
    }
}
