# 04 · 投屏通道取证报告与 BLE 方案（v0.3.1）

> 说明：本文取证用的原始抓包、APK 与 App 数据未随仓库发布；文中的车辆序列号、MAC、`blue_secret`、SSID/密码等均已替换为示例值。


> 结论先行：**你抓的这份 `bluetooth_20261122_212035_15489.log` 里，车子的蓝牙链路在投屏时段是空转的。**
> 它既不能证明「投屏走蓝牙」，也不能证伪；真正的答案在 **btsnoop（HCI 原始包）** 里，或者根本没有蓝牙载荷——官方 App 的「蓝牙导航」和「全屏投屏」是**两条不同的链路**。
> 本文给出全部证据、官方 App 的真实类结构、已逆出的导航命令格式，以及下一步需要你配合做的三件事。

---

## 1. 取证时间线（21:20:35 → 21:38:50）

| 时刻 | 事件 | 说明 |
|---|---|---|
| 21:20:35.0 | 蓝牙协议栈启动（pid 15489） | 本次抓包的进程 |
| 21:20:35.904 | 车子 `AA:BB:CC:11:22:33` 建立经典 ACL，handle 0x0001 | 手机先做 peripheral |
| 21:20:36.16 | `bta_hh_co` 打开 HID（`bt_hh_0f:13`） | 手机是 **HID Host**，车子是可穿戴类 HID 设备 |
| 21:20:36–21:21:02 | HFP/RFCOMM：`bta_ag`、`scn:2`、`dlci:4`、`PORT_WriteData` 38 次（≤132B） | 电话音频通道，**不是投屏** |
| 21:23:39.579 | HID 关闭 | — |
| 21:28:27.297 | 车子重连，ACL handle 0x0004（`role:peripheral`） | 投屏开始前后 |
| 21:28:28.139 | HID 再次打开 | — |
| 21:30:00 / 21:31:24 / 21:37:19 / 21:38:20 | 系统上下文 `active_acl_num 0 sniff_acl_num 1` | **车子链路处于 sniff 空闲**，没有承载数据 |
| 21:30–21:33 | BQR 统计 `mTxTotalPackets: 0`、`mRetransmissionCount 343`、RSSI -98、DM1 | 同一时段 BQR 对象其实是 OPPO Band 2（9f:c4），不是车子 |
| 21:38:50 | 日志结束 | — |

其他关键事实：

- 全日志**只有 3 次 ACL 建立**：`9f:c4`（LE，OPPO Band 2）、车子 handle 0x0001、车子 handle 0x0004。
- **对车子没有任何 BLE / GATT 连接**，也没有 SDP 查询、没有 SPP、没有 PAN/BNEP、没有 A2DP。
- 全日志 `uhid_read_outbound_event` 只有 4 条（UHID_START/OPEN），**没有一条 UHID_OUTPUT**——手机没往车子发过 HID 报文。
- 这份文件是 **Android 蓝牙栈的文本日志**，只记录状态机与计数器，**不打 L2CAP/ATT payload 的十六进制**。所以「没看到大流量」= 文本日志层面看不到，不等于链路上没有。

**结论：文本日志无法判定投屏通道。** 需要 btsnoop。

---

## 2. 官方 App 的真实结构：两条链路，不是一条

从 APK（`cn.ninebot.ninebot` 6.10.13）的字符串池与 NinebotEnhance 的 hook 源码可以确认：

```
巡航页
 ├─ DeviceScreenCastManager            cn.ninebot.mapcapture
 │   ├─ DeviceScreenCastRequest.createNavigationScreenCast
 │   ├─ NinebotNaviView → ViewToBitmapTimer → BitmapToH264Encoder
 │   └─ FrameSender                   cn.ninebot.library.screencast
 │        ├─ NBBluetoothRtpSender  → NBBleSender → NormalSendQueue      （BLE）
 │        └─ RtpSender             → jlibrtp.RTPSession                （UDP / Wi-Fi）
 └─ DynamicDevice（BLE，NbBluetoothClient 连接）
      ├─ sendCommand("setNaviDistance"/"setNaviRoad"/"setNaviInfo"/…)
      └─ sendCommand("setDashNaviTheme")
```

- `DeviceScreenCastManager` 里同时存在 `connectWifi$1` / `reconnectWifi$1`，以及 `com/ninebot/library/wifip2p/WifiP2PClient`（`connect`/`discoverPeers`/`WifiP2pManager`）。
- 资源键里还有 `/device/set_tft_wifi`、`tft_wifi_setting`、`navi_wifi_connect`、`wifiSender`、`try_reconnect_wifi`。
- 也就是说：**视频投屏（TFT 全屏地图）走 Wi-Fi（P2P 或车机热点）；非 TFT 仪表走 BLE 的「箭头+路名+距离」文本导航。**
- 官方文档口径（NinebotEnhance《投屏逆向分析》§16）：20 fps / 50 ms 是**为 BLE 带宽折中**的帧率；全屏地图必须额外开 Wi-Fi。

