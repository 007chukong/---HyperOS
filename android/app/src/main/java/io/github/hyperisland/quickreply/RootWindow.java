package io.github.hyperisland.quickreply;

import android.app.*;
import android.content.ComponentName;
import android.graphics.Rect;
import android.os.*;
import java.util.*;
import java.io.*;
import static io.github.hyperisland.quickreply.Geometry.*;
import static io.github.hyperisland.quickreply.BoxAgent.*;

// Started from the installed read-only APK. No socket, remote Binder or writable helper file.
public final class RootWindow {
    static void say(String value){System.out.println("YIN "+value);System.out.flush();}
    static Object task(int id,int mode)throws Exception{
        Class<?> api=Class.forName("android.app.ActivityTaskManager");
        Object manager=api.getMethod("getInstance").invoke(null);
        List<?> tasks=(List<?>)api.getMethod("getTasks",int.class).invoke(manager,40);
        Object chosen=null;
        for(Object t:tasks){
            Class<?> type=t.getClass();
            ComponentName name=(ComponentName)type.getField("topActivity").get(t);
            if(name==null||!TARGET.equals(name.getPackageName()))continue;
            if(type.getField("userId").getInt(t)!=0||type.getField("displayId").getInt(t)!=0
                    ||!type.getField("isVisible").getBoolean(t)||!type.getField("isFocused").getBoolean(t))continue;
            if(id>0&&type.getField("taskId").getInt(t)!=id)continue;
            if(((Number)type.getMethod("getWindowingMode").invoke(t)).intValue()!=mode)continue;
            if(chosen!=null)return null;chosen=t;
        }
        return chosen;
    }
    // Unlike ActivityTaskManager.resizeTask this does not request a new shell resize transition.
    static void setTaskBounds(int id,Box b)throws Exception{
        Object current=task(id,5);
        if(current==null)return;
        Class<?> tokenType=Class.forName("android.window.WindowContainerToken");
        Object token=current.getClass().getMethod("getToken").invoke(current);
        if(token==null)return;
        Class<?> trans=Class.forName("android.window.WindowContainerTransaction");
        Object op=trans.getConstructor().newInstance();
        trans.getMethod("setBounds",tokenType,Rect.class).invoke(op,token,new Rect(b.l,b.t,b.r,b.b));
        Class<?> org=Class.forName("android.window.WindowOrganizer");
        org.getMethod("applyTransaction",trans).invoke(org.getConstructor().newInstance(),op);
    }
    private static void sendTransaction(Object t,boolean back,Box goal)throws Exception{
        Class<?> tokenType=Class.forName("android.window.WindowContainerToken");
        Object token=t.getClass().getMethod("getToken").invoke(t);
        if(token==null)throw new IllegalStateException();
        Class<?> trans=Class.forName("android.window.WindowContainerTransaction");
        Object op=trans.getConstructor().newInstance();
        if(back){
            trans.getMethod("setAlwaysOnTop",tokenType,boolean.class).invoke(op,token,false);
            trans.getMethod("setWindowingMode",tokenType,int.class).invoke(op,token,0);
            trans.getMethod("setBounds",tokenType,Rect.class).invoke(op,token,null);
            trans.getMethod("reorder",tokenType,boolean.class).invoke(op,token,false);
        }else{
            trans.getMethod("setWindowingMode",tokenType,int.class).invoke(op,token,5);
            Box first=initial(goal);
            trans.getMethod("setBounds",tokenType,Rect.class).invoke(op,token,new Rect(first.l,first.t,first.r,first.b));
        }
        Class<?> org=Class.forName("android.window.WindowOrganizer");
        org.getMethod("applyTransaction",trans).invoke(org.getConstructor().newInstance(),op);
    }
    // The existing reply process handles the click, without an extra su startup or in-app prompt.
    static String close(int id)throws Exception{
        Object current=task(id,5);
        if(current==null)return "STALE";
        sendTransaction(current,true,null);
        // Only verification is delayed. No keypress, swipe, task removal or process termination.
        Thread.sleep(310);
        if(task(id,5)!=null||task(id,1)!=null)return "CHECK";
        return "CLOSED";
    }
    private static String execute(String[] args)throws Exception{
        if(android.os.Process.myUid()!=0||args.length!=1)return "DENIED";
        if("probe".equals(args[0]))return "GRANTED";
        if(!"open".equals(args[0]))return "ERROR";
        BufferedReader in=new BufferedReader(new InputStreamReader(System.in));
        Plan goal=parseBanner(in.readLine());
        if(goal==null)return "SCREEN";
        // 目标包名来自 SystemUI 侧已校验过的计划；后续所有窗口/无障碍判断都以它为准。
        TARGET=goal.pkg;
        Windows windows=new Windows(goal);
        if(!windows.sameDisplay())return "SCREEN";
        say("CONFIRM");if(!"GO".equals(in.readLine()))return "SCREEN";
        int bound=-1;
        for(int i=0;i<32;i++){
            if(!windows.sameDisplay())return "STALE";
            Object focus=task(bound,5);
            if(focus!=null){
                int id=focus.getClass().getField("taskId").getInt(focus);
                if(id<=0)return "STALE";
                say("LINK "+id);
                if(!"WATCH".equals(in.readLine()))return "ENDED";
                return SendClick.listen(in,windows,id);
            }
            // Only convert the focused owner-user activity following the verified native reply action.
            if(i>=12&&bound<0){
                Object full=task(-1,1);
                if(full!=null){
                    int id=full.getClass().getField("taskId").getInt(full);
                    if(id<=0)return "STALE";
                    Object checked=task(id,1);
                    if(checked!=null&&windows.sameDisplay()){bound=id;sendTransaction(checked,false,goal);}
                }
            }
            Thread.sleep(i<10?22:85);
        }
        return "NO_WINDOW";
    }
    public static void main(String[] args){
        Thread limit=new Thread(()->{
            try{Thread.sleep(115000);}catch(Exception ignored){}
            System.exit(2);
        });limit.setDaemon(true);limit.start();
        try{
            if(Looper.getMainLooper()==null)Looper.prepareMainLooper();
            say(execute(args));
        }catch(Throwable failure){say("ERROR");}
        finally{System.exit(0);}
    }
}
