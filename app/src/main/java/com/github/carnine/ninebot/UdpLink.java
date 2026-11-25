package com.github.carnine.ninebot;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.util.Log;

import java.io.Closeable;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketException;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

/**
 * 九号仪表的 UDP 链路：视频走 5012，心跳走 5013，两者本地端口也是 5012/5013。
 *
 * <p>心跳包（20 字节）: 85 CC 00 04 | 0 | 0 | 0 | counter(LE u32) | 02 | 0 …
 * 仪表回应把 [7] 置 1，并把 counter 原样带回。1Hz 发送，4 秒无回应视为掉线。
 */
public final class UdpLink implements Closeable {

    private static final String TAG = "CarNine/Udp";

    public static final int VIDEO_PORT = 5012;
    public static final int CONTROL_PORT = 5013;

    public interface Listener {
        void onLog(String line);

        void onDashReply(int counter);

        void onDashLost();
    }

    private final Listener listener;
    private final String targetIp;

    private DatagramSocket videoSocket;
    private DatagramSocket controlSocket;
    private InetSocketAddress target;
    private Network network;

    private volatile boolean closed;
    private int heartbeatCounter;
    private volatile long lastReplyAtMs;
    private volatile boolean everReplied;

    private final AtomicLong bytesSent = new AtomicLong();
    private final AtomicLong packetsSent = new AtomicLong();
    private final AtomicLong framesSent = new AtomicLong();

    public UdpLink(Listener listener, String targetIp) {
        this.listener = listener;
        this.targetIp = targetIp;
    }

    public long bytesSent() {
        return bytesSent.get();
    }

    public long packetsSent() {
        return packetsSent.get();
    }

    public long framesSent() {
        return framesSent.get();
    }

    public long lastReplyAtMs() {
        return lastReplyAtMs;
    }

    public boolean everReplied() {
        return everReplied;
    }

    /** 绑定本地 5012/5013 并启动心跳。失败抛异常。 */
    public void open(Context context) throws IOException {
        InetAddress dst = InetAddress.getByName(targetIp);
        target = new InetSocketAddress(dst, VIDEO_PORT);
        listener.onLog("Wi-Fi 状态: " + wifiSummary(context));
        network = pickNetwork(context, targetIp);
        if (network != null) {
            listener.onLog("UDP 绑定到网络: " + describe(context, network));
        } else {
            listener.onLog("UDP 使用默认网络（没有 Wi-Fi/以太网网络，或没有任何网络与 " + targetIp + " 同网段）");
        }
        videoSocket = newSocket(VIDEO_PORT);
        controlSocket = newSocket(CONTROL_PORT);
        listener.onLog("UDP 本地端口 " + VIDEO_PORT + "/" + CONTROL_PORT + " 已绑定，目标 " + targetIp);
        startHeartbeat();
    }

    private DatagramSocket newSocket(int localPort) throws IOException {
        DatagramSocket socket = new DatagramSocket(null);
        socket.setReuseAddress(true);
        socket.setSendBufferSize(1024 * 1024);
        socket.bind(new InetSocketAddress(localPort));
        if (network != null) {
            try {
                network.bindSocket(socket);
            } catch (Exception e) {
                listener.onLog("绑定网络失败（继续用默认路由）: " + e.getMessage());
            }
        }
        return socket;
    }

    public void sendFrame(List<byte[]> packets) {
        if (closed || videoSocket == null) {
            return;
        }
        int count = 0;
        for (byte[] p : packets) {
            try {
                DatagramPacket dp = new DatagramPacket(p, p.length, target);
                videoSocket.send(dp);
                bytesSent.addAndGet(p.length);
                packetsSent.incrementAndGet();
            } catch (IOException e) {
                if (!closed) {
                    listener.onLog("UDP 发送失败: " + e.getMessage());
                }
                return;
            }
            count++;
            if ((count & 7) == 0) {
                LockSupport.parkNanos(750_000L);
            }
        }
        framesSent.incrementAndGet();
    }

    /* ---------------- 心跳 ---------------- */

