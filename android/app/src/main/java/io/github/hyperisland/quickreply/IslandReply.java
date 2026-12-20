package io.github.hyperisland.quickreply;

import android.app.KeyguardManager;
import android.app.Notification;
import android.app.PendingIntent;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.service.notification.StatusBarNotification;
import android.util.TypedValue;
import android.view.Display;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.WindowInsets;
import android.widget.FrameLayout;
import android.widget.TextView;

import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.WeakHashMap;
import java.util.regex.Pattern;

/**
 * 超级岛展开卡片（EXPAND 稳定态）上的「回复」按钮。
 *
 * <p>与 [ReplyBanner]（通知横幅 / 下拉面板行）是同一功能的两种形态，二者互斥：
 * 该 APP 的超级岛通知开启时只挂这一种（由 [QuickReplyIslands] 判定），
 * 未开启时由 [ReplyBanner] 挂通知行那一种。
 *
 * <p>作用域：全部运行在 SystemUI 进程内。真正跨进程的部分只有用户主动点击「回复」
 * 之后由 Root 子进程执行的窗口调整与输入注入，与通知行那一条链路完全复用。
 *
 * <p>内存：宿主 View 与按钮都用弱引用持有，避免弱键 Map 的 value 反向保活 key
 * （弱 View 键 + 强 value 会让整棵 View 树无法回收）。
 */
final class IslandReply implements View.OnAttachStateChangeListener {

    private static final String TAG = "QingHui";
    private static final String SBN_EXTRA = "miui.sbn";
    private static final String SRC_PKG = "hyperisland_source_pkg";
    private static final String SRC_CHANNEL = "hyperisland_source_channel";
    private static final String CHANNEL_ID = "hyperisland_channel_id";
    private static final String PENDING_EXTRA = "miui.pending.intent";
    private static final String SELF_PKG = "io.github.hyperisland";
    private static final String SYSTEM_UI_PKG = "com.android.systemui";
    private static final Pattern PKG = Pattern.compile("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$");
    private static final int[] DELAYS = {90, 150, 240, 380, 600};

    /** 弱键：宿主是超级岛展开卡片的容器。value 只持弱引用，不会反向保活。 */
    private static final WeakHashMap<View, IslandReply> active = new WeakHashMap<>();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private final Runnable check = this::refresh;

    private WeakReference<View> slot;
    private WeakReference<TextView> button;
    private WeakReference<View> inset;
    private Object data;
    private int reservedBefore;
    private float density = 1f;
    private int attempt;
    private boolean ended;
    private boolean logged;
    private boolean listening;
    private String key;

    private IslandReply(View host) {
        this.slot = new WeakReference<>(host);
        this.density = host.getResources().getDisplayMetrics().density;
    }

    // ── 入口（Hook 侧调用，任意线程）──────────────────────────────────────────

    static void schedule(View slot, Object data) {
        if (slot == null) return;
        MAIN.post(() -> {
            try {
                if (!(slot instanceof ViewGroup)) return;
                IslandReply reply = active.get(slot);
                if (reply == null || reply.ended) {
                    reply = new IslandReply(slot);
                    active.put(slot, reply);
                }
                reply.update(data);
            } catch (Throwable ignored) {
            }
        });
    }

    static void clear(View slot) {
        if (slot == null) return;
        MAIN.post(() -> {
            try {
                IslandReply reply = active.get(slot);
                if (reply != null) reply.finish();
            } catch (Throwable ignored) {
            }
        });
    }

    static void clearAll() {
        MAIN.post(() -> {
            try {
                for (IslandReply reply : new ArrayList<>(active.values())) {
                    if (reply != null) reply.finish();
                }
            } catch (Throwable ignored) {
            }
        });
    }

    /** 配置变化后重新评估已挂出的按钮（该 APP 的超级岛开关翻转时立即改形态）。 */
    static void refreshAll() {
        MAIN.post(() -> {
            try {
                for (IslandReply reply : new ArrayList<>(active.values())) {
                    if (reply != null && !reply.ended) reply.refresh();
                }
            } catch (Throwable ignored) {
            }
        });
    }

