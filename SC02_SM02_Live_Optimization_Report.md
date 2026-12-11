# SC02 与 SM02 实时数据页优化报告

## 页面优化

- 底部实时数据页可以直接打开。按全部设备、仅 SC02、仅 SM02 查看，顶部显示扫描状态、正在接收的设备数量和可展开的接收统计。
- 每台设备有独立的卡片。卡片显示 MAC、RSSI、电量、接收时间和协议状态。通过设备列表进入时，选中的设备排在前面。各卡片的高级信息和事件记录可以折叠，并能打开对应型号和地址的协议调试。
- SC02 展示温湿度、活动、疲劳和压力等指标，当前活动强度明确标为最近 10 秒平均。SC02 0x03 的高级区增加电压和运行时间占比。事件区分别记录活动状态变化、报警广播和电量下降，保留对应数据及确认状态。
- SM02 展示心率、呼吸率、HRV、血压、BCG 质量、产品类型、在位状态和睡眠阶段。GATT 连接状态单独展示。连接后可以开启心率、呼吸两条滚动曲线。断开后保留最近一段曲线和 AHI 事件。

## 数据解析

- 普通 SC02 传感广播继续识别 VS 厂商数据和 0x02、0x03。0x03 电压按 `2 + raw × 0.01 V` 换算。报警服务数据根据独立的报警协议、标志位和跌倒参数处理。扫描范围增加 SC02 报警服务 UUID 来接收未带设备名的报警。
- SM02 传感广播独立匹配 VS 厂商数据、协议 0x01 和 Data Type 0x03。时区按有符号字节换算，Data[16] 随工作模式切换电压或 HRV 质量。厂商协议携带的 MAC 在高级信息中展示，会话以 Android 读到的地址为准。
- 缺失字节保留此前已收到的值和原始更新时间。协议明确标记的无效值显示为 `--`，并说明缺失、无效、超时或无血压功能。超出范围的值与合法的 0 分别处理。未知协议仍保留错误信息和调试记录。
- GATT 通知按 TYPE 和长度独立处理，支持设备信息、心率波形、加速度、电量、呼吸波形、体动和算法结果。真机收到的 TYPE 0x02 部分报文为 73 字节，只含包序号和 12 组 XYZ 采样。解析器兼容这种格式和 V1.0.5 定义的含温度字节格式。AHI 使用独立记录显示类型、时长、状态、可信度、参数类型及参数值。V1.0.5 的 AHI 字段表未给出完整的原始通知样包，当前实现按表中字段顺序及连接协议的高字节在前约定处理，仍需要真实 AHI 通知核对。

## 实时性和设备隔离

- 原流程已把广播入队和解码放在不同线程，但实时展示和记录主要围绕当前选中的一台设备。新流程一次解码后同时更新实时设备状态和原有调试目标历史；切换页面后仍处理扫描范围内的报文。
- 按型号和 MAC 维护每台设备的最新报文、RSSI、字段更新时间和事件。晚到的旧报文进入计数和适用的调试历史，界面保留较新的值。一台设备断开或超时不会影响其他设备。
- 扫描回调保留低延迟、零批量延迟设置。界面每约 100 毫秒合并发布一次，已排队的发布请求会合并，解析仍逐包进行。GATT 使用专用线程，曲线数据用固定大小的窗口发布。延迟沿用单调时钟，墙上时间用于展示。
- 每个字段 10 秒未更新会标记超时。广播状态采用 3 秒暂时未收到、10 秒超时和 30 秒离线阈值。连接状态独立判断。广播解析队列保留容量上限并显示溢出计数。高压下仍可能溢出，系统扫描回调前的漏收也无法从 App 推断。
- SC02 广播不推算真实丢包率。SM02 仅对带序号的连接包按类型统计已观测到的缺包，处理 255 到 0 回绕及可区分的重复和乱序。超过半个序号空间的跳变存在歧义。

## 测试结果

