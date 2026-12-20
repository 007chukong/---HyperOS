package io.github.hyperisland.quickreply;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.graphics.Rect;
import android.os.*;
import java.lang.reflect.Method;
import static io.github.hyperisland.quickreply.Geometry.*;

// Scoped to the shell object in SystemUI, before it creates an orientation transition.
// No change to app orientation, the system's rotation policy, or gesture handling.
final class ReplyOrientation {
    static final String SHELL="com.android.wm.shell.multitasking.";
    static final String OWNER=SHELL+"miuifreeform.MiuiFreeformModeAnimation";
    static final String INFO=SHELL+"common.taskmanager.MiuiFreeformModeTaskInfo";
    static final String START="startFreeformOrientationChangeShellTransition";
    static final int TIMEOUT=3200,MAX=90000;
    static volatile Ticket current;
    final Method taskId,taskInfo,pkg,bounds,baseBounds,landscape,pinned;
    final Method transition;

    ReplyOrientation(ClassLoader loader)throws Exception{
        Class<?> info=Class.forName(INFO,false,loader);
        Class<?> owner=Class.forName(OWNER,false,loader);
        transition=owner.getDeclaredMethod(START,info);
        if(transition.getReturnType()!=void.class)throw new NoSuchMethodException();
        taskId=info.getMethod("getTaskId");
        taskInfo=info.getMethod("getTaskInfo");
        pkg=info.getMethod("getPackageName");
        bounds=info.getMethod("getBounds");
        baseBounds=info.getMethod("getTaskBounds");
        landscape=info.getMethod("isLandscapeFreeform");
        pinned=info.getMethod("isInPinMode");
    }
    static final class Ticket extends ResultReceiver{
        final long start;
        final Context app;
        final int rotation;
        final Plan goal;
        volatile int id;
        volatile ReplyLink link;
        Ticket(Context c,long now,Plan goal){
            super(null);
            app=c.getApplicationContext();start=now;
            this.rotation=goal.rotation;this.goal=goal;
        }
        boolean active(long now){
            long age=now-start;
            return current==this&&age>=0&&age<=(id>0?MAX:TIMEOUT);
        }
        @Override protected void onReceiveResult(int code,Bundle bundle){
            try{
                if(current!=this)return;
                if(code<=0||!active(SystemClock.elapsedRealtime())){end();return;}
                if(id==0)id=code;
                else if(id!=code)end();
            }catch(Throwable ignored){}
        }
        ResultReceiver endpoint(){
            // Expose only the platform receiver binder across the process boundary.
            Parcel p=Parcel.obtain();
            try{writeToParcel(p,0);p.setDataPosition(0);return ResultReceiver.CREATOR.createFromParcel(p);}
            finally{p.recycle();}
        }
        void end(){if(current==this)current=null;ReplyLink l=link;if(l!=null)l.release();}
    }
    static Ticket arm(Context c,Plan goal){
        if(goal==null)return null;
        Ticket ticket=new Ticket(c,SystemClock.elapsedRealtime(),goal);
        Ticket old=current;
        current=ticket;if(old!=null)old.end();return ticket;
    }
    static boolean target(Ticket t,long now,int id,String name,int user,int display,
            boolean unchanged,boolean pin,boolean wantLandscape,Rect rect){
        if(t==null||!t.active(now)||id<=0||(t.id>0&&t.id!=id)||!t.goal.pkg.equals(name)
                ||user!=0||display!=0||!unchanged||pin||wantLandscape||rect==null)return false;
        Box raw=initial(t.goal);
        return new Box(rect.left,rect.top,rect.right,rect.bottom).near(raw,2);
    }
    boolean skip(Object info){
        Ticket t=current;long now=SystemClock.elapsedRealtime();
        if(t==null||!t.active(now)||info==null)return false;
        try{
            int id=(Integer)taskId.invoke(info);
            if((t.id>0&&t.id!=id)||!t.goal.pkg.equals(pkg.invoke(info)))return false;
            Object task=taskInfo.invoke(info);
            if(task==null)return false;
            Class<?> type=task.getClass();
            int user=type.getField("userId").getInt(task),display=type.getField("displayId").getInt(task);
            if(type.getField("taskId").getInt(task)!=id||(Integer)type.getMethod("getWindowingMode").invoke(task)!=5)return false;
            android.view.Display panel=t.app.getSystemService(DisplayManager.class).getDisplay(0);
            boolean unchanged=t.goal.matches(panel);
            boolean pin=(Boolean)pinned.invoke(info),wantLandscape=(Boolean)landscape.invoke(info);
            Rect r=(Rect)baseBounds.invoke(info);
            if(!target(t,now,id,t.goal.pkg,user,display,unchanged,pin,wantLandscape,r)
                    &&!target(t,now,id,t.goal.pkg,user,display,unchanged,pin,wantLandscape,(Rect)bounds.invoke(info)))return false;
            if(!t.active(SystemClock.elapsedRealtime())||(t.id>0&&id!=t.id))return false;
            android.util.Log.i("QingHui","orientation kept");
            return true;
        }catch(Throwable ignored){return false;}
    }
}
