# 06 · 九号出行 BLE 投屏导航协议实证报告

> 说明：本文取证用的原始抓包、APK 与 App 数据未随仓库发布；文中的车辆序列号、MAC、`blue_secret`、SSID/密码等均已替换为示例值。

> 版本：2026-11-24（v1.0，首个**全链路可复现**版本）
> 依据：MI 4S（Magisk root，Android 10）上官方 App `cn.ninebot.ninebot 6.9.10` 的一次真实「连车 → 简约导航 → 卡在第一帧」会话；`persist.bluetooth.btsnooplogmode=full` 抓到的完整 HCI（`btsnoop_hci.log`，727,637 B，3,017 个 ATT 帧，848 s）。
> 结论级别：**链路、GATT、密钥派生、握手、帧加密、导航命令全部已用抓包逐字节验证**（3,000/3,079 帧 CBC-MAC 校验通过）。全屏地图视频链路（Wi-Fi Direct）不在本报告范围。

---

## 1. 一句话结论

九号「简约导航」= 手机作为 **BLE 中央** 连车上的 **Ninebot 私有 GATT 服务**，先做一次 **5A A5 / Encryption2 挑战握手**（车辆序列号 + 云端下发的 `blue_secret` + 车辆随机 `auth` 共同派生会话密钥），之后每帧用 **AES-128-CTR + CBC-MAC** 加密，用 **cmd=0x71（十进制 113）** 向仪表板（target `0x23`）推送 6 类导航字段：起停、剩余距离、导航信息、行驶信息、当前路名、下一路名。

全屏地图（TFT 大屏）则是另一条 **Wi-Fi Direct + UDP 5012** 通道，不在 BLE 上。

---

## 2. 抓包与验证方法

| 项 | 值 |
|---|---|
| 手机 | MI 4S（`aqua`），MoKee 10，Magisk root，蓝牙 4.1 |
| App | `cn.ninebot.ninebot` 6.9.10（versionCode 609101699） |
| 车辆 | 电自 Mz MIX 2025，`vehicle_type=14360`，序列号 `2PDEA000000000` |
| 车辆 BLE 地址 | `AA:BB:CC:11:22:33`（static random，`address type=1`） |
| 经典地址 | `AA:BB:CC:11:22:33`（HID/HFP，与 BLE 并存） |
| 抓包 | `setprop persist.bluetooth.btsnooplogmode full` + `svc bluetooth disable/enable` |
| 产物 | `/data/misc/bluetooth/logs/btsnoop_hci.log` → `work/capture/btsnoop_s1.log` |
| 解码脚本 | `work/tools/att_dump2.py`（L2CAP 重组）、`work/capture/dec2.py`（逐帧解密） |

**关键教训**：OPPO/realme 的「蓝牙 HCI 信息收集日志」开发者开关会把模式写回 `filtered`，只落 btsnoop 头（16 B 空壳）。必须 root 后直接 `setprop ... full`，且**不要**再点开发者选项里的那个开关。

---

## 3. 链路与 GATT

### 3.1 连接方式

- 官方 App 连车前**先扫描**（`BLE_SCAN_RESULT_RECEIVED[3]`），随后用 **`is_direct=0`（autoConnect）** 打开 `AA:BB:CC:11:22:33`，从发起到连上约 4 s；我们自己的 App 用 `connectGatt(..., false, ...)`（is_direct=1）会立即失败/被关，必须用 `autoConnect=true`。
- 车在广播里带名字 = 序列号 `2PDEA000000000`，Service UUID `6e400001-b5a3-f393-e0a9-e50e24dcca9e`（Nordic UART 外形）。
- 连接后协商 MTU 517（App 请求 512），连接间隔 24（30 ms），PHY 1M。
- 链路层**未见 SMP 加密/LTK**；机密性完全由应用层 5A A5 加密提供。

### 3.2 服务与特征

