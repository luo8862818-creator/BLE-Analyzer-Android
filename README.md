# VS 蓝牙分析器

Android 原生 Kotlin / Jetpack Compose 应用。通过手机蓝牙扫描 **SC02** 和 **SM02** 广播。SC02 支持 V1.8 的普通传感广播、报警广播和 Windows 模拟广播。SM02 支持发现、选择和原始广播调试。

## 构建与测试

使用 Android Studio 打开本目录并完成 Gradle 同步。工程使用 Gradle Wrapper 9.6.0、Android SDK 37，Gradle 构建进程使用项目声明的 JDK 25。最低运行版本为 Android 7.0（API 24）。

在 Windows PowerShell 中使用 Gradle Wrapper 构建并运行单元测试。

```powershell
.\gradlew.bat :app:assembleDebug :app:testDebugUnitTest
```

APK 位于 `app/build/outputs/apk/debug/app-debug.apk`，单元测试报告位于 `app/build/reports/tests/testDebugUnitTest/index.html`。单元测试覆盖需求中的完整 SC02 报文、0x03 新增字段、无效值、AD 和 Custom Data 长度错误、SM02、RSSI 排序、同名地址隔离、超时、历史和 CSV。

连接目标测试设备后，可使用 `.\gradlew.bat :app:connectedDebugAndroidTest` 运行 Android 测试。实时页、协议调试页和 JSON 导出测试使用需求中的 SC02 样本。

## 使用与权限

1. 打开蓝牙，在设备列表点 **开始扫描**。Android 12 及以上授予附近设备的扫描权限。Android 10～11 授予精确位置权限，Android 7～9 授予粗略位置权限。Android 11 及以下还需开启系统定位服务。
2. 在列表中按蓝牙地址选中一台设备。收到普通传感广播时更新数据，收到报警广播时显示报警类型及报文携带的字段。RSSI 和最近接收时间随当前设备的广播更新。连续 10 秒没有传感数据时清空传感数值，即使仍收到报警广播。停止监听同样清空数值。前台扫描会定期重建，目标设备或发现页的 SC02 连续 15 秒没有新广播时会提前重试。**重新扫描**可以手动重建扫描。进入后台会停止扫描，返回前台后恢复之前启动的扫描。
3. **历史设备**显示本次会话中当前未收到广播的设备。设备类型和 **只显示可解析** 筛选会在切页和重启后保留。从实时页打开 **调试**，可切换 **解析详情**、**原始数据** 和 **数据记录**。解析详情跟随最新收到的包，以包序号和接收时间标记更新，并注明 Android 返回的尾部补零。原始数据页和复制操作保留 Android 返回的完整字节。点开一条记录后会停留在该包，点 **跟随最新** 恢复自动更新。默认在内存中保留最近 200 条当前设备的广播，重新选择设备时开始新的记录。
4. 在调试页复制当前显示的 RAW HEX，或通过系统文件保存器导出当前设备的 CSV、JSON 记录。导出内容以点击导出时的缓存为准。

应用读取 `ScanResult.device.address` 来区分本次扫描会话中的设备，蓝牙隐私地址可能随时间变化。Android 12 及以上使用 `neverForLocation`，系统可能会过滤某些信标。[Android 蓝牙权限说明](https://developer.android.com/develop/connectivity/bluetooth/bt-permissions)

## 已知协议差异

| SC02 协议号 | 字段长度合计 | V1.8 声明长度 |
| --- | ---: | ---: |
| 0x02 | 15 字节 | 16 字节 |
| 0x03 | 17 字节 | 18 字节 |

普通传感广播按字段表中的零基偏移解码，温湿度使用 Custom Data Byte 6～7。实际长度符合字段长度合计或文档声明值时，均可解码已定义字段。额外字节保留在原始数据中并提示文档差异。其他长度会报长度异常，只有字节齐全的字段可计算。

V1.8 第 1.4 节的报警服务数据以 `16 53 43` 开头。报警协议 0x01 携带部分传感字段和跌倒指标，报警协议 0x02 携带报警标志、跌倒指标及保留字段。调试页和导出会标明广播类型，因为报警 0x02 和普通传感 0x02 使用不同的字段偏移。

## 真机核对

在手机附近开启 SC02，选中对应地址，从协议调试页复制 RAW HEX，并按实际协议号比对 Custom Data 与逐字段计算。若附近有两台同名设备，核对设备切换前后历史中的蓝牙地址。暂停目标设备广播可核对接收超时。

连接真机后，可通过 ADB 安装调试 APK。

```powershell
adb install -r app/build/outputs/apk/debug/app-debug.apk
```
