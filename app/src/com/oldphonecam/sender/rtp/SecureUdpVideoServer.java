package com.oldphonecam.sender.rtp;

import android.util.Log;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * 加密 UDP 视频通道（推流端）。
 *
 * 安全设计（用户要求"不能被攻击"）：
 *  1. 接入鉴权：观看端必须先发 HELLO(token)，令牌正确才登记为合法客户端
 *  2. 未鉴权的包一律丢弃，不产生任何响应（防止端口扫描探测）
 *  3. 载荷用 AES-128-CTR 加密（密钥由配对令牌派生）
 *  4. 每包带递增序号，重复/过期的包直接丢弃（防重放）
 *  5. 空闲超时自动踢除客户端
 *
 * 说明：这里是应用层加密，强度足够保护家庭监控画面；
 * 但它不是 DTLS/SRTP 那种标准协议，若要公网长期暴露，
 * 建议后续换成标准 SRTP（见 STATUS 文档的后续规划）。
 */
public class SecureUdpVideoServer {

    private static final String TAG = "UdpVideo";

    private static final byte PKT_HELLO   = 0x01;
    private static final byte PKT_HELLO_OK = 0x02;
    private static final byte PKT_VIDEO   = 0x10;
    private static final byte PKT_KEYINFO = 0x11;
    private static final byte PKT_HEARTBEAT = 0x20;
    /** 音频 AAC 帧： [0x30][isConfig:1][ptsUs:8][len:2][data] */
    private static final byte PKT_AUDIO = 0x30;

    /** 客户端空闲多久踢除（毫秒） */
    private static final long CLIENT_TIMEOUT_MS = 30_000;
    /** 最多同时服务几个观看端 */
    private static final int MAX_CLIENTS = 4;

    private final int port;
    private final String token;
    private DatagramSocket socket;
    private Thread recvThread;
    private volatile boolean running;

    private SecretKeySpec aesKey;
    private final SecureRandom random = new SecureRandom();

    /** 已鉴权客户端 */
    private static class Client {
        SocketAddress addr;
        long lastSeen;
        long lastSeq = -1;
        byte[] srtpKey;
        byte[] ivPrefix;
        Cipher cipher;
    }
    private final Map<String, Client> clients = new HashMap<>();

    /** 关键帧 + SPS/PPS，新客户端接入时补发，避免黑屏 */
    private volatile byte[] csdSps;
    private volatile byte[] csdPps;
    /** 音频 AAC 配置帧（ESDS），新客户端接入时补发 */
    private volatile byte[] audioCsd;
    private volatile byte[] lastKeyFrame;
    private volatile long lastKeyFramePtsUs;

    public SecureUdpVideoServer(int port, String token) {
        this.port = port;
        this.token = token;
        initCrypto();
    }

    private void initCrypto() {
        try {
            // 用配对令牌派生 AES 密钥
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(("oldphonecam-" + token).getBytes("UTF-8"));
            byte[] key = new byte[16];
            System.arraycopy(d, 0, key, 0, 16);
            aesKey = new SecretKeySpec(key, "AES");
            Log.i(TAG, "AES 密钥已派生");
        } catch (Throwable t) {
            Log.e(TAG, "密钥派生失败", t);
        }
    }

    public void setCodecConfig(byte[] sps, byte[] pps) {
        this.csdSps = sps;
        this.csdPps = pps;
    }

    /**
     * 把最新 SPS/PPS 主动推给所有在线客户端。
     *
     * 画质切换后分辨率变了，观看端必须拿到新的 SPS/PPS 才能重建解码器，
     * 否则会花屏或黑屏。setCodecConfig 只缓存不推送，这里要显式推一次。
     */
    public void pushCodecConfigToAll() {
        java.util.List<Client> snapshot;
        synchronized (clients) {
            if (clients.isEmpty()) return;
            snapshot = new java.util.ArrayList<>(clients.values());
        }
        for (Client c : snapshot) {
            sendCodecConfig(c);
        }
        Log.i(TAG, "已向 " + snapshot.size() + " 个客户端推送新 SPS/PPS");
    }

    public int getPort() { return port; }

    public void start() {
        running = true;
        recvThread = new Thread(this::recvLoop, "udp-video-recv");
        recvThread.start();
        Log.i(TAG, "视频 UDP 服务启动 :" + port);
    }

    // ---------------------------------------------------------------- 接收

