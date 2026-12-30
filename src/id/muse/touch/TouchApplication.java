package id.muse.touch;

import android.app.Application;

/** Memasang pencatat crash sedini mungkin, sebelum Activity/Service apa pun. */
public class TouchApplication extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        CrashLog.install(this);
    }
}
