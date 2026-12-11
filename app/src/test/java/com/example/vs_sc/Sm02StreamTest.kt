package com.example.vs_sc

import com.example.vs_sc.data.protocol.FieldStatus
import com.example.vs_sc.data.protocol.Sm02Series
import com.example.vs_sc.data.protocol.Sm02StreamDecoder
import com.example.vs_sc.data.protocol.Sm02StreamPacket
import com.example.vs_sc.domain.Sm02Sequence
import com.example.vs_sc.domain.Sm02Stream
import com.example.vs_sc.domain.WAVEFORM_GAP
import org.junit.Assert.*
import org.junit.Test

class Sm02StreamTest {
    @Test fun decodesDocumentedTypesAndRejectsMalformedWaveforms() {
        val heart = decode(1, 255, 0x12, 0x34, 0xFF, 0xFE) as Sm02StreamPacket.Samples
        assertEquals(Sm02Series.HEART, heart.series)
        assertEquals(255, heart.sequence)
        assertArrayEquals(intArrayOf(0x1234, 0xFFFE), heart.values)
        val acceleration = decode(2, 2, 0xFC, 0xFF, 0xFE, 0, 1, 0, 2) as Sm02StreamPacket.Samples
        assertEquals(-4, acceleration.temperature)
        assertArrayEquals(intArrayOf(-2, 1, 2), acceleration.values)
        val withoutTemperature = decode(2, 0x14, 0xFF, 0xF5, 0xFF, 0xFD, 0xFC, 0) as Sm02StreamPacket.Samples
        assertNull(withoutTemperature.temperature)
        assertArrayEquals(intArrayOf(-11, -3, -1024), withoutTemperature.values)
        assertEquals(Sm02StreamPacket.Battery(90, 3010), decode(3, 90, 0x0B, 0xC2))
        assertEquals(Sm02StreamPacket.Battery(null, null), decode(3, 255, 255, 255))
        assertEquals(Sm02Series.BREATHING, (decode(4, 0, 0, 203) as Sm02StreamPacket.Samples).series)
        assertEquals(Sm02Series.MOVEMENT, (decode(5, 1, 0, 16) as Sm02StreamPacket.Samples).series)
        assertTrue(decode(1, 0, 1) is Sm02StreamPacket.Rejected)
        assertTrue(decode(2, 0, 2, 0, 1) is Sm02StreamPacket.Rejected)
        assertTrue(decode(0x44, 0) is Sm02StreamPacket.Rejected)
        assertTrue(Sm02StreamDecoder.decode(byteArrayOf(4, 5, 1)) is Sm02StreamPacket.Rejected)
        assertArrayEquals(byteArrayOf(0xE2.toByte(), 1, 1), Sm02StreamDecoder.requestInfo())
        assertArrayEquals(byteArrayOf(0xE2.toByte(), 2, 5, 1), Sm02StreamDecoder.setWaveform(true))
        assertArrayEquals(byteArrayOf(0xE2.toByte(), 2, 5, 0), Sm02StreamDecoder.setWaveform(false))
    }

    @Test fun algorithmsKeepAhiSeparateFromMetricsAndHandleEarlierFirmware() {
        val base = intArrayOf(2, 72, 66, 16, 82, 80, 44, 3, 255, 255, 3, 2, 1, 8, 2, 0xF6, 76, 118, 2, 1)
        val result = decode(6, *base, 0, 18, 0x03, 0x70, 1, 2, 92, 1, 0) as Sm02StreamPacket.Algorithm
        assertEquals("66 bpm", result.fields["心率"]?.value)
        assertEquals("255", result.fields["心率信号波动强度"]?.value)
        assertEquals("118 mmHg", result.fields["收缩压"]?.value)
        assertEquals("76 mmHg", result.fields["舒张压"]?.value)
        assertEquals("-10 ℃", result.fields["加速度传感器温度"]?.value)
        assertEquals("侧倒（竖立）", result.fields["设备放置状态"]?.value)
        assertEquals("呼吸", result.fields["呼吸状态"]?.value)
        val event = checkNotNull(result.ahi)
        assertEquals(listOf(1, 18, 2, 92, 1, 880),
            listOf(event.type, event.durationSeconds, event.state, event.confidence, event.parameterType, event.parameter))
        assertNull((decode(6, *base) as Sm02StreamPacket.Algorithm).ahi)
        assertNull((decode(6, *base, 0, 18, 0, 0, 1) as Sm02StreamPacket.Algorithm).ahi)
        val invalid = base.copyOf().apply { this[2] = 255; this[16] = 254 }
        val fields = (decode(6, *invalid) as Sm02StreamPacket.Algorithm).fields
        assertEquals(FieldStatus.INVALID, fields["心率"]?.status)
        assertEquals(FieldStatus.NOT_SUPPORTED, fields["舒张压"]?.status)
    }

    @Test fun windowsRemainIndependentAndDetectWrapAndGaps() {
        val sequence = Sm02Sequence()
        for (number in listOf(254, 255, 0)) assertEquals(0, sequence.accept(number))
        assertEquals(2, sequence.accept(3))
        assertNull(sequence.accept(3))
        assertNull(sequence.accept(2))
        assertEquals(2L, sequence.missing)

        val one = Sm02Stream()
        val two = Sm02Stream()
        one.setWaveform(true)
        one.accept(decode(1, 255, 0, 50), 1, 1)
        one.accept(decode(1, 1, 0, 52), 2, 2)
        one.accept(decode(4, 7, 0, 8), 2, 2)
        two.accept(decode(1, 3, 0, 80), 1, 1)
        assertEquals(listOf(50, WAVEFORM_GAP, 52), one.snapshot().heart.samples)
        assertEquals(listOf(8), one.snapshot().breathing.samples)
        assertEquals(listOf(80), two.snapshot().heart.samples)
        one.setWaveform(false)
        assertEquals(listOf(50, WAVEFORM_GAP, 52), one.snapshot().heart.samples)
        one.resetSession()
        one.setWaveform(true)
        one.accept(decode(1, 34, 0, 60), 3, 3)
        assertEquals(1L, one.snapshot().heart.missingPackets)
        assertEquals(listOf(50, WAVEFORM_GAP, 52, WAVEFORM_GAP, 60), one.snapshot().heart.samples)
    }

    private fun decode(type: Int, vararg payload: Int): Sm02StreamPacket =
        Sm02StreamDecoder.decode(byteArrayOf(type.toByte(), payload.size.toByte()) +
            payload.map(Int::toByte).toByteArray())
}
