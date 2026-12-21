package io.github.hyperisland.quickreply;
import java.util.regex.*;
import java.util.*;
final class Geometry {
    static final String WX="com.tencent.mm";
    // 本次回复会话的目标包名：由 SystemUI 侧按「轻回」按应用策略选出，经管道传给 Root 子进程。
    static volatile String TARGET=WX;
    private static volatile String patternSource;
    private static volatile Pattern cachedPattern;
    static boolean acceptTarget(String pkg){
        return pkg!=null&&pkg.length()>=3&&pkg.length()<=128
                &&pkg.matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+");
    }
    static Pattern pattern(){
        String want=TARGET;
        Pattern cached=cachedPattern;
        if(cached!=null&&want.equals(patternSource))return cached;
        Pattern built=Pattern.compile("(?:^|[^A-Za-z0-9._])"+Pattern.quote(want)+"(?![A-Za-z0-9._])");
        patternSource=want;cachedPattern=built;return built;
    }
    static final Pattern FRAME=Pattern.compile("(?:^|\\s)frame=\\[(-?\\d+),(-?\\d+)\\]\\[(-?\\d+),(-?\\d+)\\]");
    static class Box {
        final int l,t,r,b;
        Box(int a,int y,int c,int d){l=a;t=y;r=c;b=d;}
        int w(){return r-l;} int h(){return b-t;}
        boolean valid(){return l>=-32768&&t>=-32768&&r>l&&b>t&&r<=65536&&b<=65536;}
        boolean near(Box o,int e){return o!=null && Math.abs(l-o.l)<=e&&Math.abs(t-o.t)<=e&&Math.abs(r-o.r)<=e&&Math.abs(b-o.b)<=e;}
        public String toString(){return l+","+t+","+r+","+b;}
    }
    // Each tap captures the display and the actual notification width. The app and
    // Root process reconstruct the same layout, never accepting arbitrary bounds.
    static final class Plan extends Box {
        final int screenWidth,screenHeight,rotation,dpi,row,topInset;
        // 目标包名随计划一起跨进程传递：Root 子进程是全新进程，必须知道今回目标是哪个 APP。
        final String pkg;
        private Plan(String pkg,int x,int y,int rot,int density,int measured,int inset,int left,int top,int width,int height){
            super(left,top,left+width,top+height);
            this.pkg=pkg;
            screenWidth=x;screenHeight=y;rotation=rot;dpi=density;row=measured;topInset=inset;
        }
        boolean matches(int x,int y,int rot){return x==screenWidth&&y==screenHeight&&rot==rotation;}
        boolean matches(android.view.Display d){
            if(d==null||d.getDisplayId()!=0)return false;
            android.graphics.Point p=new android.graphics.Point();
            d.getRealSize(p);return matches(p.x,p.y,d.getRotation());
        }
        String wire(){return "D2/"+pkg+"/"+screenWidth+"/"+screenHeight+"/"+rotation+"/"+dpi+"/"+row+"/"+topInset;}
    }
    static boolean banner(Box b){return b instanceof Plan;}
    static String encode(Box b){
        if(!banner(b))throw new IllegalArgumentException("Expected a display plan");
        return ((Plan)b).wire();
    }
    static Plan parseBanner(String text){
        // 形如 D2/<pkg>/<w>/<h>/<rot>/<dpi>/<row>/<inset>，包名只允许合法包名形态。
        if(text==null||text.length()>200||!text.startsWith("D2/"))return null;
        String[] parts=text.split("/",-1);
        if(parts.length!=8||!acceptTarget(parts[1]))return null;
        try{
            Plan p=layout(parts[1],Integer.parseInt(parts[2]),Integer.parseInt(parts[3]),Integer.parseInt(parts[4]),
                    Integer.parseInt(parts[5]),Integer.parseInt(parts[6]),Integer.parseInt(parts[7]));
            return p!=null&&p.wire().equals(text)?p:null;
        }catch(NumberFormatException ignored){return null;}
    }
    static Plan forScreen(String pkg,int x,int y,int rotation,int dpi){return layout(pkg,x,y,rotation,dpi,0,0);}
    static Plan layout(String pkg,int x,int y,int rotation,int dpi,int row,int inset){
        if(!acceptTarget(pkg))return null;
        // Bound malformed inputs before any multiplication or shell-side resizing.
        if(x<=0||y<=0||x>16384||y>16384||rotation<0||rotation>3||dpi<0||dpi>10000
                ||row<0||row>x||inset<0||inset>=y)return null;
        boolean wide=x>y;
        int shortSide=Math.min(x,y);
        double unit=shortSide/1440.0;
        // The measured 15 Ultra banners are calibration points, not required display modes.
        int width=row>0?row:Math.min(x,(int)Math.round((wide?1471:1334)*unit));
        if(width<2||width<shortSide/4)return null;
        int left=(x-width+1)/2;
        // A notification's width tracks the panel. Its text and keyboard use dp.
        // Blend those scales so changing display size also changes window height,
        // without letting an extreme density push the input controls off screen.
        double densityScale=dpi>0?dpi/600.0:unit;
        double gapScale=Math.max(unit*.75,Math.min(unit*1.30,densityScale));
        int top=Math.max(inset,(int)Math.round((wide?27:196)*gapScale));
        double rowScale=width/(wide?1471.0:1334.0);
        double contentScale=Math.max(rowScale*.75,(rowScale+densityScale)/2.0);
        int preferred=(int)Math.round((wide?690:703)*contentScale);
        int readable=(int)Math.round(146.0*dpi/160);
        int ceiling=Math.min(y-top,Math.min((int)Math.round(y*.55),(int)Math.floor(width*.80)));
        int height=Math.min(ceiling,Math.max(preferred,readable));
        if(height<=0||height>=width||top+height>y||height<Math.min(y/5,width/5))return null;
        return new Plan(pkg,x,y,rotation,dpi,row,inset,left,top,width,height);
    }
    static Plan screen(String pkg,android.view.Display d,int dpi){return screen(pkg,d,dpi,0,0);}
    static Plan screen(String pkg,android.view.Display d,int dpi,int row,int inset){
        if(d==null||d.getDisplayId()!=0)return null;
        android.graphics.Point p=new android.graphics.Point();d.getRealSize(p);
        return layout(pkg,p.x,p.y,d.getRotation(),Math.max(0,dpi),row,inset);
    }
    // InputDispatcher reports natural coordinates. Display dimensions here are
    // already rotated, including for tablets with a natural landscape display.
    static Box logical(Box n,Plan p){
        if(n==null||p==null||!n.valid())return null;
        int x=p.screenWidth,y=p.screenHeight;
        switch(p.rotation){
            case 0:return n;
            case 1:return new Box(n.t,y-n.r,n.b,y-n.l);
            case 2:return new Box(x-n.r,y-n.b,x-n.l,y-n.t);
            case 3:return new Box(x-n.b,n.l,x-n.t,n.r);
            default:return null;
        }
    }
    static Box initial(Box b){return scaled(b,.70);}
    static Box scaled(Box b,double factor){
        if(!banner(b)||!(factor>=.34&&factor<=1.01))return null;
        return new Box(b.l,b.t,b.l+(int)Math.round(b.w()/factor),b.t+(int)Math.round(b.h()/factor));
    }
    static Box frame(String line){
        Matcher m=FRAME.matcher(line);
        return m.find()?new Box(Integer.parseInt(m.group(1)),Integer.parseInt(m.group(2)),Integer.parseInt(m.group(3)),Integer.parseInt(m.group(4))):null;
    }
    static Box target(Box goal,Box raw,Box touch){
        if(!banner(goal)||raw==null||touch==null||!raw.valid()||!touch.valid()||touch.w()<Math.min(400,goal.w()/2)||touch.h()<Math.min(140,goal.h()/2)||touch.w()>((Plan)goal).screenWidth||
           Math.abs(raw.l-touch.l)>4||Math.abs(raw.t-touch.t)>4)return null;
        double scale=(double)touch.w()/raw.w();
        if(scale<.34||scale>1.01||Math.abs(scale*raw.h()-touch.h())>5)return null;
        if(Math.abs(scale-.70)<.001&&Math.abs(raw.h()*.70-touch.h())<1.6)return initial(goal);
        int w=(int)Math.round(goal.w()/scale),h=(int)Math.round((double)goal.h()*raw.h()/touch.h());
        if(Math.abs((long)w*goal.h()-(long)h*goal.w())>1500)h=(int)Math.round(goal.h()/scale);
        return new Box(goal.l,goal.t,goal.l+w,goal.t+h);
    }
    static boolean exact(Box b,Box touch){
        return b!=null&&touch!=null&&touch.w()==b.w()&&touch.h()==b.h();
    }
    static Box refine(Box goal,Box raw,Box touch){
        Box b=target(goal,raw,touch);
        if(b==null)return null;
        if(!exact(goal,touch)&&b.near(raw,1)){
            int w=raw.w()+(int)Math.round((double)(goal.w()-touch.w())*raw.w()/touch.w());
            int h=raw.h()+(int)Math.round((double)(goal.h()-touch.h())*raw.h()/touch.h());
            return new Box(goal.l,goal.t,goal.l+w,goal.t+h);
        }
        return b;
    }
}