    // ── 判定与挂载（主线程）──────────────────────────────────────────────────

    private void update(Object data) {
        if (ended) return;
        this.data = data;
        attempt = 0;
        refresh();
    }

    private void refresh() {
        if (ended) return;
        try {
            MAIN.removeCallbacks(check);
            View host = slot.get();
            if (host == null || !(host instanceof ViewGroup)) {
                finish();
                return;
            }
            density = host.getResources().getDisplayMetrics().density;
            Context c = host.getContext();
            if (!awake(c)) {
                // 锁屏 / 息屏时先摘掉按钮，但不结束会话：解锁后下一次 schedule() 会重新挂上。
                // 这里不进入 retry，以免把重试预算耗在锁屏期间。
                detach();
                attempt = 0;
                return;
            }
            StatusBarNotification sbn = currentSbn();
            if (sbn == null) {
                retry();
                return;
            }
            Bundle extras = extrasOf(data);
            String pkg = resolvePackage(extras, sbn);
            if (!QuickReplyPolicy.allowed(pkg)) {
                finish();
                return;
            }
            Notification n = sbn.getNotification();
            if (n == null || (n.flags & Notification.FLAG_GROUP_SUMMARY) != 0) {
                finish();
                return;
            }
            boolean fromModule = proxied(extras, n);
            // 互斥：HyperIsland 代发的岛，若该 APP 的超级岛开关已关，就不能再挂按钮（那种通知走 ReplyBanner 那一种）。
            // 系统自己上的原生岛不走这里的判断——它已经上岛，本身就是「超级岛开着」。
            if (fromModule && !QuickReplyIslands.enabled(pkg, resolveChannel(extras, sbn))) {
                finish();
                return;
            }
            if (isMedia(extras, sbn)) {
                finish();
                return;
            }
            // 原生岛沿用通知行同样的严格条件：只认该 APP 的消息类通知。
            if (!fromModule && !(Notification.CATEGORY_MESSAGE.equals(n.category) && !sbn.isOngoing())) {
                finish();
                return;
            }
            if (!android.os.Process.myUserHandle().equals(sbn.getUser())) {
                finish();
                return;
            }
            PendingIntent intent = resolveIntent(extras, sbn, pkg);
            if (intent == null) {
                finish();
                return;
            }
            if (!host.isAttachedToWindow() || !host.isShown() || host.getWidth() == 0) {
                retry();
                return;
            }
            key = keyOf(extras, sbn);
            boolean fresh = attach(host);
            if (fresh && !logged) {
                logged = true;
                android.util.Log.i(TAG, "island button " + pkg + " " + resolveChannel(extras, sbn));
            }
        } catch (Throwable ignored) {
            finish();
        }
    }

    private void retry() {
        if (attempt >= DELAYS.length) {
            finish();
            return;
        }
        MAIN.postDelayed(check, DELAYS[attempt++]);
    }

    // ── 视图 ────────────────────────────────────────────────────────────────

    /** @return 是否挂载（或已在宿主上）。 */
    private boolean attach(View host) {
        if (!(host instanceof ViewGroup)) return false;
        ViewGroup group = (ViewGroup) host;
        TextView b = button == null ? null : button.get();
        if (b == null) {
            b = new TextView(host.getContext());
            b.setText("回复");
            b.setGravity(Gravity.CENTER);
            b.setSingleLine(true);
            b.setIncludeFontPadding(false);
            b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            style(b);
            b.setOnClickListener(v -> tap());
            button = new WeakReference<>(b);
        }
        if (b.getParent() != group) {
            if (b.getParent() instanceof ViewGroup) {
                ((ViewGroup) b.getParent()).removeView(b);
            }
            try {
                if (group instanceof FrameLayout) {
                    FrameLayout.LayoutParams lp =
                            new FrameLayout.LayoutParams(dp(64), dp(44), Gravity.RIGHT | Gravity.TOP);
                    lp.rightMargin = dp(10);
                    lp.topMargin = dp(8);
                    group.addView(b, lp);
                } else {
                    group.addView(b, new ViewGroup.LayoutParams(dp(64), dp(44)));
                }
            } catch (Throwable ignored) {
                return false;
            }
            // 宿主实例在本对象生命周期内不变，只在首次挂载时注册一次，避免重复监听累积。
            if (!listening) {
                host.addOnAttachStateChangeListener(this);
                listening = true;
            }
        }
        reserve(group, b);
        return true;
    }

