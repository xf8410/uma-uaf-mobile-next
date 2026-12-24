package com.xf8410.uaf
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
/** 决策渲染纯逻辑单测：相谈位置提示 / CE 标注 / 运气如实渲染
 *  （无三笔账不编、不拿 CE 冒充期望分）/ 终局帧。 */
class DecisionTextTest {
    @Test fun positionHintAxes() {
        assertEquals("点训练页从左第1个按钮（速）", DecisionText.positionHint("速"))
        assertEquals("点训练页从左第5个按钮（智）", DecisionText.positionHint("智"))
        assertEquals("点「休息」按钮", DecisionText.positionHint("休息"))
        assertEquals("点「出行」按钮", DecisionText.positionHint("出行"))
        assertEquals("点「比赛」按钮", DecisionText.positionHint("比赛"))
        assertEquals("点「保健室」治病", DecisionText.positionHint("治病"))
    }
    @Test fun positionHintXiangtanFirst() {
        val hint = DecisionText.positionHint("速 相谈:蓝->红")
        assertTrue(hint.contains("先点相谈（蓝->红）"))
        assertTrue(hint.contains("从左第1个"))
        val hint2 = DecisionText.positionHint("根 相谈:全黄")
        assertTrue(hint2.contains("先点相谈（全黄）"))
        assertTrue(hint2.contains("从左第4个"))
    }
    private fun decision(source: String, luck: String): JSONObject = JSONObject(
        """{"type":"decision","turn":32,"scenario":"uaf","decision_kind":"train",
        "action_index":0,"score":41000.0,
        "candidate_scores":[41000.0,40500.0,40000.0],
        "candidate_descriptions":["速 相谈:蓝->红","休息","智"],
        "candidate_n":8192,
        "scenario_extra":{"source":"$source","distilled_active":true,"luck":$luck}}""")
    @Test fun topFiveLabelsCeDiff() {
        val text = DecisionText.topFive(decision("race-apex", "null"))
        assertTrue(text.contains("CE差"))
        assertTrue(text.contains("非期望分差"))
        assertTrue(text.contains("【首选】"))
        assertTrue(text.contains("只有 3 个候选"))
    }
    @Test fun luckLinesHonestNoFabrication() {
        val extra = decision("race-apex",
            """{"p90_prob":0.42,"luck_z":1.25,"quit_status":"Ok"}""")
            .optJSONObject("scenario_extra")
        val text = DecisionText.luckLines(extra)
        assertTrue(text.contains("冲高分概率 42.0%"))
        assertTrue(text.contains("luck_z 1.25"))
        assertTrue(text.contains("期望终局分/三笔账暂无"))
        assertTrue(text.contains("不拿 CE 分冒充"))
    }
    @Test fun luckLinesHandTierAndMissing() {
        val hand = decision("uaf-heuristic", "null").optJSONObject("scenario_extra")
        assertTrue(DecisionText.luckLines(hand).contains("手写档"))
        val missing = decision("race-apex", "null").optJSONObject("scenario_extra")
        assertTrue(DecisionText.luckLines(missing).contains("运气分暂无"))
    }
    @Test fun renderDecisionAndFinalAndError() {
        val text = DecisionText.render(decision("race-apex", "null").toString())
        assertTrue(text.contains("推荐：速 相谈:蓝->红（T32）"))
        assertTrue(text.contains("蒸馏头：已启用"))
        val fin = DecisionText.render(
            """{"type":"final","turn":77,"scenario":"uaf","accepted":true}""")
        assertTrue(fin.contains("终局帧已收到"))
        val err = DecisionText.render(
            """{"type":"error","scenario":"uaf","message":"UAF 帧不齐全"}""")
        assertTrue(err.contains("决策失败：UAF 帧不齐全"))
        assertTrue(err.contains("不拿样本帧/默认账本冒充"))
    }
    @Test fun panelColumnsColorLevelHeads() {
        val frame = """{"baseGame":{"scenarioId":7,"turn":32,"vital":80,"maxVital":100,
            "motivation":3,"skillPt":10,"fiveStatus":[300,200,150,100,100]},
            "uaf_trainingColor":[1,1,2,2,3],
            "uaf_trainingLevel":[20,20,20,20,20,15,15,15,15,15,10,10,10,10,10],
            "uaf_buffNum":[2,0,1],"uaf_xiangtanRemain":2,
            "lianghua_outgoingUsed":0,"lianghua_outgoingStage":0,
            "uaf_winHistory":[${"0,".repeat(74)}0],
            "personDistribution":[[0,102],[103],[111],[],[]]}"""
        val cols = PanelData.columns(frame)
        assertEquals("蓝", cols[0].color); assertEquals(20, cols[0].level)
        assertEquals(2, cols[0].heads)
        assertEquals("红", cols[2].color); assertEquals(15, cols[2].level)
        assertEquals("黄", cols[4].color); assertEquals(10, cols[4].level)
        val board = PanelData.board(frame, null)
        assertTrue(board.contains("三色总等级：蓝100 红75 黄50"))
        assertTrue(board.contains("相谈剩余 2 次"))
    }
}
