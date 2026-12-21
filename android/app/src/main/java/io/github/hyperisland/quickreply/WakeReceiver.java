package io.github.hyperisland.quickreply;

import android.content.*;
import android.content.pm.PackageManager;
import android.os.*;
import java.util.concurrent.atomic.AtomicBoolean;

// Manifest protected by STATUS_BAR_SERVICE. No message content, notification object or launch intent enters the app.
public final class WakeReceiver extends BroadcastReceiver {
    public static void sync(Context c){
        try{
            // 以「总开关 + 至少一个可用应用」决定组件是否启用；逐应用白名单在 deliver 里再校验一次。
            QuickReplyPolicy.loadFromApp(c);
            boolean any=QuickReplyPolicy.enabled()
                    &&(QuickReplyPolicy.wechatAllowed()||!QuickReplyPolicy.packages().isEmpty());
            PackageManager pm=c.getPackageManager();
            ComponentName receiver=new ComponentName(c,WakeReceiver.class);
            int next=any&&Bridge.permitted(c)?
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED:PackageManager.COMPONENT_ENABLED_STATE_DISABLED;
            int current=pm.getComponentEnabledSetting(receiver);
            if(next!=current&&!(current==0&&next==PackageManager.COMPONENT_ENABLED_STATE_DISABLED))
                pm.setComponentEnabledSetting(receiver,next,PackageManager.DONT_KILL_APP);
        }catch(RuntimeException ignored){}
    }
    static boolean recent(long posted,long now){
        return posted>0&&posted<=now&&now-posted<=3500;
    }
    private static long last;
    @Override public void onReceive(Context c,Intent i){
        PendingResult result=goAsync();
        AtomicBoolean done=new AtomicBoolean();
        Runnable finish=()->{if(done.compareAndSet(false,true)&&result!=null)result.finish();};
        if(!deliver(c,i,finish))finish.run();
    }
    static boolean deliver(Context c,Intent i,Runnable finish){
        if(i==null||!ReplyBanner.ACTION.equals(i.getAction()))return false;
        long at=i.getLongExtra("at",0);
        QuickReplyPolicy.loadFromApp(c);
        Geometry.Box b=Geometry.parseBanner(i.getStringExtra("rect"));
        // 逐应用开关：包名随计划一起传过来，再按三层策略复核一次。
        String pkg=b instanceof Geometry.Plan?((Geometry.Plan)b).pkg:null;
        if(b==null||!recent(at,SystemClock.elapsedRealtime())||at<=last||Bridge.busy
            ||!QuickReplyPolicy.enabled()||!QuickReplyPolicy.allowed(pkg)||!Bridge.permitted(c)
            ||!Bridge.unlocked(c)||!Bridge.currentDisplay(c,b))return false;
        Geometry.TARGET=pkg;
        last=at;
        android.util.Log.i("QingHui","window ACCEPT");
        Context app=c.getApplicationContext();
        Bridge.ui.postDelayed(finish,7600);
        ResultReceiver session=i.getParcelableExtra("session",ResultReceiver.class);
        Bridge.start(app,"open",b,session,code->{
            android.util.Log.i("QingHui","window "+code);
            if("CLOSED".equals(code)||"NO_EVENTS".equals(code)||"CHECK".equals(code)||"UNSIZED".equals(code)
                    ||"ALIGNED".equals(code)||"LOCK_LIMIT".equals(code)||"STALE".equals(code)||"LIMIT_CLOSED".equals(code)){
                SharedPreferences.Editor ed=Bridge.prefs(app).edit().putString("last","ALIGNED".equals(code)?"已核对小窗尺寸 "+b.w()+" × "+b.h()+" 像素":Bridge.message(code));
                ed.apply();
            }
            if("DENIED".equals(code))sync(app);
            if(!"LINK".equals(code)&&!"WATCHING".equals(code)){
                Bridge.ui.removeCallbacks(finish);finish.run();
            }
        });
        return true;
    }
}
