package com.github.carnine;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.SystemClock;
import android.util.Log;

import com.github.carnine.ble.NbBleClient;
import com.github.carnine.carlife.CarLifeLink;
import com.github.carnine.net.CastWifi;
import com.github.carnine.media.H264Decoder;
import com.github.carnine.diag.LogBook;
import com.github.carnine.media.H264;
import com.github.carnine.media.StillFrameEncoder;
import com.github.carnine.ninebot.Packetizer;
import com.github.carnine.ninebot.UdpLink;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * CarNine 的主引擎：CarLife(HU) → H.264 直通 → 九号 UDP。
 *
 * <p>结构照搬 CarWithin 的 NinebotOutput 思路：不解码、不转码，CarLife 手机端直接按
 * 848×480@fps 编码，我们只做封包与转发，延迟最低、发热最少。
 */
public final class CarNineEngine {

    private static final String TAG = "CarNine/Engine";

    public static final String CARPLUS_PACKAGE = "com.oplus.ocar";
    public static final String CARPLUS_ACTIVITY = "com.oplus.ocar.CarlifeActivity";

    public interface Listener {
        void onLog(String line);

        void onState(String state);

        void onStats(String stats);
    }

    public static final class Config {
        public final String dashIp;
        public final int fps;

        public Config(String dashIp, int fps) {
            this.dashIp = dashIp;
            this.fps = fps;
        }
    }

    private final Context context;
    private final Config config;

    private volatile Listener listener;
    private volatile boolean running;

    private UdpLink udp;
    private CarLifeLink session;
    /** 九号 BLE 自举：没有这一步仪表不会切到导航/投屏页，UDP 画面到了也不显示。 */
    private NbBleClient ble;
    /** 仪表投屏走 Wi-Fi Direct，组主 IP 才是真实的 UDP 目标。 */
    private CastWifi castWifi;

    /** BLE 连接 + PRE_COMM/AUTH 的上限；超时就降级为「只连 P2P 试一次」。 */
    private static final long BLE_READY_TIMEOUT_MS = 30_000;
    /** Wi-Fi Direct 找仪表并建组的上限。 */
    private static final long P2P_CONNECT_TIMEOUT_MS = 45_000;
    private final Packetizer packetizer = new Packetizer();

    private Thread worker;
    private Thread statsThread;
    private Thread senderThread;

    /** 已封好的包队列：解耦「读 CarLife 视频」与「发 UDP」，避免仪表带宽反压手机码流。 */
    private final ArrayBlockingQueue<List<byte[]>> sendQueue = new ArrayBlockingQueue<>(16);

    private volatile String carlifePhase = "未开始";
    private volatile int negotiatedW;
    private volatile int negotiatedH;
    private volatile int negotiatedFps;

    private volatile long lastVideoAtMs;
    private volatile boolean dashOnline;

    /** 是否已经收到过 CarLife 真画面：收到后停止发送「画面加载中」占位帧。 */
    private volatile boolean videoEver;
    /** 引擎启动时刻，用于 60 秒无画面超时。 */
    private long startedAtMs;

    /** 输出时间戳的最小步进（毫秒）：即使同一毫秒内有多帧，也保证严格递增。 */
    private static final int TS_STEP_MS = 20;
    /** 心跳沉默超过该时长，认为仪表已经离开待机、进入投屏页。 */
    private static final long DASH_CAST_SILENCE_MS = 1200;
    /** 仪表进入投屏后等关键帧的上限，超时先重发最近关键帧兜底。 */
    private static final long KEYFRAME_WAIT_MS = 3000;

