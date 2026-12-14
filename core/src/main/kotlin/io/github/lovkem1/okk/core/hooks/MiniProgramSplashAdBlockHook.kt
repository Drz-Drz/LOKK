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
 * 用 DexKit 锚点精确定位方法（非类），逐一 hook：
 * 1. 实验开关：锚点 "canShowAppBrandAd, experiment value:%s" → 返回 false
 * 2. 冷启动判定：锚点 "checkCanShowAd, showAd experiment closed" → 返回 false
 * 3. 热启动广告信息：锚点 "checkCanShowAdWhenResume, adInfo is null" → 返回 null
 * 4. JS API 回调：锚点 "showSplashAd, appId:%s, show:%s, errCode:%s" → show=false
 * 5. Activity 兜底：AppBrandAdUI.onCreate/onResume → finish()
 * 6. 硬编码兜底：gd1.d.b() / g7.N2() / gd1.a0.b()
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

        // ── 1. 实验开关（锚点精确定位方法）──
        hookByAnchor(context, classLoader, modulePath, "实验开关",
            "canShowAppBrandAd, experiment value:%s", false)

        // ── 2. 冷启动判定 ──
        hookByAnchor(context, classLoader, modulePath, "冷启动判定",
            "checkCanShowAd, showAd experiment closed", false)

        // ── 3. 热启动广告信息 ──
        hookByAnchor(context, classLoader, modulePath, "热启动广告信息",
            "checkCanShowAdWhenResume, adInfo is null", null)

        // ── 4. JS API 回调 ──
        hookByAnchor(context, classLoader, modulePath, "JS API 回调",
            "showSplashAd, appId:%s, show:%s, errCode:%s", false)

        // ── 5. Activity 兜底 ──
        hookAdActivity(classLoader)

        // ── 6. 硬编码兜底 ──
        hookByClassName(classLoader, "gd1.d", "b", false)
        hookByClassName(classLoader, "com.tencent.mm.plugin.appbrand.g7", "N2", false)
        hookByClassName(classLoader, "gd1.a0", "b", null)

        FeatureHookRegistry.reportEffective(
            "MiniProgramSplashAd",
            hookCount > 0,
            "hooks=$hookCount enabled=${isEnabled()} blocked=${blocked.get()}"
        )
        xlog("install done: $hookCount hooks")
    }

    /**
     * 用 DexKit 锚点精确定位方法并 hook。
     * findMethodByStrings 找到的是包含该字符串的方法本身。
     */
    private fun hookByAnchor(
        context: android.content.Context, cl: ClassLoader, mp: String?,
        label: String, anchor: String, forcedResult: Any?
    ) {
        runCatching {
            val method = DexKitSupport.findMethodByStrings(context, cl, mp, anchor)
            if (method == null) {
                xlog("[$label] method not found by anchor: ${anchor.take(40)}")
                return
            }
            xlog("[$label] found: ${method.declaringClass.name}.${method.name}(${method.parameterTypes.map { it.simpleName }})${method.returnType.simpleName}")
            method.isAccessible = true
            XposedBridge.hookMethod(method, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!isEnabled()) return
                    if (forcedResult != null || method.returnType != Void.TYPE) {
                        param.result = forcedResult
                    }
                    logBlocked("[$label] ${method.name} -> $forcedResult")
                }
            })
            hookCount++
            xlog("[$label] hooked OK")
        }.onFailure { xlog("[$label] hook fail: ${it.message}") }
    }

    /** 硬编码兜底：按类名+方法名 hook */
    private fun hookByClassName(cl: ClassLoader, className: String, methodName: String, forcedResult: Any?) {
        runCatching {
            val clazz = XposedHelpers.findClass(className, cl)
            for (m in clazz.declaredMethods) {
                if (m.name != methodName) continue
                // 匹配无参或单参方法
                if (m.parameterTypes.isEmpty() || m.parameterTypes.size == 1) {
                    m.isAccessible = true
                    XposedBridge.hookMethod(m, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if (!isEnabled()) return
                            if (forcedResult != null || m.returnType != Void.TYPE) {
                                param.result = forcedResult
                            }
                            logBlocked("[fallback] ${className}.${methodName} -> $forcedResult")
                        }
                    })
                    hookCount++
                    xlog("[fallback] hooked ${clazz.name}.${m.name}(${m.parameterTypes.map { it.simpleName }})")
                }
            }
        }.onFailure { xlog("[fallback] ${className}.${methodName} fail: ${it.message}") }
    }

    /** Activity 兜底 */
    private fun hookAdActivity(cl: ClassLoader) {
        for (method in listOf("onCreate", "onResume", "onStart", "onPostCreate")) {
            runCatching {
                val ui = XposedHelpers.findClass(
                    "com.tencent.mm.plugin.appbrand.ad.ui.AppBrandAdUI", cl
                )
                val params = if (method == "onCreate") arrayOf(Bundle::class.java) else emptyArray()
                XposedHelpers.findAndHookMethod(
                    ui, method, *params,
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            if (!isEnabled()) return
                            (param.thisObject as? Activity)?.let {
                                if (!it.isFinishing) it.finish()
                            }
                            logBlocked("[Activity] AppBrandAdUI.$method -> finish()")
                        }
                    })
                hookCount++
                xlog("[Activity] hooked AppBrandAdUI.$method")
            }.onFailure { xlog("[Activity] AppBrandAdUI.$method fail: ${it.message}") }
        }
    }

    private fun logBlocked(msg: String) {
        val c = blocked.incrementAndGet()
        if (c <= 5 || c % 50 == 0) xlog("blocked #$c: $msg")
    }

    fun status(): String = "hooks=$hookCount enabled=${isEnabled()} blocked=${blocked.get()}"
}
