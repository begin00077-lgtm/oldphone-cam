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
import android.widget.FrameLayout;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;

/**
 * 观看端主界面 —— 底部三页签（仿微信风格）。
 *
 *   实时画面 | 视频回放 | 系统设置
 */
public class MonitorHomeActivity extends Activity {

    private static final int BG = 0xFF0E1117;
    private static final int SURFACE = 0xFF181D25;
    private static final int LINE = 0xFF2A3341;
    private static final int TEXT = 0xFFE9EFF7;
    private static final int TEXT_DIM = 0xFF8494A8;
    private static final int ACCENT = 0xFF3B82F6;
    private static final int OK = 0xFF22C55E;
    private static final int ERR = 0xFFEF4444;

    private static final int TAB_LIVE = 0;
    private static final int TAB_RECORD = 1;
    private static final int TAB_SETTINGS = 2;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private String host, session, pairToken, user;

    private FrameLayout contentBox;
    private LinearLayout tabBar;
    private final TextView[] tabIcons = new TextView[3];
    private final TextView[] tabLabels = new TextView[3];
    private int currentTab = -1;

    // 各页内容
    private View livePage, recordPage, settingsPage;
    private LiveView liveView;

    // 回放页控件
    private LinearLayout recordList;
    private TextView statusLine;
    private TextView recordBack;
    private String pendingDownload;

    /** 批量选择模式 */
    private boolean selectMode;
    /** 当前打开的日期目录（null 表示在一级日期列表） */
    private String openedDay;
    private final java.util.Set<String> selected = new java.util.LinkedHashSet<>();
    private LinearLayout batchBar;
    private TextView batchInfo;

