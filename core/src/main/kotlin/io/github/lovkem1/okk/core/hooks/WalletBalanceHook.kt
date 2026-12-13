package io.github.lovkem1.okk.core.hooks

import android.util.Log
import io.github.lovkem1.okk.core.hooks.plugins.ActivityUtils
import io.github.lovkem1.okk.core.startup.FeatureHookRegistry
import io.github.lovkem1.okk.core.xposed.XC_MethodHook
import io.github.lovkem1.okk.core.xposed.XposedBridge
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 钱包余额本地显示（RT WeChat walletDisplay / walletLqtDisplay 移植，简化版）。
 *
 * 只改本机屏幕显示的金额，不碰服务器/真实余额。
 *
 * 微信 8.0 的金额渲染入口（真机 dex 逆向确认）：
 * 1. WcPayMoneyLoadingView.setMoney(String) / e(String,Z) / f(String,ZZZ)
 *    —— 服务页（MallIndexUIv2 字段 K）与钱包页列表用这个，参数是格式化好的金额串。
 *    这是图一「服务 ¥1.36」的真实入口；旧版只 hook setMoney(long) 会漏掉它。
 * 2. KindaMoneyLoadingView.setMoney(long, boolean)
 *    —— Kinda 框架钱包页，参数是「分」。RT 主导入点。
 * 3. luckymoney.ui.c.updateBalance(long) —— 服务页/红包零钱总额刷新。
 *
 * 零钱 vs 零钱通：这两个值在 RT 里是两个独立配置（walletDisplay / walletLqtDisplay）。
 * 这里按当前 Activity 类名区分：类名含 Lqt（WalletLqtDetailUI / WalletLqtPlanHomeUI 等）
 * → 用零钱通值；其余（服务页 MallIndexUI*、WalletBalanceManagerUI）→ 用零钱值。
 *
 * 配置：
 * - wallet_balance_enabled (Boolean) 总开关
 * - wallet_balance       (String) 零钱金额，空 = 还原真实
 * - wallet_balance_lqt   (String) 零钱通金额，空 = 还原真实
 *
 * hook 一律安装（不因开关关闭而放弃），回调里再判开关，打开后无需重启微信。
 */
object WalletBalanceHook {
    private const val TAG = "OKK-WalletBalance"
    const val KEY_ENABLED = "wallet_balance_enabled"
    const val KEY_VALUE = "wallet_balance"          // 零钱
    const val KEY_VALUE_LQT = "wallet_balance_lqt"  // 零钱通

    private val installed = AtomicBoolean(false)
    private var hookCount = 0
    private val hitLogged = AtomicBoolean(false)

    private fun xlog(msg: String) {
        Log.i(TAG, msg)
        runCatching { ModuleLog.i(msg) }
    }

    fun isEnabled(): Boolean =
        runCatching { PublicConfigStore.getBoolean(KEY_ENABLED, false) }.getOrDefault(false)

    private fun valueFor(key: String): String =
        runCatching { PublicConfigStore.getString(key, "") }.getOrDefault("").trim()

    private fun customBalance(): String = valueFor(KEY_VALUE)
    private fun customLqt(): String = valueFor(KEY_VALUE_LQT)

    /** 当前是否处于「改显示」状态：任一金额非空即生效。 */
    private fun active(): Boolean = isEnabled() &&
        (customBalance().isNotBlank() || customLqt().isNotBlank())

    /**
     * 判断当前金额控件属于零钱通还是零钱。
     * 1) Fragment getReportUrl() 含 LQTDetail/Lqt → 零钱通（RT 同源判据，最可靠）
     * 2) Fragment getReportUrl() 含 BalanceEntry → 零钱
     * 3) View 树搜「账户余额」→ 零钱通详情页；「我的零钱」→ 零钱明细页
     * 4) View 树搜「零钱通」→ 零钱通（钱包列表页行标签）
     * 5) Activity 类名兜底
     */
    private fun isLqtTarget(thisObj: Any?): Boolean {
        // (1)(2) Fragment getReportUrl —— 详情页判据
        val reportUrl = getFragmentReportUrl()
        if (reportUrl != null) {
            if (reportUrl.contains("LQTDetail", ignoreCase = true) ||
                reportUrl.contains("Lqt", ignoreCase = true)) return true
            if (reportUrl.contains("BalanceEntry", ignoreCase = true)) return false
        }

        // (3) 页面特定文字（详情页兜底）
        val view = resolveView(thisObj) ?: return false
        var root: android.view.View = view
        while (root.parent is android.view.View) {
            root = root.parent as android.view.View
        }
        if (viewTreeContainsText(root, "账户余额", 8)) return true   // 零钱通详情页
        if (viewTreeContainsText(root, "我的零钱", 8)) return false  // 零钱明细页

        // (4) 钱包列表页：行标签「零钱通」
        var v: android.view.View? = view
        var depth = 0
        while (v != null && depth < 5) {
            if (viewTreeContainsText(v, "零钱通", 3)) return true
            v = v.parent as? android.view.View
            depth++
        }

        // (5) Activity 类名兜底
        val actName = runCatching { ActivityUtils.getTopMostActivity()?.javaClass?.name ?: "" }
            .getOrDefault("")
        return actName.contains("Lqt", ignoreCase = true)
    }

