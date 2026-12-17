package com.oldphonecam.viewer;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.net.DatagramPacket;
import java.net.InetAddress;
import java.net.MulticastSocket;
import java.util.HashMap;
import java.util.Map;

/**
 * 局域网自动发现。
 *
 * 监听监控端每秒发出的 UDP 广播（端口 9527），
 * 自动获知它的 IP 和端口，无需用户手动输入。
 *
 * 换 WiFi、IP 变化都能自动跟上。
 */
public class LanDiscovery {

    private static final String TAG = "LanDiscovery";
    public static final int DISCOVERY_PORT = 9527;

    /** 发现结果 */
    public static class Device {
        public String ip;
        public int port;
        public String name;
        public long lastSeen;
    }

    public interface Listener {
        /** 发现或更新了一台设备 */
        void onDeviceFound(Device d);
        /** 设备离线（超时未广播） */
        void onDeviceLost(Device d);
    }

    private final Context ctx;
    private final Listener listener;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Map<String, Device> devices = new HashMap<>();
    private volatile boolean running;
    private Thread worker;
    private WifiManager.MulticastLock lock;
    private long lastCleanup;

    public LanDiscovery(Context ctx, Listener l) {
        this.ctx = ctx.getApplicationContext();
        this.listener = l;
    }

    public void start() {
        if (running) return;
        running = true;
        try {
            WifiManager wm = (WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                lock = wm.createMulticastLock("oldphonecam-discovery");
                lock.setReferenceCounted(false);
                lock.acquire();
            }
        } catch (Throwable t) {
            Log.w(TAG, "获取 WiFi 锁失败", t);
        }
        worker = new Thread(this::loop, "lan-discovery");
        worker.setDaemon(true);
        worker.start();
        Log.i(TAG, "开始监听局域网广播");
    }

    private void loop() {
        MulticastSocket socket = null;
        try {
            socket = new MulticastSocket(DISCOVERY_PORT);
            socket.setBroadcast(true);
            socket.setSoTimeout(1000);
            // 加入组播组，兼容部分路由器
            try {
                socket.joinGroup(InetAddress.getByName("224.0.0.251"));
            } catch (Throwable ignored) {}

            byte[] buf = new byte[1024];
            while (running) {
                try {
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    socket.receive(p);
                    String msg = new String(p.getData(), 0, p.getLength(), "UTF-8");
                    handle(msg);
                } catch (java.net.SocketTimeoutException e) {
                    // 正常超时，用来做离线检查
                } catch (Throwable t) {
                    if (!running) break;
                }
                checkTimeout();
            }
        } catch (Throwable t) {
            Log.w(TAG, "监听线程异常", t);
        } finally {
            if (socket != null) try { socket.close(); } catch (Throwable ignored) {}
            Log.i(TAG, "停止监听");
        }
    }

    private void handle(String msg) {
        try {
            if (!msg.startsWith("OLDPHONECAM|")) return;
            String[] parts = msg.split("\\|");
            String ip = null, name = "监控";
            int port = 8080;
            for (String p : parts) {
                if (p.startsWith("ip=")) ip = p.substring(3);
                else if (p.startsWith("port=")) port = Integer.parseInt(p.substring(5));
                else if (p.startsWith("name=")) name = p.substring(5);
            }
            if (ip == null) return;

            final Device d;
            synchronized (devices) {
                Device existing = devices.get(ip);
                if (existing == null) {
                    existing = new Device();
                    existing.ip = ip;
                    devices.put(ip, existing);
                }
                existing.port = port;
                existing.name = name;
                existing.lastSeen = System.currentTimeMillis();
                d = existing;
            }
            ui.post(() -> {
                if (listener != null) listener.onDeviceFound(d);
            });
        } catch (Throwable ignored) {}
    }

    /** 10 秒没广播就认为离线 */
    private void checkTimeout() {
        long now = System.currentTimeMillis();
        if (now - lastCleanup < 3000) return;
        lastCleanup = now;
        java.util.List<Device> lost = new java.util.ArrayList<>();
        synchronized (devices) {
            java.util.Iterator<Map.Entry<String, Device>> it = devices.entrySet().iterator();
            while (it.hasNext()) {
                Device d = it.next().getValue();
                if (now - d.lastSeen > 10_000) {
                    lost.add(d);
                    it.remove();
                }
            }
        }
        if (!lost.isEmpty()) {
            ui.post(() -> {
                for (Device d : lost) {
                    if (listener != null) listener.onDeviceLost(d);
                }
            });
        }
    }

    /** 当前已知设备 */
    public java.util.List<Device> getDevices() {
        synchronized (devices) {
            return new java.util.ArrayList<>(devices.values());
        }
    }

    public void stop() {
        running = false;
        if (worker != null) {
            try { worker.interrupt(); worker.join(1500); } catch (Throwable ignored) {}
            worker = null;
        }
        try { if (lock != null) lock.release(); } catch (Throwable ignored) {}
        lock = null;
    }
}
