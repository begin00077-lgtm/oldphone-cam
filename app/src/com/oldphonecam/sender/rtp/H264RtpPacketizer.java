package com.oldphonecam.sender.rtp;

import android.util.Log;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * H.264 over RTP 打包器。
 *
 * 协议要点（RFC 6184）：
 *  - RTP 头固定 12 字节，载荷类型动态协商后固定
 *  - 一帧 H.264 如果小于 MTU，用 single NAL unit 模式直接发
 *  - 大于 MTU 时用 FU-A 分片：每个分片带 original NAL 头信息
 *  - 时间戳单位 90kHz：ts = ptsUs * 90 / 1000
 *  - 序列号每包 +1，16 位回绕
 *
 * 我们不做 SRTP 加密（见 EncryptedRtpSession 说明），
 * 但会通过配对令牌做接入鉴权，并在 UDP 层做防重放校验。
 */
public class H264RtpPacketizer {

    private static final String TAG = "RtpPkt";

    /** 常见以太网 MTU 1500，减去 IP(20) + UDP(8) + RTP(12) = 1460 载荷上限 */
    private static final int MTU_PAYLOAD = 1400;

    private final int payloadType;
    private int sequenceNumber;
    private final int ssrc;

    private long lastTs = -1;

    public H264RtpPacketizer(int payloadType, int ssrc) {
        this.payloadType = payloadType & 0x7F;
        this.ssrc = ssrc;
        this.sequenceNumber = (int) (System.nanoTime() & 0xFFFF);
    }

    /**
     * 把一帧 H.264 打成若干 RTP 包。
     *
     * @param nal        Annex-B 或裸 NAL（不含起始码时需由调用方保证）
     * @param ptsUs      采集时间戳（微秒）
     * @param out        输出：每调用一次 append 一个完整 RTP 包
     */
    public void packetize(byte[] nal, long ptsUs, RtpSink out) {
        if (nal == null || nal.length < 1) return;

        // 去掉 Annex-B 起始码
        int start = 0;
        while (start + 3 < nal.length
                && nal[start] == 0 && nal[start + 1] == 0
                && (nal[start + 2] == 1
                    || (nal[start + 2] == 0 && start + 3 < nal.length && nal[start + 3] == 1))) {
            start += (nal[start + 2] == 1) ? 3 : 4;
        }
        int nalLen = nal.length - start;
        if (nalLen <= 0) return;

        // SPS/PPS 由解码端通过 csd 传入，不在这里发送（发送了也无害）
        int nalType = nal[start] & 0x1F;
        if (nalType == 9 || nalType == 12) return;   // 访问单元分隔符等不发送

        long ts = ptsUs * 90L / 1000L;   // 微秒 -> 90kHz
        boolean isKeyFrame = (nalType == 5);

        if (nalLen <= MTU_PAYLOAD) {
            // single NAL unit
            out.onRtp(makeRtpHeader(false, isKeyFrame, ts),
                    nal, start, nalLen);
        } else {
            // FU-A 分片
            int offset = start + 1;               // 跳过原始 NAL 头
            int remain = nalLen - 1;
            int nalHeader = nal[start] & 0xFF;

            byte fuIndicator = (byte) ((nalHeader & 0xE0) | 28);  // type = 28
            byte nalRef = (byte) (nalHeader & 0xE0);

            boolean first = true;
            while (remain > 0) {
                int size = Math.min(MTU_PAYLOAD - 2, remain);
                boolean last = (remain - size) == 0;

                int fuHeader = (first ? 0x80 : 0) | (last ? 0x40 : 0)
                        | (nalHeader & 0x1F);

                byte[] payload = new byte[size + 2];
                payload[0] = fuIndicator;
                payload[1] = (byte) fuHeader;
                System.arraycopy(nal, offset, payload, 2, size);

                out.onRtp(makeRtpHeader(!last, isKeyFrame && first, ts),
                        payload, 0, payload.length);

                offset += size;
                remain -= size;
                first = false;
            }
        }
        lastTs = ts;
    }

    /** 构造 RTP 头（12 字节）。 */
    private byte[] makeRtpHeader(boolean marker, boolean keyFrame, long ts) {
        ByteBuffer b = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN);
        b.put((byte) 0x80);                                  // V=2
        // M 位标记一帧结束；P/X 为 0
        b.put((byte) ((marker ? 0x80 : 0) | payloadType));   // M + PT
        b.putShort((short) (sequenceNumber & 0xFFFF));
        b.putInt((int) (ts & 0xFFFFFFFFL));
        b.putInt(ssrc);
        sequenceNumber = (sequenceNumber + 1) & 0xFFFF;
        return b.array();
    }

    public interface RtpSink {
        void onRtp(byte[] header, byte[] payload, int off, int len);
    }
}
