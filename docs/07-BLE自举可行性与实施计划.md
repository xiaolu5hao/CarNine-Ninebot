# 07 · BLE 自举可行性与实施计划

> 说明：本文取证用的原始抓包、APK 与 App 数据未随仓库发布；文中的车辆序列号、MAC、`blue_secret`、SSID/密码等均已替换为示例值。


> 结论先行：**可以开发，现有设备够用，而且这是目前唯一能从根本上消掉「必须等 loading.png」的路线。**
> 本文只做可行性与方案，不改代码；M1 验证通过后再进 CarNine 主流程。

---

## 0. 一句话结论

九号仪表进入「手机导航/投屏」页的开关在 **BLE 侧**，不在 UDP 视频侧。CarNine 0.6.1 在 UDP 侧做的关键帧补发、心跳沉默检测，只能让「已经进入投屏页」的仪表更快出画面，**无法让仪表进入投屏页**；所以用户仍然必须靠官方 App 制造那个时刻。

BLE 自举 = 让 CarNine 自己完成官方 App 做过的事：

```
连车(autoConnect) → MTU → 订阅 6e400004 → PRE_COMM(K0) → 解 auth16
→ K1=SHA1(blue_secret‖auth) → AUTH(SN) → 0x71 导航开始
→ 仪表切到导航/投屏页 → 这时再走 UDP 视频
```

协议本身已经全部逆完并有逐字节校验向量（`docs/06`），剩下的主要是 Android BLE 工程实现和一次真机验证。

---

## 1. 为什么 0.6.1 没有解决问题

- 用户看到的 `loading.png` 是 **CarNine 自己发的占位帧**，不是仪表或官方 App 的图；它只说明「UDP 视频已经到达仪表」，不说明仪表已经进入可投屏状态。
- 失败日志与成功日志的 CarLife 握手完全一致，唯一稳定差别是「仪表有没有回 UDP 心跳」：失败时回（仍在待机），成功时不回（已进投屏）。这说明**状态切换发生在 CarNine 之外**，由官方 App 的 BLE 会话触发。
- 0.6.1 的「心跳沉默 → 请求关键帧」只能处理「仪表已经切过去、但错过了首个 IDR」；如果仪表根本没切，等多久都不会有沉默，逻辑不会触发。实测结果与此一致。

因此继续在 UDP 侧加逻辑是**治标**；BLE 自举才是治本。

---

## 2. 现有资产盘点（这是可行的最大理由）

| 资产 | 位置 | 价值 |
|---|---|---|
| 全链路协议报告 | `docs/06-九号BLE导航协议实证报告.md` | GATT 表、K0/K1、CTR+CBC-MAC、握手时序、`0x71` 子命令、保活、**校验向量** |
| 原始 HCI 抓包 | `work/capture/btsnoop_s1.log`（727 KB，848 s） | 官方 App 真实会话；可复核服务发现、CCCD、握手、通知 |
| Python 参考客户端 | 上游 segway-ninebot-ble-cli 的 `segway_ble_client.py` / `nb_crypto.py` / `nb_protocol.py` | 已实现 PRE_COMM/AUTH/SET_PWD/保活，可直接对照移植 |
| Kotlin 协议实现 | `work/NinebotCrypto.kt` | AES/CTR/CBC-MAC 的现成写法 |
| Frida 工具链 | `work/tools/frida-server-arm64`、`nb_hook.js`、`setup_capture.sh` | 4S 上可 hook 官方 App 的 `writeCharacteristic` 做二次确认 |
| CarNine 现有网络/视频链路 | `app` | BLE 只负责「点火」，UDP/CarLife 部分不用重写 |

`docs/06 §9.1` 已给出可直接做单元测试的向量：