    private void style(TextView b) {
        b.setTextSize(TypedValue.COMPLEX_UNIT_PX, 14 * density);
        b.setTextColor(0xff063829);
        b.setFilterTouchesWhenObscured(true);
        b.setFocusable(true);
        GradientDrawable pill = new GradientDrawable();
        pill.setCornerRadius(dp(19));
        pill.setColor(0xff59e1a4);
        Drawable touch = new RippleDrawable(ColorStateList.valueOf(0x33002116), pill, null);
        b.setBackground(new InsetDrawable(touch, dp(2), dp(5), dp(2), dp(5)));
        b.setPadding(0, 0, 0, 0);
    }

    /** 给卡片内容留出右侧按钮的位置，结束时还原。 */
    private void reserve(ViewGroup group, TextView b) {
        View target = null;
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            if (child == b || !(child instanceof ViewGroup)) continue;
            target = child;
            break;
        }
        if (target == null) return;
        View old = inset == null ? null : inset.get();
        if (old == target) return;
        restorePadding();
        inset = new WeakReference<>(target);
        reservedBefore = target.getPaddingRight();
        target.setPadding(
                target.getPaddingLeft(),
                target.getPaddingTop(),
                reservedBefore + dp(72),
                target.getPaddingBottom());
    }

    private void restorePadding() {
        View v = inset == null ? null : inset.get();
        inset = null;
        if (v != null && v.getPaddingRight() == reservedBefore + dp(72)) {
            v.setPadding(v.getPaddingLeft(), v.getPaddingTop(), reservedBefore, v.getPaddingBottom());
        }
    }

    private int dp(int value) {
        return Math.round(density * value);
    }

    /** 从宿主摘掉按钮但不结束会话（例如锁屏 / 息屏）。 */
    private void detach() {
        TextView b = button == null ? null : button.get();
        if (b != null) {
            try {
                if (b.getParent() instanceof ViewGroup) ((ViewGroup) b.getParent()).removeView(b);
            } catch (Throwable ignored) {
            }
        }
    }

    // ── 点击 ────────────────────────────────────────────────────────────────

    private void tap() {
        if (ended) return;
        TextView b = button == null ? null : button.get();
        if (b == null || !b.isEnabled()) return;
        Geometry.Plan plan = null;
        ReplyOrientation.Ticket ticket = null;
        boolean dispatched = false;
        try {
            View host = slot.get();
            if (host == null || !host.isShown()) return;
            Context c = host.getContext();
            if (!awake(c)) return;
            StatusBarNotification sbn = currentSbn();
            if (sbn == null) return;
            Bundle extras = extrasOf(data);
            String pkg = resolvePackage(extras, sbn);
            if (!QuickReplyPolicy.allowed(pkg)) return;
            Notification nn = sbn.getNotification();
            if (nn == null) return;
            // 与 refresh() 同一互斥判定：代发的岛被关掉后不再响应点击。
            if (proxied(extras, nn) && !QuickReplyIslands.enabled(pkg, resolveChannel(extras, sbn))) return;
            String now = keyOf(extras, sbn);
            if (key != null && now != null && !key.equals(now)) return;
            PendingIntent intent = resolveIntent(extras, sbn, pkg);
            if (intent == null) return;
            Display display = host.getDisplay();
            if (display == null) return;
            int insetTop = 0;
            try {
                WindowInsets wi = host.getRootWindowInsets();
                if (wi != null) insetTop = wi.getInsetsIgnoringVisibility(WindowInsets.Type.displayCutout()).top;
            } catch (Throwable ignored) {
            }
            plan = Geometry.screen(pkg, display,
                    host.getResources().getDisplayMetrics().densityDpi, 0, insetTop);
            if (plan == null) return;
            b.setEnabled(false);
            if (!plan.matches(display)) return;
            Bundle launch = ReplyBanner.launchOptions(c, plan);
            ticket = ReplyOrientation.arm(c, plan);
            if (ticket == null) return;
            // 先把超级岛收起，再发原始通知的 activity Intent。
            collapseIsland(host);
            intent.send(c, 0, null, null, null, null, launch);
            new ReplyLink(c, ticket,
                    ReplyBanner.signal(plan).putExtra("session", ticket.endpoint())).connect();
            dispatched = true;
            android.util.Log.i(TAG, "island reply " + plan.w() + "x" + plan.h());
            MAIN.postDelayed(this::finish, 1200);
        } catch (Throwable ignored) {
            android.util.Log.w(TAG, "island reply unavailable");
        } finally {
            if (!dispatched) {
                if (ticket != null) ticket.end();
                finish();
            }
        }
    }

    private static void collapseIsland(View slot) {
        try {
            ViewParent parent = slot.getParent();
            while (parent instanceof View) {
                View view = (View) parent;
                if ("DynamicIslandWindowView".equals(view.getClass().getSimpleName())) {
                    Method m = view.getClass().getMethod("collapse", String.class);
                    m.invoke(view, "reply button");
                    return;
                }
                parent = view.getParent();
            }
        } catch (Throwable ignored) {
        }
    }

    // ── 超级岛数据解析 ───────────────────────────────────────────────────────

    private StatusBarNotification currentSbn() {
        Bundle extras = extrasOf(data);
        if (extras == null) return null;
        try {
            return extras.getParcelable(SBN_EXTRA, StatusBarNotification.class);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Bundle extrasOf(Object data) {
        if (data == null) return null;
        try {
            Object value = data.getClass().getMethod("getExtras").invoke(data);
            return value instanceof Bundle ? (Bundle) value : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private String keyOf(Bundle extras, StatusBarNotification sbn) {
        try {
            if (data != null) {
                Object value = data.getClass().getMethod("getKey").invoke(data);
                if (value instanceof String && !((String) value).isEmpty()) return (String) value;
            }
        } catch (Throwable ignored) {
        }
        return sbn == null ? null : sbn.getKey();
    }

    private static String resolvePackage(Bundle extras, StatusBarNotification sbn) {
        try {
            if (extras != null) {
                String value = extras.getString(SRC_PKG);
                if (isPkg(value)) return value;
                value = extras.getString("miui.pkg.name");
                if (isPkg(value)) return value;
            }
        } catch (Throwable ignored) {
        }
        Notification n = sbn == null ? null : sbn.getNotification();
        Bundle ne = n == null ? null : n.extras;
        if (ne != null) {
            try {
                String value = ne.getString(SRC_PKG);
                if (isPkg(value)) return value;
            } catch (Throwable ignored) {
            }
        }
        String pkg = sbn == null ? null : sbn.getPackageName();
        return isPkg(pkg) ? pkg : null;
    }

    private static String resolveChannel(Bundle extras, StatusBarNotification sbn) {
        try {
            if (extras != null) {
                String value = extras.getString(CHANNEL_ID);
                if (value == null || value.isEmpty()) value = extras.getString(SRC_CHANNEL);
                if (value != null && !value.isEmpty()) return value;
            }
        } catch (Throwable ignored) {
        }
        Notification n = sbn == null ? null : sbn.getNotification();
        Bundle ne = n == null ? null : n.extras;
        if (ne != null) {
            try {
                String value = ne.getString(SRC_CHANNEL);
                if (value == null || value.isEmpty()) value = ne.getString(CHANNEL_ID);
                if (value != null && !value.isEmpty()) return value;
            } catch (Throwable ignored) {
            }
        }
        return ReplyBanner.channelOf(n);
    }

    private static boolean isPkg(String pkg) {
        if (pkg == null || pkg.length() < 3 || pkg.length() > 128) return false;
        if (SYSTEM_UI_PKG.equals(pkg) || SELF_PKG.equals(pkg)) return false;
        return PKG.matcher(pkg).matches();
    }

    /** 这条岛数据是否由 HyperIsland 代发（而非 APP 自己上的原生岛）。 */
    private static boolean proxied(Bundle extras, Notification n) {
        try {
            if (extras != null && SELF_PKG.equals(extras.getString("hyperisland.owner"))) return true;
            Bundle ne = n == null ? null : n.extras;
            if (ne != null && SELF_PKG.equals(ne.getString("hyperisland.owner"))) return true;
            if (ne != null && !ne.getString(SRC_PKG, "").isEmpty()) return true;
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static boolean isMedia(Bundle extras, StatusBarNotification sbn) {
        try {
            if (extras != null && extras.containsKey("miui.focus.param.media")) return true;
            Notification n = sbn == null ? null : sbn.getNotification();
            Bundle ne = n == null ? null : n.extras;
            if (ne != null) {
                if (ne.containsKey("miui.focus.param.media")) return true;
                if (ne.containsKey(Notification.EXTRA_MEDIA_SESSION)) return true;
            }
            if (n != null && n.extras != null) {
                CharSequence template = n.extras.getCharSequence(Notification.EXTRA_TEMPLATE);
                if (template != null && template.toString().contains("MediaStyle")) return true;
            }
            String channel = resolveChannel(extras, sbn);
            return "media".equals(channel);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static PendingIntent resolveIntent(Bundle extras, StatusBarNotification sbn, String pkg) {
        try {
            Notification n = sbn == null ? null : sbn.getNotification();
            if (n != null) {
                if (valid(n.contentIntent, pkg)) return n.contentIntent;
                Bundle ne = n.extras;
                if (ne != null) {
                    PendingIntent p = ne.getParcelable(PENDING_EXTRA, PendingIntent.class);
                    if (valid(p, pkg)) return p;
                }
            }
            if (extras != null) {
                PendingIntent p = extras.getParcelable(PENDING_EXTRA, PendingIntent.class);
                if (valid(p, pkg)) return p;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** 只认该 APP 自己签发的 activity Intent。 */
    private static boolean valid(PendingIntent intent, String pkg) {
        if (intent == null || pkg == null) return false;
        try {
            return intent.isActivity() && pkg.equals(intent.getCreatorPackage());
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean awake(Context c) {
        try {
            KeyguardManager keyguard = c.getSystemService(KeyguardManager.class);
            PowerManager power = c.getSystemService(PowerManager.class);
            return keyguard != null && power != null
                    && !keyguard.isKeyguardLocked() && !keyguard.isDeviceLocked() && power.isInteractive();
        } catch (Throwable ignored) {
            return false;
        }
    }

    // ── 生命周期 ─────────────────────────────────────────────────────────────

    @Override
    public void onViewAttachedToWindow(View v) {
    }

    @Override
    public void onViewDetachedFromWindow(View v) {
        try {
            MAIN.post(this::finish);
        } catch (Throwable ignored) {
        }
    }

    void finish() {
        if (ended) return;
        ended = true;
        try {
            // 共享 Handler：只能注销本实例的 Runnable，不能清空别人的队列。
            MAIN.removeCallbacks(check);
        } catch (Throwable ignored) {
        }
        if (listening) {
            try {
                View host = slot.get();
                if (host != null) host.removeOnAttachStateChangeListener(this);
                listening = false;
            } catch (Throwable ignored) {
            }
        }
        try {
            TextView b = button == null ? null : button.get();
            if (b != null) {
                b.setOnClickListener(null);
                if (b.getParent() instanceof ViewGroup) {
                    ((ViewGroup) b.getParent()).removeView(b);
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            restorePadding();
        } catch (Throwable ignored) {
        }
        try {
            View host = slot.get();
            if (host != null && active.get(host) == this) active.remove(host);
        } catch (Throwable ignored) {
        }
        button = null;
        inset = null;
        data = null;
        key = null;
    }
}