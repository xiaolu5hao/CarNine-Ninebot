package com.github.carnine.ninebot;

import java.util.ArrayList;
import java.util.List;

/**
 * 九号仪表 UDP 封包（从 CarWithin IPA 的 NinebotH264Packetizer 逆向得出）。
 *
 * <pre>
 * 20 字节头 + 载荷（分片 ≤1380，整包 ≤1400）
 *  [0]      0x90
 *  [1]      0x20 普通片 / 0xA0 末片
 *  [2..3]   全局包序号 u16 BE（跨帧递增）
 *  [4..7]   时间戳 u32 BE（毫秒）
 *  [8..14]  0
 *  [15]     0x01
 *  [16]     0x00
 *  [17]     标志: 0x10 首片 | 0x08 末片 | 0x01 关键帧 | 0x02 差值帧
 *  [18]     timestamp & 0xFF
 *  [19]     0x04 | ((timestamp >> 8) & 0x03)
 * </pre>
 */
public final class Packetizer {

    public static final int HEADER_LEN = 20;
    public static final int MAX_PAYLOAD = 1380;

    private int sequence;

    public synchronized List<byte[]> pack(byte[] accessUnit, long timestampMs, boolean keyframe) {
        List<byte[]> out = new ArrayList<>(Math.max(1, accessUnit.length / MAX_PAYLOAD + 1));
        int ts = (int) (timestampMs & 0xFFFFFFFFL);
        int offset = 0;
        boolean first = true;
        while (offset < accessUnit.length) {
            int len = Math.min(MAX_PAYLOAD, accessUnit.length - offset);
            boolean last = offset + len >= accessUnit.length;
            byte[] packet = new byte[HEADER_LEN + len];
            packet[0] = (byte) 0x90;
            packet[1] = (byte) (last ? 0xA0 : 0x20);
            int seq = sequence++ & 0xFFFF;
            packet[2] = (byte) (seq >>> 8);
            packet[3] = (byte) seq;
            packet[4] = (byte) (ts >>> 24);
            packet[5] = (byte) (ts >>> 16);
            packet[6] = (byte) (ts >>> 8);
            packet[7] = (byte) ts;
            // [8..14] = 0
            packet[15] = 0x01;
            packet[16] = 0x00;
            int flags = keyframe ? 0x01 : 0x02;
            if (first) {
                flags |= 0x10;
            }
            if (last) {
                flags |= 0x08;
            }
            packet[17] = (byte) flags;
            packet[18] = (byte) (ts & 0xFF);
            packet[19] = (byte) (0x04 | ((ts >>> 8) & 0x03));
            System.arraycopy(accessUnit, offset, packet, HEADER_LEN, len);
            out.add(packet);
            offset += len;
            first = false;
        }
        if (out.isEmpty()) {
            // 空帧也要发一个头和标志，保持序号连续
            byte[] packet = new byte[HEADER_LEN];
            packet[0] = (byte) 0x90;
            packet[1] = (byte) 0xA0;
            int seq = sequence++ & 0xFFFF;
            packet[2] = (byte) (seq >>> 8);
            packet[3] = (byte) seq;
            packet[4] = (byte) (ts >>> 24);
            packet[5] = (byte) (ts >>> 16);
            packet[6] = (byte) (ts >>> 8);
            packet[7] = (byte) ts;
            packet[15] = 0x01;
            packet[17] = (byte) (keyframe ? 0x19 : 0x1A);
            packet[18] = (byte) (ts & 0xFF);
            packet[19] = (byte) (0x04 | ((ts >>> 8) & 0x03));
            out.add(packet);
        }
        return out;
    }

    public synchronized int sequence() {
        return sequence & 0xFFFF;
    }
}
