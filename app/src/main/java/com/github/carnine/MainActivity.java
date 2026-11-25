package com.github.carnine;

import android.Manifest;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.text.TextUtils;
import android.text.method.ScrollingMovementMethod;
import android.graphics.Rect;
import android.view.MotionEvent;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;

import com.github.carnine.diag.LogBook;
import com.github.carnine.ui.PreviewView;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** CarNine 主界面：教程 → 设置 → 开始/停止 → 状态、统计与日志。 */
public final class MainActivity extends AppCompatActivity {

    private static final int REQ_NOTIFICATIONS = 1;
    private static final int REQ_SAVE_LOG = 2;
    private static final int REQ_CAST_PERMISSIONS = 3;

    private EditText ipInput;
    private Spinner fpsSpinner;
    private TextView statusText;
    private TextView statsText;
    private TextView logText;
    private TextView deviceInfo;
    private ScrollView logScroll;
    private Button startButton;
    private Button stopButton;

    private PreviewView previewView;
    private View connectPage;
    private View carlifePage;
    private View aboutPage;
    private TextView tabConnect;
    private TextView tabCarlife;
    private TextView tabAbout;
    private TextView aboutVersion;
    private TextView logPreview;
    private TextView logToggle;

    private CarNineService service;
    private boolean bound;
    private boolean carlifeTab;
    private boolean logCollapsed = true;

    private static final int TAB_CONNECT = 0;
    private static final int TAB_CARLIFE = 1;
    private static final int TAB_ABOUT = 2;
    private static final String GITHUB_URL = "https://github.com/xiaolu5hao/CarNine-Ninebot";

    private final Handler ui = new Handler(Looper.getMainLooper());
    private long renderedVersion = -1;
    private AlertDialog setupDialog;
    private EditText setupMac;
    private EditText setupSerial;
    private EditText setupSecret;
    private EditText setupWifiSsid;
    private EditText setupWifiPassword;

