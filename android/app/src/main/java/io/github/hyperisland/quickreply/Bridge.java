package io.github.hyperisland.quickreply;
import android.content.*;
import android.os.*;
import java.util.concurrent.*;
import java.io.*;
import java.util.concurrent.atomic.AtomicInteger;

final class Bridge {
    interface Done {void result(String code);}
    static final Handler ui=new Handler(Looper.getMainLooper());
    static final ExecutorService queue=Executors.newCachedThreadPool();
    static final ScheduledExecutorService timer=Executors.newSingleThreadScheduledExecutor();
    static final AtomicInteger generation=new AtomicInteger();
    static volatile boolean busy;
    static volatile PrintWriter watcher;
    static SharedPreferences prefs(Context c){return c.getSharedPreferences("window",0);}
    static boolean permitted(Context c){return prefs(c).getBoolean("su_verified",false);}
    static boolean unlocked(Context c){
        android.app.KeyguardManager k=c.getSystemService(android.app.KeyguardManager.class);
        return k!=null&&!k.isKeyguardLocked()&&!k.isDeviceLocked()&&c.getSystemService(PowerManager.class).isInteractive();
    }
    static boolean currentDisplay(Context c,Geometry.Box b){
        if(!Geometry.banner(b))return false;
        try{
            android.view.Display d=c.getSystemService(android.hardware.display.DisplayManager.class).getDisplay(0);
            return ((Geometry.Plan)b).matches(d);
        }catch(RuntimeException ignored){return false;}
    }

    static void stopWatch(){
        generation.incrementAndGet();
        PrintWriter x=watcher;watcher=null;
        if(x!=null)queue.execute(()->x.println("STOP"));
    }
    static boolean allowed(Context c,int ticket,Geometry.Box b){
        // 开关一律以 QuickReplyPolicy 为准（三层闸门），不再看旧的自有 prefs。
        String pkg=b instanceof Geometry.Plan?((Geometry.Plan)b).pkg:null;
        return generation.get()==ticket&&QuickReplyPolicy.allowed(pkg)&&unlocked(c)&&currentDisplay(c,b);
    }
    static String command(String apk,String mode){
        if(!apk.matches("/data/app/[A-Za-z0-9_~./=+-]+/base[.]apk")||apk.contains("..")
                ||!mode.matches("probe|open"))throw new IllegalArgumentException();
        return "CLASSPATH='"+apk+"' exec /system/bin/app_process /system/bin io.github.hyperisland.quickreply.RootWindow "+mode;
    }
    static void start(Context c,String mode,Done cb){start(c,mode,null,cb);}
    static void start(Context c,String mode,Geometry.Box b,Done cb){start(c,mode,b,null,cb);}
    static void start(Context c,String mode,Geometry.Box b,ResultReceiver session,Done cb){
        if(mode.equals("open")&&!Geometry.banner(b)){cb.result("SCREEN");return;}
        if(busy){cb.result("BUSY");return;}
        Context app=c.getApplicationContext();
        boolean grant="probe".equals(mode);
        if(!grant&&!permitted(app)){cb.result("DENIED");return;}
        if(!grant&&(!unlocked(app)||!currentDisplay(app,b))){cb.result("SCREEN");return;}
        stopWatch();busy=true;
        int ticket=generation.get();
        queue.execute(()->launch(app,mode,cb,ticket,b,session));
    }
    private static void finish(Context c,Done cb,String status){
        ui.post(()->{
            busy=false;
            SharedPreferences.Editor ed=prefs(c).edit().putString("last",message(status));
            if("GRANTED".equals(status))ed.putBoolean("su_verified",true);
            if("DENIED".equals(status))ed.putBoolean("su_verified",false);

            ed.apply();cb.result(status);
        });
    }
    private static void launch(Context ctx,String mode,Done cb,int ticket,Geometry.Box b,ResultReceiver session){
        boolean reported=false;
        java.lang.Process child=null;ScheduledFuture<?> limit=null;
        String status="DENIED";
        PrintWriter writer=null;
        try{
            String cmd=command(ctx.getPackageCodePath(),mode);
            if(!"probe".equals(mode))android.util.Log.i("QingHui","window START");
            final java.lang.Process proc=new ProcessBuilder("su","-c",cmd).redirectErrorStream(true).start();
            child=proc;
            limit=timer.schedule(()->{try{proc.destroyForcibly();}catch(Exception ignored){}},
                    "probe".equals(mode)?35:18,TimeUnit.SECONDS);
            writer=new PrintWriter(proc.getOutputStream(),true);
            if(mode.equals("open"))writer.println(Geometry.encode(b));
            try(BufferedReader br=new BufferedReader(new InputStreamReader(proc.getInputStream()))){
                String line;
                while((line=br.readLine())!=null){
                    if(!line.startsWith("YIN "))continue;
                    String code=line.substring(4);
                    if(code.equals("CONFIRM")){
                        android.util.Log.i("QingHui","window READY");
                        writer.println(allowed(ctx,ticket,b)?"GO":"STOP");continue;
                    }
                    if(code.matches("LINK [1-9][0-9]{0,8}")){
                        boolean allowedNow=allowed(ctx,ticket,b);
                        if(allowedNow){
                            watcher=writer;
                            if(session!=null)try{session.send(Integer.parseInt(code.substring(5)),null);}catch(RuntimeException ignored){}
                        }
                        writer.println(allowedNow?"WATCH":"STOP");
                        limit.cancel(false);
                        limit=timer.schedule(()->{try{proc.destroyForcibly();}catch(Exception ignored){}},100,TimeUnit.SECONDS);
                        reported=true;finish(ctx,cb,"LINK");continue;
                    }
                    if(reported){
                        if(code.equals("EDITOR_TAP")||code.equals("EDITOR_FOCUS")){
                            android.util.Log.i("QingHui","window "+code);continue;
                        }
                        if(code.matches("CLOSED|CHECK|NO_EVENTS|LIMIT_CLOSED|ENDED|WATCHING|ALIGNED|UNSIZED|MOVED|STALE|SIZE_FIXED|LOCK_LIMIT|ERROR"))
                            ui.post(()->{if(allowed(ctx,ticket,b))cb.result(code);});
                    }else if(code.matches("[A-Z_]{2,20}")){status=code;break;}
                }
            }
        }catch(Exception ignored){}
        finally{
            if(session!=null)try{session.send(0,null);}catch(RuntimeException ignored){}
            if(limit!=null)limit.cancel(false);
            if(watcher==writer)watcher=null;
            if(writer!=null)writer.close();
            if(child!=null)child.destroy();
            if(!reported)finish(ctx,cb,status);
        }
    }
    static String message(String s){
        switch(s){
            case "GRANTED":return "Root 已验证";
            case "LINK":return "已定位小窗";
            case "CLOSED":return "会话已结束";
            case "NO_EVENTS":return "未连接发送按钮事件";
            case "ALIGNED":return "小窗尺寸已核对";
            case "LIMIT_CLOSED":case "UNSIZED":case "LOCK_LIMIT":return "系统限制了窗口尺寸";
            case "SCREEN":return "请解锁并在屏幕方向稳定后重试";
            case "DENIED":return "请在 KernelSU 中允许轻回使用 Root";
            case "NO_FOCUS":case "STALE":return "窗口焦点已变化";
            case "NO_WINDOW":return "未找到可用的小窗";
            case "CHECK":return "未确认窗口状态";
            default:return "未完成，请检查 Root 和窗口状态";
        }
    }
}
