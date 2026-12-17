package com.oldphonecam.sender;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.hardware.Camera;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * 监控端主界面。
 *
 * 第一版目标：把设备真实能力（摄像头/编码器/麦克风）全部采样出来，供后续推流参数定档。
 * 不使用任何第三方库，SDK 24 可直接编译。
 */
public class MainActivity extends Activity {

    private static final int REQ_PERMS = 1001;

    private TextView statusText;
    private Button startBtn;
    private Button stopBtn;
    private final Handler ui = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        setContentView(buildUi());
        requestAllPermissions();
    }

    private View buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.parseColor("#101418"));

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(40), dp(20), dp(20));
        scroll.addView(root);

        TextView title = new TextView(this);
        title.setText("旧手机监控 · 采集端");
        title.setTextColor(Color.WHITE);
        title.setTextSize(22);
        title.setGravity(Gravity.CENTER);
        root.addView(title);

        statusText = new TextView(this);
        statusText.setText("正在检测设备能力…");
        statusText.setTextColor(Color.parseColor("#8fdf9b"));
        statusText.setTextSize(13);
        statusText.setTypeface(android.graphics.Typeface.MONOSPACE);
        statusText.setPadding(0, dp(16), 0, dp(16));
        selectable(statusText);
        root.addView(statusText, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);

        startBtn = new Button(this);
        startBtn.setText("启动监控");
        startBtn.setOnClickListener(v -> {
            startService(new Intent(this, MonitorService.class)
                    .setAction(MonitorService.ACTION_START));
            refreshRunning();
        });

        stopBtn = new Button(this);
        stopBtn.setText("停止");
        stopBtn.setOnClickListener(v -> {
            startService(new Intent(this, MonitorService.class)
                    .setAction(MonitorService.ACTION_STOP));
            refreshRunning();
        });

        row.addView(startBtn, new LinearLayout.LayoutParams(0, dp(48), 1f));
        row.addView(stopBtn, new LinearLayout.LayoutParams(0, dp(48), 1f));
        root.addView(row);

        Button probeBtn = new Button(this);
        probeBtn.setText("重新检测能力");
        probeBtn.setOnClickListener(v -> new Thread(this::probeAll, "probe").start());
        root.addView(probeBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48)));

        Button rootBtn = new Button(this);
        rootBtn.setText("检查 Root / 恢复开机自启");
        rootBtn.setOnClickListener(v -> new Thread(() -> {
            StringBuilder sb = new StringBuilder();
            sb.append("=== Root ===\n").append(RootHelper.describeRoot());
            sb.append("\n=== 开机自启 ===\n").append(RootHelper.installAutostart(this, getPackageName()));
            sb.append("\n=== 唤醒锁/省电 ===\n").append(RootHelper.optimizePower(this));
            post(sb.toString());
        }, "root").start());
        root.addView(rootBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48)));

        Button rtcBtn = new Button(this);
        rtcBtn.setText("启动推流（视频+声音）");
        rtcBtn.setOnClickListener(v -> {
            startService(new Intent(this, MonitorService.class)
                    .setAction(MonitorService.ACTION_START_RTC)
                    .putExtra(MonitorService.EXTRA_AUDIO, true));
            ui.postDelayed(this::refreshRtc, 1500);
        });
        root.addView(rtcBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48)));

        rtcInfo = new TextView(this);
        rtcInfo.setTextColor(Color.parseColor("#ffd479"));
        rtcInfo.setTextSize(14);
        rtcInfo.setTypeface(android.graphics.Typeface.MONOSPACE);
        rtcInfo.setPadding(0, dp(12), 0, dp(12));
        rtcInfo.setTextIsSelectable(true);
        root.addView(rtcInfo, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        return scroll;
    }

    private TextView rtcInfo;

    /** 显示推流状态、配对令牌和地址（对着这个地址在观看端连接）。 */
    private void refreshRtc() {
        if (rtcInfo == null) return;
        StringBuilder sb = new StringBuilder();
        sb.append("状态: ").append(MonitorService.rtcState).append('\n');
        String ip = MonitorService.localIp;
        String tk = MonitorService.pairToken;
        if (ip != null) {
            sb.append("地址: http://").append(ip).append(':')
              .append(com.oldphonecam.sender.rtc.SignalingServer.PORT).append('\n');
        }
        if (tk != null) {
            sb.append("配对令牌: ").append(tk).append('\n');
        } else {
            sb.append("（未启动推流）\n");
        }
        rtcInfo.setText(sb.toString());
        ui.postDelayed(this::refreshRtc, 2000);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshRunning();
        refreshRtc();
        new Thread(this::probeAll, "probe").start();
    }

    private void refreshRunning() {
        boolean running = MonitorService.isRunning;
        statusText.append("\n\n[服务状态] " + (running ? "运行中" : "已停止"));
    }

    private void post(String text) {
        ui.post(() -> {
            statusText.setText(text);
        });
    }

    // ---------------------------------------------------------------- 能力采样

    private void probeAll() {
        try {
            probeAllInner();
        } catch (Throwable t) {
            // 任何探测异常都不能把进程带崩
            post("能力探测异常:\n" + android.util.Log.getStackTraceString(t));
        }
    }

    /** isHardwareAccelerated() 仅 API 29+ 存在，低版本按名字猜（OMX.google.* 为软编）。 */
    private static boolean isHwAccelerated(MediaCodecInfo info) {
        try {
            java.lang.reflect.Method m =
                    MediaCodecInfo.class.getMethod("isHardwareAccelerated");
            return (Boolean) m.invoke(info);
        } catch (Throwable ignored) {
            String n = info.getName().toLowerCase(java.util.Locale.ROOT);
            return !n.startsWith("omx.google.") && !n.contains(".sw.");
        }
    }

    private void probeAllInner() {
        StringBuilder sb = new StringBuilder();
        sb.append("设备: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n');
        sb.append("Android: ").append(Build.VERSION.RELEASE)
          .append(" (SDK ").append(Build.VERSION.SDK_INT).append(")\n");
        sb.append("ABI: ").append(Build.SUPPORTED_ABIS[0]).append('\n');

        sb.append("\n=== 摄像头 (Camera2) ===\n");
        try {
            CameraManager cm = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
            for (String id : cm.getCameraIdList()) {
                CameraCharacteristics cc = cm.getCameraCharacteristics(id);
                Integer facing = cc.get(CameraCharacteristics.LENS_FACING);
                String dir = facing == null ? "?" :
                        (facing == CameraCharacteristics.LENS_FACING_BACK ? "后置" : "前置");
                sb.append("camera ").append(id).append(": ").append(dir);

                int[] af = cc.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
                sb.append("  AF模式=").append(af == null ? "-" : java.util.Arrays.toString(af));

                android.util.Range<Integer>[] fps = cc.get(
                        CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
                if (fps != null) {
                    sb.append("  FPS候选=").append(fps.length);
                }

                android.util.Size[] sizes = cc.get(
                        CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                        .getOutputSizes(android.media.MediaRecorder.class);
                if (sizes != null) {
                    sb.append("\n  录制尺寸: ");
                    for (int i = 0; i < sizes.length; i++) {
                        if (i > 0) sb.append(", ");
                        sb.append(sizes[i].getWidth()).append('x').append(sizes[i].getHeight());
                    }
                }
                sb.append('\n');
            }
        } catch (CameraAccessException | NullPointerException e) {
            sb.append("Camera2 不可用: ").append(e).append('\n');
        }

        sb.append("\n=== 编码器 (MediaCodec) ===\n");
        MediaCodecList list = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
        for (MediaCodecInfo info : list.getCodecInfos()) {
            if (!info.isEncoder()) continue;
            for (String type : info.getSupportedTypes()) {
                if (!"video/avc".equals(type) && !"video/hevc".equals(type)
                        && !"audio/opus".equals(type) && !"audio/aac".equals(type)) {
                    continue;
                }
                // isHardwareAccelerated() 是 API 29 新增，Android 7 上调用会抛
                // NoSuchMethodError（未捕获会直接杀掉进程）。这里反射兜底。
                String hw = isHwAccelerated(info) ? "硬" : "软";
                sb.append(info.getName()).append(" (").append(type).append(", ")
                  .append(hw).append(")\n");
                // 只对 720p/1080p 采样，避免输出爆炸
                if ("video/avc".equals(type)) {
                    try {
                        MediaCodecInfo.CodecCapabilities cap = info.getCapabilitiesForType(type);
                        MediaCodecInfo.VideoCapabilities vc = cap.getVideoCapabilities();
                        if (vc != null) {
                            boolean s720 = vc.isSizeSupported(1280, 720);
                            boolean s1080 = vc.isSizeSupported(1920, 1080);
                            int maxInst = cap.getMaxSupportedInstances();
                            sb.append("    720p=").append(s720)
                              .append(", 1080p=").append(s1080)
                              .append(", 实例=").append(maxInst).append('\n');
                        }
                    } catch (Exception e) {
                        sb.append("    能力查询失败: ").append(e).append('\n');
                    }
                }
            }
        }

        sb.append("\n=== 麦克风 (旧 Camera API) ===\n");
        Camera.CameraInfo[] mics = null;
        try {
            int n = Camera.getNumberOfCameras();
            sb.append("旧 Camera API 可用: ").append(n).append(" 路\n");
            for (int i = 0; i < n; i++) {
                Camera.CameraInfo ci = new Camera.CameraInfo();
                Camera.getCameraInfo(i, ci);
                sb.append("  cam").append(i).append(" facing=")
                  .append(ci.facing == Camera.CameraInfo.CAMERA_FACING_BACK ? "后" : "前")
                  .append('\n');
            }
        } catch (Exception e) {
            sb.append("旧 Camera API 异常: ").append(e).append('\n');
        }

        sb.append("\n=== 音频 ===\n");
        try {
            android.media.AudioManager am = (android.media.AudioManager)
                    getSystemService(Context.AUDIO_SERVICE);
            sb.append("采样率=").append(am.getProperty(
                    android.media.AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)).append("Hz");
            sb.append(" 帧大小=").append(am.getProperty(
                    android.media.AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)).append('\n');
        } catch (Exception e) {
            sb.append("音频查询失败: ").append(e).append('\n');
        }

        post(sb.toString());
    }

    // ---------------------------------------------------------------- 权限

    private void requestAllPermissions() {
        List<String> need = new ArrayList<>();
        for (String p : new String[]{
                Manifest.permission.CAMERA,
                Manifest.permission.RECORD_AUDIO,
                Manifest.permission.READ_EXTERNAL_STORAGE,
                Manifest.permission.WRITE_EXTERNAL_STORAGE}) {
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) need.add(p);
        }
        if (!need.isEmpty()) {
            requestPermissions(need.toArray(new String[0]), REQ_PERMS);
        }
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] results) {
        super.onRequestPermissionsResult(req, perms, results);
        List<String> denied = new ArrayList<>();
        for (int i = 0; i < perms.length; i++) {
            if (results[i] != PackageManager.PERMISSION_GRANTED) denied.add(perms[i]);
        }
        if (!denied.isEmpty()) {
            new AlertDialog.Builder(this)
                    .setTitle("权限不足")
                    .setMessage("监控需要摄像头和麦克风权限，请到设置里手动开启：\n" + denied)
                    .setPositiveButton("知道了", null)
                    .show();
        }
        new Thread(this::probeAll, "probe").start();
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    @SuppressWarnings("deprecation")
    private static void selectable(TextView tv) {
        tv.setTextIsSelectable(true);
    }
}
