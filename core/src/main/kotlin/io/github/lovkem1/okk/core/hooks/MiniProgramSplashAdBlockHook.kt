package io.github.lovkem1.okk.core.hooks

import android.app.Activity
import android.os.Bundle
import android.util.Log
import io.github.lovkem1.okk.core.compat.DexKitSupport
import io.github.lovkem1.okk.core.startup.FeatureHookRegistry
import io.github.lovkem1.okk.core.xposed.XC_MethodHook
import io.github.lovkem1.okk.core.xposed.XposedBridge
import io.github.lovkem1.okk.core.xposed.XposedHelpers
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 小程序去开屏广告（AppBrandSplashAd / 封面广告）。
 *
 * 双策略组合：
 * A. DexKit 锚点定位判定层 → 强制返回 false/null
 *    锚点：canShowAppBrandAd, experiment value:%s（实验开关）
 *          checkCanShowAd, showAd experiment closed（冷启动判定）
 *    好处：不依赖混淆类名，微信更新后自动重定位
 *
 * B. Activity 兜底：AppBrandAdUI.onCreate → finish()
 *    类名稳定（未混淆），广告界面被拉起时立即关闭
 *
 * C. RT 配置劫持：拦截 clicfg_appbrand_ad_hot_start 配置读取
 *    锚点：clicfg_appbrand_ad_hot_start（配置键名不随混淆变化）
 */
object MiniProgramSplashAdBlockHook {
    private const val TAG = "OKK-MiniSplashAd"
    const val KEY = "remove_miniprogram_splash_ad"

    private val installed = AtomicBoolean(false)
    private val blocked = AtomicInteger(0)
    private var hookCount = 0

    private fun xlog(msg: String) {
        Log.i(TAG, msg)
        runCatching { ModuleLog.i(msg) }
    }

    fun isEnabled(): Boolean =
        runCatching { PublicConfigStore.getBoolean(KEY, false) }.getOrDefault(false)

    fun install(context: android.content.Context, classLoader: ClassLoader, modulePath: String? = null) {
        if (!installed.compareAndSet(false, true)) return
        xlog("install enabled=${isEnabled()} wechatCl=${classLoader.hashCode()}")

        // ── 策略 A：DexKit 锚点定位实验开关 ──
        hookExperimentSwitch(context, classLoader, modulePath)

        // ── 策略 B：Activity 兜底（最可靠，类名稳定）──
        hookAdActivity(classLoader)

        // ── 策略 C：RT 配置劫持 clicfg_appbrand_ad_hot_start ──
        hookConfigRead(context, classLoader, modulePath)

        FeatureHookRegistry.reportEffective(
            "MiniProgramSplashAd",
            hookCount > 0,
            "hooks=$hookCount enabled=${isEnabled()} blocked=${blocked.get()}"
        )
        xlog("install done: $hookCount hooks installed")
    }

    /**
     * 策略 A：用 DexKit 找到包含实验开关日志串的类，hook 其 boolean 返回方法。
     * 锚点：canShowAppBrandAd, experiment value:%s
     */
    private fun hookExperimentSwitch(context: android.content.Context, cl: ClassLoader, mp: String?) {
        runCatching {
            val clazz = DexKitSupport.findClassByStrings(
                context, cl, mp,
                "canShowAppBrandAd, experiment value:%s"
            )
            if (clazz == null) {
                xlog("A: experiment switch class not found by anchor")
                return
            }
            xlog("A: found experiment class: ${clazz.name}")
            // hook 所有 boolean 返回的无参方法（实验开关通常是 ()Z）
            var hooked = 0
            for (m in clazz.declaredMethods) {
                if (m.parameterTypes.isNotEmpty()) continue
                if (m.returnType != Boolean::class.javaPrimitiveType && m.returnType != Boolean::class.java) continue
                m.isAccessible = true
                XposedBridge.hookMethod(m, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!isEnabled()) return
                        param.result = false
                        logBlocked("A: ${clazz.simpleName}.${m.name}() -> false")
                    }
                })
                hooked++
                xlog("A: hooked ${clazz.name}.${m.name}()Z")
            }
            hookCount += hooked
            if (hooked == 0) xlog("A: no boolean method found in ${clazz.name}")
        }.onFailure { xlog("A: hookExperimentSwitch fail: ${it.message}") }
    }

    /**
     * 策略 B：hook AppBrandAdUI.onCreate → finish()（类名稳定，不随混淆变化）
     */
    private fun hookAdActivity(cl: ClassLoader) {
        runCatching {
            val ui = XposedHelpers.findClass(
                "com.tencent.mm.plugin.appbrand.ad.ui.AppBrandAdUI", cl
            )
            XposedHelpers.findAndHookMethod(
                ui, "onCreate", Bundle::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (!isEnabled()) return
                        (param.thisObject as? Activity)?.finish()
                        logBlocked("B: AppBrandAdUI.onCreate -> finish()")
                    }
                })
            hookCount++
            xlog("B: hooked AppBrandAdUI.onCreate")
        }.onFailure { xlog("B: AppBrandAdUI hook fail: ${it.message}") }

        // 也 hook onResume 兜底（有些版本 onCreate 后广告仍短暂显示）
        runCatching {
            val ui = XposedHelpers.findClass(
                "com.tencent.mm.plugin.appbrand.ad.ui.AppBrandAdUI", cl
            )
            XposedHelpers.findAndHookMethod(
                ui, "onResume",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (!isEnabled()) return
                        (param.thisObject as? Activity)?.finish()
                        logBlocked("B: AppBrandAdUI.onResume -> finish()")
                    }
                })
            hookCount++
            xlog("B: hooked AppBrandAdUI.onResume")
        }.onFailure { xlog("B: AppBrandAdUI.onResume hook fail: ${it.message}") }
    }

    /**
     * 策略 C：hook clicfg 配置读取，把 clicfg_appbrand_ad_hot_start 的值改写为"关闭"。
     * 锚点：clicfg_appbrand_ad_hot_start（配置键名不随混淆变化）
     */
    private fun hookConfigRead(context: android.content.Context, cl: ClassLoader, mp: String?) {
        runCatching {
            // 找包含 clicfg_appbrand_ad_hot_start 的类（配置读取器）
            val clazz = DexKitSupport.findClassByStrings(
                context, cl, mp,
                "clicfg_appbrand_ad_hot_start"
            )
            if (clazz == null) {
                xlog("C: config reader class not found by anchor")
                return
            }
            xlog("C: found config class: ${clazz.name}")
            // hook 返回 String/boolean 的方法（配置读取器）
            var hooked = 0
            for (m in clazz.declaredMethods) {
                if (m.parameterTypes.isNotEmpty()) continue
                val ret = m.returnType
                if (ret == Boolean::class.javaPrimitiveType || ret == Boolean::class.java) {
                    m.isAccessible = true
                    XposedBridge.hookMethod(m, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if (!isEnabled()) return
                            param.result = false
                            logBlocked("C: ${clazz.simpleName}.${m.name}() -> false (config)")
                        }
                    })
                    hooked++
                    xlog("C: hooked ${clazz.name}.${m.name}()Z (config)")
                }
            }
            hookCount += hooked
            if (hooked == 0) xlog("C: no boolean method in config class ${clazz.name}")
        }.onFailure { xlog("C: hookConfigRead fail: ${it.message}") }
    }

    private fun logBlocked(msg: String) {
        val c = blocked.incrementAndGet()
        if (c <= 5 || c % 50 == 0) xlog("blocked #$c: $msg")
    }

    fun status(): String = "hooks=$hookCount enabled=${isEnabled()} blocked=${blocked.get()}"
}
