# VS 蓝牙分析器

Android 原生 Kotlin / Jetpack Compose 应用。通过手机蓝牙同时扫描 **SC02** 和 **SM02**，在实时页按设备查看指标。SC02 支持 V1.8 的普通传感广播、报警广播和 Windows 广播格式。SM02 支持 V1.0.5 传感广播和 BCG GATT 通知。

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
2. 在设备列表勾选要监控的地址，每个型号最多选一台。更换同型号设备会替换该型号的选择。点 **查看实时数据** 查看已选设备的 RSSI、最近广播、状态和当前测量值。已选地址在切页和重扫时保留，关闭类型过滤后仍可扫描已选地址。进入后台会停止扫描并断开 GATT，返回前台会恢复之前启动的扫描。
3. **历史设备**显示本次会话中当前离线的设备。设备类型和 **只显示可解析** 筛选会在切页和重启后保留。从实时卡片的 **高级信息 → 协议调试** 可查看对应设备的解析详情、原始数据和数据记录。每台已选设备默认各保留最近 200 条广播，切换调试视图可以继续访问另一台设备的记录。
4. 在调试页复制当前显示的 RAW HEX，或通过系统文件保存器导出当前设备的 CSV、JSON 记录。导出内容以点击导出时的缓存为准。
5. **MQTT** 使用设备列表中的选择。连上 Broker 后开启 **自动转发广播数据**。两台设备的广播同时在队列中就绪时合成一条消息，其余广播立即单发。更改设备选择后需重新开启。

应用读取 `ScanResult.device.address` 来区分本次扫描会话中的设备，蓝牙隐私地址可能随时间变化。Android 12 及以上使用 `neverForLocation`，系统可能会过滤某些信标。[Android 蓝牙权限说明](https://developer.android.com/develop/connectivity/bluetooth/bt-permissions)

## SM02 V1.0.5

“只显示可解析”识别带唯一 VS 厂商段 `56 53`、协议号 `0x01` 和 Data Type `0x03` 的 SM02。实时页按型号和 Android 蓝牙地址更新各台设备，显示电量、在位状态和 BCG 指标。协议 MAC 与广播时区在卡片的高级信息中查看。

Data Type 位于载荷的 Byte 0，后续 16 字节为 Data Value。调试页列出 Data 索引、广播绝对偏移、HEX、位域和换算过程。短包和未知类型保留在历史中供调试。SM02 CSV 追加 `data_type`、`payload_offset` 和 `fields_json` 列，JSON 记录包含 Data Type 和字段评估。

仓储模式的 Data[16] 按 `raw × 10 + 2000` 换算成 mV。性能和省电模式的 Data[16] 表示 HRV 数据质量。仓储模式的体征会标注有效性待确认。时区以有符号字节按每单位 15 分钟换算，固件号显示为代号。

点 SM02 卡片上的 **连接 SM02**，Android 12 及以上在需要时请求附近设备连接权限。GATT 初始化完成后点 **开启波形**，分别查看心率和呼吸波形。只有收到实际通知才会出现曲线。断开后保留最近一段波形及当前会话中的 AHI 事件。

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
