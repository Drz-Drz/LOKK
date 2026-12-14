package io.github.lovkem1.okk.core.hooks

import android.util.Log
import io.github.lovkem1.okk.core.hooks.plugins.ActivityUtils
import io.github.lovkem1.okk.core.startup.FeatureHookRegistry
import io.github.lovkem1.okk.core.xposed.XC_MethodHook
import io.github.lovkem1.okk.core.xposed.XposedBridge
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.WeakHashMap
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

    /** 缓存：金额控件实例 → 是否零钱通（WeakHashMap 防泄漏，同一控件只算一次） */
    private val lqtCache: MutableMap<Any, Boolean> =
        java.util.Collections.synchronizedMap(WeakHashMap())

    /** 缓存：Activity → Fragment reportUrl */
    private val reportUrlCache: MutableMap<Any, String?> =
        java.util.Collections.synchronizedMap(WeakHashMap())

    /**
     * 判断当前金额控件属于零钱通还是零钱（带缓存，同一控件只计算一次）。
     * 1) Fragment getReportUrl() 含 LQTDetail/Lqt → 零钱通
     * 2) Fragment getReportUrl() 含 BalanceEntry → 零钱
     * 3) 控件附近 View 树搜「零钱通」/「账户余额」→ 零钱通；「我的零钱」→ 零钱
     * 4) Activity 类名兜底
     */
    private fun isLqtTarget(thisObj: Any?): Boolean {
        if (thisObj == null) return false
        lqtCache[thisObj]?.let { return it }
        val result = computeIsLqt(thisObj)
        lqtCache[thisObj] = result
        return result
    }

    private fun computeIsLqt(thisObj: Any): Boolean {
        // (1) Activity 类名（最便宜，零反射）
        val actName = runCatching { ActivityUtils.getTopMostActivity()?.javaClass?.name ?: "" }
            .getOrDefault("")
        if (actName.contains("Lqt", ignoreCase = true)) return true

        // (2) Fragment reportUrl（反射，已缓存）
        val reportUrl = getFragmentReportUrlCached()
        if (reportUrl != null) {
            if (reportUrl.contains("LQTDetail", ignoreCase = true) ||
                reportUrl.contains("Lqt", ignoreCase = true)) return true
            if (reportUrl.contains("BalanceEntry", ignoreCase = true)) return false
        }

        // (3) 控件附近搜文字（只搜父链 2 层）
        val view = resolveView(thisObj) ?: return false
        var v: android.view.View? = view
        var depth = 0
        while (v != null && depth < 2) {
            if (viewTreeContainsText(v, "零钱通", 2)) return true
            if (viewTreeContainsText(v, "账户余额", 2)) return true
            if (viewTreeContainsText(v, "我的零钱", 2)) return false
            v = v.parent as? android.view.View
            depth++
        }

        return false
    }

    /** 取 Fragment reportUrl（按 Activity 缓存）。 */
    private fun getFragmentReportUrlCached(): String? {
        val act = ActivityUtils.getTopMostActivity() ?: return null
        reportUrlCache[act]?.let { return it }
        val url = computeReportUrl(act)
        reportUrlCache[act] = url
        return url
    }

    private fun computeReportUrl(act: android.app.Activity): String? {
        runCatching {
            val m = act.javaClass.getMethod("topShowFragment")
            m.isAccessible = true
            val frag = m.invoke(act) ?: return null
            val rm = frag.javaClass.getMethod("getReportUrl")
            rm.isAccessible = true
            return rm.invoke(frag) as? String
        }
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

    fun install(classLoader: ClassLoader) {
        if (!installed.compareAndSet(false, true)) return
        if (!isEnabled()) xlog("install: switch off, hooks armed but idle")

        // ---- 1) KindaMoneyLoadingView.setMoney(long, boolean) ----
        val clazz = runCatching {
            classLoader.loadClass("com.tencent.kinda.framework.widget.base.KindaMoneyLoadingView")
        }.getOrNull()
        if (clazz != null) {
            for (m in clazz.declaredMethods) {
                if (m.name != "setMoney") continue
                val p = m.parameterTypes
                if (p.isEmpty() || p[0] != java.lang.Long.TYPE) continue
                runCatching {
                    m.isAccessible = true
                    XposedBridge.hookMethod(m, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if (!active()) return
                            val lqt = isLqtTarget(param.thisObject)
                            val raw = if (lqt) customLqt() else customBalance()
                            if (raw.isBlank()) return
                            val cents = parseToCents(raw) ?: return
                            param.args[0] = cents
                        }
                    })
                    hookCount++
                }.onFailure { xlog("hook KindaMoneyLoadingView.setMoney fail: ${it.message}") }
            }
        }

        // ---- 2) WcPayMoneyLoadingView.setMoney(String) + setNewMoney(String) ----
        //    e/f 是内部方法，被 setMoney/setNewMoney 调用，不单独 hook（避免重复触发）
        val wcPay = runCatching {
            classLoader.loadClass("com.tencent.mm.plugin.wallet_core.ui.view.WcPayMoneyLoadingView")
        }.getOrNull()
        if (wcPay != null) {
            for (m in wcPay.declaredMethods) {
                if (m.name != "setMoney" && m.name != "setNewMoney") continue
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
                            param.args[0] = formatCents(cents)
                        }
                    })
                    hookCount++
                }.onFailure { xlog("hook WcPay.${m.name} fail: ${it.message}") }
            }
        }

        FeatureHookRegistry.reportEffective(
            "WalletBalance",
            hookCount > 0,
            "hooks=$hookCount enabled=${isEnabled()} balance='${customBalance()}' lqt='${customLqt()}'"
        )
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
