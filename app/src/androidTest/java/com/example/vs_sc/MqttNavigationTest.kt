package com.example.vs_sc

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MqttNavigationTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test
    fun opensIndependentMqttPageAndReturnsToDeviceDiscovery() {
        compose.onNodeWithText("SC02/SM02 蓝牙设备").assertIsDisplayed()
        compose.onNodeWithText("实时数据").assertIsDisplayed()
        compose.onNodeWithText("调试").assertIsDisplayed()
        compose.onNodeWithText("MQTT").performClick()
        compose.onNodeWithText("MQTT 数据转发").assertIsDisplayed()
        compose.onNodeWithText("请先选择设备").assertIsDisplayed()
        compose.onNodeWithText("设备").performClick()
        compose.onNodeWithText("SC02/SM02 蓝牙设备").assertIsDisplayed()
    }

    @Test
    fun keepsParseableFilterWhenLeavingTheDevicePage() {
        val filter = compose.onNodeWithText("只显示可解析")
        val initial = filter.fetchSemanticsNode().config[SemanticsProperties.ToggleableState]
        filter.performClick()
        val changed = filter.fetchSemanticsNode().config[SemanticsProperties.ToggleableState]
        assertNotEquals(initial, changed)
        compose.onNodeWithText("MQTT").performClick()
        compose.onNodeWithText("设备").performClick()
        assertEquals(changed, filter.fetchSemanticsNode().config[SemanticsProperties.ToggleableState])
        filter.performClick()
    }

    @Test
    fun opensLiveDashboardWithoutSelectingADevice() {
        compose.onNodeWithText("实时数据").performClick()
        compose.onNodeWithText("全部设备").assertIsDisplayed()
        compose.onNodeWithText("暂未收到设备广播").assertIsDisplayed()
        compose.onNodeWithText("设备").performClick()
        compose.onNodeWithText("SC02/SM02 蓝牙设备").assertIsDisplayed()
    }
}
