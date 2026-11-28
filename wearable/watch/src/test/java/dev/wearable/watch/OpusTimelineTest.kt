package dev.wearable.watch

import org.junit.Assert.assertEquals
import org.junit.Test

class OpusTimelineTest {
    @Test
    fun fullSegmentContainsTenSecondsOfPackets() {
        assertEquals(10_000L, OpusTimeline.durationMs(500))
    }

    @Test
    fun partialSegmentUsesStoredPacketCount() {
        assertEquals(9_060L, OpusTimeline.durationMs(453))
    }

    @Test(expected = IllegalArgumentException::class)
    fun emptySegmentHasNoDuration() {
        OpusTimeline.durationMs(0)
    }
}