这解释了你的现象：**仪表上能看到导航，但 BT 文本日志里车子链路空转**——如果仪表是 TFT，视频走 Wi-Fi；如果仪表是箭头屏，那 BLE 连接应当出现，而本次抓包里没有。两种可能都要用 btsnoop 定论。

---

## 3. 已逆出的 BLE 导航命令（DynamicDevice，小端）

来源：NinebotEnhance 反编译源码的 `NaviSender.java:191-268`、
`core/NaviTestData.java`。

| 命令 | payload | 长度 |
|---|---|---|
| `setNaviDistance` | `u32` 剩余米数 | 4 |
| `setNaviInfo` | `u32` 剩余米、`u32` 剩余秒、`u16` maneuver 图标、`u32` 本段剩余米、`u16` 红绿灯/车道、`u16` GPS 等级 | 18 |
| `setNaviDriveInfo` | `u32` 已行驶米、`u32` 已用秒 | 8 |
| `setNaviRoad` / `setNaviRoadNext` | UTF-8 路名 + `00` | 变长 |
| `setDashNaviTheme` | `{01 00 (dark?01:00) 00}` | 4 |

调用方式（反射）：`DynamicDevice.sendCommand(String name, byte[] payload, boolean, Integer, Function1)`。
传输层：`cn.ninebot.library.nbbluetooth.NbBluetoothClient`（BLE）。

**payload 已经全部知道，缺的只是「线格式」：命令名怎么编码进帧、帧怎么加密。**

---

## 4. AA55 帧层（九号私有 BLE 协议）

APK 原生库 `libnbenc_ffi.so`（1,267,488B，已解压到 `work/apk/libs/`）导出：

```
_Z20is_frame_header_AA55PKh              bool is_frame_header_AA55(const uint8_t*)
_Z14nb_crypto_initP14crypto_param_tPh    nb_crypto_init(crypto_param_t*, uint8_t*)
_Z10nb_encryptP14crypto_param_tPhtS1_    nb_encrypt(param, uint8_t*, uint16_t, uint8_t*)
_Z10nb_decryptP14crypto_param_tPhtS1_Pt  nb_decrypt(param, uint8_t*, uint16_t, uint8_t*, uint16_t*)
```

库内符号：`AES_ECB_encrypt`、`Encryption::rc4_init`、`Encryption::rc4`、`MD5::encode`。
Java 侧类名：`cn.ninebot.library.nbbluetooth.protocol.BleProtocolAA55`（Kotlin，`BleProtocolAA55.kt`），
另有旧版 `BleProtocol2.java`、`AA55Parser`、`BleSDKClient`；格式化串 `aa55%02x%02x`；
密钥资源键 `nb_encrypt_key`（与 `nb_continue_navi` 同段，属于 `values/strings` 混淆表）。

**静态逆向的边界**：`libnbenc_ffi.so` 的代码段被易盾加固（文件里只有加密数据与导出符号表，
没有一条正常的 AArch64 函数序言；在符号地址处反汇编得到的是随机字节），所以不能靠静态反汇编
读出帧格式/密钥派生，必须在运行时（btsnoop 抓真实写包，或 root+Frida dump 解密后的 .so）拿。

当前缺口：

1. **会话密钥怎么来**（`nb_crypto_init` 的入参从哪来：配对时协商？固定 key + 车型 seed？）；
2. `AA55` 帧头字段布局（长度/序号/命令 id/CRC）；
3. 命令名 → 命令 id 的映射表（在 `BleProtocolAA55` 的 `when` 分支里）。

这三点都只能从 **btsnoop 里抓到的真实握手/写包** + 反编译的 `BleProtocolAA55` 代码得到。

---

## 5. 为什么这次抓包不够（以及怎么办）

`bluetooth_*.log` 是协议栈文本日志；HCI 层 payload 只进 btsnoop：

```
/data/misc/bluetooth/logs/bthci/CsLog_2026_1122_212035/BT_HCI_2026_1122_212035.cfa.curf
/data/misc/bluetooth/cached_hci/btsnoop_hci_20261122_212035.cfa
```

- `max_log_size_per_file_(20)M`、`max_total_logs_size_(200)M`，18 分钟肯定没超。
- `.curf` 是「正在写」的文件，停止蓝牙或重启后会变成 `.cfa`。

### 需要你做的三件事（按优先级）

