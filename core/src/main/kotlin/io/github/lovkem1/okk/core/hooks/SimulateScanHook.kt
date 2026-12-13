package io.github.lovkem1.okk.core.hooks

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import io.github.lovkem1.okk.core.startup.FeatureHookRegistry
import io.github.lovkem1.okk.core.xposed.XC_MethodHook
import io.github.lovkem1.okk.core.xposed.XposedBridge
import io.github.lovkem1.okk.core.xposed.XposedHelpers
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 模拟相机扫码：进入扫一扫后，把预设二维码内容伪装成摄像头解码结果，
 * 注入微信原生扫码成功回调（q26.b.b），让微信自己走完整的「扫到码 → 处理结果 → 跳转」流程。
 *
 * 链路（微信 8.0.80 逆向）：
 *   BaseScanUI.onResume → ScanUIRectView(字段 f) → 字段 j2(类型 q26.b)
 *   → q26.b.b(long, List, List, List, Bundle)
 *   → BaseScanUI.F7(WxQBarResult, boolean, ScanIdentifyReportInfo) → 跳转
 *
 * 配置：
 * - simulate_scan_enabled   (Boolean) 开关
 * - simulate_scan_content   (String)  二维码内容（URL / weixin.qq.com/r/xxx / wxp://xxx）
 * - simulate_scan_delay_ms  (Int)     注入延迟毫秒（默认 800）
 */
object SimulateScanHook {
    private const val TAG = "OKK-SimulateScan"
    const val KEY_ENABLED = "simulate_scan_enabled"
    const val KEY_CONTENT = "simulate_scan_content"
    const val KEY_DELAY = "simulate_scan_delay_ms"

    private val installed = AtomicBoolean(false)
    private val hookCount = java.util.concurrent.atomic.AtomicInteger(0)

    /** 已注入过的 Activity（WeakHashMap 防泄漏，退出重进会重新触发） */
    private val injected: MutableSet<Any> = Collections.newSetFromMap(WeakHashMap())

    private fun xlog(msg: String) {
        Log.i(TAG, msg)
        runCatching { ModuleLog.i(msg) }
    }

    fun isEnabled(): Boolean =
        runCatching { PublicConfigStore.getBoolean(KEY_ENABLED, false) }.getOrDefault(false)

    private fun content(): String =
        runCatching { PublicConfigStore.getString(KEY_CONTENT, "") }.getOrDefault("").trim()

    private fun delayMs(): Long =
        runCatching { PublicConfigStore.getInt(KEY_DELAY, 800) }.getOrDefault(800).coerceAtLeast(0).toLong()

    fun install(classLoader: ClassLoader) {
        if (!installed.compareAndSet(false, true)) return
        if (!isEnabled()) xlog("install: switch off, hook armed but idle")

        // hook BaseScanUI.onResume —— 进入扫一扫时触发注入
        val scanUiCls = runCatching {
            XposedHelpers.findClass("com.tencent.mm.plugin.scanner.ui.BaseScanUI", classLoader)
        }.getOrNull()
        if (scanUiCls == null) {
            xlog("BaseScanUI not found, scan simulate unavailable")
            FeatureHookRegistry.reportEffective("SimulateScan", false, "BaseScanUI not found")
            return
        }

        runCatching {
            XposedHelpers.findAndHookMethod(scanUiCls, "onResume",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (!isEnabled()) return
                        val act = param.thisObject ?: return
                        synchronized(injected) {
                            if (act in injected) return
                            injected.add(act)
                        }
                        val content = content()
                        if (content.isEmpty()) return
                        val delay = delayMs()
                        Handler(Looper.getMainLooper()).postDelayed({
                            runCatching { inject(act, classLoader, content) }
                                .onFailure { xlog("inject fail: ${it.javaClass.simpleName}: ${it.message}") }
                        }, delay)
                    }
                })
            hookCount.set(1)
            xlog("hooked BaseScanUI.onResume")
        }.onFailure {
            xlog("hook onResume fail: ${it.message}")
        }

        FeatureHookRegistry.reportEffective(
            "SimulateScan",
            hookCount.get() > 0,
            "hooks=${hookCount.get()} enabled=${isEnabled()} content='${content().take(40)}'"
        )
    }

    /**
     * 注入一次模拟扫码结果：
     * 1. 取 ScanUIRectView（BaseScanUI 字段 f）
     * 2. 找类型为 q26.b 的回调字段（抗版本漂移，按字段类型名匹配）
     * 3. 构造 WxQBarResult(type=1, codeName="QR_CODE", content=..., raw=..., charset="UTF-8", version=0)
     * 4. 调 q26.b.b(long, List, List, List, Bundle) —— args[2] 是 WxQBarResult 列表
     */
    private fun inject(activity: Any, cl: ClassLoader, content: String) {
        // 1. ScanUIRectView
        val view = XposedHelpers.getObjectField(activity, "f") ?: run {
            xlog("ScanUIRectView field 'f' is null")
            return
        }

        // 2. 按字段类型名找 q26.b 回调（比写死字段名 j2 抗版本漂移）
        val cbField = view.javaClass.declaredFields.firstOrNull {
            it.type.name == "q26.b"
        } ?: run {
            xlog("callback field of type q26.b not found in ${view.javaClass.name}")
            return
        }
        cbField.isAccessible = true
        val cb = cbField.get(view) ?: run {
            xlog("callback field value is null")
            return
        }

        // 3. 构造 WxQBarResult
        val qbarCls = XposedHelpers.findClass("com.tencent.qbar.WxQBarResult", cl)
        val ctor = qbarCls.getConstructor(
            Int::class.javaPrimitiveType, String::class.java, String::class.java,
            ByteArray::class.java, String::class.java, Int::class.javaPrimitiveType
        )
        val rawBytes = content.toByteArray(Charsets.UTF_8)
        val result = ctor.newInstance(
            1, "QR_CODE", content,
            rawBytes, "UTF-8", 0
        )
        // m 字段：0 = 正常
        runCatching { XposedHelpers.setObjectField(result, "m", 0) }

        // 4. 调 q26.b.b(long, List, List, List, Bundle) —— args[2] = WxQBarResult 列表
        val bMethod = cb.javaClass.getMethod(
            "b",
            java.lang.Long.TYPE, List::class.java, List::class.java,
            List::class.java, Bundle::class.java
        )
        bMethod.invoke(
            cb,
            System.nanoTime(),
            emptyList<Any>(),
            listOf(result),
            emptyList<Any>(),
            Bundle()
        )
        xlog("injected scan result len=${content.length} content='${content.take(60)}'")
    }

    fun status(): String =
        "hooks=${hookCount.get()} enabled=${isEnabled()} content='${content().take(40)}' delay=${delayMs()}ms"
}
