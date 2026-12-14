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
 * 用 DexKit 字符串锚点动态定位，不依赖硬编码混淆类名。
 *
 * 三层防御：
 * 1. 实验总开关 `gd1.d.b()` → false（锚点: canShowAppBrandAd）
 * 2. 冷启动判定 `g7.N2()` → false（锚点: checkCanShowAd, showAd experiment closed）
 * 3. Activity 兜底 `AppBrandAdUI.onCreate` → finish
 *
 * 只在小程序进程（:appbrand0..4）安装；每层独立，失败不阻断其他层。
 */
object MiniProgramSplashAdBlockHook {
    private const val TAG = "OKK-MPSplashAd"
    const val KEY_ENABLED = "remove_miniprogram_splash_ad"

    private val installed = AtomicBoolean(false)
    private val hookCount = AtomicInteger(0)
    private val blockedCount = AtomicInteger(0)

    private fun xlog(msg: String) {
        Log.i(TAG, msg)
        runCatching { ModuleLog.i("[$TAG] $msg") }
    }

    fun isEnabled(): Boolean =
        runCatching { PublicConfigStore.getBoolean(KEY_ENABLED, false) }.getOrDefault(false)

    fun install(context: android.content.Context, classLoader: ClassLoader, modulePath: String? = null) {
        if (!installed.compareAndSet(false, true)) return
        xlog("install begin enabled=${isEnabled()}")

        // ── 第 1 层：实验总开关 ──
        hookByAnchor(context, classLoader, modulePath,
            "实验总开关",
            "canShowAppBrandAd, experiment value:%s")

        // ── 第 2 层：冷启动判定（覆盖 Debug 强制展示分支）──
        hookByAnchor(context, classLoader, modulePath,
            "冷启动判定",
            "checkCanShowAd, showAd experiment closed")

        // ── 第 3 层：Activity 兜底（类名稳定）──
        hookAdActivity(classLoader)

        val effective = hookCount.get() > 0
        FeatureHookRegistry.reportEffective(
            "MiniProgramSplashAd",
            effective,
            "hooks=${hookCount.get()} blocked=${blockedCount.get()} enabled=${isEnabled()}"
        )
        xlog("install done: ${hookCount.get()} hooks, effective=$effective")
    }

    /**
     * 按字符串锚点定位方法并 hook。
     * 只 hook boolean 返回类型的方法 → param.result = false。
     * void/primitive 其他类型跳过（设 result 会崩）。
     */
    private fun hookByAnchor(
        context: android.content.Context,
        classLoader: ClassLoader,
        modulePath: String?,
        label: String,
        anchor: String
    ) {
        runCatching {
            val method = DexKitSupport.findMethodByStrings(context, classLoader, modulePath, anchor)
            if (method == null) {
                xlog("[$label] NOT FOUND: $anchor")
                return
            }
            xlog("[$label] found: ${method.declaringClass.name}.${method.name}() → ${method.returnType.simpleName}")

            // 安全检查：只 hook boolean 返回类型
            if (method.returnType != Boolean::class.javaPrimitiveType &&
                method.returnType != Boolean::class.java
            ) {
                xlog("[$label] SKIP: return type ${method.returnType.simpleName} not boolean")
                return
            }

            method.isAccessible = true
            XposedBridge.hookMethod(method, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!isEnabled()) return
                    param.result = false
                    val c = blockedCount.incrementAndGet()
                    if (c <= 5 || c % 50 == 0) xlog("blocked #$c: ${method.name}()")
                }
            })
            hookCount.incrementAndGet()
            xlog("[$label] HOOKED OK")
        }.onFailure {
            xlog("[$label] FAIL: ${it.javaClass.simpleName}: ${it.message}")
        }
    }

    /**
     * Activity 兜底：广告界面被拉起时立即 finish。
     * 类名 `AppBrandAdUI` 不混淆，稳定可用。
     */
    private fun hookAdActivity(classLoader: ClassLoader) {
        runCatching {
            val ui = XposedHelpers.findClass(
                "com.tencent.mm.plugin.appbrand.ad.ui.AppBrandAdUI", classLoader
            )
            XposedHelpers.findAndHookMethod(
                ui, "onCreate", Bundle::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (!isEnabled()) return
                        val act = param.thisObject as? Activity ?: return
                        if (!act.isFinishing && !act.isDestroyed) {
                            act.finish()
                            blockedCount.incrementAndGet()
                            xlog("[Activity] AppBrandAdUI.onCreate → finish()")
                        }
                    }
                }
            )
            hookCount.incrementAndGet()
            xlog("[Activity] HOOKED AppBrandAdUI.onCreate")
        }.onFailure {
            xlog("[Activity] FAIL: ${it.javaClass.simpleName}: ${it.message}")
        }
    }

    fun status(): String =
        "hooks=${hookCount.get()} blocked=${blockedCount.get()} enabled=${isEnabled()}"
}
