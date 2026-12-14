package suwayomi.tachidesk.manga.impl.util.source

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Per-source priority gate so background library updates and downloads yield to
 * active interactive user requests (browse, search, details, chapter open, reader).
 */
object SourceGate {
    @PublishedApi
    internal class SourceSlot {
        val foregroundCount = AtomicInteger(0)
        val foregroundSignal = MutableStateFlow(0)
    }

    @PublishedApi
    internal val slots = ConcurrentHashMap<Long, SourceSlot>()

    @PublishedApi
    internal fun acquireForeground(sourceId: Long): SourceSlot {
        val slot = slots.computeIfAbsent(sourceId) { SourceSlot() }
        val count = slot.foregroundCount.incrementAndGet()
        slot.foregroundSignal.value = count
        return slot
    }

    @PublishedApi
    internal fun releaseForeground(slot: SourceSlot) {
        val remaining = slot.foregroundCount.decrementAndGet().coerceAtLeast(0)
        slot.foregroundSignal.value = remaining
    }

    suspend inline fun <T> withForeground(
        sourceId: Long,
        block: () -> T,
    ): T {
        val slot = acquireForeground(sourceId)
        return try {
            block()
        } finally {
            releaseForeground(slot)
        }
    }

    suspend fun awaitBackground(sourceId: Long) {
        val slot = slots[sourceId] ?: return
        if (slot.foregroundCount.get() <= 0) return
        slot.foregroundSignal.first { it <= 0 }
    }

    suspend inline fun <T> withBackground(
        sourceId: Long,
        block: () -> T,
    ): T {
        awaitBackground(sourceId)
        return block()
    }

    internal fun resetForTests() {
        slots.clear()
    }
}
