package io.github.lovkem1.okk.core.hooks

import android.app.Activity
import android.os.Bundle
import android.util.Log
import io.github.lovkem1.okk.core.compat.DexKitSupport
import io.github.lovkem1.okk.core.startup.FeatureHookRegistry
import io.github.lovkem1.okk.core.xposed.XC_MethodHook
import io.github.lovkem1.okk.core.xposed.XposedBridge
import io.github.lovkem1.okk.core.xposed.XposedHelpers
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 小程序去开屏广告（AppBrandSplashAd / 封面广告）。
 *
 * 安全原则：只 hook 返回类型兼容的方法，绝不给 void/primitive 方法设 result。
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

        // ── 1. 实验开关：锚点 → hook boolean 返回方法 → false ──
        hookAnchor(context, classLoader, modulePath, "实验开关",
            "canShowAppBrandAd, experiment value:%s")

        // ── 2. 冷启动判定 ──
        hookAnchor(context, classLoader, modulePath, "冷启动判定",
            "checkCanShowAd, showAd experiment closed")

        // ── 3. 热启动广告信息 ──
        hookAnchor(context, classLoader, modulePath, "热启动广告信息",
            "checkCanShowAdWhenResume, adInfo is null")

        // ── 4. Activity 兜底（类名稳定）──
        hookAdActivity(classLoader)

        FeatureHookRegistry.reportEffective(
            "MiniProgramSplashAd",
            hookCount > 0,
            "hooks=$hookCount enabled=${isEnabled()} blocked=${blocked.get()}"
        )
        xlog("install done: $hookCount hooks")
    }

    /**
     * 用 DexKit 锚点定位方法，按返回类型安全 hook：
     * - boolean → param.result = false
     * - 对象类型 → param.result = null
     * - void / primitive → 跳过（设 result 会崩）
     */
    private fun hookAnchor(
        context: android.content.Context, cl: ClassLoader, mp: String?,
        label: String, anchor: String
    ) {
        runCatching {
            val method = DexKitSupport.findMethodByStrings(context, cl, mp, anchor)
            if (method == null) {
                xlog("[$label] method not found: ${anchor.take(40)}")
                return
            }
            xlog("[$label] found: ${method.declaringClass.name}.${method.name}()${method.returnType.simpleName}")

            // 安全检查：只 hook boolean 或对象返回类型
            val ret = method.returnType
            val canHook = ret == Boolean::class.javaPrimitiveType ||
                ret == Boolean::class.java ||
                (!ret.isPrimitive && ret != Void.TYPE)

            if (!canHook) {
                xlog("[$label] SKIP: return type ${ret.simpleName} not safe to override")
                return
            }

            val forcedResult: Any? = if (ret == Boolean::class.javaPrimitiveType || ret == Boolean::class.java) false else null

            method.isAccessible = true
            XposedBridge.hookMethod(method, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!isEnabled()) return
                    param.result = forcedResult
                    logBlocked("[$label] ${method.name}() -> $forcedResult")
                }
            })
            hookCount++
            xlog("[$label] hooked OK")
        }.onFailure { xlog("[$label] fail: ${it.message}") }
    }

    /** Activity 兜底：只 hook onCreate，安全 finish */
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
                        val act = param.thisObject as? Activity ?: return
                        if (!act.isFinishing && !act.isDestroyed) {
                            act.finish()
                            logBlocked("[Activity] AppBrandAdUI.onCreate -> finish()")
                        }
                    }
                })
            hookCount++
            xlog("[Activity] hooked AppBrandAdUI.onCreate")
        }.onFailure { xlog("[Activity] hook fail: ${it.message}") }
    }

    private fun logBlocked(msg: String) {
        val c = blocked.incrementAndGet()
        if (c <= 5 || c % 50 == 0) xlog("blocked #$c: $msg")
    }

    fun status(): String = "hooks=$hookCount enabled=${isEnabled()} blocked=${blocked.get()}"
}