| 检查 | 结果 |
| --- | --- |
| 应用与 Android 测试 APK | 构建通过。 |
| JVM 单元测试 | 63 项通过。覆盖 SC02 0x02/0x03、SM02 广播和连接包、哨兵值、短包和未知协议、同型号多台隔离、跨页更新、恢复接收、事件去重和序号回绕。 |
| 混合广播解析负载 | 以两台 SC02、两台 SM02 的样包分别按 200、400 和 1,000 包/秒输入。三档解析队列均无溢出，1,000 包/秒档的排队 P95 低于 1 ms。此结果来自本机 JVM，手机实测 BLE 速率和帧率需单独测量。 |
| V2163A（Android 14）真实广播 | 实际扫描同时显示过两台 SC02 和多台 SM02，核对了 MAC、RSSI、最近接收时间、型号筛选和在线设备变化。查到真实 SC02 0x02、0x03 的温湿度及 SM02 的产品类型、在位、睡眠阶段与体征状态。最终 APK 一次抽查累计接收 823 包，SC02 344 包、SM02 479 包，解析成功 694 包，另有 129 包被标为解析失败、部分解析或不支持，队列溢出 0，最近处理延迟 7 ms。发现有 SM02 广播使用未支持的 0x00 协议，按实际报文显示错误。 |
| V2163A（Android 14）真实 GATT | 用两台模组分别验证连接、订阅和两条滚动曲线。最终 APK 连接 `C4:D1:06:FF:FF:15` 复测时，两路波形序号缺包和连接解析失败计数均为 0。主动断开后，两条曲线停止更新并保留最后一段。另一台模组尝试连接时返回 GATT 状态 62，应用显示断开状态并提供重新连接。实机截图保存在本地 `build/sm02-live-waveforms-phone.png` 和 `build/sm02-disconnected-phone.png`。 |
| V2163A（Android 14）仪器测试 | 4 项通过，覆盖平台扫描过滤、Android 包环境和设置存储。 |
| Compose 自动化和压力测试 | 真机 Compose 测试在测试 Activity 启动阶段等待未结束，已结束停滞的进程并改用实机操作。尚未完成全部 Compose 用例和手机高频帧率测试。 |
| 需要其他真实报文 | 真实 AHI 事件、SC02 各种报警、不同固件的算法字段值和长时间蓝牙压力测试。 |

## 修改文件

| 路径 | 内容 |
| --- | --- |
| `app/src/main/java/com/example/vs_sc/ui/LiveDashboard.kt` | 双型号卡片、筛选、字段状态、接收统计、事件和曲线。替换旧的 `LiveDataScreen.kt` 和 `Sm02LiveDashboard.kt`。 |
| `app/src/main/java/com/example/vs_sc/ui/AnalyzerApp.kt`、`Glyph.kt`、`ProtocolDebugScreen.kt` | 实时页入口、样式和图标、按设备进入协议调试。 |
| `app/src/main/java/com/example/vs_sc/domain/LiveDevices.kt`、`ScanSession.kt` | 独立合并各台设备字段、维护新鲜度、处理和确认 SC02 事件。 |
| `app/src/main/java/com/example/vs_sc/domain/PacketPipeline.kt`、`ScanDiagnostics.kt`、`ui/AnalyzerViewModel.kt` | 合并 UI 发布请求、采集统计、管理切页和扫描生命周期。 |
| `app/src/main/java/com/example/vs_sc/data/ble/BleScanner.kt`、`Sm02GattClient.kt` | 增加 SC02 报警服务过滤，处理 SM02 GATT 连接、通知及波形开关。 |
| `app/src/main/java/com/example/vs_sc/data/protocol/Sc02Decoder.kt`、`Sm02Decoder.kt`、`Sm02StreamDecoder.kt`、`domain/Sm02Stream.kt` | 哨兵值、时区、连接协议、包序号、滚动缓冲和 AHI 记录。 |
| `app/src/main/AndroidManifest.xml`、`app/src/main/java/com/example/vs_sc/MainActivity.kt` | 增加按需申请的蓝牙连接权限。 |
| `app/src/test/java/com/example/vs_sc/` | 新增 `LiveDevicesTest.kt`、`Sm02StreamTest.kt`，扩展 `PacketPipelineTest.kt` 和 `ProtocolDecoderTest.kt`。 |
| `app/src/androidTest/java/com/example/vs_sc/` | 更新 `AnalyzerInstrumentedTest.kt`、`BleScanFilterTest.kt`、`MqttNavigationTest.kt`。 |
| `README.md` | 更新多设备操作、SM02 连接和手机测试说明。 |

## 最终结论

已在 V2163A 上确认 SC02 和 SM02 真实广播可以同时接收并分别更新。SM02 实际 GATT 连接可收到心率和呼吸波形。混合样包的三档负载测试均无解析队列溢出，手机高频帧率、真实 AHI 和部分固件及报警报文仍待核对。全程使用手机运行 Android 应用。