    /**
     * 最近一次已经发出去的视频时间戳（毫秒语义的 u32）。占位帧与实时帧共用这一条时间线，
     * 避免「占位帧 ts=0」和「CarLife 首帧 ts=0」撞车被仪表当成重复帧丢掉。
     */
    private long lastOutTs = -1;
    /** 时间戳分配 + 封包必须原子完成，否则占位帧会插进实时帧中间造成 ts/序号倒序。 */
    private final Object packLock = new Object();
    /**
     * 整帧发送锁：占位帧线程和实时帧发送线程同时调用 {@link UdpLink#sendFrame} 时，
     * 两个帧的包会交错写进同一个 socket，仪表侧两帧都解不出来（表现为一直停在 loading）。
     */
    private final Object videoSendLock = new Object();
    /** 最近一个关键帧（Annex-B）及其源时间戳，用来在等不到新关键帧时兜底。 */
    private volatile byte[] lastKeyAu;
    private volatile int lastKeySrcTs;
    /** 仪表刚进入投屏：先丢掉旧的预测帧，等一个关键帧再恢复，避免花屏/永久卡住。 */
    private volatile boolean waitingForKey;
    private long waitingSinceMs;
    private boolean keyFallbackSent;
    /** 仪表此前是否在回应心跳（待机态）；用于识别「待机 → 投屏」的切换时刻。 */
    private volatile boolean dashWasReplying;
    /** 最近一次实际发出关键帧的时刻，用于周期性补发关键帧。 */
    private long lastKeySentAtMs;
    private int keyRepeatCount;
    private boolean firstFrameLogged;
    private long skippedFrames;

    private long framesIn;
    private long framesOut;
    private long droppedFrames;
    private long bytesOut;
    private long windowStartMs;
    private int windowFrames;
    private long windowBytes;

    public CarNineEngine(Context context, Config config) {
        this.context = context.getApplicationContext();
        this.config = config;
        CarLifeLink.setSink(this::log);
    }

    public void setListener(Listener l) {
        this.listener = l;
    }

    public boolean isRunning() {
        return running;
    }

    public String carlifePhase() {
        return carlifePhase;
    }

    /* ------------------------------------------------------------------ */

    public void start() {
        if (running) {
            return;
        }
        running = true;
        windowStartMs = SystemClock.elapsedRealtime();
        worker = new Thread(this::runEngine, "carnine-engine");
        worker.setDaemon(true);
        worker.start();
    }

    public void stop() {
        running = false;
        if (session != null) {
            session.stop();
            session = null;
        }
        if (udp != null) {
            udp.close();
            udp = null;
        }
        // 结束导航 + 退出 Wi-Fi Direct 组，仪表才会离开投屏页。
        stopBleAndWifi(true);
        sendQueue.clear();
        if (senderThread != null) {
            senderThread.interrupt();
            senderThread = null;
        }
        if (statsThread != null) {
            statsThread.interrupt();
            statsThread = null;
        }
        Thread w = worker;
        worker = null;
        if (w != null) {
            w.interrupt();
        }
        state("已停止");
        log("已停止");
    }

    /* ------------------------------------------------------------------ */

