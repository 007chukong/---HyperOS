package io.github.hyperisland.quickreply

import android.os.Handler
import android.os.Looper
import android.view.View
import io.github.hyperisland.xposed.diagnostics.profiledHook
import io.github.hyperisland.xposed.utils.ClassLoaderAttemptGate
import io.github.hyperisland.xposed.utils.HookUtils
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Method

/**
 * 超级岛展开卡片（EXPAND 稳定态）的「回复」按钮注入点。
 *
 * <p>超级岛是独立的窗口视图（插件加载的 `DynamicIslandContentView` / `expanded_view`），
 * 与 `QuickReplyHook` 所 hook 的普通通知行 `ExpandableNotificationRow` 是两套体系。
 * 所以这里单独按「展开状态」把 [IslandReply] 挂上去：
 *
 * - `updateDarkLightMode(state, ...)` 状态切换后：`Expanded` → 挂按钮；其它状态 → 撤掉按钮。
 * - `updateExpandedView(...)` 展开内容更新后：若当前仍是 `Expanded`，重新评估一次。
 *
 * 全部判定都在 [IslandReply] 里做（总开关 / 逐应用白名单 / 硬性排除 / 锁屏 / 媒体岛 / 归属校验），
 * 这里只负责挑对时机与挑对 View。绝不注入任何第三方 APP 进程。
 */
object IslandReplyHook {
    private const val TAG = "HyperIsland[IslandReply]"
    private const val BASE = "miui.systemui.dynamicisland.window.content.DynamicIslandBaseContentView"
    private const val CONTENT = "miui.systemui.dynamicisland.window.content.DynamicIslandContentView"

    private val main = Handler(Looper.getMainLooper())
    private val gate = ClassLoaderAttemptGate()
    private val installed = java.util.Collections.synchronizedSet(
        java.util.Collections.newSetFromMap(java.util.WeakHashMap<Class<*>, Boolean>()),
    )

    fun install(module: XposedModule, classLoader: ClassLoader) {
        if (!HookUtils.isIslandLoaderReady(classLoader)) return
        if (!gate.enter(classLoader)) return
        runCatching {
            val content = Class.forName(CONTENT, false, classLoader)
            if (!installed.add(content)) return
            val base = runCatching { Class.forName(BASE, false, classLoader) }.getOrNull() ?: content
            val stateOf = findNoArg(content, "getState")
            val expandedOf = findNoArg(content, "getExpandedView")
            val dataOf = findNoArg(content, "getCurrentIslandData")
            if (stateOf == null || expandedOf == null || dataOf == null) return

            // 1) 状态切换：Expanded → 挂，其它 → 撤。
            val stateMethods = base.declaredMethods.filter {
                it.name == "updateDarkLightMode" && it.parameterCount == 4
            }
            stateMethods.forEach { method ->
                module.profiledHook(TAG, method)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        val result = chain.proceed()
                        runCatching {
                            val owner = chain.thisObject as? View ?: return@runCatching
                            // 只处理真实 ContentView（稳定态宿主）；fake 动画层是过渡用的，不挂按钮。
                            if (!content.isInstance(owner)) return@runCatching
                            val state = chain.args.getOrNull(0)
                            val name = state?.javaClass?.simpleName
                            val slot = expandedOf.invoke(owner) as? View
                            if (slot == null) return@runCatching
                            if (name == "Expanded") {
                                val data = dataOf.invoke(owner)
                                main.post { runCatching { IslandReply.schedule(slot, data) } }
                            } else {
                                main.post { runCatching { IslandReply.clear(slot) } }
                            }
                        }
                        result
                    }
            }

            // 2) 展开内容刷新：仍处于 Expanded 时补挂（新消息 / 复用 View 不会重走状态切换）。
            val updates = content.declaredMethods.filter { it.name == "updateExpandedView" }
            updates.forEach { method ->
                module.profiledHook(TAG, method)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        val result = chain.proceed()
                        runCatching {
                            val owner = chain.thisObject as? View ?: return@runCatching
                            if (!content.isInstance(owner)) return@runCatching
                            val name = (stateOf.invoke(owner) as Any?)?.javaClass?.simpleName
                            val slot = expandedOf.invoke(owner) as? View
                            if (slot == null) return@runCatching
                            if (name == "Expanded") {
                                val data = chain.args.firstOrNull() ?: dataOf.invoke(owner)
                                main.post { runCatching { IslandReply.schedule(slot, data) } }
                            } else {
                                main.post { runCatching { IslandReply.clear(slot) } }
                            }
                        }
                        result
                    }
            }
        }.onFailure {
            // 失败时释放占位，换 ClassLoader 时再试；这里再抛异常就没人接了。
            runCatching { installed.remove(Class.forName(CONTENT, false, classLoader)) }
        }
    }

    /**
     * 轻回总开关或超级岛（应用 / 渠道）开关变化后重新评估：
     * 关掉 → 把超级岛上残留的按钮一并撤掉；仍开着 → 按最新开关重算一次互斥形态。
     */
    fun onPolicyChanged(enabled: Boolean) {
        if (!enabled) {
            main.post { runCatching { IslandReply.clearAll() } }
            return
        }
        main.post { runCatching { IslandReply.refreshAll() } }
    }

    private fun findNoArg(type: Class<*>, name: String): Method? =
        runCatching { type.getMethod(name) }.getOrNull()
            ?: runCatching { type.getDeclaredMethod(name) }.getOrNull()
}