package io.github.lovkem1.okk.core.hooks

import android.app.Activity
import android.os.Bundle
import android.util.Log
import io.github.lovkem1.okk.core.startup.FeatureHookRegistry
import io.github.lovkem1.okk.core.xposed.XC_MethodHook
import io.github.lovkem1.okk.core.xposed.XposedBridge
import io.github.lovkem1.okk.core.xposed.XposedHelpers
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 小程序去开屏广告（AppBrandSplashAd / 封面广告）。
 *
 * 三层组合拦截，覆盖冷启动、热启动、JS API 触发三条路径（微信 8.0.80 逆向）：
 * 1. gd1.d.b()          → 返回 false（实验总开关，覆盖冷启动主路径）
 * 2. g7.N2(g7)          → 返回 false（冷启动判定，覆盖 Debug 强制展示分支）
 * 3. gd1.a0.b(String)   → 返回 null（热启动广告信息，微信自己跳过）
 * 4. AppBrandAdUI.onCreate → finish()（Activity 兜底，版本漂移安全网）
 *
 * 配置：remove_miniprogram_splash_ad (Boolean) 开关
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

    fun install(classLoader: ClassLoader) {
        if (!installed.compareAndSet(false, true)) return
        xlog("install enabled=${isEnabled()}")

        // ── 第 1 层：实验总开关 gd1.d.b() → false ──
        runCatching {
            val ab = XposedHelpers.findClass("gd1.d", classLoader)
            val m = ab.getDeclaredMethod("b").also { it.isAccessible = true }
            XposedBridge.hookMethod(m, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!isEnabled()) return
                    param.result = false
                    logHit("gd1.d.b() -> false (experiment off)")
                }
            })
            hookCount++
            xlog("hooked gd1.d.b()")
        }.onFailure { xlog("hook gd1.d.b fail: ${it.message}") }

        // ── 第 2 层：冷启动判定 g7.N2(g7) → false ──
        runCatching {
            val runtime = XposedHelpers.findClass("com.tencent.mm.plugin.appbrand.g7", classLoader)
            val m = runtime.getDeclaredMethod("N2", runtime).also { it.isAccessible = true }
            XposedBridge.hookMethod(m, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!isEnabled()) return
                    param.result = false
                    logHit("g7.N2() -> false (cold start block)")
                }
            })
            hookCount++
            xlog("hooked g7.N2()")
        }.onFailure { xlog("hook g7.N2 fail: ${it.message}") }

        // ── 第 3 层：热启动广告信息 gd1.a0.b(String) → null ──
        runCatching {
            val a0 = XposedHelpers.findClass("gd1.a0", classLoader)
            val m = a0.getDeclaredMethod("b", String::class.java).also { it.isAccessible = true }
            XposedBridge.hookMethod(m, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!isEnabled()) return
                    param.result = null
                    logHit("gd1.a0.b() -> null (hot start ad info)")
                }
            })
            hookCount++
            xlog("hooked gd1.a0.b()")
        }.onFailure { xlog("hook gd1.a0.b fail: ${it.message}") }

        // ── 第 4 层：Activity 兜底 AppBrandAdUI.onCreate → finish() ──
        runCatching {
            val ui = XposedHelpers.findClass(
                "com.tencent.mm.plugin.appbrand.ad.ui.AppBrandAdUI", classLoader
            )
            XposedHelpers.findAndHookMethod(
                ui, "onCreate", Bundle::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (!isEnabled()) return
                        (param.thisObject as? Activity)?.finish()
                        logHit("AppBrandAdUI.onCreate -> finish() (safety net)")
                    }
                })
            hookCount++
            xlog("hooked AppBrandAdUI.onCreate")
        }.onFailure { xlog("hook AppBrandAdUI fail: ${it.message}") }

        FeatureHookRegistry.reportEffective(
            "MiniProgramSplashAd",
            hookCount > 0,
            "hooks=$hookCount enabled=${isEnabled()}"
        )
    }

    private fun logHit(msg: String) {
        val c = blocked.incrementAndGet()
        if (c <= 3 || c % 50 == 0) xlog("blocked #$c: $msg")
    }

    fun status(): String = "hooks=$hookCount enabled=${isEnabled()} blocked=${blocked.get()}"
}
