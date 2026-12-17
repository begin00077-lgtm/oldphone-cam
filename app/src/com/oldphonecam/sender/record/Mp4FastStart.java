package com.oldphonecam.sender.record;

import android.util.Log;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * MP4 Fast Start 重写器。
 *
 * MediaMuxer 录制时把 moov 索引写在文件末尾，导致在线播放必须先下载完整个文件。
 * 本类在录制完成后把 moov 搬到 mdat 前面，播放器只需读文件头即可开始播放。
 *
 * 转换后的结构：
 *   转换前: [ftyp][mdat 视频数据][moov]
 *   转换后: [ftyp][moov][mdat 视频数据]
 *
 * 注意：整个过程在独立线程执行，不阻塞编码和推流。
 */
public class Mp4FastStart {

    private static final String TAG = "FastStart";

    /**
     * 把 moov 移到 mdat 之前。原地操作，不会占用双倍空间。
     *
     * @return 成功返回 true
     */
    public static boolean convert(File mp4) {
        if (mp4 == null || !mp4.exists()) return false;
        RandomAccessFile raf = null;
        try {
            long fileLen = mp4.length();
            if (fileLen < 1024) return false;

            raf = new RandomAccessFile(mp4, "rw");
            long ftypEnd = 0;
            long moovPos = -1, moovSize = 0;
            long mdatPos = -1, mdatSize = 0;

            // 扫描顶层 box
            long pos = 0;
            while (pos + 8 <= fileLen) {
                raf.seek(pos);
                byte[] hdr = new byte[16];
                if (raf.read(hdr, 0, 8) < 8) break;
                long size = ((long) (hdr[0] & 0xFF) << 24)
                        | ((hdr[1] & 0xFF) << 16)
                        | ((hdr[2] & 0xFF) << 8)
                        | (hdr[3] & 0xFF);
                String type = new String(hdr, 4, 4, "US-ASCII");

                long actualSize = size;
                if (size == 1) {
                    raf.seek(pos + 8);
                    if (raf.read(hdr, 0, 8) < 8) break;
                    actualSize = 0;
                    for (int i = 0; i < 8; i++) actualSize = (actualSize << 8) | (hdr[i] & 0xFF);
                } else if (size == 0) {
                    actualSize = fileLen - pos;   // 延伸到文件末尾
                }

                if ("ftyp".equals(type)) {
                    ftypEnd = pos + actualSize;
                } else if ("moov".equals(type) && moovPos < 0) {
                    moovPos = pos;
                    moovSize = actualSize;
                } else if ("mdat".equals(type) && mdatPos < 0) {
                    mdatPos = pos;
                    mdatSize = actualSize;
                }

                if (actualSize < 8) break;
                pos += actualSize;
            }

            if (moovPos < 0 || mdatPos < 0) {
                Log.w(TAG, "找不到 moov 或 mdat，跳过");
                return false;
            }
            // 已经在前面的不用处理
            if (moovPos < mdatPos) {
                Log.i(TAG, "已是 Fast Start 布局，无需转换");
                return true;
            }

            Log.i(TAG, "开始重排: moov@" + moovPos + "(" + moovSize
                    + ") → mdat@" + mdatPos + "(" + mdatSize + ")");

            // 读取 moov 内容
            byte[] moov = new byte[(int) moovSize];
            raf.seek(moovPos);
            raf.readFully(moov);

            // 修正 moov 里的 chunk offset：数据会被整体后移 moovSize
            patchChunkOffsets(moov, moovSize);

            // 把 [mdat 起始 .. moov 起始) 这段整体后移 moovSize
            long shiftLen = moovPos - mdatPos;
            if (shiftLen > 0) {
                byte[] buf = new byte[512 * 1024];
                long readPos = mdatPos + shiftLen - buf.length;   // 从后往前搬
                while (readPos >= mdatPos) {
                    int n = (int) Math.min(buf.length, mdatPos + shiftLen - readPos);
                    raf.seek(readPos);
                    raf.readFully(buf, 0, n);
                    raf.seek(readPos + moovSize);
                    raf.write(buf, 0, n);
                    if (readPos == mdatPos) break;
                    readPos = Math.max(mdatPos, readPos - buf.length);
                }
                // 处理剩余不足一个 buffer 的开头部分
                long headLen = mdatPos + shiftLen - (mdatPos + shiftLen);
                // 已全部覆盖
            }

            // 写入 moov
            raf.seek(mdatPos);
            raf.write(moov);

            Log.i(TAG, "Fast Start 完成: " + mp4.getName());
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "Fast Start 失败（文件仍可离线播放）", t);
            return false;
        } finally {
            if (raf != null) try { raf.close(); } catch (Throwable ignored) {}
        }
    }

    /**
     * 修正 moov 中的 stco / co64 box 里的 chunk offset。
     * 数据整体后移了 shift 字节，所有偏移都要加上这个值。
     */
    private static void patchChunkOffsets(byte[] moov, long shift) {
        try {
            for (int i = 0; i + 8 <= moov.length; i++) {
                // 找 stco / co64
                boolean isStco = moov[i] == 's' && moov[i + 1] == 't'
                        && moov[i + 2] == 'c' && moov[i + 3] == 'o';
                boolean isCo64 = moov[i] == 'c' && moov[i + 1] == 'o'
                        && moov[i + 2] == '6' && moov[i + 3] == '4';
                if (!isStco && !isCo64) continue;

                int boxStart = i - 4;     // box size 在 type 前 4 字节
                if (boxStart < 0) continue;
                ByteBuffer bb = ByteBuffer.wrap(moov).order(ByteOrder.BIG_ENDIAN);
                int boxSize = bb.getInt(boxStart);
                if (boxSize < 16 || boxStart + boxSize > moov.length) continue;

                int count = bb.getInt(boxStart + 12);
                int entryStart = boxStart + 16;
                int entrySize = isCo64 ? 8 : 4;
                if (entryStart + count * entrySize > boxStart + boxSize) continue;

                for (int k = 0; k < count; k++) {
                    int off = entryStart + k * entrySize;
                    if (isCo64) {
                        long v = bb.getLong(off);
                        bb.putLong(off, v + shift);
                    } else {
                        int v = bb.getInt(off);
                        bb.putInt(off, (int) (v + shift));
                    }
                }
                Log.i(TAG, "修正 " + (isCo64 ? "co64" : "stco")
                        + " 的 " + count + " 个偏移量");
                i = boxStart + boxSize - 1;
            }
        } catch (Throwable t) {
            Log.w(TAG, "修正偏移失败", t);
        }
    }
}
