package com.oldphonecam.viewer;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;

/**
 * 登录界面 —— 账号密码连接监控端。
 *
 * 单账号模式：所有人共用同一个账号，支持 10 台设备同时在线。
 * 登录成功后拿到会话令牌，30 天内免登录。
 */
public class LoginActivity extends Activity {

    private static final String PREF = "viewer_auth";
    private static final String KEY_HOST = "host";
    private static final String KEY_SESSION = "session";
    private static final String KEY_USER = "user";
    private static final String KEY_TOKEN = "pair_token";

    private static final int BG = 0xFF0E1117;
    private static final int TEXT = 0xFFE9EFF7;
    private static final int TEXT_DIM = 0xFF8494A8;
    private static final int ACCENT = 0xFF3B82F6;
    private static final int ERR = 0xFFEF4444;
    private static final int OK = 0xFF22C55E;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private EditText ipInput, userInput, passInput;
    private TextView statusView;
    private LinearLayout loginBtn;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);
        root.setPadding(dp(28), 0, dp(28), 0);
        root.setGravity(Gravity.CENTER_VERTICAL);

        // 标题
        TextView icon = new TextView(this);
        icon.setText("📹");
        icon.setTextSize(TypedValue.COMPLEX_UNIT_SP, 52);
        icon.setGravity(Gravity.CENTER);
        root.addView(icon);

        TextView title = new TextView(this);
        title.setText("监控");
        title.setTextColor(TEXT);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 28);
        title.setTypeface(null, Typeface.BOLD);
        title.setGravity(Gravity.CENTER);
        title.setPadding(0, dp(14), 0, dp(4));
        root.addView(title);

        TextView sub = new TextView(this);
        sub.setText("登录以查看实时画面与录像");
        sub.setTextColor(TEXT_DIM);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        sub.setGravity(Gravity.CENTER);
        sub.setPadding(0, 0, 0, dp(32));
        root.addView(sub);

        SharedPreferences sp = getSharedPreferences(PREF, MODE_PRIVATE);

        ipInput = field(root, "监控端地址", "192.168.1.100");
        ipInput.setText(sp.getString(KEY_HOST, ""));

        userInput = field(root, "用户名", "admin");
        userInput.setText(sp.getString(KEY_USER, "admin"));

        passInput = field(root, "密码", "密码");
        passInput.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);

        statusView = new TextView(this);
        statusView.setTextColor(ERR);
        statusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        statusView.setGravity(Gravity.CENTER);
        statusView.setPadding(0, dp(14), 0, dp(10));
        statusView.setVisibility(View.GONE);
        root.addView(statusView);

        // 登录按钮
        loginBtn = new LinearLayout(this);
        loginBtn.setGravity(Gravity.CENTER);
        loginBtn.setBackground(rounded(ACCENT, dp(14)));
        loginBtn.setClickable(true);

        TextView btnText = new TextView(this);
        btnText.setText("登 录");
        btnText.setTextColor(Color.WHITE);
        btnText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        btnText.setTypeface(null, Typeface.BOLD);
        loginBtn.addView(btnText);

        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(52));
        blp.topMargin = dp(8);
        root.addView(loginBtn, blp);

        loginBtn.setOnTouchListener((v, e) -> {
            int a = e.getAction();
            if (a == android.view.MotionEvent.ACTION_DOWN) {
                v.setBackground(rounded(0xFF2563EB, dp(14)));
                v.animate().scaleX(0.97f).scaleY(0.97f).setDuration(70).start();
            } else if (a == android.view.MotionEvent.ACTION_UP
                    || a == android.view.MotionEvent.ACTION_CANCEL) {
                v.setBackground(rounded(ACCENT, dp(14)));
                v.animate().scaleX(1f).scaleY(1f).setDuration(90).start();
            }
            return false;
        });
        loginBtn.setOnClickListener(v -> doLogin());

        setContentView(root);

        // 已登录则直接进入
        String session = sp.getString(KEY_SESSION, "");
        if (!session.isEmpty()) {
            ui.postDelayed(this::tryAutoLogin, 300);
        }
    }

    private void tryAutoLogin() {
        SharedPreferences sp = getSharedPreferences(PREF, MODE_PRIVATE);
        String host = sp.getString(KEY_HOST, "");
        String session = sp.getString(KEY_SESSION, "");
        String pairToken = sp.getString(KEY_TOKEN, "");
        // 只要有会话令牌就尝试恢复；pairToken 缺失时自动重新获取
        if (host.isEmpty() || session.isEmpty()) return;
        setStatus("正在恢复登录…", TEXT_DIM);
        new Thread(() -> {
            try {
                String pt = pairToken;
                // 先尝试用会话换取配对令牌（同时验证 session 是否有效）
                try {
                    String pair = Http.get("http://" + host + ":8080/pair?session=" + session);
                    JSONObject pj = new JSONObject(pair);
                    if (pj.optBoolean("ok")) {
                        pt = pj.optString("token", pt);
                        final String fpt = pt;
                        getSharedPreferences(PREF, MODE_PRIVATE).edit()
                                .putString(KEY_TOKEN, fpt).apply();
                    } else {
                        // session 失效
                        ui.post(() -> setStatus("", TEXT_DIM));
                        return;
                    }
                } catch (Throwable t) {
                    ui.post(() -> setStatus("", TEXT_DIM));
                    return;
                }
                final String fpt2 = pt;
                ui.post(() -> openMain(host, session, fpt2));
            } catch (Throwable t) {
                ui.post(() -> setStatus("", TEXT_DIM));
            }
        }, "auto-login").start();
    }

    private void doLogin() {
        String host = ipInput.getText().toString().trim();
        String user = userInput.getText().toString().trim();
        String pass = passInput.getText().toString();

        if (host.isEmpty()) { setStatus("请输入监控端地址", ERR); return; }
        if (user.isEmpty()) { setStatus("请输入用户名", ERR); return; }
        if (pass.isEmpty()) { setStatus("请输入密码", ERR); return; }
        host = host.replace("http://", "").replace("https://", "")
                .replaceAll("/.*$", "");

        final String fHost = host;
        setStatus("正在连接…", TEXT_DIM);
        loginBtn.setEnabled(false);

        new Thread(() -> {
            try {
                String body = "{\"user\":\"" + esc(user) + "\",\"pass\":\"" + esc(pass) + "\"}";
                String resp = Http.postJson("http://" + fHost + ":8080/login", body);
                JSONObject j = new JSONObject(resp);
                if (!j.optBoolean("ok")) {
                    String err = j.optString("error", "登录失败");
                    ui.post(() -> { setStatus(err, ERR); loginBtn.setEnabled(true); });
                    return;
                }
                String session = j.getString("session");
                int online = j.optInt("online", 1);

                // 同时读取配对令牌（看实时画面需要）
                String pairToken = "";
                try {
                    String pair = Http.get("http://" + fHost + ":8080/pair?session=" + session);
                    JSONObject pj = new JSONObject(pair);
                    if (pj.optBoolean("ok")) pairToken = pj.optString("token", "");
                } catch (Throwable ignored) {}

                getSharedPreferences(PREF, MODE_PRIVATE).edit()
                        .putString(KEY_HOST, fHost)
                        .putString(KEY_SESSION, session)
                        .putString(KEY_USER, user)
                        .putString(KEY_TOKEN, pairToken)
                        .apply();

                final String fp = pairToken;
                final int on = online;
                ui.post(() -> {
                    setStatus("登录成功，当前 " + on + " 人在线", OK);
                    loginBtn.setEnabled(true);
                    ui.postDelayed(() -> openMain(fHost, session, fp), 400);
                });
            } catch (Throwable t) {
                ui.post(() -> {
                    setStatus("连接失败，请检查地址", ERR);
                    loginBtn.setEnabled(true);
                });
            }
        }, "login").start();
    }

    private void openMain(String host, String session, String pairToken) {
        Intent i = new Intent(this, MonitorHomeActivity.class);
        i.putExtra("host", host);
        i.putExtra("session", session);
        i.putExtra("token", pairToken);
        i.putExtra("user", userInput.getText().toString().trim());
        startActivity(i);
        finish();
    }

    private void setStatus(String msg, int color) {
        if (msg.isEmpty()) { statusView.setVisibility(View.GONE); return; }
        statusView.setText(msg);
        statusView.setTextColor(color);
        statusView.setVisibility(View.VISIBLE);
    }

    private EditText field(LinearLayout parent, String label, String hint) {
        TextView l = new TextView(this);
        l.setText(label);
        l.setTextColor(TEXT_DIM);
        l.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        l.setPadding(dp(2), dp(12), 0, dp(6));
        parent.addView(l);

        EditText et = new EditText(this);
        et.setHint(hint);
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        et.setTextColor(TEXT);
        et.setHintTextColor(0xFF5A6878);
        et.setBackground(roundedStroke(0xFF151A22, 0xFF2A3341, dp(12)));
        et.setPadding(dp(16), dp(12), dp(16), dp(12));
        et.setSingleLine(true);
        parent.addView(et);
        return et;
    }

    private static String esc(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    static GradientDrawable rounded(int color, int radius) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(radius);
        return g;
    }

    static GradientDrawable roundedStroke(int fill, int stroke, int radius) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setStroke(2, stroke);
        g.setCornerRadius(radius);
        return g;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
