# SM02 实时数据与 MQTT 优化验收

2026-12-10 · Android Debug · V2163A（Android 14）

## 架构和变更

应用使用一套 Android BLE Scanner。回调记录广播原始字节和时钟，随后向有界解析、录制和 MQTT 队列投递。解析通过 `PacketPipeline` 顺序更新 `ScanSession`，MQTT 通过已有的 Paho 客户端提交原始广播。

| 优先级 | 基线问题 | 本次处理 |
| --- | --- | --- |
| 高 | MQTT 只绑定实时页当前地址，无法并行转发 SC02 和 SM02 | MQTT 页可分别选定一台 SC02 和一台 SM02。按选中的 Android 蓝牙地址转发，组合变更后清除待发布广播并关闭转发，需重新开启。 |
| 高 | MQTT 发布任务只处理特定异常，意外异常可能终止发送协程 | 捕获单次编码和发布异常，释放任务、记录失败原因，继续处理后续广播。协程取消按取消语义传播。 |
| 高 | 新 SM02 广播无法解码时，实时主卡仍可引用上一条成功解析的数据 | 主卡只展示与最新广播对应的有效传感数据。广播过期、停止或缺少有效值时显示相应状态。 |
| 中 | SM02 使用明细列表，接收等待与字段有效性难以扫描 | 按设备状态、BCG、HRV／血压分卡，把心率作为主指标，简化无效值文案。低于解码器门限 35 时提示信号质量偏低。 |
| 中 | 页面状态约每 500 ms 发布一次，诊断缺少 UI 和 MQTT 各阶段延迟 | 实时状态发布周期调整到 150 ms，发现列表、诊断和扫描维护维持各自的约 500 ms 节奏。增加 BLE 回调到 UI 状态，以及 MQTT 入队、合并、排队、编码、调用和客户端回调的分段统计。 |

仓储模式显示按协议计算的电压，性能和省电模式显示 HRV 数据质量。设备信息页保留固件代号、协议 MAC、时区、工作模式、时间同步和睡眠阶段。协议调试和导出保留报文细节、字段状态及绝对偏移。

MQTT 保留现有 Topic、自定义 Topic 配置、`usbmac`、`device[].mac/rssi/adv/blename`、QoS 0 和 Retain false。隔离订阅端已解析双设备消息中的两个 `device` 对象。客户端完成计数来自 Paho 回调，Broker 收到的报文通过测试订阅或回环读包单独核对。PR #1 尚未合并，设备组合变更后的手动启用行为已在本地实现并回归验证。[GitHub PR #1](https://github.com/luo8862818-creator/BLE-Analyzer-Android/pull/1)

### 主要文件

| 文件 | 变更 |
| --- | --- |
| `ui/Sm02LiveDashboard.kt`、`ui/LiveDataScreen.kt`、`ui/Glyph.kt` | Compose 卡片、当前广播筛选、状态栏和指标图标 |
| `data/mqtt/MqttForwarder.kt`、`MqttPayload.kt`、`MqttClientManager.kt` | 按地址过滤、有界聚合、连接隔离、失败恢复和统计 |
| `ui/mqtt/MqttForwardScreen.kt`、`ui/AnalyzerApp.kt`、`ui/AnalyzerViewModel.kt` | 转发选择、导航、刷新节奏和生命周期联动 |
| `data/ble/BleScanScope.kt`、`BleScanner.kt`、`domain/ScanSession.kt` | 同一扫描实例接收已选地址的无名称包，并在 MQTT 页更新发现列表 |
| `domain/PacketMetrics.kt`、`ui/AnalyzerDiagnostics.kt`、`ui/PerformancePanel.kt` | UI 更新延迟和 MQTT 分段诊断 |

## 实际录制回放

使用 V2163A 上两份已有 BLE JSONL 录制。每份按广播中的类型和设备地址分组，取记录最多的一台 SC02 与一台 SM02，截取两台设备共同出现的时间范围。按 Android 回调单调时钟离线回放，每条广播最多配对一次。