    /** 取当前 Fragment 的 getReportUrl()（Kinda 框架 UIPageFragmentActivity → topShowFragment）。 */
    private fun getFragmentReportUrl(): String? {
        val act = ActivityUtils.getTopMostActivity() ?: return null
        // 尝试 topShowFragment() → getReportUrl()
        runCatching {
            val m = act.javaClass.getMethod("topShowFragment")
            m.isAccessible = true
            val frag = m.invoke(act) ?: return null
            val rm = frag.javaClass.getMethod("getReportUrl")
            rm.isAccessible = true
            return rm.invoke(frag) as? String
        }
        // 尝试 getFragmentList() → 取最后一个 → getReportUrl()
        runCatching {
            val m = act.javaClass.getMethod("getFragmentList")
            m.isAccessible = true
            val list = m.invoke(act) as? List<*> ?: return null
            val frag = list.lastOrNull() ?: return null
            val rm = frag.javaClass.getMethod("getReportUrl")
            rm.isAccessible = true
            return rm.invoke(frag) as? String
        }
        return null
    }

    /** 从 thisObj 解析真实 Android View（处理 KindaMoneyLoadingView 等包装类）。 */
    private fun resolveView(thisObj: Any?): android.view.View? {
        return when (thisObj) {
            null -> null
            is android.view.View -> thisObj
            else -> {
                // KindaMoneyLoadingView / MMKView 包装类：先试 getView()，再试 loadingView 字段
                runCatching {
                    val m = thisObj.javaClass.getMethod("getView")
                    m.isAccessible = true
                    m.invoke(thisObj) as? android.view.View
                }.getOrNull() ?:
                runCatching {
                    val f = thisObj.javaClass.getDeclaredField("loadingView")
                    f.isAccessible = true
                    f.get(thisObj) as? android.view.View
                }.getOrNull()
            }
        }
    }

