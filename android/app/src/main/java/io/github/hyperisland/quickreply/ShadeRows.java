package io.github.hyperisland.quickreply;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewParent;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import java.lang.reflect.Method;
import java.util.WeakHashMap;

// All changes are posted outside SystemUI's layout/event dispatch. Only look at native
// notification rows, never traverse arbitrary view trees or inspect message text.
final class ShadeRows {
    static final String STACK="com.android.systemui.statusbar.notification.stack.NotificationStackScrollLayout";
    static volatile ShadeRows host;
    final Class<?> stackType,rowType;
    private final Method expanded,removed,summary,child,parentExpanded,children;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final WeakHashMap<ViewGroup,Boolean> lastState=new WeakHashMap<>();
    private final WeakHashMap<ViewGroup,Integer> generation=new WeakHashMap<>();

    ShadeRows(Class<?> stack,Class<?> row)throws Exception{
        stackType=stack;rowType=row;
        expanded=stack.getMethod("getIsExpanded");
        removed=row.getMethod("isRemoved");
        summary=row.getMethod("isSummaryWithChildren");
        child=row.getMethod("isChildInGroup");
        parentExpanded=row.getMethod("isParentGroupExpanded");
        children=row.getMethod("getAttachedChildren");
    }
    boolean isOpen(ViewGroup stack){
        try{return stackType.isInstance(stack)&&Boolean.TRUE.equals(expanded.invoke(stack));}
        catch(Throwable ignored){return false;}
    }
    private ViewGroup owner(View row){
        for(ViewParent p=row.getParent();p!=null;p=p.getParent()){
            if(stackType.isInstance(p))return (ViewGroup)p;
        }
        return null;
    }
    boolean eligible(FrameLayout row){
        try{
            if(!rowType.isInstance(row)||!isOpen(owner(row)))return false;
            if(Boolean.TRUE.equals(removed.invoke(row))||Boolean.TRUE.equals(summary.invoke(row)))return false;
            return !Boolean.TRUE.equals(child.invoke(row))||Boolean.TRUE.equals(parentExpanded.invoke(row));
        }catch(Throwable ignored){return false;}
    }
    static boolean visible(FrameLayout row){
        ShadeRows h=host;
        return h!=null&&h.eligible(row);
    }
    void panel(ViewGroup stack,boolean force){
        if(Looper.myLooper()!=Looper.getMainLooper()){
            main.post(()->{try{panel(stack,force);}catch(Throwable ignored){}});return;
        }
        boolean open=isOpen(stack);
        Boolean old=lastState.put(stack,open);
        if(!force&&old!=null&&old==open)return;
        Integer last=generation.get(stack);
        final int pass=last==null?1:last+1;
        generation.put(stack,pass);
        Runnable run=()->{
            try{
                if(!Integer.valueOf(pass).equals(generation.get(stack)))return;
                if(!isOpen(stack)){ReplyBanner.panelClosed();return;}
                for(int n=0;n<stack.getChildCount();n++)visit(stack.getChildAt(n));
            }catch(Throwable ignored){}
        };
        main.post(run);
        if(open)main.postDelayed(run,260);
    }
    void visit(View view){
        if(!rowType.isInstance(view))return;
        try{
            ReplyBanner.update((FrameLayout)view);
            if(!Boolean.TRUE.equals(summary.invoke(view)))return;
            Object list=children.invoke(view);
            if(list instanceof Iterable)for(Object item:(Iterable<?>)list){
                if(rowType.isInstance(item))ReplyBanner.update((FrameLayout)item);
            }
        }catch(Throwable ignored){}
    }
    void changed(FrameLayout row){
        // Re-evaluate the same row after rebind, keyguard change, or group expansion.
        main.post(()->{
            try{
                if(isOpen(owner(row))||ReplyBanner.mounted(row))visit(row);
            }catch(Throwable ignored){}
        });
    }
    // Called only for a valid tap inside the open notification panel. It does not
    // cancel any notifications, mark anything read, or alter notification settings.
    static boolean collapse(Context context){
        try{
            Object bar=context.getSystemService("statusbar");
            if(bar==null)return false;
            bar.getClass().getMethod("collapsePanels").invoke(bar);
            return true;
        }catch(Throwable ignored){return false;}
    }
}