1. **拿到 btsnoop**（最关键）
   - 手机「开发者选项 → 蓝牙 HCI 信息收集日志」保持开启；
   - 复现一次：打开九号 App → 投屏导航 → 等 30 秒 → 主动退出；
   - 然后「开发者选项 → 生成错误报告（完整）」；或连电脑 `adb bugreport`；
   - 报告 zip 里找 `bluetooth/logs/bthci/**/BT_HCI_*.cfa`（或 `btsnoop_hci.log`）。

2. **拍一张仪表盘正在导航的照片 + 车型**（例如 F2z / Mz / E300P…）
   - 有全屏地图 = TFT + Wi-Fi 链路；只有箭头/路名 = BLE 文本链路。这决定我们实现哪一条。

3. **装新版 CarNine（v0.3.1）点一次「BLE 探测」**
   - 车开机、手机靠近，点按钮 → 12 秒扫描 → 自动连最强候选；
   - 日志会列出车子的全部 GATT 服务/特征/通知原文；
   - 若连 FFE0 都没有，就说明这台车根本不开 BLE 导航，只能走 Wi-Fi。

---

## 6. 拿到 btsnoop 之后：一条命令解码

```bat
python 仓库根目录\work\tools\btsnoop_decode.py BT_HCI_2026_1122_212035.cfa
```

输出 `<file>.decoded.txt`，包含：

- ACL 建立/断开（handle ↔ MAC，自动过滤 `AA:BB:CC:11:22:33`）；
- L2CAP：ATT / SMP / 信令 / RFCOMM；
- **ATT 写、写命令、通知、指示**：handle、UUID、值 hex + ASCII；
- GATT 服务发现结果（handle → UUID）；
- 按「MAC + 特征」统计：次数、字节数、谁在发。

参考 `--mac AA:BB:CC:11:22:33` 只看车子；`--max-value 96` 多打点 payload。

拿到解码结果后重点看：

1. 服务发现阶段：车子的 service/characteristic UUID 列表（是不是 FFE0/FFE1，还是 128 位自定义）；
2. 第一个写包：`AA 55` 开头？长度字段？是否有明文命令名（`setNaviInfo`）？
3. 握手/配对序列：`SMP` 之后第一批写包就是密钥交换；
4. 节奏：BLE 导航是 1 Hz 文本（几百字节/秒）还是 20 fps 视频（几十 KB/s）——**这直接决定「蓝牙投屏」是文本还是视频**。

---

## 7. 本项目已做的改动（v0.3.1）

| 文件 | 内容 |
|---|---|
| `app/src/main/java/com/github/carnine/ble/BleProbe.java` | 新增 BLE 探针：扫描（不过滤，记录名字/RSSI/服务 UUID/厂商数据）→ 自动挑 FFE0 或名字像九号的候选 → 连接 → 枚举服务/特征/描述符 → 订阅所有 notify/indicate → 读所有可读特征 → MTU 247；全部写进 CarNine 日志 |
| `MainActivity.java` | 新增「BLE 探测」按钮、BLUETOOTH_SCAN/CONNECT 运行时权限、结果回写日志 |
| `AndroidManifest.xml` | 增加 `BLUETOOTH_SCAN`（neverForLocation）、`BLUETOOTH_CONNECT`、`ACCESS_FINE_LOCATION(maxSdk 30)`、`uses-feature bluetooth_le` |
| `work/tools/btsnoop_decode.py` | 新增 btsnoop/.cfa 解码器（纯标准库），支持 ATT/SMP/L2CAP-SIG、自动在容器里找 btsnoop 头、按 MAC 过滤、输出 stats |

构建：

```bat
仓库根目录\build.cmd :app:assembleDebug
```

APK：`仓库根目录\app\build\outputs\apk\debug\app-debug.apk`

---

## 8. 后续代码路线（等数据到位）

1. **BleLink**：`NbBluetoothClient` 等价物（FFE0/FFE1 或 128 位服务），连接/重连/MTU/写队列（参考 `LampController.java` 的 2.5s 超时与退避）。
2. **Aa55Frame**：`AA55 | ver | cmd | seq | len | payload | crc`，按 btsnoop 实测字段填；`nb_encrypt` 用 JNI 或纯 Java 重写（RC4/AES-ECB + MD5 派生）。
3. **NaviCommands**：把第 3 节的 6 条命令 + 图标枚举接到 CarLife 的导航数据源（CarLife 的 `NAVI_INFO` 已有剩余距离/剩余时间/图标，可直接映射）。
4. **通道选择**：启动时先试 BLE（GATT 探测 + 一条 `setDashNaviTheme` 心跳），失败再退回 Wi-Fi UDP 5012 直通。保留现有 v0.2 直通模式不动。

在拿到 btsnoop 前，不建议猜 AA55 密钥——猜错会写坏车子状态。当前的 BLE 探针是**只读观测**：只连接、枚举、订阅、读；不写任何特征。