    /** 递归搜索 view 子树中是否有 TextView / contentDescription 含 keyword。 */
    private fun viewTreeContainsText(view: android.view.View, keyword: String, maxDepth: Int): Boolean {
        if (maxDepth <= 0) return false
        // 文本
        if (view is android.widget.TextView) {
            val text = view.text?.toString() ?: ""
            if (text.contains(keyword)) return true
        }
        // contentDescription
        view.contentDescription?.toString()?.let {
            if (it.contains(keyword)) return true
        }
        // 递归子 View
        if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) {
                val child = view.getChildAt(i) ?: continue
                if (viewTreeContainsText(child, keyword, maxDepth - 1)) return true
            }
        }
        return false
    }

    private fun logHit(what: String) {
        if (hitLogged.compareAndSet(false, true)) {
            xlog("balance overridden: $what")
        }
    }

    fun install(classLoader: ClassLoader) {
        if (!installed.compareAndSet(false, true)) return
        if (!isEnabled()) xlog("install: switch off, hooks armed but idle")

        // ---- 1) long 分金额入口：KindaMoneyLoadingView / luckymoney c ----
        val longTargets = arrayOf(
            "com.tencent.kinda.framework.widget.base.KindaMoneyLoadingView" to "setMoney",
            "com.tencent.mm.plugin.luckymoney.ui.c" to "updateBalance"
        )
        for ((name, methodName) in longTargets) {
            val clazz = runCatching { classLoader.loadClass(name) }.getOrNull() ?: continue
            var found = false
            for (m in clazz.declaredMethods) {
                if (m.name != methodName) continue
                val p = m.parameterTypes
                if (p.isEmpty() || p[0] != java.lang.Long.TYPE) continue
                found = true
                runCatching {
                    m.isAccessible = true
                    XposedBridge.hookMethod(m, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if (!active()) return
                            val lqt = isLqtTarget(param.thisObject)
                            val raw = if (lqt) customLqt() else customBalance()
                            if (raw.isBlank()) return // 该页面未设置 → 保留真实值
                            val cents = parseToCents(raw) ?: return
                            param.args[0] = cents
                            logHit("${clazz.simpleName}.$methodName -> $cents (${if (lqt) "lqt" else "balance"})")
                        }
                    })
                    hookCount++
                    xlog("hooked ${clazz.name}#$methodName${java.util.Arrays.toString(p)}")
                }.onFailure { xlog("hook ${clazz.simpleName}.$methodName fail: ${it.message}") }
            }
            if (!found) xlog("no $methodName(long,*) on $name")
        }

        // ---- 2) String 金额入口：WcPayMoneyLoadingView（服务页 ¥1.36 / 钱包列表）----
        tryHookString(classLoader, "com.tencent.mm.plugin.wallet_core.ui.view.WcPayMoneyLoadingView", "setMoney")
        tryHookString(classLoader, "com.tencent.mm.plugin.wallet_core.ui.view.WcPayMoneyLoadingView", "setNewMoney")
        tryHookString(classLoader, "com.tencent.mm.plugin.wallet_core.ui.view.WcPayMoneyLoadingView", "e")
        tryHookString(classLoader, "com.tencent.mm.plugin.wallet_core.ui.view.WcPayMoneyLoadingView", "f")

        FeatureHookRegistry.reportEffective(
            "WalletBalance",
            hookCount > 0,
            "hooks=$hookCount enabled=${isEnabled()} balance='${customBalance()}' lqt='${customLqt()}'"
        )
    }

    /** hook 第一个参数是 String 的金额方法，把格式化金额串替换成配置值。 */
    private fun tryHookString(classLoader: ClassLoader, className: String, methodName: String) {
        val clazz = runCatching { classLoader.loadClass(className) }.getOrNull() ?: return
        for (m in clazz.declaredMethods) {
            if (m.name != methodName) continue
            val p = m.parameterTypes
            if (p.isEmpty() || p[0] != String::class.java) continue
            runCatching {
                m.isAccessible = true
                XposedBridge.hookMethod(m, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!active()) return
                        val lqt = isLqtTarget(param.thisObject)
                        val raw = if (lqt) customLqt() else customBalance()
                        if (raw.isBlank()) return
                        val cents = parseToCents(raw) ?: return
                        // WcPay 收到的是展示串，如 "1.36" / "1,234.56"；用配置的两位小数覆盖
                        param.args[0] = formatCents(cents)
                        logHit("${clazz.simpleName}.$methodName(String) -> ${formatCents(cents)} (${if (lqt) "lqt" else "balance"})")
                    }
                })
                hookCount++
                xlog("hooked ${clazz.name}#$methodName${java.util.Arrays.toString(p)}")
            }.onFailure { xlog("hook ${clazz.simpleName}.$methodName fail: ${it.message}") }
        }
    }

    /** 把配置值解析成分（微信金额底层单位是分）。支持 "123.45" / "¥123.45" / "1,234.56"。 */
    fun parseToCents(text: String): Long? {
        val cleaned = text.replace("¥", "").replace("￥", "")
            .replace(",", "").replace("元", "").trim()
        if (cleaned.isEmpty()) return null
        return runCatching {
            BigDecimal(cleaned)
                .multiply(BigDecimal("100"))
                .setScale(0, RoundingMode.HALF_UP)
                .longValueExact()
        }.getOrNull()
    }

    /** 分 → 两位小数字符串，供 UI 预览与展示串替换。 */
    fun formatCents(cents: Long): String =
        BigDecimal.valueOf(cents).divide(BigDecimal("100")).setScale(2, RoundingMode.HALF_UP).toPlainString()

    /** 校验用户输入：空字符串表示还原；否则必须是可解析金额。 */
    fun validate(text: String): String? {
        val t = text.trim()
        if (t.isEmpty()) return null
        return if (parseToCents(t) == null) "请输入数字金额，如 8888.88" else null
    }

    fun status(): String =
        "hooks=$hookCount enabled=${isEnabled()} balance='${customBalance()}' lqt='${customLqt()}'"
}
