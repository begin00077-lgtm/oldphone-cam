package com.oldphonecam.sender;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

/** 开机 / 快速开机后自动拉起监控服务。 */
public class BootReceiver extends BroadcastReceiver {

    private static final String TAG = "BootReceiver";

    @Override
    public void onReceive(Context ctx, Intent intent) {
        if (intent == null || intent.getAction() == null) return;
        String a = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(a)
                && !"android.intent.action.QUICKBOOT_POWERON".equals(a)
                && !"com.htc.intent.action.QUICKBOOT_POWERON".equals(a)) {
            return;
        }
        Log.i(TAG, "收到开机广播 " + a);
        Intent svc = new Intent(ctx, MonitorService.class)
                .setAction(MonitorService.ACTION_START);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(svc);
            } else {
                ctx.startService(svc);
            }
        } catch (Throwable t) {
            Log.e(TAG, "拉起服务失败", t);
        }
        // root 兜底：普通广播拉起失败时，用 am 再拉一次
        new Thread(() -> {
            try {
                Thread.sleep(3000);
                if (!MonitorService.isRunning) {
                    RootHelper.exec("am startservice -n " + ctx.getPackageName()
                            + "/.MonitorService -a " + MonitorService.ACTION_START);
                }
            } catch (Throwable ignored) {}
        }, "boot-root").start();
    }
}