```
serial = 2PDEA000000000
K0 = 0a0a06afe8faa603bb5a797e37de2103
PRE_COMM 5aa5003e045b00 → 5aa5008cbd836c000062ff0000

blue_secret = <本车 16 字符，见 docs/06，实施时走设置页录入，不写死>
auth16 = 8cb85db869308509a6d8ec05489df413
K1 = 84dce61d68573c62f75994ec7486deab
AUTH 5aa50e3e045d00<sn> (counter=1) → 5aa50e3771846382bef5f42f46267b560d635886bdf42eed930002
```

只要这四个向量在 Java 里跑通，协议层就基本没有风险。

---

## 3. 设备评估

| 设备 | 能做什么 | 不能做什么 | 定位 |
|---|---|---|---|
| 小米 4S（Magisk root，Android 10） | 抓全量 HCI、读官方 App 私有数据（`blue_secret`）、跑 Frida hook、装测试 APK | 蓝牙硬件不稳：投屏导航几分钟就断，简约导航也只能撑几分钟；不能跑 Car+（非 ColorOS） | **协议实验台/备用机**：短时验证、二次抓包、密钥提取 |
| 真我（未 root，Android 13+，Shizuku） | 跑 CarNine、BLE 中央、Car+、Wi-Fi 视频；官方 App 能稳定投屏 | 不能读官方 App 私有目录；HCI 日志被系统写死 `filtered`，Shizuku 也改不了 | **目标机 + M1 首选验证机** |
| 笔记本/现有抓包 | 离线解析、单元测试 | — | 开发 |

关键点：

1. **4S 的蓝牙不稳定不影响 BLE 自举**。用户实测：投屏导航几分钟就断，简约导航能多撑几分钟；而 BLE 自举走的就是**简约导航那条控制通道**（20 Hz × 14 B ≈ 280 B/s，握手总量 < 1 KB）。M1 只需要 5–10 秒的稳定窗口，比「几分钟」小两个数量级。真正吃带宽的是投屏导航里的 Wi-Fi Direct/地图帧，不是 BLE 控制帧。
2. **真我不需要 root**。BLE 连接、GATT 读写、通知订阅都是公开 API。`blue_secret` 是本车固定值，已在 `docs/06` 拿到；实施时做一个「密钥录入」输入框存 `SharedPreferences` 即可。换车/换账号才需要重新从 4S 提取。
3. **Shizuku 不是必需**。它解决不了读官方 App 私有数据，BLE 也不需要它；可以不做。
4. **真我的 HCI `filtered` 不影响开发**。全量抓包已经在 4S 上拿到并解析完（`work/capture/btsnoop_s1.log`），协议不需要再抓一遍；真我上的验证靠 CarNine 自己的 BLE 日志（每次 write/notify 的 hex、握手阶段、GATT 回调）就够。万一以后需要真我的 HCI，只能换硬件嗅探器（nRF52）或回 4S 抓，属于可选手段、不是当前阻塞项。
5. 首次配对 `SET_PWD(0x5C)` 是唯一可能挡路的东西：本车 `index=01`（已存密码），真我上的官方 App 也连过，理论上直接 AUTH 即可；若真机返回 `index != 1`，再补 `0x5C`（参考客户端已有实现）。

### 3.1 两个设备限制的结论

| 限制 | 是否阻塞 | 原因 / 规避 |
|---|---|---|
| 4S 投屏导航频繁断 | 否 | BLE 自举只用简约导航控制帧，10 秒内完成；4S 只做实验台，不做日常机 |
| 4S 简约导航也只撑几分钟 | 否 | M1 优先在真我上做；4S 只在需要抓包/Frida 时短时使用 |
| 真我 HCI 固定 filtered | 否 | 已有 4S 全量包；真我验证用 App 日志 + 仪表反应 |
| 真我未 root | 否 | BLE 是公开 API；密钥手动录入，不需要读官方 App 数据 |
| 官方 App 与 CarNine 抢 BLE | 是（产品约束） | 要求先强停官方 App；比现在等 loading 时序可靠得多 |

---

## 4. 技术路线（最小闭环）

### 4.1 连接

