package io.github.hyperisland.quickreply

import android.content.Context
import android.content.SharedPreferences

/**
 * 轻回（QuickReply）开关策略。
 *
 * 三层闸门，全部默认关闭：
 * 1. 总开关 [KEY_ENABLED]；
 * 2. 按应用白名单 [KEY_PACKAGES]（csv，逐个 APP 独立开关）；
 * 3. 微信单列的高风险开关 [KEY_WECHAT]。
 *
 * 另有 [HARD_EXCLUDED] 硬性排除清单：金融 / 支付 / 社交类应用哪怕被写进白名单也永不生效。
 * 轻回的回复执行依赖 Root 侧跨进程自动化（窗口调整、无障碍事件监听、注入点击），
 * 在带风控的 APP 上使用存在封号风险，因此这类包名硬编码排除。
 *
 * 本对象同时被 App 进程（设置页 / WakeReceiver）与 SystemUI 进程（Hook）使用：
 * Hook 侧经 [update] 灌入 ConfigManager 读到的值，App 侧经 [loadFromApp] 读镜像。
 */
object QuickReplyPolicy {
    const val KEY_ENABLED = "pref_quick_reply_enabled"
    const val KEY_PACKAGES = "pref_quick_reply_packages"
    const val KEY_WECHAT = "pref_quick_reply_wechat"

    /** 微信：唯一保留专用高可靠回复路径的包名。 */
    const val WECHAT = "com.tencent.mm"

    /** App 侧 SharedPreferences 镜像（FlutterPrefsRepository 写入的那一份）。 */
    private const val APP_PREFS_NAME = "FlutterSharedPreferences"
    private const val APP_PREFIX = "flutter."

    /**
     * 硬性排除：金融 / 支付 / 社交聊天类。写进白名单也永不启用、永不显示回复按钮。
     */
    @JvmField
    val HARD_EXCLUDED: List<String> = listOf(
        // ── 社交 / 聊天 ──
        "com.tencent.mobileqq",          // QQ
        "com.tencent.tim",               // TIM
        "com.tencent.wework",            // 企业微信
        "com.sina.weibo",                // 微博
        "com.xingin.xhs",                // 小红书
        "com.ss.android.ugc.aweme",      // 抖音
        "com.zhiliaoapp.musically",      // TikTok
        "com.smile.gifmaker",            // 快手
        "org.telegram.messenger",        // Telegram
        "com.whatsapp",                  // WhatsApp
        "com.facebook.orca",             // Messenger
        "com.instagram.android",         // Instagram
        "com.twitter.android",           // X
        "jp.naver.line.android",         // LINE
        "com.alibaba.android.rimet",     // 钉钉
        // ── 金融 / 支付 ──
        "com.eg.android.AlipayGphone",   // 支付宝
        "com.unionpay",                  // 云闪付
        "com.icbc",                      // 工商银行
        "com.chinamworld.main",          // 建设银行
        "com.chinamworld.bocmbci",       // 中国银行
        "com.android.bankabc",           // 农业银行
        "com.bankcomm.Bankcomm",         // 交通银行
        "com.cmbchina.ccd.pluto.cmbActivity", // 招商银行
        "com.ecitic.bank.mobile",        // 中信银行
        "com.pingan.paces.ccms",         // 平安口袋银行
        "com.cebbank.mobile.cemb",       // 光大银行
        "com.webank.wemoney",            // 微众银行
        "com.antfortune.wealth",         // 蚂蚁财富
        "com.alipay.android.app",        // 支付宝旧包名
        // ── 电商（绑定支付）──
        "com.taobao.taobao",             // 淘宝
        "com.tmall.wireless",            // 天猫
        "com.jingdong.app.mall",         // 京东
        "com.xunmeng.pinduoduo",         // 拼多多
    )

    @Volatile
    private var enabled = false

    @Volatile
    private var wechat = false

    @Volatile
    private var packages: Set<String> = emptySet()

    /** 合法包名形态，防止导入被篡改的配置后把任意字符串当包名用。 */
    private val PACKAGE_SHAPE = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$")

    /** 由 Hook 侧灌入（ConfigManager 读到的值）。 */
    @JvmStatic
    fun update(enabled: Boolean, wechat: Boolean, csv: String) {
        this.enabled = enabled
        this.wechat = wechat
        // 白名单在读入时就把硬性排除项剔掉：即使配置被手工改成包含金融/社交类，也永不生效。
        this.packages = csv.split(',')
            .asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && PACKAGE_SHAPE.matches(it) && !isHardExcluded(it) && it != WECHAT }
            .toSet()
    }

    /** 由 App 侧灌入（直接读 FlutterSharedPreferences 镜像）。 */
    @JvmStatic
    fun loadFromApp(context: Context) {
        val prefs: SharedPreferences = runCatching {
            context.getSharedPreferences(APP_PREFS_NAME, Context.MODE_PRIVATE)
        }.getOrNull() ?: return
        val on = prefs.getBoolean(APP_PREFIX + KEY_ENABLED, false)
        val wx = prefs.getBoolean(APP_PREFIX + KEY_WECHAT, false)
        val csv = prefs.getString(APP_PREFIX + KEY_PACKAGES, "").orEmpty()
        update(on, wx, csv)
    }

    @JvmStatic
    fun enabled(): Boolean = enabled

    @JvmStatic
    fun wechatAllowed(): Boolean = wechat

    @JvmStatic
    fun isHardExcluded(pkg: String?): Boolean = pkg != null && pkg in HARD_EXCLUDED

    @JvmStatic
    fun packages(): Set<String> = packages

    /** 该包名当前是否允许轻回（总开关 + 按应用开关 + 硬性排除三重校验）。 */
    @JvmStatic
    fun allowed(pkg: String?): Boolean {
        if (!enabled || pkg.isNullOrEmpty()) return false
        if (WECHAT == pkg) return wechat
        if (isHardExcluded(pkg)) return false
        return pkg in packages
    }
}