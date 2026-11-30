package net.anixty.ticksight.server

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import net.anixty.ticksight.mixin.*
import net.anixty.ticksight.util.locationId
import net.anixty.ticksight.util.packedChunk as packed
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ChunkHolder
import net.minecraft.server.level.ChunkLevel
import net.minecraft.server.level.ChunkMap
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.server.level.Ticket
//? if >1.20.1 {
import net.minecraft.server.level.ChunkTrackingView
//?}
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.chunk.LevelChunk
import java.util.UUID
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max

/** Reads existing holders/futures/tickets, never a chunk request, task, future join or force-load. */
internal class ChunkTelemetryCollector(
    private val area: ProfileArea?, private val target: ProfileTarget, private val layers: RecordingLayers,
    private val memoryBudget: () -> Long
) {
    private val initialScope = currentScope()
    private val timeline = TelemetryTimeline(initialScope, memoryBudget(), layers.ticketSources, layers.visibility)
    private var heapReserve = 0L
    private val dimensions = LinkedHashMap<String, Int>()
    private var deadline = 0L
    private var operations = 0
    private var lastTick = 0
    private val actors = LinkedHashMap<String, TelemetryActor>()
    private val influenceOrder = compareBy<TelemetryInfluence>({ checkBudget(); it.source }, { it.computedLevel }, { it.channel })
    private val managedOrder = compareBy<TelemetryManagedSource>({ checkBudget(); it.modId }, { it.mode }, { it.key })
    private val ticketIdOrder = Comparator<Int> { a, b -> checkBudget(); a.compareTo(b) }
    private fun unpack(value: Long) = ChunkPos(ChunkPos.getX(value), ChunkPos.getZ(value))

    private fun checkBudget() {
        if ((++operations and 63) != 0) return
        checkRemainingBudget()
    }

    private fun checkRemainingBudget() {
        if (System.nanoTime() - deadline >= 0) throw TelemetryLimit("tick_time")
        val runtime = Runtime.getRuntime()
        if (runtime.maxMemory() - runtime.totalMemory() + runtime.freeMemory() < heapReserve) throw TelemetryLimit("heap")
    }

    fun capture(server: MinecraftServer, tick: Int) {
        // All-off is a real collection fast path: do not inspect levels, holders or online players.
        if (!layers.any) return
        if (timeline.cutoff != null || tick <= lastTick) return
        check(server.isSameThread) { "Chunk telemetry must be captured on the server thread" }
        val settings = ServerSettings
        deadline = System.nanoTime() + settings.callTraceTickLimitMs * 1_000_000L
        heapReserve = settings.callTraceHeapReserveMiB * 1_048_576L
        operations = 63
        try {
            val budget = memoryBudget()
            timeline.beginFrame(tick, budget, minOf(budget, MAX_PROFILE_BYTES / 2))
            checkBudget()
            val scope = if (target is ProfileTarget.EntityTarget) currentScope() else initialScope
            val bounds = scope.chunkBounds()
            val online = layers.read(layers.players || layers.visibility || layers.ticketSources) { server.playerList.players }.orEmpty()
            timeline.work(256L * online.size)
            val knownPlayers = layers.read(layers.ticketSources) { online.associateBy { checkBudget(); it.uuid } }.orEmpty()
            val playersByLevel = layers.read(layers.visibility) { online.groupBy { checkBudget(); it.level() } }
            for (level in server.allLevels) {
                checkBudget()
                val dimension = level.dimension().locationId().toString()
                if (scope.dimension != null && scope.dimension != dimension) continue
                val dimensionId = dimensions.getOrPut(dimension) { dimensions.size }
                if (!layers.chunks) continue
                if (bounds != null && (bounds.minX > bounds.maxX || bounds.minZ > bounds.maxZ)) continue
                val frameWork = timeline.dimensionStart()
                val map = level.chunkSource.chunkMap
                val access = map as ChunkMapAccessor
                val updating = access.`ticksight$getUpdatingChunks`()
                val visible = access.`ticksight$getVisibleChunks`()
                val pendingUnloads = access.`ticksight$getPendingUnloads`()
                val watchers = playersByLevel?.let { watchers(map, it[level].orEmpty(), dimension, scope, bounds) }
                val ticketIndex = layers.read(layers.ticketSources) { tickets(level, dimension, scope, knownPlayers) }
                val managed = layers.read(layers.ticketSources) {
                    ChunkTelemetryPlatform.managedSources?.snapshot(level, { packed ->
                        checkBudget()
                        scope.intersectsChunk(dimension, ChunkPos.getX(packed), ChunkPos.getZ(packed))
                    }, { bytes ->
                        checkBudget()
                        timeline.work(bytes)
                    })
                }
                fun observe(packed: Long, holder: ChunkHolder) {
                    val pos = holder.pos
                    if (!scope.intersectsChunk(dimension, pos.x, pos.z)) return
                    // Sources may use the effective graph internally to find propagated candidates;
                    // their own native levels remain part of each source, not the disabled map layer.
                    val loadingLevel = layers.read(layers.ticketLevels || layers.ticketSources) { holder.ticketLevel }
                    val simulationLevel = layers.read(layers.ticketLevels || layers.ticketSources) { simulationLevel(level, pos) }
                    val nativeChunk = layers.read(layers.runtime || layers.generation) { latestChunk(holder) }
                    val generation = layers.read(layers.generation) {
                    val completed = latestStatus(holder)
                    // A disk-loaded chunk can already have reached FULL before this holder's generation
                    // pipeline has completed its later futures. Both values are observed, never requested.
                    //? if <=1.20.1 {
                    /*val persisted = nativeChunk?.status*/
                    //?} else {
                    val persisted = nativeChunk?.persistedStatus
                    //?}
                    val achieved = if (completed == null || persisted != null && persisted.index > completed.index) persisted else completed
                    achieved?.let { BuiltInRegistries.CHUNK_STATUS.getKey(it)?.toString() }
                    }
                    val fullReady = layers.read(layers.runtime) { ready(holder.fullChunkFuture) }
                    val blocksReady = layers.read(layers.runtime) { ready(holder.tickingChunkFuture) }
                    val entitiesReady = layers.read(layers.runtime) { ready(holder.entityTickingChunkFuture) }
                    val forced = layers.read(layers.runtime) { ChunkTelemetryPlatform.chunkForceTicks?.test(map.distanceManager, packed) }
                    val inView = watchers?.inView?.get(packed).orEmpty()
                    val pending = watchers?.pending?.get(packed).orEmpty()
                    val inViewId = watchers?.let { timeline.watcherSet(inView) }
                    val trackedId = inViewId?.let { timeline.trackedWatcherSet(inView, pending, it) }
                    val state = timeline.state(TelemetryChunkState(
                        layers.read(layers.runtime) { fullReady == true || nativeChunk is LevelChunk },
                        layers.read(layers.runtime) { holder.fullStatus.name }, generation,
                        layers.read(layers.generation && layers.ticketLevels) {
                            loadingLevel?.let { ChunkLevel.generationStatus(it) }?.let { BuiltInRegistries.CHUNK_STATUS.getKey(it)?.toString() }
                        },
                        loadingLevel.takeIf { layers.ticketLevels }, simulationLevel.takeIf { layers.ticketLevels },
                        fullReady, blocksReady, entitiesReady, layers.read(layers.visibility) { visible.containsKey(packed) },
                        trackedId,
                        ticketIndex?.let { timeline.directTicketSet(it.direct[packed]?.apply { if (size > 1) sortWith(ticketIdOrder) }.orEmpty()) },
                        ticketIndex?.let { timeline.influenceSet(it.influences(pos.x, pos.z, checkNotNull(loadingLevel), checkNotNull(simulationLevel))) },
                        layers.read(layers.runtime) { blocksReady == true && (forced == true || map.distanceManager.inBlockTickingRange(packed)) },
                        layers.read(layers.runtime) { entitiesReady == true && (forced == true || map.distanceManager.inEntityTickingRange(packed)) }, forced,
                        managed?.get(packed)?.map { value ->
                            checkBudget()
                            val uuid = value.key as? UUID
                            val player = uuid?.let(knownPlayers::get)?.also(::rememberActor)
                            val entity = if (player == null) uuid?.let(level::getEntity) else null
                            val owner = player?.let { TelemetryTicketOwner("player", it.stringUUID, it.gameProfile.name) }
                                ?: entity?.let { TelemetryTicketOwner("entity", it.stringUUID, value.modId) }
                                ?: TelemetryTicketOwner("mod", name = value.modId)
                            TelemetryManagedSource("neoforge_forced", value.mode, value.modId,
                                value.key.toString().takeUnless { uuid != null && entity == null && player == null },
                                value.key.javaClass.name, owner)
                        }?.sortedWith(managedOrder).orEmpty(), layers.read(layers.runtime) { pendingUnloads.containsKey(packed) },
                        inViewId,
                        //? if <=1.20.1 {
                        /*null*/
                        //?} else {
                        watchers?.let { timeline.watcherSet(pending) }
                        //?}
                    ))
                    timeline.observeChunk(dimensionId, packed, state)
                }
                val holderCount = updating.size.toLong() + visible.size + pendingUnloads.size
                if (bounds != null && bounds.fits(holderCount)) {
                    for (z in bounds.minZ..bounds.maxZ) for (x in bounds.minX..bounds.maxX) {
                        checkBudget()
                        val key = packed(x, z)
                        val holder = updating[key] ?: visible[key] ?: pendingUnloads[key] ?: continue
                        observe(key, holder)
                    }
                } else {
                    for (entry in updating.long2ObjectEntrySet().fastIterator()) {
                        checkBudget()
                        observe(entry.longKey, entry.value)
                    }
                    for (entry in visible.long2ObjectEntrySet().fastIterator()) {
                        checkBudget()
                        if (!updating.containsKey(entry.longKey)) observe(entry.longKey, entry.value)
                    }
                    for (entry in pendingUnloads.long2ObjectEntrySet().fastIterator()) {
                        checkBudget()
                        if (!updating.containsKey(entry.longKey) && !visible.containsKey(entry.longKey)) observe(entry.longKey, entry.value)
                    }
                }
                timeline.finishDimension(frameWork)
            }
            val playerStates = layers.read(layers.players) { online.mapNotNull { player ->
                checkBudget()
                val dimension = player.level().dimension().locationId().toString()
                if (!scope.contains(dimension, player.x, player.z)) return@mapNotNull null
                rememberActor(player)
                TelemetryPlayer(player.stringUUID, player.displayName?.string ?: player.gameProfile.name,
                    dimension, player.x, player.y, player.z)
            } }.orEmpty()
            timeline.finishFrame(scope, playerStates, ::checkBudget, ::checkRemainingBudget)
            lastTick = tick
        } catch (limit: TelemetryLimit) {
            timeline.stop(tick, limit.reason)
        } catch (error: Exception) {
            net.anixty.ticksight.TickSight.LOGGER.warn("Chunk telemetry stopped at tick $tick", error)
            timeline.stop(tick, "capture_error")
        }
    }

    fun snapshot(): ChunkTelemetry = timeline.snapshot(dimensions.keys.toList(), TelemetryCapabilities(
        if (layers.chunks) "updating_visible_and_pending_unload" else "not_recorded",
        if (layers.generation) "last_completed_or_persisted" else "not_recorded",
        if (layers.ticketSources) "direct_and_effective_candidates" else "not_recorded",
        //? if >=26.1 {
        /*if (!layers.ticketSources) "not_recorded" else if (ChunkTelemetryPlatform.managedSources != null) "managed_groups_only" else "not_exposed",*/
        //?} else {
        if (layers.ticketSources) "native_key_only" else "not_recorded",
        //?}
        //? if <=1.20.1 {
        /*if (layers.visibility) "server_view_range" else "not_recorded", false, layers.ticketLevels, if (layers.visibility) "unavailable" else "not_recorded", layers*/
        //?} else {
        if (layers.visibility) "server_tracking_excluding_pending_sends" else "not_recorded", false, layers.ticketLevels,
        if (layers.visibility) "observed" else "not_recorded", layers
        //?}
    ), actors.values.toList())

    private fun rememberActor(player: ServerPlayer) {
        val uuid = player.stringUUID
        if (uuid !in actors) {
            val actor = TelemetryActor(uuid, player.gameProfile.name)
            timeline.actor(actor)
            actors[uuid] = actor
        }
    }

    private fun currentScope(): TelemetryScope {
        if (target is ProfileTarget.Block) return TelemetryScope("block", target.dimension.locationId().toString(),
            target.pos.x.toDouble(), target.pos.x + 1.0, target.pos.z.toDouble(), target.pos.z + 1.0)
        if (target is ProfileTarget.EntityTarget) {
            val entity = target.entity
            if (area != null && area.dimension != entity.level().dimension()) return TelemetryScope("entity",
                area.dimension.locationId().toString(), 0.0, 0.0, 0.0, 0.0)
            return TelemetryScope("entity", entity.level().dimension().locationId().toString(),
                floor(entity.x), floor(entity.x) + 1, floor(entity.z), floor(entity.z) + 1)
        }
        return when (area) {
            null -> TelemetryScope("all")
            is ProfileArea.Dimension -> TelemetryScope("dimension", area.dimension.locationId().toString())
            is ProfileArea.Box -> TelemetryScope("box", area.dimension.locationId().toString(),
                minOf(area.first.x, area.second.x).toDouble(), maxOf(area.first.x, area.second.x) + 1.0,
                minOf(area.first.z, area.second.z).toDouble(), maxOf(area.first.z, area.second.z) + 1.0)
            is ProfileArea.Chunks -> TelemetryScope("chunks", area.dimension.locationId().toString(),
                minOf(area.firstX, area.secondX) * 16.0, (maxOf(area.firstX, area.secondX) + 1.0) * 16,
                minOf(area.firstZ, area.secondZ) * 16.0, (maxOf(area.firstZ, area.secondZ) + 1.0) * 16)
            is ProfileArea.Radius -> TelemetryScope("radius", area.dimension.locationId().toString(),
                centerX = area.center.x, centerZ = area.center.z, radius = area.radius)
            is ProfileArea.Xz -> TelemetryScope("xz", area.dimension.locationId().toString(),
                area.rects.minOf { it.minX }.toDouble(), area.rects.maxOf { it.maxX }.toDouble(),
                area.rects.minOf { it.minZ }.toDouble(), area.rects.maxOf { it.maxZ }.toDouble(), rects = area.rects)
        }
    }

    private class Watchers {
        val inView = Long2ObjectOpenHashMap<MutableList<String>>()
        val pending = Long2ObjectOpenHashMap<MutableList<String>>()
    }

    private fun watchers(map: ChunkMap, players: List<ServerPlayer>, dimension: String, scope: TelemetryScope, bounds: ChunkBounds?): Watchers {
        val result = Watchers()
        val access = map as ChunkMapAccessor
        for (player in players.sortedBy { checkBudget(); it.stringUUID }) {
            val uuid = player.stringUUID
            var actorObserved = false
            fun add(index: Long2ObjectOpenHashMap<MutableList<String>>, key: Long) {
                val values = index[key] ?: ArrayList<String>().also { timeline.work(80); index[key] = it }
                timeline.work(8)
                values.add(uuid)
            }
            fun observe(x: Int, z: Int, tracked: Boolean?) {
                if (!actorObserved) {
                    rememberActor(player)
                    actorObserved = true
                }
                val key = packed(x, z)
                add(result.inView, key)
                if (tracked == false) add(result.pending, key)
            }
            fun visitRange(cx: Int, cz: Int, distance: Int, inView: (Int, Int) -> Boolean, tracked: ((Int, Int) -> Boolean)? = null) {
                // Clip the tracking rectangle before enumerating it, including players outside the selected area.
                val minX = maxOf(cx - distance, bounds?.minX ?: Int.MIN_VALUE)
                val maxX = minOf(cx + distance, bounds?.maxX ?: Int.MAX_VALUE)
                val minZ = maxOf(cz - distance, bounds?.minZ ?: Int.MIN_VALUE)
                val maxZ = minOf(cz + distance, bounds?.maxZ ?: Int.MAX_VALUE)
                for (z in minZ..maxZ) for (x in minX..maxX) {
                    checkBudget()
                    if (scope.intersectsChunk(dimension, x, z) && inView(x, z)) observe(x, z, tracked?.invoke(x, z))
                }
            }
            // Iterate actual per-player tracking areas, not holders x every online player.
            //? if <=1.20.1 {
            /*val center = player.lastSectionPos
            val distance = access.`ticksight$getViewDistance`()
            visitRange(center.x(), center.z(), distance + 1, { x, z -> ChunkMap.isChunkInRange(x, z, center.x(), center.z(), distance) })*/
            //?} else {
            val view = player.chunkTrackingView
            if (view is ChunkTrackingView.Positioned) visitRange(view.center.x, view.center.z, view.viewDistance + 1,
                { x, z -> view.contains(x, z) }, { x, z -> access.`ticksight$isChunkTracked`(player, x, z) })
            else view.forEach { pos ->
                checkBudget()
                if (scope.intersectsChunk(dimension, pos.x, pos.z)) observe(pos.x, pos.z, access.`ticksight$isChunkTracked`(player, pos.x, pos.z))
            }
            //?}
        }
        return result
    }

    private inner class TicketIndex {
        val direct = Long2ObjectOpenHashMap<MutableList<Int>>()
        // Separate level buckets avoid the chunks x every ticket Cartesian product.
        val buckets = HashMap<Pair<String, Int>, Long2ObjectOpenHashMap<MutableList<Pair<ChunkPos, Int>>>>()
        fun add(pos: ChunkPos, id: Int, channel: String, level: Int) {
            timeline.work(128)
            direct.getOrPut(packed(pos.x, pos.z)) { ArrayList() }.add(id)
            val bucket = packed(Math.floorDiv(pos.x, 4), Math.floorDiv(pos.z, 4))
            fun index(graph: String) {
                buckets.getOrPut(graph to level) { Long2ObjectOpenHashMap() }
                    .getOrPut(bucket) { ArrayList() }.add(pos to id)
            }
            if (channel == "both") { index("loading"); index("simulation") }
            else if (channel != "none") index(channel)
        }
        fun influences(x: Int, z: Int, loadingLevel: Int, simulationLevel: Int): List<TelemetryInfluence> {
            if (buckets.isEmpty() || loadingLevel > ChunkLevel.MAX_LEVEL && simulationLevel > ChunkLevel.MAX_LEVEL) return emptyList()
            val result = ArrayList<TelemetryInfluence>()
            for ((kind, index) in buckets) {
                val (channel, level) = kind
                val effective = if (channel == "simulation") simulationLevel else loadingLevel
                if (effective > ChunkLevel.MAX_LEVEL) continue
                val radius = effective.toLong() - level.toLong()
                if (radius <= 0) continue // radius zero is direct-only, already captured above.
                val minX = Math.floorDiv(x.toLong() - radius, 4).toInt()
                val maxX = Math.floorDiv(x.toLong() + radius, 4).toInt()
                val minZ = Math.floorDiv(z.toLong() - radius, 4).toInt()
                val maxZ = Math.floorDiv(z.toLong() + radius, 4).toInt()
                fun visit(values: List<Pair<ChunkPos, Int>>) {
                    for ((pos, source) in values) {
                        checkBudget()
                        val distance = max(abs(pos.x.toLong() - x), abs(pos.z.toLong() - z))
                        if (distance == 0L || distance > radius) continue
                        val computed = (level + distance).toInt()
                        timeline.temporary((result.size + 1) * 128L)
                        result.add(TelemetryInfluence(source, distance, computed,
                            if (computed == effective) "equal" else "candidate", channel))
                    }
                }
                // Huge/negative custom ticket levels must not turn an empty search into billions of buckets.
                if ((maxX.toLong() - minX + 1) * (maxZ.toLong() - minZ + 1) > index.size) {
                    for (bucket in index.long2ObjectEntrySet().fastIterator()) {
                        checkBudget()
                        if (ChunkPos.getX(bucket.longKey) in minX..maxX && ChunkPos.getZ(bucket.longKey) in minZ..maxZ) visit(bucket.value)
                    }
                } else for (bz in minZ..maxZ) for (bx in minX..maxX) {
                    checkBudget()
                    visit(index[packed(bx, bz)].orEmpty())
                }
            }
            if (result.size > 1) result.sortWith(influenceOrder)
            return result
        }
    }

    private fun tickets(level: ServerLevel, dimension: String, scope: TelemetryScope, players: Map<UUID, ServerPlayer>): TicketIndex {
        val result = TicketIndex()
        val access = level.chunkSource.chunkMap.distanceManager as DistanceManagerAccessor
        //? if >=26.1 {
        /*val storage = access.`ticksight$getTicketStorage`() as TicketStorageAccessor
        for (entry in storage.`ticksight$getTickets`().long2ObjectEntrySet()) {
            val pos = unpack(entry.longKey)
            val outside = !scope.intersectsChunk(dimension, pos.x, pos.z)
            for (ticket in entry.value) {
                checkBudget()
                if (outside && !scope.intersectsChunk(dimension, pos.x, pos.z,
                        (ChunkLevel.MAX_LEVEL.toDouble() - ticket.ticketLevel).coerceAtLeast(0.0))) continue
                val typeId = BuiltInRegistries.TICKET_TYPE.getKey(ticket.type)?.toString()
                val type = typeId ?: ticket.type.toString()
                val channel = if (ticket.type.doesLoad() && ticket.type.doesSimulate()) "both"
                    else if (ticket.type.doesSimulate()) "simulation" else if (ticket.type.doesLoad()) "loading" else "none"
                val id = timeline.source(TelemetryTicketSource(dimension, pos.x, pos.z, type, ticket.ticketLevel,
                    channel, typeId = typeId,
                    outsideScope = outside))
                result.add(pos, id, channel, ticket.ticketLevel)
            }
        }*/
        //?} else {
        val loading = access.`ticksight$getLoadingTickets`()
        val simulation = (access.`ticksight$getTickingTracker`() as TickingTrackerAccessor).`ticksight$getTickets`()
        for ((channel, entries) in listOf("loading" to loading, "simulation" to simulation)) {
            for (entry in entries.long2ObjectEntrySet()) {
                val pos = unpack(entry.longKey)
                val outside = !scope.intersectsChunk(dimension, pos.x, pos.z)
                for (ticket in entry.value) {
                    checkBudget()
                    if (outside && !scope.intersectsChunk(dimension, pos.x, pos.z,
                            (ChunkLevel.MAX_LEVEL.toDouble() - ticket.ticketLevel).coerceAtLeast(0.0))) continue
                    val rawKey = (ticket as TicketAccessor).`ticksight$getKey`()
                    // These are the loader's real private owner records, accessed through typed mixins.
                    var modId: String? = null
                    val key = when (rawKey) {
                        is NeoForgeTicketOwnerAccessor -> {
                            modId = rawKey.`ticksight$getModId`().toString()
                            rawKey.`ticksight$getOwner`()
                        }
                        //? if <=1.20.1 {
                        /*is ForgeTicketOwnerAccessor -> {
                            modId = rawKey.`ticksight$getModId`()
                            rawKey.`ticksight$getOwner`()
                        }*/
                        //?}
                        else -> rawKey
                    }
                    val uuid = key as? UUID
                    val scopedPlayer = uuid?.let(players::get)?.also(::rememberActor)
                    val entityOwner = if (scopedPlayer == null) uuid?.let(level::getEntity) else null
                    // A UUID key is observed provenance, never nearest-player attribution.
                    // Referenced outside watchers/owners may disclose identity, never their position/track.
                    val outsidePlayer = uuid != null && scopedPlayer == null && entityOwner == null
                    val owner = scopedPlayer?.let { TelemetryTicketOwner("player", it.stringUUID, it.gameProfile.name) }
                        ?: entityOwner?.let { TelemetryTicketOwner("entity", it.stringUUID, modId) }
                        ?: modId?.let { TelemetryTicketOwner("mod", name = it) }
                    val id = timeline.source(TelemetryTicketSource(dimension, pos.x, pos.z, ticket.type.toString(),
                        ticket.ticketLevel, channel, key = if (outsidePlayer) null else key?.toString(),
                        keyClass = rawKey?.javaClass?.name, owner = owner,
                        outsideScope = outside,
                        forceTicks = ChunkTelemetryPlatform.ticketForceTicks?.apply(ticket), modId = modId))
                    result.add(pos, id, channel, ticket.ticketLevel)
                }
            }
        }
        //?}
        return result
    }

    private fun simulationLevel(level: ServerLevel, pos: ChunkPos): Int {
        //? if >=26.1 {
        /*return level.chunkSource.chunkMap.distanceManager.getChunkLevel(packed(pos.x, pos.z), true)*/
        //?} else {
        return (level.chunkSource.chunkMap.distanceManager as DistanceManagerAccessor).`ticksight$getTickingTracker`().getLevel(pos)
        //?}
    }

    // These getters inspect completed futures/volatile state only; they do not schedule generation.
    //? if <=1.20.1 {
    /*private fun latestChunk(holder: ChunkHolder) = holder.lastAvailable
    private fun latestStatus(holder: ChunkHolder) = holder.lastAvailableStatus
    private fun ready(future: java.util.concurrent.CompletableFuture<com.mojang.datafixers.util.Either<net.minecraft.world.level.chunk.LevelChunk, ChunkHolder.ChunkLoadingFailure>>): Boolean =
        !future.isCompletedExceptionally && future.getNow(null)?.left()?.isPresent == true*/
    //?} else {
    private fun latestChunk(holder: ChunkHolder) = holder.latestChunk
    private fun latestStatus(holder: ChunkHolder) = holder.latestStatus
    private fun ready(future: java.util.concurrent.CompletableFuture<net.minecraft.server.level.ChunkResult<net.minecraft.world.level.chunk.LevelChunk>>): Boolean =
        !future.isCompletedExceptionally && future.getNow(null)?.isSuccess == true
    //?}
}
