package com.oldphonecam.viewer;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.net.HttpURLConnection;
import java.net.URL;

/**
 * 观看端首页 —— 连接管理与设备列表。
 *
 * 设计：深色专业风格，竖屏。
 *   顶部：品牌标题
 *   中部：已保存设备的卡片，点击直接观看
 *   底部：添加设备
 */
public class ViewerActivity extends Activity {

    private static final String PREF = "viewer_devices";
    private static final String PREF_LAST = "last_device";

    // 设计规范
    static final int BG          = 0xFF0E1117;
    static final int SURFACE     = 0xFF181D25;
    static final int SURFACE_HI  = 0xFF212936;
    static final int LINE        = 0xFF2A3341;
    static final int TEXT        = 0xFFE9EFF7;
    static final int TEXT_DIM    = 0xFF8494A8;
    static final int ACCENT      = 0xFF3B82F6;
    static final int ACCENT_DIM  = 0xFF1E3A5F;
    static final int OK          = 0xFF22C55E;
    static final int ERR         = 0xFFEF4444;
    static final int WARN        = 0xFFF59E0B;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private LinearLayout deviceList;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR == 0 ? 0 : 0);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);

        // ===== 顶部标题 =====
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setPadding(dp(24), dp(28), dp(24), dp(20));

        TextView title = new TextView(this);
        title.setText("监控");
        title.setTextColor(TEXT);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 30);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        header.addView(title);

        TextView sub = new TextView(this);
        sub.setText("家庭远程监控 · 端到端加密");
        sub.setTextColor(TEXT_DIM);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        sub.setPadding(0, dp(4), 0, 0);
        header.addView(sub);

        root.addView(header);

        // ===== 设备列表 =====
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        deviceList = new LinearLayout(this);
        deviceList.setOrientation(LinearLayout.VERTICAL);
        deviceList.setPadding(dp(20), 0, dp(20), dp(16));
        scroll.addView(deviceList);
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // ===== 添加按钮 =====
        LinearLayout footer = new LinearLayout(this);
        footer.setPadding(dp(20), dp(8), dp(20), dp(24));

        Button addBtn = new Button(this);
        addBtn.setText("＋  添加设备");
        addBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        addBtn.setTextColor(Color.WHITE);
        addBtn.setTypeface(null, android.graphics.Typeface.BOLD);
        addBtn.setAllCaps(false);
        addBtn.setBackground(rounded(ACCENT, dp(14)));
        addBtn.setOnClickListener(v -> showAddDialog());
        footer.addView(addBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(54)));

        root.addView(footer);

        setContentView(root);
        refreshDevices();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshDevices();
    }

    // ---------------------------------------------------------------- 设备列表

    private void refreshDevices() {
        deviceList.removeAllViews();
        SharedPreferences sp = getSharedPreferences(PREF, MODE_PRIVATE);
        String raw = sp.getString("list", "");

        if (raw.trim().isEmpty()) {
            addEmptyState();
            return;
        }

        String[] items = raw.split("\n");
        for (String item : items) {
            if (item.trim().isEmpty()) continue;
            // 格式: name|ip|videoPort|token
            String[] f = item.split("\\|");
            if (f.length < 4) continue;
            addDeviceCard(f[0], f[1], Integer.parseInt(f[2]), f[3]);
        }
    }

    private void addEmptyState() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        box.setPadding(dp(20), dp(60), dp(20), dp(60));

        TextView icon = new TextView(this);
        icon.setText("📷");
        icon.setTextSize(TypedValue.COMPLEX_UNIT_SP, 48);
        icon.setGravity(Gravity.CENTER);
        box.addView(icon);

        TextView t1 = new TextView(this);
        t1.setText("还没有添加设备");
        t1.setTextColor(TEXT);
        t1.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        t1.setGravity(Gravity.CENTER);
        t1.setPadding(0, dp(16), 0, dp(6));
        box.addView(t1);

        TextView t2 = new TextView(this);
        t2.setText("在监控端 App 上查看连接信息，\n然后点击下方按钮添加");
        t2.setTextColor(TEXT_DIM);
        t2.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        t2.setGravity(Gravity.CENTER);
        t2.setLineSpacing(dp(4), 1f);
        box.addView(t2);

        deviceList.addView(box);
    }

    private void addDeviceCard(String name, String ip, int port, String token) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(roundedStroke(SURFACE, LINE, dp(16)));
        card.setPadding(dp(18), dp(16), dp(18), dp(16));
        card.setClickable(true);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(12);

        // 标题行
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        TextView dot = new TextView(this);
        dot.setText("●");
        dot.setTextColor(OK);
        dot.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        row.addView(dot);

        TextView tvName = new TextView(this);
        tvName.setText("  " + name);
        tvName.setTextColor(TEXT);
        tvName.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        tvName.setTypeface(null, android.graphics.Typeface.BOLD);
        row.addView(tvName, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView chevron = new TextView(this);
        chevron.setText("›");
        chevron.setTextColor(TEXT_DIM);
        chevron.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        row.addView(chevron);

        card.addView(row);

        TextView tvAddr = new TextView(this);
        tvAddr.setText(ip + "  ·  端口 " + port);
        tvAddr.setTextColor(TEXT_DIM);
        tvAddr.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tvAddr.setPadding(0, dp(6), 0, dp(12));
        card.addView(tvAddr);

        card.setOnClickListener(v -> {
            saveLast(ip, port, token);
            startView(ip, port, token);
        });

        // 长按删除
        card.setOnLongClickListener(v -> {
            new android.app.AlertDialog.Builder(this)
                    .setTitle("删除设备")
                    .setMessage("确定删除「" + name + "」？")
                    .setPositiveButton("删除", (d, w) -> {
                        removeDevice(name, ip, port, token);
                        refreshDevices();
                    })
                    .setNegativeButton("取消", null)
                    .show();
            return true;
        });

        deviceList.addView(card, lp);
    }

    private void saveLast(String ip, int port, String token) {
        getSharedPreferences(PREF, MODE_PRIVATE).edit()
                .putString(PREF_LAST, ip + "|" + port + "|" + token).apply();
    }

    private void removeDevice(String name, String ip, int port, String token) {
        SharedPreferences sp = getSharedPreferences(PREF, MODE_PRIVATE);
        String raw = sp.getString("list", "");
        StringBuilder sb = new StringBuilder();
        for (String line : raw.split("\n")) {
            if (line.trim().isEmpty()) continue;
            String[] f = line.split("\\|");
            if (f.length >= 4 && f[1].equals(ip) && f[3].equals(token)) continue;
            sb.append(line).append('\n');
        }
        sp.edit().putString("list", sb.toString()).apply();
    }

    private void addDevice(String name, String ip, int port, String token) {
        SharedPreferences sp = getSharedPreferences(PREF, MODE_PRIVATE);
        String raw = sp.getString("list", "");
        // 去重
        StringBuilder sb = new StringBuilder();
        for (String line : raw.split("\n")) {
            if (line.trim().isEmpty()) continue;
            String[] f = line.split("\\|");
            if (f.length >= 4 && f[1].equals(ip)) continue;
            sb.append(line).append('\n');
        }
        sb.append(name).append('|').append(ip).append('|')
          .append(port).append('|').append(token).append('\n');
        sp.edit().putString("list", sb.toString()).apply();
        refreshDevices();
    }

    // ---------------------------------------------------------------- 添加对话框

    private void showAddDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(24), dp(8), dp(24), 0);

        EditText ipInput = field(box, "监控端 IP", "192.168.1.100");
        EditText portInput = field(box, "视频端口", "8081");
        EditText tokenInput = field(box, "配对令牌", "32 位十六进制");
        tokenInput.setInputType(InputType.TYPE_CLASS_TEXT);

        // 从剪贴板/上次记录预填
        SharedPreferences sp = getSharedPreferences(PREF, MODE_PRIVATE);
        String last = sp.getString(PREF_LAST, "");
        if (!last.isEmpty()) {
            String[] f = last.split("\\|");
            if (f.length >= 3) {
                ipInput.setText(f[0]);
                portInput.setText(f[1]);
                tokenInput.setText(f[2]);
            }
        }

        new android.app.AlertDialog.Builder(this)
                .setTitle("添加监控设备")
                .setView(box)
                .setPositiveButton("连接", (d, w) -> {
                    String ip = ipInput.getText().toString().trim();
                    String ps = portInput.getText().toString().trim();
                    String tk = tokenInput.getText().toString().trim();
                    if (ip.isEmpty() || tk.isEmpty()) return;
                    int port = ps.isEmpty() ? 8081 : Integer.parseInt(ps);
                    addDevice("我的监控", ip, port, tk);
                    startView(ip, port, tk);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private EditText field(LinearLayout parent, String hint, String def) {
        TextView label = new TextView(this);
        label.setText(hint);
        label.setTextColor(TEXT_DIM);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        label.setPadding(0, dp(14), 0, dp(6));
        parent.addView(label);

        EditText et = new EditText(this);
        et.setHint(def);
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        et.setTextColor(TEXT);
        et.setHintTextColor(0xFF5A6878);
        et.setBackground(roundedStroke(0xFF0A0E13, LINE, dp(10)));
        et.setPadding(dp(14), dp(12), dp(14), dp(12));
        et.setSingleLine(true);
        et.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_URI);
        parent.addView(et);
        return et;
    }

    // ---------------------------------------------------------------- 启动观看

    private void startView(String ip, int port, String token) {
        Intent i = new Intent(this, HdViewerActivity.class);
        i.putExtra("host", ip);
        i.putExtra("port", port);
        i.putExtra("token", token);
        startActivity(i);
    }

    // ---------------------------------------------------------------- 工具

    static GradientDrawable rounded(int color, int radius) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(radius);
        return g;
    }

    static GradientDrawable roundedStroke(int fill, int stroke, int radius) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setStroke(dp_static(1), stroke);
        g.setCornerRadius(radius);
        return g;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    static int dp_static(int v) {
        return Math.max(1, Math.round(v * 2.75f));
    }
}
