package io.github.hyperisland.quickreply;

import android.app.UiAutomation;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.view.accessibility.AccessibilityEvent;
import android.os.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

// One bounded, explicitly enabled reply session. One editor activation. No text entry or screenshots.
final class SendClick {
    private static boolean name(CharSequence s){
        if(s==null||s.length()>12)return false;
        String t=s.toString().trim();
        return "发送".equals(t)||"發送".equals(t)||"Send".equalsIgnoreCase(t)||"Enviar".equalsIgnoreCase(t);
    }
    static boolean inputClick(AccessibilityEvent e){
        if(e==null||e.getEventType()!=AccessibilityEvent.TYPE_VIEW_CLICKED||e.isPassword())return false;
        if(!Geometry.TARGET.contentEquals(e.getPackageName()==null?"":e.getPackageName()))return false;
        return String.valueOf(e.getClassName()).endsWith("EditText");
    }
    static boolean matches(AccessibilityEvent e){
        if(e==null||e.getEventType()!=AccessibilityEvent.TYPE_VIEW_CLICKED
           ||!Geometry.TARGET.contentEquals(e.getPackageName()==null?"":e.getPackageName())||e.isPassword())return false;
        String type=String.valueOf(e.getClassName());
        // Some client builds expose a labelled custom send control. Never inspect a TextView's body.
        if("android.widget.TextView".equals(type)||"android.view.View".equals(type))return name(e.getContentDescription());
        if(!("android.widget.Button".equals(type)||type.endsWith(".Button")||type.endsWith("SendButton")
                ||"android.widget.ImageButton".equals(type)))return false;
        return name(e.getContentDescription())||(e.getText().size()==1&&name(e.getText().get(0)));
    }
    static String listen(final java.io.BufferedReader channel,BoxAgent.Windows windows,int id){
        HandlerThread thread=new HandlerThread("IslandReply");
        thread.start();UiAutomation ua=null;
        final AtomicReference<String> outcome=new AtomicReference<>("ENDED");
        final CountDownLatch stop=new CountDownLatch(1);
        final Semaphore keyboard=new Semaphore(0);
        final ReplyFocus focus=new ReplyFocus();
        Thread cancel=new Thread(()->{
            try{channel.readLine();}catch(Exception ignored){}finally{stop.countDown();}
        });
        cancel.setDaemon(true);cancel.start();
        Thread sizing=new Thread(()->{
            String reason;
            try{reason=SizeLock.hold(windows,id,stop,keyboard,focus.aligned);}
            catch(Throwable ignored){reason="UNSIZED";}
            if(stop.getCount()>0)outcome.compareAndSet("ENDED",reason);
            stop.countDown();
        },"ReplyLayout");
        sizing.setDaemon(true);sizing.start();
        try{
            Class<?> iface=Class.forName("android.app.IUiAutomationConnection");
            Object conn=Class.forName("android.app.UiAutomationConnection").getConstructor().newInstance();
            ua=UiAutomation.class.getConstructor(Looper.class,iface).newInstance(thread.getLooper(),conn);
            UiAutomation.class.getMethod("connectWithTimeout",int.class,long.class).invoke(ua,UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES,2500L);
            AccessibilityServiceInfo info=ua.getServiceInfo();
            if(info==null)throw new IllegalStateException();
            info.eventTypes=AccessibilityEvent.TYPE_VIEW_CLICKED;
            info.packageNames=new String[]{Geometry.TARGET};info.flags=0;info.notificationTimeout=0;
            ua.setServiceInfo(info);
            long start=SystemClock.uptimeMillis();
            ua.setOnAccessibilityEventListener(e->{
                try{
                    if(e.getEventTime()<start||stop.getCount()==0)return;
                    focus.cancel();
                    if(matches(e)){outcome.set("SEND_CLICK");stop.countDown();return;}
                    if(inputClick(e))keyboard.release();
                }
                catch(RuntimeException ignored){}
            });
            RootWindow.say("WATCHING");
            final UiAutomation connected=ua;
            Thread opener=new Thread(()->focus.request(connected,windows,id,stop,keyboard),"ReplyFocus");
            opener.setDaemon(true);opener.start();
        }catch(Throwable failure){
            RootWindow.say("NO_EVENTS");
        }
        try{
            stop.await(90,TimeUnit.SECONDS);
            stop.countDown();
            String result=outcome.get();
            if("SEND_CLICK".equals(result)||"UNSIZED".equals(result)){
                if(!windows.sameDisplay())return "STALE";
                String closed=RootWindow.close(id);
                return "UNSIZED".equals(result)&&"CLOSED".equals(closed)?"LIMIT_CLOSED":closed;
            }
            return result;
        }catch(Throwable failure){return "CHECK";}
        finally{
            focus.cancel();
            try{if(ua!=null){ua.setOnAccessibilityEventListener(null);UiAutomation.class.getMethod("disconnect").invoke(ua);}}catch(Throwable ignored){}
            thread.quitSafely();
        }
    }
}