    private void runEngine() {
        try {
            state("准备中…");
            // 1) 先拉起 Car+。放在最前面是为了避免流程中途再跳一次 Activity：
            //    主界面点「开始投屏」时它自己也会拉起一次，1.2 秒后回到 CarNine 小窗。
            launchCarPlus();
            // 2) BLE 自举。官方 App 用 BLE 把仪表切到导航/投屏页；UDP 视频只是往那个页面里推画面，
            //    所以 BLE 没连上时仪表根本不收视频（旧版就卡在这一步，只能靠人工「卡 loading」）。
            ensureBle();
            // 3) 仪表投屏走 Wi-Fi Direct（SSID 形如 DIRECT-XXXXXXXX），组主 192.168.1.1 才是 UDP 目标。
            String dashIp = ensureDashWifi();
            state("连接仪表…");
            udp = new UdpLink(new UdpLink.Listener() {
                @Override
                public void onLog(String line) {
                    log(line);
                }

                @Override
                public void onDashReply(int counter) {
                    dashOnline = true;
                    dashWasReplying = true;
                    updateState();
                }

                @Override
                public void onDashLost() {
                    dashOnline = false;
                    updateState();
                }
            }, dashIp);
            udp.open(context);
            log("心跳已启动，等待仪表回应…");
            startSender();
            startStats();
            startedAtMs = SystemClock.elapsedRealtime();
            startPlaceholder();

            while (running) {
                try {
                    CarLifeLink link = new CarLifeLink(new LinkCallback(), 848, 480, config.fps);
                    session = link;
                    // 新一次 CarLife 会话：上一轮的参考帧已经作废，不能拿来给预测帧当参考。
                    lastKeyAu = null;
                    waitingForKey = false;
                    firstFrameLogged = false;
                    lastVideoAtMs = 0;
                    state("等待 Car+ 端口…");
                    link.connect(20_000);
                    if (!link.isClosed()) {
                        state("握手…");
                    }
                    while (running && !link.isClosed()) {
                        Thread.sleep(500);
                        pollDashCast();
                        if (waitingForKey) {
                            maybeResendKeyframe();
                        } else {
                            repeatKeyframeIfStale();
                        }
                        if (link.isVideoStarted() && lastVideoAtMs == 0) {
                            lastVideoAtMs = SystemClock.elapsedRealtime();
                        }
                        if (!videoEver
                                && SystemClock.elapsedRealtime() - startedAtMs > 60_000) {
                            log("CarLife 60 秒没有出画面，退出投屏");
                            state("CarLife 超时，已退出投屏");
                            running = false;
                            break;
                        }
                        if (link.isVideoStarted()
                                && SystemClock.elapsedRealtime() - lastVideoAtMs > 15_000) {
                            log("15 秒没有收到视频帧，重连 CarLife");
                            link.stop();
                            break;
                        }
                    }
                } catch (Exception e) {
                    log("连接 Car+ 失败: " + e.getMessage());
                } finally {
                    if (session != null) {
                        session.stop();
                        session = null;
                    }
                }
                if (!running) {
                    break;
                }
                log("2 秒后重试…");
                Thread.sleep(2000);
            }
            // 60 秒超时等非 stop() 路径退出时，把 UDP/心跳一起关掉，仪表侧才会退出投屏。
            if (udp != null) {
                udp.close();
                udp = null;
            }
            stopBleAndWifi(true);
        } catch (InterruptedException e) {
            // stop()
            stopBleAndWifi(true);
        } catch (Exception e) {
            Log.e(TAG, "engine failed", e);
            log("失败: " + e.getMessage());
            state("失败: " + e.getMessage());
            running = false;
            stopBleAndWifi(true);
        }
    }