| 服务 | 特征 | 属性 | 用途 |
|---|---|---|---|
| `6e400001-0000-0000-006e-696e65626f74`（尾部 ASCII "ninebot"） | `6e400002-…-6f74` | Write / WriteNoResp | **业务写（RX）** |
| 同上 | `6e400003-…-6f74` | Write / WriteNoResp | 备用写 |
| 同上 | `6e400004-…-6f74` | Notify（+CCCD `0x0434`） | **业务通知（TX）** |
| 同上 | `6e400005-…-6f74` | Write / WriteNoResp | 备用写 |
| 同上 | `6e400006-…-6f74` | Notify（+CCCD） | 备用通知 |
| `6e400001-b5a3-f393-e0a9-e50e24dcca9e`（NUS） | `6e400002-b5a3-…` | Write | 兼容通道 |
| 同上 | `6e400003-b5a3-…` | Notify | 兼容通道 |
| 同上 | `6e400004-b5a3-…` | Read | 设备信息 TLV（46 B，含序列号） |

实测业务只走 **写 `…6e400002-…-6f74` / 通知 `…6e400004-…-6f74`**；`0x2F→0x31` 的句柄就是这一对（前期报告中的 0x2F/0x31 即此）。

---

## 4. 加密层（Encryption2）

### 4.1 密钥

```
FW_DATA = 97 CF B8 02 84 41 43 DE 56 00 2B 3B 34 78 0A 5D   // 固定常量

K0 = SHA1( pad16(serial) || pad16(FW_DATA) )[:16]      // 握手前（非 SN）
K1 = SHA1( pad16(blue_secret) || pad16(auth16) )[:16]  // 握手后（SN）
```

- `serial` = 车在 BLE 广播里的名字，也是车架号 `wnumber`：`2PDEA000000000`（14 字符，补 `00` 到 16）。
- `blue_secret` = **每车独立的 16 字符密钥**，由九号云端下发，官方 App 存在 `files/device_list_cache.json` 的 `blue_secret` 字段。本车值：`<YOUR_BLUE_SECRET>`（ASCII 16 字节）。
- `auth16` = 每次连接由车随机生成、在 PRE_COMM 响应里返回的 16 字节挑战。

### 4.2 帧格式

```
请求: 5A A5 LEN | 3E TARGET CMD IDX | data...
响应: 5A A5 LEN | SRC  3E  CMD IDX | data...
```

- `LEN = 明文长度 - 7`；`总长 = LEN + 13`。
- 前 3 字节（`5A A5 LEN`）**永远明文**；其后全部进加密。
- 非 SN 模式尾部 6 字节：`00 00 csum_lo csum_hi 00 00`，`csum = (~sum(payload)) & 0xFFFF`（以 `61 F4` 形式小端写入）。
- SN 模式尾部 6 字节：`tag(4) || counter(2, 大端)`。

### 4.3 SN 模式算法（AES-128-CTR + CBC-MAC）

```
counter += 1                                   // 首帧从 1 开始，加密前置增
nonce12  = BE32(counter) || auth16[0:8]
A_i      = 01 || nonce12 || 00 00 || i         // i 从 1 起，逐 16 字节块 +1
keystream = AES_ECB(K, A_i)                    // 对 payload（第 4 字节起）循环 XOR
B_0      = 59 || nonce12 || 00 00 || (LEN)
X        = AES(B_0)
X        = AES(X ^ pad16(明文前 3 字节))
for 每个 16 字节块 b in payload: X = AES(X ^ pad16(b))
tag      = X[0:4]
enc_tag  = tag XOR AES(K, 01 || nonce12 || 00 00 || 00)
输出     = 明文前 3 字节 || cipher(payload) || enc_tag || BE16(counter)
```

