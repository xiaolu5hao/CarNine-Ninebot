package com.github.carnine.net;

import android.Manifest;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiManager;
import android.net.wifi.WifiNetworkSpecifier;
import android.net.wifi.p2p.WifiP2pConfig;
import android.net.wifi.p2p.WifiP2pDevice;
import android.net.wifi.p2p.WifiP2pDeviceList;
import android.net.wifi.p2p.WifiP2pInfo;
import android.net.wifi.p2p.WifiP2pManager;
import android.net.wifi.p2p.WifiP2pManager.Channel;
import android.net.wifi.WpsInfo;
import android.os.Build;
import android.os.Looper;

import java.io.Closeable;
import java.util.ArrayList;
import java.util.List;

/**
 * 仪表投屏所需的 Wi-Fi 链路。
 *
 * <p>官方 App 的投屏数据走 Wi-Fi Direct（仪表是 GO，SSID 形如 {@code DIRECT-XXXXXXXX}，
 * 组主 IP 一般是 192.168.1.1）。本类负责：发现仪表 P2P 设备、发起连接、拿到组主 IP。
 *
 * <p>仪表不在投屏页时可能根本不开这个组；此时 UDP 包发出去也没有任何效果。
 */
public final class CastWifi implements Closeable {

    /** 仪表 P2P 接口的 MAC（官方 App 缓存在 wifi_p2p.xml 里）。 */
    /**
     * 如果知道自己车的 P2P MAC，可填在这里精确匹配；留空则按设备名 {@code DIRECT-} 前缀匹配。
     * 仓库不提供真实 MAC。
     */
    public static final String DASH_P2P_MAC = "";

    /** 是否是仪表：优先精确 MAC，其次 P2P 设备名（热点名）以 DIRECT- 开头。 */
    public static boolean isDashPeer(android.net.wifi.p2p.WifiP2pDevice d) {
        if (d == null) {
            return false;
        }
        if (!DASH_P2P_MAC.isEmpty() && DASH_P2P_MAC.equalsIgnoreCase(d.deviceAddress)) {
            return true;
        }
        return d.deviceName != null && d.deviceName.startsWith("DIRECT-");
    }

    public interface Listener {
        void onLog(String line);

        void onP2pState(boolean connected, String groupOwnerIp);
    }

    private final Context context;
    private final Listener listener;

    private WifiP2pManager manager;
    private Channel channel;
    private BroadcastReceiver receiver;

    private volatile boolean connected;
    private volatile String groupOwnerIp;
    private volatile List<WifiP2pDevice> peers = new ArrayList<>();
    private ConnectivityManager.NetworkCallback wifiCallback;
    private Network wifiNetwork;

    public CastWifi(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
    }