```java
BluetoothDevice dev = adapter.getRemoteLeDevice("AA:BB:CC:11:22:33",
        BluetoothDevice.ADDRESS_TYPE_RANDOM);
dev.connectGatt(context, /*autoConnect=*/true, callback, BluetoothDevice.TRANSPORT_LE);
gatt.requestMtu(517);
```

- **必须 `autoConnect=true`**（等价 `is_direct=0`）；`false` 会 133/立即断开，这很可能就是 0.6.0 BLE 探针「服务表不完整」的真正原因。
- 用 `getRemoteLeDevice(..., ADDRESS_TYPE_RANDOM)` 可免扫描、免定位权限；若地址变化，再退回按广播名（= 序列号）扫描。
- `onConnectionStateChange` 里 `discoverServices()`；`onServicesDiscovered` 后**串行**订阅 `6e400004` 的 CCCD（等 `onDescriptorWrite` 再发下一帧）。

### 4.2 握手

1. `K0 = SHA1(pad16(serial) ‖ pad16(FW_DATA))[:16]`；
2. 发 `5A A5 00 3E 04 5B 00`（K0，非 SN，counter=0），等 43 B 通知，解出 `auth16` + `sn14`；
3. `K1 = SHA1(pad16(blue_secret) ‖ pad16(auth16))[:16]`；
4. `counter=1`，发 AUTH（payload=SN），等 `5A A5 00 04 3E 5D 01`。

### 4.3 点火与保活

- 收到 AUTH OK 后立即发 `5A A5 01 3E 23 71 00 01`（导航开始），随后 1 Hz 发 `0x03`（18 B）+ `0x0C`（8 B），路名用 `0x10`/`0x24`；
- 每 1–2 s 发一次 `5A A5 01 3E 09 01 03 02` 之类的读轮询；**不发会在约 60 s 被车断开**；
- 仪表进入导航/投屏页后，再启动现有 UDP 心跳、占位帧、Car+、CarLife 视频。

### 4.4 Android 权限

```xml
<uses-permission android:name="android.permission.BLUETOOTH_CONNECT" />
<uses-permission android:name="android.permission.BLUETOOTH" android:maxSdkVersion="30" />
<uses-permission android:name="android.permission.BLUETOOTH_ADMIN" android:maxSdkVersion="30" />
```

用固定地址 + `getRemoteLeDevice` 时不需要 `BLUETOOTH_SCAN`/定位；若加扫描再补 `BLUETOOTH_SCAN`（`neverForLocation`）与旧版定位权限。

---

## 5. 关键未知（按验证顺序）

| 级别 | 问题 | 怎么验证 | 失败怎么办 |
|---|---|---|---|
| P0 | 非官方 App 用 autoConnect 能否看到完整 GATT 表？ | M1 第一小时：连上后打印所有 service/characteristic | 若仍不完整：先用官方 App 连一次再重试；或按广播名扫描后连接 |
| P0 | 只发 `0x71 00 01` 能否让仪表切到导航/投屏页？ | M1：握手成功后发导航开始，观察仪表 | 若不动：补 `0x03/0x0C/0x10` 首帧；再不行用 4S Frida hook 官方 App 看还发了什么 |
| P0 | 车是否同时只允许一个 BLE 中央？ | 官方 App 与 CarNine 同时连，观察谁被踢 | 产品上要求先强停官方 App（比现在等 loading 可靠得多） |
| P1 | 真我上 AUTH 是否直接通过（`index=1`）？ | M3 真机 | 补 `0x5C SET_PWD`（参考客户端有实现） |
| P1 | BLE 保活与 Car+ Wi-Fi/视频是否互相干扰？ | M3 连续跑 30 min | 降轮询频率；把 BLE 线程优先级调低 |
| P2 | 仪表固件升级后 `0x71` 是否变化 | 版本日志 | 保留官方 App 回退路径 |

---

## 6. 里程碑与验收

### M1（1–2 天，优先真我）· 纯 BLE 点火验证

产物：CarNine 加一个「手动连接」按钮（或独立 debug 页），只做连接/握手/导航开始，不做视频。