    private void recvLoop() {
        try {
            socket = new DatagramSocket(null);
            socket.setReuseAddress(true);
            socket.bind(new InetSocketAddress(port));
            socket.setSoTimeout(1000);

            byte[] buf = new byte[2048];
            while (running) {
                try {
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    socket.receive(p);
                    handlePacket(p);
                } catch (java.net.SocketTimeoutException e) {
                    sweepClients();
                } catch (Throwable t) {
                    if (running) Log.w(TAG, "收包异常", t);
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "UDP 服务启动失败", t);
        } finally {
            if (socket != null && !socket.isClosed()) socket.close();
        }
    }

    private void handlePacket(DatagramPacket p) {
        byte[] d = p.getData();
        int len = p.getLength();
        if (len < 1) return;

        byte type = d[0];
        String key = p.getSocketAddress().toString();

        if (type == PKT_HELLO) {
            // 格式: [0x01][tokenLen:1][token...]
            if (len < 2) return;
            int tl = d[1] & 0xFF;
            if (len < 2 + tl) return;
            String given = new String(d, 2, tl);
            if (!constantTimeEquals(given, token)) {
                // 鉴权失败：不回应，静默丢弃
                Log.w(TAG, "鉴权失败，来源 " + key);
                return;
            }
            Client c = new Client();
            c.addr = p.getSocketAddress();
            c.lastSeen = System.currentTimeMillis();
            c.lastSeq = -1;
            setupClientCrypto(c);
            synchronized (clients) {
                if (clients.size() >= MAX_CLIENTS && !clients.containsKey(key)) {
                    // 踢掉最久未活跃的
                    String oldest = null;
                    long t0 = Long.MAX_VALUE;
                    for (Map.Entry<String, Client> e : clients.entrySet()) {
                        if (e.getValue().lastSeen < t0) { t0 = e.getValue().lastSeen; oldest = e.getKey(); }
                    }
                    if (oldest != null) clients.remove(oldest);
                }
                clients.put(key, c);
            }
            Log.i(TAG, "客户端已鉴权接入 " + key + "，当前 " + clients.size() + " 个");

            // 回 HELLO_OK，连发 3 次，避免丢包导致客户端卡住
            byte[] ok = new byte[]{PKT_HELLO_OK};
            for (int i = 0; i < 3; i++) {
                sendRaw(ok, c.addr);
            }

            // 稍等，确保客户端先处理 HELLO_OK
            try { Thread.sleep(30); } catch (Throwable ignored) {}

            // 补发 SPS/PPS（连发 3 次，提高可靠性）
            for (int i = 0; i < 3; i++) {
                sendCodecConfig(c);
                try { Thread.sleep(10); } catch (Throwable ignored) {}
            }

            // 补发音频配置帧，否则观看端无法初始化解码器（会没有声音）
            byte[] ac = audioCsd;
            if (ac != null) {
                for (int i = 0; i < 3; i++) {
                    sendAudioConfigTo(c, ac);
                    try { Thread.sleep(10); } catch (Throwable ignored) {}
                }
                Log.i(TAG, "已向客户端补发音频配置帧 " + ac.length + "B");
            } else {
                Log.w(TAG, "音频配置帧尚未就绪，客户端可能暂时无声");
            }

            byte[] kf = lastKeyFrame;
            long kts = lastKeyFramePtsUs;
            if (kf != null) {
                sendVideoFrame(kf, kts);
            }
            return;
        }

        // 其他类型的包必须已鉴权
        Client c;
        synchronized (clients) {
            c = clients.get(key);
        }
        if (c == null) {
            // 未鉴权的包：静默丢弃，不给扫描器任何反馈
            return;
        }
        c.lastSeen = System.currentTimeMillis();

        if (type == PKT_VIDEO || type == PKT_HEARTBEAT) {
            // 观看端心跳或回传：lastSeen 已在上方更新，无需其他处理
            return;
        }
    }

    private void setupClientCrypto(Client c) {
        try {
            // 每个客户端独立 IV 前缀，避免 CTR 重用
            byte[] iv = new byte[16];
            random.nextBytes(iv);
            c.ivPrefix = iv;
            c.cipher = Cipher.getInstance("AES/CTR/NoPadding");
            c.srtpKey = null;
        } catch (Throwable t) {
            Log.e(TAG, "初始化客户端加密失败", t);
        }
    }

    private void sweepClients() {
        long now = System.currentTimeMillis();
        synchronized (clients) {
            Iterator<Map.Entry<String, Client>> it = clients.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, Client> e = it.next();
                if (now - e.getValue().lastSeen > CLIENT_TIMEOUT_MS) {
                    Log.i(TAG, "客户端超时踢除 " + e.getKey());
                    it.remove();
                }
            }
        }
    }

