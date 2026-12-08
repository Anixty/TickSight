package net.anixty.ticksight.server

import net.minecraft.ChatFormatting
import net.minecraft.core.BlockPos
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.network.chat.Component
import net.minecraft.resources.ResourceKey
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.Entity
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.entity.TickingBlockEntity
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.material.FluidState
import net.anixty.ticksight.TickSight
import net.anixty.ticksight.agent.PreparedAgent
import net.anixty.ticksight.agent.LocationsCache
import net.anixty.ticksight.Props
import net.anixty.ticksight.net.S2CPacket
import net.anixty.ticksight.util.webLink
import java.util.*
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.nio.file.Path
import kotlin.concurrent.schedule
import kotlin.concurrent.thread
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

inline val StackTraceElement.classMethod
    get() = "${this.className} + ${this.methodName}"

internal data class ProfileDuration(val amount: Int, val inTicks: Boolean = false) {
    val estimatedMillis: Long
        get() = amount.toLong() * if (inTicks) 50L else 1000L
}

class Profiler {
    class TimingData private constructor(
        var time: Long,
        var ticks: Int,
        private val traceClassName: String,
        var name: String = ""
    ) {
        private var sampledTrace: TraceMap? = null
        var traces: TraceMap
            get() = sampledTrace ?: TraceMap(traceClassName).also { sampledTrace = it }
            set(value) { sampledTrace = value }

        constructor(time: Long, ticks: Int, traces: TraceMap, name: String = "") :
            this(time, ticks, traces.className, name) { this.traces = traces }
        internal constructor(target: Class<*>, name: String = "") : this(0, 0, target.name, name)

        internal fun serializedTrace(): ProfilingData.SerializedTraceMap =
            sampledTrace?.let(ProfilingData.SerializedTraceMap::create)
                ?: ProfilingData.SerializedTraceMap(traceClassName, "null", emptyList(), 0)

        var callTargetId: Int? = null
        var peak: Long = 0
            private set
        private var firstTick = 0
        internal var lastTick = 0
            private set
        private var size = 0
        private var times = LongArray(1)
        private var sparseTicks: IntArray? = null
        private var callsThisTick = 0
        private var repeatedCalls: MutableMap<Int, Int>? = null
        private var sampledStacks: MutableMap<Int, TraceMap>? = null

        fun forTick(tick: Int): Int {
            if (size > 0 && tick == lastTick) return size - 1
            if (size == times.size) {
                times = times.copyOf(size * 2)
                sparseTicks = sparseTicks?.copyOf(times.size)
            }
            if (size == 0) {
                firstTick = tick
            } else if (sparseTicks == null && tick != lastTick + 1) {
                sparseTicks = IntArray(times.size) { firstTick + it }
            }
            sparseTicks?.set(size, tick)
            lastTick = tick
            callsThisTick = 0
            return size++
        }

        fun record(index: Int, duration: Long) {
            time += duration
            ticks++
            times[index] += duration
            callsThisTick++
            if (callsThisTick > 1) {
                val calls = repeatedCalls ?: HashMap<Int, Int>().also { repeatedCalls = it }
                calls[index] = callsThisTick
            }
            peak = maxOf(peak, times[index])
        }

        // The sampler owns these maps until it stops and the report reads them.
        fun sample(index: Int, stack: List<StackTraceElement>) {
            val boundary = stack.indexOfLast { it.className == SERVER_LEVEL_CLASS }
            if (boundary <= 0) return
            val frames = stack.subList(0, boundary).asReversed()
            traces.add(frames.iterator())
            val stacks = sampledStacks ?: HashMap<Int, TraceMap>().also { sampledStacks = it }
            stacks.getOrPut(index) { TraceMap() }.add(frames.iterator())
        }

        fun tickHistory(): ProfilingData.TickHistory = ProfilingData.TickHistory(
            firstTick,
            times.copyOf(size),
            sparseTicks?.copyOf(size),
            repeatedCalls.orEmpty(),
            sampledStacks.orEmpty().mapValues { (_, trace) -> ProfilingData.SerializedTraceMap.create(trace) }
        )
    }

    data class BlockTarget @JvmOverloads constructor(val position: BlockPos, val source: Any, val locationKind: String? = null)

    interface TickScope
    class SampleTarget(val timing: TimingData, val index: Int) : TickScope
    private object CallScope : TickScope

    private enum class Phase { QUEUED, INSTALLING, COLLECTING, EXPORTING }

    private class AgentInstallation(val failure: Throwable? = null)

    private class AgentRequest(
        val server: MinecraftServer,
        val owner: ProfileOwner,
        val mode: AgentModes,
        val resume: () -> AgentCommandResult
    ) {
        val deadline = System.nanoTime() + 20_000_000_000L
        @Volatile var cancelled = false
        @Volatile var outcome: AgentAccess.State? = null
    }

    private enum class PreparationPhase { INSTALLING, PREPARED, RESTORING, FAILED }

    private class Preparation(
        val server: MinecraftServer,
        val owner: ProfileOwner,
        val modes: AgentModes,
        val agent: PreparedAgent,
        val schedule: AgentSchedule
    ) {
        var phase = PreparationPhase.INSTALLING
        var restoreRequested = false
        var restoreOwner = owner
        var reminder: AgentReminder? = null
        @Volatile var outcome: AgentInstallation? = null
    }

    private class ProfileRun(
        val server: MinecraftServer,
        val owner: ProfileOwner,
        val duration: ProfileDuration,
        val sample: Boolean,
        val peakMode: Boolean,
        val calls: CallProfile?,
        val area: ProfileArea?,
        val target: ProfileTarget,
        val layers: RecordingLayers,
        val recordLocations: Boolean,
        val preparation: Preparation?,
        val noNewHooks: Boolean
    ) {
        val recipientId = owner.playerId
        var startingTick = server.tickCount
        var firstHistoryTick: Int? = null
        var startedAt: Long = System.currentTimeMillis()
        val entities = HashMap<Entity, TimingData>()
        val blocks = HashMap<ResourceKey<Level>, HashMap<BlockTarget, TimingData>>()
        var nextCallTargetId = 1
        val serverTraces = TraceMap()
        val tickStarts = TickStartRecorder()
        private val recordingBudget get() = ServerSettings.recordingMemoryLimitMiB * 1_048_576L
        private val chunkBudget get() = layers.chunkBudgetBytes(recordingBudget, recordLocations, calls != null)
        val locationBudget get() = recordingBudget.let { it - layers.chunkBudgetBytes(it, locations = true, calls = false) }
        var chunkTelemetry = layers.read(layers.any) { ChunkTelemetryCollector(area, target, layers) { chunkBudget } }
        var timer: Timer? = null
        var sampler: Thread? = null
        var phase = Phase.QUEUED
        @Volatile var finishRequested = false
        var finishReason: String? = null
        var savedReport: Path? = null
        var reportLink: String? = null
        var diagnostics: JsonObject? = null
        var locations: LocationProfile? = null
        @Volatile var captureReleased = false
        @Volatile var installation: AgentInstallation? = null
        val usesAgent get() = calls != null || recordLocations
    }