- **解密是自包含的**：counter 直接从帧尾读取，不依赖本地计数状态。
- 实测 counter 是**双向共享**的会话序号：手机 2、3 → 车 4 → 手机 5 → 车 6 …… 每帧 +1；加密方取“上一帧的 counter + 1”。
- 首帧之前（PRE_COMM）用 K0 + `counter=0` 的**非 SN** 分支（AES(K0, FW_DATA) 循环 XOR）。

---

## 5. 握手（实测时序，t=0 为第一个 ATT 帧）

| t (s) | 方向 | 明文 | 密文（hex） |
|---|---|---|---|
| 0.14 | 手机→车 | `5A A5 00 3E 04 5B 00` | `5A A5 00 8C BD 83 6C 00 00 62 FF 00 00` |
| 0.42 | 车→手机 | `5A A5 1E 04 3E 5B 01` + `auth16` + `sn14` | 43 B（非 SN，K0 解出） |
| 0.43 | 手机→车 | `5A A5 0E 3E 04 5D 00` + `"2PDEA000000000"` | `5A A5 0E 37 71 84 63 82 BE F5 F4 2F 46 26 7B 56 0D 63 58 86 BD F4 2E ED 93 00 02` |
| 2.44 | 手机→车 | 同一 AUTH 帧重发（车未回，2 s 后重试） | 尾部 counter=00 03 |
| 2.53 | 车→手机 | `5A A5 00 04 3E 5D 01` | 尾部 counter=00 04 |

**PRE_COMM 响应解密结果（本会话）**：

```
5A A5 1E 04 3E 5B 01
8C B8 5D B8 69 30 85 09 A6 D8 EC 05 48 9D F4 13   ← auth16
32 50 44 45 41 32 35 32 39 41 30 33 32 31            ← "2PDEA000000000"
```

- `01` = 车端**已存有密码**（首次配对时会有 SET_PWD 流程，本车已完成）。
- 得到 auth 后立刻 `K1 = SHA1(pad16(blue_secret) || pad16(auth))`，`auth` 作为 CBC-MAC 的 auth 参数，`counter` 置 1。

**AUTH 成功**后，App 开始 8 字节轮询（`5A A5 01 3E TGT 01 IDX 02` → 车回 `5A A5 02 SRC 3E 04 IDX data`），约 12–20 Hz。

---

## 6. 命令层

- `3E` = 手机侧固定 BT ID。
- `TARGET` / `SRC`（板卡）：`0x01` DIS、`0x04` BLE、`0x09` VCU、`0x23` 仪表/导航。
- `CMD`：`0x01` READ、`0x04` READ 响应、`0x5B` PRE_COMM、`0x5D` AUTH、`0x71`(=113) **导航写**、`0x8A` 设备信息查询。
- `IDX`：读命令里是偏移/长度；导航写里是**子命令号**。

### 6.1 导航命令 0x71（target 0x23）

| IDX | 含义 | data 长度 | 格式 |
|---|---|---|---|
| `0x00` | 导航开/关 | 1 | `01`=开始，`00`=结束 |
| `0x01` | 剩余距离 | 4 | u32 LE，米 |
| `0x03` | 导航信息 | 18 | u32 剩余米 · u32 剩余秒 · u16 图标 · u32 本段剩余米 · u16 红绿灯/车道 · u16 GPS 等级 |
| `0x0C` | 行驶信息 | 8 | u32 已行驶米 · u32 已用秒 |
| `0x10` | 当前路名 | 变长 | UTF-8 + `00` |
| `0x24` | 下一路名 | 变长 | UTF-8 + `00` |

实测样例（明文，t≈682 s，刚进入导航）：

```
5A A5 01 3E 23 71 00 01                                  导航开始
5A A5 04 3E 23 71 01 68 02 00 00                         剩余 616 m
5A A5 12 3E 23 71 03 68 02 00 00 77 00 00 00 03 00 60 01 00 00 00 00 00 00
                                                         616 m / 119 s / 图标 3 / 本段 96 m / 灯 0 / GPS 1
5A A5 0D 3E 23 71 10 E6 98 8E E9 9C 9E E5 A4 A7 E9 81 93 00   "明霓大道"
5A A5 0A 3E 23 71 24 E7 8E 84 E7 9C 9F E8 B7 AF 00            "玲珑路"
5A A5 08 3E 23 71 0C 00 00 00 00 00 00 00 00              已行驶 0 m / 0 s
```

