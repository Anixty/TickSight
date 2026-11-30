package net.anixty.ticksight.server

import net.anixty.ticksight.agent.CallRecorder

internal class CallProfile(
    val targetLabel: String,
    private val full: Boolean,
    private val layers: RecordingLayers
) {
    private var settings = ServerSettings
    private fun limitsFor(s: ServerSettingsData): CallRecorder.Limits {
        val total = s.recordingMemoryLimitMiB * 1_048_576L
        return CallRecorder.Limits(s.callTraceTickLimitMs * 1_000_000L, if (full) -1 else s.callTraceMaxRepeats,
            s.callTraceHardTickLimitMs * 1_000_000L, total - layers.chunkBudgetBytes(total, locations = false, calls = true),
            s.callTraceHeapReserveMiB * 1_048_576L)
    }
    private var limits = limitsFor(settings)
    val limitMs get() = settings.callTraceTickLimitMs
    val maxRepeats get() = limits.maxRepeats()
    val hardLimitMs get() = settings.callTraceHardTickLimitMs
    val memoryLimitMiB get() = settings.recordingMemoryLimitMiB
    val memoryLimitBytes get() = limits.memoryBytes()
    val heapReserveMiB get() = settings.callTraceHeapReserveMiB
    private val recorder = CallRecorder(limits)
    private val label = targetLabel
    var cutoff: CallTraceReport.Cutoff? = null
        private set

    fun activate() = recorder.activate()
    fun use(agent: net.anixty.ticksight.agent.PreparedAgent) = recorder.use(agent)
    fun freeze() = recorder.freeze()
    fun beginServerTick() {
        if (recorder.hasExceededLimit()) return
        val next = ServerSettings
        if (next !== settings) {
            limits = limitsFor(next)
            settings = next
        }
        recorder.beginServerTick(limits)
    }
    fun beginTarget(tick: Int, targetId: Int): Boolean = recorder.beginTarget(targetId, tick)
    fun endTarget() = recorder.endTarget()
    fun canRecord(): Boolean = !recorder.hasExceededLimit()
    fun lateClasses() = recorder.lateClasses().coverage()

    fun endServerTick(tick: Int): Boolean {
        val elapsed = recorder.endServerTick()
        val stop = recorder.stopInformation() ?: return false
        cutoff = CallTraceReport.Cutoff(
            tick, elapsed, stop.reason(), stop.elapsedNanos(), stop.limit(),
            stop.reservedBytes(), stop.heapAvailableBytes()
        )
        return true
    }

    fun report(): CallTraceReport {
        val result = recorder.result()
        val targets = result.targets().mapValues { (_, ticks) ->
            ticks.associate { tick ->
                tick.number() to object : AbstractList<CallTraceReport.Call>() {
                    override val size: Int get() = tick.calls().size
                    override fun get(index: Int): CallTraceReport.Call {
                        val call = tick.calls()[index]
                        return CallTraceReport.Call(
                            call.parent(), call.method(), call.count(), call.elapsedNanos(),
                            call.untracedCalls(), call.untracedNanos()
                        )
                    }
                }
            }
        }
        return CallTraceReport(
            target = label,
            limitMs = limitMs,
            methods = result.methods().map { CallTraceReport.Method(it.className(), it.name(), it.descriptor()) },
            cutoff = cutoff,
            skippedClasses = result.skippedClasses(),
            skippedMethods = result.skippedMethods(),
            maxRepeats = maxRepeats,
            objectTicks = targets,
            hardLimitMs = hardLimitMs,
            memoryLimitMiB = memoryLimitMiB,
            memoryLimitBytes = memoryLimitBytes,
            heapReserveMiB = heapReserveMiB,
            reservedBytes = recorder.reservedBytes(),
            lateClasses = lateClasses()
        )
    }

}