优先在**真我**上跑，因为它是目标环境、蓝牙稳定、官方 App 已验证能投屏；4S 只在真我出现「车不回/服务表异常」时用来对照抓包。M1 不需要 HCI 日志。

验收：
- 日志完整打印 `PRE_COMM → auth16 → K1 → AUTH OK`；
- 仪表在**没有官方 App、没有 CarNine UDP 流**的情况下切到导航/投屏页；
- 断开后仪表能自己退回。

这是 go/no-go：P0 通过才继续。

### M2（3–5 天）· 接入主流程

- 新包 `com.github.carnine.ble`：`NbCrypto`、`NbFrame`、`NbSession`、`BleBootstrap`；
- `CarNineEngine.runEngine()`：`startBleBootstrap()`（超时 10 s）→ `startPlaceholder()` → `launchCarPlus()` → `CarLifeLink`；
- 设置页：`blue_secret` 录入（`EncryptedSharedPreferences` 或普通 prefs + 提示），开关「BLE 自举（实验）」；
- 失败回退：BLE 失败 → 提示「请按旧流程打开九号出行」→ 仍可投屏。

验收：冷启动一次成功；不碰官方 App；日志能区分 BLE 失败 / CarLife 失败。

### M3（3–5 天）· 真我实测与稳定性

- 权限申请、Android 13/14 前台服务、BLE 断开重连；
- 连续 30 min、切后台、锁屏、来电；
- 与 0.6.1 的 UDP 自愈逻辑共存（BLE 成功后不再需要等心跳沉默）。

### M4（2–3 天）· 收尾

- 删除调试按钮/硬编码；README、docs/02/03 教程改写；
- 版本 0.7.0；保留「官方 App 流程」作为兼容模式。

总计约 **2 周**（含真机反复），核心风险集中在 M1 的 P0 三项。

---

## 7. 风险与边界

- **不能保证所有固件**：`0x71` 语义按本车 `version_ecu=1482` 验证；跨车型需重新抓包。
- **密钥安全**：`blue_secret` 等同车钥匙，不能写进代码/日志/截图；设置页只显示掩码。
- **单中央限制**：官方 App 与 CarNine 抢连接时，要求用户先强停官方 App；这比「卡 loading 时序」稳定得多，但不是零操作。
- **车辆侧影响**：发导航帧与官方 App 同类，风险低；但改装/风控责任需用户自担（README §10.2 已注明）。
- **4S 只做实验**：它的蓝牙不稳定，不作为日常机；日常用真我。

---

## 8. 下一步（M1 的具体操作）

> **M1 已实现（0.7.0/17），M1.1 通道探测（0.7.1/18），M1.2 投屏 Wi-Fi 链路（0.7.2/19）**：代码在
> `app/src/main/java/com/github/carnine/ble/`（`NbCrypto`、`NbFrames`、`NbBleClient`）
> 与 `BleTestActivity`；入口是连接页的「手动连接」小按钮（1.0.0 起更名）。
> 加密已用 `docs/06` 的三组校验向量自测通过（K0、PRE_COMM 密文、K1、AUTH 密文）。
> 0.7.0 真机测试中 **PRE_COMM 收不到任何通知**，0.7.1 改为通道探测：串行订阅全部 3 个通知特征，
> 再对 4 个可写特征 × 2 种写类型（先无响应、再带响应）各发一次 PRE_COMM，命中即采用该通道。
> 0.7.1 真机已验证：本车仪表走 **NUS 服务**（写 `6e400002-b5a3` 无响应、通知 `6e400003-b5a3`），
> 导航路名/剩余时间正常显示。但「启动 UDP 投屏」仪表毫无反应（连 loading 都没有）——
> 说明 UDP 包根本没到仪表：官方投屏走 **Wi-Fi Direct**（SSID `DIRECT-XXXXXXXX`，组主 192.168.1.1），
> 手机不在该组里，包走了移动数据。0.7.2 因此新增 `net/CastWifi`（扫描/连接仪表 P2P、取组主 IP）
> 并修好 UDP 选网（原来用已废弃的 `getNetworkInfo` + 写错的 IP 正则，日志里永远「未找到同网段网络」）。