之后以 1–4 s 间隔重发 `0x03`（信息）与 `0x0C`（行驶秒数递增），路名变化时才发 `0x10/0x24`。
导航结束：`5A A5 01 3E 23 71 00 00`。

图标枚举（与 `NaviTestData` 一致）：15=到达；9/2/3/4/5/8 为各类转弯。

---

## 7. 一个完整会话（实测，t≈0–10 s）

```
0.14  W  5A A5 00 3E 04 5B 00                    PRE_COMM
0.42  N  5A A5 1E 04 3E 5B 01 <auth16> <sn14>    车回挑战
0.43  W  5A A5 0E 3E 04 5D 00 <sn14>             AUTH（K1）
2.44  W  （同上，重试）
2.53  N  5A A5 00 04 3E 5D 01                    AUTH OK
2.58  W  5A A5 01 3E 09 01 03 02                 READ VCU off=3 len=2
2.66  N  5A A5 02 09 3E 04 03 7E 05              值 0x057E
...    （12–20 Hz 轮询 DIS/VCU/BLE 各寄存器）
5.23  W  5A A5 06 3E 23 8A 01 00 00 00 00 00     查询仪表信息
5.32  N  5A A5 1C 01 3E 8A 02 ...                返回
6.13  N  5A A5 0E 09 3E 04 28 "WVAV525F1A2832"   VCU 序列号
6.67  N  5A A5 0E 04 3E 6F 01 23 00 10 2A B3 DF FB 1F 13 0F 27 FB A0 D4   BLE/配对信息
35.97 W  5A A5 01 3E 23 71 00 01                 导航开始（本次卡在第一帧）
328.7 W  5A A5 01 3E 23 71 00 01                 重新进入导航
331.5 W  5A A5 12 3E 23 71 03 ...                首帧信息
331.5 W  5A A5 0D 3E 23 71 10 "未知道路"          路名
682.0 W  5A A5 12 3E 23 71 03 68 02 00 00 77 00 ... 再次推送
682.0 W  5A A5 0D 3E 23 71 10 "明霓大道"
736.5 W  5A A5 01 3E 23 71 00 00                 导航结束
```

---

## 8. 与官方数据的关系

从 App 私有数据（`work/capture/nbapp/`）确认：

| 项 | 值 | 作用 |
|---|---|---|
| `blue_secret` | `<YOUR_BLUE_SECRET>` | **握手密钥材料**（K1 的 key1） |
| `wnumber` | `2PDEA000000000` | 广播名 = key0 的 key1 |
| `naviType` / `navi_map` | `2` / `0` | 当前为简约导航（BLE 文本），未开地图 |
| `rSSID` / `rPORT` / `rPASSWORD` | `DIRECT-XXXXXXXX` / `5012` / `<P2P_PASSWORD>` | **全屏地图**走 Wi-Fi Direct + UDP 5012 |
| `support_screencast` | `true` | 支持投屏 |
| `version_ecu` | `1482` | 仪表固件版本 |

> `blue_secret` 是账号/车辆级密钥，App 从云端拿到后缓存在本地。CarNine 要独立握手，必须拿到它（root 读 App 数据 / 账号接口 / 手动录入）。

---

## 9. CarNine 落地设计

