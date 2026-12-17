package com.oldphonecam.viewer;

import android.util.Log;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Map;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * 接收加密 UDP 视频流并还原成 H.264 访问单元。
 *
 * 与推流端 SecureUdpVideoServer 对应：
 *   发 HELLO(token) -> 收 HELLO_OK
 *   收 KEYINFO(SPS/PPS) -> 传给解码器
 *   收 VIDEO(RTP 包) -> 解 RTP -> 拼回完整帧
 */
public class UdpVideoReceiver {

    private static final String TAG = "UdpVideoRx";

    private static final byte PKT_HELLO   = 0x01;
    private static final byte PKT_HELLO_OK = 0x02;
    private static final byte PKT_VIDEO   = 0x10;
    private static final byte PKT_KEYINFO = 0x11;

    public interface Listener {
        void onCodecConfig(byte[] sps, byte[] pps);
        void onFrame(byte[] annexB, boolean keyFrame, long ptsUs);
        void onConnected();
        void onError(String msg);
        void onStats(int fps, int kbps, int lost);
        /** 检测到 RTP 丢包，画面可能出现马赛克块。 */
        default void onPacketLoss(int count) {}
        /** 收到 AAC 音频帧。 */
        default void onAudio(byte[] aac, long ptsUs, boolean isConfig) {}
    }

    private final String host;
    private final int port;
    private final String token;
    private final Listener listener;

    private DatagramSocket socket;
    private Thread thread;
    private volatile boolean running;

    /** 心跳包类型（推流端只更新 lastSeen，不回包） */
    private static final byte PKT_HEARTBEAT = 0x20;
    private static final byte PKT_AUDIO = 0x30;
    private volatile long lastHeartbeat;
    /** 最近一次收到任意有效包的时间，用于检测监控端重启 */
    private volatile long lastRecvAt;

    private SecretKeySpec aesKey;
    private byte[] ivPrefix;   // 由 KEYINFO 后从服务端首个包推断；这里简化处理
    private Cipher cipher;

    // FU-A 重组
    private ByteArrayOutputStreamEx frameBuf = new ByteArrayOutputStreamEx();
    private long curPts;
    private boolean curKey;
    private boolean assembling;

    // 统计
    private long frames;
    private long bytes;
    private long lastTick;
    private long lastFrames;
    private long lastBytes;

    // 丢包检测：UDP 无重传，丢包会在画面上形成马赛克块
    private int lastSeq = -1;
    private long totalPackets;
    private long lostPackets;
    private long audioRxCount;
    private long lastAudioLog;

    public UdpVideoReceiver(String host, int port, String token, Listener l) {
        this.host = host;
        this.port = port;
        this.token = token;
        this.listener = l;
        initCrypto();
    }

