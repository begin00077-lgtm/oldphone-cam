package com.oldphonecam.sender.discovery;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.util.Log;

import java.net.DatagramPacket;
import java.net.InetAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;

/**
 * 局域网广播器。
 *
 * 监控端每秒向局域网发送一次 UDP 广播，内容包含自己的 IP、端口、名称。
 * 观看端监听这个广播就能自动发现设备，无需手动输入 IP。
 *
 * 广播地址：255.255.255.255:9527（受限广播，所有设备都能收到）
 * 协议：纯文本，便于调试
 *   OLDPHONECAM|v1|ip=192.168.0.106|port=8080|name=旧手机监控|sn=xxx
 */
public class LanBroadcaster {

    private static final String TAG = "LanBroadcast";
    /** 广播端口，观看端监听这个端口 */
    public static final int DISCOVERY_PORT = 9527;
    private static final String MAGIC = "OLDPHONECAM";
    private static final long INTERVAL_MS = 1000;

    private final Context ctx;
    private final String deviceName;
    private final int httpPort;
    private volatile boolean running;
    private Thread worker;
    private WifiManager.MulticastLock lock;

    public LanBroadcaster(Context ctx, String deviceName, int httpPort) {
        this.ctx = ctx;
        this.deviceName = deviceName;
        this.httpPort = httpPort;
    }

    public void start() {
        if (running) return;
        running = true;
        try {
            // 广播需要在 WiFi 层持锁，否则锁屏后会被过滤
            WifiManager wm = (WifiManager) ctx.getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                lock = wm.createMulticastLock("oldphonecam-broadcast");
                lock.setReferenceCounted(false);
                lock.acquire();
            }
        } catch (Throwable t) {
            Log.w(TAG, "获取 WiFi 锁失败", t);
        }

        worker = new Thread(this::loop, "lan-broadcast");
        worker.setDaemon(true);
        worker.start();
        Log.i(TAG, "局域网广播已启动，端口 " + DISCOVERY_PORT);
    }

    private void loop() {
        MulticastSocket socket = null;
        try {
            socket = new MulticastSocket();
            socket.setBroadcast(true);
            InetAddress broadcast = InetAddress.getByName("255.255.255.255");

            while (running) {
                String ip = currentIp();
                if (ip != null) {
                    String msg = MAGIC + "|v1|ip=" + ip
                            + "|port=" + httpPort
                            + "|name=" + deviceName
                            + "|t=" + System.currentTimeMillis();
                    byte[] data = msg.getBytes("UTF-8");
                    try {
                        socket.send(new DatagramPacket(data, data.length,
                                broadcast, DISCOVERY_PORT));
                    } catch (Throwable ignored) {}
                }
                try { Thread.sleep(INTERVAL_MS); } catch (InterruptedException e) { break; }
            }
        } catch (Throwable t) {
            Log.w(TAG, "广播线程异常", t);
        } finally {
            if (socket != null) try { socket.close(); } catch (Throwable ignored) {}
            Log.i(TAG, "局域网广播已停止");
        }
    }

    /** 取当前 WiFi 的 IPv4 地址 */
    private String currentIp() {
        try {
            java.util.Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            while (nis.hasMoreElements()) {
                NetworkInterface ni = nis.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                String name = ni.getName();
                if (!name.startsWith("wlan")) continue;
                java.util.Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a instanceof java.net.Inet4Address && !a.isLoopbackAddress()) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    public void stop() {
        running = false;
        if (worker != null) {
            try { worker.interrupt(); worker.join(1000); } catch (Throwable ignored) {}
            worker = null;
        }
        try { if (lock != null) lock.release(); } catch (Throwable ignored) {}
        lock = null;
    }
}
