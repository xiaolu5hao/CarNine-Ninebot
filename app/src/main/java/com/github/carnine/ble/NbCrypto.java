package com.github.carnine.ble;

import java.security.MessageDigest;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;

/**
 * 九号 BLE Encryption2（AES-128-CTR + CBC-MAC）。
 *
 * <p>实现与 the upstream segway-ninebot-ble-cli nb_crypto.py 一一对应，
 * 并用文档里的三组校验向量自测：
 * <pre>
 * K0  = 0a0a06afe8faa603bb5a797e37de2103
 * PRE_COMM 明文 5AA5003E045B00 → 密文 5AA5008CBD836C000062FF0000
 * AUTH 明文 5AA50E3E045D00+SN (counter=1) → 5AA50E3771846382BEF5F42F46267B560D635886BDF42EED930002
 * </pre>
 *
 * <p>非 SN 模式（PRE_COMM，counter=0）：AES-ECB 静态 keystream 循环异或 + 反码校验和。
 * SN 模式（AUTH 之后）：counter 加密前自增，nonce = BE32(counter) || auth[0..8] || 0x00。
 */
public final class NbCrypto {

    /** libnbcrypto.so 里的固定常量，PRE_COMM 的 key2 与静态 keystream 的明文块都用它。 */
    public static final byte[] FW_DATA = {
            (byte) 0x97, (byte) 0xCF, (byte) 0xB8, (byte) 0x02,
            (byte) 0x84, (byte) 0x41, (byte) 0x43, (byte) 0xDE,
            (byte) 0x56, (byte) 0x00, (byte) 0x2B, (byte) 0x3B,
            (byte) 0x34, (byte) 0x78, (byte) 0x0A, (byte) 0x5D,
    };

    private byte[] key1 = new byte[0];
    private byte[] key2;
    private byte[] auth = new byte[16];
    private byte[] ecbInput = new byte[16];
    /** 0 = 非 SN 模式；>0 = SN 模式，下一帧加密时先自增。 */
    private int counter;
    private boolean lastMacOk = true;