    private final Runnable refreshLog = new Runnable() {
        @Override
        public void run() {
            renderLog();
            ui.postDelayed(this, 500);
        }
    };

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            service = ((CarNineService.LocalBinder) binder).service();
            bound = true;
            service.setEngineListener(engineListener);
            applyPreview();
            updateButtons();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            bound = false;
            service = null;
            updateButtons();
        }
    };

    private final CarNineEngine.Listener engineListener = new CarNineEngine.Listener() {
        @Override
        public void onLog(String line) {
            // 引擎已经写进 LogBook，这里只等刷新轮询渲染。
            ui.removeCallbacks(refreshLog);
            ui.post(refreshLog);
        }

        @Override
        public void onState(String state) {
            runOnUiThread(() -> {
                statusText.setText(state);
                updateButtons();
            });
        }

        @Override
        public void onStats(String stats) {
            runOnUiThread(() -> statsText.setText(stats));
        }
    };

    private final CarNineEngine.PreviewListener previewListener = bitmap ->
            runOnUiThread(() -> {
                if (previewView != null) {
                    previewView.setFrame(bitmap);
                }
            });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        installCrashLogger();
        setContentView(R.layout.activity_main);

        ipInput = findViewById(R.id.ipInput);
        fpsSpinner = findViewById(R.id.fpsSpinner);
        statusText = findViewById(R.id.statusText);
        statsText = findViewById(R.id.statsText);
        logText = findViewById(R.id.logText);
        deviceInfo = findViewById(R.id.deviceInfo);
        logScroll = (ScrollView) logText.getParent();
        startButton = findViewById(R.id.startButton);
        stopButton = findViewById(R.id.stopButton);
        previewView = findViewById(R.id.previewView);
        connectPage = findViewById(R.id.connectPage);
        carlifePage = findViewById(R.id.carlifePage);
        aboutPage = findViewById(R.id.aboutPage);
        tabConnect = findViewById(R.id.tabConnect);
        tabCarlife = findViewById(R.id.tabCarlife);
        tabAbout = findViewById(R.id.tabAbout);
        aboutVersion = findViewById(R.id.aboutVersion);
        logPreview = findViewById(R.id.logPreview);
        logToggle = findViewById(R.id.logToggle);

        logText.setMovementMethod(new ScrollingMovementMethod());

        ArrayAdapter<CharSequence> adapter = ArrayAdapter.createFromResource(this,
                R.array.fps_entries, android.R.layout.simple_spinner_item);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        fpsSpinner.setAdapter(adapter);

        startButton.setOnClickListener(v -> start());
        stopButton.setOnClickListener(v -> stop());
        findViewById(R.id.copyLogButton).setOnClickListener(v -> copyLog());
        findViewById(R.id.exportLogButton).setOnClickListener(v -> exportLog());
        findViewById(R.id.bleTestButton).setOnClickListener(v ->
                startActivity(new Intent(this, BleTestActivity.class)));
        tabConnect.setOnClickListener(v -> showTab(TAB_CONNECT));
        tabCarlife.setOnClickListener(v -> showTab(TAB_CARLIFE));
        tabAbout.setOnClickListener(v -> showTab(TAB_ABOUT));
        findViewById(R.id.logHeader).setOnClickListener(v -> setLogCollapsed(!logCollapsed));
        logPreview.setOnClickListener(v -> setLogCollapsed(false));
        findViewById(R.id.aboutGithub).setOnClickListener(v -> openGithub());
        aboutVersion.setText(getString(R.string.about_version, appVersion()));
        previewView.setOnTouchListener(this::onPreviewTouch);
        setLogCollapsed(true);
        showTab(TAB_CONNECT);

        showDeviceInfo();
        boolean disclaimerShown = maybeAskDisclaimer();
        if (!disclaimerShown && !vehicleConfigComplete()) {
            showVehicleSetup();
        }
        requestNotificationPermission();

        Intent bind = new Intent(this, CarNineService.class);
        bindService(bind, connection, Context.BIND_AUTO_CREATE);
        updateButtons();
        ui.post(refreshLog);
    }

    @Override
    protected void onResume() {
        super.onResume();
        applyPreview();
        updateButtons();
        // 用户可能刚在「手动连接」页填完并保存：信息齐了就收起强制填写框。
        if (setupDialog != null && setupDialog.isShowing() && vehicleConfigComplete()) {
            setupDialog.dismiss();
            setupDialog = null;
        }
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacks(refreshLog);
        if (setupDialog != null) {
            setupDialog.dismiss();
            setupDialog = null;
        }
        if (bound) {
            unbindService(connection);
            bound = false;
        }
        super.onDestroy();
    }

    /* ------------------------------------------------------------------ */

    private void showTab(int tab) {
        carlifeTab = tab == TAB_CARLIFE;
        connectPage.setVisibility(tab == TAB_CONNECT ? View.VISIBLE : View.GONE);
        carlifePage.setVisibility(carlifeTab ? View.VISIBLE : View.GONE);
        aboutPage.setVisibility(tab == TAB_ABOUT ? View.VISIBLE : View.GONE);
        tabConnect.setSelected(tab == TAB_CONNECT);
        tabCarlife.setSelected(carlifeTab);
        tabAbout.setSelected(tab == TAB_ABOUT);
        // 选中态由 @color/tab_text 的 state_selected 控制颜色，不再用 alpha 压暗，
        // 避免在深色/浅色背景下都出现对比度不足。
        tabConnect.setAlpha(1f);
        tabCarlife.setAlpha(1f);
        tabAbout.setAlpha(1f);
        applyPreview();
    }

    /** 日志默认折叠成一行，点标题行或那一行展开/收起。 */
    private void setLogCollapsed(boolean collapsed) {
        logCollapsed = collapsed;
        logScroll.setVisibility(collapsed ? View.GONE : View.VISIBLE);
        logPreview.setVisibility(collapsed ? View.VISIBLE : View.GONE);
        logToggle.setText(collapsed ? "▸" : "▾");
        if (!collapsed) {
            logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
        }
    }

    private void openGithub() {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(GITHUB_URL)));
        } catch (Exception e) {
            toast("没有可用的浏览器: " + e.getMessage());
        }
    }

    /**
     * 切换预览的接收端。注意：解码器本身在引擎里常驻（一直吃完整码流），
     * 这里只决定把解码出的位图交给谁，避免切页回来时解码器缺 SPS/PPS/IDR。
     */
    private void applyPreview() {
        CarNineService s = service;
        CarNineEngine e = s == null ? null : s.engine();
        if (e != null) {
            e.setPreviewListener(carlifeTab ? previewListener : null);
            int w = e.negotiatedW();
            int h = e.negotiatedH();
            if (w > 0 && h > 0) {
                previewView.setAspect(w, h);
            }
        }
    }

    /** 小窗触摸 → CarLife 画布坐标；坐标以手机 65544 返回的实际画布为准。 */
    private boolean onPreviewTouch(View v, MotionEvent event) {
        CarNineService s = service;
        CarNineEngine e = s == null ? null : s.engine();
        if (e == null || !e.videoStarted()) {
            return false;
        }
        int cw = e.negotiatedW();
        int ch = e.negotiatedH();
        if (cw <= 0 || ch <= 0) {
            return false;
        }
        Rect r = previewView.drawnRect();
        float x = event.getX();
        float y = event.getY();
        if (x < r.left || x > r.right || y < r.top || y > r.bottom) {
            return false;
        }
        int cx = Math.round((x - r.left) * cw / (float) Math.max(1, r.width()));
        int cy = Math.round((y - r.top) * ch / (float) Math.max(1, r.height()));
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_CANCEL) {
            action = MotionEvent.ACTION_UP;
        }
        e.touch(action, cx, cy);
        return true;
    }

    private void start() {
        if (!vehicleConfigComplete()) {
            toast(getString(R.string.setup_required));
            showVehicleSetup();
            return;
        }
        if (!bound || service == null) {
            toast("服务还没连上，稍等再试");
            return;
        }
        // BLE 自举和 Wi-Fi Direct 都要运行时权限：缺了就会静默失败，先在这里补。
        String[] missing = missingCastPermissions();
        if (missing.length > 0) {
            ActivityCompat.requestPermissions(this, missing, REQ_CAST_PERMISSIONS);
            toast("请授予蓝牙/附近的 Wi-Fi 设备权限，然后重新点「开始投屏」");
            return;
        }
        String ip = ipInput.getText().toString().trim();
        if (!ip.matches("\\d{1,3}(\\.\\d{1,3}){3}")) {
            toast("仪表 IP 格式不对");
            return;
        }
        if (deviceInfo.getTag() == null) {
            toast("没检测到 Car+，估计握手会失败（仍可试）");
        }
        int position = fpsSpinner.getSelectedItemPosition();
        int[] values = getResources().getIntArray(R.array.fps_values);
        int fps = values[Math.max(0, Math.min(values.length - 1, position))];

        LogBook.get().clear();
        LogBook.get().addRaw("==== 启动 CarNine（" + ip + " · " + fps + "fps） ====");
        statusText.setText("启动中…");
        service.startEngine(ip, fps);
        returnToCarlifeSoon();
        updateButtons();
    }

    private void stop() {
        if (service != null) {
            service.stopAll();
        }
        statusText.setText(R.string.status_idle);
        updateButtons();
    }

    /**
     * Car+ 由引擎在启动流程最开始拉起（只拉起一次，避免中途再跳一次 Activity）。
     * 这里只负责过几秒把 CarNine 自己切回前台，并停在「CarLife 画面」页。
     *
     * <p>CarLocal 的实测证明：Car+ 并不需要一直可见，只要会话建立后它就会持续
     * 编码推流，所以可以放心把它压到后台。
     */
    private void returnToCarlifeSoon() {
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            try {
                Intent back = new Intent(this, MainActivity.class);
                back.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                startActivity(back);
                showTab(TAB_CARLIFE);
            } catch (Exception e) {
                LogBook.get().addRaw("返回 CarNine 失败: " + e.getMessage());
            }
        }, 2500);
    }

    /** 把未捕获异常写进 App 私有目录，方便我们定位闪退。 */
    private void installCrashLogger() {
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            try {
                java.io.StringWriter sw = new java.io.StringWriter();
                e.printStackTrace(new java.io.PrintWriter(sw));
                java.io.File dir = getExternalFilesDir(null);
                if (dir != null) {
                    java.io.File f = new java.io.File(dir, "crash-" + System.currentTimeMillis() + ".txt");
                    try (java.io.FileWriter w = new java.io.FileWriter(f)) {
                        w.write(sw.toString());
                    }
                }
                LogBook.get().addRaw("!!! 崩溃 !!!\n" + sw);
            } catch (Throwable ignored) {
            }
            if (prev != null) {
                prev.uncaughtException(t, e);
            } else {
                android.os.Process.killProcess(android.os.Process.myPid());
            }
        });
    }

    private void updateButtons() {
        boolean running = service != null && service.engine() != null && service.engine().isRunning();
        startButton.setEnabled(bound && !running);
        stopButton.setEnabled(running);
        if (!bound) {
            statusText.setText(R.string.status_idle);
        }
    }

    /* ------------------------------------------------------------------ */
    /* 设备/系统信息                                                        */
    /* ------------------------------------------------------------------ */

    private String carPlusVersion() {
        try {
            PackageInfo info = getPackageManager().getPackageInfo(CarNineEngine.CARPLUS_PACKAGE, 0);
            return info.versionName + " (" + info.getLongVersionCode() + ")";
        } catch (Exception e) {
            return null;
        }
    }

    private String appVersion() {
        try {
            PackageInfo info = getPackageManager().getPackageInfo(getPackageName(), 0);
            return info.versionName + " (" + info.getLongVersionCode() + ")";
        } catch (Exception e) {
            return "unknown";
        }
    }

    private void showDeviceInfo() {
        String carPlus = carPlusVersion();

        StringBuilder head = new StringBuilder();
        head.append("设备: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append("（").append(Build.DEVICE).append(", ").append(Build.PRODUCT).append("）");
        LogBook.get().header(head.toString());

        LogBook.get().header("系统: Android " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")");
        LogBook.get().header("系统版本: " + Build.DISPLAY + " · 增量 " + Build.VERSION.INCREMENTAL);
        LogBook.get().header("安全补丁: " + Build.VERSION.SECURITY_PATCH
                + " · 内核 " + System.getProperty("os.version"));
        LogBook.get().header("ABI: " + TextUtils.join(",", Build.SUPPORTED_ABIS));
        LogBook.get().header("Car+ : " + (carPlus == null ? "未安装" : carPlus));
        LogBook.get().header("CarNine: " + appVersion());
        LogBook.get().header("日志时间: " + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                .format(new Date()));

        StringBuilder sb = new StringBuilder();
        sb.append(head).append('\n');
        sb.append("Android ").append(Build.VERSION.RELEASE)
                .append(" (API ").append(Build.VERSION.SDK_INT).append(") · ")
                .append(Build.DISPLAY).append('\n');
        sb.append(carPlus == null ? getString(R.string.carplus_missing)
                : getString(R.string.carplus_found, carPlus));
        deviceInfo.setText(sb.toString());
        deviceInfo.setTag(carPlus);

        LogBook.get().add(carPlus == null
                ? "警告: 没找到 com.oplus.ocar，本机可能不是 ColorOS 13+ / Car+ 14.x"
                : "Car+ 版本 " + carPlus);
    }

    /* ------------------------------------------------------------------ */
    /* 日志：复制 / 导出                                                     */
    /* ------------------------------------------------------------------ */

    private void renderLog() {
        long v = LogBook.get().version();
        if (v == renderedVersion) {
            return;
        }
        renderedVersion = v;
        java.util.List<String> lines = LogBook.get().tail(500);
        logText.setText(TextUtils.join("\n", lines));
        logPreview.setText(lines.isEmpty()
                ? getString(R.string.log_collapsed_hint)
                : lines.get(lines.size() - 1));
        if (!logCollapsed) {
            logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
        }
    }

    private void copyLog() {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null) {
            toast("剪贴板不可用");
            return;
        }
        cm.setPrimaryClip(ClipData.newPlainText("CarNine.log", LogBook.get().text()));
        toast("日志已复制到剪贴板");
    }

    private void exportLog() {
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("text/plain");
        intent.putExtra(Intent.EXTRA_TITLE, "CarNine.log");
        try {
            startActivityForResult(intent, REQ_SAVE_LOG);
        } catch (Exception e) {
            toast("没有可用的文件选择器: " + e.getMessage());
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_SAVE_LOG || resultCode != RESULT_OK || data == null) {
            return;
        }
        Uri uri = data.getData();
        if (uri == null) {
            return;
        }
        try (OutputStream out = getContentResolver().openOutputStream(uri)) {
            if (out == null) {
                throw new IllegalStateException("无法打开输出流");
            }
            out.write(LogBook.get().text().getBytes(StandardCharsets.UTF_8));
            out.flush();
            toast("已导出 CarNine.log");
            LogBook.get().add("日志已导出: " + uri);
        } catch (Exception e) {
            toast("导出失败: " + e.getMessage());
        }
    }

    /* ------------------------------------------------------------------ */

    /** @return true 表示这次弹了免责声明（车辆信息要等它确认后再弹，避免叠窗）。 */
    private boolean maybeAskDisclaimer() {
        SharedPreferences sp = getSharedPreferences("carnine", MODE_PRIVATE);
        if (sp.getBoolean("disclaimer_ok", false)) {
            return false;
        }
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.disclaimer_title)
                .setMessage(R.string.disclaimer_body)
                .setCancelable(false)
                .setPositiveButton(R.string.disclaimer_ok, (d, w) -> {
                    sp.edit().putBoolean("disclaimer_ok", true).apply();
                    if (!vehicleConfigComplete()) {
                        showVehicleSetup();
                    }
                })
                .create();
        dialog.show();
        return true;
    }

    /* ------------------------------------------------------------------ */
    /* 首次进入：强制填写车辆 BLE 信息 + 仪表 Wi-Fi                          */
    /* ------------------------------------------------------------------ */

    private boolean vehicleConfigComplete() {
        SharedPreferences sp = getSharedPreferences("carnine", MODE_PRIVATE);
        String mac = sp.getString("ble_mac", "").trim();
        String serial = sp.getString("ble_serial", "").trim();
        String secret = sp.getString("ble_secret", "").trim();
        String ssid = sp.getString("dash_wifi_ssid", "").trim();
        String wifiPwd = sp.getString("dash_wifi_password", "").trim();
        return !mac.isEmpty() && mac.matches("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}")
                && !serial.isEmpty() && secret.length() >= 8
                && !ssid.isEmpty() && wifiPwd.length() >= 8;
    }

    private void showVehicleSetup() {
        if (setupDialog != null && setupDialog.isShowing()) {
            return;
        }
        View content = getLayoutInflater().inflate(R.layout.dialog_vehicle_setup, null);
        setupMac = content.findViewById(R.id.setupMac);
        setupSerial = content.findViewById(R.id.setupSerial);
        setupSecret = content.findViewById(R.id.setupSecret);
        setupWifiSsid = content.findViewById(R.id.setupWifiSsid);
        setupWifiPassword = content.findViewById(R.id.setupWifiPassword);
        TextView error = content.findViewById(R.id.setupError);

        SharedPreferences sp = getSharedPreferences("carnine", MODE_PRIVATE);
        setupMac.setText(sp.getString("ble_mac", ""));
        setupSerial.setText(sp.getString("ble_serial", ""));
        setupSecret.setText(sp.getString("ble_secret", ""));
        setupWifiSsid.setText(sp.getString("dash_wifi_ssid", ""));
        setupWifiPassword.setText(sp.getString("dash_wifi_password", ""));

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.setup_title)
                .setView(content)
                .setCancelable(false)
                .setPositiveButton(R.string.setup_save, null)
                .setNeutralButton(R.string.setup_manual, (d, w) ->
                        startActivity(new Intent(this, BleTestActivity.class)))
                .create();
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String mac = setupMac.getText().toString().trim();
            String serial = setupSerial.getText().toString().trim();
            String secret = setupSecret.getText().toString().trim();
            String ssid = setupWifiSsid.getText().toString().trim();
            String wifiPwd = setupWifiPassword.getText().toString().trim();
            String problem = null;
            if (!mac.matches("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}")) {
                problem = getString(R.string.setup_error_mac);
            } else if (serial.isEmpty()) {
                problem = getString(R.string.setup_error_serial);
            } else if (secret.length() < 8) {
                problem = getString(R.string.setup_error_secret);
            } else if (ssid.isEmpty()) {
                problem = getString(R.string.setup_error_ssid);
            } else if (wifiPwd.length() < 8) {
                problem = getString(R.string.setup_error_wifi_password);
            }
            if (problem != null) {
                error.setText(problem);
                error.setVisibility(View.VISIBLE);
                return;
            }
            sp.edit()
                    .putString("ble_mac", mac)
                    .putString("ble_serial", serial)
                    .putString("ble_secret", secret)
                    .putString("dash_wifi_ssid", ssid)
                    .putString("dash_wifi_password", wifiPwd)
                    .apply();
            LogBook.get().add("已保存车辆信息: " + mac + " · " + serial + " · Wi-Fi " + ssid);
            toast(getString(R.string.setup_saved));
            dialog.dismiss();
            setupDialog = null;
        }));
        dialog.show();
        setupDialog = dialog;
    }

    private void requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33) {
            ActivityCompat.requestPermissions(this,
                    new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIFICATIONS);
        }
    }

    /** 投屏需要的蓝牙 + Wi-Fi Direct 运行时权限（已授予的不重复请求）。 */
    private String[] missingCastPermissions() {
        java.util.List<String> need = new java.util.ArrayList<>();
        if (Build.VERSION.SDK_INT >= 31) {
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                    != PackageManager.PERMISSION_GRANTED) {
                need.add(Manifest.permission.BLUETOOTH_CONNECT);
            }
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN)
                    != PackageManager.PERMISSION_GRANTED) {
                need.add(Manifest.permission.BLUETOOTH_SCAN);
            }
        } else if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.ACCESS_FINE_LOCATION);
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES)
                != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.NEARBY_WIFI_DEVICES);
        }
        return need.toArray(new String[0]);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions,
                                           @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_NOTIFICATIONS) {
            LogBook.get().add("通知权限: "
                    + (grantResults.length > 0 && grantResults[0] == 0 ? "已授予" : "被拒绝（不影响投屏）"));
        } else if (requestCode == REQ_CAST_PERMISSIONS) {
            int granted = 0;
            for (int r : grantResults) {
                if (r == PackageManager.PERMISSION_GRANTED) {
                    granted++;
                }
            }
            LogBook.get().add("投屏权限: " + granted + "/" + grantResults.length + " 已授予");
        }
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }
}
