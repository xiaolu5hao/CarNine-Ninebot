package com.github.carnine;

import android.Manifest;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;

import com.github.carnine.ble.NbBleClient;
import com.github.carnine.diag.LogBook;
import com.github.carnine.net.CastWifi;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

/**
 * 手动连接页：排错用。可单独验证 BLE 握手、导航、P2P、UDP 投屏，不经过官方 App。
 *
 * <p>用途：验证「BLE 0x71/00/01 能让仪表进入投屏页」，以及随后 UDP 视频能否直接显示。
 */
public final class BleTestActivity extends AppCompatActivity {

    private static final int REQ_BLE = 10;
    private static final String IP = "192.168.1.1";

    private TextView status;
    private TextView logView;
    private TextView wifiStatus;
    private EditText macInput;
    private EditText serialInput;
    private EditText secretInput;
    private EditText wifiSsidInput;
    private EditText wifiPasswordInput;
    private Button connectButton;
    private Button disconnectButton;
    private Button navOnButton;
    private Button navOffButton;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ArrayDeque<String> lines = new ArrayDeque<>();
    private NbBleClient client;
    private CastWifi castWifi;
    private boolean pendingConnect;
    private boolean pendingAuto;
    private boolean pendingCastAfterP2p;
    private String groupOwnerIp;