    // Changed only on the server thread. The report worker receives a stopped run.
    private var run: ProfileRun? = null
    private var agentState: Preparation? = null
    private var pendingAgent: AgentRequest? = null
    private val attaching = AtomicBoolean()
    @Volatile private var jvmStopping = false
    @Volatile private var startupServer: MinecraftServer? = null
    private var integratedCleanup: Thread? = null
    internal val isBusy: Boolean get() = jvmStopping || run != null || pendingAgent != null || agentState?.let {
        it.phase == PreparationPhase.INSTALLING || it.phase == PreparationPhase.RESTORING
    } == true

    internal fun acceptsPreparedMode(mode: AgentModes) = agentState?.let {
        it.phase != PreparationPhase.FAILED && !it.restoreRequested && it.modes.includes(mode)
    } != false

    internal fun isReadyFor(mode: AgentModes) = agentState?.let {
        it.phase == PreparationPhase.PREPARED && !it.restoreRequested && it.modes.includes(mode)
    } == true

    private fun activeAgentMode(): String = when {
        run?.phase != Phase.COLLECTING -> serverText("text.ticksight.agent_no_recording").string
        run?.calls != null -> AgentModes.CALLS.label()
        run?.recordLocations == true -> AgentModes.LOCATIONS.label()
        else -> serverText("text.ticksight.agent_no_recording").string
    }

    private class CacheState(val server: MinecraftServer, val owner: ProfileOwner, val job: LocationsCache) {
        var nextReport = System.nanoTime() + 10_000_000_000L
        var lastTick = System.nanoTime()
        var tickStart = lastTick
        var finished = false
    }

    private var locationsCache: CacheState? = null
    private var cacheRequest: AgentRequest? = null

    private fun cacheStatus(status: LocationsCache.Status) = serverText(
        "text.ticksight.agent_cache_${status.state()}", status.examined(), status.empty(), status.remaining()
    )

    internal fun cacheLocations(server: MinecraftServer, owner: ProfileOwner): AgentCommandResult {
        val active = locationsCache
        if (active?.job?.status()?.state() == "running")
            return AgentCommandResult(cacheStatus(active.job.status()))
        val pending = pendingAgent
        if (pending != null && pending === cacheRequest) return AgentCommandResult(agentStatus())
        val result = withAgent(server, owner, AgentModes.LOCATIONS) {
            val job = LocationsCache.start(MinecraftServer::class.java, configFile.resolveSibling("ticksight-locations.cache"))
            locationsCache = CacheState(server, owner, job)
            AgentCommandResult(cacheStatus(job.status()))
        }
        if (pendingAgent !== pending) cacheRequest = pendingAgent
        return result
    }

    internal fun stopLocationsCache(): AgentCommandResult {
        if (cacheRequest != null && pendingAgent === cacheRequest && cancelAgentRequest())
            return AgentCommandResult(serverText("text.ticksight.agent_attach_cancelled"))
        val active = locationsCache
        if (active?.job?.status()?.state() != "running")
            return AgentCommandResult(serverText("text.ticksight.agent_cache_idle"), false)
        active.job.stop()
        return AgentCommandResult(serverText("text.ticksight.agent_cache_stopping"))
    }

    private fun pollLocationsCache(server: MinecraftServer) {
        val active = locationsCache ?: return
        if (active.server !== server || active.finished) return
        val now = System.nanoTime()
        val tickInterval = now - active.lastTick
        active.lastTick = now
        val settings = ServerSettings
        val maximum = (settings.agentCacheMaxMsPerTick * NANOS_PER_MILLISECOND).toLong()
        val minimum = (settings.agentCacheMinMsPerTick * NANOS_PER_MILLISECOND).toLong()
        val available = if (tickInterval > 52_000_000L) 0 else (50_000_000L - (now - active.tickStart)).coerceAtLeast(0)
        active.job.grant(available.coerceIn(minimum, maximum), maximum, isBusy)
        val status = active.job.status()
        active.finished = status.state() != "running"
        if (active.finished || now - active.nextReport >= 0) {
            active.nextReport = now + 10_000_000_000L
            announce(server, active.owner.playerId, cacheStatus(status), error = status.state() == "failed")
        }
    }

    internal fun agentStatus(): Component {
        val agent = agentInstallationStatus()
        val status = locationsCache?.job?.status() ?: return agent
        return Component.empty().append(agent).append(" ").append(cacheStatus(status))
    }

    private class AgentTransition(val server: MinecraftServer, val schedule: AgentSchedule,
                                  val mode: AgentModes, val restoring: Boolean)

    private fun currentTransition(): AgentTransition? {
        val current = run
        if (current != null && current.phase == Phase.INSTALLING && current.installation == null) {
            current.preparation?.let { state ->
                val mode = if (current.recordLocations) AgentModes.LOCATIONS else AgentModes.CALLS
                return AgentTransition(current.server, state.schedule, mode, state.restoreRequested)
            }
        }
        val state = agentState ?: return null
        if (state.outcome != null || (state.phase != PreparationPhase.INSTALLING && state.phase != PreparationPhase.RESTORING)) return null
        return AgentTransition(state.server, state.schedule, state.modes,
            state.phase == PreparationPhase.RESTORING || state.restoreRequested)
    }

    internal fun stopAgentTransition(server: MinecraftServer): Component {
        if (pendingAgent?.server === server && pendingAgent !== cacheRequest && cancelAgentRequest())
            return serverText("text.ticksight.agent_attach_cancelled")
        val transition = currentTransition()?.takeIf { it.server === server }
            ?: return serverText("text.ticksight.agent_no_transition")
        transition.schedule.work.pause()
        return agentInstallationStatus()
    }

