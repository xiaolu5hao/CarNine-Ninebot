package com.github.carnine.ninebot;

/**
 * 九号仪表的心跳包（20 字节）与回应解析。
 *
 * <p>请求: 85 CC 00 04 | 0(4) | 0(4) | counter(LE u32) | 02 | 0(3)
 * <p>回应: 同结构，但 [7] = 01，counter 原样带回。
 */
public final class Heartbeat {

    private Heartbeat() {
    }

    public static byte[] packet(int counter) {
        byte[] p = new byte[20];
        p[0] = (byte) 0x85;
        p[1] = (byte) 0xCC;
        p[2] = 0x00;
        p[3] = 0x04;
        p[12] = (byte) (counter & 0xFF);
        p[13] = (byte) ((counter >>> 8) & 0xFF);
        p[14] = (byte) ((counter >>> 16) & 0xFF);
        p[15] = (byte) ((counter >>> 24) & 0xFF);
        p[16] = 0x02;
        return p;
    }

    /** 校验回应；返回 counter，非法返回 -1。 */
    public static int parseReply(byte[] b, int len) {
        if (len < 20) {
            return -1;
        }
        if ((b[0] & 0xFF) != 0x85 || (b[1] & 0xFF) != 0xCC) {
            return -1;
        }
        if (b[2] != 0x00 || b[3] != 0x04) {
            return -1;
        }
        if (b[7] != 0x01 || b[16] != 0x02) {
            return -1;
        }
        return (b[12] & 0xFF) | ((b[13] & 0xFF) << 8) | ((b[14] & 0xFF) << 16) | ((b[15] & 0xFF) << 24);
    }
}