    private final NbBleClient.Listener listener = new NbBleClient.Listener() {
        @Override
        public void onLog(String line) {
            ui.post(() -> append(line));
        }

        @Override
        public void onState(String state) {
            ui.post(() -> {
                status.setText(state);
                boolean ready = client != null && client.isReady();
                connectButton.setEnabled(!ready);
                disconnectButton.setEnabled(true);
                navOnButton.setEnabled(ready);
                navOffButton.setEnabled(ready);
            });
        }

        @Override
        public void onReady() {
            ui.post(() -> {
                if (pendingAuto) {
                    autoCast();
                }
            });
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_ble_test);

        status = findViewById(R.id.bleStatus);
        logView = findViewById(R.id.bleLog);
        wifiStatus = findViewById(R.id.bleWifiStatus);
        macInput = findViewById(R.id.bleMac);
        serialInput = findViewById(R.id.bleSerial);
        secretInput = findViewById(R.id.bleSecret);
        wifiSsidInput = findViewById(R.id.bleWifiSsid);
        wifiPasswordInput = findViewById(R.id.bleWifiPassword);
        connectButton = findViewById(R.id.bleConnect);
        disconnectButton = findViewById(R.id.bleDisconnect);
        navOnButton = findViewById(R.id.bleNavOn);
        navOffButton = findViewById(R.id.bleNavOff);

        SharedPreferences sp = getSharedPreferences("carnine", MODE_PRIVATE);
        macInput.setText(sp.getString("ble_mac", ""));
        serialInput.setText(sp.getString("ble_serial", ""));
        secretInput.setText(sp.getString("ble_secret", ""));
        wifiSsidInput.setText(sp.getString("dash_wifi_ssid", ""));
        wifiPasswordInput.setText(sp.getString("dash_wifi_password", ""));
        disconnectButton.setEnabled(false);

        castWifi = new CastWifi(this, new CastWifi.Listener() {
            @Override
            public void onLog(String line) {
                append(line);
            }

            @Override
            public void onP2pState(boolean connected, String ip) {
                ui.post(() -> {
                    groupOwnerIp = ip;
                    refreshWifiStatus();
                    if (connected && pendingCastAfterP2p) {
                        pendingCastAfterP2p = false;
                        append("P2P 已连上，1 秒后启动 UDP 投屏（目标 " + ip + "）");
                        ui.postDelayed(BleTestActivity.this::startCast, 1000);
                    }
                });
            }
        });
        castWifi.start();
        refreshWifiStatus();

        connectButton.setOnClickListener(v -> connect());
        disconnectButton.setOnClickListener(v -> disconnect());
        navOnButton.setOnClickListener(v -> {
            if (client != null) {
                client.startNav();
                append("已请求导航开始；若仪表没有反应，看下面有没有 AUTH 成功/写失败");
            }
        });
        navOffButton.setOnClickListener(v -> {
            if (client != null) {
                client.stopNav();
            }
        });
        findViewById(R.id.bleCast).setOnClickListener(v -> startCast());
        findViewById(R.id.bleStopCast).setOnClickListener(v -> stopCast());
        findViewById(R.id.bleAuto).setOnClickListener(v -> autoCast());
        findViewById(R.id.bleWifiScan).setOnClickListener(v -> {
            castWifi.discover();
            ui.postDelayed(this::refreshWifiStatus, 2500);
        });
        findViewById(R.id.bleWifiConnect).setOnClickListener(v -> {
            if (!castWifi.connectDashOrFirst()) {
                castWifi.discover();
            }
            ui.postDelayed(this::refreshWifiStatus, 3000);
        });
        findViewById(R.id.bleWifiSettings).setOnClickListener(v -> {
            try {
                startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS));
            } catch (Exception e) {
                append("打开 Wi-Fi 设置失败: " + e.getMessage());
            }
        });

        append("手动连接页就绪。确认九号出行 App 已被强停/划掉，再点「连接并握手」。");
        ensurePermissions();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshWifiStatus();
    }

    private void refreshWifiStatus() {
        String wifi = com.github.carnine.ninebot.UdpLink.wifiSummary(this);
        String p2p = castWifi != null && castWifi.isConnected()
                ? "P2P 已连接 " + castWifi.groupOwnerIp() : "P2P 未连接";
        wifiStatus.setText("Wi-Fi：" + wifi + " · " + p2p);
    }

    @Override
    protected void onDestroy() {
        if (client != null) {
            client.close();
            client = null;
        }
        if (castWifi != null) {
            castWifi.close();
            castWifi = null;
        }
        super.onDestroy();
    }

    /* ------------------------------------------------------------------ */

    private void connect() {
        if (!ensurePermissions()) {
            pendingConnect = true;
            return;
        }
        String mac = macInput.getText().toString().trim();
        String serial = serialInput.getText().toString().trim();
        String secret = secretInput.getText().toString().trim();
        if (mac.isEmpty() || serial.isEmpty() || secret.isEmpty()) {
            append("请先填写 MAC、序列号、blue_secret（见 README 8.1.1「配置自己的车」）");
            return;
        }
        if (!mac.matches("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}")) {
            append("蓝牙地址格式不对: " + mac);
            return;
        }
        if (secret.length() < 8) {
            append("blue_secret 太短，应为 16 个字符");
            return;
        }
        String wifiSsid = wifiSsidInput.getText().toString().trim();
        String wifiPwd = wifiPasswordInput.getText().toString().trim();
        SharedPreferences.Editor editor = getSharedPreferences("carnine", MODE_PRIVATE).edit()
                .putString("ble_mac", mac)
                .putString("ble_serial", serial)
                .putString("ble_secret", secret);
        if (!wifiSsid.isEmpty()) {
            editor.putString("dash_wifi_ssid", wifiSsid);
        }
        if (!wifiPwd.isEmpty()) {
            editor.putString("dash_wifi_password", wifiPwd);
        }
        editor.apply();
        if (client != null) {
            client.close();
        }
        client = new NbBleClient(this, mac, serial, secret, listener);
        connectButton.setEnabled(false);
        disconnectButton.setEnabled(true);
        append("开始连接（close 官方 App 后仪表才会接受我们）");
        client.connect();
    }

    private void disconnect() {
        if (client != null) {
            client.close();
            client = null;
        }
        connectButton.setEnabled(true);
        disconnectButton.setEnabled(false);
        navOnButton.setEnabled(false);
        navOffButton.setEnabled(false);
        status.setText(R.string.ble_idle);
    }

    private void startCast() {
        String ip = groupOwnerIp != null ? groupOwnerIp : IP;
        append("启动 UDP 投屏（引擎会拉起 Car+），目标 " + ip + "…");
        Intent i = new Intent(this, CarNineService.class)
                .setAction(CarNineService.ACTION_START)
                .putExtra(CarNineService.EXTRA_IP, ip)
                .putExtra(CarNineService.EXTRA_FPS, 20);
        if (Build.VERSION.SDK_INT >= 26) {
            startForegroundService(i);
        } else {
            startService(i);
        }
    }

    /** 一键：BLE 握手（若未连接）→ 开始导航 → 连 P2P → 启动 UDP 投屏。 */
    private void autoCast() {
        if (client == null || !client.isReady()) {
            pendingAuto = true;
            append("一键流程：等待 BLE 握手完成，随后自动开始导航并投屏…");
            connect();
            return;
        }
        pendingAuto = false;
        client.startNav();
        append("一键流程：导航已开始，等待仪表 Wi-Fi Direct…");
        if (castWifi != null && castWifi.isConnected()) {
            append("P2P 已连接，1.5 秒后启动 UDP 投屏…");
            ui.postDelayed(this::startCast, 1500);
            return;
        }
        pendingCastAfterP2p = true;
        if (castWifi != null) {
            castWifi.discover();
        }
        append("正在扫描仪表 P2P（10 秒内没连上会先按 192.168.1.1 直接投屏试一次）…");
        ui.postDelayed(() -> {
            if (pendingCastAfterP2p) {
                pendingCastAfterP2p = false;
                append("P2P 未连上，先按默认 IP 启动 UDP 投屏（若仪表毫无反应，说明必须连 P2P）");
                startCast();
            }
        }, 10000);
    }

    private void stopCast() {
        append("停止 UDP 投屏");
        Intent i = new Intent(this, CarNineService.class).setAction(CarNineService.ACTION_STOP);
        startService(i);
    }

    /* ------------------------------------------------------------------ */

    private boolean ensurePermissions() {
        String[] want;
        if (Build.VERSION.SDK_INT >= 33) {
            want = new String[]{Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.NEARBY_WIFI_DEVICES};
        } else if (Build.VERSION.SDK_INT >= 31) {
            want = new String[]{Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.ACCESS_FINE_LOCATION};
        } else {
            want = new String[]{Manifest.permission.ACCESS_FINE_LOCATION};
        }
        boolean missing = false;
        for (String p : want) {
            if (ActivityCompat.checkSelfPermission(this, p) != PackageManager.PERMISSION_GRANTED) {
                missing = true;
            }
        }
        if (missing) {
            ActivityCompat.requestPermissions(this, want, REQ_BLE);
            return false;
        }
        return true;
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions,
                                           @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_BLE) {
            return;
        }
        boolean ok = grantResults.length > 0;
        for (int r : grantResults) {
            if (r != PackageManager.PERMISSION_GRANTED) {
                ok = false;
            }
        }
        append("BLE 权限: " + (ok ? "已授予" : "被拒绝，无法连接仪表"));
        if (ok && pendingConnect) {
            pendingConnect = false;
            connect();
        }
    }

    /* ------------------------------------------------------------------ */

    private void append(String line) {
        String ts = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(new Date());
        String text = ts + "  " + line;
        lines.addLast(text);
        while (lines.size() > 800) {
            lines.removeFirst();
        }
        StringBuilder sb = new StringBuilder();
        for (String s : lines) {
            sb.append(s).append('\n');
        }
        logView.setText(sb.toString());
        LogBook.get().add("BLE " + line);
    }
}