    internal fun resumeAgentTransition(server: MinecraftServer): Component {
        val transition = currentTransition()?.takeIf { it.server === server && it.schedule.work.isPauseRequested }
            ?: return serverText("text.ticksight.agent_no_paused_transition")
        transition.schedule.work.resume()
        return agentInstallationStatus()
    }

    private fun agentInstallationStatus(): Component {
        pendingAgent?.let { return serverText("text.ticksight.agent_status_attaching", it.mode.label()) }
        currentTransition()?.let { transition ->
            val work = transition.schedule.work
            val phase = if (transition.restoring) "restoring" else "installing"
            val status = Component.empty().append(serverText("text.ticksight.agent_status_$phase", transition.mode.label()))
            if (work.isPauseRequested) {
                val key = if (work.isPaused) "agent_transition_paused" else "agent_transition_stopping"
                return status.append(" ").append(serverText("text.ticksight.$key"))
            }
            return status.append(" ").append(serverText("text.ticksight.agent_status_budget", transition.schedule.budgetMs))
        }
        val state = agentState
        if (state != null) {
            val restoringInstall = state.restoreRequested && state.phase == PreparationPhase.INSTALLING
            val phase = if (restoringInstall) "restoring" else state.phase.name.lowercase(Locale.ROOT)
            return serverText("text.ticksight.agent_status_$phase", state.modes.label(), activeAgentMode())
        }
        return serverText("text.ticksight.agent_status_idle")
    }

    internal fun prepareAgent(server: MinecraftServer, owner: ProfileOwner, modes: AgentModes): AgentCommandResult {
        return withAgent(server, owner, modes) { prepareConnectedAgent(server, owner, modes) }
    }

    internal fun prepareOnStart(server: MinecraftServer, modes: AgentModes) {
        val existing = agentState
        if (existing?.server === server && existing.phase == PreparationPhase.PREPARED && existing.modes.includes(modes)) return
        val started = System.nanoTime()
        startupServer = server
        try {
            check(!isBusy && agentState == null) { "Another agent operation is active" }
            check(ServerSettings.recordingMemoryLimitMiB > 0) { "recordingMemoryLimitMiB must be positive" }
            TickSight.LOGGER.info("TickSight startup preparation started: {}", modes.command)
            val attached = AgentAccess.attach { jvmStopping || !server.isRunning }
            if (attached != AgentAccess.State.READY) {
                TickSight.LOGGER.error("Skipping TickSight startup preparation for {}. {}",
                    modes.command, attachError(attached).message.string)
                return
            }
            integratedCleanup?.join()
            installStartupAgent(server, modes)
            TickSight.LOGGER.info("TickSight startup preparation READY: {} ({} ms)", modes.command,
                (System.nanoTime() - started) / 1_000_000L)
        } catch (failure: Exception) {
            if (failure is InterruptedException) Thread.currentThread().interrupt()
            throw startupFailure(modes, failure)
        } catch (failure: LinkageError) {
            throw startupFailure(modes, failure)
        } finally {
            startupServer = null
        }
    }

    private fun startupFailure(modes: AgentModes, cause: Throwable) = IllegalStateException(
        "TickSight could not prepare ${modes.command} during startup. " +
            "Check the cause below, or set agentPrepareOnStart to off in config/ticksight.json.", cause)

    private fun installStartupAgent(server: MinecraftServer, modes: AgentModes) {
        val state = newPreparation(server, ProfileOwner(ProfileOwner.Kind.AUTOMATION, "Server startup"), modes)
        state.agent.installAtStartup(MinecraftServer::class.java, state.schedule.work) { jvmStopping || !server.isRunning }
        state.phase = PreparationPhase.PREPARED
        state.reminder = AgentReminder(ServerSettings.agentReminderIntervalSeconds)
        agentState = state
    }

    internal fun withAgent(
        server: MinecraftServer, owner: ProfileOwner, mode: AgentModes, resume: () -> AgentCommandResult
    ): AgentCommandResult {
        if (jvmStopping) return attachError(AgentAccess.State.CANCELLED)
        if (pendingAgent != null) return AgentCommandResult(serverText("text.ticksight.agent_attach_busy"), false)
        val state = AgentAccess.inspect()
        if (state == AgentAccess.State.READY) return runAgentRequest(resume)
        if (state != AgentAccess.State.ABSENT) return attachError(state)
        if (isBusy) return AgentCommandResult(serverText("text.ticksight.profile_busy"), false)
        if (!attaching.compareAndSet(false, true)) return AgentCommandResult(serverText("text.ticksight.agent_attach_busy"), false)
        val request = AgentRequest(server, owner, mode, resume)
        pendingAgent = request
        try {
            thread(isDaemon = true, name = "TickSight agent attach") {
                try {
                    request.outcome = AgentAccess.attach { request.cancelled || jvmStopping }
                } catch (failure: RuntimeException) {
                    TickSight.LOGGER.error("Could not attach the TickSight agent", failure)
                    request.outcome = AgentAccess.State.FAILED
                } catch (failure: LinkageError) {
                    TickSight.LOGGER.error("Could not attach the TickSight agent", failure)
                    request.outcome = AgentAccess.State.FAILED
                } finally {
                    attaching.set(false)
                }
            }
        } catch (failure: RuntimeException) {
            pendingAgent = null
            attaching.set(false)
            TickSight.LOGGER.error("Could not start the TickSight attach worker", failure)
            return attachError(AgentAccess.State.FAILED)
        }
        return AgentCommandResult(serverText("text.ticksight.agent_status_attaching", mode.label()))
    }

    private fun attachError(state: AgentAccess.State): AgentCommandResult =
        AgentCommandResult(serverText("text.ticksight.agent_attach_${state.name.lowercase(Locale.ROOT)}"), false)

    private fun runAgentRequest(resume: () -> AgentCommandResult): AgentCommandResult = try {
        resume()
    } catch (failure: RuntimeException) {
        TickSight.LOGGER.error("Could not start the TickSight agent command", failure)
        AgentCommandResult(serverText("text.ticksight.agent_start_failed"), false)
    } catch (failure: LinkageError) {
        TickSight.LOGGER.error("Could not start the TickSight agent command", failure)
        AgentCommandResult(serverText("text.ticksight.agent_start_failed"), false)
    }

