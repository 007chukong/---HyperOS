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
import android.widget.ImageView;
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
    private int reservedApplied;
    private float density = 1f;
    /** 实际用于按钮尺寸的缩放：由宿主 / 卡片实测尺寸推导，不再是纯 density。 */
    private float unit = 1f;
    private int lastW;
    private int lastH;
    /** 卡片里头像 / 图标的原始尺寸，结束时还原（可能已被上游按百分比改过，只记录当时值）。 */
    private static final WeakHashMap<ImageView, int[]> AVATAR_SIZES = new WeakHashMap<>();
    private final java.util.List<ImageView> avatars = new ArrayList<>();

    private int attempt;
    private boolean ended;
    private boolean logged;
    private boolean listening;
    /** 卡片尺寸变化（换机型、折叠展开、字体缩放）后重新贴合一次。 */
    private final View.OnLayoutChangeListener layoutListener =
            (v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
                if (ended) return;
                int w = right - left;
                int h = bottom - top;
                if (w == lastW && h == lastH) return;
                lastW = w;
                lastH = h;
                try {
                    MAIN.removeCallbacks(check);
                    MAIN.postDelayed(check, 32);
                } catch (Throwable ignored) {
                }
            };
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
            b.setOnClickListener(v -> tap());
            button = new WeakReference<>(b);
        }
        // 先按卡片实际尺寸算缩放，再套样式，保证不同机型/字号下按钮不会溢出卡片。
        View card = cardOf(group, b);
        float fit = fitUnit(host, card);
        boolean restyle = b.getParent() != group || Math.abs(fit - unit) > 0.01f;
        unit = fit;
        if (restyle) style(b);
        if (b.getParent() != group) {
            if (b.getParent() instanceof ViewGroup) {
                ((ViewGroup) b.getParent()).removeView(b);
            }
            try {
                group.addView(b, layoutParams(group, card, host));
            } catch (Throwable ignored) {
                return false;
            }
            // 宿主实例在本对象生命周期内不变，只在首次挂载时注册一次，避免重复监听累积。
            if (!listening) {
                host.addOnAttachStateChangeListener(this);
                host.addOnLayoutChangeListener(layoutListener);
                listening = true;
            }
        } else {
            // 复用同一个按钮：尺寸/位置可能随卡片变化，重新贴一次。
            try {
                ViewGroup.LayoutParams now = b.getLayoutParams();
                ViewGroup.LayoutParams want = layoutParams(group, card, host);
                if (now == null || now.width != want.width || now.height != want.height) {
                    b.setLayoutParams(want);
                } else if (now instanceof FrameLayout.LayoutParams
                        && want instanceof FrameLayout.LayoutParams) {
                    FrameLayout.LayoutParams cur = (FrameLayout.LayoutParams) now;
                    FrameLayout.LayoutParams dst = (FrameLayout.LayoutParams) want;
                    if (cur.rightMargin != dst.rightMargin || cur.topMargin != dst.topMargin
                            || cur.gravity != dst.gravity) {
                        b.setLayoutParams(want);
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        adaptAvatars(card);
        reserve(group, b, card);
        return true;
    }

    /** 卡片内容子 View（排除我们自己的按钮）：定位与缩放都以它为准。 */
    private View cardOf(ViewGroup group, TextView b) {
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            if (child == b) continue;
            if (child.getWidth() <= 0 || child.getHeight() <= 0) continue;
            if (!(child instanceof ViewGroup)) continue;
            return child;
        }
        return null;
    }

    /**
     * 缩放系数：屏幕 density 只是上限，真正约束来自卡片实际宽高。
     * 卡片变矮/变窄（不同机型、折叠展开、字体放大）时按钮跟着缩，不会溢出。
     */
    private float fitUnit(View host, View card) {
        float d = density > 0f ? density : 1f;
        int w = card != null ? card.getWidth() : host.getWidth();
        int h = card != null ? card.getHeight() : host.getHeight();
        if (w <= 0 || h <= 0) return d;
        float byHeight = h / 44f;
        float byWidth = w / 196f;
        float fit = Math.min(byHeight, byWidth);
        // 不让按钮比原设计大，只在放不下时缩小。
        return Math.max(0.5f, Math.min(d, fit));
    }

    /**
     * 卡片里的头像 / 大图标：比卡片还高或超出右侧预留时按比例收一下，并保证垂直居中。
     * 只动尺寸/位置，不动 drawable；结束时原值还原。
     */
    private void adaptAvatars(View card) {
        if (card == null || !(card instanceof ViewGroup)) return;
        int cardH = card.getHeight();
        if (cardH <= 0) return;
        int maxH = Math.round(cardH * 0.74f);
        java.util.List<ImageView> found = new ArrayList<>();
        collectIcons((ViewGroup) card, found, 0);
        if (found.isEmpty()) return;
        for (ImageView iv : found) {
            ViewGroup.LayoutParams params = iv.getLayoutParams();
            if (params == null) continue;
            int ow = params.width > 0 ? params.width : iv.getWidth();
            int oh = params.height > 0 ? params.height : iv.getHeight();
            if (ow <= 0 || oh <= 0) continue;
            int[] original = AVATAR_SIZES.get(iv);
            if (original == null) {
                original = new int[]{ow, oh};
                AVATAR_SIZES.put(iv, original);
            }
            int baseW = original[0];
            int baseH = original[1];
            float scale = 1f;
            float byCard = maxH / (float) baseH;
            if (byCard < 1f) scale = Math.max(0.45f, byCard);
            int tw = Math.max(1, Math.round(baseW * scale));
            int th = Math.max(1, Math.round(baseH * scale));
            if (params.width != tw || params.height != th) {
                params.width = tw;
                params.height = th;
                iv.setLayoutParams(params);
            }
            if (iv.getParent() instanceof FrameLayout) {
                FrameLayout.LayoutParams flp = (FrameLayout.LayoutParams) iv.getLayoutParams();
                if ((flp.gravity & Gravity.VERTICAL_GRAVITY_MASK) == 0) {
                    flp.gravity = Gravity.CENTER_VERTICAL
                            | (flp.gravity & Gravity.HORIZONTAL_GRAVITY_MASK);
                    iv.setLayoutParams(flp);
                }
            }
            if (!avatars.contains(iv)) avatars.add(iv);
        }
    }

    private static void collectIcons(ViewGroup parent, java.util.List<ImageView> out, int depth) {
        if (depth > 6 || out.size() >= 8) return;
        for (int i = 0; i < parent.getChildCount(); i++) {
            View child = parent.getChildAt(i);
            if (child instanceof ImageView) {
                ImageView iv = (ImageView) child;
                if (iv.getVisibility() == View.VISIBLE) out.add(iv);
            } else if (child instanceof ViewGroup) {
                collectIcons((ViewGroup) child, out, depth + 1);
            }
        }
    }

    private void restoreAvatars() {
        if (avatars.isEmpty()) return;
        for (ImageView iv : avatars) {
            try {
                int[] original = AVATAR_SIZES.get(iv);
                if (original == null) continue;
                ViewGroup.LayoutParams params = iv.getLayoutParams();
                if (params != null && (params.width != original[0] || params.height != original[1])) {
                    params.width = original[0];
                    params.height = original[1];
                    iv.setLayoutParams(params);
                }
            } catch (Throwable ignored) {
            }
        }
        avatars.clear();
    }

    private ViewGroup.LayoutParams layoutParams(ViewGroup group, View card, View host) {
        int bw = dp(64);
        int bh = dp(44);
        if (!(group instanceof FrameLayout)) {
            return new ViewGroup.LayoutParams(bw, bh);
        }
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(bw, bh, Gravity.RIGHT | Gravity.TOP);
        int insetRight = dp(10);
        int insetTop = dp(8);
        if (card != null) {
            // 卡片在宿主坐标系里的右缘 / 垂直中线（都是布局坐标，不含动画变换）。
            int cardRight = card.getRight();
            int cardTop = card.getTop();
            int cardH = card.getHeight();
            int hostW = group.getWidth();
            int gap = hostW > 0 ? Math.max(0, hostW - cardRight) : 0;
            lp.rightMargin = gap + insetRight;
            lp.topMargin = cardTop + Math.max(0, (cardH - bh) / 2);
            // 卡片内容本身已经有内边距时不要叠成两倍。
            if (cardH > 0 && lp.topMargin + bh > cardTop + cardH) {
                lp.topMargin = Math.max(cardTop, cardTop + cardH - bh);
            }
        } else {
            lp.rightMargin = insetRight;
            lp.topMargin = insetTop;
        }
        return lp;
    }

    private void style(TextView b) {
        b.setTextSize(TypedValue.COMPLEX_UNIT_PX, 14 * unit);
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
    private void reserve(ViewGroup group, TextView b, View card) {
        View target = card;
        if (target == null) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View child = group.getChildAt(i);
                if (child == b || !(child instanceof ViewGroup)) continue;
                target = child;
                break;
            }
        }
        if (target == null) return;
        View old = inset == null ? null : inset.get();
        int want = dp(72);
        if (old == target) {
            if (reservedApplied != want) {
                reservedApplied = want;
                target.setPadding(target.getPaddingLeft(), target.getPaddingTop(),
                        reservedBefore + want, target.getPaddingBottom());
            }
            return;
        }
        restorePadding();
        inset = new WeakReference<>(target);
        reservedBefore = target.getPaddingRight();
        reservedApplied = want;
        target.setPadding(
                target.getPaddingLeft(),
                target.getPaddingTop(),
                reservedBefore + want,
                target.getPaddingBottom());
    }

    private void restorePadding() {
        View v = inset == null ? null : inset.get();
        int applied = reservedApplied;
        inset = null;
        reservedApplied = 0;
        if (v != null && applied > 0 && v.getPaddingRight() == reservedBefore + applied) {
            v.setPadding(v.getPaddingLeft(), v.getPaddingTop(), reservedBefore, v.getPaddingBottom());
        }
    }

    private int dp(int value) {
        return Math.round(unit * value);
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
                if (host != null) {
                    host.removeOnAttachStateChangeListener(this);
                    host.removeOnLayoutChangeListener(layoutListener);
                }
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
            restoreAvatars();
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