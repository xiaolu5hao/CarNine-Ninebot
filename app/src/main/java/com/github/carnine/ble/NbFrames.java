package com.github.carnine.ble;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * 九号 BLE 应用层帧：{@code 5A A5 LEN | 3E TARGET CMD IDX | data}。
 *
 * <p>LEN 只统计 data 长度；总长 = LEN + 13（加密后尾部多 6 字节）。
 * 板卡：0x01 仪表、0x04 BLE、0x09 VCU、0x20 主控、0x23 导航通道。
 */
public final class NbFrames {

    public static final byte TARGET_DASH = 0x01;
    public static final byte TARGET_BLE = 0x04;
    public static final byte TARGET_VCU = 0x09;
    public static final byte TARGET_NAVI = 0x23;

    public static final byte CMD_READ = 0x01;
    public static final byte CMD_READ_RESP = 0x04;
    public static final byte CMD_PRE_COMM = 0x5B;
    public static final byte CMD_SET_PWD = 0x5C;
    public static final byte CMD_AUTH = 0x5D;
    public static final byte CMD_NAVI = 0x71;

    private NbFrames() {
    }

    /** 组一帧明文：5A A5 (data.length) 3E target cmd idx data。 */
    public static byte[] build(byte target, byte cmd, byte idx, byte[] data) {
        int len = data == null ? 0 : data.length;
        if (len > 0xFF) {
            throw new IllegalArgumentException("data 太长: " + len);
        }
        byte[] out = new byte[7 + len];
        out[0] = 0x5A;
        out[1] = (byte) 0xA5;
        out[2] = (byte) len;
        out[3] = 0x3E;
        out[4] = target;
        out[5] = cmd;
        out[6] = idx;
        if (len > 0) {
            System.arraycopy(data, 0, out, 7, len);
        }
        return out;
    }

    public static byte[] preComm() {
        return build(TARGET_BLE, CMD_PRE_COMM, (byte) 0x00, null);
    }

    /** AUTH：payload 是车辆序列号 14 字节。 */
    public static byte[] auth(byte[] serial14) {
        return build(TARGET_BLE, CMD_AUTH, (byte) 0x00, serial14);
    }

    /** 读寄存器：cmd=0x01，idx=寄存器号，data={长度}。 */
    public static byte[] readReg(byte target, byte reg, byte len) {
        return build(target, CMD_READ, reg, new byte[]{len});
    }

    /** 0x71 导航开始 / 结束。 */
    public static byte[] navOn() {
        return build(TARGET_NAVI, CMD_NAVI, (byte) 0x00, new byte[]{0x01});
    }

    public static byte[] navOff() {
        return build(TARGET_NAVI, CMD_NAVI, (byte) 0x00, new byte[]{0x00});
    }

    /** 剩余距离（米，u32 LE）。 */
    public static byte[] navDistance(int meters) {
        return build(TARGET_NAVI, CMD_NAVI, (byte) 0x01, le32(meters));
    }

    /**
     * 导航信息 18 字节：剩余米 u32 · 剩余秒 u32 · 图标 u16 · 本段剩余米 u32 ·
     * 红绿灯/车道 u16 · GPS 等级 u16。
     */
    public static byte[] navInfo(int remainMeters, int remainSeconds, int icon,
                                 int segmentMeters, int lights, int gps) {
        ByteArrayOutputStream b = new ByteArrayOutputStream(18);
        b.write(le32(remainMeters), 0, 4);
        b.write(le32(remainSeconds), 0, 4);
        b.write(le16(icon), 0, 2);
        b.write(le32(segmentMeters), 0, 4);
        b.write(le16(lights), 0, 2);
        b.write(le16(gps), 0, 2);
        return build(TARGET_NAVI, CMD_NAVI, (byte) 0x03, b.toByteArray());
    }

    /** 行驶信息：已行驶米 u32 · 已用秒 u32。 */
    public static byte[] navTravel(int traveledMeters, int elapsedSeconds) {
        ByteArrayOutputStream b = new ByteArrayOutputStream(8);
        b.write(le32(traveledMeters), 0, 4);
        b.write(le32(elapsedSeconds), 0, 4);
        return build(TARGET_NAVI, CMD_NAVI, (byte) 0x0C, b.toByteArray());
    }

    /** 路名：idx=0x10 当前路、0x24 下一路，UTF-8 + NUL。 */
    public static byte[] navRoad(byte idx, String name) {
        byte[] raw = name == null ? new byte[0] : name.getBytes(StandardCharsets.UTF_8);
        byte[] data = new byte[raw.length + 1];
        System.arraycopy(raw, 0, data, 0, raw.length);
        data[raw.length] = 0x00;
        return build(TARGET_NAVI, CMD_NAVI, idx, data);
    }

    public static byte[] serialBytes(String serial) {
        byte[] out = new byte[14];
        byte[] raw = serial == null ? new byte[0] : serial.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(raw, 0, out, 0, Math.min(raw.length, 14));
        return out;
    }

    public static byte[] le32(int v) {
        return new byte[]{(byte) v, (byte) (v >> 8), (byte) (v >> 16), (byte) (v >> 24)};
    }

    public static byte[] le16(int v) {
        return new byte[]{(byte) v, (byte) (v >> 8)};
    }
}
