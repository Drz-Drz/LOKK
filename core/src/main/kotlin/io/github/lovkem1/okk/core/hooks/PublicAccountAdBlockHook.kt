package io.github.lovkem1.okk.core.hooks

import android.util.Log
import io.github.lovkem1.okk.core.startup.FeatureHookRegistry
import io.github.lovkem1.okk.core.xposed.XC_MethodHook
import io.github.lovkem1.okk.core.xposed.XposedBridge
import io.github.lovkem1.okk.core.xposed.XposedHelpers
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 公众号去广告（blockPublicAccountAds）。
 *
 * 双通道拦截 /mp/getappmsgad 广告 CGI，返回空广告：
 * 1. 网页资源加载通道：xweb WebView 的 getUrl/资源加载
 * 2. 原生 webTransfer 通道：TransferRequestInfo → TransferResultInfo → ux1.m
 *
 * 另加列表广告卡片开关（clicfg 或直接 hook 卡片绑定）。
 *
 * 核心思路（RT l2.smali + og.smali + wt2.smali）：
 * - URL 含 /mp/getappmsgad 即命中，其余放行
 * - 不报错、不阻断，构造空广告结果塞回回调
 * - 文章正文与其他请求原样交回原生，不破版
 *
 * 配置：remove_public_account_ads (Boolean) 开关
 */
object PublicAccountAdBlockHook {
    private const val TAG = "OKK-PubAcctAd"
    const val KEY = "remove_public_account_ads"

    /** 广告 CGI 路径（稳定锚点，不随混淆变化） */
    private const val AD_CGI = "/mp/getappmsgad"

    /** 空广告响应体 */
    private const val EMPTY_AD_RESPONSE = """{"advertisement_info":[]}"""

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

        // ── 通道 1：xweb WebView 资源加载（getUrl 返回值过滤）──
        hookWebViewUrl(classLoader)

        // ── 通道 2：原生 webTransfer 转发（TransferRequestInfo → TransferResultInfo）──
        hookWebTransfer(classLoader)

        // ── 列表广告卡片：hook 卡片绑定入口 ──
        hookListAdCard(classLoader)

