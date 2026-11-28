package dev.wearable.watch

internal object RecordingBudget {
    const val MAX_BYTES = 250L * 1024 * 1024
    const val FREE_RESERVE_BYTES = 64L * 1024 * 1024

    fun fitsQuota(usedBytes: Long, partialBytes: Long, incomingBytes: Long): Boolean {
        if (usedBytes < 0 || partialBytes < 0 || incomingBytes < 0) return false
        if (usedBytes > MAX_BYTES || partialBytes > MAX_BYTES - usedBytes) return false
        return incomingBytes <= MAX_BYTES - usedBytes - partialBytes
    }

    fun allows(usedBytes: Long, partialBytes: Long, incomingBytes: Long, availableBytes: Long): Boolean =
        fitsQuota(usedBytes, partialBytes, incomingBytes) &&
            availableBytes > FREE_RESERVE_BYTES + incomingBytes
}