package com.github.carnine.ble;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 九号仪表 BLE 自举：连接 → 订阅通知 → PRE_COMM → AUTH → 保活 → 0x71 导航。
 *
 * <p>关键点（来自 docs/06 与上游 segway-ninebot-ble-cli 项目）：
 * <ul>
 *   <li>必须 autoConnect=true，direct connect 会被车拒掉、服务表也不完整；</li>
 *   <li>MTU 要 ≥ 46，PRE_COMM 的响应是 43 字节；</li>
 *   <li>CCCD 必须等 onDescriptorWrite 成功后再发 PRE_COMM；</li>
 *   <li>PRE_COMM 用 K0 + 非 SN；AUTH 之后的 counter 是双向共享的，收到多少就同步多少；</li>
 *   <li>AUTH 成功后必须 1–2 Hz 轮询寄存器，否则约 60 秒被断开。</li>
 * </ul>
 */
@SuppressLint("MissingPermission")
public final class NbBleClient {

    public interface Listener {
        void onLog(String line);

        void onState(String state);

        /** 握手完成、可以发导航/保活时回调（在 BLE 线程上调用）。 */
        default void onReady() {
        }
    }

    public static final String SERVICE_UUID = "6e400001-0000-0000-006e-696e65626f74";
    public static final String WRITE_UUID = "6e400002-0000-0000-006e-696e65626f74";
    public static final String NOTIFY_UUID = "6e400004-0000-0000-006e-696e65626f74";
    private static final String CCCD_UUID = "00002902-0000-1000-8000-00805f9b34fb";

    private static final int CONNECT_TIMEOUT_MS = 45_000;
    private static final int PRE_COMM_RETRY_MS = 1_500;
    private static final int PRE_COMM_TRIES = 8;
    private static final int AUTH_RETRY_MS = 2_000;
    private static final int AUTH_TRIES = 5;
    private static final int KEEPALIVE_MS = 1_000;

    private final Context context;
    private final Listener listener;
    private final String mac;
    private final String configuredSerial;
    private final String blueSecret;

    private final HandlerThread thread;
    private final Handler handler;
    private final NbCrypto crypto = new NbCrypto();
    private final ArrayDeque<byte[]> txQueue = new ArrayDeque<>();
    private final CountDownLatch readyLatch = new CountDownLatch(1);

    private volatile boolean closed;
    private volatile boolean ready;
    private volatile boolean failed;
    private volatile String failReason;

    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic writeChar;
    private BluetoothGattCharacteristic notifyChar;

    /** 全部可写特征（-6f74 服务优先），M1.1 通道探测用。 */
    private final List<BluetoothGattCharacteristic> writeCandidates = new ArrayList<>();
    /** 全部通知特征（-6f74 服务优先）。 */
    private final List<BluetoothGattCharacteristic> notifyCandidates = new ArrayList<>();
    private int notifyIndex = -1;
    private int notifyOk;
    private int probeIndex;
    /** 0 = 无响应写，1 = 带响应写。 */
    private int probePass;
    private boolean probing;
    /** 非 0 时强制使用该写类型（探测命中的类型会固化下来）。 */
    private int forcedWriteType;
    private BluetoothGattCharacteristic probeWrite;
    private String lastNotifyFrom = "?";

    private boolean writing;
    private boolean lastWriteNoResponse;
    private boolean notifyRequested;
    private byte[] rx = new byte[512];
    private int rxLen;

    private byte[] serialBytes;
    private int preCommTries;
    private int authTries;
    private boolean authOk;

    private boolean navRunning;
    private int remainMeters = 616;
    private int remainSeconds = 119;
    private int traveledMeters;
    private int elapsedSeconds;

    private final Runnable connectTimeout = () -> {
        if (!ready && !failed && !closed) {
            fail("连接/握手超时（" + (CONNECT_TIMEOUT_MS / 1000) + " 秒）");
        }
    };

    private final Runnable preCommRetry = () -> {
        if (closed || ready || failed || authOk || probing) {
            return;
        }
        if (preCommTries++ >= PRE_COMM_TRIES) {
            fail("PRE_COMM 无响应（检查是否订阅了 6e400004、MTU、autoConnect）");
            return;
        }
        sendPreComm();
    };

    private final Runnable probeTimeout = () -> {
        if (closed || ready || !probing) {
            return;
        }
        probeIndex++;
        probeNext();
    };

