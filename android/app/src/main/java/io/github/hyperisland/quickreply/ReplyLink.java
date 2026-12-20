package io.github.hyperisland.quickreply;
import android.content.*;
import android.os.*;

// Created only by an explicit reply tap. All ServiceConnection state is main-thread confined.
final class ReplyLink implements ServiceConnection {
    static final ComponentName SERVICE=new ComponentName(ReplyBanner.APP,ReplyBanner.APP+".quickreply.ReplyService");
    private final Context app;
    private final ReplyOrientation.Ticket ticket;
    private final Intent signal;
    private final Handler h=new Handler(Looper.getMainLooper());
    private boolean registered,closed,fallbackSent,sent;
    ReplyLink(Context c,ReplyOrientation.Ticket t,Intent i){app=c.getApplicationContext();ticket=t;signal=i;}
    void connect(){
        ticket.link=this;
        boolean bound=false;
        registered=true;
        try{bound=app.bindService(new Intent().setComponent(SERVICE),this,Context.BIND_AUTO_CREATE);}
        catch(Throwable ignored){}
        // A failed bind can still leave a dispatcher in the long-lived SystemUI context.
        if(!bound){detach();fallback();}
        else h.postDelayed(()->{if(!sent)fallback();},1100);
        h.postDelayed(()->{if(ticket.id==0)release();},4500);
        h.postDelayed(this::release,96000);
    }
    private void fallback(){
        if(closed||fallbackSent||!ticket.active(SystemClock.elapsedRealtime()))return;
        fallbackSent=true;
        try{app.sendBroadcast(signal);}catch(Throwable ignored){}
        android.util.Log.i("QingHui","session fallback");
    }
    @Override public void onServiceConnected(ComponentName n,IBinder service){
        if(closed||sent||!SERVICE.equals(n)||!ticket.active(SystemClock.elapsedRealtime()))return;
        try{
            Message m=Message.obtain(null,1);m.setData(new Bundle(signal.getExtras()));
            new Messenger(service).send(m);sent=true;
            android.util.Log.i("QingHui","session bound");
        }catch(Throwable ignored){fallback();}
    }
    @Override public void onServiceDisconnected(ComponentName n){if(!sent)fallback();release();}
    @Override public void onBindingDied(ComponentName n){onServiceDisconnected(n);}
    @Override public void onNullBinding(ComponentName n){onServiceDisconnected(n);}
    private void detach(){
        if(!registered)return;
        registered=false;
        try{app.unbindService(this);}catch(Throwable ignored){}
    }
    void release(){
        if(Looper.myLooper()!=Looper.getMainLooper()){h.post(this::release);return;}
        if(closed)return;
        closed=true;h.removeCallbacksAndMessages(null);
        detach();
        if(ticket.link==this)ticket.link=null;
    }
}
