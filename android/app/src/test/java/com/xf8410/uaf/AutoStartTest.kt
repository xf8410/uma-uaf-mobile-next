package com.xf8410.uaf
import org.junit.Assert.*
import org.junit.Test
/** 自动拉起纯逻辑单测：UAF status 解析（三种形态）与状态行渲染
 *  （网络真机验）。状态行必须明示 so 3.32.9 待真机冒烟、别用主号，
 *  且开关与 matsuri-on 分开，不假装已通。 */
class AutoStartTest {
    @Test fun parseActiveWithWrittenTotal() {
        val s = SoClient.parseStatus("""{"active":true,"written":42,"last_error":null}""")!!
        assertTrue(s.active); assertEquals(42L, s.written); assertEquals("", s.lastError)
    }
    @Test fun parseWrittenPrimaryPlusDownload() {
        val s = SoClient.parseStatus(
            """{"active":true,"written_primary":10,"written_download":5}""")!!
        assertEquals(15L, s.written)
    }
    @Test fun parseInactiveKeepsLastError() {
        val s = SoClient.parseStatus(
            """{"active":false,"written":0,"last_error":"builder not registered"}""")!!
        assertFalse(s.active); assertEquals("builder not registered", s.lastError)
    }
    @Test fun parseFallbackStatusShapes() {
        val flat = SoClient.parseStatus(
            """{"uaf_active":true,"uaf_written":9,"uaf_last_error":""}""")!!
        assertTrue(flat.active); assertEquals(9L, flat.written)
        val nested = SoClient.parseStatus(
            """{"active":true,"uaf":{"active":false,"written":3,"last_error":"x"}}""")!!
        assertFalse(nested.active); assertEquals(3L, nested.written)
        assertEquals("x", nested.lastError)
    }
    @Test fun parseNoUafFieldReturnsNull() {
        // 通用 /status 无 UAF 字段（疑旧 so）：返回 null，调用方不盲调 /uaf-on。
        assertNull(SoClient.parseStatus("""{"matsuri_active":true,"written":1}"""))
        assertNull(SoClient.parseStatus("not json"))
        assertNull(SoClient.parseStatus(""))
    }
    @Test fun statusLinesExplicitSmokeGap() {
        val active = SoClient.statusLine(SoClient.Probe.Active(7))
        assertTrue(active.contains("/uaf-on")); assertTrue(active.contains("matsuri-on 分开"))
        assertTrue(active.contains("written=7"))
        assertTrue(active.contains("3.32.9 待真机冒烟")); assertTrue(active.contains("别用主号"))
        val waiting = SoClient.statusLine(SoClient.Probe.Waiting("连接被拒"))
        assertTrue(waiting.contains("等待游戏/so")); assertTrue(waiting.contains("连接被拒"))
        assertTrue(waiting.contains("/uaf/status")); assertTrue(waiting.contains("待真机冒烟"))
    }
    @Test fun closeNeverTurnsFrameSwitchOff() {
        // 关闭路径哨兵：SoClient 不得有任何关帧开关的端点常量，
        // 关闭文案必须明示帧开关保持开启、帧继续保存。
        val fields = SoClient::class.java.declaredFields.map { it.name }
        assertTrue(fields.none { it.contains("OFF") })
        assertTrue(SoClient.CLOSE_KEEPS_FRAME_ON.contains("不关 so 帧开关"))
        assertTrue(SoClient.CLOSE_KEEPS_FRAME_ON.contains("帧继续保存"))
    }
    @Test fun endpointsAndGamePackage() {
        assertEquals("jp.co.cygames.umamusume", SoClient.GAME_PACKAGE)
        assertEquals("http://127.0.0.1:18765/uaf-on", SoClient.URL_ON)
        assertEquals("http://127.0.0.1:18765/uaf/status", SoClient.URL_STATUS)
        assertEquals("http://127.0.0.1:18765/status", SoClient.URL_STATUS_FALLBACK)
    }
    @Test fun frameSourceLinesDistinct() {
        val real = FrameSource.realLine(
            "/sdcard/Android/media/jp.co.cygames.umamusume/hachimi/uaf/frame-t32-1.json")
        assertTrue(real.contains("帧来源：真帧 /sdcard/Android/media/"))
        assertTrue(real.endsWith("frame-t32-1.json"))
        val sample = FrameSource.sampleLine("samples/game0_turn31.json")
        assertTrue(sample.contains("样本帧试算（非真机帧）"))
        assertTrue(FrameSource.waitingLine().contains("暂无真帧"))
    }
}