    private fun pollAgentRequest(server: MinecraftServer) {
        val request = pendingAgent ?: return
        if (request.server !== server) return
        val outcome = request.outcome
        if (outcome == null && System.nanoTime() - request.deadline < 0) return
        if (request === cacheRequest) cacheRequest = null
        pendingAgent = null
        request.cancelled = true
        val result = when (outcome) {
            AgentAccess.State.READY -> runAgentRequest(request.resume)
            null -> AgentCommandResult(serverText("text.ticksight.agent_attach_timeout"), false)
            else -> attachError(outcome)
        }
        announce(server, request.owner.playerId, result.message, error = !result.success)
    }

    private fun cancelAgentRequest(): Boolean {
        val request = pendingAgent ?: return false
        if (request === cacheRequest) cacheRequest = null
        request.cancelled = true
        pendingAgent = null
        return true
    }

    private fun prepareConnectedAgent(server: MinecraftServer, owner: ProfileOwner, modes: AgentModes): AgentCommandResult {
        val existing = agentState
        if (existing != null) {
            return if (existing.modes.includes(modes) &&
                (existing.phase == PreparationPhase.PREPARED || existing.phase == PreparationPhase.INSTALLING)) {
                AgentCommandResult(agentStatus())
            } else {
                AgentCommandResult(serverText("text.ticksight.agent_change_requires_restore", modes.command), false)
            }
        }
        if (run != null) return AgentCommandResult(serverText("text.ticksight.profile_busy"), false)
        if (ServerSettings.recordingMemoryLimitMiB < 1)
            return AgentCommandResult(serverText("text.ticksight.call_trace_bad_budget"), false)
        val state: Preparation
        try {
            state = newPreparation(server, owner, modes)
            agentState = state
        } catch (failure: RuntimeException) {
            TickSight.LOGGER.error("Could not prepare the TickSight agent", failure)
            return AgentCommandResult(serverText("text.ticksight.agent_start_failed"), false)
        } catch (failure: LinkageError) {
            TickSight.LOGGER.error("Could not prepare the TickSight agent", failure)
            return AgentCommandResult(serverText("text.ticksight.agent_start_failed"), false)
        }
        val previousWorld = integratedCleanup
        thread(isDaemon = true, name = "TickSight agent prepare") {
            state.outcome = agentOperation {
                previousWorld?.join()
                state.agent.install(MinecraftServer::class.java, state.schedule.work)
            }
        }
        return AgentCommandResult(serverText("text.ticksight.agent_prepare_started", modes.label()))
    }

    private fun newPreparation(server: MinecraftServer, owner: ProfileOwner, modes: AgentModes): Preparation {
        val agent = PreparedAgent(modes.calls, modes.locations, ServerSettings.recordingMemoryLimitMiB * 1_048_576L)
        val progress = agentProgress(server) { stage ->
            if (stage == "restore") agentState?.restoreOwner ?: owner else owner
        }
        return Preparation(server, owner, modes, agent, AgentSchedule(server, ServerSettings.agentResetTickLag, progress))
    }

    internal fun restorePreparation(server: MinecraftServer, owner: ProfileOwner): AgentCommandResult {
        if (cancelAgentRequest()) return AgentCommandResult(serverText("text.ticksight.agent_attach_cancelled"))
        val state = agentState
        val current = run
        val stoppedWork = currentTransition()?.takeIf { it.server === server && it.schedule.work.isPauseRequested }?.schedule?.work
        if (state == null) return AgentCommandResult(serverText("text.ticksight.agent_status_idle"))
        if (state.server !== server || current != null && current.preparation !== state)
            return AgentCommandResult(serverText("text.ticksight.profile_busy"), false)
        if (state.restoreRequested && state.phase != PreparationPhase.FAILED) {
            stoppedWork?.resume()
            return AgentCommandResult(serverText("text.ticksight.agent_restore_started"))
        }
        state.restoreOwner = owner
        state.restoreRequested = true
        state.reminder = null
        if (current != null && current.phase != Phase.EXPORTING) requestFinish(current, "stopped")
        if (state.phase == PreparationPhase.INSTALLING) state.agent.cancelInstall()
        else if (run == null || current?.captureReleased == true) beginManualRestore(state)
        // Mark installation cancelled before releasing any paused worker into rollback.
        stoppedWork?.resume()
        return AgentCommandResult(serverText("text.ticksight.agent_restore_started"))
    }

    private fun beginManualRestore(state: Preparation) {
        state.phase = PreparationPhase.RESTORING
        state.outcome = null
        thread(isDaemon = true, name = "TickSight agent restore") {
            state.outcome = agentOperation { state.agent.restore() }
        }
    }

    private fun agentOperation(operation: () -> Unit): AgentInstallation = try {
        operation()
        AgentInstallation()
    } catch (failure: RuntimeException) {
        AgentInstallation(failure)
    } catch (failure: LinkageError) {
        AgentInstallation(failure)
    } catch (failure: InternalError) {
        AgentInstallation(failure)
    } catch (failure: InterruptedException) {
        Thread.currentThread().interrupt()
        AgentInstallation(failure)
    }

    private fun pollPreparation(server: MinecraftServer) {
        val state = agentState ?: return
        if (state.server !== server) return
        if (state.restoreRequested && (state.phase == PreparationPhase.PREPARED || state.phase == PreparationPhase.FAILED) &&
            (run == null || run?.captureReleased == true)) beginManualRestore(state)
        if (state.phase != PreparationPhase.PREPARED && state.phase != PreparationPhase.FAILED) state.schedule.tick()
        val outcome = state.outcome
        if (outcome != null) {
            state.outcome = null
            if (state.phase == PreparationPhase.INSTALLING) {
                val failure = outcome.failure
                if (failure != null && failure !is CancellationException) {
                    TickSight.LOGGER.error("Could not prepare the TickSight agent", failure)
                    announce(server, state.owner.playerId, serverText("text.ticksight.agent_start_failed"), error = true)
                }
                if (state.restoreRequested || failure != null) {
                    beginManualRestore(state)
                } else {
                    state.phase = PreparationPhase.PREPARED
                    state.reminder = AgentReminder(ServerSettings.agentReminderIntervalSeconds)
                    announce(server, state.owner.playerId, agentStatus())
                }
            } else if (state.phase == PreparationPhase.RESTORING) {
                if (outcome.failure == null) {
                    agentState = null
                    announce(server, state.restoreOwner.playerId, serverText("text.ticksight.agent_status_idle"))
                } else {
                    state.phase = PreparationPhase.FAILED
                    state.restoreRequested = false
                    TickSight.LOGGER.error("Could not restore the TickSight agent", outcome.failure)
                    announce(server, state.restoreOwner.playerId, serverText("text.ticksight.agent_restore_failed"), error = true)
                }
            }
        }
        if (state.phase == PreparationPhase.PREPARED &&
            state.reminder?.due(System.nanoTime(), ServerSettings.agentReminderIntervalSeconds) == true) {
            announce(server, null, serverText("text.ticksight.agent_reminder", state.modes.label(), activeAgentMode()))
        }
    }