| 录制规模 | 双设备重叠时长 | SC02 / SM02 广播 | SC02 到最近 SM02 的时间差 P50 / P95 / 最大 | 100 ms 成功配对 | MQTT 消息数 |
| --- | ---: | ---: | ---: | ---: | ---: |
| 3,562 条 Android 回调 | 85.800 s | 10 / 20 | 62.762 / 740.981 / 740.981 ms | 7 对 | 23 |
| 7,118 条 Android 回调 | 60.708 s | 23 / 66 | 278.759 / 2,928.777 / 4,264.405 ms | 8 对 | 81 |

已配对的间隔 P95 分别为 85.102 和 73.115 ms。保留 100 ms 窗口，超时即发单设备消息。这个结果反映两份录制的 Android 回调间隔，配对率随设备广播周期、模式及无线环境变化。

## 自动化及负载

离线构建 `testDebugUnitTest`、`assembleDebug`、`assembleDebugAndroidTest`，54 项 JVM 单元测试通过。覆盖 SM02 协议边界、SC02 回归、空广播和原始透传、双设备窗口、切换、停用、断线重连以及异常后续发。三档用 SC02 和 SM02 样本交替注入，解析与转发并行，由本机隔离 MQTT 回环端点读包。

| 输入包/秒 | 接收 / 入队 / 解析 | 解析队列峰值 | 解析等待 P95 | 解析耗时 P95 | MQTT 提交 / 完成的广播数 | 合并消息 | MQTT 峰值 |
| --- | --- | ---: | ---: | ---: | --- | ---: | ---: |
| 200 | 200 / 200 / 200 | 4 | 0.192 ms | 0.380 ms | 200 / 200 | 100 | 2 |
| 400 | 400 / 400 / 400 | 1 | 0.158 ms | 0.327 ms | 400 / 400 | 200 | 2 |
| 1,000 | 1,000 / 1,000 / 1,000 | 3 | 0.237 ms | 0.236 ms | 1,000 / 1,000 | 500 | 6 |

本轮三档解析溢出、MQTT 繁忙和发布失败均为 0。合并等待 P95 为 6.035、3.298、2.011 ms，提交到客户端完成 P95 为 0.583、0.447、0.391 ms。交替注入实验的全部消息均配对，真实录制的配对率见上一节。完整的 P50、P95 和最大值见 [JVM 测试记录](app/build/test-results/testDebugUnitTest/TEST-com.example.vs_sc.MqttForwarderTest.xml)。

## 真机与待验证

| 事项 | 结果 |
| --- | --- |
| SM02 实际 BLE 与实时页面 | V2163A 从附近 SM02 收到并解析真实广播，核对接收时间、设备状态、心率、BCG、HRV、收缩压和舒张压，并打开设备信息核对协议 MAC。[首屏](build/sm02-v2163a.png) · [下滑后](build/sm02-v2163a-hrv.png) |
| SC02 实际发现 | 最终版扫描时出现 1 台 SC02 和 1 台 SM02。从历史设备可以打开 SC02 实时页，温湿度卡片正常显示。复查窗口内 SC02 未恢复接收，实时读数尚未核对。 |
| Android MQTT 发布 | V2163A 经 USB 回环向隔离 Broker 发送样本原始广播。单设备隔离和 SC02 + SM02 单消息双对象均由订阅端确认。 |
| Android Compose 自动化 | V2163A 上测试用 Activity 启动等待未完成，结束该次测试后改为直接在真机操作并核对实际界面。 |
| 30 / 60 分钟与双模组实况 | 本轮验证覆盖短时 SM02 实况及两份真实广播回放。当前版本的 30／60 分钟扫描、同场双模组到 Broker 的连续运行及生产 Broker 兼容性仍待专项复测。 |
| 射频丢包与扫描兼容性 | BLE 沿用 LOW_LATENCY、ALL_MATCHES、reportDelay 0 及 Android 的 `neverForLocation` 权限配置。尚无发送端序号或同步外部抓包来量化空中丢包，其他 Android 版本的兼容性仍待验证。 |
| 研发口径 | 固件代号、负时区编码及仓储模式体征有效性仍按现有解码器标注，待协议方确认。 |

最终 Debug APK 已保留数据安装到 V2163A，并通过 `apksigner verify`。SHA-256 为 `2887F88CF7534761D3854FAD8B8704196AE1CB56F775083661A56F41C92141A8`。[Debug APK](app/build/outputs/apk/debug/app-debug.apk)