    private final Runnable authRetry = () -> {
        if (closed || ready || failed || authOk) {
            return;
        }
        if (authTries++ >= AUTH_TRIES) {
            fail("AUTH 无响应（检查 blue_secret 与 auth16）");
            return;
        }
        sendAuth();
    };

    private final Runnable keepalive = new Runnable() {
        @Override
        public void run() {
            if (closed || !ready) {
                return;
            }
            sendPlain(NbFrames.readReg(NbFrames.TARGET_VCU, (byte) 0x03, (byte) 0x02));
            handler.postDelayed(this, KEEPALIVE_MS);
        }
    };

    private final Runnable navTick = new Runnable() {
        @Override
        public void run() {
            if (closed || !ready || !navRunning) {
                return;
            }
            remainMeters = Math.max(10, remainMeters - 8);
            remainSeconds = Math.max(1, remainSeconds - 1);
            traveledMeters += 8;
            elapsedSeconds += 1;
            if (remainMeters <= 10) {
                remainMeters = 616;
                remainSeconds = 119;
                traveledMeters = 0;
                elapsedSeconds = 0;
            }
            sendPlain(NbFrames.navInfo(remainMeters, remainSeconds, 3,
                    Math.min(96, remainMeters), 0, 1));
            sendPlain(NbFrames.navTravel(traveledMeters, elapsedSeconds));
            handler.postDelayed(this, KEEPALIVE_MS);
        }
    };