    private fun reportTick(current: ProfileRun): Int {
        val tick = current.server.tickCount
        // Preserve a partial starting tick if it contained any measured work.
        val first = current.firstHistoryTick ?: (
            if (tick == current.startingTick) tick else current.startingTick + 1
        ).also { current.firstHistoryTick = it }
        return (tick - first + 1).coerceAtLeast(1)
    }

    fun forTick(data: TimingData): Int {
        val current = checkNotNull(run)
        val tick = reportTick(current)
        current.tickStarts.bind(tick)
        return data.forTick(tick)
    }

    fun beginTick(data: TimingData, index: Int): TickScope? {
        val current = checkNotNull(run)
        val calls = current.calls
        val scope = if (calls != null) {
            val targetId = data.callTargetId ?: (current.nextCallTargetId++).also { data.callTargetId = it }
            if (calls.beginTarget(data.lastTick, targetId)) CallScope else null
        } else if (current.sampler != null) Props.currentTarget.getAndSet(SampleTarget(data, index)) else null
        current.tickStarts.enterObject()
        return scope
    }

    fun endTick(scope: TickScope?, started: Long, ended: Long) {
        val current = checkNotNull(run)
        current.tickStarts.leaveObject(started, ended)
        if (scope === CallScope) {
            checkNotNull(current.calls).endTarget()
        } else if (current.sampler != null) {
            // A fresh identity lets the sampler detect intervening nested calls.
            val previous = scope as SampleTarget?
            Props.currentTarget.set(previous?.let { SampleTarget(it.timing, it.index) })
        }
    }

    fun includes(entity: Entity): Boolean {
        val current = run ?: return false
        if (!current.server.isSameThread) return false
        val area = current.area
        if (area != null && (area.dimension != entity.level().dimension() ||
                !area.contains(entity.x, entity.y, entity.z))) return false
        if (current.target !== ProfileTarget.AllObjects &&
            (current.target as? ProfileTarget.EntityTarget)?.entity !== entity) return false
        return current.calls?.canRecord() ?: true
    }

    fun includes(level: Level, pos: BlockPos): Boolean {
        val current = run ?: return false
        if (!current.server.isSameThread) return false
        val area = current.area
        if (area != null && (area.dimension != level.dimension() ||
                !area.contains(pos.x + 0.5, pos.y + 0.5, pos.z + 0.5))) return false
        if (current.target !== ProfileTarget.AllObjects) {
            val target = current.target as? ProfileTarget.Block ?: return false
            if (target.dimension != level.dimension() || target.pos != pos) return false
        }
        return current.calls?.canRecord() ?: true
    }

    fun process(entity: Entity) =
        checkNotNull(run).entities.getOrPut(entity) { TimingData(entity.javaClass) }

    fun processBlockEntity(blockEntity: TickingBlockEntity, level: Level) =
        checkNotNull(run).blocks
            .getOrPut(level.dimension()) { HashMap() }
            .getOrPut(BlockTarget(blockEntity.pos.immutable(), blockEntity, "block_entity")) {
                TimingData(blockEntity.javaClass, blockEntity.type)
            }

    fun processBlock(blockState: BlockState, pos: BlockPos, level: Level) =
        checkNotNull(run).blocks
            .getOrPut(level.dimension()) { HashMap() }
            .getOrPut(BlockTarget(pos.immutable(), blockState.block, "scheduled_block")) {
                TimingData(
                    blockState.javaClass,
                    BuiltInRegistries.BLOCK.getKey(blockState.block).toString()
                )
            }

    fun processFluid(fluidState: FluidState, pos: BlockPos, level: Level) =
        checkNotNull(run).blocks
            .getOrPut(level.dimension()) { HashMap() }
            .getOrPut(BlockTarget(pos.immutable(), fluidState.type, "scheduled_fluid")) {
                TimingData(
                    fluidState.javaClass,
                    BuiltInRegistries.FLUID.getKey(fluidState.type).toString()
                )
            }

    @JvmOverloads
    fun runWithDuration(
        server: MinecraftServer,
        player: ServerPlayer,
        duration: Int,
        sample: Boolean,
        peak: Boolean = false
    ): Boolean = runWithDuration(server, ProfileOwner.player(player), ProfileDuration(duration), sample, peak)

    internal fun runWithDuration(
        server: MinecraftServer,
        owner: ProfileOwner,
        duration: ProfileDuration,
        sample: Boolean,
        peak: Boolean,
        calls: CallProfile? = null,
        area: ProfileArea? = null,
        target: ProfileTarget = ProfileTarget.AllObjects,
        layers: RecordingLayers = RecordingLayers(),
        locations: Boolean = false,
        noNewHooks: Boolean = false
    ): Boolean {
        if (isBusy || duration.amount <= 0) return false
        val mode = if (locations) AgentModes.LOCATIONS else if (calls != null) AgentModes.CALLS else null
        if (noNewHooks && (mode == null || !isReadyFor(mode))) return false
        if (mode != null && !acceptsPreparedMode(mode)) return false
        if (mode != null && agentState == null && !prepareConnectedAgent(server, owner, mode).success) return false
        val current = ProfileRun(server, owner, duration, sample, peak, calls, area, target, layers, locations,
            if (mode == null) null else checkNotNull(agentState), noNewHooks)
        run = current
        // Start between ticks when we need the entire tick or enforce its budget.
        if (!duration.inTicks && calls == null && !locations) beginCollection(current)
        return true
    }

    private fun newLocationProfile(current: ProfileRun) =
        LocationProfile(current.server, current.area, current.target, { current.locationBudget },
            { tick, millis, nanos -> current.tickStarts.record(tick, millis, nanos) },
            { if (run === current) finishAtBoundary(current) })

    private fun refreshBeforeCapture(current: ProfileRun, state: Preparation) {
        current.phase = Phase.INSTALLING
        try {
            thread(isDaemon = true, name = "TickSight agent refresh") {
                current.installation = agentOperation { state.agent.refreshPending { current.finishRequested } }
            }
        } catch (failure: RuntimeException) {
            failStart(current, failure)
        }
    }

