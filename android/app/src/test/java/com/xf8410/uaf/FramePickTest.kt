package com.xf8410.uaf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
/** 双目录最新帧选择/去重纯逻辑单测（CI testDebugUnitTest 跑，本地不跑克隆仓代码）。 */
class FramePickTest {
    private fun meta(name: String, mtime: Long, pri: Int) =
        FrameMeta("/x/$name", name, mtime, 100, pri, if (pri == 0) "hachimi/uaf" else "Download/uma_so/uaf")
    @Test fun priorityDirWinsWithinWindow() {
        val ordered = FramePick.order(listOf(
            meta("frame-t40-1.json", 10_000, 1),
            meta("frame-t40-1.json", 9_500, 0)))
        assertEquals(0, ordered.first().priority)
    }
    @Test fun newestOutsideWindowWinsOverStalePriorityDir() {
        val ordered = FramePick.order(listOf(
            meta("frame-t41-1.json", 20_000, 1),
            meta("frame-t40-1.json", 10_000, 0)))
        assertEquals("frame-t41-1.json", ordered.first().name)
    }
    @Test fun sameMtimePriorityDirFirst() {
        val ordered = FramePick.order(listOf(
            meta("frame-t40-1.json", 10_000, 1),
            meta("frame-t40-1.json", 10_000, 0)))
        assertEquals(0, ordered.first().priority)
    }
    @Test fun mirrorContentDeduped() {
        val seen = SeenDigests()
        assertTrue(seen.offer("abc"))
        assertFalse(seen.offer("abc"))
        assertTrue(seen.offer("def"))
    }
    @Test fun seenCapEvictsOldest() {
        val seen = SeenDigests(cap = 2)
        seen.offer("a"); seen.offer("b"); seen.offer("c")
        assertTrue(seen.offer("a"))
        assertFalse(seen.offer("c"))
    }
    @Test fun candidateNames() {
        assertTrue(FrameNames.isCandidate("frame-t40-1.json"))
        assertTrue(FrameNames.isCandidate("game6356_turn40.json"))
        assertTrue(FrameNames.isCandidate("latest.json"))
        assertFalse(FrameNames.isCandidate("config.json"))
        assertFalse(FrameNames.isCandidate(".frame-t40-1.json"))
        assertFalse(FrameNames.isCandidate("frame-t40-1.tmp"))
    }
}