    private final BluetoothGattCallback callback = new BluetoothGattCallback() {
        @Override
        public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
            handler.post(() -> {
                if (closed) {
                    return;
                }
                if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                    log("GATT 已连接，发现服务…");
                    state("发现服务…");
                    handler.postDelayed(() -> {
                        if (!closed && gatt != null) {
                            gatt.discoverServices();
                        }
                    }, 300);
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    if (!ready) {
                        fail("连接断开 status=" + status);
                    } else {
                        log("GATT 断开 status=" + status);
                        state("已断开");
                    }
                }
            });
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt g, int status) {
            handler.post(() -> onServices(g, status));
        }

        @Override
        public void onMtuChanged(BluetoothGatt g, int mtu, int status) {
            handler.post(() -> {
                log("MTU=" + mtu + (status == BluetoothGatt.GATT_SUCCESS ? "" : "（请求失败）"));
                enableNotify();
            });
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int status) {
            handler.post(() -> {
                if (!CCCD_UUID.equalsIgnoreCase(d.getUuid().toString())) {
                    return;
                }
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    log("通知已订阅（CCCD 写入成功）" + currentNotifyShort());
                    notifyOk++;
                } else {
                    log("订阅失败 status=" + status + currentNotifyShort());
                }
                notifyIndex++;
                subscribeNextNotify();
            });
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic ch, int status) {
            handler.post(() -> {
                if (lastWriteNoResponse) {
                    // 无响应写由 writeNext 里的延时器放行，这里可能迟到，忽略。
                    return;
                }
                writing = false;
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    log("写特征失败 status=" + status);
                }
                writeNext();
            });
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic ch) {
            byte[] value = ch.getValue();
            if (value != null) {
                onCharacteristicChanged(g, ch, value);
            }
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic ch,
                                            byte[] value) {
            if (value == null) {
                return;
            }
            byte[] copy = value.clone();
            handler.post(() -> onNotify(ch, copy));
        }
    };

    public NbBleClient(Context context, String mac, String serial, String blueSecret,
                       Listener listener) {
        this.context = context.getApplicationContext();
        this.mac = mac == null ? "" : mac.trim().toUpperCase();
        this.configuredSerial = serial == null ? "" : serial.trim();
        this.blueSecret = blueSecret == null ? "" : blueSecret.trim();
        this.listener = listener;
        this.thread = new HandlerThread("nb-ble");
        this.thread.start();
        this.handler = new Handler(thread.getLooper());
    }

    /* ------------------------------------------------------------------ */

    public void connect() {
        handler.post(this::doConnect);
    }

    /** 阻塞等待握手完成，供引擎线程使用。 */
    public boolean awaitReady(long timeoutMs) {
        try {
            return readyLatch.await(timeoutMs, TimeUnit.MILLISECONDS) && ready;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    public boolean isReady() {
        return ready;
    }

    public String failReason() {
        return failReason;
    }

    /** 发 0x71/00/01，让仪表切到导航/投屏页；随后 1 Hz 推演示导航数据。 */
    public void startNav() {
        handler.post(() -> {
            if (!ready) {
                log("还没握手成功，不能发导航");
                return;
            }
            navRunning = true;
            sendPlain(NbFrames.navOn());
            sendPlain(NbFrames.navDistance(remainMeters));
            sendPlain(NbFrames.navInfo(remainMeters, remainSeconds, 3, 96, 0, 1));
            sendPlain(NbFrames.navRoad((byte) 0x10, "明霓大道"));
            sendPlain(NbFrames.navRoad((byte) 0x24, "玲珑路"));
            sendPlain(NbFrames.navTravel(traveledMeters, elapsedSeconds));
            log("已发送导航开始（0x71/00/01）+ 首帧导航数据，仪表应切到导航页");
            state("导航中（1 Hz 推送）");
            handler.removeCallbacks(navTick);
            handler.postDelayed(navTick, KEEPALIVE_MS);
        });
    }

    public void stopNav() {
        handler.post(() -> {
            navRunning = false;
            handler.removeCallbacks(navTick);
            if (ready) {
                sendPlain(NbFrames.navOff());
                log("已发送导航结束（0x71/00/00）");
            }
            state(ready ? "已连接（空闲）" : "未连接");
        });
    }

    public void close() {
        handler.post(() -> {
            if (closed) {
                return;
            }
            closed = true;
            navRunning = false;
            handler.removeCallbacksAndMessages(null);
            ready = false;
            if (gatt != null) {
                try {
                    gatt.disconnect();
                } catch (Exception ignored) {
                }
                try {
                    gatt.close();
                } catch (Exception ignored) {
                }
                gatt = null;
            }
            log("BLE 已关闭");
            state("已断开");
            thread.quitSafely();
        });
    }

    /* ------------------------------------------------------------------ */

    private void doConnect() {
        if (closed) {
            return;
        }
        BluetoothManager bm = (BluetoothManager) context.getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter adapter = bm == null ? null : bm.getAdapter();
        if (adapter == null || !adapter.isEnabled()) {
            fail("蓝牙未开启");
            return;
        }
        if (mac.isEmpty() || !BluetoothAdapter.checkBluetoothAddress(mac)) {
            fail("蓝牙地址不合法: " + mac);
            return;
        }
        log("连接 " + mac + "（autoConnect=true，不使用 direct connect）");
        state("连接中…");
        BluetoothDevice device;
        if (Build.VERSION.SDK_INT >= 33) {
            // 仪表的地址是 static random；用 LE 地址类型才不会被当成 public 地址连错。
            device = adapter.getRemoteLeDevice(mac, BluetoothDevice.ADDRESS_TYPE_RANDOM);
        } else {
            device = adapter.getRemoteDevice(mac);
        }
        gatt = device.connectGatt(context, true, callback, BluetoothDevice.TRANSPORT_LE);
        if (gatt == null) {
            fail("connectGatt 返回 null");
            return;
        }
        handler.postDelayed(connectTimeout, CONNECT_TIMEOUT_MS);
    }

    private void onServices(BluetoothGatt g, int status) {
        if (closed) {
            return;
        }
        if (status != BluetoothGatt.GATT_SUCCESS) {
            fail("服务发现失败 status=" + status);
            return;
        }
        List<BluetoothGattService> services = g.getServices();
        log("发现 " + services.size() + " 个服务");
        for (BluetoothGattService s : services) {
            log("  service " + s.getUuid());
            for (BluetoothGattCharacteristic c : s.getCharacteristics()) {
                log("    char " + c.getUuid() + " props=0x"
                        + Integer.toHexString(c.getProperties()));
            }
        }
        BluetoothGattService svc = g.getService(UUID.fromString(SERVICE_UUID));
        if (svc == null) {
            fail("没找到 6e400001 服务（服务表可能仍不完整）");
            return;
        }

        // M1.1：不假设业务通道，收集全部可写/可通知特征，交给探测决定。
        writeCandidates.clear();
        notifyCandidates.clear();
        List<BluetoothGattService> ordered = new ArrayList<>();
        ordered.add(svc);
        for (BluetoothGattService s : services) {
            if (!s.getUuid().equals(svc.getUuid())) {
                ordered.add(s);
            }
        }
        for (BluetoothGattService s : ordered) {
            for (BluetoothGattCharacteristic c : s.getCharacteristics()) {
                int p = c.getProperties();
                if ((p & (BluetoothGattCharacteristic.PROPERTY_WRITE
                        | BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0) {
                    writeCandidates.add(c);
                }
                if ((p & (BluetoothGattCharacteristic.PROPERTY_NOTIFY
                        | BluetoothGattCharacteristic.PROPERTY_INDICATE)) != 0) {
                    notifyCandidates.add(c);
                }
            }
        }
        writeChar = svc.getCharacteristic(UUID.fromString(WRITE_UUID));
        notifyChar = svc.getCharacteristic(UUID.fromString(NOTIFY_UUID));
        log("可写特征 " + writeCandidates.size() + " 个，可通知特征 " + notifyCandidates.size() + " 个");
        if (writeCandidates.isEmpty() || notifyCandidates.isEmpty()) {
            fail("没有可写或可通知特征，无法继续");
            return;
        }

        int mtu = g.requestMtu(517) ? 0 : -1;
        if (mtu == -1) {
            log("requestMtu 调用失败，按默认 MTU 继续（可能收不全 43 字节响应）");
            enableNotify();
        } else {
            // 个别 ROM 的 onMtuChanged 不回调，3 秒后兜底订阅。
            handler.postDelayed(() -> {
                if (!closed && !notifyRequested) {
                    log("onMtuChanged 未回调，直接订阅通知");
                    enableNotify();
                }
            }, 3_000);
        }
    }

    private void enableNotify() {
        if (closed || gatt == null || notifyRequested) {
            return;
        }
        notifyRequested = true;
        notifyIndex = 0;
        state("订阅通知…");
        subscribeNextNotify();
    }

    /** 串行订阅每个通知特征：上一个 CCCD 写入回调后再订阅下一个。 */
    private void subscribeNextNotify() {
        if (closed || gatt == null) {
            return;
        }
        while (notifyIndex >= 0 && notifyIndex < notifyCandidates.size()) {
            BluetoothGattCharacteristic c = notifyCandidates.get(notifyIndex);
            if (!gatt.setCharacteristicNotification(c, true)) {
                log("setCharacteristicNotification 失败，跳过 " + shortUuid(c));
                notifyIndex++;
                continue;
            }
            BluetoothGattDescriptor cccd = c.getDescriptor(UUID.fromString(CCCD_UUID));
            if (cccd == null) {
                log("没有 CCCD，跳过 " + shortUuid(c));
                notifyIndex++;
                continue;
            }
            byte[] value =
                    (c.getProperties() & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0
                            ? BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                            : BluetoothGattDescriptor.ENABLE_INDICATION_VALUE;
            int r;
            if (Build.VERSION.SDK_INT >= 33) {
                r = gatt.writeDescriptor(cccd, value);
            } else {
                cccd.setValue(value);
                r = gatt.writeDescriptor(cccd) ? 0 : -1;
            }
            if (r != 0) {
                log("写 CCCD 失败 code=" + r + "，跳过 " + shortUuid(c));
                notifyIndex++;
                continue;
            }
            return;  // 等 onDescriptorWrite
        }
        if (notifyOk == 0) {
            fail("所有通知特征都订阅失败");
            return;
        }
        log("已订阅 " + notifyOk + " 个通知特征，开始通道探测");
        startProbe();
    }

    private String currentNotifyShort() {
        if (notifyIndex >= 0 && notifyIndex < notifyCandidates.size()) {
            return " " + shortUuid(notifyCandidates.get(notifyIndex));
        }
        return "";
    }

    private static String shortUuid(BluetoothGattCharacteristic c) {
        String s = c.getUuid().toString();
        return s.substring(0, 8) + "-" + s.substring(s.length() - 4);
    }

    /**
     * M1.1 通道探测：官方抓包只落了通知方向，无法确认写特征与写类型。
     * 依次尝试每个可写特征 × 两种写类型，各发一次 PRE_COMM，看哪个组合能收到回包。
     */
    private void startProbe() {
        if (closed || ready || failed) {
            return;
        }
        probing = true;
        probePass = 0;
        probeIndex = 0;
        log("开始通道探测：" + writeCandidates.size() + " 个写特征 × 2 种写类型，每步 1.8 秒");
        handler.postDelayed(this::probeNext, 300);
    }

    private void probeNext() {
        handler.removeCallbacks(probeTimeout);
        if (closed || ready || failed) {
            return;
        }
        if (probeIndex >= writeCandidates.size()) {
            if (probePass == 0) {
                probePass = 1;
                probeIndex = 0;
                log("无响应写全部无回包，改用带响应写再试一轮");
            } else {
                probing = false;
                fail("通道探测失败：所有写特征 × 两种写类型都无回包");
                return;
            }
        }
        probeWrite = writeCandidates.get(probeIndex);
        writeChar = probeWrite;
        forcedWriteType = probePass == 0
                ? BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                : BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT;
        log("探测 " + (probeIndex + 1) + "/" + writeCandidates.size()
                + " 写 " + shortUuid(probeWrite)
                + (probePass == 0 ? "（无响应）" : "（带响应）"));
        sendPreCommOn(probeWrite);
        handler.postDelayed(probeTimeout, 1_800);
    }

    private void onProbeHit() {
        if (!probing) {
            return;
        }
        probing = false;
        handler.removeCallbacks(probeTimeout);
        handler.removeCallbacks(preCommRetry);
        log("通道探测命中：写 " + shortUuid(writeChar)
                + (probePass == 0 ? "（无响应）" : "（带响应）")
                + "，通知来自 " + lastNotifyFrom);
        state("BLE 通道已找到");
    }

    private void sendPreComm() {
        if (closed || ready || authOk) {
            return;
        }
        sendPreCommOn(writeChar);
        if (!probing) {
            handler.removeCallbacks(preCommRetry);
            handler.postDelayed(preCommRetry, PRE_COMM_RETRY_MS);
        }
    }

    private void sendPreCommOn(BluetoothGattCharacteristic target) {
        if (closed || ready || authOk || target == null) {
            return;
        }
        crypto.setKey(NbFrames.serialBytes(serialOrConfigured()), NbCrypto.FW_DATA);
        crypto.setEcbInput(NbCrypto.FW_DATA);
        crypto.setAuth(new byte[16]);
        byte[] plain = NbFrames.preComm();
        byte[] cipher = crypto.encrypt(plain);
        log("→ PRE_COMM 明文 " + NbCrypto.hex(plain) + " 密文 " + NbCrypto.hex(cipher)
                + " 写 " + shortUuid(target));
        state("PRE_COMM…");
        enqueue(cipher);
    }

    private String serialOrConfigured() {
        return configuredSerial;
    }

    private void sendAuth() {
        if (closed || ready || authOk) {
            return;
        }
        byte[] plain = NbFrames.auth(serialBytes);
        byte[] cipher = crypto.encrypt(plain);
        log("→ AUTH 明文 " + NbCrypto.hex(plain) + " 密文 " + NbCrypto.hex(cipher));
        state("AUTH…");
        enqueue(cipher);
        handler.removeCallbacks(authRetry);
        handler.postDelayed(authRetry, AUTH_RETRY_MS);
    }

    /** 用当前会话模式加密一帧并排队发送。 */
    private void sendPlain(byte[] plain) {
        if (closed || gatt == null) {
            return;
        }
        byte[] cipher = crypto.encrypt(plain);
        enqueue(cipher);
    }

    private void enqueue(byte[] frame) {
        synchronized (txQueue) {
            txQueue.add(frame);
        }
        if (!writing) {
            writeNext();
        }
    }

    private void writeNext() {
        byte[] frame;
        synchronized (txQueue) {
            frame = txQueue.poll();
            if (frame == null) {
                writing = false;
                return;
            }
            writing = true;
        }
        if (gatt == null || writeChar == null) {
            writing = false;
            return;
        }
        int type = forcedWriteType != 0
                ? forcedWriteType
                : ((writeChar.getProperties() & BluetoothGattCharacteristic.PROPERTY_WRITE) != 0
                ? BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                : BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);
        lastWriteNoResponse = type == BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE;
        if (Build.VERSION.SDK_INT >= 33) {
            int r = gatt.writeCharacteristic(writeChar, frame, type);
            if (r != 0) {
                log("writeCharacteristic 失败 code=" + r);
                writing = false;
                handler.postDelayed(this::writeNext, 100);
            }
        } else {
            writeChar.setWriteType(type);
            writeChar.setValue(frame);
            if (!gatt.writeCharacteristic(writeChar)) {
                log("writeCharacteristic 返回 false");
                writing = false;
                handler.postDelayed(this::writeNext, 100);
            }
        }
        if (type == BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) {
            // 无响应写不会回调 onCharacteristicWrite，自己放行下一帧。
            handler.postDelayed(() -> {
                writing = false;
                writeNext();
            }, 60);
        }
    }

    /* ------------------------------------------------------------------ */

    private void onNotify(BluetoothGattCharacteristic from, byte[] chunk) {
        if (closed) {
            return;
        }
        lastNotifyFrom = from == null ? "?" : shortUuid(from);
        if (!ready || probing) {
            log("← 通知来自 " + lastNotifyFrom + "，" + chunk.length + " 字节");
        }
        appendRx(chunk);
        while (rxLen >= 3) {
            int total = (rx[2] & 0xFF) + 13;
            if (total > 512) {
                log("收到异常长度 " + total + "，清空缓冲");
                rxLen = 0;
                return;
            }
            if (rxLen < total) {
                return;
            }
            byte[] frame = Arrays.copyOf(rx, total);
            System.arraycopy(rx, total, rx, 0, rxLen - total);
            rxLen -= total;
            handleFrame(frame);
        }
    }

    private void appendRx(byte[] chunk) {
        if (rxLen + chunk.length > rx.length) {
            rx = Arrays.copyOf(rx, Math.max(rx.length * 2, rxLen + chunk.length));
        }
        System.arraycopy(chunk, 0, rx, rxLen, chunk.length);
        rxLen += chunk.length;
    }

    private void handleFrame(byte[] frame) {
        log("← " + NbCrypto.hex(frame));
        byte[] plain = crypto.decrypt(frame);
        if (plain == null) {
            log("  解密失败（长度/头不对）");
            return;
        }
        String macNote = crypto.lastMacOk() ? "" : "  [MAC/校验和不匹配]";
        log("  明文 " + NbCrypto.hex(plain) + macNote);
        if (plain.length < 7) {
            return;
        }
        int cmd = plain[5] & 0xFF;
        int idx = plain[6] & 0xFF;
        if (cmd == (NbFrames.CMD_PRE_COMM & 0xFF)) {
            if (plain.length >= 37) {
                onProbeHit();
                onPreCommResponse(plain);
            } else {
                log("  PRE_COMM 响应太短: " + plain.length);
            }
        } else if (cmd == (NbFrames.CMD_AUTH & 0xFF)) {
            if (idx == 1) {
                onAuthOk();
            }
        } else if (cmd == (NbFrames.CMD_READ_RESP & 0xFF)) {
            // 保活/寄存器读的响应，正常现象，不刷屏。
            if (!ready) {
                log("  读响应（握手阶段？）");
            }
        }
    }

    private void onPreCommResponse(byte[] plain) {
        if (plain.length < 37) {
            log("PRE_COMM 响应太短: " + plain.length);
            return;
        }
        byte[] auth = Arrays.copyOfRange(plain, 7, 23);
        byte[] sn = Arrays.copyOfRange(plain, 23, 37);
        String snText = new String(sn, StandardCharsets.US_ASCII).trim();
        serialBytes = sn;
        log("auth16 = " + NbCrypto.hex(auth));
        log("车序列号 = " + snText + (snText.equals(configuredSerial) ? "" : "（与配置不同）"));
        log("index=" + (plain[6] & 0xFF) + "（1=已存密码，0=首次配对需 SET_PWD）");
        handler.removeCallbacks(preCommRetry);

        byte[] k1 = NbCrypto.deriveKey(blueSecret.getBytes(StandardCharsets.US_ASCII), auth);
        log("K1 = " + NbCrypto.hex(k1));
        crypto.setKey(blueSecret.getBytes(StandardCharsets.US_ASCII), auth);
        crypto.setAuth(auth);
        crypto.startSn();
        sendAuth();
    }

    private void onAuthOk() {
        if (authOk) {
            return;
        }
        authOk = true;
        ready = true;
        handler.removeCallbacks(authRetry);
        handler.removeCallbacks(connectTimeout);
        log("AUTH 成功，BLE 通道已建立（开始 1 Hz 保活）");
        state("已连接");
        handler.postDelayed(keepalive, KEEPALIVE_MS);
        readyLatch.countDown();
        if (listener != null) {
            listener.onReady();
        }
    }

    private void fail(String reason) {
        if (failed || closed) {
            return;
        }
        failed = true;
        failReason = reason;
        log("失败: " + reason);
        state("失败: " + reason);
        handler.removeCallbacksAndMessages(null);
        if (gatt != null) {
            try {
                gatt.disconnect();
            } catch (Exception ignored) {
            }
        }
        readyLatch.countDown();
    }

    private void log(String line) {
        if (listener != null) {
            listener.onLog(line);
        }
    }

    private void state(String s) {
        if (listener != null) {
            listener.onState(s);
        }
    }
}