    /**
     * BLE 自举：连仪表 → PRE_COMM → AUTH → 发 0x71 导航开始。
     *
     * <p>这一步才是仪表切到「导航/投屏页」的开关；旧版只推 UDP 视频，仪表没进页面就一直
     * 显示 CarNine 自己的 loading 占位帧。失败也继续往下走，让用户至少能试 P2P 直连。
     */
    private void ensureBle() {
        SharedPreferences sp = context.getSharedPreferences("carnine", Context.MODE_PRIVATE);
        String mac = sp.getString("ble_mac", "");
        String serial = sp.getString("ble_serial", "");
        String secret = sp.getString("ble_secret", "");
        if (mac.isEmpty() || serial.isEmpty() || secret.isEmpty()) {
            log("未配置车辆 BLE 信息（MAC / 序列号 / blue_secret），跳过 BLE 自举。\n"
                    + "请到「手动连接」页填写并点「连接并握手」保存，再重新开始投屏。");
            return;
        }
        for (int attempt = 1; attempt <= 2; attempt++) {
            state("BLE 握手…");
            log("BLE 自举：连接 " + mac + "（SN " + serial + "）"
                    + (attempt > 1 ? "，第 " + attempt + " 次尝试" : "") + "…");
            final NbBleClient client = new NbBleClient(context, mac, serial, secret,
                    new NbBleClient.Listener() {
                        @Override
                        public void onLog(String line) {
                            log(line);
                        }

                        @Override
                        public void onState(String s) {
                            state(s);
                        }
                    });
            ble = client;
            client.connect();
            if (client.awaitReady(BLE_READY_TIMEOUT_MS)) {
                log("BLE 自举完成：仪表已进入导航/投屏页");
                client.startNav();
                return;
            }
            String why = client.failReason();
            log("BLE 自举失败" + (why == null || why.isEmpty() ? "（超时）" : "：" + why)
                    + (attempt == 1 ? "，2 秒后重试一次" : "，继续尝试 Wi-Fi Direct 投屏"));
            client.close();
            ble = null;
            if (attempt == 1) {
                try {
                    Thread.sleep(2000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    /**
     * 仪表投屏走 Wi-Fi Direct：仪表是组主（192.168.1.1），手机必须先进这个组，
     * UDP 包才会落到仪表上；否则包会走移动数据，仪表毫无反应。
     *
     * @return 组主 IP；连不上时退回配置里的默认 IP。
     */
    private String ensureDashWifi() throws InterruptedException {
        if (!CastWifi.hasPermissions(context)) {
            log("缺少「附近的 Wi-Fi 设备」权限，跳过 Wi-Fi Direct，按 " + config.dashIp + " 投屏");
            return config.dashIp;
        }
        final CastWifi wifi = new CastWifi(context, new CastWifi.Listener() {
            @Override
            public void onLog(String line) {
                log(line);
            }

            @Override
            public void onP2pState(boolean connected, String groupOwnerIp) {
                if (connected && groupOwnerIp != null && !groupOwnerIp.isEmpty()) {
                    log("仪表 P2P 已连接，组主 " + groupOwnerIp);
                }
            }
        });
        castWifi = wifi;
        if (!wifi.start()) {
            log("Wi-Fi Direct 不可用，按 " + config.dashIp + " 投屏");
            return config.dashIp;
        }
        if (wifi.isConnected() && wifi.groupOwnerIp() != null) {
            log("Wi-Fi Direct 已连接，组主 " + wifi.groupOwnerIp());
            return wifi.groupOwnerIp();
        }

        state("连接仪表 Wi-Fi…");
        log("开始找仪表 Wi-Fi Direct（设备名以 DIRECT- 开头）…");
        long deadline = SystemClock.elapsedRealtime() + P2P_CONNECT_TIMEOUT_MS;
        long nextDiscoverAt = 0;
        long lastInviteAt = 0;
        while (running && SystemClock.elapsedRealtime() < deadline) {
            if (wifi.isConnected()) {
                String ip = wifi.groupOwnerIp();
                if (ip != null && !ip.isEmpty()) {
                    return ip;
                }
            }
            long now = SystemClock.elapsedRealtime();
            if (now >= nextDiscoverAt) {
                wifi.discover();
                nextDiscoverAt = now + 8000;
            }
            // 发现列表是异步回调的：每轮都看一眼有没有仪表，有就邀请它建组。
            if (now - lastInviteAt > 10_000) {
                for (android.net.wifi.p2p.WifiP2pDevice d : wifi.peers()) {
                    if (CastWifi.isDashPeer(d)) {
                        lastInviteAt = now;
                        log("找到仪表 P2P（" + d.deviceName + "），发起连接…");
                        wifi.connect(d);
                        break;
                    }
                }
            }
            Thread.sleep(500);
        }
        String ip = wifi.groupOwnerIp();
        if (ip != null && !ip.isEmpty()) {
            return ip;
        }
        // 部分固件只开普通热点、不走 P2P：用首次填写/「手动连接」页保存的 SSID+密码兜底。
        String ssid = context.getSharedPreferences("carnine", Context.MODE_PRIVATE)
                .getString("dash_wifi_ssid", "");
        String wifiPwd = context.getSharedPreferences("carnine", Context.MODE_PRIVATE)
                .getString("dash_wifi_password", "");
        if (ssid != null && !ssid.isEmpty() && wifiPwd != null && wifiPwd.length() >= 8) {
            log("Wi-Fi Direct 没连上，尝试直接连接仪表 Wi-Fi（" + ssid + "）…");
            if (wifi.requestWifi(ssid, wifiPwd)) {
                long wifiDeadline = SystemClock.elapsedRealtime() + 20_000;
                while (running && SystemClock.elapsedRealtime() < wifiDeadline) {
                    if (wifi.isConnected()) {
                        String wip = wifi.groupOwnerIp();
                        if (wip != null && !wip.isEmpty()) {
                            return wip;
                        }
                    }
                    Thread.sleep(500);
                }
            }
        }
        log("没连上仪表 Wi-Fi，退回 " + config.dashIp + "（多半收不到画面）");
        return config.dashIp;
    }

    /** 停 BLE（含导航结束）与 Wi-Fi Direct 组；dropGroup=true 时让仪表退出投屏页。 */
    private void stopBleAndWifi(boolean dropGroup) {
        NbBleClient b = ble;
        ble = null;
        if (b != null) {
            try {
                b.stopNav();
            } catch (Exception ignored) {
            }
            try {
                b.close();
            } catch (Exception ignored) {
            }
        }
        CastWifi w = castWifi;
        castWifi = null;
        if (w != null) {
            if (dropGroup) {
                try {
                    w.disconnect();
                } catch (Exception ignored) {
                }
            }
            try {
                w.close();
            } catch (Exception ignored) {
            }
        }
    }

    private void launchCarPlus() {
        try {
            PackageManager pm = context.getPackageManager();
            Intent intent = new Intent();
            intent.setComponent(new ComponentName(CARPLUS_PACKAGE, CARPLUS_ACTIVITY));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            if (pm.resolveActivity(intent, 0) == null) {
                Intent launch = pm.getLaunchIntentForPackage(CARPLUS_PACKAGE);
                if (launch == null) {
                    log("找不到 Car+（" + CARPLUS_PACKAGE + "），请确认本机是 ColorOS 并且 Car+ 已安装");
                    return;
                }
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                intent = launch;
            }
            context.startActivity(intent);
            log("已拉起 Car+，等待其 CarLife 组件监听端口…");
            Thread.sleep(1500);
        } catch (Exception e) {
            log("拉起 Car+ 失败: " + e.getMessage());
        }
    }

    /* ------------------------------------------------------------------ */

    public interface PreviewListener {
        /** 一帧已解码的画面（ARGB_8888，调用方拥有所有权）。 */
        void onPreviewFrame(Bitmap bitmap);
    }

    private volatile PreviewListener previewListener;
    private H264Decoder previewDecoder;

    public void setPreviewListener(PreviewListener l) {
        this.previewListener = l;
    }

    /** 把预览区上的触摸换算成 CarLife 画布坐标后回传手机。 */
    public boolean touch(int action, int x, int y) {
        CarLifeLink l = session;
        return l != null && l.touch(action, x, y);
    }

    public boolean videoStarted() {
        CarLifeLink l = session;
        return l != null && l.isVideoStarted();
    }

    private final class LinkCallback implements CarLifeLink.Callback {
        @Override
        public void onState(String s) {
            log("[CarLife] " + s);
            carlifePhase = s;
            updateState();
        }

        @Override
        public void onVideoInit(int width, int height, int fps) {
            negotiatedW = width;
            negotiatedH = height;
            negotiatedFps = fps;
            log("CarLife 协商画布 " + width + "x" + height + "@" + fps);
            if (width != 848 || height != 480) {
                log("注意: 协商结果不是 848x480，仪表可能无法显示（Car+ 的编码尺寸由它决定）");
            }
        }

        @Override
        public void onVideoFrame(byte[] h264AnnexB, long timestampSec) {
            if (!running) {
                return;
            }
            if (!videoEver) {
                videoEver = true;
                log("收到 CarLife 首帧，切换为实时画面（占位图停止）");
            }
            lastVideoAtMs = SystemClock.elapsedRealtime();
            byte[] au = H264.toAnnexB(h264AnnexB);
            boolean key = H264.hasIdr(au);
            int srcTs = (int) (timestampSec * 1000);
            if (!firstFrameLogged) {
                firstFrameLogged = true;
                log("首帧分析: " + H264.describe(au) + " · " + au.length + " 字节 · "
                        + (key ? "关键帧" : "非关键帧") + " · 源时间戳=" + timestampSec + "s");
            }
            if (key) {
                lastKeyAu = au;
                lastKeySrcTs = srcTs;
            }
            // 仪表刚进入投屏 / 还没有任何参考帧：预测帧解不出来，先丢掉，等关键帧。
            if (waitingForKey) {
                if (!key) {
                    skippedFrames++;
                    maybeResendKeyframe();
                    feedPreview(au);
                    return;
                }
                waitingForKey = false;
                log("已收到关键帧，恢复发送画面");
            } else if (!key && lastKeyAu == null) {
                waitingForKey = true;
                waitingSinceMs = SystemClock.elapsedRealtime();
                keyFallbackSent = false;
                log("收到的是预测帧且尚无关键帧，暂不发送（请求手机重发关键帧）");
                CarLifeLink l = session;
                if (l != null) {
                    l.requestKeyframe();
                }
                skippedFrames++;
                feedPreview(au);
                return;
            }
            framesIn++;
            try {
                List<byte[]> packets;
                synchronized (packLock) {
                    packets = packetizer.pack(au, nextTimestampLocked(srcTs), key);
                }
                if (!sendQueue.offer(packets)) {
                    // 队列满说明仪表侧跟不上：丢最旧的一帧，优先保证低延迟。
                    sendQueue.poll();
                    sendQueue.offer(packets);
                    droppedFrames++;
                }
                windowFrames++;
                for (byte[] p : packets) {
                    windowBytes += p.length;
                }
                if (key) {
                    lastKeySentAtMs = SystemClock.elapsedRealtime();
                }
            } catch (Exception e) {
                log("封包失败: " + e.getMessage());
            }
            feedPreview(au);
        }

        @Override
        public void onClosed(String reason) {
            log("CarLife 会话中断: " + reason);
            state("CarLife 中断: " + reason);
        }
    }

    /** 本机小窗预览：只在「Carlife 画面」页可见时才解码，避免无谓的 CPU 开销。 */
    private void feedPreview(byte[] au) {
        // 解码器常驻：即使此刻不在「CarLife 画面」页，也要让它持续吃完整码流。
        // 否则切回画面页时解码器缺 SPS/PPS/IDR，会一直黑屏（1.0.0 修复）。
        if (au.length == 0) {
            return;
        }
        try {
            if (previewDecoder == null) {
                previewDecoder = new H264Decoder(new H264Decoder.Listener() {
                    @Override
                    public void onDecoderReady(int width, int height) {
                        log("预览解码器就绪 " + width + "x" + height);
                    }

                    @Override
                    public void onFrameRendered(long totalFrames, int luminance) {
                    }

                    @Override
                    public void onBitmap(Bitmap bitmap) {
                        PreviewListener l = previewListener;
                        if (l == null) {
                            return;
                        }
                        Bitmap copy = bitmap.copy(Bitmap.Config.ARGB_8888, false);
                        if (copy != null) {
                            l.onPreviewFrame(copy);
                        }
                    }

                    @Override
                    public void onDecoderError(String message) {
                        log("预览解码失败: " + message);
                    }
                });
            }
            previewDecoder.feed(au, 0, au.length, System.nanoTime() / 1000, 848, 480);
        } catch (Throwable t) {
            log("预览解码异常: " + t.getMessage());
        }
    }

    /* ------------------------------------------------------------------ */

    private void startSender() {
        senderThread = new Thread(() -> {
            while (running) {
                List<byte[]> packets;
                try {
                    packets = sendQueue.poll(200, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    return;
                }
                if (packets == null) {
                    continue;
                }
                UdpLink link = udp;
                if (link == null) {
                    continue;
                }
                try {
                    synchronized (videoSendLock) {
                        link.sendFrame(packets);
                    }
                    framesOut++;
                } catch (Exception e) {
                    log("发送失败: " + e.getMessage());
                }
            }
        }, "carnine-sender");
        senderThread.setDaemon(true);
        senderThread.start();
    }

    private void startStats() {
        statsThread = new Thread(() -> {
            while (running) {
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException e) {
                    return;
                }
                long now = SystemClock.elapsedRealtime();
                long elapsed = Math.max(1, now - windowStartMs);
                double fps = windowFrames * 1000.0 / elapsed;
                double kbps = windowBytes * 8.0 / elapsed;
                long total = udp == null ? 0 : udp.bytesSent();
                String dash = udp != null && udp.everReplied() ? "在线" : "无回应";
                String text = String.format(Locale.US,
                        "仪表 %s · 输出 %.1f fps · %.0f kbps · 已发 %d 帧 / %.1f MB · 序号 %d · 丢弃 %d",
                        dash, fps, kbps, framesOut, total / 1048576.0, packetizer.sequence(),
                        droppedFrames);
                stats(text);
                windowStartMs = now;
                windowFrames = 0;
                windowBytes = 0;
                lastKbps = kbps;
                lastFps = fps;
            }
        }, "carnine-stats");
        statsThread.setDaemon(true);
        statsThread.start();
    }

    private volatile double lastKbps;
    private volatile double lastFps;

    public double lastKbps() {
        return lastKbps;
    }

    public double lastFps() {
        return lastFps;
    }

    public long framesIn() {
        return framesIn;
    }

    public long framesOut() {
        return framesOut;
    }

    public int negotiatedW() {
        return negotiatedW;
    }

    public int negotiatedH() {
        return negotiatedH;
    }

    public int negotiatedFps() {
        return negotiatedFps;
    }

    /* ------------------------------------------------------------------ */

    /**
     * 分配一个严格递增的输出时间戳（毫秒）。
     *
     * <p>仪表对「时间戳不前进」的帧非常敏感：占位帧以前每秒重发同一批包（ts 恒为 0、
     * 序号也不变），CarLife 首帧的 ts 也是 0，很可能被仪表当作重复帧丢掉，之后就再也
     * 等不到可解码的关键帧。这里把占位帧与实时帧放在同一条时间线上。
     *
     * <p>调用方必须持有 {@link #packLock}，保证时间戳与包序号同序。
     */
    private int nextTimestampLocked(int sourceMs) {
        long requested = sourceMs & 0xFFFFFFFFL;
        long ts;
        if (lastOutTs < 0) {
            ts = requested;
        } else {
            ts = Math.max(requested, lastOutTs + TS_STEP_MS);
        }
        lastOutTs = ts & 0xFFFFFFFFL;
        return (int) lastOutTs;
    }

    /**
     * 仪表已停止回应心跳（离开待机、进入投屏页）时调用：旧预测帧在仪表那边没有参考帧，
     * 继续发只会花屏。改为等一个关键帧，并请求手机重发。
     */
    private void pollDashCast() {
        UdpLink link = udp;
        if (link == null) {
            return;
        }
        long last = link.lastReplyAtMs();
        if (last == 0) {
            return; // 仪表从没回应过：本来就在投屏/待机不明，不做切换
        }
        boolean replying = System.currentTimeMillis() - last < DASH_CAST_SILENCE_MS;
        if (replying || !dashWasReplying) {
            return;
        }
        dashWasReplying = false;
        CarLifeLink l = session;
        if (l == null || !l.isVideoStarted() || waitingForKey) {
            return;
        }
        waitingForKey = true;
        waitingSinceMs = SystemClock.elapsedRealtime();
        keyFallbackSent = false;
        log("仪表停止回应心跳（已进入投屏），丢弃旧的预测帧，等待关键帧…");
        state("仪表已进入投屏 · 等待关键帧");
        l.requestKeyframe();
    }

    /**
     * 周期性补发最近的关键帧。
     *
     * <p>Car+ 的编码器通常只在开流时给一个 IDR，之后全是预测帧（官方参数 repeatKey=0），
     * 一旦仪表在首个 IDR 之后才切进投屏页，它就永远没有参考帧，只能停在 loading。
     * 用户手动「停止 → 再开始」之所以有效，本质就是重新开流又产生了一个 IDR。
     * 这里每隔约 1.5 秒把最近的关键帧用新的序号/时间戳再发一次，仪表无论什么时候
     * 进入投屏页，都能在一个周期内拿到可解码的画面。
     */
    private void repeatKeyframeIfStale() {
        if (!videoEver) {
            return;
        }
        byte[] key = lastKeyAu;
        if (key == null) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (now - lastKeySentAtMs < 1500) {
            return;
        }
        // CarLife 已经断流时不要一直灌旧画面。
        if (lastVideoAtMs == 0 || now - lastVideoAtMs > 3000) {
            return;
        }
        lastKeySentAtMs = now;
        keyRepeatCount++;
        if (keyRepeatCount == 1 || keyRepeatCount % 20 == 0) {
            log("补发关键帧（第 " + keyRepeatCount + " 次），保证仪表随时能同步画面");
        }
        try {
            List<byte[]> packets;
            synchronized (packLock) {
                packets = packetizer.pack(key, nextTimestampLocked(lastKeySrcTs), true);
            }
            if (!sendQueue.offer(packets)) {
                sendQueue.poll();
                sendQueue.offer(packets);
                droppedFrames++;
            }
        } catch (Exception e) {
            log("补发关键帧失败: " + e.getMessage());
        }
    }

    /** 等待关键帧超过 3 秒时，把最近的关键帧重新封包发一次，至少让仪表有画面。 */
    private void maybeResendKeyframe() {
        if (keyFallbackSent || SystemClock.elapsedRealtime() - waitingSinceMs < KEYFRAME_WAIT_MS) {
            return;
        }
        byte[] key = lastKeyAu;
        if (key == null) {
            return;
        }
        keyFallbackSent = true;
        log("等待关键帧超时，重发最近关键帧（可能短暂停留在旧画面）");
        try {
            List<byte[]> packets;
            synchronized (packLock) {
                packets = packetizer.pack(key, nextTimestampLocked(lastKeySrcTs), true);
            }
            if (!sendQueue.offer(packets)) {
                sendQueue.poll();
                sendQueue.offer(packets);
                droppedFrames++;
            }
            // 关键帧已经作为新的参考帧发出，后续预测帧可以正常解码了。
            // 若一直停在 waitingForKey，后续所有预测帧都会被丢掉，画面会永久冻结。
            waitingForKey = false;
        } catch (Exception e) {
            log("重发关键帧失败: " + e.getMessage());
        }
    }

    /* ------------------------------------------------------------------ */

    /**
     * 「画面加载中」占位帧：把用户给的底图编码成 H.264 先发给仪表（1Hz 重发防仪表清屏），
     * CarLife 首帧一到立即停。CarLife 画面是全帧，会自然盖住底图。
     */
    private void startPlaceholder() {
        Thread t = new Thread(() -> {
            try {
                Bitmap bmp = BitmapFactory.decodeResource(context.getResources(), R.drawable.loading);
                if (bmp == null) {
                    log("占位图解码失败（R.drawable.loading）");
                    return;
                }
                Bitmap frame = bmp;
                if (bmp.getWidth() != 848 || bmp.getHeight() != 480) {
                    frame = Bitmap.createScaledBitmap(bmp, 848, 480, true);
                }
                byte[] au = StillFrameEncoder.encode(frame);
                if (frame != bmp) {
                    frame.recycle();
                }
                bmp.recycle();
                if (au == null) {
                    return;
                }
                // 占位帧每秒重新封包：序号递增、时间戳递增。以前复用同一批包（ts 恒 0、
                // 序号不变），仪表很可能按序号/时间戳去重，反而把随后 ts=0 的 CarLife
                // 首帧丢掉，于是永远停在 loading。
                boolean first = true;
                long base = -1000;
                while (running && !videoEver) {
                    UdpLink link = udp;
                    if (link != null) {
                        try {
                            List<byte[]> packets;
                            synchronized (packLock) {
                                // 再检查一次：真画面已经开始时，不能再用「更新的时间戳」
                                // 发一张占位图，否则仪表会把 loading 又盖回实时画面上。
                                if (videoEver) {
                                    break;
                                }
                                packets = packetizer.pack(au, nextTimestampLocked((int) (base + 1000)), true);
                            }
                            if (first) {
                                first = false;
                                log("已发送「画面加载中」占位帧（" + packets.size() + " 包），等待 CarLife 画面…");
                            }
                            synchronized (videoSendLock) {
                                link.sendFrame(packets);
                            }
                        } catch (Exception e) {
                            log("占位帧发送失败: " + e.getMessage());
                        }
                    }
                    base += 1000;
                    Thread.sleep(1000);
                }
            } catch (InterruptedException ignored) {
            } catch (Exception e) {
                log("占位帧编码失败: " + e.getMessage());
            }
        }, "carnine-loading");
        t.setDaemon(true);
        t.start();
    }

    private void updateState() {
        if (!running) {
            return;
        }
        String dash = dashOnline ? "仪表在线" : "仪表无回应";
        if (session != null && session.isVideoStarted()) {
            state(dash + " · 投屏中");
        } else {
            state(dash + " · " + carlifePhase);
        }
    }

    private void log(String line) {
        LogBook.get().add(line);
        Log.i(TAG, line);
        Listener l = listener;
        if (l != null) {
            l.onLog(line);
        }
    }

    private void state(String s) {
        carlifePhase = s;
        Listener l = listener;
        if (l != null) {
            l.onState(s);
        }
    }

    private void stats(String s) {
        Listener l = listener;
        if (l != null) {
            l.onStats(s);
        }
    }
}
