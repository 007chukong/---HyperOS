package io.github.hyperisland.quickreply;

import android.app.UiAutomation;
import android.content.ComponentName;
import android.graphics.Rect;
import android.os.SystemClock;
import android.text.InputType;
import android.view.accessibility.AccessibilityNodeInfo;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

// One request per notification reply, in the existing short-lived Root worker.
// If no editor node is exposed, check the measured chat footer before one targeted tap.
final class ReplyFocus {
    private static final long LIMIT_MS=2600;
    private static final int MAX_NODES=96;
    private final long deadline=SystemClock.elapsedRealtime()+LIMIT_MS;
    private final AtomicBoolean finished=new AtomicBoolean();
    final CountDownLatch aligned=new CountDownLatch(1);
    void cancel(){finished.set(true);}
    boolean claim(){return finished.compareAndSet(false,true);}
    boolean live(CountDownLatch stop){
        return !finished.get()&&stop.getCount()!=0&&SystemClock.elapsedRealtime()<deadline;
    }
    static boolean chat(ComponentName name){
        if(name==null||!Geometry.TARGET.equals(name.getPackageName()))return false;
        // 微信保留白名单式聊天页判定（专用高可靠路径）。
        if(Geometry.WX.equals(Geometry.TARGET)){
            String cls=name.getClassName();
            return cls.equals("com.tencent.mm.ui.LauncherUI")
                    ||cls.equals("com.tencent.mm.ui.chatting.ChattingUI")
                    ||cls.equals("com.tencent.mm.ui.chatting.variants.ChattingMainUI");
        }
        // 其他 APP 走通用路径：只要是目标 APP 自己的前台界面即可。
        return true;
    }
    private static boolean sameChat(int id,BoxAgent.Windows windows)throws Exception{
        if(!windows.sameDisplay())return false;
        Object t=RootWindow.task(id,5);
        return t!=null&&chat((ComponentName)t.getClass().getField("topActivity").get(t));
    }
    static boolean candidate(AccessibilityNodeInfo n,Rect area){
        if(n==null||area==null||area.isEmpty()||!n.isVisibleToUser()||!n.isEnabled()
                ||!n.isEditable()||!n.isFocusable()||n.isPassword()
                ||!Geometry.TARGET.equals(String.valueOf(n.getPackageName()))
                ||!String.valueOf(n.getClassName()).endsWith("EditText"))return false;
        int type=n.getInputType(),kind=type&InputType.TYPE_MASK_CLASS;
        int variation=type&InputType.TYPE_MASK_VARIATION;
        if(kind!=InputType.TYPE_NULL&&kind!=InputType.TYPE_CLASS_TEXT)return false;
        if(variation==InputType.TYPE_TEXT_VARIATION_PASSWORD
                ||variation==InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                ||variation==InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD)return false;
        Rect b=new Rect();n.getBoundsInScreen(b);
        return !b.isEmpty()&&area.contains(b)&&b.width()>=area.width()/4
                &&b.height()<=area.height()/2&&b.centerY()>=area.top+area.height()*2/3;
    }
    // Skip scrolling message lists. Refuse ambiguous, incomplete or stale results.
    private static final class Scan {
        final Rect area;
        final int window;
        int seen;
        AccessibilityNodeInfo match;
        boolean invalid;
        Scan(Rect area,int window){this.area=area;this.window=window;}
        void visit(AccessibilityNodeInfo n,int depth){
            if(invalid||n==null)return;
            if(++seen>MAX_NODES||depth>24||n.getWindowId()!=window){invalid=true;return;}
            if(depth!=0){
                Rect b=new Rect();n.getBoundsInScreen(b);
                if(!b.isEmpty()&&b.bottom<area.top+area.height()*2/3)return;
                if(candidate(n,area)){
                    if(match!=null)invalid=true;
                    else match=n;
                    return;
                }
                String kind=String.valueOf(n.getClassName());
                if(n.isScrollable()||kind.endsWith("RecyclerView")||kind.endsWith("ListView"))return;
            }
            int count=n.getChildCount();
            if(count>MAX_NODES){invalid=true;return;}
            for(int i=count-1;i>=0&&!invalid;i--)visit(n.getChild(i,0),depth+1);
        }
    }
    static int action(AccessibilityNodeInfo n,Rect area){
        if(!candidate(n,area))return 0;
        // Request only input focus. The editor and system decide whether to show the IME.
        return !n.isFocused()&&(n.getActions()&AccessibilityNodeInfo.ACTION_FOCUS)!=0?
                AccessibilityNodeInfo.ACTION_FOCUS:0;
    }
    void request(UiAutomation ua,BoxAgent.Windows windows,int id,CountDownLatch stop,Semaphore keyboard){
        try{
            if(!live(stop))return;
            EditorTap.Preview prepared=aligned.getCount()==0?null:EditorTap.prepare(id,windows);
            while(live(stop)&&!aligned.await(40,TimeUnit.MILLISECONDS)){}
            for(int i=0;i<5&&live(stop);i++){
                if(i>0&&stop.await(65L*i,TimeUnit.MILLISECONDS))return;
                if(!live(stop)||!sameChat(id,windows))return;
                AccessibilityNodeInfo root=ua.getRootInActiveWindow();
                if(root==null)continue;
                if(!Geometry.TARGET.equals(String.valueOf(root.getPackageName())))return;
                Rect area=new Rect();root.getBoundsInScreen(area);
                if(area.isEmpty())continue;
                Scan scan=new Scan(area,root.getWindowId());
                scan.visit(root,0);
                if(scan.invalid)return;
                AccessibilityNodeInfo editor=scan.match;
                if(editor==null){
                    // Retry a missing root, but do not sleep on a valid window
                    // when the chat footer has already been measured.
                    if(i==0&&prepared==null)continue;
                    EditorTap.attempt(this,ua,scan.window,windows,id,stop,keyboard,prepared);
                    return;
                }
                if(!live(stop)||!editor.refresh()||editor.getWindowId()!=scan.window)return;
                int action=action(editor,area);
                if(action==0||!sameChat(id,windows)||!live(stop)||!claim())return;
                if(editor.performAction(AccessibilityNodeInfo.ACTION_FOCUS)){
                    keyboard.release();RootWindow.say("EDITOR_FOCUS");
                }
                return;
            }
        }catch(Throwable ignored){
            // Manual focus and the send listener continue if the client exposes no editor.
        }finally{cancel();}
    }
}