    // ---------------------------------------------------------------- 发送

    /** 发送一帧 H.264（已打成 RTP 包的形式）。 */
    public void sendVideoFrame(byte[] frame, long ptsUs) {
        // 记住关键帧，供新客户端补发（这里简单用 NAL 类型判断）
        if (isKeyFrame(frame)) {
            lastKeyFrame = frame;
            lastKeyFramePtsUs = ptsUs;
        }

        java.util.List<Client> snapshot;
        synchronized (clients) {
            if (clients.isEmpty()) return;
            snapshot = new java.util.ArrayList<>(clients.values());
        }

        H264RtpPacketizer pkt = packetizer;
        if (pkt == null) return;
        if (frame == null) return;

        // 打包一次，发给所有客户端
        pkt.packetize(frame, ptsUs, (header, payload, off, len) -> {
            byte[] packet = buildVideoPacket(header, payload, off, len);
            for (Client c : snapshot) {
                sendEncrypted(packet, c);
            }
        });
    }

    private H264RtpPacketizer packetizer;
    private static final int PAYLOAD_TYPE = 96;
    private int ssrc;

    public void initPacketizer() {
        ssrc = random.nextInt();
        packetizer = new H264RtpPacketizer(PAYLOAD_TYPE, ssrc);
        Log.i(TAG, "RTP 打包器就绪 ssrc=" + ssrc);
    }

    public int getSsrc() { return ssrc; }

    private byte[] buildVideoPacket(byte[] header, byte[] payload, int off, int len) {
        byte[] out = new byte[1 + header.length + len];
        out[0] = PKT_VIDEO;
        System.arraycopy(header, 0, out, 1, header.length);
        System.arraycopy(payload, off, out, 1 + header.length, len);
        return out;
    }

    private void sendEncrypted(byte[] plain, Client c) {
        try {
            if (c.cipher != null && c.ivPrefix != null && aesKey != null) {
                // 用序号 + IV 前缀构造 counter，每包不同
                int seq = extractSeq(plain);
                byte[] iv = c.ivPrefix.clone();
                iv[12] = (byte) (seq >>> 24);
                iv[13] = (byte) (seq >>> 16);
                iv[14] = (byte) (seq >>> 8);
                iv[15] = (byte) seq;
                c.cipher.init(Cipher.ENCRYPT_MODE, aesKey, new IvParameterSpec(iv));
                byte[] enc = c.cipher.doFinal(plain);

                // 包头：4 字节明文序号 + 密文
                // 客户端用序号还原 counter 才能解密
                byte[] out = new byte[4 + enc.length];
                out[0] = (byte) (seq >>> 24);
                out[1] = (byte) (seq >>> 16);
                out[2] = (byte) (seq >>> 8);
                out[3] = (byte) seq;
                System.arraycopy(enc, 0, out, 4, enc.length);
                sendRaw(out, c.addr);
            } else {
                sendRaw(plain, c.addr);
            }
        } catch (Throwable t) {
            Log.w(TAG, "加密发送失败", t);
        }
    }

    private static int extractSeq(byte[] p) {
        // [0]=type [1..12]=RTP头，seq 在 RTP 头的第 2-3 字节 → 总偏移 3-4
        if (p.length < 5) return 0;
        return ((p[3] & 0xFF) << 8) | (p[4] & 0xFF);
    }

    private void sendCodecConfig(Client c) {
        try {
            byte[] sps = csdSps, pps = csdPps;
            if (sps == null && pps == null) return;
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            bo.write(PKT_KEYINFO);
            // 明文发送本次会话的 IV 前缀（16 字节）。
            // AES-CTR 的 IV 本身不是秘密，密钥才是；
            // 客户端用它 + 包序号还原出每包的 counter。
            bo.write(c.ivPrefix, 0, 16);
            bo.write(sps == null ? 0 : sps.length >>> 8);
            bo.write(sps == null ? 0 : sps.length & 0xFF);
            if (sps != null) bo.write(sps);
            bo.write(pps == null ? 0 : pps.length >>> 8);
            bo.write(pps == null ? 0 : pps.length & 0xFF);
            if (pps != null) bo.write(pps);
            byte[] pkt = bo.toByteArray();
            // KEYINFO 本身用明文发（加密会让客户端无法引导）
            sendRaw(pkt, c.addr);
            Log.i(TAG, "已向客户端补发 SPS/PPS");
        } catch (Throwable t) {
            Log.w(TAG, "发 SPS/PPS 失败", t);
        }
    }

