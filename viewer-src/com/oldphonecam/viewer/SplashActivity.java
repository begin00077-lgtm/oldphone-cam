package com.oldphonecam.viewer;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONObject;

/**
 * 启动中转页（无界面闪烁）。
 *
 * 打开 App 时先到这里，用极短的调用判断是否已登录：
 *   · 有有效会话 → 直接进主页，用户看不到登录页
 *   · 无会话     → 进登录页
 *
 * 界面用纯黑背景遮住，避免白屏或闪烁。
 */
public class SplashActivity extends Activity {

    private final Handler ui = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().setBackgroundDrawableResource(android.R.color.black);

        SharedPreferences sp = getSharedPreferences("viewer_auth", MODE_PRIVATE);
        String host = sp.getString("host", "");
        String session = sp.getString("session", "");

        // 先尝试局域网自动发现，拿到最新 IP（换 WiFi 后 IP 会变）
        autoDiscoverThen(sp, host, session);
    }

    /** 自动发现监控端，成功后用它返回的 IP 覆盖保存的地址 */
    private void autoDiscoverThen(SharedPreferences sp, String savedHost, String session) {
        final LanDiscovery discovery = new LanDiscovery(this, null);
        discovery.start();

        final boolean[] done = {false};
        // 最多等 2.5 秒发现设备
        ui.postDelayed(() -> {
            if (done[0]) return;
            done[0] = true;
            String ip = null;
            java.util.List<LanDiscovery.Device> list = discovery.getDevices();
            if (!list.isEmpty()) {
                // 取最新发现的
                LanDiscovery.Device best = list.get(0);
                for (LanDiscovery.Device d : list) {
                    if (d.lastSeen > best.lastSeen) best = d;
                }
                ip = best.ip;
            }
            discovery.stop();

            if (ip != null) {
                // 发现成功：更新保存的地址，继续用原 session
                if (!ip.equals(savedHost)) {
                    sp.edit().putString("host", ip).apply();
                }
                proceed(sp, ip, session);
            } else {
                // 没发现：沿用保存的地址（可能之前连过）
                proceed(sp, savedHost, session);
            }
        }, 2500);
    }

    /** 拿到地址后继续原来的登录判断流程 */
    private void proceed(SharedPreferences sp, String host, String session) {
        // 没有登录记录 → 直接去登录页
        if (host.isEmpty() || session.isEmpty()) {
            goLogin();
            return;
        }

        // 兜底：2 秒内无论如何都要跳转，避免卡在启动页
        final boolean[] jumped = {false};
        ui.postDelayed(() -> {
            if (jumped[0]) return;
            jumped[0] = true;
            // 直接进主页，主页会自行处理连接失败
            startActivity(new Intent(SplashActivity.this, MonitorHomeActivity.class)
                    .putExtra("host", host)
                    .putExtra("session", session)
                    .putExtra("token", sp.getString("pair_token", ""))
                    .putExtra("user", sp.getString("user", "admin")));
            overridePendingTransition(0, 0);
            finish();
        }, 2000);

        // 有记录：后台验证会话是否还有效
        new Thread(() -> {
            boolean valid = false;
            String pairToken = "";
            try {
                String pair = Http.get("http://" + host + ":8080/pair?session=" + session);
                JSONObject pj = new JSONObject(pair);
                if (pj.optBoolean("ok")) {
                    valid = true;
                    pairToken = pj.optString("token", "");
                }
            } catch (Throwable ignored) {
                // 网络异常时也允许进主页（主页会自己重连）
                valid = true;
                    pairToken = sp.getString("pair_token", "");
            }
            final boolean ok = valid;
            final String pt = pairToken;
            ui.post(() -> {
                if (jumped[0]) return;
                jumped[0] = true;
                if (ok) {
                    if (!pt.isEmpty()) {
                        sp.edit().putString("pair_token", pt).apply();
                    }
                    startActivity(new Intent(SplashActivity.this, MonitorHomeActivity.class)
                            .putExtra("host", host)
                            .putExtra("session", session)
                            .putExtra("token", pt)
                            .putExtra("user", sp.getString("user", "admin")));
                    overridePendingTransition(0, 0);
                    finish();
                } else {
                    goLogin();
                }
            });
        }, "splash-check").start();
    }

    private void goLogin() {
        startActivity(new Intent(this, LoginActivity.class));
        overridePendingTransition(0, 0);
        finish();
    }
}
