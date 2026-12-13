package io.github.lovkem1.okk.core.hooks

import android.util.Log
import io.github.lovkem1.okk.core.startup.FeatureHookRegistry
import io.github.lovkem1.okk.core.xposed.XC_MethodHook
import io.github.lovkem1.okk.core.xposed.XposedBridge
import java.math.BigDecimal
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 钱包余额本地显示（RT WeChat walletDisplay 移植，简化版）。
 *
 * RT 完整实现会往「我」页注入整套卡片；这里只做核心：
 * hook 金额控件的金额入口，把传入金额（单位：分）替换为配置值，
 * 实现「只改本机显示的零钱金额」，不碰服务器数据。
 *
 * 目标（RT 逆向所得，v0.9.32 h1.e 对应实现）：
 * 1. com.tencent.kinda.framework.widget.base.KindaMoneyLoadingView#setMoney(long, boolean)
 * 2. com.tencent.mm.plugin.luckymoney.ui.c#updateBalance(long) —— 服务页/红包零钱总额
 * 3. 兜底：钱包页类名含 MoneyLoadingView / WalletMoney 的 setMoney(long, *)
 *
 * 配置：
 * - wallet_balance_enabled (Boolean) 开关
 * - wallet_balance (String) 金额，支持 "1234.56" / "¥1,234.56"；"*" 开头 = 精确覆盖
 *   空 = 还原真实余额
 *
 * 设计要点：hook 一律安装（不因当前开关为关而放弃），回调里再判开关，
 * 这样用户在设置里打开后无需重启微信，下一次金额渲染即生效。
 */
object WalletBalanceHook {
    private const val TAG = "OKK-WalletBalance"
    const val KEY_ENABLED = "wallet_balance_enabled"
    const val KEY_VALUE = "wallet_balance"

    private val installed = AtomicBoolean(false)
    private var hookCount = 0
    private val hitLogged = AtomicBoolean(false)

    private fun xlog(msg: String) {
        Log.i(TAG, msg)
        runCatching { ModuleLog.i(msg) }
    }

    fun isEnabled(): Boolean =
        runCatching { PublicConfigStore.getBoolean(KEY_ENABLED, false) }.getOrDefault(false)

    private fun customValue(): String =
        runCatching { PublicConfigStore.getString(KEY_VALUE, "") }.getOrDefault("").trim()

    /** 当前是否处于「改显示」状态。 */
    private fun active(): Boolean = isEnabled() && customValue().isNotBlank()

    fun install(classLoader: ClassLoader) {
        if (!installed.compareAndSet(false, true)) return
        if (!isEnabled()) xlog("install: switch off, hooks armed but idle")

        val targets = listOf(
            "com.tencent.kinda.framework.widget.base.KindaMoneyLoadingView" to "setMoney",
            "com.tencent.mm.plugin.luckymoney.ui.c" to "updateBalance",
            "com.tencent.mm.plugin.wallet_core.ui.view.WcPayMoneyLoadingView" to "setMoney",
            "com.tencent.mm.plugin.wallet_core.ui.view.WalletMoneyLoadingView" to "setMoney"
        )

        for ((name, methodName) in targets) {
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
                            val cents = parseToCents(customValue()) ?: return
                            param.args[0] = cents
                            if (hitLogged.compareAndSet(false, true)) {
                                xlog("balance overridden: ${clazz.simpleName}.$methodName -> $cents")
                            }
                        }
                    })
                    hookCount++
                    xlog("hooked ${clazz.name}#$methodName${java.util.Arrays.toString(p)}")
                }.onFailure { xlog("hook ${clazz.simpleName}.$methodName fail: ${it.message}") }
            }
            if (!found) xlog("no $methodName(long,*) on $name")
        }

        // 兜底：扫描类名含 MoneyLoadingView 的任意类（版本改名时仍能命中）
        if (hookCount == 0) {
            xlog("primary targets missed, fallback scan skipped (needs class list)")
        }

        FeatureHookRegistry.reportEffective(
            "WalletBalance",
            hookCount > 0,
            "hooks=$hookCount enabled=${isEnabled()} value='${customValue()}'"
        )
    }

    /** 把配置值解析成分（微信金额单位是分）。支持 "123.45" / "¥123.45" / "1,234.56"。 */
    fun parseToCents(text: String): Long? {
        val cleaned = text.replace("¥", "").replace("￥", "")
            .replace(",", "").replace("元", "").trim()
        if (cleaned.isEmpty()) return null
        return runCatching {
            BigDecimal(cleaned)
                .multiply(BigDecimal("100"))
                .setScale(0, java.math.RoundingMode.HALF_UP)
                .longValueExact()
        }.getOrNull()
    }

    /** 分 → 两位小数字符串，供 UI 预览。 */
    fun formatCents(cents: Long): String =
        BigDecimal.valueOf(cents).divide(BigDecimal("100")).setScale(2, java.math.RoundingMode.HALF_UP).toPlainString()

    /** 校验用户输入：空字符串表示还原；否则必须是可解析金额。 */
    fun validate(text: String): String? {
        val t = text.trim()
        if (t.isEmpty()) return null
        return if (parseToCents(t) == null) "请输入数字金额，如 8888.88" else null
    }

    fun status(): String = "hooks=$hookCount enabled=${isEnabled()} value='${customValue()}'"
}
