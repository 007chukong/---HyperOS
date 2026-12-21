package io.github.hyperisland.quickreply;

import android.content.ComponentName;
import android.graphics.Rect;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.MotionEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.app.UiAutomation;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import static io.github.hyperisland.quickreply.Geometry.*;

// Used only by the short-lived reply worker when the normal node tree has no editor.
final class EditorTap {
    /** 微信专用高可靠路径：只有这一个包名走类名白名单判定。 */
    private static final String WECHAT_PAGE="com.tencent.mm.ui.chatting.variants.ChattingMainUI";
    private static boolean wechat(){return WX.equals(TARGET);}
    // Only structural metadata crosses the pipe. No text, view labels, ids or extras.
    // 包名来自 Geometry.TARGET（已由 acceptTarget 校验过字符集），按目标 APP 动态拼接。
    private static String query(){
        String pkg=TARGET;
        if(!acceptTarget(pkg))return null;
        String filter=wechat()?pkg+"/."+WECHAT_PAGE.substring(pkg.length()):pkg;
        return "/system/bin/dumpsys -t 1 activity "+filter
            +" | /system/bin/awk '"
            +"/^ *ACTIVITY / {active=0; print \"A\",$2,$5,$6,$7; next} "
            +"/^ *View Hierarchy:/ {active=1; next} "
            +"active && /^[ ]+[a-zA-Z0-9._$]+[{][[:xdigit:]]+ / {"
            +"split($1,c,\"[{]\"); g=$4; sub(/}$/,\"\",g); "
            +"if ($2~/^[A-Z.]+$/ && $3~/^[A-Z.]+$/ && g~/^[-0-9,]+$/) "
            +"print index($0,$1),c[1],$2,$3,g; else print index($0,$1),\"skip\" }'";
    }
    private static volatile Pattern headerCache;
    private static volatile String headerSource;
    private static Pattern header(){
        String pkg=TARGET;
        String src=Pattern.quote(pkg)+"/(?:"+Pattern.quote(pkg)+")?(?:\\.[A-Za-z0-9_.$]+)"
                +" userId=0 uid=([0-9]{5}) displayId=0(?:\\(.*\\))?";
        Pattern p=headerCache;
        if(p==null||!src.equals(headerSource)){
            p=Pattern.compile("A "+src);
            headerSource=src;headerCache=p;
        }
        return p;
    }
    private static final Pattern ROW=Pattern.compile("([0-9]{1,3}) ([A-Za-z0-9_$\\.]+) ([A-Z.]{9}) ([A-Z.]{8}) ([0-9]{1,5}),([0-9]{1,5})-([0-9]{1,5}),([0-9]{1,5})");
    final int uid;
    final Rect frame,field;
    EditorTap(int u,Rect f,Rect e){uid=u;frame=f;field=e;}
    static EditorTap read(BufferedReader lines)throws Exception{
        Rect[] clip=new Rect[160];
        boolean[] footer=new boolean[160];
        Rect frame=null;
        int uid=0,last=0,rows=0;
        EditorTap hit=null;
        String line;
        while((line=lines.readLine())!=null){
            if(++rows>4000||line.length()>320)return null;
            if(line.startsWith("A ")){
                Matcher m=header().matcher(line);
                uid=m.matches()?Integer.parseInt(m.group(1)):0;
                frame=null;last=0;
                java.util.Arrays.fill(clip,null);
                continue;
            }
            if(uid<10000||uid>19999)continue;
            int k=line.indexOf(' ');
            if(k<1||k>3)return null;
            int d=Integer.parseInt(line.substring(0,k));
            if(d<2||d>=clip.length)return null;
            for(int i=d;i<=last;i++)clip[i]=null;
            last=d;
            Matcher m=ROW.matcher(line);
            if(!m.matches()||!m.group(3).startsWith("V")||m.group(3).charAt(2)!='E')continue;
            String name=m.group(2);
            Rect r=new Rect(Integer.parseInt(m.group(5)),Integer.parseInt(m.group(6)),
                    Integer.parseInt(m.group(7)),Integer.parseInt(m.group(8)));
            if(r.isEmpty())continue;
            if(name.equals("com.android.internal.policy.DecorView")){
                if(r.left!=0||r.top!=0)continue;
                clip[d]=frame=r;footer[d]=false;continue;
            }
            Rect parent=clip[d-2];
            if(parent==null||frame==null)continue;
            r.offset(parent.left,parent.top);
            boolean full=parent.contains(r);
            if(!r.intersect(parent))continue;
            clip[d]=r;
            footer[d]=footer[d-2]||name.equals("com.tencent.mm.pluginsdk.ui.chat.ChatFooter");
            if(!footer[d]||!name.equals("com.tencent.mm.ui.widget.MMEditText"))continue;
            if(hit!=null||!full||!m.group(3).startsWith("VFED")||m.group(3).charAt(6)!='C'
                    ||m.group(4).charAt(1)!='.')return null;
            hit=new EditorTap(uid,frame,r);
        }
        return hit;
    }
    private static EditorTap sample()throws Exception{
        // 仅微信走这条 dumpsys 兜底路径：其它 APP 一律依赖标准 Accessibility 节点树，
        // 不额外读取 View Hierarchy，尽量缩小跨进程自动化的作用面。
        if(!wechat())return null;
        String q=query();
        if(q==null)return null;
        java.lang.Process p=new ProcessBuilder("/system/bin/sh","-c",q).start();
        try(BufferedReader in=new BufferedReader(new InputStreamReader(p.getInputStream()))){
            EditorTap hit=read(in);
            return p.waitFor(150,TimeUnit.MILLISECONDS)&&p.exitValue()==0?hit:null;
        }finally{p.destroy();}
    }
    boolean same(EditorTap other){
        return other!=null&&uid==other.uid&&frame.equals(other.frame)&&field.equals(other.field);
    }
    // The app hierarchy uses local (unscaled) coordinates. Input uses the oriented display.
    Rect map(Plan plan,Box raw,Box visible){
        if(raw==null||visible==null||!visible.near(plan,3)||!exact(plan,visible)
                ||raw.w()!=frame.width()||raw.h()!=frame.height()
                ||Math.abs(visible.l-raw.l)>4||Math.abs(visible.t-raw.t)>4
                ||frame.isEmpty()||field.isEmpty()||!frame.contains(field))return null;
        float sx=(float)visible.w()/raw.w(),sy=(float)visible.h()/raw.h();
        if(sx<.34f||sx>1.01f||Math.abs(sx-sy)>.006f
                ||field.width()<raw.w()/3||field.height()>raw.h()/3
                ||field.centerY()<raw.h()*2/3||field.centerX()<raw.w()/4||field.centerX()>raw.w()*3/4)return null;
        Rect result=new Rect(visible.l+Math.round(field.left*sx),visible.t+Math.round(field.top*sy),
                visible.l+Math.round(field.right*sx),visible.t+Math.round(field.bottom*sy));
        return result.height()>=22&&result.width()>=72?result:null;
    }
    private static boolean current(int id,BoxAgent.Windows w)throws Exception{
        if(!w.sameDisplay())return false;
        Object t=RootWindow.task(id,5);
        if(t==null)return false;
        ComponentName c=(ComponentName)t.getClass().getField("topActivity").get(t);
        // 微信保留聊天页类名白名单；其它 APP 只要前台是该 APP 自己即可。
        return c!=null&&TARGET.equals(c.getPackageName())
                &&(!wechat()||WECHAT_PAGE.equals(c.getClassName()));
    }
    // Read geometry only. This stage may overlap the launch verifier but can
    // never claim the session or inject input. A late or moved sample expires.
    static final class Preview {
        final int id;
        final Box raw;
        final EditorTap editor;
        final long at;
        Preview(int id,Box raw,EditorTap editor,long at){
            this.id=id;this.raw=raw;this.editor=editor;this.at=at;
        }
        EditorTap reuse(int task,Box current,long now){
            return task==id&&now>=at&&now-at<=500&&raw.near(current,0)?editor:null;
        }
    }
    static Preview prepare(int id,BoxAgent.Windows w){
        try{
            if(!current(id,w))return null;
            Box raw=w.bounds(id);
            if(raw==null||!raw.valid()||raw.h()>=raw.w())return null;
            long start=SystemClock.elapsedRealtime();
            EditorTap editor=sample();
            if(editor==null||editor.frame.width()!=raw.w()||editor.frame.height()!=raw.h()
                    ||!raw.near(w.bounds(id),0))return null;
            return new Preview(id,raw,editor,start);
        }catch(Exception ignored){return null;}
    }
    static boolean verifyTogether(EditorTap target,Box visible,BoxAgent.Windows w,
                                  java.util.concurrent.Callable<EditorTap> measure)throws Exception{
        // Independent, read-only probes. A fresh matching pair is mandatory.
        FutureTask<EditorTap> check=new FutureTask<>(measure);
        Thread probe=new Thread(check,"ReplyEditorCheck");
        probe.setDaemon(true);probe.start();
        try{
            Box latest=w.touch();
            long measured=SystemClock.elapsedRealtime();
            if(!visible.near(latest,0))return false;
            if(!target.same(check.get(1000,TimeUnit.MILLISECONDS)))return false;
            // If the editor query was slow, refresh the surface before dispatch.
            return SystemClock.elapsedRealtime()-measured<=100||visible.near(w.touch(),0);
        }finally{check.cancel(true);}
    }
    static void attempt(ReplyFocus once,UiAutomation ua,int window,BoxAgent.Windows w,int id,
                        CountDownLatch stop,Semaphore keyboard,Preview prepared)throws Exception{
        if(once.aligned.getCount()!=0||!once.live(stop)||!current(id,w))return;
        Box raw=w.bounds(id);
        EditorTap target=prepared==null?null:prepared.reuse(id,raw,SystemClock.elapsedRealtime());
        if(target==null)target=sample();
        if(target==null||!once.live(stop))return;
        Box visible=w.recentFrame(id,raw,SystemClock.elapsedRealtime());
        if(visible==null)visible=w.touch();
        Rect r=target.map(w.goal,raw,visible);
        if(r==null||!once.live(stop)||!verifyTogether(target,visible,w,EditorTap::sample))return;
        AccessibilityNodeInfo active=ua.getRootInActiveWindow();
        if(active==null||active.getWindowId()!=window||!TARGET.contentEquals(active.getPackageName()))return;
        Rect bounds=new Rect();active.getBoundsInScreen(bounds);
        if(!new Box(bounds.left,bounds.top,bounds.right,bounds.bottom).near(raw,3)
                &&!new Box(bounds.left,bounds.top,bounds.right,bounds.bottom).near(visible,3))return;
        // Never fall back to a global tap if the OS cannot restrict delivery to this UID.
        Class<?> api=Class.forName("android.hardware.input.InputManagerGlobal");
        Object im=api.getMethod("getInstance").invoke(null);
        Method inject=api.getMethod("injectInputEvent",InputEvent.class,int.class,int.class);
        if(!raw.near(w.bounds(id),0)||!current(id,w)
                ||!once.live(stop)||!once.claim())return;
        long t=SystemClock.uptimeMillis();
        MotionEvent down=MotionEvent.obtain(t,t,MotionEvent.ACTION_DOWN,r.centerX(),r.centerY(),0);
        MotionEvent up=MotionEvent.obtain(t,t+1,MotionEvent.ACTION_UP,r.centerX(),r.centerY(),0);
        try{
            down.setSource(InputDevice.SOURCE_TOUCHSCREEN);up.setSource(InputDevice.SOURCE_TOUCHSCREEN);
            if(!Boolean.TRUE.equals(inject.invoke(im,down,1,target.uid)))return;
            if(Boolean.TRUE.equals(inject.invoke(im,up,1,target.uid))){
                keyboard.release();
                RootWindow.say("EDITOR_TAP");
            }
        }finally{down.recycle();up.recycle();}
    }
}