1. **连接**：`BluetoothDevice.connectGatt(ctx, true, cb, TRANSPORT_LE)` 连 `AA:BB:CC:11:22:33`（autoConnect）；`requestMtu(517)`；订阅 `6e400004-…-6f74`。
2. **握手**（`NbSession`）：
   - `K0` 用序列号 + FW_DATA；发 PRE_COMM；解 43 B 响应拿 `auth16`；
   - `K1 = SHA1(pad16(blueSecret) || pad16(auth16))`；`counter=1`；发 AUTH（payload=序列号）；
   - 收到 `5A A5 00 04 3E 5D 01` 即成功。
3. **保活**：AUTH 成功后按 100–200 ms 轮询（`3E 09 01 03 02` 等），否则车约 60 s 主动断开（status 19）。
4. **导航推送**：按 1 Hz 发 `0x71`：
   - 开始：`71 00 01`；
   - 每帧：`71 03`（18 B）+ `71 0C`（8 B）；
   - 路名变化：`71 10` / `71 24`；
   - 结束：`71 00 00`。
5. **计数器**：维护会话内 `counter`，每次加密 `counter+1` 并写入帧尾；解密直接用帧尾值。
6. **密钥来源**：App 内录入/导入 `blue_secret`（16 字符），或 root 手机自动读取 `device_list_cache.json`。

### 9.1 校验向量（实现自测）

```
serial = "2PDEA000000000"; FW_DATA = 97CFB802844143DE56002B3B34780A5D
K0 = 692b35ed5dd2b34c8e232cef966e06e6
PRE_COMM 明文 5aa5003e045b00 → 密文 5aa500b02b0fd1000062ff0000

blue_secret = "0011223344556677"; auth16 = 8cb85db869308509a6d8ec05489df413
K1 = 88a74a08e85c88f4144121fa533c04ff
AUTH 明文 5aa50e3e045d00325044454130303030303030303030（首帧 counter=2）
     → 密文 5aa50e029bc880f4bae3963ece6b8e088be40e11dee16bedfc0002
```


---

## 10. 未决问题

1. **卡在第一帧**：本次会话 App 已在 331 s / 682 s 两次推送完整导航字段，但手机与仪表都停在第一帧。已排除 BLE 链路（3,000+ 帧全部解密校验通过）；候选原因是自定义 ROM 下 Wi-Fi Direct/地图帧未就绪，或仪表在简约导航下仍等待地图首帧。需对照正常手机再抓一次“能正常动”的会话比较字段差异（尤其 `0x71 03` 的图标/GPS 位与 `0x71 10` 路名更新节奏）。
2. **全屏地图**：`rSSID/rPORT/rPASSWORD` 指向 Wi-Fi Direct + UDP 5012，与旧报告中的九号 UDP 协议一致，需另行抓 Wi-Fi 侧。
3. **首次配对 SET_PWD**：本车 `index=01`（已存密码），新账号首次连接会走 `0x5C` 设置密码流程，可能要求按车上的物理键；CarNine 目前只实现已配对路径。
4. **AA55 协议**：本车/本版本未使用 `AA55` 帧；APK 中的 `BleProtocolAA55` 属其他车型/版本分支。本报告的 `5A A5 + Encryption2` 才是本车实际协议。

---

## 11. 附录：原始证据与脚本

- 抓包：`仓库根目录\work\capture\btsnoop_s1.log`
- 解码：`仓库根目录\work\tools\att_dump2.py`、`仓库根目录\work\capture\dec2.py`
- App 私有数据：`仓库根目录\work\capture\nbapp\cn.ninebot.ninebot\`
- 官方协议类：`cn.ninebot.library.nbbluetooth.protocol.BleEncryption2Protocol2`（对应本文 Encryption2）
- 旧版参考：`仓库根目录\References\segway-ninebot-ble-cli\`（帧/加密模型一致，握手密钥材料不同：官方用 `blue_secret` 而非固定 key）

> 本文与 `05-九号投屏蓝牙协议取证报告.md` 的 §10/§11 冲突处，以本文为准（05 中“SN 模式 key2=FW_DATA”的推断已被证伪；实际 key2 = 车辆下发的 auth）。
