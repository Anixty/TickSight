package net.anixty.ticksight.server

import kotlinx.serialization.Serializable

/** Index zero is report tick 1. A negative offset marks a tick whose start was not observed. */
@Serializable
data class TickTimeline @JvmOverloads constructor(
    val epochMillis: Long,
    val offsetsMillis: LongArray,
    // Ordinary modes observe the loader PRE callback through entry to POST. Missing endpoints use -1.
    val elapsedNanos: LongArray? = null,
    val selectedObjectNanos: LongArray? = null
)

/** Owned by one recording; the server thread records only actual server tick start hooks. */
internal class TickStartRecorder {
    private var originNanos = 0L
    private var epochMillis = 0L
    private var hasOrigin = false
    private var offsets = LongArray(32) { -1L }
    private var elapsed: LongArray? = null
    private var selected: LongArray? = null
    private var observedPre = false
    private var boundTick = 0
    private var objectDepth = 0
    private var covered = 0L
    private var pending = false
    private var pendingWallMillis = 0L
    private var pendingNanos = 0L
    private var frozen = false

    val observingWindow: Boolean get() = observedPre

    fun beginTick(wallMillis: Long, monotonicNanos: Long) {
        if (frozen) return
        pendingWallMillis = wallMillis
        pendingNanos = monotonicNanos
        pending = true
        observedPre = true
        boundTick = 0
        covered = 0
    }

    fun bind(tick: Int) {
        if (!pending || frozen) return
        record(tick, pendingWallMillis, pendingNanos)
        boundTick = tick
        pending = false
    }

    fun enterObject() { objectDepth++ }

    fun leaveObject(started: Long, ended: Long) {
        if (--objectDepth == 0 && observedPre) {
            // Inner timings remain inclusive in their own rows. Only the outer span joins the window.
            val duration = minOf(ended - started, ended - pendingNanos)
            if (duration > 0) covered += duration
        }
    }

    fun finishTick(tick: Int, ended: Long) {
        if (!observedPre || frozen) return
        observedPre = false
        bind(tick)
        val duration = ended - pendingNanos
        if (boundTick != tick || tick <= 0 || duration < 0) return
        val index = tick - 1
        val windows = elapsed ?: LongArray(offsets.size) { -1L }.also { elapsed = it }
        if (windows[index] >= 0) return
        val objects = selected ?: LongArray(offsets.size) { -1L }.also { selected = it }
        windows[index] = duration
        // An open outer callback has no measured end yet. Preserve the observed wall interval.
        if (objectDepth == 0 && covered in 0..duration) objects[index] = covered
    }

    fun freeze() {
        pending = false
        observedPre = false
        frozen = true
    }

    fun record(tick: Int, wallMillis: Long, monotonicNanos: Long) {
        if (frozen || tick <= 0) return
        if (!hasOrigin) {
            epochMillis = wallMillis
            originNanos = monotonicNanos
            hasOrigin = true
        }
        val index = tick - 1
        if (index >= offsets.size) {
            val oldSize = offsets.size
            offsets = offsets.copyOf(maxOf(tick, oldSize * 2))
            offsets.fill(-1L, oldSize)
            elapsed = elapsed?.copyOf(offsets.size)?.also { it.fill(-1L, oldSize) }
            selected = selected?.copyOf(offsets.size)?.also { it.fill(-1L, oldSize) }
        }
        // Preserve the first hook for a tick; elapsed time is independent of wall-clock adjustments.
        if (offsets[index] < 0) offsets[index] = ((monotonicNanos - originNanos) / 1_000_000L).coerceAtLeast(0L)
    }

    fun snapshot(ticks: Int): TickTimeline? {
        if (!hasOrigin) return null
        fun export(source: LongArray) = source.copyOf(ticks.coerceAtLeast(0)).also {
            if (it.size > source.size) it.fill(-1L, source.size)
        }
        return TickTimeline(epochMillis, export(offsets), elapsed?.let(::export), selected?.let(::export))
    }
}
