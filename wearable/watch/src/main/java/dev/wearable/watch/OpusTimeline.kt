package dev.wearable.watch

internal object OpusTimeline {
    const val FRAME_DURATION_MS = 20L

    fun durationMs(packetCount: Int): Long {
        require(packetCount > 0)
        return packetCount * FRAME_DURATION_MS
    }
}