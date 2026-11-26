# 安全说明

## 不要提交的内容

- 车辆 BLE MAC、序列号（广播名）、`blue_secret`
- 抓包（btsnoop/HCI）、官方 App 私有数据、账号信息
- 含 SSID/IP/设备标识的完整日志
- keystore、`local.properties`、`secrets.properties`

`blue_secret` 等同于车辆的 BLE 钥匙：拿到 MAC + SN + secret 的人，在车辆附近即可完成 AUTH 并推送导航帧。

## 报告问题

如果发现会导致密钥/个人信息泄露、或可被远程滥用的问题，请通过 GitHub Security Advisory（私密）联系维护者，不要在公开 issue 里贴日志或密钥。

## 使用边界

本项目只做协议互操作研究：不修改、不破解、不分发官方 App 的代码或凭据，不对官方服务进行绕过访问；不分发官方固件或 APK。请在遵守当地法律与厂商条款的前提下使用。