    private fun beginCollection(current: ProfileRun) {
        val server = current.server
        current.startingTick = server.tickCount
        current.startedAt = System.currentTimeMillis()
        current.diagnostics = captureRunDiagnostics(server, current.duration, current.sample, current.peakMode,
            current.calls, current.area, current.target, layers = current.layers, locations = current.recordLocations)
        if (current.duration.inTicks || current.calls != null || current.recordLocations)
            current.firstHistoryTick = current.startingTick + 1
        current.phase = Phase.COLLECTING
        try {
            current.preparation?.let { state ->
                current.calls?.use(state.agent)
                if (current.recordLocations) current.locations = newLocationProfile(current).also { it.use(state.agent) }
            }
            current.calls?.activate()
            current.locations?.activate()
            if (!current.recordLocations) ProfilingGate.setRunning(true)
        } catch (failure: RuntimeException) {
            failStart(current, failure)
            return
        } catch (failure: LinkageError) {
            failStart(current, failure)
            return
        }

        if (current.usesAgent) {
            val unit = if (current.duration.inTicks) "_ticks" else ""
            val calls = current.calls
            val message = if (calls == null) serverText("text.ticksight.locations_started$unit", current.duration.amount)
                else serverText("text.ticksight.call_trace_started$unit", calls.targetLabel, current.duration.amount, calls.limitMs)
            announce(current, message)
        }

        if (current.sample) {
            val serverThread = Thread.currentThread()
            val sampler = TaggedSampler(serverThread, current.serverTraces,
                current.area != null || current.target !== ProfileTarget.AllObjects)
            val locationProfile = current.locations
            val collect: () -> Unit = if (locationProfile == null) sampler::run
                else ({ sampler.runWithLocations { locationProfile.sample(serverThread, current.serverTraces) } })
            current.sampler = thread(isDaemon = true, name = "TickSight sampler", block = collect)
        }

        val durMs = current.duration.estimatedMillis
        if (!current.duration.inTicks) {
            current.timer = Timer("TickSight profiler", true).apply {
                schedule(durMs) { server.execute { requestFinish(current, "duration") } }
            }
        }

        // The client countdown uses the nominal tick rate for tick-based runs.
        TickSight.CHANNEL.sendToPlayers(
            current.recipients(),
            S2CPacket.ProfilingStarted(current.startedAt + durMs)
        )
    }

    private fun failStart(current: ProfileRun, failure: Throwable) {
        TickSight.LOGGER.error("Could not start the TickSight agent recording", failure)
        current.preparation?.takeIf { !it.restoreRequested && it.phase == PreparationPhase.PREPARED }?.let {
            // A failed refresh or activation has unknown coverage. Keep the hooks for explicit cleanup.
            it.phase = PreparationPhase.FAILED
            it.reminder = null
        }
        val stopped = agentOperation { stopCollection(current) }
        current.phase = Phase.EXPORTING
        announce(current, serverText("text.ticksight.agent_start_failed"), error = true)
        thread(isDaemon = true, name = "TickSight capture cleanup") {
            val cleanup = finishAgentCapture(current)
            current.server.execute {
                stopped.failure?.let { captureCleanupFailed(current, it) }
                cleanup.failure?.let { captureCleanupFailed(current, it) }
                if (run === current) run = null
            }
        }
    }

    internal fun stop(): Boolean = cancelAgentRequest() || run?.let { requestFinish(it, "stopped") } == true

    internal fun samplingSettingsChanged() {
        run?.sampler?.let(java.util.concurrent.locks.LockSupport::unpark)
    }

    private fun requestFinish(current: ProfileRun, reason: String): Boolean {
        if (run !== current || current.phase == Phase.EXPORTING || current.finishRequested) return false
        current.finishRequested = true
        current.finishReason = reason
        current.timer?.cancel()
        if (current.phase == Phase.QUEUED && current.usesAgent) run = null
        return true
    }

    internal fun beforeTick(server: MinecraftServer) {
        locationsCache?.takeIf { it.server === server && !it.finished }?.tickStart = System.nanoTime()
        agentState?.takeIf { it.server === server && (it.phase == PreparationPhase.INSTALLING || it.phase == PreparationPhase.RESTORING) }
            ?.schedule?.beforeTick()
        val current = run ?: return
        if (current.server === server && current.phase == Phase.INSTALLING) current.preparation?.schedule?.beforeTick()
        if (current.server === server && current.phase == Phase.COLLECTING && !current.recordLocations) {
            // Forge PRE can precede tickCount++, while Fabric/NeoForge PRE follows it.
            // Capture the clock here; an object hook or POST binds the final game tick number.
            current.tickStarts.beginTick(System.currentTimeMillis(), System.nanoTime())
            // Calls always start between ticks, so each PRE begins the next recording window.
            current.calls?.beginServerTick()
        }
    }

    internal fun afterTick(server: MinecraftServer) {
        val active = run
        if (active != null && active.server === server && active.tickStarts.observingWindow) {
            val ended = System.nanoTime()
            active.tickStarts.finishTick(reportTick(active), ended)
        }
        pollLocationsCache(server)
        pollAgentRequest(server)
        pollPreparation(server)
        val current = run ?: return
        if (current.server !== server) return
        if (current.phase == Phase.INSTALLING) current.preparation?.schedule?.tick()
        if (current.phase == Phase.EXPORTING) return
        if (current.phase == Phase.COLLECTING) current.chunkTelemetry?.capture(server, reportTick(current))
        if (current.phase == Phase.COLLECTING && current.calls?.endServerTick(reportTick(current)) == true) {
            requestFinish(current, "limit")
        }
        if (current.recordLocations && current.phase == Phase.COLLECTING && current.locations?.cutoff == null) {
            // The agent closes tickServer after every loader POST handler has run.
            return
        }
        finishAtBoundary(current)
    }

