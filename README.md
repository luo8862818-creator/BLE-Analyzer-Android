# VS 蓝牙分析器

Android 原生 Kotlin / Jetpack Compose 应用。通过手机蓝牙扫描 **SC02** 和 **SM02** 广播。SC02 支持 V1.8 的普通传感广播、报警广播和 Windows 模拟广播。SM02 支持 V1.0.5 第 2 章的传感广播解析、实时展示、协议调试和导出。

## 构建与测试

使用 Android Studio 打开本目录并完成 Gradle 同步。工程使用 Gradle Wrapper 9.6.0、Android SDK 37，Gradle 构建进程使用项目声明的 JDK 25。最低运行版本为 Android 7.0（API 24）。

在 Windows PowerShell 中使用 Gradle Wrapper 构建并运行单元测试。

```powershell
.\gradlew.bat :app:assembleDebug :app:testDebugUnitTest
```

APK 位于 `app/build/outputs/apk/debug/app-debug.apk`，单元测试报告位于 `app/build/reports/tests/testDebugUnitTest/index.html`。单元测试覆盖 SC02 和 SM02 样本、协议识别、字段范围、缺失字节、RSSI 排序、同名地址隔离、超时、历史和 CSV。

连接测试手机后，可使用 `.\gradlew.bat :app:connectedDebugAndroidTest` 运行 Android 测试。实时页、协议调试页和 JSON 导出测试使用 SC02 和 SM02 的样本广播。

## 使用与权限

1. 打开蓝牙，在设备列表点 **开始扫描**。Android 12 及以上授予附近设备的扫描权限。Android 10～11 授予精确位置权限，Android 7～9 授予粗略位置权限。Android 11 及以下还需开启系统定位服务。
2. 在列表中按蓝牙地址选中一台设备。收到普通传感广播时更新数据，收到报警广播时显示报警类型及报文携带的字段。RSSI 和最近接收时间随当前设备的广播更新。连续 10 秒没有传感数据时清空传感数值，即使仍收到报警广播。停止监听同样清空数值。前台扫描会定期重建，目标设备或发现页的 SC02 连续 15 秒没有新广播时会提前重试。**重新扫描**可以手动重建扫描。进入后台会停止扫描，返回前台后恢复之前启动的扫描。
3. **历史设备**显示本次会话中当前未收到广播的设备。设备类型和 **只显示可解析** 筛选会在切页和重启后保留。从实时页打开 **调试**，可切换 **解析详情**、**原始数据** 和 **数据记录**。解析详情跟随最新收到的包，以包序号和接收时间标记更新，并注明 Android 返回的尾部补零。原始数据页和复制操作保留 Android 返回的完整字节。点开一条记录后会停留在该包，点 **跟随最新** 恢复自动更新。默认在内存中保留最近 200 条当前设备的广播，重新选择设备时开始新的记录。
4. 在调试页复制当前显示的 RAW HEX，或通过系统文件保存器导出当前设备的 CSV、JSON 记录。导出内容以点击导出时的缓存为准。

应用读取 `ScanResult.device.address` 来区分本次扫描会话中的设备，蓝牙隐私地址可能随时间变化。Android 12 及以上使用 `neverForLocation`，系统可能会过滤某些信标。[Android 蓝牙权限说明](https://developer.android.com/develop/connectivity/bluetooth/bt-permissions)

## SM02 V1.0.5

“只显示可解析”识别带唯一 VS 厂商段 `56 53`、协议号 `0x01` 和 Data Type `0x03` 的 SM02。实时页按 Android 蓝牙地址更新选中设备，显示电量、在离位状态、BCG 指标和模式相关字段。协议 MAC 显示在设备信息页，实时体征在 10 秒内没有新的可解析广播时清空。

Data Type 位于载荷的 Byte 0，后续 16 字节为 Data Value。调试页列出 Data 索引、广播绝对偏移、HEX、位域和换算过程。短包和未知类型保留在历史中供调试。SM02 CSV 追加 `data_type`、`payload_offset` 和 `fields_json` 列，JSON 记录包含 Data Type 和字段评估。

仓储模式的 Data[16] 按 `raw × 10 + 2000` 换算成 mV。性能和省电模式的 Data[16] 表示 HRV 数据质量。仓储模式下 Data[11]～Data[15] 仅按报文值展示，并标明有效性待确认。固件号显示为代号，高位为 1 的时区编码保留原字节，等待负时区编码和固件版本映射确认。SM02 功能范围为广播接收。

## SC02 已知协议差异

| SC02 协议号 | 字段长度合计 | V1.8 声明长度 |
| --- | ---: | ---: |
| 0x02 | 15 字节 | 16 字节 |
| 0x03 | 17 字节 | 18 字节 |

普通传感广播按字段表中的零基偏移解码，温湿度使用 Custom Data Byte 6～7。实际长度符合字段长度合计或文档声明值时，均可解码已定义字段。额外字节保留在原始数据中并提示文档差异。其他长度会报长度异常，只有字节齐全的字段可计算。

V1.8 第 1.4 节的报警服务数据以 `16 53 43` 开头。报警协议 0x01 携带部分传感字段和跌倒指标，报警协议 0x02 携带报警标志、跌倒指标及保留字段。调试页和导出会标明广播类型，因为报警 0x02 和普通传感 0x02 使用不同的字段偏移。

## 真机核对

在手机附近开启 SC02，选中对应地址，从协议调试页复制 RAW HEX，并按实际协议号比对 Custom Data 与逐字段计算。若附近有两台同名设备，核对设备切换前后历史中的蓝牙地址。暂停目标设备广播可核对接收超时。

唤醒 SM02 后，在 nRF Connect 的扫描页采集原始广播 HEX。回到 App 按 Android 蓝牙地址选设备，在“调试 → 原始数据”中比对 VS 厂商段、协议号和 Data Type。以 Data Type 的绝对偏移为起点，逐项核对 Data[1]～Data[16]。切换到另一台同名 SM02，核对两台设备的实时值和历史地址。让目标模组停止广播 10 秒，检查实时值清空和历史保留。

连接真机后，可通过 ADB 安装调试 APK。

```powershell
adb install -r app/build/outputs/apk/debug/app-debug.apk
```
