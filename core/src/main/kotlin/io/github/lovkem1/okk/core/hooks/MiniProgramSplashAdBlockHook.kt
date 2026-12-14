package io.github.lovkem1.okk.core.hooks

import android.content.Context
import io.github.lovkem1.okk.core.startup.FeatureHookRegistry
import io.github.lovkem1.okk.core.xposed.XC_MethodHook
import io.github.lovkem1.okk.core.xposed.XposedBridge
import io.github.lovkem1.okk.core.xposed.XposedHelpers
import java.lang.reflect.Modifier
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 小程序开屏广告去除（RT 原理重写）。
 *
 * 不碰广告 View，也不请求/渲染广告：在微信自己的 clicfg 读取路径上把
 * `clicfg_appbrand_ad_hot_start` 压成关闭，广告从源头不发生。
 *
 * 双 hook：
 * 1. `gd1.d.b()` 静态 boolean 广告开关读取器 → false
 * 2. `rc2.d.Ij(pa2.b0, int)` 通用 int getter → 目标键返回 0，其他键原样放行
 *
 * 只在小程序进程（:appbrand0..4）安装；契约校验失败时整体撤退。
 */
object MiniProgramSplashAdBlockHook {
    private const val TAG = "OKK-MPSplashAd"
    const val KEY_ENABLED = "remove_miniprogram_splash_ad"
    private const val KEY_NAME = "clicfg_appbrand_ad_hot_start"

    private val installed = AtomicBoolean(false)

    fun isEnabled(): Boolean =
        runCatching { PublicConfigStore.getBoolean(KEY_ENABLED, false) }.getOrDefault(false)

    fun install(context: Context, classLoader: ClassLoader, modulePath: String? = null) {
        if (!installed.compareAndSet(false, true)) return

        val unhooks = mutableListOf<XC_MethodHook.Unhook>()
        try {
            val enumCls = XposedHelpers.findClass("pa2.c0", classLoader)
            val keyField = enumCls.getDeclaredField("ql").also { it.isAccessible = true }
            val hotKey = keyField.get(null)
                ?: throw NoSuchFieldException("pa2.c0.ql is null")

            val name = runCatching {
                hotKey.javaClass.getMethod("name").invoke(hotKey) as? String
            }.getOrNull()
            if (name != KEY_NAME) {
                throw IllegalStateException("enum name mismatch: $name")
            }

            val boolCls = XposedHelpers.findClass("gd1.d", classLoader)
            val boolReader = boolCls.getDeclaredMethod("b").also { it.isAccessible = true }
            if (!Modifier.isStatic(boolReader.modifiers) ||
                boolReader.returnType != java.lang.Boolean.TYPE
            ) {
                throw IllegalStateException("boolean reader signature mismatch")
            }

            val keyParam = XposedHelpers.findClass("pa2.b0", classLoader)
            val cfgCls = XposedHelpers.findClass("rc2.d", classLoader)
            val intGetter = cfgCls.getDeclaredMethod("Ij", keyParam, Integer.TYPE)
                .also { it.isAccessible = true }
            if (Modifier.isStatic(intGetter.modifiers) ||
                intGetter.returnType != java.lang.Integer.TYPE ||
                !intGetter.parameterTypes[0].isAssignableFrom(enumCls)
            ) {
                throw IllegalStateException("int getter signature mismatch")
            }

            unhooks += XposedBridge.hookMethod(boolReader, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (isEnabled()) param.result = false
                }
            })

            unhooks += XposedBridge.hookMethod(intGetter, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!isEnabled()) return
                    if (param.args.getOrNull(0) === hotKey) param.result = 0
                }
            })

            FeatureHookRegistry.reportEffective(
                "MiniProgramSplashAd",
                true,
                "clicfg=$KEY_NAME enum=pa2.c0.ql staticBool=gd1.d.b intGetter=rc2.d.Ij"
            )
            xlog("installed: bool reader + int getter, enabled=${isEnabled()}")
        } catch (t: Throwable) {
            unhooks.forEach { runCatching { it.unhook() } }
            FeatureHookRegistry.reportEffective(
                "MiniProgramSplashAd",
                false,
                "契约不匹配: ${t.javaClass.simpleName}: ${t.message}"
            )
            xlog("小程序开屏广告开关契约不匹配: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun xlog(msg: String) {
        ModuleLog.d("$TAG: $msg")
    }
}