    private void startHeartbeat() {
        Thread t = new Thread(() -> {
            byte[] buffer = new byte[64];
            while (!closed) {
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException e) {
                    return;
                }
                if (closed || controlSocket == null) {
                    return;
                }
                int counter = heartbeatCounter++ & 0xFFFF;
                byte[] packet = Heartbeat.packet(counter);
                try {
                    controlSocket.send(new DatagramPacket(packet, packet.length, target));
                } catch (IOException e) {
                    if (!closed) {
                        listener.onLog("心跳发送失败: " + e.getMessage());
                    }
                    continue;
                }
                // 读取最多 8 个回应
                long deadline = System.currentTimeMillis() + 120;
                for (int i = 0; i < 8; i++) {
                    long left = deadline - System.currentTimeMillis();
                    if (left <= 0) {
                        break;
                    }
                    try {
                        controlSocket.setSoTimeout((int) left);
                        DatagramPacket reply = new DatagramPacket(buffer, buffer.length);
                        controlSocket.receive(reply);
                        int c = Heartbeat.parseReply(buffer, reply.getLength());
                        if (c >= 0) {
                            long now = System.currentTimeMillis();
                            lastReplyAtMs = now;
                            if (!everReplied) {
                                everReplied = true;
                                listener.onLog("仪表已回应（counter=" + c + "），可以发画面了");
                            }
                            listener.onDashReply(c);
                        }
                    } catch (java.net.SocketTimeoutException timeout) {
                        break;
                    } catch (IOException e) {
                        if (!closed) {
                            listener.onLog("心跳接收失败: " + e.getMessage());
                        }
                        break;
                    }
                }
                if (everReplied && System.currentTimeMillis() - lastReplyAtMs > 4000) {
                    everReplied = false;
                    listener.onDashLost();
                }
            }
        }, "ninebot-heartbeat");
        t.setDaemon(true);
        t.start();
    }

    /* ---------------- 网络选择 ---------------- */

    private Network pickNetwork(Context context, String ip) {
        ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) {
            return null;
        }
        byte[] want = parseIpv4(ip);
        Network fallbackWifi = null;
        for (Network n : cm.getAllNetworks()) {
            NetworkCapabilities nc = cm.getNetworkCapabilities(n);
            if (nc == null) {
                continue;
            }
            boolean wifi = nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
            boolean eth = nc.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET);
            listenerLog(context, n, nc);
            if (!wifi && !eth) {
                continue;
            }
            if (fallbackWifi == null) {
                fallbackWifi = n;
            }
            if (want == null) {
                continue;
            }
            LinkProperties lp = cm.getLinkProperties(n);
            if (lp == null) {
                continue;
            }
            for (android.net.LinkAddress la : lp.getLinkAddresses()) {
                InetAddress addr = la.getAddress();
                if (!(addr instanceof Inet4Address)) {
                    continue;
                }
                byte[] have = addr.getAddress();
                if (have.length == 4 && have[0] == want[0] && have[1] == want[1] && have[2] == want[2]) {
                    return n;
                }
            }
        }
        return fallbackWifi;
    }

    /** 把每个网络都打出来，方便判断「手机到底有没有连仪表的 Wi-Fi」。 */
    private void listenerLog(Context context, Network n, NetworkCapabilities nc) {
        if (listener == null) {
            return;
        }
        StringBuilder sb = new StringBuilder("网络 ").append(describe(context, n));
        if (nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
            sb.append(" [Wi-Fi]");
        }
        if (nc.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
            sb.append(" [以太网]");
        }
        if (nc.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
            sb.append(" [移动数据]");
        }
        if (nc.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
            sb.append(" [VPN]");
        }
        listener.onLog(sb.toString());
    }

    /** 当前 Wi-Fi 的 SSID/本机 IP，用于区分「没连仪表热点」还是「选网失败」。 */
    public static String wifiSummary(Context context) {
        StringBuilder sb = new StringBuilder();
        WifiManager wm = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wm != null) {
            if (!wm.isWifiEnabled()) {
                sb.append("Wi-Fi 已关闭");
            } else {
                WifiInfo info = wm.getConnectionInfo();
                String ssid = info == null ? null : info.getSSID();
                if (ssid == null || ssid.contains("unknown")) {
                    sb.append("Wi-Fi 未连接");
                } else {
                    sb.append(ssid.replace("\"", ""));
                    int ipInt = info.getIpAddress();
                    if (ipInt != 0) {
                        sb.append(' ').append((ipInt & 0xFF)).append('.')
                                .append((ipInt >> 8) & 0xFF).append('.')
                                .append((ipInt >> 16) & 0xFF).append('.')
                                .append((ipInt >> 24) & 0xFF);
                    }
                    sb.append(" (").append(info.getFrequency()).append(" MHz)");
                }
            }
        }
        ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm != null) {
            for (Network n : cm.getAllNetworks()) {
                NetworkCapabilities nc = cm.getNetworkCapabilities(n);
                if (nc == null || !nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    continue;
                }
                LinkProperties lp = cm.getLinkProperties(n);
                if (lp != null) {
                    sb.append(" · 网卡 ").append(lp.getInterfaceName()).append(' ').append(lp.getLinkAddresses());
                }
            }
        }
        return sb.toString();
    }

    private static String describe(Context context, Network n) {
        ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        LinkProperties lp = cm == null ? null : cm.getLinkProperties(n);
        if (lp == null) {
            return n.toString();
        }
        return lp.getInterfaceName() + " " + lp.getLinkAddresses();
    }

    private static byte[] parseIpv4(String ip) {
        String[] parts = ip.trim().split("\\.");
        if (parts.length != 4) {
            return null;
        }
        byte[] out = new byte[4];
        try {
            for (int i = 0; i < 4; i++) {
                int v = Integer.parseInt(parts[i]);
                if (v < 0 || v > 255) {
                    return null;
                }
                out[i] = (byte) v;
            }
        } catch (NumberFormatException e) {
            return null;
        }
        return out;
    }

    @Override
    public void close() {
        closed = true;
        if (videoSocket != null) {
            videoSocket.close();
            videoSocket = null;
        }
        if (controlSocket != null) {
            controlSocket.close();
            controlSocket = null;
        }
        Log.i(TAG, "UDP 已关闭");
    }
}
