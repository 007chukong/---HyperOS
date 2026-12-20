package io.github.hyperisland.quickreply;
import android.app.Service;
import android.content.Intent;
import android.os.*;

// A bound-only endpoint, protected by STATUS_BAR_SERVICE. No started or foreground service.
public final class ReplyService extends Service {
    private Messenger endpoint;
    @Override public IBinder onBind(Intent intent){
        if(endpoint==null)endpoint=new Messenger(new Handler(Looper.getMainLooper(),m->{
            try{
                if(m.what!=1||m.sendingUid!=1000)return true;
                Intent i=new Intent(ReplyBanner.ACTION).putExtras(m.getData());
                WakeReceiver.deliver(getApplicationContext(),i,()->{});
            }catch(RuntimeException ignored){android.util.Log.w("QingHui","session rejected");}
            return true;
        }));
        return endpoint.getBinder();
    }
}
