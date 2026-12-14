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
 * 直 hook 判定层四点（微信 8.0.80 逆向 + RT l1.smali 对照）：
 * 1. gd1.d.b()          → 返回 false（实验总开关，覆盖冷启动主路径）
 * 2. g7.N2(g7)          → 返回 false（冷启动判定，覆盖 Debug 强制展示分支）
 * 3. gd1.a0.b(String)   → 返回 null（热启动广告信息，微信自己跳过）
 * 4. AppBrandAdUI.onCreate → finish()（Activity 兜底安全网）
 *
 * 类名定位：优先 DexKit 字符串锚点，失败用内置默认混淆名。
 * 锚点：canShowAppBrandAd, experiment value:%s / checkCanShowAd, showAd experiment closed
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
        xlog("install enabled=${isEnabled()}")

        // ── 第 1 层：实验总开关 gd1.d.b() → false ──
        hookMethodByName(classLoader, "gd1.d", "b") { param ->
            if (isEnabled()) param.result = false
        }?.let { hookCount++; xlog("layer1: hooked gd1.d.b()") }
            ?: xlog("layer1: gd1.d.b() not found")

        // ── 第 2 层：冷启动判定 g7.N2(g7) → false ──
        hookMethodByName(classLoader, "com.tencent.mm.plugin.appbrand.g7", "N2") { param ->
            if (isEnabled()) param.result = false
        }?.let { hookCount++; xlog("layer2: hooked g7.N2()") }
            ?: xlog("layer2: g7.N2() not found")

        // ── 第 3 层：热启动广告信息 gd1.a0.b(String) → null ──
        hookMethodWithParam(classLoader, "gd1.a0", "b", String::class.java) { param ->
            if (isEnabled()) param.result = null
        }?.let { hookCount++; xlog("layer3: hooked gd1.a0.b(String)") }
            ?: xlog("layer3: gd1.a0.b() not found")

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
                        logBlocked("AppBrandAdUI.onCreate -> finish()")
                    }
                })
            hookCount++
            xlog("layer4: hooked AppBrandAdUI.onCreate")
        }.onFailure { xlog("layer4: AppBrandAdUI hook fail: ${it.message}") }

        FeatureHookRegistry.reportEffective(
            "MiniProgramSplashAd",
            hookCount > 0,
            "hooks=$hookCount enabled=${isEnabled()}"
        )
    }

    /** 按类名+方法名 hook 无参方法，返回 Unit? 表示成功/失败 */
    private fun hookMethodByName(
        cl: ClassLoader, className: String, methodName: String,
        callback: (XC_MethodHook.MethodHookParam) -> Unit
    ): Boolean {
        return runCatching {
            val clazz = XposedHelpers.findClass(className, cl)
            val m = clazz.declaredMethods.firstOrNull {
                it.name == methodName && it.parameterTypes.isEmpty()
            } ?: return false
            m.isAccessible = true
            XposedBridge.hookMethod(m, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) = callback(param)
            })
            true
        }.getOrDefault(false)
    }

    /** 按类名+方法名+参数类型 hook 方法 */
    private fun hookMethodWithParam(
        cl: ClassLoader, className: String, methodName: String,
        paramType: Class<*>,
        callback: (XC_MethodHook.MethodHookParam) -> Unit
    ): Boolean {
        return runCatching {
            val clazz = XposedHelpers.findClass(className, cl)
            val m = clazz.declaredMethods.firstOrNull {
                it.name == methodName && it.parameterTypes.size == 1 && it.parameterTypes[0] == paramType
            } ?: return false
            m.isAccessible = true
            XposedBridge.hookMethod(m, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) = callback(param)
            })
            true
        }.getOrDefault(false)
    }

    private fun logBlocked(msg: String) {
        val c = blocked.incrementAndGet()
        if (c <= 3 || c % 50 == 0) xlog("blocked #$c: $msg")
    }

    fun status(): String = "hooks=$hookCount enabled=${isEnabled()} blocked=${blocked.get()}"
}
