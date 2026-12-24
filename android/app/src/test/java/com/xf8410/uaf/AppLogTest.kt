package com.xf8410.uaf
import org.junit.Assert.*
import org.junit.Test
class AppLogTest {
    @Test fun rotateOnlyWhenFull() {
        assertFalse(LogRotate.shouldRotate(1_999_999, AppLog.MAX_BYTES))
        assertTrue(LogRotate.shouldRotate(2_000_000, AppLog.MAX_BYTES))
    }
    @Test fun pruneKeepsNewest() {
        val names = (1..10).map { "log$it.log" }
        assertEquals(listOf("log8.log","log9.log","log10.log"),
            LogRotate.pruneNames(names, 7))
        assertTrue(LogRotate.pruneNames(names.take(7), 7).isEmpty())
    }
    @Test fun summaryDecision() {
        val s = DecisionSummary.summarize(
            "{\"type\":\"decision\",\"turn\":31,\"action_index\":0," +
            "\"candidate_descriptions\":[\"速\",\"休息\"]," +
            "\"candidate_scores\":[100.0,80.0]}")
        assertTrue(s.contains("T31")); assertTrue(s.contains("首选=速"))
        assertTrue(s.contains("差=20"))
    }
    @Test fun summaryError() {
        assertTrue(DecisionSummary.summarize(
            "{\"type\":\"error\",\"message\":\"缺凉花段\"}").contains("缺凉花段"))
    }
}
