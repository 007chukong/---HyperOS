package io.github.hyperisland.quickreply

import android.content.res.Configuration
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.widget.FrameLayout
import io.github.hyperisland.xposed.ConfigManager
import io.github.hyperisland.xposed.diagnostics.profiledHook
import io.github.hyperisland.xposed.hook.BaseHook
import io.github.hyperisland.xposed.utils.ClassLoaderAttemptGate
import io.github.hyperisland.xposed.utils.HookUtils
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam
import java.lang.reflect.Method

/**
 * 「轻回」在 SystemUI 侧的入口。
 *
 * 作用域只有一个进程：`com.android.systemui`。绝不注入任何第三方 APP 进程
 * （尤其金融 / 社交聊天类，注入有封号风险），所以这里不存在任何针对业务 APP 的 Hook。
 * 真正跨进程的部分只有用户主动点击「回复」后由 Root 子进程执行的窗口调整与输入注入。
 *
 * 采用「始终 init、开关判断在内部」的范式：总开关关着时一个 Hook 都不注入，
 * 打开后由 [onConfigChanged] 当场补装，省掉一次 SystemUI 重启。
 */
object QuickReplyHook : BaseHook() {

    private const val TAG = "HyperIsland[QuickReply]"
    private const val HOST = "com.android.systemui"
    private const val ROW_CLASS = "com.android.systemui.statusbar.notification.row.ExpandableNotificationRow"

    private val main by lazy { Handler(Looper.getMainLooper()) }

    /** 每个 ClassLoader 只尝试解析一次（失败也算），避免在热路径上反复 Class.forName。 */
    private val orientationGate = ClassLoaderAttemptGate()
    private val rowGate = ClassLoaderAttemptGate()

    @Volatile private var moduleRef: XposedModule? = null
    @Volatile private var rootClassLoader: ClassLoader? = null

    /** 总开关 + 至少有一个可用 APP。为 false 时一个 Hook 都不注入。 */
    @Volatile private var enabled = false
    @Volatile private var installed = false
    @Volatile private var orientationReady = false
    @Volatile private var shadeReady = false
    @Volatile private var ready = false

    private var tries = 0

    override fun getTag() = TAG

    override fun onInit(module: XposedModule, param: PackageLoadedParam) {
        if (param.packageName != HOST) return
        moduleRef = module
        rootClassLoader = param.defaultClassLoader
        loadConfig()
        if (!enabled) return
        install(module, param.defaultClassLoader)
    }

    override fun onConfigChanged() {
        loadConfig()
        // 超级岛的应用 / 渠道开关变了，两种形态的互斥判定要立刻用上新值。
        QuickReplyIslands.invalidate()
        // 轻回关掉时，把超级岛展开卡片上残留的「回复」按钮一并撤掉。
        IslandReplyHook.onPolicyChanged(enabled)
        if (!enabled || installed) return
        val module = moduleRef ?: return
        install(module, rootClassLoader ?: ClassLoader.getSystemClassLoader())
    }

    /**
     * 把 ConfigManager 的三个键灌进 [QuickReplyPolicy]。
     * 读不到（框架不支持 RemotePreferences）时按「全关」处理，宁可不用也不误开。
     */
    private fun loadConfig() {
        val on = ConfigManager.getBoolean(QuickReplyPolicy.KEY_ENABLED, false)
        val wechat = ConfigManager.getBoolean(QuickReplyPolicy.KEY_WECHAT, false)
        val csv = ConfigManager.getString(QuickReplyPolicy.KEY_PACKAGES, "")
        QuickReplyPolicy.update(on, wechat, csv)
        enabled = on && (wechat || QuickReplyPolicy.packages().isNotEmpty())
    }

    private fun install(module: XposedModule, classLoader: ClassLoader) {
        if (installed) return
        installed = true
        rootClassLoader = classLoader
        attachOrientation(module, classLoader)
        // 通知行可能还没加载，交给重试；同时监听插件动态加载的 ClassLoader。
        HookUtils.hookDynamicClassLoaders(module, ClassLoader.getSystemClassLoader()) { loader ->
            attachOrientation(module, loader)
            attachRow(module, loader)
            // 超级岛展开卡片是独立窗口视图（插件 ClassLoader），与通知行是两套体系。
            IslandReplyHook.install(module, loader)
        }
        main.postDelayed({ prepare(module, classLoader) }, 1100)
    }

