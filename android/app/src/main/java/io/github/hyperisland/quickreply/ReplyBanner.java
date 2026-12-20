package io.github.hyperisland.quickreply;

import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.*;
import android.graphics.drawable.*;
import android.os.*;
import android.service.notification.StatusBarNotification;
import android.view.*;
import android.widget.*;
import java.lang.reflect.Field;
import java.util.WeakHashMap;
import static io.github.hyperisland.quickreply.Geometry.*;

// Runs only on the host's UI thread. Each private row owns at most one button, shared between its banner and panel states.
final class ReplyBanner implements View.OnAttachStateChangeListener {
    static final String APP="io.github.hyperisland", ACTION=APP+".quickreply.REPLY";
    static final ComponentName RECEIVER=new ComponentName(APP,APP+".quickreply.WakeReceiver");
    private static final WeakHashMap<FrameLayout,ReplyBanner> active=new WeakHashMap<>();
    private final FrameLayout row;
    private final Handler main=new Handler(Looper.getMainLooper());
    private TextView button;
    private View inset;
    private int before,reserved;
    private float buttonDensity;
    private boolean ended,timed;
    private final Runnable expire=()->{if(timed)finish();};
    private String key;
    private int attempt;
    private static final int[] DELAYS={48,75,120,190,340,500};
    private final Runnable check=this::refresh;

    ReplyBanner(FrameLayout row){this.row=row;}