    /** SHA-1(pad16(key1) || pad16(key2))[0:16]。 */
    public static byte[] deriveKey(byte[] key1, byte[] key2) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            md.update(pad16(key1));
            md.update(pad16(key2));
            return Arrays.copyOf(md.digest(), 16);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-1 不可用", e);
        }
    }

    /** 截断/补零到 16 字节。 */
    public static byte[] pad16(byte[] in) {
        byte[] out = new byte[16];
        if (in != null) {
            System.arraycopy(in, 0, out, 0, Math.min(in.length, 16));
        }
        return out;
    }

    public void setKey(byte[] key1, byte[] key2) {
        this.key1 = key1 == null ? new byte[0] : key1.clone();
        this.key2 = key2 == null ? null : key2.clone();
    }

    /** CBC-MAC 的 auth 参数（PRE_COMM 返回的 auth16）。 */
    public void setAuth(byte[] auth16) {
        this.auth = pad16(auth16);
    }

    /** 非 SN 模式 AES-ECB 的明文块，九号固定为 FW_DATA。 */
    public void setEcbInput(byte[] block) {
        this.ecbInput = pad16(block);
    }

    /** 进入 SN 模式：counter 置 1，第一帧实际使用 2（与抓包一致）。 */
    public void startSn() {
        counter = 1;
    }

    public int counter() {
        return counter;
    }

    public boolean lastMacOk() {
        return lastMacOk;
    }

    /* ------------------------------------------------------------------ */

    /** 按当前模式加密一帧明文（含 5A A5 LEN 头），返回密文帧。 */
    public synchronized byte[] encrypt(byte[] plain) {
        return counter > 0 ? encryptSn(plain) : encryptNonSn(plain);
    }

    private byte[] encryptNonSn(byte[] plain) {
        byte[] header = Arrays.copyOf(plain, 3);
        byte[] payload = Arrays.copyOfRange(plain, 3, plain.length);
        long sum = 0;
        for (byte b : payload) {
            sum += b & 0xFF;
        }
        int checksum = (int) (~sum) & 0xFFFF;
        byte[] keystream = aesEcb(ecbInput);
        byte[] out = new byte[payload.length];
        for (int i = 0; i < payload.length; i++) {
            out[i] = (byte) (payload[i] ^ keystream[i % 16]);
        }
        byte[] frame = new byte[3 + out.length + 6];
        System.arraycopy(header, 0, frame, 0, 3);
        System.arraycopy(out, 0, frame, 3, out.length);
        frame[3 + out.length] = 0x00;
        frame[4 + out.length] = 0x00;
        frame[5 + out.length] = (byte) (checksum & 0xFF);
        frame[6 + out.length] = (byte) ((checksum >> 8) & 0xFF);
        frame[7 + out.length] = 0x00;
        frame[8 + out.length] = 0x00;
        return frame;
    }

    private byte[] encryptSn(byte[] plain) {
        counter = (counter + 1) & 0xFFFF;
        int ctr = counter;
        byte[] nonce = buildNonce(ctr, auth);
        byte[] plainTag = cbcMac(plain, nonce);
        byte[] cipher = ctrXor(Arrays.copyOfRange(plain, 3, plain.length), nonce, 1);
        byte[] a0 = aesEcb(buildABlock(nonce, 0));
        byte[] encTag = new byte[4];
        for (int i = 0; i < 4; i++) {
            encTag[i] = (byte) (plainTag[i] ^ a0[i]);
        }
        byte[] frame = new byte[3 + cipher.length + 4 + 2];
        System.arraycopy(plain, 0, frame, 0, 3);
        System.arraycopy(cipher, 0, frame, 3, cipher.length);
        System.arraycopy(encTag, 0, frame, 3 + cipher.length, 4);
        frame[3 + cipher.length + 4] = (byte) ((ctr >> 8) & 0xFF);
        frame[3 + cipher.length + 5] = (byte) (ctr & 0xFF);
        return frame;
    }

    /* ------------------------------------------------------------------ */

    /**
     * 解密一帧。返回明文（含 5A A5 LEN 头）；帧太短或格式不对返回 null。
     * MAC/校验和不匹配时仍然返回明文（便于调试），{@link #lastMacOk()} 为 false。
     */
    public synchronized byte[] decrypt(byte[] frame) {
        lastMacOk = true;
        if (frame == null || frame.length < 13 || (frame[0] & 0xFF) != 0x5A
                || (frame[1] & 0xFF) != 0xA5) {
            return null;
        }
        int declared = (frame[2] & 0xFF) + 13;
        if (frame.length < declared) {
            return null;
        }
        byte[] f = Arrays.copyOf(frame, declared);
        int recvCtr = ((f[f.length - 2] & 0xFF) << 8) | (f[f.length - 1] & 0xFF);
        byte[] header = Arrays.copyOf(f, 3);
        byte[] body = Arrays.copyOfRange(f, 3, f.length - 6);
        byte[] plainBody;
        if (recvCtr > 0) {
            byte[] nonce = buildNonce(recvCtr, auth);
            plainBody = ctrXor(body, nonce, 1);
            byte[] plain = concat(header, plainBody);
            byte[] expect = cbcMac(plain, nonce);
            byte[] a0 = aesEcb(buildABlock(nonce, 0));
            boolean ok = true;
            for (int i = 0; i < 4; i++) {
                if ((byte) (expect[i] ^ a0[i]) != f[f.length - 6 + i]) {
                    ok = false;
                    break;
                }
            }
            lastMacOk = ok;
            // 会话 counter 双向共享：收到多少就同步多少，下一帧用 recvCtr+1。
            if (counter < recvCtr) {
                counter = recvCtr;
            }
            return plain;
        }
        byte[] keystream = aesEcb(ecbInput);
        plainBody = new byte[body.length];
        for (int i = 0; i < body.length; i++) {
            plainBody[i] = (byte) (body[i] ^ keystream[i % 16]);
        }
        byte[] plain = concat(header, plainBody);
        long sum = 0;
        for (int i = 3; i < plain.length; i++) {
            sum += plain[i] & 0xFF;
        }
        int expect = (int) (~sum) & 0xFFFF;
        int got = (f[f.length - 4] & 0xFF) | ((f[f.length - 3] & 0xFF) << 8);
        lastMacOk = expect == got;
        return plain;
    }

    /* ------------------------------------------------------------------ */

    private static byte[] buildNonce(int counter, byte[] auth) {
        byte[] nonce = new byte[13];
        nonce[0] = (byte) ((counter >> 24) & 0xFF);
        nonce[1] = (byte) ((counter >> 16) & 0xFF);
        nonce[2] = (byte) ((counter >> 8) & 0xFF);
        nonce[3] = (byte) (counter & 0xFF);
        System.arraycopy(auth, 0, nonce, 4, 8);
        nonce[12] = 0x00;
        return nonce;
    }

    private static byte[] buildABlock(byte[] nonce, int i) {
        byte[] b = new byte[16];
        b[0] = 0x01;
        System.arraycopy(nonce, 0, b, 1, 13);
        b[14] = 0x00;
        b[15] = (byte) (i & 0xFF);
        return b;
    }

    private static byte[] buildB0(byte[] nonce, int payloadLen) {
        byte[] b = new byte[16];
        b[0] = 0x59;
        System.arraycopy(nonce, 0, b, 1, 13);
        b[14] = 0x00;
        b[15] = (byte) (payloadLen & 0xFF);
        return b;
    }

    private byte[] cbcMac(byte[] plain, byte[] nonce) {
        byte[] x = aesEcb(buildB0(nonce, plain.length - 3));
        byte[] aad = new byte[16];
        System.arraycopy(plain, 0, aad, 0, 3);
        x = aesEcb(xor(x, aad));
        int off = 3;
        while (off < plain.length) {
            int n = Math.min(16, plain.length - off);
            byte[] block = new byte[16];
            System.arraycopy(plain, off, block, 0, n);
            x = aesEcb(xor(x, block));
            off += 16;
        }
        return Arrays.copyOf(x, 4);
    }

    private byte[] ctrXor(byte[] data, byte[] nonce, int start) {
        byte[] out = new byte[data.length];
        int i = start;
        int off = 0;
        while (off < data.length) {
            byte[] ks = aesEcb(buildABlock(nonce, i));
            int n = Math.min(16, data.length - off);
            for (int j = 0; j < n; j++) {
                out[off + j] = (byte) (data[off + j] ^ ks[j]);
            }
            off += n;
            i++;
        }
        return out;
    }

    private byte[] aesEcb(byte[] block) {
        byte[] key = deriveKey(key1, key2);
        try {
            Cipher c = Cipher.getInstance("AES/ECB/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"));
            return c.doFinal(block);
        } catch (Exception e) {
            throw new IllegalStateException("AES 失败: " + e.getMessage(), e);
        }
    }

    private static byte[] xor(byte[] a, byte[] b) {
        byte[] out = new byte[16];
        for (int i = 0; i < 16; i++) {
            out[i] = (byte) (a[i] ^ b[i]);
        }
        return out;
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    /* ------------------------------------------------------------------ */

    /** 返回这一帧的十六进制（大写，空格分隔）。 */
    public static String hex(byte[] data) {
        if (data == null) {
            return "(null)";
        }
        StringBuilder sb = new StringBuilder(data.length * 3);
        for (int i = 0; i < data.length; i++) {
            if (i > 0) {
                sb.append(' ');
            }
            sb.append(String.format("%02X", data[i] & 0xFF));
        }
        return sb.toString();
    }

    public static byte[] parseHex(String s) {
        String t = s.replaceAll("[^0-9A-Fa-f]", "");
        byte[] out = new byte[t.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(t.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }
}