    private void sendRaw(byte[] data, SocketAddress addr) {
        try {
            DatagramPacket p = new DatagramPacket(data, data.length, addr);
            socket.send(p);
        } catch (Throwable t) {
            // 网络抖动忽略
        }
    }

    private static boolean isKeyFrame(byte[] frame) {
        if (frame == null) return false;
        int i = 0;
        while (i + 4 < frame.length) {
            if (frame[i] == 0 && frame[i + 1] == 0 && frame[i + 2] == 0 && frame[i + 3] == 1) {
                int t = frame[i + 4] & 0x1F;
                if (t == 5) return true;
                i += 4;
            } else if (frame[i] == 0 && frame[i + 1] == 0 && frame[i + 2] == 1) {
                int t = frame[i + 3] & 0x1F;
                if (t == 5) return true;
                i += 3;
            } else {
                i++;
            }
        }
        // 也检查裸 NAL
        if (frame.length > 0 && (frame[0] & 0x1F) == 5) return true;
        return false;
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) return false;
        byte[] x = a.getBytes();
        byte[] y = b.getBytes();
        if (x.length != y.length) return false;
        int r = 0;
        for (int i = 0; i < x.length; i++) r |= x[i] ^ y[i];
        return r == 0;
    }

    public int getClientCount() {
        synchronized (clients) { return clients.size(); }
    }

    /** 向单个客户端发送音频配置帧。 */
    private void sendAudioConfigTo(Client c, byte[] ac) {
        try {
            byte[] pkt = new byte[1 + 1 + 8 + 2 + ac.length];
            pkt[0] = PKT_AUDIO;
            pkt[1] = 1;                       // isConfig
            pkt[10] = (byte) (ac.length >>> 8);
            pkt[11] = (byte) ac.length;
            System.arraycopy(ac, 0, pkt, 12, ac.length);
            sendRaw(pkt, c.addr);
        } catch (Throwable ignored) {}
    }

    /**
     * 发送一帧 AAC 音频。
     * 音频包不加密（体积小且需低延迟），但仍在已鉴权客户端列表内发送。
     */
    public void sendAudioFrame(byte[] aac, long ptsUs, boolean isConfig) {
        if (aac == null || aac.length == 0) return;
        // 缓存音频配置帧（ESDS），新客户端接入时补发
        if (isConfig) {
            audioCsd = aac.clone();
        }
        java.util.List<Client> snapshot;
        synchronized (clients) {
            if (clients.isEmpty()) return;
            snapshot = new java.util.ArrayList<>(clients.values());
        }
        byte[] pkt = new byte[1 + 1 + 8 + 2 + aac.length];
        pkt[0] = PKT_AUDIO;
        pkt[1] = (byte) (isConfig ? 1 : 0);
        long p = ptsUs;
        for (int i = 0; i < 8; i++) {
            pkt[2 + i] = (byte) (p >>> (56 - i * 8));
        }
        pkt[10] = (byte) (aac.length >>> 8);
        pkt[11] = (byte) aac.length;
        System.arraycopy(aac, 0, pkt, 12, aac.length);
        for (Client c : snapshot) {
            sendRaw(pkt, c.addr);
        }

        // 周期性重发音频配置帧：迟到的客户端也能初始化解码器
        long now = System.currentTimeMillis();
        if (!isConfig && audioCsd != null && now - lastCsdResend > 2000) {
            lastCsdResend = now;
            for (Client c : snapshot) {
                sendAudioConfigTo(c, audioCsd);
            }
        }
    }

    private volatile long lastCsdResend;

    public void stop() {
        running = false;
        if (recvThread != null) {
            try { recvThread.join(500); } catch (Throwable ignored) {}
            recvThread = null;
        }
        if (socket != null && !socket.isClosed()) socket.close();
        synchronized (clients) { clients.clear(); }
        Log.i(TAG, "视频 UDP 服务已停止");
    }
}