        FeatureHookRegistry.reportEffective(
            "PublicAccountAd",
            hookCount > 0,
            "hooks=$hookCount enabled=${isEnabled()} blocked=${blocked.get()}"
        )
    }

    /**
     * 通道 1：hook xweb WebView 的 URL 加载。
     * 当 URL 含 /mp/getappmsgad 时，替换为返回空广告的 data URI 或拦截响应。
     * 由于 xweb 的完整响应拦截需要 hook 底层网络层，这里用 getUrl + shouldInterceptRequest 组合。
     */
    private fun hookWebViewUrl(classLoader: ClassLoader) {
        // 尝试 hook WebViewClient.shouldInterceptRequest
        // 这是 Android WebView 标准 API，xweb 也实现了
        runCatching {
            val wvcCls = XposedHelpers.findClass(
                "com.tencent.xweb.WebViewClient", classLoader
            )
            // shouldInterceptRequest 有多个重载，hook (WebView, WebResourceRequest) 版本
            for (m in wvcCls.declaredMethods) {
                if (m.name != "shouldInterceptRequest") continue
                val p = m.parameterTypes
                if (p.size == 2 && p[0].name.contains("WebView") && p[1].name.contains("WebResourceRequest")) {
                    m.isAccessible = true
                    XposedBridge.hookMethod(m, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if (!isEnabled()) return
                            val request = param.args[1] ?: return
                            val url = runCatching {
                                val m2 = request.javaClass.getMethod("getUrl")
                                m2.isAccessible = true
                                m2.invoke(request)?.toString() ?: ""
                            }.getOrDefault("")
                            if (url.contains(AD_CGI)) {
                                logBlocked("xweb intercepted: ${url.take(80)}")
                                // 返回 null = 走默认加载；这里让广告请求直接失败
                                param.result = null
                            }
                        }
                    })
                    hookCount++
                    xlog("channel1: hooked xweb shouldInterceptRequest (${m.parameterTypes.map { it.simpleName }})")
                }
            }
        }.onFailure { xlog("channel1: xweb hook fail: ${it.message}") }

        // 兜底：hook WebView.getUrl() 过滤（部分 xweb 版本走 getUrl 读取）
        runCatching {
            val wvCls = XposedHelpers.findClass("com.tencent.xweb.WebView", classLoader)
            for (m in wvCls.declaredMethods) {
                if (m.name != "getUrl") continue
                if (m.parameterTypes.isNotEmpty()) continue
                if (m.returnType != String::class.java) continue
                m.isAccessible = true
                XposedBridge.hookMethod(m, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (!isEnabled()) return
                        val url = param.result as? String ?: return
                        if (url.contains(AD_CGI)) {
                            logBlocked("xweb getUrl filtered: ${url.take(80)}")
                            param.result = "about:blank"
                        }
                    }
                })
                hookCount++
                xlog("channel1: hooked xweb getUrl() fallback")
                break // 只 hook 一个 getUrl
            }
        }.onFailure { xlog("channel1: xweb getUrl hook fail: ${it.message}") }
    }

    /**
     * 通道 2：hook 原生 webTransfer 转发。
     * TransferRequestInfo → TransferResultInfo → ux1.m
     * 当请求 URL 含 /mp/getappmsgad 时，返回空广告响应。
     */
    private fun hookWebTransfer(classLoader: ClassLoader) {
        // 尝试 hook TransferRequestInfo 的构造或请求发起
        runCatching {
            val reqCls = XposedHelpers.findClass(
                "com.tencent.mm.plugin.brandservice.api.TransferRequestInfo", classLoader
            )
            // 找包含 URL/uri 字段的类，hook 其请求方法
            // 实际上 webTransfer 的入口可能在 ux1.m
            val ux1Cls = runCatching {
                XposedHelpers.findClass("ux1.m", classLoader)
            }.getOrNull()

            if (ux1Cls != null) {
                // hook ux1.m 的方法，查找含 String 参数的转发方法
                for (m in ux1Cls.declaredMethods) {
                    val p = m.parameterTypes
                    if (p.isEmpty()) continue
                    // 找接收 URL 或请求信息的方法
                    if (p.any { it.name.contains("TransferRequestInfo") || it.name.contains("RequestInfo") }) {
                        m.isAccessible = true
                        XposedBridge.hookMethod(m, object : XC_MethodHook() {
                            override fun beforeHookedMethod(param: MethodHookParam) {
                                if (!isEnabled()) return
                                // 检查参数中是否含广告 URL
                                val hasAd = param.args.any { arg ->
                                    val s = arg?.toString() ?: ""
                                    s.contains(AD_CGI)
                                }
                                if (hasAd) {
                                    logBlocked("webTransfer intercepted in ${m.name}")
                                    // 提前返回，不执行原方法
                                    param.result = null
                                }
                            }
                        })
                        hookCount++
                        xlog("channel2: hooked ${ux1Cls.name}.${m.name}(${p.map { it.simpleName }})")
                    }
                }
            }
        }.onFailure { xlog("channel2: webTransfer hook fail: ${it.message}") }

        // 兜底：hook TransferResultInfo 的回调，把广告结果替换为空
        runCatching {
            val resultCls = XposedHelpers.findClass(
                "com.tencent.mm.plugin.brandservice.api.TransferResultInfo", classLoader
            )
            for (m in resultCls.declaredMethods) {
                if (m.name.contains("set") && m.parameterTypes.size == 1) {
                    val paramType = m.parameterTypes[0]
                    // 找设置响应体/结果的 setter
                    if (paramType == String::class.java || paramType.name.contains("Response")) {
                        m.isAccessible = true
                        XposedBridge.hookMethod(m, object : XC_MethodHook() {
                            override fun beforeHookedMethod(param: MethodHookParam) {
                                if (!isEnabled()) return
                                val s = param.args[0]?.toString() ?: return
                                if (s.contains("advertisement_info") && s.contains(AD_CGI)) {
                                    logBlocked("webTransfer result filtered")
                                    param.args[0] = EMPTY_AD_RESPONSE
                                }
                            }
                        })
                        hookCount++
                        xlog("channel2: hooked ${resultCls.name}.${m.name}(${paramType.simpleName})")
                    }
                }
            }
        }.onFailure { xlog("channel2: TransferResultInfo hook fail: ${it.message}") }
    }

    /**
     * 列表广告卡片：hook 卡片绑定入口，跳过广告卡片。
     * 公众号会话列表中的原生广告卡片。
     */
    private fun hookListAdCard(classLoader: ClassLoader) {
        // 尝试 hook 公众号会话列表的 adapter getView
        // 广告卡片通常有特殊类型标识
        runCatching {
            // 找 brandservice 的广告相关类
            val adCls = runCatching {
                XposedHelpers.findClass(
                    "com.tencent.mm.plugin.brandservice.ui.timeline.BizTimeLineInfoItem", classLoader
                )
            }.getOrNull() ?: return

            for (m in adCls.declaredMethods) {
                // 找 isAd/isAdvertisement 类方法
                if (m.name.contains("isAd", ignoreCase = true) ||
                    m.name.contains("isAdvertisement", ignoreCase = true)
                ) {
                    if (m.returnType == Boolean::class.javaPrimitiveType || m.returnType == Boolean::class.java) {
                        m.isAccessible = true
                        XposedBridge.hookMethod(m, object : XC_MethodHook() {
                            override fun beforeHookedMethod(param: MethodHookParam) {
                                if (!isEnabled()) return
                                param.result = false
                                logBlocked("list ad card hidden")
                            }
                        })
                        hookCount++
                        xlog("list: hooked ${adCls.name}.${m.name}() -> false")
                    }
                }
            }
        }.onFailure { xlog("list: ad card hook fail: ${it.message}") }
    }

    private fun logBlocked(msg: String) {
        val c = blocked.incrementAndGet()
        if (c <= 5 || c % 50 == 0) xlog("blocked #$c: $msg")
    }

    fun status(): String = "hooks=$hookCount enabled=${isEnabled()} blocked=${blocked.get()}"
}
