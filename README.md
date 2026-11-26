# CarNine

**把手机导航投到九号电动车仪表上——用 CarLife 车机端 + 九号 UDP 直通，零转码。**

> 当前版本：**1.0.0_public（versionCode 22）** · minSdk 29 / targetSdk 34 · 包名 `com.github.carnine`
> 状态：已在真机（realme 测试机 / Android 16 + 九号 Mz MIX 2025 仪表）跑通「手机导航 → 仪表画面」，仍有若干稳定性与体验问题，见 [§9 已知问题](#9-已知问题与限制)。

> ⚠️ **非官方 · 未获授权**：CarNine 是独立开发的第三方项目，与九号（Ninebot / Segway）、OPPO、百度 CarLife **没有任何授权、合作、代理或背书关系**。协议信息来自本机回环与自有设备的观察，仓库不含任何官方代码、APK 或真实凭据。**仅供个人学习与技术研究，作者请求不要商用**——这是作者的立场，不是许可证条款（见 [§12 许可证](#12-许可证)）；完整声明见 [§11 免责声明](#11-免责声明)。

---

## 目录

1. [这个项目是什么](#1-这个项目是什么)
2. [总体架构](#2-总体架构)
3. [原理一：CarLife 车机端（HU）](#3-原理一carlife-车机端hu)
4. [原理二：九号仪表 UDP](#4-原理二九号仪表-udp)
5. [原理三：零转码直通](#5-原理三零转码直通)
6. [功能逐个说明](#6-功能逐个说明)
7. [代码地图](#7-代码地图)
8. [构建、安装与使用](#8-构建安装与使用)
9. [已知问题与限制](#9-已知问题与限制)
10. [参考资料与致谢](#10-参考资料与致谢)
11. [免责声明](#11-免责声明)
12. [许可证](#12-许可证)

---

## 1. 这个项目是什么

九号（Ninebot / Segway）部分车型的仪表支持「投屏导航」：手机上的导航画面会出现在仪表那块 848×480 的小屏上。官方实现有两条链路：

| 链路 | 承载 | 内容 | 限制 |
| --- | --- | --- | --- |
| 官方 BLE 导航 | 经典蓝牙 / BLE | 箭头、剩余距离、路名等**文本**（命令 `0x71`，target `0x23`） | 只有简约导航，没有完整地图 |
| 官方全屏地图 | 车辆 Wi-Fi（Wi-Fi Direct / 热点）+ UDP 5012 | H.264 视频 | 依赖九号 App 与特定车型，兼容性差 |

CarNine 走的是**第三条路**：既然 OPPO 手机上的「Car+」已经能把导航画面通过 CarLife 投给「车机」，那我们自己**冒充车机（HU）**，把这路 H.264 收下来，再按九号仪表的私有 UDP 协议原样喂给仪表。

```
┌──────────────┐   CarLife 2.0    ┌──────────────────┐   九号 UDP    ┌──────────────┐
│ 高德/百度导航 │ ───────────────► │ Car+ (com.oplus.ocar) │ ───────────► │ 九号仪表 848×480 │
│ （手机屏幕）  │   VirtualDisplay  │  CarLife 组件 8.6.8   │  5012/5013   │  （车把屏幕）     │
└──────────────┘                   └──────────────────┘               └──────────────┘
                                            ▲
                                            │ 7 个本地端口（127.0.0.1）
                                   ┌────────┴────────┐
                                   │     CarNine      │
                                   │  CarLife HU 端   │
                                   │  H.264 直通封包  │
                                   └─────────────────┘
```

**它不抓屏、不录屏、不 root。** 它只是在本机回环上扮演 CarLife 车机端，收下手机主动推来的视频，再转发出去。这也是 OcarPlay、CarLocal 等项目验证过的思路（详见 `docs/01`）。

### 适用前提

- OPPO / 一加 / realme 等带 ColorOS「Car+ 车联」的手机（`com.oplus.ocar`，内部是百度 CarLife+ 组件 `com.baidu.carlife.oppo` 8.6.8 左右）；
- 九号车型的仪表走「UDP 5012 + 20 字节头」这套私有协议（本项目在 Mz MIX 2025 / vehicle_type 14360 上验证）；
- 手机与仪表在同一网段（通常是仪表热点 `192.168.1.x`，仪表地址 `192.168.1.1`）。

---

## 2. 总体架构

```
MainActivity（两个 Tab）
 ├─「连接」页：设备信息 / 教程 / 仪表 IP / 帧率 / 开始停止 / 状态 / 统计 / 日志
 └─「CarLife 画面」页：848×480 小窗预览 + 触摸回传
        │  bindService
        ▼
CarNineService（前台服务，specialUse）
        │
        ▼
CarNineEngine（主状态机）
 ├─ launchCarPlus()       拉起 com.oplus.ocar/.CarlifeActivity
 ├─ CarLifeLink           7 端口连接 + CarLife 2.0 握手 + AES + H.264/触摸
 │    ├─ CMD 7240 / VIDEO 8240 / MEDIA 9240 / TTS 9241 / VR 9242
 │    ├─ TOUCH 9340 / DATA 9440
 │    └─ Callback：onState / onVideoInit / onVideoFrame / onClosed
 ├─ Packetizer            九号 20 字节头 + 1380 分片 + 全局序号 + 帧标志
 ├─ UdpLink               视频 5012 / 心跳 5013 / 网络绑定 / 4s 掉线判定
 ├─ StillFrameEncoder     「画面加载中」占位图（单帧 IDR，1Hz 重发）
 ├─ H264Decoder           小窗预览解码（仅 CarLife 画面页可见时启用）
 └─ Stats                 1s 窗口 fps / kbps / 帧数 / 丢弃 / 序号
```

状态机：`IDLE → 启动引擎 → 拉起 Car+ → 连接 7 端口 → 握手（版本/证明/RSA/AES/VIDEO_INIT）→ 推流 →（15s 无帧）重连 / （60s 无画面）退出`。

---

## 3. 原理一：CarLife 车机端（HU）

> 参考实现：`CarLocal 项目`（已被验证能连续出帧），CarNine 的 `carlife/CarLifeLink.java` 即由它移植而来。

### 3.1 为什么必须先拉起 Car+

CarLife 的两个角色是固定的：

- **MD（手机端）**：百度 CarLife+ 组件，负责编码 H.264、监听 7 个本机端口；
- **HU（车机端）**：CarNine，负责连接这些端口、完成握手、协商画布、接收视频。

组件不会自己启动：它由 Car+ 通过 AIDL `ICarLifeCastManager` 拉起，Car+ 把「屏幕镜像的 Surface + 宽高 + DPI」交给组件，组件才开始监听端口。所以正确顺序是：

```
① CarNine 拉起 com.oplus.ocar/.CarlifeActivity（display 0）
② Car+ 进入 CarLife 模式，bind 组件、交出镜像 Surface，7 个端口开始监听 127.0.0.1
③ CarNine 连上 7 个端口，跑 CarLife 2.0 握手 + AES 协商 + 请求画布
④ 组件开始推 H.264；触摸经 9340 回传，由 Car+ 注入系统
```

> 实测：手机端要看到 **6 条**控制类 socket（不含 DATA）才算「车机在线」，所以 7 条都要连。

### 3.2 七个通道

| 通道 | 端口 | 帧头 | 方向 | 用途 |
| --- | --- | --- | --- | --- |
| `CMD` | 7240 | 8 B | 双向 | 握手、画布协商、心跳类消息 |
| `VIDEO` | 8240 | 12 B | MD → HU | H.264 视频帧（`0x20001`） |
| `MEDIA` | 9240 | 12 B | MD → HU | 媒体音频（本应用只连不播） |
| `TTS` | 9241 | 12 B | MD → HU | 导航 TTS（只连不播） |
| `VR` | 9242 | 12 B | MD → HU | 语音助手（只连不播） |
| `TOUCH` | 9340 | 8 B | HU → MD | 触摸/按键回传 |
| `DATA` | 9440 | 8 B | 双向 | 数据通道（只连） |

**帧格式（大端）**

```
8 字节头： [u16 bodyLen][u16 reserved=0][u32 messageId] + body
12 字节头：[u32 bodyLen][u32 timestampSec][u32 messageId] + body
```

- body 上限：8 B 头 32767；12 B 头普通 32767，VIDEO 例外 2 MiB；
- 时间戳只在 12 B 头出现（秒级，可填 0）；
- 所有 socket 都设 `TCP_NODELAY`；连接超时 CMD 500ms / 其余 800ms，失败 400ms 重试；
- TCP 模式下**没有**外层 8 字节通道头（那是 USB AOA 模式的封装）。

### 3.3 握手时序（CarLife 2.0，共 17 步）

| # | 方向 | messageId | 名称 | 内容 |
| --- | --- | --- | --- | --- |
| 1 | HU→MD | `98305` | VERSION | `{1:4, 2:0}` |
| 2 | MD→HU | `65538` | VERSION_MATCH | `{1:1}` |
| 3 | MD→HU | `65540` | MD_INFO | `{4:brand, 14:model, 20:sdk}` |
| 4 | HU→MD | `98376` | PHONE_CHALLENGE | `{1:"2.0;"+32位hex}` |
| 5 | MD→HU | `65609` | AUTHEN_RESPONSE | `{1:proof}` |
| 6 | HU→MD | `98378` | VERIFIED_PHONE_RESULT | `{1:true}` |
| 7 | HU→MD | `98307` | RECEIVER_INFO | `{1:平台,2:厂商,3:型号,4:SDK,5:版本}` |
| 8 | HU→MD | `98343` | RECEIVER_ID | `{1:uuid}` |
| 9 | HU→MD | `98386` | FEATURES | `{1:1, 2:{1:"CONTENT_ENCRYPTION", 2:1}}` |
| 10 | MD→HU | `65642` | RSA_PUBLIC_KEY_REQ | 空 |
| 11 | HU→MD | `98411` | RSA_PUBLIC_KEY | `{1:base64(X.509 RSA-2048 公钥)}` |
| 12 | MD→HU | `65644` | AES_KEY | `{1:base64(256B RSA 密文)}` |
| 13 | HU→MD | `98413` | AES_RECEIVED_ACK | 空 |
| 14 | MD→HU | `65646` | ENCRYPT_READY | 空 |
| 15 | HU→MD | `98311` | VIDEO_INIT | `{1:848, 2:480, 3:20}` |
| 16 | MD→HU | `65544` | VIDEO_INIT_DONE | `{1:w, 2:h, 3:fps}`（实际画布） |
| 17 | HU→MD | `98313` | VIDEO_START | 空，之后 VIDEO 通道出帧 |

手机证明（proof）公式：

```
proof = lower_hex( MD5( "CARLIFE" + brand + model + sdk + challengeHex ) )
```

注意：`challengeHex` **不含** `"2.0;"` 前缀；`brand/model/sdk` 来自第 3 步。

握手期间手机还会发若干不参与流程的消息（`65563`/`65570`/`65574`/`65611` 等），记录后忽略；`65611 {1:bool}` 是手机侧资格判定，`false` 表示手机拒绝服务。

### 3.4 内容加密

- 算法：`AES/ECB/PKCS5Padding`，**逐 body 独立加解密**，帧头永远明文；
- 密钥：手机随机生成（16/24/32 字节，实测 AES-128），用 HU 给出的 RSA 公钥（`RSA/ECB/PKCS1Padding`）加密后下发；
- 范围：`CMD`、`TOUCH`、`VIDEO`、`MEDIA` 的 body 加密；`TTS`、`VR` 不加密；
- 容错：解密失败前 5 次按明文放行并记日志，避免个别消息不加密导致整条链路断掉。

> **踩过的坑（v0.5.1）**：旧实现只对 VIDEO 解密，CMD body 直接当明文解析，于是 `MD_PHONE_ELIGIBLE` 被解析成 `false`、`VIDEO_INIT_DONE` 被解析成 `0x0@0`（`invalid video format`）。正确做法是 CMD body 在 `encryptionOn` 后也要解密（长度 >0 且为 16 的倍数才解）。

### 3.5 视频与触摸

- 视频：`8240` 通道，`messageId = 131073 (0x20001)`，body 是 H.264 **Annex-B**，首帧带 SPS/PPS；
- 触摸：`9340` 通道，`425986 DOWN / 425987 UP / 425988 MOVE`，body `{1:x, 2:y}`（画布像素）；发送在独立线程排队，MOVE 积压 >8 时丢弃旧事件以保跟手。

### 3.6 断线重连

`CarLifeLink` 内部对 7 个端口做连接重试；引擎侧再包一层：15 秒没有视频帧就 `link.stop()` 重连，间隔 2 秒；连续 60 秒没有画面则判定失败、关闭 UDP 退出投屏。

---

## 4. 原理二：九号仪表 UDP

> 来源：CarWithin 对 iOS `TDSCarKit` 的逆向（`CarWithin 项目报告 ninebot-udp-protocol.md`）。

### 4.1 端口与心跳

| 项 | 值 |
| --- | --- |
| 视频 | UDP **5012**（本机端口也是 5012） |
| 控制/心跳 | UDP **5013**（本机端口也是 5013） |
| 目标 | 仪表 IP，默认 `192.168.1.1` |
| 心跳频率 | 1 Hz；4 秒无回应视为掉线 |
| 视频发送 | 每帧按 1380 字节分片；每发 8 个包 `usleep(750µs)` 抑制突发 |

心跳包（20 字节）：

```
85 CC 00 04 | 00 00 00 00 | 00 00 00 00 | counter(LE u32) | 02 | 00 00 00
 [0..3]        [4..7]        [8..11]        [12..15]        [16]   [17..19]
```

仪表回应把 `[7]` 置 `0x01`，并把 counter 原样带回；`Heartbeat.parseReply()` 校验 `85 CC 00 04 … [7]==1 … [16]==2`。

### 4.2 视频包：20 字节头

| 字节 | 值 | 含义 |
| --- | --- | --- |
| 0 | `0x90` | 固定魔数（视频包） |
| 1 | `0x20` / `0xA0` | `0x20` 后面还有分片；`0xA0` 本帧最后一片（最高位是结束位） |
| 2–3 | 序号 | 全局 u16 **大端**，跨帧递增、回绕 |
| 4–7 | 时间戳 | u32 **大端**，毫秒（帧 PTS × 1000） |
| 8–14 | `0` | 保留 |
| 15 | `0x01` | 固定标志 |
| 16 | `0x00` | 保留 |
| 17 | flags | `0x10` 首片 · `0x08` 末片 · `0x01` 关键帧 · `0x02` 差值帧 |
| 18 | `ts & 0xFF` | 时间戳低字节（冗余校验） |
| 19 | `0x04 \| ((ts >> 8) & 0x03)` | 时间戳次字节低 2 位，OR 常量 `0x04` |

分片：`payload ≤ 1380`，整包 `≤ 1400`；同一帧所有分片共用同一时间戳与关键帧位；关键帧首包必须带 SPS+PPS。

### 4.3 网络绑定

`UdpLink.pickNetwork()` 遍历 `ConnectivityManager.getAllNetworks()`：

1. 优先选**网段与目标 IP 相同**的网络（`LinkProperties` 的地址 + 前缀）；
2. 否则退回第一个已连接的 Wi-Fi / 以太网；
3. 再找不到就使用默认网络（不 `bindSocket`）。

这样在手机同时开着 Wi-Fi 与移动数据时，视频不会误走蜂窝。

---

## 5. 原理三：零转码直通

CarLife 端按 `VIDEO_INIT` 请求的画布编码，CarNine 请求的就是仪表原生的 **848×480@20**，所以中间不需要解码再编码：

```
CarLife H.264 Annex-B
   │  H264.toAnnexB()：AVCC(4B 长度前缀) → Annex-B（已是 Annex-B 则原样）
   │  H264.hasIdr()：扫起始码判断 SPS/PPS/IDR，决定关键帧标志
   ▼
Packetizer.pack(au, tsMs, keyframe)   // 20B 头 + 1380 分片 + 全局序号
   ▼
UdpLink.sendFrame(packets)            // 5012，8 包一次 750µs 节流
```

好处：延迟最低、发热最少，且手机编码参数与仪表解码能力天然对齐。代价是**完全依赖 Car+ 按 848×480 出流**；如果 Car+ 协商出别的尺寸，只能提示（日志 `注意: 协商结果不是 848x480…`），本项目不做转码。

### 整体启动时序（0.8.0 起一键完成，1.0.0 打磨）

旧版把「连接」交给九号出行 App，于是仪表什么时候切进投屏页完全看人工操作，才会出现「必须卡出 loading.png」的玄学。0.8.0 起 CarNine 自己按官方链路把前置条件做齐：

```
点「开始投屏」
  → BLE 自举：连仪表（AA:BB:CC:11:22:33）→ PRE_COMM/K0 → AUTH/K1 → 1 Hz 保活
  → 0x71/00/01 导航开始（仪表切到导航/投屏页）
  → Wi-Fi Direct：找 DIRECT-XXXXXXXX → 建组 → 组主 192.168.1.1
  → 拉起 Car+（CarLife 车机端）
  → UDP 5012/5013 绑定到仪表所在网络 → 占位帧 → CarLife 握手 → 推流
```

关键点：**仪表只有先被 BLE 带进投屏页，才会接收 UDP 视频**；而 UDP 必须走 Wi-Fi Direct 那个网络，否则包会从移动数据发出去，仪表毫无反应。

BLE 身份（MAC/序列号/blue_secret）与仪表 Wi-Fi（SSID/密码）存在 `SharedPreferences("carnine")`；仓库**不提供默认值**。首次打开 CarNine 会弹**不可跳过**的「先填写车辆信息」对话框，五项都填齐才能开始投屏；之后可在「手动连接」页修改。

### 占位图与 60 秒超时

- 点开始后，先把内置的 `res/drawable-nodpi/loading.png`（848×480）用 `StillFrameEncoder` 编成一帧 IDR，**1 Hz 重发**，让仪表立刻有画面；每次重发都会重新走 `Packetizer`，序号与时间戳严格递增（0.6.1 起；旧版复用同一批包，ts 恒为 0、序号不变，仪表可能按 ts/序号去重，从而把随后同样 ts=0 的 CarLife 首帧丢掉）；
- 占位帧与实时帧共用一条时间戳时间线，并在同一个 `videoSendLock` 下整帧发送，避免两个线程的包交错、把两帧都写坏；
- CarLife 首帧到达后停止占位图（`videoEver = true`）；
- 仪表停止回应心跳（离开待机、进入投屏页）时，丢弃旧的预测帧、通过重发 `HU_VIDEO_START(98313)` 请求新关键帧；3 秒等不到则补发最近关键帧兜底；
- 推流中每约 1.5 秒补发一次最近的关键帧（Car+ 的 `repeatKey=0`，通常只在开流时给一个 IDR）。这样仪表无论何时切进投屏页，都能在一个周期内拿到参考帧，不必再手动「停止→开始」；
- 从开始算起 60 秒没有任何视频帧 → 记 `CarLife 60 秒没有出画面，退出投屏`，关闭 UDP/心跳，仪表侧随之退出投屏。

---

## 6. 功能逐个说明

### 6.1 连接页

| 控件 | 说明 |
| --- | --- |
| 设备信息 | 手机型号、Android 版本、Car+ 版本、CarNine 版本（只读） |
| 使用教程 | 五步引导（见 §8.2） |
| 仪表 IP | 默认 `192.168.1.1` |
| 输出帧率 | 20 / 25 / 30，建议 20（仪表只有 20Hz 刷新） |
| 开始投屏 / 停止 | 启动/结束前台服务与引擎 |
| 状态 | `启动中…` → `握手…` → `推流中` / 错误 |
| 统计 | `仪表 在线 · 输出 x fps · y kbps · 已发 N 帧 / M MB · 序号 S · 丢弃 D`（1 秒窗口） |
| 日志 | 关键事件与错误；复制到剪贴板 / 导出 `.log` |

### 6.2 拉起 Car+ 并自动返回

点「开始投屏」后：

1. `startActivity(com.oplus.ocar/.CarlifeActivity)`，让 Car+ 进入 CarLife 模式、把 7 个端口建起来；
2. 1.2 秒后 `startActivity(MainActivity, REORDER_TO_FRONT)` 回到 CarNine；
3. 前台服务继续跑，引擎开始连接端口、握手、推流。

> 之所以要在「用户可见的 Activity」里发起：Android 10+ 限制后台启动 Activity；由服务直接拉起会被系统拦截。

### 6.3 前台服务

`CarNineService`：`foregroundServiceType="specialUse"`，`START_STICKY`，常驻通知（点击回主界面），承载引擎，保证熄屏/切后台时继续推流。

### 6.4 底部导航 + 小窗预览 + 触摸

- 「连接」与「CarLife 画面」两页，`showTab()` 切换；
- 小窗 `ui/PreviewView`：按实际画布（默认 848×480）等比居中，黑边留白；
- 预览解码：`media/H264Decoder` 用 `MediaCodec` 的 **ByteBuffer 输出模式**解出 YUV → ARGB → 复用 `Bitmap` → 直绘。不用 SurfaceView 的原因：切页/布局变化后 Surface 会失效，MediaCodec 会静默丢帧（现象是解码帧数在涨、屏幕全黑）；
- 触摸：`onPreviewTouch()` 取 `drawnRect()`（实际绘制区域），把触点反算成 CarLife 画布像素，夹到 `[0,w-1]/[0,h-1]`，再调 `CarNineEngine.touch()` → `CarLifeLink` 的 TOUCH 通道。

### 6.5 日志体系

- `diag/LogBook`：4000 行环形缓冲，带 `HH:mm:ss.SSS` 时间戳；
- CMD 通道收发都记 `len` + 前 96 字节 hex，关键消息（如 `MD_PHONE_ELIGIBLE`）记全量；
- 崩溃：`installCrashLogger()` 把未捕获异常写到 App 私有目录 `crash-<时间戳>.txt`（`getExternalFilesDir(null)`）；
- 导出：把 `LogBook` 全量写文件，方便反馈。

### 6.6 权限与包可见性

| 权限 | 用途 |
| --- | --- |
| `INTERNET` / `ACCESS_NETWORK_STATE` / `ACCESS_WIFI_STATE` / `CHANGE_NETWORK_STATE` | TCP 回环、UDP 发送、选网 |
| `FOREGROUND_SERVICE` / `FOREGROUND_SERVICE_SPECIAL_USE` | 前台服务 |
| `POST_NOTIFICATIONS` | 常驻通知（Android 13+） |
| `WAKE_LOCK` | 保持 CPU（可选） |

`<queries><package android:name="com.oplus.ocar"/></queries>`：Android 11+ 包可见性，用于查询 Car+ 版本、显式拉起其 Activity。

---

## 7. 代码地图

```
仓库根目录/
├─ app/src/main/
│  ├─ AndroidManifest.xml
│  ├─ java/com/github/carnine/
│  │  ├─ MainActivity.java        三页（连接 / CarLife 画面 / 关于）、IP/帧率、日志折叠、预览与触摸换算
│  │  ├─ BleTestActivity.java     「手动连接」排错页：单独握手、导航帧、P2P
│  │  ├─ CarNineService.java      前台服务、通知、绑定
│  │  ├─ CarNineEngine.java       主状态机：拉 Car+ → BLE 自举 → P2P → CarLifeLink → 封包/UDP → 占位图
│  │  ├─ ble/NbCrypto.java        Encryption2：K0/K1、CTR + CBC-MAC、非 SN 模式
│  │  ├─ ble/NbFrames.java        5A A5 帧构造（PRE_COMM/AUTH/0x71 导航）
│  │  ├─ ble/NbBleClient.java     GATT 连接、通道探测、AUTH、保活、导航、SN 模式
│  │  ├─ net/CastWifi.java        仪表 Wi-Fi Direct 扫描/连接、组主 IP
│  │  ├─ carlife/CarLifeLink.java 7 端口 + 握手 + AES + 视频/触摸 + 重连（移植自 CarLocal）
│  │  ├─ ninebot/Packetizer.java  20B 头 + 1380 分片 + 全局序号 + flags
│  │  ├─ ninebot/UdpLink.java     5012/5013、选网、心跳、4s 掉线
│  │  ├─ ninebot/Heartbeat.java   心跳包构造/回应校验
│  │  ├─ media/…                  H.264 Annex-B、解码预览、静态图编码
│  │  ├─ ui/PreviewView.java      等比绘制 + drawnRect（触摸换算）
│  │  └─ diag/LogBook.java        4000 行环形日志
│  └─ res/
│     ├─ layout/activity_main.xml    三页 + 底部导航
│     ├─ layout/activity_ble_test.xml 手动连接页
│     ├─ drawable-nodpi/loading.png  「画面加载中」底图（848×480）
│     └─ values/strings.xml          教程、提示、文案
├─ docs/                          协议取证与实施记录
├─ gradle/ · gradlew · build.gradle.kts · settings.gradle.kts
└─ README.md
```

配套文档：

| 文档 | 内容 |
| --- | --- |
| `docs/01-可行性评估与开发计划.md` | 早期可行性、直通/转码路线、里程碑 |
| `docs/02-v0.2-使用与测试说明.md` | 使用教程、界面、故障表、v0.5.1/v0.6.0 变更 |
| `docs/03-v0.3-日志与使用教程.md` | 日志结构、排错 |
| `docs/04-投屏通道取证与BLE方案.md` | 蓝牙取证、官方双通道 |
| `docs/05-九号投屏蓝牙协议取证报告.md` | BLE GATT/AA55/空包根因 |
| `docs/06-九号BLE导航协议实证报告.md` | Encryption2、K0/K1、PRE_COMM/AUTH、0x71 导航命令 |

---

## 8. 构建、安装与使用

### 8.1 构建

环境：Android Studio（AGP 8.x）、JDK 17/21、Android SDK 34+。

```bash
# 用 Android Studio 打开仓库根目录即可；命令行构建：
export ANDROID_HOME="$HOME/Android/Sdk"   # 改成你的 SDK 路径
./gradlew :app:assembleDebug --console=plain --no-daemon
```

也可以用 Android Studio 自带的 JDK（`JAVA_HOME` 指向其 `jbr` 目录）。

产物：`app/build/outputs/apk/debug/app-debug.apk`。

> 注意：工程是 `-source 11`，不要使用 Java 14+ 的 switch 表达式；`cmd //c` 在 MSYS/Git Bash 下不可用，直接用 `./gradlew`。

### 8.1.1 配置自己的车（必做）

仓库里没有任何真实凭据，三种值都要从**你自己的车/账号**获取：

| 值 | 怎么拿 | 示例 |
| --- | --- | --- |
| BLE MAC | 手机蓝牙扫描，广播名是序列号的那台车 | `AA:BB:CC:11:22:33` |
| 序列号（SN） | 车架号 / BLE 广播名，14 个字符 | `2PDEA000000000` |
| `blue_secret` | 你自己车辆的 BLE 密钥，需要从**你自己的设备**上获取；本仓库不提供导出工具或步骤 | 16 个字符，示例 `0011223344556677` |
| 仪表 Wi-Fi 名称（SSID） | 仪表进入投屏页后手机 Wi-Fi 列表里新出现的热点，通常是 `DIRECT-` 开头；也可能是随车说明书里的固定热点名 | `DIRECT-XXXXXXXX` |
| 仪表 Wi-Fi 密码 | 随车说明书 / 仪表投屏页提示；部分车型固定为 8 位数字 | `<P2P_PASSWORD>` |

填法：首次打开 CarNine 会弹出**不可跳过**的「先填写车辆信息」，五项全部填对点「保存并继续」后才会进入主界面；也可以在「手动连接」页随时修改这五项。保存后主界面「开始投屏」会自动使用：先走 Wi-Fi Direct 建组，连不上再用这里的 SSID/密码直接加入仪表热点。

> 不要把填好的 `shared_prefs`、日志、抓包提交到仓库；`blue_secret` 等同于你车的 BLE 钥匙，教程截图与演示视频里同样不要出现真实值。

### 8.1.2 签名 release（可选）

在仓库根目录新建 `keystore.properties`（已被 `.gitignore` 忽略）：

```properties
storeFile=/absolute/path/to/your.p12
storePassword=******
keyAlias=your_alias
keyPassword=******
```

然后 `./gradlew :app:assembleRelease`，产物在 `app/build/outputs/apk/release/`。没有该文件时 release 走未签名构建，不影响 debug。

### 8.2 使用（1.0.0 起一键）

1. **先确保没有其他应用占用仪表 BLE**：九号出行 App 与本项目只能有一个占用车辆蓝牙连接，投屏前请让该 App 处于关闭状态（必要时在系统设置里强制停止）；
2. 首次打开 CarNine 先按提示填写车辆信息（BLE MAC/SN/blue_secret + 仪表 Wi-Fi SSID/密码），保存后才能开始；
3. 打开 CarNine →「连接」页：IP 保持 `192.168.1.1`（连上仪表 P2P 后会自动换用组主 IP）、帧率 20 → 点「开始投屏」；
4. CarNine 自动完成：BLE 握手 → 仪表切导航页 → 加入仪表 Wi-Fi Direct → 拉起 Car+ → 推流；
5. 手机会先跳到 CarLife，再自动回到 CarNine 的「CarLife 画面」页；仪表先显示「CarNine 画面加载中」，随后切到手机画面；
6. 在小窗里点/拖可操控手机，仪表同步变化；点「停止」会结束导航并退出 P2P 组，仪表回到原界面。

> 调试：连接页还有「手动连接」入口，可单独验证 BLE 握手、导航帧与 P2P 连接，日志更细。

### 8.3 排错

| 现象 | 可能原因 | 处理 |
| --- | --- | --- |
| 一直 `等待 Car+ 端口…` | Car+ 没被拉起 / 版本不匹配 | 手动打开一次 Car+ 再试；确认 `com.oplus.ocar` 存在 |
| `手机端拒绝本次会话` | Car+ 版本行为变化 | 发日志；尝试重启 Car+ |
| 握手完成但仪表黑屏 | BLE 没连上 / Wi-Fi Direct 没连上，视频包走了移动数据 | 看日志有无 `BLE 自举完成` 与 `仪表 P2P 已连接，组主 …`；缺哪个就到「手动连接」页单独验证 |
| 只有占位图 | CarLife 没出帧 | 看日志有无 `视频帧 #N`；15s 会重连 |
| 小窗黑屏、日志有帧 | 预览解码问题 | 发 `H264Decoder` 相关日志 |
| 触摸无效 | 未出帧（`videoStarted=false`）或点在黑边 | 等首帧后再点；点在画面区域内 |
| 闪退 | 见 `Android/data/com.github.carnine/files/crash-*.txt` | 发该文件 |

---

## 9. 已知问题与限制

1. **BLE 自举已内置（0.8.0）**：车机使用 NUS 服务（写 `6e400002-b5a3`、通知 `6e400003-b5a3`），`autoConnect=true` 即可连接。0.8.0 已把「BLE 握手 → 0x71 导航开始 → Wi-Fi Direct 组主 IP」并入主流程。**限制**：官方 App 与 CarNine 不能同时占用仪表 BLE，投屏前必须先让九号出行 App 释放车辆蓝牙连接；仪表固件不同，`0x71` 语义可能不同（见 `docs/07` §7）。
2. **依赖 Car+ 版本**：CarLife 的 17 步握手、AES 逐 body 加密、`65544` 实际画布都随 Car+ 版本可能变化；已遇到 `MD_PHONE_ELIGIBLE false`、只出一帧等问题，靠抓包/日志逐步修。
3. **只支持 848×480@20 的仪表**：不做转码；Car+ 若协商出别的尺寸只能提示。
4. **无音频**：MEDIA/TTS/VR 只连接不转发（仪表是否有音频通道尚未确认）。
5. **触摸只做基础单指事件**：DOWN/MOVE/UP；没有长按、双击、多指、按键事件（CarLife 协议还有 key event 消息）。
6. **小窗预览有额外开销**：只在「CarLife 画面」页可见时解码；但 848×480@20 的软解 + 每帧 Bitmap 拷贝仍有 CPU 成本。
7. **网络绑定是启发式**：同网段优先，找不到就退 Wi-Fi，再退默认网络；Wi-Fi Direct 场景下 `192.168.1.1` 不一定可达。
8. **硬编码较多**：60s 超时、15s 重连、1.2s 回跳、帧率列表等都在代码里，未做设置页持久化。
9. **进程存活**：国产 ROM 的省电策略可能杀死前台服务；未做白名单引导。
10. **无自动化测试**：协议层（Packetizer/H264/Heartbeat/Proof）缺单元测试，回归靠真机日志。

---

## 10. 参考资料与致谢

- **OcarPlay**：CarLife HU 七通道、握手、AES、`98341` 语义的逆向参考；本项目 CarLife 协议栈的直接来源之一是 **CarLocal**（单机回环 HU）。
- **CarWithin**：iOS `TDSCarKit` 的九号 UDP 20 字节头、分片、心跳与发送节奏。
- **OPPO CarLife+ 逆向**：`com.baidu.carlife.oppo` 8.6.x 的通道/握手/触摸注入链路，仅作互操作研究参考。
- **NinebotEnhance**：BLE 导航 `0x71` 命令与 `DynamicDevice` 反射调用的早期观察。
- **[segway-ninebot-ble-cli](https://codeberg.org/NootNooot/segway-ninebot-ble-cli)**：Ninebot Encryption2 的 Python 参考实现（K0/K1、CTR+CBC-MAC），Apache-2.0；本项目的 `NbCrypto` 与其算法一一对应。

> 上述项目的代码/二进制未随本仓库分发；`References/`、`work/` 中的 APK、抓包、App 数据仅保存在作者本地。

## 11. 免责声明

> 一句话版本：**个人学习研究项目，非官方、未获授权、不分发官方代码或凭据；作者请求不要商用。**

### 11.1 非官方、未获授权

CarNine 是一个独立、非官方的第三方项目，由个人开发者出于学习与技术研究目的开发和维护，**未获得九号（Ninebot / Segway）、OPPO、百度 CarLife 的授权、许可、认可或背书**，与上述公司及其关联方不存在隶属、合作、代理或赞助关系。文中出现的「九号」「Ninebot」「Segway」「CarLife」「Car+」等名称仅用于说明互操作对象，相关商标、产品名称与标识归各自所有者。

### 11.2 信息来源与边界

本项目涉及的私有通信协议信息，来自对**自有设备**的本机回环观察与互操作研究。本项目**不包含、不分发、不修改**任何官方 App 的代码、二进制文件或用户凭据；`blue_secret`、BLE MAC、仪表 Wi-Fi 密码等敏感信息不在本仓库中提供，也不提供获取工具或步骤，需使用者从自己的设备获取。本项目**不对官方服务进行绕过访问**（不破解付费内容、不改动账号、不伪造授权），也不用于批量破解、账号盗用或其他违法活动。

### 11.3 使用范围与作者请求

本项目及配套文档仅供个人学习、研究与技术评估使用。**作者同时表达明确的个人立场与请求：请不要用于商业用途**——包括把本项目作为商业产品或服务的一部分分发、销售、运营，或面向客户做收费部署。

> 这一条是**作者的请求与立场，不是许可证的附加条件**。按 Apache-2.0，你有权商用；作者只是不希望你这么做。两者关系见 [§12 许可证](#12-许可证)。

### 11.4 风险自负

本项目按「现状」（AS IS）提供，不附带任何明示或默示的担保，包括但不限于适销性、特定用途适用性或不侵权。使用本项目可能导致车辆仪表异常、蓝牙/Wi-Fi 功能冲突、官方 App 账号异常或保修争议等后果。使用前请自行完成合规评估（当地关于车辆改装、无线电发射与逆向工程的规定），并自行承担由此产生的全部后果与责任；作者不对因使用、修改或分发本项目而产生的任何直接或间接损失承担责任。

### 11.5 声明能做什么，不能做什么

以上条款的作用是表明作者的主观状态——个人研究、非官方、无商业获利意图、不鼓励他人违法使用，也没有冒充任何官方产品。**它不能消除法律风险，也不能替代行为约束本身**：真正降低风险的是不以商业目的分发 APK、不公开真实凭据、不把项目包装成「官方替代品」。

---

## 12. 许可证

本项目以 **Apache License 2.0** 发布，全文见 [`LICENSE`](LICENSE)；第三方组件与参考项目的归属见 [`NOTICE`](NOTICE)。

**Apache-2.0 授予的权利（许可证条款，具有法律效力）：**

- 你可以自由使用、修改、分发本项目，**包括商业用途**，只需保留版权与许可声明、注明修改，并保留 `NOTICE` 中的归属信息；
- 本项目按「现状」提供，不附带任何担保（对应 Apache-2.0 第 7、8 条）；
- 若你以专利诉讼方式指控本项目或其贡献者，你依第 3 条获得的专利授权随即终止。

**关于「请勿商用」的说明（作者立场，不是许可证条款）：**

[§11.3](#113-使用范围与作者请求) 中的「请不要用于商业用途」是作者的个人请求与价值立场，不属于 Apache-2.0 的附加限制。Apache-2.0 是 OSI 认可的开源许可证，其第 2 条明确授予包括商业目的在内的著作权许可；任何超出该许可证的限制都不构成授权条件的一部分。

| 文本 | 是否允许商用 | 效力 |
| --- | --- | --- |
| `LICENSE`（Apache-2.0） | 允许 | 法律条款，约束授权方与被授权方 |
| `README` §11.3 的请求 | 请求不要 | 道义与社区约定，不改变许可证授予的权利 |

也就是说：**能不能商用由 Apache-2.0 决定（能）；作者希不希望由 §11.3 表达（不希望）。** 若你计划商用，请自行完成商标、专利、车辆与无线电合规评估——风险由你承担，而不是由许可证禁止。