    static Object read(Object obj,String name)throws Exception{
        for(Class<?> type=obj.getClass();type!=null;type=type.getSuperclass()){
            try{Field f=type.getDeclaredField(name);f.setAccessible(true);return f.get(obj);}
            catch(NoSuchFieldException ignored){}
        }
        throw new NoSuchFieldException();
    }
    private static Object get(Object target,String name)throws Exception{
        return target.getClass().getMethod(name).invoke(target);
    }
    /** 该通知是否属于「轻回」按应用开关放行的 APP（总开关 + 按应用白名单 + 硬性排除）。 */
    static boolean accepts(StatusBarNotification sb){
        if(sb==null||sb.isOngoing()||!android.os.Process.myUserHandle().equals(sb.getUser()))return false;
        String pkg=sb.getPackageName();
        if(!QuickReplyPolicy.allowed(pkg))return false;
        Notification n=sb.getNotification();
        if(n==null||!Notification.CATEGORY_MESSAGE.equals(n.category)||(n.flags&Notification.FLAG_GROUP_SUMMARY)!=0)return false;
        // 互斥：该 APP 的超级岛通知开着，这条通知走超级岛展开卡片那一种形态，通知行这里不再挂按钮。
        if(QuickReplyIslands.enabled(pkg,islandChannel(sb)))return false;
        PendingIntent p=n.contentIntent;
        // 只认该 APP 自己签发的 activity Intent：避免点到别的包名或任意 PendingIntent。
        return p!=null&&p.isActivity()&&pkg.equals(p.getCreatorPackage())&&p.getCreatorUid()==sb.getUid();
    }
    /** 取该通知的源渠道（HyperIsland 代发时会带上源渠道），用于判断这条通知是否走超级岛。 */
    private static String islandChannel(StatusBarNotification sb){
        try{
            Notification n=sb.getNotification();
            Bundle e=n==null?null:n.extras;
            if(e!=null){
                String v=e.getString("hyperisland_source_channel");
                if(v==null||v.isEmpty())v=e.getString("hyperisland_channel_id");
                if(v!=null&&!v.isEmpty())return v;
            }
            return channelOf(n);
        }catch(Throwable ignored){return "";}
    }
    /** 通知渠道：优先 extras 里的公开键，其次反射读取 hidden 字段（SystemUI 进程内可读）。 */
    static String channelOf(Notification n){
        if(n==null)return "";
        try{
            Bundle e=n.extras;
            if(e!=null){
                String v=e.getString(Notification.EXTRA_CHANNEL_ID);
                if(v!=null&&!v.isEmpty())return v;
            }
        }catch(Throwable ignored){}
        try{
            Object v=Notification.class.getField("channelId").get(n);
            if(v instanceof String)return (String)v;
        }catch(Throwable ignored){}
        return "";
    }
    private StatusBarNotification current()throws Exception{
        Object entry=get(row,"getEntry");
        if(entry==null)return null;
        return (StatusBarNotification)read(entry,"mSbn");
    }
/**
     * 轻回总开关。SystemUI 进程读不到 App 的 SharedPreferences，
     * 所以这里只读内存态——由 QuickReplyHook 在初始化与配置变更时用 ConfigManager 灌入。
     */
    private static boolean enabled(Context c){
        return QuickReplyPolicy.enabled();
    }
    private boolean safeScreen(String pkg){
        Context c=row.getContext();
        KeyguardManager keyguard=c.getSystemService(KeyguardManager.class);
        Display d=row.getDisplay();
        if(d==null||d.getDisplayId()!=0||keyguard==null||keyguard.isKeyguardLocked()
                ||keyguard.isDeviceLocked()||!c.getSystemService(PowerManager.class).isInteractive())return false;
        return screen(pkg,d,row.getResources().getDisplayMetrics().densityDpi)!=null;
    }
    static boolean mounted(FrameLayout row){return active.containsKey(row);}
    static void panelClosed(){
        for(ReplyBanner b:new java.util.ArrayList<>(active.values())){
            if(b!=null&&!b.ended)b.refresh();
        }
    }
    static void update(FrameLayout row){
        ReplyBanner old=active.get(row);
        try{
            if(!Boolean.TRUE.equals(get(row,"isPinned"))&&!ShadeRows.visible(row)){
                if(old!=null)old.finish();return;
            }
            if(old!=null){
                StatusBarNotification sb=old.current();
                if(old.key==null||sb==null||old.key.equals(sb.getKey())){
                    old.attempt=0;old.refresh();return;
                }
                old.finish();
            }
            ReplyBanner b=new ReplyBanner(row);
            active.put(row,b);
            b.refresh();
        }catch(Throwable ignored){if(old!=null)old.finish();}
    }
    private void retry(){
        if(attempt>=DELAYS.length){finish();return;}
        main.postDelayed(check,DELAYS[attempt++]);
    }
    private void refresh(){
        if(ended)return;
        try{
            main.removeCallbacks(check);
            boolean panel=ShadeRows.visible(row);
            boolean pinned=Boolean.TRUE.equals(get(row,"isPinned"));
            if(!pinned&&!panel){finish();return;}
            if(panel&&timed){main.removeCallbacks(expire);timed=false;}
            StatusBarNotification sb=current();
            if(sb==null){retry();return;}
            if(!accepts(sb)||!enabled(row.getContext())){finish();return;}
            if(key!=null&&!key.equals(sb.getKey())){finish();return;}
            if(!row.isAttachedToWindow()||!row.isShown()||row.getWidth()==0){retry();return;}
            // 屏幕/锁定状态与目标包名一起校验，保证按钮只出现在本 APP 的通知上。
            if(!safeScreen(sb.getPackageName())){finish();return;}
            Object layout=get(row,"getPrivateLayout");
            if(layout==null||layout!=get(row,"getShowingLayout")){retry();return;}
            View child=visibleChild(layout,panel);
            int height=(Integer)get(row,"getActualHeight");
            float density=row.getResources().getDisplayMetrics().density;
            if(child==null||height<Math.round(density*26)||row.getWidth()<Math.round(density*125)
                    ||height>row.getResources().getDisplayMetrics().heightPixels){retry();return;}
            key=sb.getKey();
            if(button==null){
                row.addOnAttachStateChangeListener(this);
                mount(child,height);
                android.util.Log.i("QingHui",(panel?"panel ":"banner ")+row.getWidth()+"x"+height);
            }else{
                float fit=fitDensity(height);
                if(fit!=buttonDensity){
                    buttonDensity=fit;
                    styleButton(button);
                    button.setLayoutParams(buttonParams());
                    restorePadding();
                }
                if(child!=inset){restorePadding();reserve(child);}
                center(height);
            }
            if(panel){
                // Only a short settle after a layout change. Lifespan follows the panel itself.
                if(attempt++<2)main.postDelayed(check,180);
            }else{
                if(!timed){timed=true;main.postDelayed(expire,18000);}
                main.postDelayed(check,attempt++<3?140:550);
            }
        }catch(Throwable ignored){finish();}
    }
    private static View visibleChild(Object layout,boolean panel)throws Exception{
        String[] order=panel?new String[]{"getContractedChild","getExpandedChild","getHeadsUpChild"}
            :new String[]{"getHeadsUpChild","getContractedChild","getExpandedChild"};
        for(String method:order){
            View child=(View)get(layout,method);
            if(child!=null&&child.isShown()&&child.getWidth()>0&&child.getAlpha()>.05f)return child;
        }
        return null;
    }
    private float fitDensity(int height){
        float density=row.getResources().getDisplayMetrics().density;
        float widthScale=row.getWidth()>0?row.getWidth()/196f:density;
        return Math.min(density,Math.min(height/44f,widthScale));
    }
    private int dp(int d){return Math.round(buttonDensity*d);}
    private void reserve(View v){
        inset=v;before=v.getPaddingRight();reserved=before+dp(72);
        v.setPadding(v.getPaddingLeft(),v.getPaddingTop(),reserved,v.getPaddingBottom());
    }
    private void restorePadding(){
        View v=inset;inset=null;
        if(v!=null&&v.getPaddingRight()==reserved)v.setPadding(v.getPaddingLeft(),v.getPaddingTop(),before,v.getPaddingBottom());
    }
    private void center(int h){
        button.setTranslationY(Math.max(0,(h-dp(44))/2f)-row.getPaddingTop());
    }
    void mount(View child,int height){
        buttonDensity=fitDensity(height);
        reserve(child);
        TextView b=new TextView(row.getContext());button=b;
        b.setText("回复");b.setGravity(Gravity.CENTER);b.setSingleLine(true);b.setIncludeFontPadding(false);
        b.setTypeface(Typeface.create("sans-serif-medium",Typeface.NORMAL));
        styleButton(b);
        b.setOnClickListener(v->tap());
        center(height);row.addView(b,buttonParams());
    }
    private void styleButton(TextView b){
        b.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,14*buttonDensity);
        b.setTextColor(0xff063829);b.setFilterTouchesWhenObscured(true);b.setFocusable(true);
        GradientDrawable pill=new GradientDrawable();pill.setCornerRadius(dp(19));pill.setColor(0xff59e1a4);
        RippleDrawable touch=new RippleDrawable(ColorStateList.valueOf(0x33002116),pill,null);
        b.setBackground(new InsetDrawable(touch,dp(2),dp(5),dp(2),dp(5)));
        b.setPadding(0,0,0,0);
    }
    private FrameLayout.LayoutParams buttonParams(){
        FrameLayout.LayoutParams lp=new FrameLayout.LayoutParams(dp(64),dp(44),Gravity.RIGHT|Gravity.TOP);
        lp.rightMargin=dp(12);
        return lp;
    }
    private void tap(){
        if(ended||button==null||!button.isEnabled())return;
        ReplyOrientation.Ticket ticket=null;boolean dispatched=false;
        try{
            Context c=row.getContext();
            boolean panel=ShadeRows.visible(row);
            boolean pinned=Boolean.TRUE.equals(get(row,"isPinned"));
            if(!row.isShown()||!enabled(c)||(!panel&&!pinned)
                    ||get(row,"getPrivateLayout")!=get(row,"getShowingLayout"))return;
            StatusBarNotification sb=current();
            if(!accepts(sb)||!sb.getKey().equals(key))return;
            String pkg=sb.getPackageName();
            if(!safeScreen(pkg))return;
            Display display=row.getDisplay();
            int inset=0;
            try{
                WindowInsets wi=row.getRootWindowInsets();
                if(wi!=null)inset=wi.getInsetsIgnoringVisibility(WindowInsets.Type.displayCutout()).top;
            }catch(RuntimeException ignored){}
            Plan b=screen(pkg,display,row.getResources().getDisplayMetrics().densityDpi,row.getWidth(),inset);
            if(b==null)return;
            button.setEnabled(false);
            Bundle launch=launchOptions(c,b);
            // Dispatch only the original activity action, never extras, text, or a RemoteInput.
            if(!b.matches(display))return;
            ticket=ReplyOrientation.arm(c,b);
            if(ticket==null)return;
            if(panel&&!ShadeRows.collapse(c))android.util.Log.w("QingHui","panel collapse unavailable");
            sb.getNotification().contentIntent.send(c,0,null,null,null,null,launch);
            new ReplyLink(c,ticket,signal(b).putExtra("session",ticket.endpoint())).connect();
            dispatched=true;
            android.util.Log.i("QingHui","reply "+b.w()+"x"+b.h());
            // Unpin just this heads-up presentation. Do not cancel the underlying notification.
            if(pinned)try{
                Object manager=read(row,"mHeadsUpManager");
                manager.getClass().getMethod("removeNotification",String.class,String.class,boolean.class)
                        .invoke(manager,key,"reply button",true);
            }catch(Throwable ignored){}
        }catch(Throwable ignored){android.util.Log.w("QingHui","reply unavailable");}
        finally{if(!dispatched&&ticket!=null)ticket.end();finish();}
    }
    // Set both the source rectangle and the vendor's initial scale before sending the
    // notification's activity token. Suppress only this launch's application animation.
    static Bundle launchOptions(Context c,Box goal){
        ActivityOptions o=ActivityOptions.makeCustomAnimation(c,0,0);
        o.setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED);
        Box first=initial(goal);
        o.setLaunchBounds(new Rect(first.l,first.t,first.r,first.b));
        try{
            ActivityOptions.class.getMethod("setLaunchWindowingMode",int.class).invoke(o,5);
            Object vendor=ActivityOptions.class.getMethod("getActivityOptionsInjector").invoke(o);
            vendor.getClass().getMethod("setFreeformScale",float.class).invoke(vendor,.70f);
            vendor.getClass().getMethod("setNormalFreeForm",boolean.class).invoke(vendor,true);
        }catch(Throwable ignored){} // Standard bounds remain valid if the vendor API changes.
        Bundle launch=o.toBundle();
        launch.putInt("android.activity.windowingMode",5);
        return launch;
    }
    static Intent signal(Box b){
        return new Intent(ACTION).setComponent(RECEIVER).addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            .putExtra("at",SystemClock.elapsedRealtime()).putExtra("rect",encode(b));
    }
    public void onViewAttachedToWindow(View v){}
    public void onViewDetachedFromWindow(View v){try{main.post(this::finish);}catch(Throwable ignored){}}
    void finish(){
        if(ended)return;ended=true;
        try{main.removeCallbacksAndMessages(null);if(active.get(row)==this)active.remove(row);}catch(Throwable ignored){}
        try{row.removeOnAttachStateChangeListener(this);}catch(Throwable ignored){}
        try{if(button!=null){button.setOnClickListener(null);if(button.getParent()==row)row.removeView(button);}}catch(Throwable ignored){}
        try{restorePadding();}catch(Throwable ignored){}
        button=null;key=null;
    }
}