    private fun finishAtBoundary(current: ProfileRun) {
        val server = current.server
        if (current.phase == Phase.INSTALLING) {
            val installation = current.installation ?: return
            if (installation.failure != null && (installation.failure !is CancellationException ||
                        installation.failure.suppressed.isNotEmpty())) {
                failStart(current, installation.failure)
                return
            }
            if (!current.finishRequested) beginCollection(current)
            else run = null
            return
        }
        if (current.locations?.cutoff != null) requestFinish(current, "limit")
        val tickLimitReached = current.phase == Phase.COLLECTING && current.duration.inTicks &&
            server.tickCount - current.startingTick >= current.duration.amount
        // Wait for tick hooks to finish recording before the report worker reads the data.
        if (current.finishRequested || tickLimitReached) {
            if (tickLimitReached && current.finishReason == null) current.finishReason = "duration"
            finishCollection(current)
        } else if (current.phase == Phase.QUEUED) {
            val state = current.preparation
            if (state != null && (state !== agentState || state.restoreRequested || state.phase == PreparationPhase.FAILED)) {
                run = null
                return
            }
            if (state != null && state.phase != PreparationPhase.PREPARED) return
            if (state != null && !current.noNewHooks && state.agent.hasPendingDefinitions())
                refreshBeforeCapture(current, state)
            else beginCollection(current)
        }
    }

    fun cancel(jvmExit: Boolean) {
        if (jvmExit) {
            jvmStopping = true
            AgentAccess.beginJvmShutdown()
        }
        locationsCache?.job?.stop()
        locationsCache = null
        cancelAgentRequest()
        val state = agentState
        state?.schedule?.shutdown()
        if (state?.phase == PreparationPhase.INSTALLING) state.agent.cancelInstall()
        val current = run
        if (current != null) {
            current.finishRequested = true
            stopCollection(current)
        }
        state?.reminder = null
        if (!jvmExit && state != null) {
            integratedCleanup = thread(isDaemon = true, name = "TickSight agent restore") {
                val result = agentOperation { state.agent.restore() }
                result.failure?.let { TickSight.LOGGER.error("Could not restore the TickSight agent on shutdown", it) }
            }
        }
        run = null
        agentState = null
    }