    public static boolean hasPermissions(Context context) {
        if (Build.VERSION.SDK_INT >= 33) {
            return context.checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES)
                    == PackageManager.PERMISSION_GRANTED;
        }
        return context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    /** 注册广播接收器并初始化 P2P 通道。重复调用安全。 */
    public boolean start() {
        if (receiver != null) {
            return true;
        }
        WifiManager wm = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);
        if (wm == null || !wm.isWifiEnabled()) {
            listener.onLog("P2P 不可用：Wi-Fi 已关闭，请先打开 Wi-Fi");
            return false;
        }
        manager = (WifiP2pManager) context.getSystemService(Context.WIFI_P2P_SERVICE);
        if (manager == null) {
            listener.onLog("P2P 不可用：本机没有 Wi-Fi Direct 服务");
            return false;
        }
        channel = manager.initialize(context, Looper.getMainLooper(), new WifiP2pManager.ChannelListener() {
            @Override
            public void onChannelDisconnected() {
                listener.onLog("P2P 通道断开，重新初始化");
                channel = null;
                receiver = null;
                start();
            }
        });
        if (channel == null) {
            listener.onLog("P2P 通道初始化失败");
            return false;
        }
        receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent intent) {
                handle(intent);
            }
        };
        IntentFilter filter = new IntentFilter();
        filter.addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION);
        filter.addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION);
        filter.addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION);
        filter.addAction(WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION);
        try {
            context.registerReceiver(receiver, filter);
        } catch (Exception e) {
            listener.onLog("注册 P2P 广播失败: " + e.getMessage());
            receiver = null;
            return false;
        }
        return true;
    }

    private void handle(Intent intent) {
        String action = intent.getAction();
        if (WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION.equals(action)) {
            int state = intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1);
            boolean on = state == WifiP2pManager.WIFI_P2P_STATE_ENABLED;
            listener.onLog("P2P " + (on ? "已开启" : "已关闭"));
            return;
        }
        if (WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION.equals(action)) {
            requestPeers();
            return;
        }
        if (WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION.equals(action)) {
            requestInfo();
            return;
        }
        if (WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION.equals(action)) {
            WifiP2pDevice self = intent.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_DEVICE);
            if (self != null) {
                listener.onLog("本机 P2P: " + self.deviceName + " " + self.deviceAddress);
            }
        }
    }

    /** 扫描周围的 P2P 设备（仪表作为 GO 或 peer 出现）。 */
    public void discover() {
        if (!start()) {
            return;
        }
        if (!hasPermissions(context)) {
            listener.onLog("没有 Wi-Fi 权限，无法扫描 P2P");
            return;
        }
        manager.discoverPeers(channel, new WifiP2pManager.ActionListener() {
            @Override
            public void onSuccess() {
                listener.onLog("P2P 扫描已启动，等待仪表回应…");
            }

            @Override
            public void onFailure(int reason) {
                listener.onLog("P2P 扫描失败: " + reasonText(reason));
            }
        });
    }

    private void requestPeers() {
        if (manager == null || channel == null) {
            return;
        }
        try {
            manager.requestPeers(channel, new WifiP2pManager.PeerListListener() {
                @Override
                public void onPeersAvailable(WifiP2pDeviceList deviceList) {
                    List<WifiP2pDevice> list = new ArrayList<>(deviceList.getDeviceList());
                    peers = list;
                    if (list.isEmpty()) {
                        listener.onLog("P2P 扫描结果为空（仪表可能没进投屏页，或没开 Wi-Fi Direct）");
                    }
                    for (WifiP2pDevice d : list) {
                        listener.onLog("P2P 设备: " + d.deviceName + " " + d.deviceAddress
                                + " 状态=" + statusText(d.status));
                    }
                }
            });
        } catch (SecurityException e) {
            listener.onLog("没有权限读取 P2P 设备: " + e.getMessage());
        }
    }

    public List<WifiP2pDevice> peers() {
        return peers;
    }

    /** 连接指定的 P2P 设备；仪表是 GO，本机做 client。 */
    public void connect(WifiP2pDevice device) {
        if (!start()) {
            return;
        }
        if (!hasPermissions(context)) {
            listener.onLog("没有 Wi-Fi 权限，无法连接 P2P");
            return;
        }
        WifiP2pConfig config = new WifiP2pConfig();
        config.deviceAddress = device.deviceAddress;
        try {
            config.wps.setup = WpsInfo.PBC;
        } catch (Throwable ignored) {
            // 某些 ROM 没有这个类，保持默认。
        }
        // 0 = 最不愿意做 GO，让仪表当组主。
        config.groupOwnerIntent = 0;
        listener.onLog("正在连接 P2P: " + device.deviceName + " " + device.deviceAddress);
        try {
            manager.connect(channel, config, new WifiP2pManager.ActionListener() {
                @Override
                public void onSuccess() {
                    listener.onLog("P2P 连接请求已接受，等待协商…");
                }

                @Override
                public void onFailure(int reason) {
                    listener.onLog("P2P 连接失败: " + reasonText(reason));
                }
            });
        } catch (SecurityException e) {
            listener.onLog("P2P 连接被拒绝: " + e.getMessage());
        }
    }

    /** 优先连仪表缓存的 P2P MAC，否则连扫描到的第一个设备。 */
    public boolean connectDashOrFirst() {
        if (connected) {
            listener.onLog("P2P 已连接，组主 " + groupOwnerIp);
            return true;
        }
        for (WifiP2pDevice d : peers) {
            if (isDashPeer(d)) {
                connect(d);
                return true;
            }
        }
        if (peers.size() == 1) {
            connect(peers.get(0));
            return true;
        }
        if (peers.isEmpty()) {
            listener.onLog("还没扫到 P2P 设备，先点「扫描仪表 P2P」");
            return false;
        }
        listener.onLog("扫到 " + peers.size() + " 个 P2P 设备，但都不匹配仪表 MAC；请先单独连接");
        return false;
    }

    private void requestInfo() {
        if (manager == null || channel == null) {
            return;
        }
        try {
            manager.requestConnectionInfo(channel, new WifiP2pManager.ConnectionInfoListener() {
                @Override
                public void onConnectionInfoAvailable(WifiP2pInfo info) {
                    if (info != null && info.groupFormed) {
                        String ip = info.groupOwnerAddress == null
                                ? null : info.groupOwnerAddress.getHostAddress();
                        connected = true;
                        groupOwnerIp = ip;
                        listener.onLog("P2P 已连接，组主 IP " + ip + (info.isGroupOwner ? "（本机是 GO）" : ""));
                        listener.onP2pState(true, ip);
                    } else {
                        boolean was = connected;
                        connected = false;
                        groupOwnerIp = null;
                        if (was) {
                            listener.onLog("P2P 连接已断开");
                        }
                        listener.onP2pState(false, null);
                    }
                }
            });
        } catch (SecurityException e) {
            listener.onLog("没有权限读取 P2P 连接信息: " + e.getMessage());
        }
    }

    /**
     * P2P 不可用时的备用链路：用系统 API 加入仪表自己的 Wi-Fi（SSID + 密码）。
     * 仪表热点存在时同样能拿到 192.168.1.1，UDP 走 Wi-Fi 而不是移动数据。
     */
    public boolean requestWifi(String ssid, String password) {
        if (ssid == null || ssid.trim().isEmpty() || password == null || password.length() < 8) {
            listener.onLog("未配置仪表 Wi-Fi（SSID/密码），跳过 Wi-Fi 兜底");
            return false;
        }
        ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) {
            return false;
        }
        releaseWifi(cm);
        listener.onLog("尝试直接连接仪表 Wi-Fi: " + ssid);
        WifiNetworkSpecifier specifier = new WifiNetworkSpecifier.Builder()
                .setSsid(ssid.trim())
                .setWpa2Passphrase(password)
                .build();
        NetworkRequest request = new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(specifier)
                .build();
        wifiCallback = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network network) {
                wifiNetwork = network;
                connected = true;
                groupOwnerIp = "192.168.1.1";
                listener.onLog("已连接仪表 Wi-Fi: " + ssid + "，仪表 IP " + groupOwnerIp);
                listener.onP2pState(true, groupOwnerIp);
            }

            @Override
            public void onLost(Network network) {
                if (network != null && network.equals(wifiNetwork)) {
                    wifiNetwork = null;
                    connected = false;
                    groupOwnerIp = null;
                    listener.onLog("仪表 Wi-Fi 已断开");
                    listener.onP2pState(false, null);
                }
            }

            @Override
            public void onUnavailable() {
                listener.onLog("找不到仪表 Wi-Fi: " + ssid + "（确认仪表已进入投屏页/热点已开）");
            }
        };
        try {
            cm.requestNetwork(request, wifiCallback, 20_000);
            return true;
        } catch (Exception e) {
            listener.onLog("请求仪表 Wi-Fi 失败: " + e.getMessage());
            wifiCallback = null;
            return false;
        }
    }

    private void releaseWifi(ConnectivityManager cm) {
        if (wifiCallback != null) {
            try {
                cm.unregisterNetworkCallback(wifiCallback);
            } catch (Exception ignored) {
            }
            wifiCallback = null;
        }
        wifiNetwork = null;
    }

    public boolean isConnected() {
        return connected;
    }

    public String groupOwnerIp() {
        return groupOwnerIp;
    }

    /** 断开并移除当前 P2P 组（会顺带让仪表退出投屏页）。 */
    public void disconnect() {
        ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm != null) {
            releaseWifi(cm);
        }
        if (manager == null || channel == null) {
            return;
        }
        try {
            manager.removeGroup(channel, new WifiP2pManager.ActionListener() {
                @Override
                public void onSuccess() {
                    listener.onLog("P2P 组已移除");
                }

                @Override
                public void onFailure(int reason) {
                    listener.onLog("移除 P2P 组失败: " + reasonText(reason));
                }
            });
        } catch (SecurityException e) {
            listener.onLog("移除 P2P 组被拒绝: " + e.getMessage());
        }
    }

    private static String reasonText(int reason) {
        switch (reason) {
            case WifiP2pManager.P2P_UNSUPPORTED:
                return "本机不支持 P2P";
            case WifiP2pManager.BUSY:
                return "P2P 忙";
            case WifiP2pManager.ERROR:
                return "内部错误";
            default:
                return "reason=" + reason;
        }
    }

    private static String statusText(int status) {
        switch (status) {
            case WifiP2pDevice.CONNECTED:
                return "已连接";
            case WifiP2pDevice.INVITED:
                return "已邀请";
            case WifiP2pDevice.FAILED:
                return "失败";
            case WifiP2pDevice.AVAILABLE:
                return "可用";
            case WifiP2pDevice.UNAVAILABLE:
                return "不可用";
            default:
                return String.valueOf(status);
        }
    }

    @Override
    public void close() {
        ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm != null) {
            releaseWifi(cm);
        }
        if (receiver != null) {
            try {
                context.unregisterReceiver(receiver);
            } catch (Exception ignored) {
                // 已经注销过
            }
            receiver = null;
        }
        channel = null;
        manager = null;
        connected = false;
        groupOwnerIp = null;
    }
}
