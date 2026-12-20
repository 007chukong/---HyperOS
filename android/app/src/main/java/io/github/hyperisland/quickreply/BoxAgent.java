package io.github.hyperisland.quickreply;

import android.graphics.Rect;
import android.os.SystemClock;
import java.io.*;
import java.util.concurrent.*;
import static io.github.hyperisland.quickreply.Geometry.*;

// Window geometry only. The physical input frame includes the vendor's freeform scale.
final class BoxAgent {
    static final class Sample {
        Box touch;
        boolean multiple,mini;
        void input(String line){
            // 只接受本次目标 APP 的输入通道；TARGET 由本次会话的回复计划携带。
            String target=TARGET;
            if(!line.contains(target+"/")||line.contains("NO_INPUT_CHANNEL")
                ||!pattern().matcher(line).find())return;
            Box b=frame(line);
            if(b==null||!b.valid())return;
            if(line.contains("NOT_FOCUSABLE"))mini=true;
            if(touch!=null&&!b.near(touch,0))multiple=true;
            touch=b;
        }
        Box result(){return multiple||mini?null:touch;}
    }
    private static final ScheduledExecutorService clock=Executors.newSingleThreadScheduledExecutor();
    static Box physical()throws Exception{
        Sample sample=new Sample();
        java.lang.Process p=new ProcessBuilder("/system/bin/dumpsys","input").redirectErrorStream(true).start();
        ScheduledFuture<?> deadline=clock.schedule(()->{try{p.destroyForcibly();}catch(Exception ignored){}},1200,TimeUnit.MILLISECONDS);
        try(BufferedReader br=new BufferedReader(new InputStreamReader(p.getInputStream()))){
            String l;while((l=br.readLine())!=null)sample.input(l);
            return p.waitFor(1,TimeUnit.SECONDS)&&p.exitValue()==0?sample.result():null;
        }finally{deadline.cancel(false);p.destroy();}
    }
    static class Windows {
        final Plan goal;
        // Only the two matching measurements from the current alignment may be
        // reused. The editor still checks the input surface again before a tap.
        private static final class VerifiedFrame {
            final int id;
            final Box raw,visible;
            final long at;
            VerifiedFrame(int id,Box raw,Box visible,long at){
                this.id=id;this.raw=raw;this.visible=visible;this.at=at;
            }
        }
        private volatile VerifiedFrame verified;
        Box recentFrame(int id,Box raw,long now){
            VerifiedFrame v=verified;
            if(v==null||v.id!=id||now<v.at||now-v.at>150||!v.raw.near(raw,0))return null;
            return v.visible;
        }
        static long settleDelay(long elapsed){
            // Count time spent measuring towards the spacing between successive samples.
            return Math.max(28L,95L-Math.max(0L,elapsed));
        }
        Windows(Plan goal){
            if(goal==null)throw new IllegalArgumentException();
            this.goal=goal;
        }
        // Query logical dimensions, including resolution overrides. No sysprops,
        // resolution writes or app-specific density assumptions are needed.
        boolean sameDisplay(){
            try{
                Class<?> manager=Class.forName("android.hardware.display.DisplayManagerGlobal");
                Object instance=manager.getMethod("getInstance").invoke(null);
                Object info=manager.getMethod("getDisplayInfo",int.class).invoke(instance,0);
                if(info!=null){
                    Class<?> type=info.getClass();
                    return goal.matches(type.getField("logicalWidth").getInt(info),
                            type.getField("logicalHeight").getInt(info),type.getField("rotation").getInt(info));
                }
            }catch(Throwable ignored){}
            try{
                Class<?> g=Class.forName("android.view.WindowManagerGlobal");
                Object service=g.getMethod("getWindowManagerService").invoke(null);
                Class<?> wm=Class.forName("android.view.IWindowManager");
                android.graphics.Point p=new android.graphics.Point();
                wm.getMethod("getBaseDisplaySize",int.class,android.graphics.Point.class).invoke(service,0,p);
                int r=(Integer)wm.getMethod("getDefaultDisplayRotation").invoke(service);
                return (r&1)==0?goal.matches(p.x,p.y,r):goal.matches(p.y,p.x,r);
            }catch(Throwable ignored){return false;}
        }
        private Object manager;
        private Class<?> api;
        private void connect()throws Exception{
            if(manager!=null)return;
            api=Class.forName("android.app.ActivityTaskManager");
            manager=api.getMethod("getInstance").invoke(null);
        }
        boolean focused(int id)throws Exception{return sameDisplay()&&RootWindow.task(id,5)!=null;}
        Box bounds(int id)throws Exception{
            connect();
            Rect r=(Rect)api.getMethod("getTaskBounds",int.class).invoke(manager,id);
            if(r==null||r.isEmpty())return null;
            return new Box(r.left,r.top,r.right,r.bottom);
        }
        float scale(int id){
            try{
                Class<?> mi=Class.forName("miui.app.MiuiFreeFormManager");
                Object stack=mi.getMethod("getFreeFormStackInfoByStackId",int.class).invoke(null,id);
                if(stack==null)return 0;
                Class<?> k=stack.getClass();
                if(k.getField("stackId").getInt(stack)!=id||k.getField("userId").getInt(stack)!=0
                    ||!TARGET.equals(k.getField("packageName").get(stack))||k.getField("inPinMode").getBoolean(stack))return 0;
                float scale=k.getField("freeFormScale").getFloat(stack);
                return scale>=.34f&&scale<=1.01f?scale:0;
            }catch(Throwable ignored){return 0;}
        }
        Box touch()throws Exception{return logical(physical(),goal);}
        void resize(int id,Box b)throws Exception{
            if(!sameDisplay()||!b.valid()||b.l!=goal.l||b.t!=goal.t||b.w()<Math.max(1,goal.w()-3)||b.w()>Math.round(goal.w()/.34f)+3||b.h()<Math.max(1,goal.h()-3)||b.h()>Math.round(goal.h()/.34f)+3||b.h()>=b.w())return;
            RootWindow.setTaskBounds(id,b);
        }
        static Box correction(Box goal,Box raw,Box visible,float ratio,int repeats){
            if(!banner(goal)||raw==null||visible==null||exact(goal,visible))return null;
            Box intended=scaled(goal,ratio);
            if(intended!=null){
                int dx=Math.abs(Math.round(raw.w()*ratio)-visible.w());
                int dy=Math.abs(Math.round(raw.h()*ratio)-visible.h());
                if(dx>2||dy>2){
                    // Distrust a transitional input transform. A stable mismatch gets a
                    // fresh measurement only if it is also a coherent, uniform scale.
                    if(repeats<3)return null;
                    return refine(goal,raw,visible);
                }
                if(raw.w()!=intended.w()||raw.h()!=intended.h()){
                    if(Math.abs(raw.w()-intended.w())>2||Math.abs(raw.h()-intended.h())>2)return intended;
                }
                if(repeats<2)return null;
            }else if(repeats<2)return null;
            return refine(goal,raw,visible);
        }
        // Never declare a match from task bounds alone. Re-sample the physical frame after any correction.
        String align(int id,CountDownLatch stop)throws Exception{
            verified=null;
            int fixes=0,hits=0,misses=0,stable=0;
            Box seen=null,seenRaw=null;
            long sampled=0;
            long deadline=SystemClock.elapsedRealtime()+2100;
            for(int i=0;i<11&&SystemClock.elapsedRealtime()<deadline;i++){
                if(stop.getCount()==0)return "ENDED";
                if(i!=0&&stop.await(hits>0?settleDelay(SystemClock.elapsedRealtime()-sampled):70,TimeUnit.MILLISECONDS))return "ENDED";
                if(!focused(id)){
                    hits=stable=0;
                    if(++misses>=3)return "STALE";
                    continue;
                }
                misses=0;
                Box raw=bounds(id);
                if(raw==null||!raw.valid()){hits=stable=0;continue;}
                float ratio=scale(id);
                sampled=SystemClock.elapsedRealtime();
                Box visible=touch();
                long measured=SystemClock.elapsedRealtime();
                if(stop.getCount()==0)return "ENDED";
                if(visible==null||!raw.near(bounds(id),0)||Math.abs(ratio-scale(id))>.0001f){
                    stable=0;hits=0;continue;
                }
                stable=raw.near(seenRaw,0)&&visible.near(seen,0)?stable+1:1;
                seen=visible;seenRaw=raw;
                if(!sameDisplay())return "STALE";
                if(exact(goal,visible)){
                    if(++hits>=2&&focused(id)){
                        if(stable>=2)verified=new VerifiedFrame(id,raw,visible,measured);
                        return "ALIGNED";
                    }
                    continue;
                }
                hits=0;
                // The input surface is itself animated. A 60% transition frame must never
                // become a request to enlarge an already-correct task by 1/0.60.
                Box b=correction(goal,raw,visible,ratio,stable);
                if(b==null)continue;
                if(++fixes>4)break;
                if(stop.getCount()!=0&&focused(id))resize(id,b);
            }
            return "UNSIZED";
        }
    }
}