### M2 已实现（0.8.0/20，一键投屏）

0.7.2 实测（`CarNine2213成功.txt`）已验证整条链路：BLE 走 NUS（写 `6e400002-b5a3` 无响应 / 通知 `6e400003-b5a3`），AUTH 成功、导航页正常；P2P 连上 `DIRECT-XXXXXXXX`（组主 192.168.1.1）后，占位帧与 CarLife 首帧立刻上屏。因此 0.8.0 把测试页的三步搬进主流程：

- `CarNineEngine.runEngine()`：`ensureBle()`（连接 → PRE_COMM/AUTH → 0x71 导航开始 → 1 Hz 保活，超时 30 s）→ `launchCarPlus()` → `ensureDashWifi()`（扫描/邀请仪表 P2P，取组主 IP，超时 45 s，失败退回默认 IP）→ `UdpLink(组主 IP)` → 占位帧 → CarLife；
- `stop()` / 引擎退出：`stopNav()` + 关闭 BLE + `removeGroup()` 退出 P2P 组，仪表随之离开投屏页；
- 主界面 `MainActivity.start()` 先补齐 `BLUETOOTH_CONNECT/SCAN` 与 `NEARBY_WIFI_DEVICES`（31 以下用定位权限），缺权限会提示后再启动；
- BLE 身份仍从 `SharedPreferences("carnine")` 读（`ble_mac`/`ble_serial`/`ble_secret`），测试页可直接改；
- 教程/免责声明改成「先强停九号出行 → 点开始投屏」，不再要求人工等 loading。

日常验证只需：强停九号出行 → 点「开始投屏」→ 看日志依次出现 `BLE 自举完成`、`仪表 P2P 已连接，组主 192.168.1.1`、`收到 CarLife 首帧`，仪表应在十几秒内出画面。

---

1. 在**真我**上装 0.7.2-debug，先强停九号出行（它会占着 BLE）；
2. 点「手动连接」，按自己的车填入 MAC / 序列号 / `blue_secret`（仓库不提供默认值），点「连接并握手」；也可以直接点最下面的「一键：BLE 自举 + 开始投屏」（未连接时会先握手，成功后自动开始导航、1.5 秒后启动 UDP 投屏）；
3. 看日志是否走完 `通道探测 → 命中（写特征 / 写类型 / 通知来源）→ auth16 → K1 → AUTH 成功`；失败时日志会列出探测过的每个组合，据此判断是**所有写通道都不回**，还是**回了但解不开**；
4. 握手成功后点「导航开始」，观察仪表是否切到导航/投屏页（**不要**依赖 CarNine 的开始投屏）；
5. 看 Wi-Fi 状态行：先点「扫描仪表 P2P」，日志会列出扫到的 P2P 设备；再点「连接仪表 P2P」。
   - 连上后状态行显示 `P2P 已连接 192.168.1.1`，此时点「启动 UDP 投屏」，仪表应立刻出现 loading，再切 CarLife 画面；
   - 扫不到任何 P2P 设备：点「Wi-Fi 设置」手动找 `DIRECT-` 开头的热点，若系统要求密码，密码可在官方 App 的车辆设置里查到；
   - 两种都失败：把日志发回，下一步做「BLE 通知仪表开热点」的逆向。
6. 主流程（0.8.0）已不再需要上面的手动步骤；调试时若主流程失败，再回测试页按 1–5 步逐项定位，并把整页日志（含每一步 hex 与「网络 …」列表）发回。

> 备注：0.8.0 起主流程已内置上述步骤；测试页保留用于逐项排错（BLE 单独验证、P2P 单独验证）。主流程里 BLE 失败会继续尝试 P2P，P2P 失败会退回默认 IP，因此不会比旧版更差。
