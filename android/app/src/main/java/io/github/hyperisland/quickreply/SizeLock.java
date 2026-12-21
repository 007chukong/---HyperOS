package io.github.hyperisland.quickreply;

import android.os.SystemClock;
import java.util.concurrent.*;

import static io.github.hyperisland.quickreply.Geometry.*;

// One foreground task only. The binder fast path observes raw bounds and OEM scale separately.
final class SizeLock {
    static boolean changed(Box a,Box b,float sa,float sb){
        return a==null||b==null||a.w()!=b.w()||a.h()!=b.h()||Math.abs(sa-sb)>.0001f;
    }
    static String hold(BoxAgent.Windows windows,int id,CountDownLatch stop,Semaphore keyboard)throws Exception{
        return hold(windows,id,stop,keyboard,new CountDownLatch(1));
    }
    static String hold(BoxAgent.Windows windows,int id,CountDownLatch stop,Semaphore keyboard,CountDownLatch aligned)throws Exception{
        long deadline=SystemClock.elapsedRealtime()+90000;
        long lastFix=0,nextCheck=0,fastUntil=0;
        int burst=0,misses=0;
        float scale=0;
        Box raw=null;
        while(SystemClock.elapsedRealtime()<deadline){
            if(stop.getCount()==0)return "ENDED";
            long now=SystemClock.elapsedRealtime();
            boolean ime=keyboard.drainPermits()>0;
            if(ime)fastUntil=now+1200;
            Box current=windows.bounds(id);
            float ratio=windows.scale(id);
            boolean drift=changed(raw,current,scale,ratio);
            if(drift||ime||now>=nextCheck){
                if(!windows.focused(id)){
                    if(++misses>=2)return "STALE";
                    if(stop.await(120,TimeUnit.MILLISECONDS))return "ENDED";
                    nextCheck=0;continue;
                }
                misses=0;
                // Vendor scale unavailable: verify the physical surface periodically while active.
                boolean audit=ratio==0&&now>=nextCheck;
                nextCheck=now+900;
                if(drift||ime||audit){
                    // Use the same verifier for launch, task changes and IME. No speculative
                    // resize before reading the physical frame and checking the task token.
                    String outcome=windows.align(id,stop);
                    if(!"ALIGNED".equals(outcome))return outcome;
                    if(stop.getCount()==0)return "ENDED";
                    if(raw==null){RootWindow.say("ALIGNED");aligned.countDown();}
                    else if(drift){
                        if(now-lastFix>2500)burst=0;
                        if(++burst>5)return "UNSIZED";
                        lastFix=now;RootWindow.say("SIZE_FIXED");
                    }
                    raw=windows.bounds(id);scale=windows.scale(id);
                    if(raw==null)return "STALE";
                    fastUntil=SystemClock.elapsedRealtime()+1300;
                }
            }
            // An input tap wakes the verifier immediately, before the next regular sample.
            if(keyboard.tryAcquire(SystemClock.elapsedRealtime()<fastUntil?50:165,TimeUnit.MILLISECONDS))keyboard.release();
        }
        return "ENDED";
    }
}
