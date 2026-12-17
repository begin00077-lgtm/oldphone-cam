package com.oldphonecam.sender;

import android.app.Application;
import android.content.Context;

/** 极简 Application，供探测工具拿 Context。 */
public class AppContextHolder extends Application {

    private static Context sCtx;

    @Override
    public void onCreate() {
        super.onCreate();
        sCtx = this;
    }

    public static Context get() { return sCtx; }
}