    private fun uploadProfile(current: ProfileRun, file: Path, cutoffReason: String?): String? {
        val destination = ServerSettings.uploadURL
        val reason = cutoffReason?.let {
            when (it) {
                "memory", "heap", "tick_time", "hard_tick_time", "report_size", "capture_error",
                "capture_cleanup_failed", "receiver_install_failed", "receiver_install_budget" ->
                    serverText("text.ticksight.cutoff_reason_$it")
                else -> Component.literal(it)
            }
        }
        if (destination.isEmpty()) {
            if (reason != null) announce(current, serverText("text.ticksight.profile_local_only_cutoff", reason))
            TickSight.LOGGER.info("uploadURL not set, skipping upload")
            return null
        }

        announce(current, if (reason == null) serverText("text.ticksight.profile_upload_started")
            else serverText("text.ticksight.profile_upload_started_cutoff", reason))
        return try {
            val profileURL = ProfileUpload.upload(destination, file)
            TickSight.LOGGER.info("Profile uploaded to $profileURL")

            profileURL
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    private fun stopCollection(current: ProfileRun) {
        current.tickStarts.freeze()
        if (current.phase == Phase.COLLECTING) {
            if (!current.recordLocations) ProfilingGate.setRunning(false)
            current.calls?.freeze()
            current.locations?.freeze()
            Props.currentTarget.set(null)
            current.sampler?.interrupt()
        }
        current.timer?.cancel()
        current.phase = Phase.EXPORTING
    }

    private fun finishAgentCapture(current: ProfileRun) = agentOperation {
        if (!jvmStopping) current.preparation?.agent?.finishCapture()
    }

    private fun captureCleanupFailed(current: ProfileRun, failure: Throwable) {
        val state = current.preparation ?: return
        if (agentState !== state) return
        TickSight.LOGGER.error("Could not finalize the TickSight capture", failure)
        if (state.phase == PreparationPhase.PREPARED && !state.restoreRequested) state.phase = PreparationPhase.FAILED
        announce(current, serverText("text.ticksight.agent_capture_cleanup_failed"), error = true)
    }

    private fun finishCollection(current: ProfileRun) {
        val server = current.server
        val collected = current.phase == Phase.COLLECTING
        val ticks = if (collected) server.tickCount - current.startingTick else 0
        val timelineTicks = when {
            current.duration.inTicks || current.calls != null || current.recordLocations -> ticks
            current.firstHistoryTick == current.startingTick -> ticks + 1
            else -> ticks
        }
        val duration = if (collected) System.currentTimeMillis() - current.startedAt else 0L
        val initialSnapshot = current.diagnostics ?: captureRunDiagnostics(server, current.duration, current.sample,
            current.peakMode, current.calls, current.area, current.target, started = false, layers = current.layers,
            locations = current.recordLocations)
        current.locations?.cutoff?.let { TickSight.LOGGER.info("Location recording stopped: {}, server_ticks={}", it, ticks) }
        stopCollection(current)
        TickSight.CHANNEL.sendToPlayers(current.recipients(), S2CPacket.ProfilingCompleted)
        val calls = current.calls
        calls?.cutoff?.let { cutoff ->
            val limitMessage = when (cutoff.reason) {
                "hard_tick_time" -> serverText("text.ticksight.call_trace_hard_limit", cutoff.tick, calls.hardLimitMs)
                "memory" -> serverText("text.ticksight.call_trace_memory_limit", cutoff.tick,
                    java.math.BigDecimal.valueOf((cutoff.limit ?: calls.memoryLimitBytes) / 1_048_576.0).stripTrailingZeros().toPlainString())
                "heap" -> serverText("text.ticksight.call_trace_heap_limit", cutoff.tick, calls.heapReserveMiB)
                "report_size" -> serverText("text.ticksight.call_trace_report_limit", cutoff.tick)
                "capture_error" -> serverText("text.ticksight.call_trace_capture_failed", cutoff.tick)
                else -> serverText(
                    "text.ticksight.call_trace_limit", cutoff.tick,
                    "%.3f".format(Locale.ROOT, cutoff.elapsedNanos / 1_000_000.0), calls.limitMs
                )
            }
            TickSight.LOGGER.error(limitMessage.string)
            val error = limitMessage.copy().withStyle(ChatFormatting.RED)
            current.recipients().forEach { it.sendSystemMessage(error) }
        }
        val schedule = current.preparation?.schedule
        thread(isDaemon = true, name = "TickSight report") {
            var result: S2CPacket.ProfilingResult? = null
            try {
                val cleanup = finishAgentCapture(current)
                cleanup.failure?.let { failure -> server.execute { captureCleanupFailed(current, failure) } }
                val cutoffReason = calls?.cutoff?.reason ?: current.locations?.cutoff ?:
                    if (cleanup.failure != null) "capture_cleanup_failed" else null
                val late = calls?.lateClasses() ?: current.locations?.lateClasses()
                val lateOverflow = late?.overflow ?: 0
                val lateDeferred = late?.deferred == true && (late.observed > 0 || late.pendingAtStart > 0)
                current.sampler?.join()
                val chunks = current.chunkTelemetry?.snapshot()
                current.chunkTelemetry = null
                val locations = current.locations?.takeIf { collected }?.report()
                val receiverGap = (locations?.coverage?.uninstrumentedReceiverTypes ?: 0) > 0
                val snapshot = buildJsonObject {
                    initialSnapshot.forEach { (key, value) -> put(key, value) }
                    val finalSettings = measurementSettings(ServerSettings)
                    if (initialSnapshot["settings"] != null && initialSnapshot["settings"] != finalSettings)
                        put("settingsAtEnd", finalSettings)
                    put("recording", buildJsonObject {
                        initialSnapshot["recording"]?.let { (it as JsonObject).forEach { (key, value) -> put(key, value) } }
                        if (calls != null) put("calls", callLimits(calls))
                        if (current.usesAgent) {
                            put("noNewHooks", current.noNewHooks)
                            put("fixedCaptureHooks", true)
                        }
                        put("stopReason", cutoffReason ?: current.finishReason ?: "stopped")
                        put("completed", collected && current.finishReason == "duration" && cutoffReason == null)
                        if (lateOverflow > 0 || lateDeferred || receiverGap || chunks?.truncated != null)
                            put("coveragePartial", true)
                        if (schedule != null) {
                            put("agentRetransformBudgetMsPerTick", schedule.budgetMs)
                            put("agentResetTickLag", schedule.resetLag)
                            put("agentPrepareThreads", schedule.prepareThreads)
                            current.preparation?.let { put("agentPrepared", it.modes.command) }
                        }
                    })
                }
                var data = ProfilingData.create(
                    current.entities, current.blocks, ticks, current.serverTraces, current.peakMode, timelineTicks,
                    calls?.report(), current.tickStarts.snapshot(timelineTicks), chunks
                )
                if (locations != null) data = data.copy(blocks = locations.blocks, entities = locations.entities,
                    locations = locations.coverage)
                current.entities.clear()
                current.blocks.clear()
                current.serverTraces.children.clear()
                // The report owns its data now. An explicit restore can proceed during upload.
                current.captureReleased = true
                val diagnostics = getDiagnostics(current.owner, current.startedAt, duration, snapshot)
                TickSight.LOGGER.info("Profiler ran for $ticks ticks, sending data")
                val file = ProfileArchive.write(data, diagnostics)
                current.savedReport = file
                val link = uploadProfile(current, file, cutoffReason)
                if (link != null && cutoffReason == null) {
                    if (ProfileArchive.remove(file)) current.savedReport = null
                    else ProfileArchive.prune()
                } else {
                    ProfileArchive.prune()
                    TickSight.LOGGER.info("Profile saved locally to $file")
                }
                if (current.recipientId != null) {
                    val clientData = if (calls != null || locations != null || link != null) data.forOverlay() else data
                    val clientDiagnostics = buildJsonObject {
                        diagnostics.forEach { (key, value) -> put(key, value) }
                        put("content", if (clientData === data) "full" else "overlay")
                    }
                    result = S2CPacket.ProfilingResult(clientData, link, current.owner, clientDiagnostics.toString())
                } else {
                    current.reportLink = link
                }
            } catch (error: Exception) {
                TickSight.LOGGER.error("Could not prepare the TickSight report", error)
            } finally {
                server.execute {
                    if (run !== current) return@execute
                    run = null
                    sendReport(current, result)
                    if (result != null) TickSight.LOGGER.info("Data transfer complete!")
                }
            }
        }
    }

    private fun ProfileRun.recipients() = server.playerList.players.filter {
        it.uuid == recipientId || TickSight.isOperator(server, it)
    }

    private fun announce(current: ProfileRun, message: Component, error: Boolean = false) {
        announce(current.server, current.owner.playerId, message, error)
    }

    private fun agentProgress(server: MinecraftServer, owner: (String) -> ProfileOwner) =
        AgentProgress({ ServerSettings.agentProgressIntervalSeconds }) { stage, status, processed, total, pending ->
            if (!jvmStopping) {
                val stageName = serverText("text.ticksight.agent_stage_$stage").string
                announce(server, owner(stage).playerId, serverText("text.ticksight.agent_progress_$status", stageName, processed, total),
                    error = status == "failed", pending = pending)
            }
        }

    private fun announce(server: MinecraftServer, owner: UUID?, message: Component, error: Boolean = false,
                         pending: AtomicReference<Runnable?>? = null) {
        if (error) TickSight.LOGGER.error(message.string) else TickSight.LOGGER.info(message.string)
        if (startupServer === server) return
        val delivery = Runnable {
            if (jvmStopping) return@Runnable
            val styled = if (error) message.copy().withStyle(ChatFormatting.RED) else message
            server.playerList.players.filter { it.uuid == owner || TickSight.isOperator(server, it) }
                .forEach { it.sendSystemMessage(styled) }
        }
        if (pending == null) server.execute(delivery)
        else if (pending.getAndSet(delivery) == null) server.execute {
            val latest = pending.getAndSet(null)
            if (ServerSettings.agentProgressIntervalSeconds > 0) latest?.run()
        }
    }

    private fun sendReport(current: ProfileRun, report: S2CPacket.ProfilingResult?) {
        val message = (report?.link ?: current.reportLink)?.let { serverText("text.ticksight.profile_uploaded", webLink(it)) }
            ?: current.savedReport?.let { serverText("text.ticksight.profile_saved", it.toString()) }
            ?: serverText("text.ticksight.profile_no_link")
        val recipients = current.recipients()
        for (recipient in recipients) {
            val isInitiator = recipient.uuid == current.recipientId
            val sentToClient = isInitiator && report != null &&
                TickSight.CHANNEL.sendToPlayersSplit(listOf(recipient), report)
            if (!sentToClient || report?.link == null && current.savedReport != null) recipient.sendSystemMessage(message)
        }
        TickSight.CHANNEL.sendToPlayers(recipients, S2CPacket.ProfilerInactive)
    }
}
