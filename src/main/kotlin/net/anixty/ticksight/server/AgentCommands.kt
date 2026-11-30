package net.anixty.ticksight.server

import net.anixty.ticksight.TickSight
import net.minecraft.commands.Commands
import net.minecraft.network.chat.Component

internal enum class AgentModes(val command: String, val calls: Boolean, val locations: Boolean) {
    CALLS("calls", true, false), LOCATIONS("locations", false, true), ALL("all", true, true);

    fun includes(selected: AgentModes) = (!selected.calls || calls) && (!selected.locations || locations)
    fun label() = serverText("text.ticksight.agent_modes_$command").string
}

internal data class AgentCommandResult(val message: Component, val success: Boolean = true)

internal class AgentReminder(private var intervalSeconds: Int, now: Long = System.nanoTime()) {
    private var last = now

    fun due(now: Long, seconds: Int): Boolean {
        if (seconds != intervalSeconds) {
            intervalSeconds = seconds
            last = now
            return false
        }
        if (seconds <= 0 || now - last < seconds * 1_000_000_000L) return false
        last = now
        return true
    }
}

internal fun agentCommand() = Commands.literal("agent")
    .then(Commands.literal("status").executes { context ->
        context.source.sendSuccess({ TickSight.PROFILER.agentStatus() }, false)
        1
    })
    .then(Commands.literal("stop").executes { context ->
        val result = TickSight.PROFILER.stopAgentTransition(context.source.server)
        context.source.sendSuccess({ result }, false)
        1
    })
    .then(Commands.literal("resume").executes { context ->
        val result = TickSight.PROFILER.resumeAgentTransition(context.source.server)
        context.source.sendSuccess({ result }, false)
        1
    })
    .then(Commands.literal("cache")
        .then(Commands.literal("locations").executes { context ->
            val result = TickSight.PROFILER.cacheLocations(context.source.server, ProfileOwner.command(context.source))
            if (result.success) context.source.sendSuccess({ result.message }, false)
            else context.source.sendFailure(result.message)
            if (result.success) 1 else 0
        })
        .then(Commands.literal("stop").executes { context ->
            val result = TickSight.PROFILER.stopLocationsCache()
            if (result.success) context.source.sendSuccess({ result.message }, false)
            else context.source.sendFailure(result.message)
            if (result.success) 1 else 0
        }))
    .then(Commands.literal("restore").executes { context ->
        val result = TickSight.PROFILER.restorePreparation(context.source.server, ProfileOwner.command(context.source))
        if (result.success) context.source.sendSuccess({ result.message }, false)
        else context.source.sendFailure(result.message)
        if (result.success) 1 else 0
    })
    .then(Commands.literal("prepare").also { root ->
        for (mode in AgentModes.entries) root.then(Commands.literal(mode.command).executes { context ->
            val result = TickSight.PROFILER.prepareAgent(context.source.server, ProfileOwner.command(context.source), mode)
            if (result.success) context.source.sendSuccess({ result.message }, false)
            else context.source.sendFailure(result.message)
            if (result.success) 1 else 0
        })
    })