    private void initCrypto() {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(("oldphonecam-" + token).getBytes("UTF-8"));
            byte[] key = new byte[16];
            System.arraycopy(d, 0, key, 0, 16);
            aesKey = new SecretKeySpec(key, "AES");
            cipher = Cipher.getInstance("AES/CTR/NoPadding");
            Log.i(TAG, "AES 密钥已派生");
        } catch (Throwable t) {
            Log.e(TAG, "密钥派生失败", t);
        }
    }

    public void start() {
        running = true;
        thread = new Thread(this::runForever, "udp-rx");
        thread.start();
    }

    /**
     * 外层重试循环。
     *
     * 监控端重启会导致 UDP socket 失效（recvfrom 抛 SocketException）。
     * 这里捕获后重建 socket 并重新鉴权，实现断线自愈，无需用户重开 App。
     */
    private void runForever() {
        int failures = 0;
        while (running) {
            try {
                run();
                failures = 0;
            } catch (Throwable t) {
                if (!running) break;
                Log.w(TAG, "接收循环异常，准备重连: " + t);
            }
            if (!running) break;
            failures++;
            // 退避：1s, 2s, 3s 最多
            long wait = Math.min(3000, 1000L * failures);
            Log.i(TAG, "第 " + failures + " 次重连，" + wait + "ms 后重试");
            try { Thread.sleep(wait); } catch (InterruptedException e) { break; }
        }
    }

    /**
     * 监控端重启后，旧的解码器配置和分片缓存都失效了。
     * 这里通知上层重新等关键帧，避免用旧 SPS/PPS 解新流导致花屏。
     */
    private void resetDecoderState() {
        try {
            frameBuf.reset();
            assembling = false;
            curKey = false;
            Log.i(TAG, "已清空分片缓存，等待新的关键帧");
        } catch (Throwable ignored) {}
    }

    private void run() throws Exception {
        try {
            InetAddress addr = InetAddress.getByName(host);
            socket = new DatagramSocket();
            socket.setSoTimeout(2000);
            socket.connect(addr, port);

            // 1) 发送 HELLO
            byte[] tb = token.getBytes("UTF-8");
            byte[] hello = new byte[2 + tb.length];
            hello[0] = PKT_HELLO;
            hello[1] = (byte) tb.length;
            System.arraycopy(tb, 0, hello, 2, tb.length);
            socket.send(new DatagramPacket(hello, hello.length));
            Log.i(TAG, "已发送 HELLO，等待鉴权…");

            lastTick = System.currentTimeMillis();
            lastRecvAt = System.currentTimeMillis();
            byte[] buf = new byte[4096];
            boolean authed = false;

            while (running) {
                // 每 5 秒发一次心跳，防止被服务端判为超时踢除
                long nowMs = System.currentTimeMillis();
                if (authed && nowMs - lastHeartbeat > 5000) {
                    lastHeartbeat = nowMs;
                    try {
                        byte[] hb = new byte[]{PKT_HEARTBEAT};
                        socket.send(new DatagramPacket(hb, hb.length));
                    } catch (Throwable ignored) {}
                }
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                try {
                    socket.receive(p);
                } catch (java.net.SocketTimeoutException e) {
                    // 超过 3 秒没收到任何包 → 监控端可能重启了，重新鉴权
                    long idle = System.currentTimeMillis() - lastRecvAt;
                    if (!authed || idle > 3000) {
                        if (authed) {
                            Log.w(TAG, "超过 " + idle + "ms 无数据，重新发起鉴权（监控端可能重启）");
                            authed = false;
                            resetDecoderState();
                        }
                        try {
                            socket.send(new DatagramPacket(hello, hello.length));
                        } catch (Throwable ignored) {}
                    }
                    continue;
                }
                int len = p.getLength();
                if (len < 1) continue;

                lastRecvAt = System.currentTimeMillis();
                authed = true;
                handle(buf, len);
                tick();
            }
        } finally {
            if (socket != null && !socket.isClosed()) socket.close();
            socket = null;
        }
    }

    private void tick() {
        long now = System.currentTimeMillis();
        long dt = now - lastTick;
        if (dt >= 1000) {
            int fps = (int) ((frames - lastFrames) * 1000 / dt);
            int kbps = (int) ((bytes - lastBytes) * 8 / dt);
            listener.onStats(fps, kbps, 0);
            lastFrames = frames;
            lastBytes = bytes;
            lastTick = now;
        }
    }

    private void handle(byte[] d, int len) {
        try {
            // 明文控制包：HELLO_OK / KEYINFO
            if (len > 0 && d[0] == PKT_HELLO_OK) {
                if (!authed0) {
                    authed0 = true;
                    Log.i(TAG, "鉴权成功");
                    listener.onConnected();
                }
                return;
            }
            if (len > 0 && d[0] == PKT_KEYINFO) {
                // 严格校验：KEYINFO = type(1)+iv(16)+slen(2)+sps+plen(2)+pps
                if (len >= 19) {
                    int slen = ((d[17] & 0xFF) << 8) | (d[18] & 0xFF);
                    if (slen > 0 && slen <= 64 && 19 + slen + 2 <= len) {
                        int plen = ((d[19 + slen] & 0xFF) << 8) | (d[20 + slen] & 0xFF);
                        if (plen > 0 && plen <= 64 && 21 + slen + plen <= len) {
                            parseKeyInfo(d, len);
                            return;
                        }
                    }
                }
                return;   // 长度不对，丢弃
            }

        // 音频包：[0x30][isConfig:1][ptsUs:8][len:2][aac]，明文不加密
        if (len > 12 && d[0] == PKT_AUDIO) {
            boolean isConfig = d[1] == 1;
            long pts = 0;
            for (int i = 0; i < 8; i++) {
                pts = (pts << 8) | (d[2 + i] & 0xFF);
            }
            int alen = ((d[10] & 0xFF) << 8) | (d[11] & 0xFF);
            if (alen > 0 && 12 + alen <= len) {
                byte[] aac = new byte[alen];
                System.arraycopy(d, 12, aac, 0, alen);
                listener.onAudio(aac, pts, isConfig);
                audioRxCount++;
                long now = System.currentTimeMillis();
                if (now - lastAudioLog > 5000) {
                    lastAudioLog = now;
                    Log.i(TAG, "已收音频 " + audioRxCount + " 帧, 配置帧=" + isConfig
                            + ", 长度=" + alen);
                }
            } else {
                Log.w(TAG, "音频包长度异常 alen=" + alen + " len=" + len);
            }
            return;
        }

        // 加密视频包：4 字节明文序号 + 密文
        byte[] plain = decryptIfNeeded(d, len);
            if (plain == null || plain.length < 1) return;

            byte type = plain[0];
            if (type != PKT_VIDEO) return;

            // VIDEO: [0]=type [1..12]=RTP头 [13..]=载荷
            if (plain.length < 13) return;
            parseRtp(plain, 1, plain.length - 1);

        } catch (Throwable t) {
            // 解密失败等，丢弃这一包
        }
    }

    private boolean authed0;

    private byte[] decryptIfNeeded(byte[] d, int len) {
        // 明文控制包：HELLO / HELLO_OK / KEYINFO
        if (len > 0 && (d[0] == PKT_HELLO || d[0] == PKT_HELLO_OK
                || d[0] == PKT_KEYINFO)) {
            byte[] c = new byte[len];
            System.arraycopy(d, 0, c, 0, len);
            return c;
        }
        // 加密视频包
        try {
            if (cipher == null || aesKey == null || ivPrefix == null) return null;
            if (len <= 0) return null;

            // 服务端用「ivPrefix + 包序号低 4 字节」作为 counter。
            // 但序号在解密前看不到，所以这里按包内的明文位置无法取序号。
            // 解决方案：服务端把序号放在密文前 4 字节（明文）。
            // 见 SecureUdpVideoServer.sendEncrypted 的实现。
            if (len < 5) return null;
            int seq = ((d[0] & 0xFF) << 24) | ((d[1] & 0xFF) << 16)
                    | ((d[2] & 0xFF) << 8) | (d[3] & 0xFF);

            byte[] iv = ivPrefix.clone();
            iv[12] = (byte) (seq >>> 24);
            iv[13] = (byte) (seq >>> 16);
            iv[14] = (byte) (seq >>> 8);
            iv[15] = (byte) seq;
            cipher.init(Cipher.DECRYPT_MODE, aesKey, new IvParameterSpec(iv));
            byte[] dec = cipher.doFinal(d, 4, len - 4);
            return dec;
        } catch (Throwable t) {
            return null;
        }
    }

    private void parseKeyInfo(byte[] p, int len) {
        try {
            int off = 1;
            if (len < off + 16 + 4) return;
            ivPrefix = new byte[16];
            System.arraycopy(p, off, ivPrefix, 0, 16);
            off += 16;
            int slen = ((p[off] & 0xFF) << 8) | (p[off + 1] & 0xFF);
            off += 2;
            if (slen <= 0 || slen > 64 || off + slen + 2 > len) {
                Log.w(TAG, "KEYINFO 长度异常 slen=" + slen + " 包长=" + len);
                return;
            }
            byte[] sps = new byte[slen];
            System.arraycopy(p, off, sps, 0, slen);
            off += slen;
            int plen = ((p[off] & 0xFF) << 8) | (p[off + 1] & 0xFF);
            off += 2;
            if (plen <= 0 || plen > 64 || off + plen > len) {
                Log.w(TAG, "KEYINFO PPS 长度异常 plen=" + plen);
                return;
            }
            byte[] pps = new byte[plen];
            System.arraycopy(p, off, pps, 0, plen);
            Log.i(TAG, "收到 SPS=" + slen + "B PPS=" + plen + "B");
            listener.onCodecConfig(sps, pps);
        } catch (Throwable t) {
            Log.w(TAG, "解析 KEYINFO 失败", t);
        }
    }

    private void parseRtp(byte[] d, int off, int len) {
        if (len < 12) return;
        int b0 = d[off] & 0xFF;
        int b1 = d[off + 1] & 0xFF;
        boolean marker = (b1 & 0x80) != 0;
        int pt = b1 & 0x7F;
        long ts = ((long)(d[off + 4] & 0xFF) << 24)
                | ((d[off + 5] & 0xFF) << 16)
                | ((d[off + 6] & 0xFF) << 8)
                | (d[off + 7] & 0xFF);

        // 序列号连续性检查，统计丢包
        int seq = ((d[off + 2] & 0xFF) << 8) | (d[off + 3] & 0xFF);
        totalPackets++;
        if (lastSeq >= 0) {
            int diff = (seq - lastSeq) & 0xFFFF;
            if (diff > 1 && diff < 30000) {
                lostPackets += (diff - 1);
                // 丢包说明有帧残缺，触发请求关键帧
                if (listener != null) listener.onPacketLoss(diff - 1);
            }
        }
        lastSeq = seq;

        int payloadOff = off + 12;
        int payloadLen = len - 12;
        if (payloadLen <= 0) return;

        int nalType = d[payloadOff] & 0x1F;

        if (nalType >= 1 && nalType <= 23) {
            // single NAL
            flushFrame();
            frameBuf.write(new byte[]{0, 0, 0, 1}, 0, 4);
            frameBuf.write(d, payloadOff, payloadLen);
            curPts = ts * 1000 / 90;
            curKey = (nalType == 5);
            flushFrame();
        } else if (nalType == 28) {
            // FU-A
            if (payloadLen < 2) return;
            int fuHeader = d[payloadOff + 1] & 0xFF;
            boolean start = (fuHeader & 0x80) != 0;
            boolean end = (fuHeader & 0x40) != 0;
            int realType = fuHeader & 0x1F;

            if (start) {
                flushFrame();
                frameBuf.write(new byte[]{0, 0, 0, 1}, 0, 4);
                int nalHeader = (d[payloadOff] & 0xE0) | realType;
                frameBuf.write(new byte[]{(byte) nalHeader}, 0, 1);
                curPts = ts * 1000 / 90;
                curKey = (realType == 5);
                assembling = true;
            }
            if (assembling) {
                frameBuf.write(d, payloadOff + 2, payloadLen - 2);
            }
            if (end && assembling) {
                flushFrame();
            }
        }
    }

    private void flushFrame() {
        if (frameBuf.size() == 0) return;
        byte[] f = frameBuf.toByteArray();
        frameBuf.reset();
        assembling = false;
        frames++;
        bytes += f.length;
        listener.onFrame(f, curKey, curPts);
    }

    public void stop() {
        running = false;
        if (thread != null) {
            try { thread.join(500); } catch (Throwable ignored) {}
            thread = null;
        }
        if (socket != null && !socket.isClosed()) socket.close();
    }

    public long getLostPackets() { return lostPackets; }
    public long getTotalPackets() { return totalPackets; }

    static class ByteArrayOutputStreamEx extends java.io.ByteArrayOutputStream {
        @Override
        public synchronized void reset() {
            super.reset();
        }
    }
}