    private fun prepare(module: XposedModule, classLoader: ClassLoader) {
        if (ready && orientationReady) return
        if (attachRow(module, classLoader)) return
        if (++tries < 8) main.postDelayed({ prepare(module, classLoader) }, 2500)
    }

    /** 压制轻回小窗的方向转场：命中时直接吞掉这次转场，避免竖屏内容被旋转。 */
    private fun attachOrientation(module: XposedModule, classLoader: ClassLoader) {
        if (orientationReady) return
        if (!orientationGate.enter(classLoader)) return
        try {
            val guard = ReplyOrientation(classLoader)
            module.profiledHook("QuickReplyHook", guard.transition)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    var hold = false
                    try {
                        hold = guard.skip(chain.args.firstOrNull())
                    } catch (_: Throwable) {
                    }
                    // 没有发起转场，就不欠任何 finish 回调。
                    if (hold) null else chain.proceed()
                }
            orientationReady = true
        } catch (_: Throwable) {
            // 类还没出现（或版本不同）：下次换 ClassLoader 时再试。
        }
    }

    /**
     * 装配通知行相关的 Hook。
     * @return 是否已经装好（已装过也返回 true，避免继续重试）
     */
    private fun attachRow(module: XposedModule, classLoader: ClassLoader): Boolean {
        if (ready) return true
        if (!rowGate.enter(classLoader)) return false
        return try {
            val row = Class.forName(ROW_CLASS, false, classLoader)
            if (!FrameLayout::class.java.isAssignableFrom(row)) return false
            // 四个方法都在，才认为这是可用的通知行实现。
            for (name in arrayOf("isPinned", "getActualHeight", "getPrivateLayout", "getShowingLayout")) {
                row.getMethod(name)
            }
            attachShade(module, classLoader, row)
            for (method in row.declaredMethods) {
                val name = method.name
                if (!(name == "setPinnedStatus" || name == "setHeadsUp")) continue
                if (method.parameterTypes.size != 1) continue
                try {
                    module.profiledHook("QuickReplyHook", method)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept { chain ->
                            val result = chain.proceed()
                            try {
                                val view = chain.thisObject as FrameLayout
                                // 不碰原生布局流程：只在遍历之外投递一次刷新。
                                main.post { runCatching { ReplyBanner.update(view) } }
                            } catch (_: Throwable) {
                            }
                            result
                        }
                    ready = true
                } catch (_: Throwable) {
                }
            }
            ready
        } catch (_: Throwable) {
            false
        }
    }

    private fun attachShade(module: XposedModule, classLoader: ClassLoader, row: Class<*>) {
        if (shadeReady) return
        try {
            val type = Class.forName(ShadeRows.STACK, false, classLoader)
            if (!ViewGroup::class.java.isAssignableFrom(type)) return
            val shade = ShadeRows(type, row)
            val state: Method = type.getDeclaredMethod("setIsExpanded", Boolean::class.javaPrimitiveType)
            module.profiledHook("QuickReplyHook", state)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val result = chain.proceed()
                    try {
                        shade.panel(chain.thisObject as ViewGroup, false)
                    } catch (_: Throwable) {
                    }
                    result
                }
            ShadeRows.host = shade
            shadeReady = true
            try {
                val config: Method = type.getDeclaredMethod(
                    "onConfigurationChanged",
                    Configuration::class.java,
                )
                module.profiledHook("QuickReplyHook", config)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        val result = chain.proceed()
                        try {
                            shade.panel(chain.thisObject as ViewGroup, true)
                        } catch (_: Throwable) {
                        }
                        result
                    }
            } catch (_: Throwable) {
            }
            for (method in row.declaredMethods) {
                val name = method.name
                if (name != "onAttachedToWindow" && name != "onNotificationUpdated" &&
                    name != "setOnKeyguard" && name != "setChildrenExpanded" &&
                    name != "setUserExpanded"
                ) continue
                try {
                    module.profiledHook("QuickReplyHook", method)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept { chain ->
                            val result = chain.proceed()
                            try {
                                shade.changed(chain.thisObject as FrameLayout)
                            } catch (_: Throwable) {
                            }
                            result
                        }
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
        }
    }
}
