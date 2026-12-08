package net.anixty.ticksight.server

import net.anixty.ticksight.Props
import java.util.concurrent.locks.LockSupport
import kotlin.math.roundToLong
import kotlin.random.Random

/** Records a server stack and attributes it to the active tick when available. */
class TaggedSampler(
    private val thread: Thread,
    private val serverTraces: TraceMap,
    private val scoped: Boolean = false,
    private val settings: ServerSettingsData? = null
) : Runnable {
    override fun run() {
        val worker = Thread.currentThread()
        while (!worker.isInterrupted) {
            val target = Props.currentTarget.get()
            if (!scoped || target != null) {
                val stack = thread.stackTrace.asList()
                val sampledTarget = Props.currentTarget.get()
                if (target != null && target === sampledTarget) {
                    target.timing.sample(target.index, stack)
                }
                if (!scoped || target != null && target === sampledTarget) {
                    serverTraces.add(stack.asReversed().iterator())
                }
            }

            waitForNextSample(worker)
        }
    }

    internal fun runWithLocations(sampleLocation: () -> Unit) {
        val worker = Thread.currentThread()
        while (!worker.isInterrupted) {
            sampleLocation()
            waitForNextSample(worker)
        }
    }

    private fun waitForNextSample(worker: Thread) {
        val started = System.nanoTime()
        var intervalMs = -1.0
        var deviationMs = -1.0
        var delay = 0L
        while (!worker.isInterrupted) {
            val config = settings ?: ServerSettings
            if (config.traceInterval != intervalMs || config.deviation != deviationMs) {
                intervalMs = config.traceInterval
                deviationMs = config.deviation
                val interval = (intervalMs * NANOS_PER_MILLISECOND).roundToLong()
                val deviation = (deviationMs * NANOS_PER_MILLISECOND).roundToLong().coerceAtMost(interval - 1)
                delay = interval + if (deviation == 0L) 0 else Random.nextLong(-deviation, deviation + 1)
            }
            val remaining = delay - (System.nanoTime() - started)
            if (remaining <= 0) return
            LockSupport.parkNanos(this, remaining)
        }
    }
}
