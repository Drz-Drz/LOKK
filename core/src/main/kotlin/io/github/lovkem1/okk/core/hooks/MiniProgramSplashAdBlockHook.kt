package io.github.lovkem1.okk.core.hooks

import android.app.Activity
import android.os.Bundle
import android.util.Log
import io.github.lovkem1.okk.core.compat.DexKitSupport
import io.github.lovkem1.okk.core.startup.FeatureHookRegistry
import io.github.lovkem1.okk.core.xposed.XC_MethodHook
import io.github.lovkem1.okk.core.xposed.XposedBridge
import io.github.lovkem1.okk.core.xposed.XposedHelpers
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 小程序去开屏广告（参考 WeKit RemoveSplashAds 实现）。
 *
 * 5 层 DexKit 锚点 hook + Activity 兜底：
 * 1. isAdContact → false（广告联系人判定）
 * 2. checkCanShowAd → false（冷启动展示判定）
 * 3. AdDataCallback → null（阻止广告数据写入 worker）
 * 4. SendShouldShowAd displayMode=2 → null（热启动/切回前台）
 * 5. ShowSplashAd → 改 JSONObject show=false（让原方法走 closeSplashAdImmediately）
 * 6. AppBrandAdUI.onCreate → finish() + result=null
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

        // ── 1. 广告联系人判定 ──
        hookByAnchor(context, classLoader, modulePath,
            "广告联系人", listOf(
                "MicroMsg.AppBrandAdUtils[AppBrandSplashAd]",
                "isAdContact, appId:%s, canShowAd:%s"
            )) { param ->
                param.result = false
            }

        // ── 2. 冷启动展示判定 ──
        hookByAnchor(context, classLoader, modulePath,
            "冷启动判定", listOf(
                "MicroMsg.AppBrandAdUtils[AppBrandSplashAd]",
                "checkCanShowAd, show ad (splash ad debug mode open)"
            )) { param ->
                param.result = false
            }

        // ── 3. 广告数据回调兜底（阻止广告数据写入 worker）──
        hookByAnchor(context, classLoader, modulePath,
            "广告数据回调", listOf(
                "MicroMsg.AppBrand.JsApiAdOperateWXData[AppBrandSplashAd]",
                "cgi callback, callbackId:%s, service not running or preloaded"
            )) { param ->
                param.result = null
            }

        // ── 4. 热启动/切回前台广告展示 ──
        hookByAnchor(context, classLoader, modulePath,
            "热启动展示", listOf(
                "MicroMsg.AppBrandSplashAdLogic[AppBrandSplashAd]",
                "sendShouldShowAdWhenLaunchIfNeed, can not show ad, reason: %d, appId:%s",
                "sendShouldShowAdIfNeed, displayMode:%s  appId:%s, may show ad, preloadedService:%s"
            )) { param ->
                if (param.args.getOrNull(0) as? Int == 2) {
                    param.result = null
                }
            }

        // ── 5. 最终展示回调（改 JSONObject show=false，让原方法走 closeSplashAdImmediately）──
        hookByAnchor(context, classLoader, modulePath,
            "展示回调", listOf(
                "MicroMsg.AppBrand.JsApiShowSplashAd[AppBrandSplashAd]",
                "showSplashAd, show splash ad"
            )) { param ->
                (param.args.getOrNull(1) as? JSONObject)?.put("show", false)
            }

        // ── 6. Activity 兜底 ──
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
     * 使用 findMethodsByStrings（返回多个候选），按声明类/方法名过滤。
     */
    private fun hookByAnchor(
        context: android.content.Context,
        classLoader: ClassLoader,
        modulePath: String?,
        label: String,
        anchors: List<String>,
        action: (XC_MethodHook.MethodHookParam) -> Unit
    ) {
        runCatching {
            val methods = DexKitSupport.findMethodsByStrings(
                context, classLoader, modulePath, *anchors.toTypedArray()
            )
            if (methods.isEmpty()) {
                xlog("[$label] NOT FOUND: ${anchors.joinToString(" | ")}")
                return
            }

            var hooked = 0
            for (method in methods) {
                // 安全检查：跳过 void 和 primitive 返回类型（除了 boolean/int/void）
                val ret = method.returnType
                val isSafe = ret == Void.TYPE ||
                    ret == Boolean::class.javaPrimitiveType ||
                    ret == Boolean::class.java ||
                    ret == Integer::class.javaPrimitiveType ||
                    ret == Integer::class.java ||
                    !ret.isPrimitive

                if (!isSafe) {
                    xlog("[$label] SKIP ${method.name}(): return type ${ret.simpleName} not safe")
                    continue
                }

                method.isAccessible = true
                XposedBridge.hookMethod(method, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!isEnabled()) return
                        action(param)
                        val c = blockedCount.incrementAndGet()
                        if (c <= 5 || c % 50 == 0) xlog("blocked #$c: ${method.name}()")
                    }
                })
                hooked++
                xlog("[$label] HOOKED ${method.declaringClass.name}.${method.name}() → ${ret.simpleName}")
            }
            hookCount.addAndGet(hooked)
        }.onFailure {
            xlog("[$label] FAIL: ${it.javaClass.simpleName}: ${it.message}")
        }
    }

    /**
     * Activity 兜底：广告界面被拉起时立即 finish。
     */
    private fun hookAdActivity(classLoader: ClassLoader) {
        runCatching {
            val ui = XposedHelpers.findClass(
                "com.tencent.mm.plugin.appbrand.ad.ui.AppBrandAdUI", classLoader
            )
            XposedHelpers.findAndHookMethod(
                ui, "onCreate", Bundle::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!isEnabled()) return
                        val act = param.thisObject as? Activity ?: return
                        if (!act.isFinishing && !act.isDestroyed) {
                            act.finish()
                            blockedCount.incrementAndGet()
                            xlog("[Activity] AppBrandAdUI.onCreate → finish()")
                        }
                        param.result = null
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