    // 设置页控件
    private TextView segValueText;
    /** 当前录像分段时长（分钟），重建页面时用于恢复显示 */
    private int segMinutes = 5;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);

        host = getIntent().getStringExtra("host");
        session = getIntent().getStringExtra("session");
        pairToken = getIntent().getStringExtra("token");
        user = getIntent().getStringExtra("user");

        // 注册下载状态监听：后台下载继续跑，界面实时更新
        DownloadManager.get(this).addListener(downloadRefresher);
        DownloadManager.get(this).pruneMissing();

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);

        contentBox = new FrameLayout(this);
        root.addView(contentBox, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        tabBar = buildTabBar();
        root.addView(tabBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(60)));

        setContentView(root);
        switchTab(TAB_LIVE);
    }

    // ---------------------------------------------------------------- 底部导航

    private LinearLayout buildTabBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setBackgroundColor(0xFF141920);
        bar.setPadding(0, dp(6), 0, dp(6));
        // 顶部分隔线
        bar.setBackground(topLine(0xFF141920));

        String[] icons = {"▶", "🎬", "⚙"};
        String[] labels = {"实时画面", "视频回放", "系统设置"};

        for (int i = 0; i < 3; i++) {
            final int idx = i;
            LinearLayout item = new LinearLayout(this);
            item.setOrientation(LinearLayout.VERTICAL);
            item.setGravity(Gravity.CENTER);
            item.setClickable(true);

            TextView icon = new TextView(this);
            icon.setText(icons[i]);
            icon.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
            icon.setGravity(Gravity.CENTER);
            tabIcons[i] = icon;
            item.addView(icon);

            TextView label = new TextView(this);
            label.setText(labels[i]);
            label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
            label.setGravity(Gravity.CENTER);
            label.setPadding(0, dp(2), 0, 0);
            tabLabels[i] = label;
            item.addView(label);

            item.setOnClickListener(v -> switchTab(idx));

            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
            bar.addView(item, lp);
        }
        return bar;
    }

    private void switchTab(int tab) {
        if (currentTab == tab) return;
        // 离开实时页时停止拉流，省电省带宽
        if (currentTab == TAB_LIVE && liveView != null) {
            liveView.stop();
            livePage = null;
            liveView = null;
        }
        currentTab = tab;

        for (int i = 0; i < 3; i++) {
            boolean on = (i == tab);
            tabIcons[i].setTextColor(on ? ACCENT : TEXT_DIM);
            tabLabels[i].setTextColor(on ? ACCENT : TEXT_DIM);
            tabLabels[i].setTypeface(null, on ? Typeface.BOLD : Typeface.NORMAL);
        }

        contentBox.removeAllViews();
        View page;
        if (tab == TAB_LIVE) {
            if (livePage == null) livePage = buildLivePage();
            page = livePage;
        } else if (tab == TAB_RECORD) {
            if (recordPage == null) recordPage = buildRecordPage();
            page = recordPage;
            loadRecords();
        } else {
            if (settingsPage == null) settingsPage = buildSettingsPage();
            page = settingsPage;
        }
        contentBox.addView(page, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
    }

    // ---------------------------------------------------------------- 实时画面页

    private View buildLivePage() {
        // 直接内嵌播放画面，不再需要点进去看
        FrameLayout box = new FrameLayout(this);
        box.setBackgroundColor(Color.BLACK);
        liveView = new LiveView(this);
        liveView.setHost(host, pairToken, 8081);
        box.addView(liveView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        return box;
    }

    private void openLive() {
        Intent i = new Intent(this, HdViewerActivity.class);
        i.putExtra("host", host);
        i.putExtra("token", pairToken);
        i.putExtra("port", 8081);
        startActivity(i);
    }

    // ---------------------------------------------------------------- 视频回放页

    private View buildRecordPage() {
        LinearLayout v = new LinearLayout(this);
        v.setOrientation(LinearLayout.VERTICAL);
        v.setPadding(dp(20), dp(20), dp(20), 0);

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);

        // 二级页面时显示返回箭头
        recordBack = new TextView(this);
        recordBack.setText("‹");
        recordBack.setTextColor(TEXT);
        recordBack.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26);
        recordBack.setPadding(0, 0, dp(12), 0);
        recordBack.setVisibility(openedDay == null ? View.GONE : View.VISIBLE);
        recordBack.setOnClickListener(x -> {
            openedDay = null;
            selectMode = false;
            selected.clear();
            updateBatchBar();
            loadRecords();
        });
        head.addView(recordBack);

        TextView title = new TextView(this);
        title.setText("视频回放");
        title.setTextColor(TEXT);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        title.setTypeface(null, Typeface.BOLD);
        head.addView(title, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView refresh = new TextView(this);
        refresh.setText("刷新");
        refresh.setTextColor(ACCENT);
        refresh.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        refresh.setPadding(dp(12), dp(8), 0, dp(8));
        refresh.setOnClickListener(x -> loadRecords());
        head.addView(refresh);

        TextView batch = new TextView(this);
        batch.setText("批量");
        batch.setTextColor(ACCENT);
        batch.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        batch.setPadding(dp(14), dp(8), 0, dp(8));
        batch.setOnClickListener(x -> {
            selectMode = !selectMode;
            selected.clear();
            batch.setText(selectMode ? "取消" : "批量");
            loadRecords();
            updateBatchBar();
        });
        head.addView(batch);

        v.addView(head);

        statusLine = new TextView(this);
        statusLine.setText("加载中…");
        statusLine.setTextColor(TEXT_DIM);
        statusLine.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        statusLine.setPadding(0, dp(6), 0, dp(12));
        v.addView(statusLine);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        recordList = new LinearLayout(this);
        recordList.setOrientation(LinearLayout.VERTICAL);
        recordList.setPadding(0, 0, 0, dp(20));
        scroll.addView(recordList);
        v.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // 批量操作栏（选择模式下显示）
        batchBar = new LinearLayout(this);
        batchBar.setOrientation(LinearLayout.HORIZONTAL);
        batchBar.setGravity(Gravity.CENTER_VERTICAL);
        batchBar.setBackgroundColor(0xFF1B2230);
        batchBar.setPadding(dp(16), dp(10), dp(16), dp(10));
        batchBar.setVisibility(View.GONE);

        batchInfo = new TextView(this);
        batchInfo.setText("已选 0 个");
        batchInfo.setTextColor(TEXT);
        batchInfo.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        batchBar.addView(batchInfo, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView batchDl = new TextView(this);
        batchDl.setText("批量下载");
        batchDl.setTextColor(OK);
        batchDl.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        batchDl.setPadding(dp(10), dp(6), dp(14), dp(6));
        batchDl.setOnClickListener(x -> batchDownload());
        batchBar.addView(batchDl);

        TextView batchDel = new TextView(this);
        batchDel.setText("批量删除");
        batchDel.setTextColor(ERR);
        batchDel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        batchDel.setPadding(dp(10), dp(6), 0, dp(6));
        batchDel.setOnClickListener(x -> batchDelete());
        batchBar.addView(batchDel);

        v.addView(batchBar);

        return v;
    }

    private void loadRecords() {
        if (recordList == null) return;
        recordList.removeAllViews();
        statusLine.setText("加载中…");
        statusLine.setTextColor(TEXT_DIM);

        new Thread(() -> {
            try {
                String url = "http://" + host + ":8080/records?token="
                        + pairToken + "&session=" + session;
                String resp = Http.get(url);
                JSONObject j = new JSONObject(resp);
                if (!j.optBoolean("ok")) {
                    ui.post(() -> {
                        statusLine.setText("登录已失效，请重新登录");
                        statusLine.setTextColor(ERR);
                    });
                    return;
                }
                JSONArray files = j.optJSONArray("files");
                ui.post(() -> renderRecords(files));
            } catch (Throwable t) {
                ui.post(() -> {
                    statusLine.setText("未连接 · 检查网络");
                    statusLine.setTextColor(ERR);
                });
            }
        }, "records").start();
    }

    private void renderRecords(JSONArray files) {
        recordList.removeAllViews();
        if (files == null || files.length() == 0) {
            statusLine.setText("暂无录像");
            statusLine.setTextColor(TEXT_DIM);
            TextView t = new TextView(this);
            t.setText("监控端还没有录制任何视频");
            t.setTextColor(TEXT_DIM);
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            t.setGravity(Gravity.CENTER);
            t.setPadding(0, dp(50), 0, dp(50));
            recordList.addView(t);
            return;
        }

        long total = 0;
        // 按天分组：key = yyyy-MM-dd，value = 当天的文件
        java.util.LinkedHashMap<String, java.util.List<JSONObject>> byDay =
                new java.util.LinkedHashMap<>();
        SimpleDateFormat dayFmt = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        for (int i = 0; i < files.length(); i++) {
            JSONObject f = files.optJSONObject(i);
            if (f == null) continue;
            total += f.optLong("size", 0);
            long t = f.optLong("time", 0);
            String day = dayFmt.format(new Date(t));
            java.util.List<JSONObject> list = byDay.get(day);
            if (list == null) {
                list = new java.util.ArrayList<>();
                byDay.put(day, list);
            }
            list.add(f);
        }

        if (openedDay == null) {
            // 一级：日期目录列表
            if (recordBack != null) recordBack.setVisibility(View.GONE);
            statusLine.setText(byDay.size() + " 天 · " + files.length() + " 个视频 · "
                    + String.format(Locale.US, "%.1f", total / 1024.0 / 1024 / 1024) + " GB");
            statusLine.setTextColor(OK);
            for (java.util.Map.Entry<String, java.util.List<JSONObject>> e : byDay.entrySet()) {
                addDayFolder(e.getKey(), e.getValue());
            }
        } else {
            // 二级：某一天的视频列表
            if (recordBack != null) recordBack.setVisibility(View.VISIBLE);
            java.util.List<JSONObject> list = byDay.get(openedDay);
            if (list == null) {
                openedDay = null;
                loadRecords();
                return;
            }
            long daySize = 0;
            for (JSONObject f : list) daySize += f.optLong("size", 0);
            statusLine.setText(dayLabel(openedDay) + " · " + list.size() + " 个视频 · "
                    + String.format(Locale.US, "%.1f", daySize / 1024.0 / 1024 / 1024) + " GB");
            statusLine.setTextColor(OK);
            for (JSONObject f : list) {
                addRecordRow(f.optString("name", ""), f.optLong("size", 0),
                        new SimpleDateFormat("HH:mm:ss", Locale.US)
                                .format(new Date(f.optLong("time", 0))));
            }
        }
    }

    /** 把 yyyy-MM-dd 转成「2026年12月15日」 */
    private String dayLabel(String day) {
        try {
            SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
            Date d = f.parse(day);
            if (d == null) return day;
            SimpleDateFormat out = new SimpleDateFormat("yyyy年M月d日", Locale.CHINA);
            return out.format(d);
        } catch (Throwable t) {
            return day;
        }
    }

    private static boolean sameDay(Calendar a, Calendar b) {
        return a.get(Calendar.YEAR) == b.get(Calendar.YEAR)
                && a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR);
    }

    /**
     * 列表显示名：从文件名中取时间段。
     *   2026-12-15_21-33-51_到_21-38-54.mp4  →  21:33:51-21:38:54
     *   旧格式 2026-12-15_21-33-51.mp4        →  21:33:51
     * 解析失败则退回文件修改时间。
     */
    private String displayName(String name, String fallback) {
        try {
            if (name == null || name.isEmpty()) return fallback;
            String base = name.endsWith(".mp4")
                    ? name.substring(0, name.length() - 4) : name;
            // 新格式含 "_到_"
            int idx = base.indexOf("_到_");
            if (idx > 0) {
                String startPart = base.substring(0, idx);       // 2026-12-15_21-33-51
                String endPart = base.substring(idx + 3);        // 21-38-54
                String startTime = startPart.substring(startPart.indexOf('_') + 1);
                return toColon(startTime) + "-" + toColon(endPart);
            }
            // 旧格式：只有开始时间
            int us = base.indexOf('_');
            if (us > 0) {
                // 旧文件没有结束时间，用修改时间补上，显示成区间
                String start = toColon(base.substring(us + 1));
                return start;
            }
            return fallback;
        } catch (Throwable t) {
            return fallback;
        }
    }

    /** 21-33-51 → 21:33:51 */
    private static String toColon(String s) {
        return s.replace('-', ':');
    }

    /** 日期目录行：点击进入当天的视频列表 */
    private void addDayFolder(String day, java.util.List<JSONObject> list) {
        long size = 0;
        for (JSONObject f : list) size += f.optLong("size", 0);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(ViewerActivity.roundedStroke(SURFACE, LINE, dp(14)));
        row.setPadding(dp(18), dp(18), dp(18), dp(18));
        row.setClickable(true);

        TextView folder = new TextView(this);
        folder.setText("📁");
        folder.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26);
        folder.setPadding(0, 0, dp(16), 0);
        row.addView(folder);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setLayoutParams(new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView t1 = new TextView(this);
        t1.setText(dayLabel(day));
        t1.setTextColor(TEXT);
        t1.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        t1.setTypeface(null, Typeface.BOLD);
        box.addView(t1);

        TextView t2 = new TextView(this);
        t2.setText(list.size() + " 个视频 · "
                + String.format(Locale.US, "%.1f GB", size / 1024.0 / 1024 / 1024));
        t2.setTextColor(TEXT_DIM);
        t2.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        t2.setPadding(0, dp(4), 0, 0);
        box.addView(t2);
        row.addView(box);

        TextView arrow = new TextView(this);
        arrow.setText("›");
        arrow.setTextColor(TEXT_DIM);
        arrow.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        row.addView(arrow);

        final String fday = day;
        row.setOnClickListener(v -> {
            openedDay = fday;
            selectMode = false;
            selected.clear();
            updateBatchBar();
            loadRecords();
        });

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(12);
        recordList.addView(row, lp);
    }

    private void addRecordRow(String name, long size, String timeText) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(ViewerActivity.roundedStroke(SURFACE, LINE, dp(12)));
        row.setPadding(dp(14), dp(14), dp(14), dp(14));

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(10);

        TextView icon = new TextView(this);
        icon.setText("🎬");
        icon.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        icon.setPadding(0, 0, dp(12), 0);
        row.addView(icon);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView t1 = new TextView(this);
        t1.setText(displayName(name, timeText));
        t1.setTextColor(TEXT);
        t1.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        box.addView(t1);

        TextView t2 = new TextView(this);
        t2.setText(String.format(Locale.US, "%.1f MB", size / 1024.0 / 1024));
        t2.setTextColor(TEXT_DIM);
        t2.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        t2.setPadding(0, dp(3), 0, 0);
        box.addView(t2);
        row.addView(box);

        // 批量选择框（仅在选择模式下显示）
        CheckBox cb = new CheckBox(this);
        cb.setVisibility(selectMode ? View.VISIBLE : View.GONE);
        cb.setChecked(selected.contains(name));
        cb.setButtonTintList(android.content.res.ColorStateList.valueOf(ACCENT));
        cb.setOnClickListener(x -> {
            if (cb.isChecked()) selected.add(name);
            else selected.remove(name);
            updateBatchBar();
        });
        row.addView(cb, 0);

        // 下载按钮容器：下载中把它换成圆形进度条
        FrameLayout dlBox = new FrameLayout(this);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                dp(50), dp(40));
        dlBox.setLayoutParams(dlp);
        // 拦截点击，避免穿透到整行触发播放
        dlBox.setClickable(true);
        dlBox.setOnClickListener(v -> { /* 由内部按钮/圆圈处理 */ });
        row.addView(dlBox);

        TextView del = new TextView(this);
        del.setText("删除");
        del.setTextColor(ERR);
        del.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        del.setPadding(dp(4), dp(8), 0, dp(8));
        del.setClickable(true);
        row.addView(del);

        final String fname = name;
        // 打标签，供 refreshDownloadCells 定位
        row.setTag(TAG_ROW_NAME, fname);
        dlBox.setTag(TAG_ROW_BOX, fname);
        // 根据 DownloadManager 的实时状态渲染下载区
        bindDownloadCell(dlBox, fname, row);

        // 点整行播放（或选择模式下勾选）
        row.setClickable(true);
        row.setOnClickListener(x -> {
            if (selectMode) {
                cb.setChecked(!cb.isChecked());
                if (cb.isChecked()) selected.add(fname);
                else selected.remove(fname);
                updateBatchBar();
            } else {
                openRecord(fname);
            }
        });
        del.setOnClickListener(x -> confirmDelete(fname));

        recordList.addView(row, lp);
    }

    private void openRecord(String name) {
        String url = "http://" + host + ":8080/record/file?token=" + pairToken
                + "&session=" + session + "&name=" + android.net.Uri.encode(name);
        Intent i = new Intent(this, RecordPlayerActivity.class);
        i.putExtra("url", url);
        i.putExtra("name", name);
        startActivity(i);
    }

    /** 刷新批量操作栏 */
    private void updateBatchBar() {
        if (batchBar == null) return;
        batchBar.setVisibility(selectMode ? View.VISIBLE : View.GONE);
        if (batchInfo != null) {
            batchInfo.setText("已选 " + selected.size() + " 个");
        }
    }

    /** 单条删除 */
    private void confirmDelete(String name) {
        new android.app.AlertDialog.Builder(this)
                .setTitle("删除视频")
                .setMessage("确定删除这个视频？删除后无法恢复。")
                .setPositiveButton("删除", (d, w) -> doDelete(
                        java.util.Collections.singletonList(name)))
                .setNegativeButton("取消", null)
                .show();
    }

    /** 批量删除 */
    private void batchDelete() {
        if (selected.isEmpty()) {
            android.widget.Toast.makeText(this, "请先选择视频",
                    android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        new android.app.AlertDialog.Builder(this)
                .setTitle("批量删除")
                .setMessage("确定删除选中的 " + selected.size() + " 个视频？")
                .setPositiveButton("删除", (d, w) -> {
                    doDelete(new java.util.ArrayList<>(selected));
                    selected.clear();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 批量下载 */
    private void batchDownload() {
        if (selected.isEmpty()) {
            android.widget.Toast.makeText(this, "请先选择视频",
                    android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        if (android.os.Build.VERSION.SDK_INT >= 23
                && checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(
                    new String[]{android.Manifest.permission.WRITE_EXTERNAL_STORAGE}, 1002);
            return;
        }
        int n = selected.size();
        java.util.List<String> names = new java.util.ArrayList<>(selected);
        String[] urls = new String[n];
        String[] arr = new String[n];
        for (int i = 0; i < n; i++) {
            String name = names.get(i);
            arr[i] = name;
            urls[i] = "http://" + host + ":8080/record/file?token=" + pairToken
                    + "&session=" + session + "&name=" + android.net.Uri.encode(name);
        }
        showDownloadProgress(urls, arr);
    }

    /** 执行删除（逐个调用服务端接口） */
    private void doDelete(java.util.List<String> names) {
        android.widget.Toast.makeText(this, "正在删除 " + names.size() + " 个…",
                android.widget.Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            int ok = 0;
            for (String name : names) {
                try {
                    String url = "http://" + host + ":8080/record/delete?token="
                            + pairToken + "&session=" + session
                            + "&name=" + android.net.Uri.encode(name);
                    String resp = Http.postJson(url, "{}");
                    if (resp.contains("\"ok\":true")) ok++;
                } catch (Throwable ignored) {}
            }
            final int fok = ok;
            ui.post(() -> {
                android.widget.Toast.makeText(this,
                        "已删除 " + fok + " / " + names.size() + " 个",
                        android.widget.Toast.LENGTH_LONG).show();
                loadRecords();
                updateBatchBar();
            });
        }, "del").start();
    }

    private void downloadRecord(String name) {
        if (android.os.Build.VERSION.SDK_INT >= 23
                && checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            pendingDownload = name;
            requestPermissions(
                    new String[]{android.Manifest.permission.WRITE_EXTERNAL_STORAGE}, 1001);
            return;
        }
        String url = "http://" + host + ":8080/record/file?token=" + pairToken
                + "&session=" + session + "&name=" + android.net.Uri.encode(name);
        showDownloadProgress(new String[]{url}, new String[]{name});
    }

    /** 批量下载入口 */
    private void showDownloadProgress(String[] urls, String[] names) {
        for (int i = 0; i < urls.length; i++) {
            DownloadManager.get(this).start(urls[i], names[i]);
        }
        refreshDownloadCells();
    }

    /** 上传地址构造 */
    private String fileUrl(String name) {
        return "http://" + host + ":8080/record/file?token=" + pairToken
                + "&session=" + session + "&name=" + android.net.Uri.encode(name);
    }

    /**
     * 渲染某个文件的下载区域。
     *
     * 五种形态：
     *   未下载      → 绿色「下载」
     *   已下载      → 灰色「已下载」（不可点）
     *   下载中      → 圆形进度，点一下暂停
     *   已暂停      → 圆形进度变暗 + 中心暂停符号，点一下继续
     *   失败        → 红色「重试」
     */
    private void bindDownloadCell(FrameLayout box, String name, View row) {
        final DownloadManager dm = DownloadManager.get(this);
        final int state = dm.stateOf(name);

        if (state == DownloadManager.STATE_RUNNING
                || state == DownloadManager.STATE_WAIT
                || state == DownloadManager.STATE_PAUSED) {
            // 已在显示圆圈就原地更新，避免每 200ms 重建导致暂停状态丢失
            View existing = box.getChildCount() > 0 ? box.getChildAt(0) : null;
            if (existing instanceof DownloadProgressView.CircleProgress) {
                DownloadProgressView.CircleProgress cp =
                        (DownloadProgressView.CircleProgress) existing;
                cp.setPaused(state == DownloadManager.STATE_PAUSED);
                cp.setProgress(dm.percentOf(name));
                row.setAlpha(state == DownloadManager.STATE_PAUSED ? 0.45f : 1f);
                return;
            }
            box.removeAllViews();
            DownloadProgressView.CircleProgress circle =
                    new DownloadProgressView.CircleProgress(this);
            circle.setProgress(dm.percentOf(name));
            circle.setPaused(state == DownloadManager.STATE_PAUSED);
            if (state == DownloadManager.STATE_WAIT) circle.spin();
            FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(dp(36), dp(36));
            clp.gravity = Gravity.CENTER;
            box.addView(circle, clp);
            // 整行视觉：暂停时整行变暗，一眼能看出停下了
            float alpha = state == DownloadManager.STATE_PAUSED ? 0.45f : 1f;
            row.setAlpha(alpha);
            circle.setOnClickListener(v -> {
                if (dm.stateOf(name) == DownloadManager.STATE_PAUSED) {
                    dm.resume(name);
                } else {
                    dm.pause(name);
                }
                refreshDownloadCells();
            });
            return;
        }

        box.removeAllViews();
        // 非进行中状态：恢复整行亮度
        row.setAlpha(state == DownloadManager.STATE_DONE ? 0.55f : 1f);

        TextView tv = new TextView(this);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tv.setGravity(Gravity.CENTER);
        FrameLayout.LayoutParams tlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT);
        box.addView(tv, tlp);

        if (state == DownloadManager.STATE_DONE) {
            tv.setText("已下载");
            tv.setTextColor(0xFF6B7280);   // 灰色，表示不可再下
            tv.setClickable(false);
        } else if (state == DownloadManager.STATE_FAILED) {
            tv.setText("重试");
            tv.setTextColor(ERR);
            tv.setClickable(true);
            tv.setOnClickListener(v -> {
                dm.cancel(name);
                dm.start(fileUrl(name), name);
                refreshDownloadCells();
            });
        } else {
            tv.setText("下载");
            tv.setTextColor(OK);
            tv.setClickable(true);
            tv.setOnClickListener(v -> {
                if (android.os.Build.VERSION.SDK_INT >= 23
                        && checkSelfPermission(
                        android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                        != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(new String[]{
                            android.Manifest.permission.WRITE_EXTERNAL_STORAGE}, 1003);
                    return;
                }
                dm.start(fileUrl(name), name);
                refreshDownloadCells();
            });
        }
    }

    /** 只刷新所有行的下载区，不重建整个列表（避免闪烁和滚动位置丢失） */
    private void refreshDownloadCells() {
        if (recordList == null) return;
        for (int i = 0; i < recordList.getChildCount(); i++) {
            View row = recordList.getChildAt(i);
            if (!(row instanceof LinearLayout)) continue;
            Object tag = row.getTag(TAG_ROW_NAME);
            if (tag == null) continue;
            // 直接在子视图里找带 TAG_ROW_BOX 标记的 FrameLayout
            FrameLayout box = findBox((ViewGroup) row);
            if (box == null) continue;
            String name = (String) tag;
            DownloadManager dm = DownloadManager.get(this);
            int state = dm.stateOf(name);
            View child = box.getChildCount() > 0 ? box.getChildAt(0) : null;
            if (child instanceof DownloadProgressView.CircleProgress
                    && (state == DownloadManager.STATE_RUNNING
                    || state == DownloadManager.STATE_WAIT
                    || state == DownloadManager.STATE_PAUSED)) {
                // 纯进度更新，不重建视图
                DownloadProgressView.CircleProgress cp =
                        (DownloadProgressView.CircleProgress) child;
                cp.setPaused(state == DownloadManager.STATE_PAUSED);
                cp.setProgress(dm.percentOf(name));
                row.setAlpha(state == DownloadManager.STATE_PAUSED ? 0.45f : 1f);
            } else {
                // 状态发生了根本变化（完成/失败/从未下载），重建
                bindDownloadCell(box, name, row);
            }
        }
    }

    /** 递归查找下载按钮容器 */
    private FrameLayout findBox(ViewGroup parent) {
        for (int i = 0; i < parent.getChildCount(); i++) {
            View c = parent.getChildAt(i);
            if (c instanceof FrameLayout && c.getTag(TAG_ROW_BOX) != null) {
                return (FrameLayout) c;
            }
            if (c instanceof ViewGroup) {
                FrameLayout r = findBox((ViewGroup) c);
                if (r != null) return r;
            }
        }
        return null;
    }

    private static final int TAG_ROW_NAME = 0x7f0f0001;
    private static final int TAG_ROW_BOX = 0x7f0f0002;

    private void toastShort(String msg) {
        android.widget.Toast.makeText(this, msg,
                android.widget.Toast.LENGTH_SHORT).show();
    }

    /** 设置监控端固定码率模式 */
    private void setFixedBitrate(boolean fixed) {
        getSharedPreferences("viewer_auth", MODE_PRIVATE)
                .edit().putBoolean("fixed_bitrate", fixed).apply();
        new Thread(() -> {
            try {
                String url = "http://" + host + ":8080/bitrate?session=" + session
                        + "&fixed=" + (fixed ? "1" : "0");
                String r = Http.get(url);
                ui.post(() -> {
                    if (r != null && r.contains("\"ok\":true")) {
                        toastShort(fixed ? "已开启固定码率" : "已关闭固定码率");
                        // 重建设置页刷新开关文案
                        rebuildPages();
                    } else {
                        toastShort("设置失败");
                    }
                });
            } catch (Throwable t) {
                ui.post(() -> toastShort("网络错误"));
            }
        }, "set-bitrate").start();
    }

    /** 重建所有页签（用于设置变更后刷新） */
    private void rebuildPages() {
        if (contentBox == null) return;
        int idx = currentTab < 0 ? 2 : currentTab;
        contentBox.removeAllViews();
        livePage = null;
        recordPage = null;
        settingsPage = null;
        currentTab = -1;
        switchTab(idx);
    }

    @Override
    protected void onDestroy() {
        DownloadManager.get(this).removeListener(downloadRefresher);
        if (liveView != null) {
            try { liveView.stop(); } catch (Throwable ignored) {}
        }
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        // 在日期二级页面时，返回键回上一层
        if (openedDay != null) {
            openedDay = null;
            selectMode = false;
            selected.clear();
            updateBatchBar();
            loadRecords();
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onResume() {
        super.onResume();
        super.onResume();
        // App 从后台回来：如果停在实时页但没有在拉流，重建实时页重新连接
        if (currentTab == TAB_LIVE && liveView == null && contentBox != null) {
            livePage = null;
            contentBox.removeAllViews();
            livePage = buildLivePage();
            contentBox.addView(livePage, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT));
        }
    }

    private final Runnable downloadRefresher = this::refreshDownloadCells;

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] results) {
        super.onRequestPermissionsResult(req, perms, results);
        if (req == 1001 && results.length > 0
                && results[0] == android.content.pm.PackageManager.PERMISSION_GRANTED
                && pendingDownload != null) {
            String n = pendingDownload;
            pendingDownload = null;
            downloadRecord(n);
        }
    }

    // ---------------------------------------------------------------- 系统设置页

    private View buildSettingsPage() {
        LinearLayout v = new LinearLayout(this);
        v.setOrientation(LinearLayout.VERTICAL);
        v.setPadding(dp(20), dp(20), dp(20), dp(20));

        TextView title = new TextView(this);
        title.setText("系统设置");
        title.setTextColor(TEXT);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        title.setTypeface(null, Typeface.BOLD);
        v.addView(title);

        TextView sub = new TextView(this);
        sub.setText("账号：" + (user == null ? "admin" : user)
                + " · " + host);
        sub.setTextColor(TEXT_DIM);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        sub.setPadding(0, dp(4), 0, dp(24));
        v.addView(sub);

        // --- 账号设置 ---
        v.addView(sectionLabel("账号设置"));

        v.addView(settingRow("修改密码", "定期更换更安全", () -> showChangePassword()));

        // 固定码率滑块开关
        v.addView(buildBitrateSwitchRow());

        v.addView(settingRow("退出登录", null, () -> {
            getSharedPreferences("viewer_auth", MODE_PRIVATE).edit()
                    .remove("session").apply();
            startActivity(new Intent(this, LoginActivity.class));
            finish();
        }));

        // --- 录制设置 ---
        v.addView(sectionLabel("录制设置"));

        LinearLayout segRow = settingRow("单个视频时长", null,
                () -> showSegmentPicker());
        segValueText = (TextView) ((LinearLayout) segRow).getChildAt(1);
        // 用保存的分钟数回填，避免重建页面后显示成默认值
        segValueText.setText(segMinutes + " 分钟 ›");
        v.addView(segRow);

        // 首次进入时从服务端同步一次真实值
        loadSegmentFromServer();

        return v;
    }

    /** 从监控端读取当前分段时长 */
    private void loadSegmentFromServer() {
        new Thread(() -> {
            try {
                String url = "http://" + host + ":8080/record/settings?token="
                        + pairToken + "&session=" + session;
                String resp = Http.get(url);
                JSONObject j = new JSONObject(resp);
                int seg = j.optInt("seg", 0);
                if (seg > 0) {
                    ui.post(() -> {
                        segMinutes = seg;
                        if (segValueText != null) {
                            segValueText.setText(seg + " 分钟 ›");
                        }
                    });
                }
            } catch (Throwable ignored) {}
        }, "get-seg").start();
    }

    private TextView sectionLabel(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(TEXT_DIM);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        t.setPadding(dp(4), dp(20), 0, dp(8));
        return t;
    }

    /** 固定码率滑块行 */
    private LinearLayout buildBitrateSwitchRow() {
        boolean on = getSharedPreferences("viewer_auth", MODE_PRIVATE)
                .getBoolean("fixed_bitrate", false);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(ViewerActivity.roundedStroke(SURFACE, LINE, dp(12)));
        row.setPadding(dp(16), dp(14), dp(16), dp(14));

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setLayoutParams(new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView t1 = new TextView(this);
        t1.setText("固定码率");
        t1.setTextColor(TEXT);
        t1.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        box.addView(t1);

        TextView t2 = new TextView(this);
        t2.setText(on ? "文件大小稳定，夜间也不会变小"
                : "网络差时自动降码率省流量");
        t2.setTextColor(TEXT_DIM);
        t2.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        t2.setPadding(0, dp(3), 0, 0);
        box.addView(t2);
        row.addView(box);

        android.widget.Switch sw = new android.widget.Switch(this);
        sw.setChecked(on);
        sw.setThumbTintList(android.content.res.ColorStateList.valueOf(
                on ? ACCENT : 0xFF6B7280));
        sw.setTrackTintList(android.content.res.ColorStateList.valueOf(
                on ? 0x663B82F6 : 0x66303A48));
        sw.setOnCheckedChangeListener((b, checked) -> {
            sw.setThumbTintList(android.content.res.ColorStateList.valueOf(
                    checked ? ACCENT : 0xFF6B7280));
            sw.setTrackTintList(android.content.res.ColorStateList.valueOf(
                    checked ? 0x663B82F6 : 0x66303A48));
            t2.setText(checked ? "文件大小稳定，夜间也不会变小"
                    : "网络差时自动降码率省流量");
            setFixedBitrate(checked);
        });
        row.addView(sw);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(10);
        row.setLayoutParams(lp);
        return row;
    }

    private LinearLayout settingRow(String title, String sub, Runnable onClick) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(ViewerActivity.roundedStroke(SURFACE, LINE, dp(12)));
        row.setPadding(dp(16), dp(16), dp(16), dp(16));
        row.setClickable(true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(10);
        row.setLayoutParams(lp);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView t1 = new TextView(this);
        t1.setText(title);
        t1.setTextColor(TEXT);
        t1.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        box.addView(t1);

        if (sub != null) {
            TextView t2 = new TextView(this);
            t2.setText(sub);
            t2.setTextColor(TEXT_DIM);
            t2.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
            t2.setPadding(0, dp(3), 0, 0);
            box.addView(t2);
        }
        row.addView(box);

        TextView val = new TextView(this);
        val.setText("›");
        val.setTextColor(TEXT_DIM);
        val.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        row.addView(val);

        if (onClick != null) row.setOnClickListener(x -> onClick.run());
        return row;
    }

    private void showSegmentPicker() {
        final String[] labels = {"5 分钟", "10 分钟", "20 分钟", "30 分钟", "60 分钟"};
        final int[] values = {5, 10, 20, 30, 60};
        new android.app.AlertDialog.Builder(this)
                .setTitle("单个视频录制时长")
                .setItems(labels, (d, which) -> applySegment(values[which]))
                .setNegativeButton("取消", null)
                .show();
    }

    private void applySegment(final int minutes) {
        new Thread(() -> {
            try {
                String url = "http://" + host + ":8080/record/settings?token="
                        + pairToken + "&session=" + session;
                String resp = Http.postJson(url, "{\"seg\":" + minutes + "}");
                JSONObject j = new JSONObject(resp);
                ui.post(() -> {
                    if (j.optBoolean("ok")) {
                        segMinutes = minutes;
                        if (segValueText != null) {
                            segValueText.setText(minutes + " 分钟 ›");
                        }
                        android.widget.Toast.makeText(this,
                                "已设为 " + minutes + " 分钟（下一段生效）",
                                android.widget.Toast.LENGTH_LONG).show();
                    } else {
                        android.widget.Toast.makeText(this,
                                j.optString("error", "设置失败"),
                                android.widget.Toast.LENGTH_LONG).show();
                    }
                });
            } catch (Throwable t) {
                ui.post(() -> android.widget.Toast.makeText(this,
                        "无法连接监控端", android.widget.Toast.LENGTH_LONG).show());
            }
        }, "seg").start();
    }

    private void showChangePassword() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(24), dp(8), dp(24), 0);

        android.widget.EditText oldPw = pwField(box, "原密码");
        android.widget.EditText newPw = pwField(box, "新密码（至少 4 位）");
        android.widget.EditText newPw2 = pwField(box, "确认新密码");

        new android.app.AlertDialog.Builder(this)
                .setTitle("修改密码")
                .setView(box)
                .setPositiveButton("确定", (d, w) -> {
                    String o = oldPw.getText().toString();
                    String n = newPw.getText().toString();
                    String n2 = newPw2.getText().toString();
                    if (n.length() < 4) {
                        toast("新密码至少 4 位");
                        return;
                    }
                    if (!n.equals(n2)) {
                        toast("两次输入不一致");
                        return;
                    }
                    doChangePassword(o, n);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private android.widget.EditText pwField(LinearLayout parent, String hint) {
        android.widget.EditText et = new android.widget.EditText(this);
        et.setHint(hint);
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        et.setTextColor(TEXT);
        et.setHintTextColor(0xFF5A6878);
        et.setBackground(ViewerActivity.roundedStroke(0xFF151A22, LINE, dp(10)));
        et.setPadding(dp(14), dp(12), dp(14), dp(12));
        et.setSingleLine(true);
        et.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(10);
        parent.addView(et, lp);
        return et;
    }

    private void doChangePassword(final String oldPw, final String newPw) {
        new Thread(() -> {
            try {
                String body = "{\"user\":\"" + (user == null ? "admin" : user)
                        + "\",\"old\":\"" + jsonEsc(oldPw)
                        + "\",\"new\":\"" + jsonEsc(newPw) + "\"}";
                String resp = Http.postJson("http://" + host + ":8080/passwd", body);
                JSONObject j = new JSONObject(resp);
                ui.post(() -> {
                    if (j.optBoolean("ok")) {
                        toastLong("密码已修改，请重新登录");
                        getSharedPreferences("viewer_auth", MODE_PRIVATE).edit()
                                .remove("session").apply();
                        startActivity(new Intent(this, LoginActivity.class));
                        finish();
                    } else {
                        toastLong(j.optString("error", "修改失败"));
                    }
                });
            } catch (Throwable t) {
                ui.post(() -> toastLong("无法连接监控端"));
            }
        }, "pw").start();
    }

    private static String jsonEsc(String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private void toast(String m) {
        android.widget.Toast.makeText(this, m, android.widget.Toast.LENGTH_SHORT).show();
    }

    private void toastLong(String m) {
        android.widget.Toast.makeText(this, m, android.widget.Toast.LENGTH_LONG).show();
    }

    // ---------------------------------------------------------------- 工具

    private GradientDrawable topLine(int fill) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setStroke(2, 0xFF1F262F);
        return g;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
