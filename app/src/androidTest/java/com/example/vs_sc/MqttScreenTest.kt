package com.example.vs_sc

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.vs_sc.data.mqtt.DEFAULT_MQTT_TOPIC
import com.example.vs_sc.data.mqtt.MqttBroker
import com.example.vs_sc.data.mqtt.MqttConnection
import com.example.vs_sc.data.mqtt.MqttForwarding
import com.example.vs_sc.data.mqtt.MqttStatus
import com.example.vs_sc.data.mqtt.MqttTargets
import com.example.vs_sc.domain.DiscoveredDevice
import com.example.vs_sc.ui.mqtt.MqttForwardScreen
import com.example.vs_sc.ui.theme.Vs_scTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MqttScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun requiresSelectedDeviceBeforeConnecting() {
        compose.setContent {
            Vs_scTheme {
                MqttForwardScreen(
                    emptyList(), MqttConnection(null), { _, _, _ -> error("No device") }, {},
                    false, MqttForwarding(), {}, DEFAULT_MQTT_TOPIC, { error("No edit") }, selectDevice = { _, _ -> },
                )
            }
        }
        compose.onNodeWithText("请先选择设备").assertIsDisplayed()
        compose.onNodeWithText("连接服务器").assertIsNotEnabled()
        compose.onNodeWithContentDescription("自动转发广播数据").assertIsNotEnabled()
    }

    @Test
    fun validatesMissingAddressInline() {
        val device = DiscoveredDevice("48:52:01:00:06:3D", "SC02", -56, 0, 1, null, null)
        compose.setContent {
            Vs_scTheme {
                MqttForwardScreen(
                    listOf(device), MqttConnection(null), { _, _, _ -> error("Invalid address") }, {},
                    true, MqttForwarding(MqttTargets(sc02 = device.address)), {}, DEFAULT_MQTT_TOPIC, { error("No edit") },
                    selectDevice = { _, _ -> },
                )
            }
        }
        compose.onNodeWithText(device.address).assertIsDisplayed()
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("连接服务器"))
        compose.onNodeWithText("连接服务器").performClick()
        compose.onNodeWithText("请输入服务器地址").assertIsDisplayed()
    }

    @Test
    fun showsSavedBrokerAsDisconnectedOnLaunch() {
        val saved = MqttConnection(MqttBroker.parse("mqtt://127.0.0.1:1884"))
        compose.setContent {
            Vs_scTheme {
                MqttForwardScreen(
                    emptyList(), saved, { _, _, _ -> }, {}, false, MqttForwarding(), {}, DEFAULT_MQTT_TOPIC, { error("No edit") },
                    selectDevice = { _, _ -> },
                )
            }
        }
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("未连接"))
        compose.onNodeWithText("未连接").assertIsDisplayed()
    }

    @Test
    fun editsPublishTopicWhileConnectedAndForwarding() {
        val device = DiscoveredDevice("48:52:01:00:06:3D", "SC02", -56, 0, 1, null, null)
        val connection = MqttConnection(MqttBroker.parse("127.0.0.1"), MqttStatus.CONNECTED)
        compose.setContent {
            Vs_scTheme {
                var topic by remember { mutableStateOf(DEFAULT_MQTT_TOPIC) }
                MqttForwardScreen(
                    listOf(device), connection, { _, _, _ -> }, {}, true,
                    MqttForwarding(MqttTargets(sc02 = device.address), enabled = true), {}, topic, { topic = it; null },
                    selectDevice = { _, _ -> },
                )
            }
        }
        compose.onNode(hasScrollAction()).performScrollToNode(hasContentDescription("自动转发广播数据"))
        compose.onNodeWithContentDescription("自动转发广播数据").assertIsEnabled()
        compose.onNode(hasScrollAction()).performScrollToNode(hasText(DEFAULT_MQTT_TOPIC))
        compose.onNodeWithText(DEFAULT_MQTT_TOPIC).assertIsDisplayed()
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("修改主题"))
        compose.onNodeWithText("修改主题").performClick()
        val topic = "team/ble/broadcast"
        compose.onNode(hasSetTextAction() and hasText(DEFAULT_MQTT_TOPIC)).performTextReplacement(topic)
        compose.onNodeWithText("保存").performClick()
        compose.onNode(hasScrollAction()).performScrollToNode(hasText(topic))
        compose.onNodeWithText(topic).assertIsDisplayed()
    }

    @Test
    fun selectsBothTypesByAddressAndKeepsTheNewSessionOff() {
        val sc02 = DiscoveredDevice("48:52:01:00:06:3D", "SC02", -56, 0, 1, null, null)
        val sm02 = DiscoveredDevice("C4:D1:04:00:00:7D", "SM02", -65, 0, 1, null, null)
        val other = sm02.copy(address = "C4:D1:04:00:00:7E", rssi = -82)
        val connection = MqttConnection(MqttBroker.parse("127.0.0.1"), MqttStatus.CONNECTED)
        compose.setContent {
            Vs_scTheme {
                var forwarding by remember { mutableStateOf(MqttForwarding(MqttTargets(sc02 = sc02.address), enabled = true)) }
                MqttForwardScreen(
                    listOf(sc02, sm02, other), connection, { _, _, _ -> }, {}, true, forwarding, {},
                    DEFAULT_MQTT_TOPIC, { null }, selectDevice = { type, address ->
                        check(type == "SM02")
                        forwarding = MqttForwarding(forwarding.targets.copy(sm02 = address))
                    },
                )
            }
        }
        compose.onNodeWithText("选择 SM02").performClick()
        compose.onNodeWithText(sc02.address, useUnmergedTree = true).assertExists()
        compose.onNodeWithText(sm02.address).performClick()
        compose.onNodeWithText(sc02.address).assertIsDisplayed()
        compose.onNodeWithText(sm02.address).assertIsDisplayed()
        compose.onNodeWithText(other.address).assertDoesNotExist()
        val enable = hasContentDescription("自动转发广播数据")
        compose.onNode(hasScrollAction()).performScrollToNode(enable)
        compose.onNode(enable).assertIsEnabled().assertIsOff()
    }
}
