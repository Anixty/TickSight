package net.anixty.ticksight.server

import dev.architectury.platform.Platform
import dev.architectury.utils.Env
import net.anixty.ticksight.agent.AgentWork
import net.anixty.ticksight.mixin.MinecraftServerScheduleAccessor
//? if >=26.1 {
/*import net.minecraft.util.Util
*///?} else {
import net.minecraft.Util
//?}
import net.minecraft.server.MinecraftServer
import net.minecraft.server.dedicated.DedicatedServer
import java.util.concurrent.atomic.AtomicReference

internal class AgentProgress(
    private val interval: () -> Int,
    private val send: (String, String, Int, Int, AtomicReference<Runnable?>?) -> Unit
) : AgentWork.Listener {
    private var lastSent = System.nanoTime()
    private var pending = AtomicReference<Runnable?>()

    override fun progressIntervalSeconds() = interval()

    override fun update(stage: String, status: String, processed: Int, total: Int) {
        if (status == "progress" || status == "waiting") {
            val now = System.nanoTime()
            val seconds = interval()
            if (seconds <= 0 || now - lastSent < seconds * 1_000_000_000L) return
            lastSent = now
            send(stage, status, processed, total, pending)
        } else {
            // Subsequent stages must stay behind their predecessor's final message in the server queue.
            pending = AtomicReference()
            send(stage, status, processed, total, null)
        }
    }
}

internal class AgentSchedule(
    private val server: MinecraftServer, val budgetMs: Int, val resetLag: Boolean,
    listener: AgentWork.Listener
) {
    private val scheduler = if (resetLag) server as MinecraftServerScheduleAccessor else null
    private var boundaryStartNanos = Long.MIN_VALUE
    private var boundaryStartTick = 0
    private var postedTick: Int? = null
    private var completedTick: Int? = null
    private var postedTickStarted = Long.MIN_VALUE
    val prepareThreads = ServerSettings.agentPrepareThreads
    val work = AgentWork(budgetMs * 1_000_000L, listener,
        if (scheduler != null) AgentWork.TickBoundary(::completeTick) else null,
        java.util.function.IntSupplier { ServerSettings.agentMaxClassesPerBatch }, server is DedicatedServer && Platform.getEnvironment() == Env.SERVER, configFile.parent, {
            // These receivers carry their own location even before any lookup or ticker.
            arrayOf<Class<*>>(net.minecraft.world.entity.Entity::class.java, net.minecraft.world.level.block.entity.BlockEntity::class.java)
        }, prepareThreads)
    private val watchdogMillis = (server as? DedicatedServer)?.maxTickLength?.takeIf { it > 0 }
    private val maxDebtNanos = watchdogMillis?.let {
        (it.coerceAtMost(4_000) * 1_000_000L / 8).coerceAtLeast(1)
    } ?: 500_000_000L
    private val watchdogNanos = watchdogMillis?.coerceAtMost(Long.MAX_VALUE / 1_000_000L)
        ?.times(1_000_000L) ?: Long.MAX_VALUE

    fun beforeTick() {
        if (scheduler == null || !server.isSameThread || (!work.startBoundaryTick() && prepareThreads == 1)) return
        boundaryStartTick = server.tickCount
        boundaryStartNanos = System.nanoTime()
    }

    fun tick() {
        if (!server.isSameThread) return
        var duration = -1L
        var postNanos = 0L
        if (scheduler != null) {
            val tick = server.tickCount
            if (postedTick == tick) return
            postedTick = tick
            val started = boundaryStartNanos
            boundaryStartNanos = Long.MIN_VALUE
            postedTickStarted = Long.MIN_VALUE
            // Forge can deliver PRE before advancing the counter.
            val confirmed = started != Long.MIN_VALUE && tick - boundaryStartTick in 0..1
            //? if >=1.21 {
            if (confirmed && !server.isPaused) {
            //?} else {
            /*if (confirmed) {
            *///?}
                postNanos = System.nanoTime()
                duration = postNanos - started
                postedTickStarted = started
            }
        }
        //? if <1.21 {
        /*val debt = (Util.getMillis() - server.nextTickTime) * 1_000_000L
        *///?} else {
        val debt = Util.getNanos() - server.nextTickTime
        //?}
        work.tick(debt, maxDebtNanos, duration, watchdogNanos, postNanos)
    }

    private fun completeTick(receiver: Any) {
        if (receiver !== server || !server.isSameThread) return
        val tick = server.tickCount
        if (postedTick != tick || completedTick == tick) return
        completedTick = tick
        //? if <1.21 {
        /*val now = Util.getMillis()
        *///?} else {
        val now = Util.getNanos()
        //?}
        if (now - server.nextTickTime > 0) checkNotNull(scheduler).`ticksight$setNextTickDeadline`(now)
        if (prepareThreads == 1) work.tickWithoutDebt()
        else work.tickWithoutDebt(watchdogNanos,
            if (postedTickStarted == Long.MIN_VALUE) -1 else System.nanoTime() - postedTickStarted)
    }

    fun shutdown() = work.shutdown()
}
