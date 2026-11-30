package net.anixty.ticksight.server

import kotlinx.serialization.Serializable
import net.anixty.ticksight.agent.LocationRecorder
import net.anixty.ticksight.agent.LocationRecorder.*
import net.anixty.ticksight.agent.SpatialContracts
import net.anixty.ticksight.util.locationId
import net.anixty.ticksight.util.packedChunk
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.core.SectionPos
import net.minecraft.core.registries.BuiltInRegistries
//? if >=26.1 {
/*import net.minecraft.resources.Identifier as ResourceLocation
*///?} else {
import net.minecraft.resources.ResourceLocation
//?}
import net.minecraft.resources.ResourceKey
import net.minecraft.world.level.Level
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerChunkCache
import net.minecraft.world.entity.Entity
import net.minecraft.world.level.BlockEventData
import net.minecraft.world.level.LevelAccessor
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.level.block.entity.BlockEntityType
import net.minecraft.world.level.block.entity.TickingBlockEntity
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.chunk.LevelChunk
import net.minecraft.world.phys.BlockHitResult
import net.minecraft.world.level.material.Fluid
import net.minecraft.world.level.material.FluidState
import java.util.IdentityHashMap

@Serializable
data class LocationsReport(
    val scoped: Boolean,
    val ticks: List<Coverage>,
    val betweenTicks: List<Coverage>,
    val betweenBlocks: Map<String, List<ProfilingData.Entry>>,
    val betweenEntities: Map<String, List<ProfilingData.Entry>>,
    val hooks: List<String>,
    val skippedClasses: Int,
    val cutoff: String? = null,
    val queuedFrom: List<QueueSource> = emptyList(),
    val lateClasses: LateClassCoverage? = null,
    val phases: PhaseReport? = null,
    val spatialGain: List<SpatialGain> = emptyList(),
    val uninstrumentedReceiverTypes: Int = 0,
    val memoryCutoff: MemoryCutoff? = null
) {
    @Serializable
    data class MemoryCutoff(val reservedBytes: Long, val requestedBytes: Long, val limitBytes: Long)

    @Serializable
    data class QueueSource(val tick: Int, val betweenTicks: Boolean, val dimension: String,
                           val x: Int, val y: Int, val z: Int, val tasks: Int)

    @Serializable
    data class Coverage(
        val tick: Int,
        val elapsedNanos: Long,
        val exactNanos: Long,
        val chunkNanos: Long,
        val worldNanos: Long,
        val unknownNanos: Long,
        val outsideNanos: Long,
        val partial: Boolean,
        val callerNanos: Long = 0
    )

    @Serializable
    data class PhaseReport(
        val supported: List<String>,
        val handlers: List<PhaseHandler>,
        val handlerOverflow: Int
    )

    @Serializable
    data class PhaseHandler @JvmOverloads constructor(
        val phase: String,
        val name: String?,
        val resolved: Boolean,
        val sample: List<String>,
        val ticks: List<Coverage>,
        val locations: List<PhaseLocation>,
        val worlds: Map<String, List<Coverage>>,
        val betweenTicks: Boolean? = null,
        val dispatchRoot: String? = null
    )

    @Serializable
    data class PhaseLocation(val dimension: String, val operation: String?, val entry: ProfilingData.Entry)

    @Serializable
    data class SpatialGain(
        val tick: Int,
        val betweenTicks: Boolean,
        val partial: Boolean,
        val exactOutsideOrdinaryTicksNanos: Long,
        val chunkOutsideOrdinaryTicksNanos: Long,
        val newExactNanos: Long,
        val exactFromChunkNanos: Long,
        val changedExactNanos: Long,
        val newChunkNanos: Long
    )
}

internal class LocationProfile(
    private val server: MinecraftServer,
    private val area: ProfileArea?,
    private val target: ProfileTarget,
    private val memoryBudget: () -> Long,
    private val onStart: (Int, Long, Long) -> Unit,
    private val onEnd: () -> Unit
) : Bridge {
    private var settings = ServerSettings
    private val recorder = LocationRecorder(
        this,
        settings.callTraceHardTickLimitMs * 1_000_000L,
        memoryBudget(),
        settings.callTraceHeapReserveMiB * 1_048_576L
    )
    private var cacheAccess: CacheAccess? = null
    private val apiNames = IdentityHashMap<Any, String>()
    private val apiMethods = HashMap<Class<*>, LocationGetter>()
    private val dimensionNames = IdentityHashMap<ResourceKey<Level>, String>()
    private val entityTypes = IdentityHashMap<net.minecraft.world.entity.EntityType<*>, String>()
    private val lookupBlocks = IdentityHashMap<Block, String>()
    private val lookupFluids = IdentityHashMap<Fluid, String>()
    private val lookupBlockEntities = IdentityHashMap<BlockEntityType<*>, String>()
    private var lastChunkDimension: ResourceKey<Level>? = null
    private var lastChunk = 0L
    private var lastMembership = ChunkMembership.OUTSIDE
    private val smokeLevelGetter = object : ClassValue<LocationGetter>() {
        override fun computeValue(type: Class<*>): LocationGetter =
            LocationGetter.method(type, "getLevel", LevelAccessor::class.java)
    }
    private val smokeType = SpatialContracts.SMOKE_LOCATIONS.replace('/', '.')
    val cutoff get() = recorder.cutoff()
    fun lateClasses() = recorder.lateClasses().coverage()
    fun activate() = recorder.activate()
    fun use(agent: net.anixty.ticksight.agent.PreparedAgent) = recorder.use(agent)
    fun freeze() = recorder.freeze()

    override fun tickStarted(number: Int, millis: Long, nanos: Long) = onStart(number, millis, nanos)
    override fun tickEnded() = onEnd()
    override fun windowLimits(previous: Limits): Limits {
        val next = ServerSettings
        if (next === settings) return previous
        settings = next
        return Limits(next.callTraceHardTickLimitMs * 1_000_000L, memoryBudget(), next.callTraceHeapReserveMiB * 1_048_576L)
    }
    override fun isServer(receiver: Any?): Boolean = receiver === server || when (receiver?.javaClass?.name) {
        "net.minecraft.server.level.ServerChunkCache\$MainThreadExecutor", "net.minecraft.class_3215\$class_4212" -> true
        else -> false
    }

    override fun receiver(receiver: Any?): Point? = when (receiver) {
        is BlockEntity -> canonicalLevel(receiver.level)?.let {
            block(it, receiver.blockPos, "block_entity", cachedTypeName(lookupBlockEntities, receiver.type) {
                BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(receiver.type).toString()
            })
        }
        is Entity -> entity(receiver)
        else -> null
    }

    override fun mayBeReceiver(receiver: Any?): Boolean = receiver is Entity || receiver is BlockEntity

    override fun sameReceiverPoint(receiver: Any?, point: Point): Boolean {
        if (point.y() == null) return false
        return when (receiver) {
            is Entity -> {
                if (point.kind() != "entity" || point.entityId() != receiver.id || point.entityUuid() != receiver.stringUUID) return false
                val level = canonicalLevel(receiver.level()) ?: return false
                val pos = receiver.blockPosition()
                val selected = target === ProfileTarget.AllObjects || (target as? ProfileTarget.EntityTarget)?.entity === receiver
                val included = selected && inArea(level, receiver.x, receiver.y, receiver.z)
                samePoint(point, level, pos, included)
            }
            is BlockEntity -> {
                if (point.kind() != "block_entity") return false
                val level = canonicalLevel(receiver.level) ?: return false
                val pos = receiver.blockPos
                val type = lookupBlockEntities[receiver.type] ?: return false
                samePoint(point, level, pos, includedBlock(level, pos)) && point.label() == type
            }
            else -> false
        }
    }

    private fun samePoint(point: Point, level: ServerLevel, pos: BlockPos, included: Boolean): Boolean =
        point.dimension() == dimensionName(level) && point.x() == pos.x && point.y() == pos.y
            && point.z() == pos.z && point.included() == included

    override fun locate(kind: Int, receiver: Any?, first: Any?, second: Any?, world: Any?): Point? {
        if (kind == ENTITY) return entity(first as? Entity ?: return null)
        if (kind == ENTITY_OPERATION) {
            val target = receiver as? Entity ?: return null
            return entity(target)
        }

        // A spatial operation's own receiver or parameter supplies its dimension.
        // Mod-owned preview or proxy levels can run inside a genuine server event.
        val level = when (kind) {
            WORLD, BLOCK, FLUID, BLOCK_EVENT, NEIGHBOR, LEVEL_BLOCK_OPERATION -> canonicalLevel(receiver)
            CHUNK -> canonicalLevel((first as? LevelChunk)?.level)?.takeIf { it === receiver }
            CHUNK_BLOCK_OPERATION, CHUNK_OPERATION -> canonicalLevel((receiver as? LevelChunk)?.level)
            LEVEL_BLOCK_ENTITY -> canonicalLevel((receiver as? LevelChunk)?.level ?: receiver)
            BLOCK_INTERACTION, EXPLICIT_WORLD, WORLD_EVENT, RANDOM, RANDOM_FLUID, NEIGHBOR_STATE -> canonicalLevel(first)
            LEVEL_SECTION_OPERATION -> canonicalLevel((receiver as? ServerChunkCache)?.level)
            EXPLICIT_BLOCK_TARGET -> smokeLevel(receiver)
            BLOCK_ENTITY -> if (first is BlockEntity) canonicalLevel(first.level) else canonicalLevel(world)
            else -> null
        } ?: return null
        return when (kind) {
            WORLD, WORLD_EVENT, EXPLICIT_WORLD -> Point(dimensionName(level), null, null, null, "world", "Level", null, null,
                (area == null || area.dimension == level.dimension()) && when (target) {
                    ProfileTarget.AllObjects -> true
                    is ProfileTarget.Block -> target.dimension == level.dimension()
                    is ProfileTarget.EntityTarget -> target.entity.level() === level
                })
            CHUNK, CHUNK_OPERATION -> {
                val pos = ((if (kind == CHUNK) first else receiver) as? LevelChunk)?.pos ?: return null
                chunk(level, pos.x, pos.z, if (kind == CHUNK) "Chunk tick" else "Chunk operation")
            }
            LEVEL_SECTION_OPERATION -> {
                val section = first as? SectionPos ?: return null
                chunk(level, section.x(), section.z(), "Section lighting update")
            }
            EXPLICIT_BLOCK_TARGET -> {
                val pos = first as? BlockPos ?: return null
                if (pos is BlockPos.MutableBlockPos) return null
                block(level, pos, "block_operation", "Smoke source update")
            }
            LEVEL_BLOCK_OPERATION, CHUNK_BLOCK_OPERATION -> {
                val pos = first as? BlockPos ?: return null
                val block = (second as? BlockState)?.block?.let {
                    cachedTypeName(lookupBlocks, it) { BuiltInRegistries.BLOCK.getKey(it).toString() }
                }
                block(level, pos, "block_operation", block ?: "Block operation")
            }
            LEVEL_BLOCK_ENTITY -> {
                val target = first as? BlockEntity ?: return null
                block(level, target.blockPos, "block_entity_operation",
                    cachedTypeName(lookupBlockEntities, target.type) { BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(target.type).toString() })
            }
            BLOCK_INTERACTION -> block(level, (second as? BlockHitResult)?.blockPos ?: return null,
                "block_interaction", "Block interaction")
            BLOCK_ENTITY -> {
                val ticker = receiver as? TickingBlockEntity ?: return null
                block(level, ticker.pos, "block_entity", ticker.type)
            }
            BLOCK_EVENT -> {
                val event = first as? BlockEventData ?: return null
                block(level, event.pos(), "block_event", blockName(event.block()))
            }
            BLOCK -> {
                val pos = first as? BlockPos ?: return null
                if (second is Block) block(level, pos, "scheduled_block", blockName(second))
                else block(level, pos, "precipitation", "Precipitation tick")
            }
            FLUID -> block(level, first as? BlockPos ?: return null, "scheduled_fluid",
                (second as? Fluid)?.let(::fluidName) ?: "Scheduled fluid")
            NEIGHBOR -> block(level, first as? BlockPos ?: return null, "neighbor", "Neighbor update")
            NEIGHBOR_STATE -> block(level, second as? BlockPos ?: return null, "neighbor", "Neighbor update")
            RANDOM -> block(level, second as? BlockPos ?: return null, "random_block",
                (receiver as? BlockState)?.let { blockName(it.block) } ?: "Random block tick")
            RANDOM_FLUID -> block(level, second as? BlockPos ?: return null, "random_fluid",
                (receiver as? FluidState)?.let { fluidName(it.type) } ?: "Random fluid tick")
            else -> null
        }
    }

    private fun canonicalLevel(target: Any?): ServerLevel? =
        (target as? ServerLevel)?.takeIf { server.getLevel(it.dimension()) === it }

    private fun blockName(block: Block) = cachedTypeName(lookupBlocks, block) { BuiltInRegistries.BLOCK.getKey(block).toString() }
    private fun fluidName(fluid: Fluid) = cachedTypeName(lookupFluids, fluid) { BuiltInRegistries.FLUID.getKey(fluid).toString() }

    private fun smokeLevel(receiver: Any?): ServerLevel? {
        receiver ?: return null
        val type = receiver.javaClass
        if (type.name != smokeType) return null
        return canonicalLevel(smokeLevelGetter.get(type).read(receiver))
    }

    override fun locateLookup(kind: Int, receiver: Any?, first: Any?, second: Any?, state: Any?,
                              blockEntity: Any?, context: Any?, world: Any?): Point? {
        if (kind == CAPABILITY_OWNER) {
            val owner = receiver(receiver) ?: return null
            val isEntity = owner.entityId() != null
            val detail = LookupDetail(apiName(first, "getName"), side(second), null,
                owner.label().takeUnless { isEntity }, owner.label().takeIf { isEntity })
            return Point(owner.dimension(), owner.x(), owner.y(), owner.z(),
                if (isEntity) "entity_capability" else "capability",
                if (isEntity) "Entity capability" else "Block capability",
                owner.entityId(), owner.entityUuid(), owner.included(), detail)
        }
        if (kind == CACHED_CAPABILITY) {
            receiver ?: return null
            val access = cacheAccess?.takeIf { it.type === receiver.javaClass }
                ?: CacheAccess(receiver.javaClass).also { cacheAccess = it }
            val level = canonicalLevel(access.level.read(receiver)) ?: return null
            val pos = access.pos.read(receiver) as? BlockPos ?: return null
            val api = apiName(access.capability.read(receiver), "name")
            val side = side(access.context.read(receiver))
            val detail = if (api != null || side != null) LookupDetail(api, side, null, null, null) else null
            return block(level, pos, "capability", "Block capability", detail)
        }
        if (kind == CAPABILITY) {
            val level = canonicalLevel(first) ?: return null
            val pos = second as? BlockPos ?: return null
            val method = if (receiver?.javaClass?.name == "net.fabricmc.fabric.impl.lookup.block.BlockApiLookupImpl") "getId" else "name"
            val block = (state as? BlockState)?.block?.let {
                cachedTypeName(lookupBlocks, it) { BuiltInRegistries.BLOCK.getKey(it).toString() }
            }
            val entity = (blockEntity as? BlockEntity)?.takeIf { it.blockPos == pos && it.level === level }
                ?.type?.let { cachedTypeName(lookupBlockEntities, it) { BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(it).toString() } }
            val api = apiName(receiver, method)
            val side = side(context)
            val detail = if (api != null || side != null || block != null || entity != null)
                LookupDetail(api, side, block, entity, null) else null
            return block(level, pos, "capability", "Block capability", detail)
        }
        return locate(kind, receiver, first, second, world)
    }

    private class CacheAccess(val type: Class<*>) {
        val level = LocationGetter.method(type, "level", ServerLevel::class.java)
        val pos = LocationGetter.method(type, "pos", BlockPos::class.java)
        val context = LocationGetter.method(type, "context", Any::class.java)
        val capability = LocationGetter.field(type, "capability", "net.neoforged.neoforge.capabilities.BlockCapability")
    }

    private fun apiName(api: Any?, getter: String): String? {
        api ?: return null
        apiNames[api]?.let { return it }
        val type = api.javaClass
        if (!apiMethods.containsKey(type) && apiMethods.size < 16) {
            val result = if (getter == "getName") String::class.java else ResourceLocation::class.java
            apiMethods[type] = LocationGetter.method(type, getter, result)
        }
        val name = apiMethods[type]?.read(api)
        val id = when (name) {
            is String -> name
            is ResourceLocation -> name.toString()
            else -> return null
        }
        if (apiNames.size < 512) apiNames[api] = id
        return id
    }

    private fun side(context: Any?): String? = (context as? Direction)?.serializedName

    private fun entity(entity: Entity): Point? {
        val level = canonicalLevel(entity.level()) ?: return null
        val pos = entity.blockPosition()
        val selected = target === ProfileTarget.AllObjects || (target as? ProfileTarget.EntityTarget)?.entity === entity
        return Point(dimensionName(level), pos.x, pos.y, pos.z, "entity",
            cachedTypeName(entityTypes, entity.type) { BuiltInRegistries.ENTITY_TYPE.getKey(entity.type).toString() },
            entity.id, entity.stringUUID,
            selected && inArea(level, entity.x, entity.y, entity.z))
    }

    private fun dimensionName(level: ServerLevel): String = cachedTypeName(dimensionNames, level.dimension()) {
        level.dimension().locationId().toString()
    }

    private fun chunk(level: ServerLevel, x: Int, z: Int, label: String): Point {
        val dimension = level.dimension()
        val packed = packedChunk(x, z)
        if (dimension !== lastChunkDimension || packed != lastChunk) {
            lastMembership = area.chunkMembership(dimension, x, z)
            lastChunkDimension = dimension
            lastChunk = packed
        }
        // The area is fixed, but an entity target can move even between callbacks in this chunk.
        val membership = if (lastMembership == ChunkMembership.OUTSIDE) lastMembership else when (target) {
            ProfileTarget.AllObjects -> lastMembership
            is ProfileTarget.Block -> {
                if (target.dimension == dimension && (target.pos.x shr 4) == x && (target.pos.z shr 4) == z &&
                    inArea(level, target.pos.x + .5, target.pos.y + .5, target.pos.z + .5)) ChunkMembership.OVERLAP
                else ChunkMembership.OUTSIDE
            }
            is ProfileTarget.EntityTarget -> {
                val entity = target.entity
                if (entity.level() === level && (entity.blockX shr 4) == x && (entity.blockZ shr 4) == z &&
                    inArea(level, entity.x, entity.y, entity.z)) ChunkMembership.OVERLAP
                else ChunkMembership.OUTSIDE
            }
        }
        return Point(dimensionName(level), x shl 4, null, z shl 4,
            if (membership == ChunkMembership.OVERLAP) SCOPE_OVERLAP else "chunk", label, null, null, membership == ChunkMembership.INSIDE)
    }

    private fun block(level: ServerLevel, pos: BlockPos, kind: String, label: String, detail: LookupDetail? = null): Point {
        return Point(dimensionName(level), pos.x, pos.y, pos.z, kind, label, null, null,
            includedBlock(level, pos), detail)
    }

    private fun includedBlock(level: ServerLevel, pos: BlockPos): Boolean =
        (target === ProfileTarget.AllObjects || target is ProfileTarget.Block
            && target.dimension == level.dimension() && target.pos == pos)
            && inArea(level, pos.x + .5, pos.y + .5, pos.z + .5)

    private fun inArea(level: ServerLevel, x: Double, y: Double, z: Double) =
        area == null || area.dimension == level.dimension() && area.contains(x, y, z)

    data class Export(
        val coverage: LocationsReport,
        val blocks: Map<ResourceLocation, List<ProfilingData.Entry>>,
        val entities: Map<ResourceLocation, List<ProfilingData.Entry>>
    )

    fun report() = LocationReportEncoder.encode(recorder.result(), area != null || target !== ProfileTarget.AllObjects, lateClasses())
}

internal object LocationReportEncoder {
    private data class Sample(var nanos: Long = 0, var calls: Int = 0)
    private class CoverageSum {
        var elapsed = 0L
        var partial = false
        val nanos = HashMap<String, Long>()
    }
    private data class PhaseKey(val phase: String, val name: String?, val resolved: Boolean, val betweenTicks: Boolean, val dispatchRoot: String?)
    private data class MapPoint(val point: Point, val caller: Boolean, val targetDimension: String? = null)
    private data class PhasePoint(val location: MapPoint, val operation: String?)
    private class PhaseSum {
        val ticks = sortedMapOf<Int, CoverageSum>()
        val worlds = LinkedHashMap<String, MutableMap<Int, CoverageSum>>()
        val places = LinkedHashMap<PhasePoint, MutableMap<Int, Sample>>()
        var sample: List<String> = emptyList()
    }
    private class GainSum {
        var partial = false
        var outsideExact = 0L
        var outsideChunk = 0L
        var newExact = 0L
        var exactFromChunk = 0L
        var changedExact = 0L
        var newChunk = 0L
    }

    fun encode(result: Report, scoped: Boolean, lateClasses: LateClassCoverage): LocationProfile.Export {
        val ticks = sortedMapOf<Int, CoverageSum>()
        val between = sortedMapOf<Int, CoverageSum>()
        val places = LinkedHashMap<MapPoint, MutableMap<Int, Sample>>()
        val betweenPlaces = LinkedHashMap<MapPoint, MutableMap<Int, Sample>>()
        val phases = LinkedHashMap<PhaseKey, PhaseSum>()
        val tickGain = sortedMapOf<Int, GainSum>()
        val betweenGain = sortedMapOf<Int, GainSum>()
        val queueSources = ArrayList<LocationsReport.QueueSource>()
        for (window in result.windows()) {
            // Work before the first tick belongs to bucket 1 in the between-tick view.
            val number = window.tick().coerceAtLeast(1)
            val totals = (if (window.betweenTicks()) between else ticks).getOrPut(number, ::CoverageSum)
            val gain = (if (window.betweenTicks()) betweenGain else tickGain).getOrPut(number, ::GainSum)
            gain.partial = gain.partial || window.partial()
            for (origin in window.origins()) {
                val point = origin.point()
                queueSources.add(LocationsReport.QueueSource(number, window.betweenTicks(), point.dimension(),
                    point.x(), point.y(), point.z(), origin.tasks()))
            }
            totals.elapsed += window.elapsedNanos()
            totals.partial = totals.partial || window.partial()
            for (work in window.work()) {
                // The position is a whole column intersecting a finer selection. Its membership is unresolved.
                val granularity = if (work.point()?.kind() == SCOPE_OVERLAP) "unknown" else work.granularity()
                totals.nanos.merge(granularity, work.nanos(), Long::plus)
                val location = when (granularity) {
                    "exact", "chunk" -> MapPoint(work.point(), false)
                    else -> work.callerPoint()?.let { MapPoint(it, true, work.point()?.dimension()) }
                }
                if (location?.caller == true) totals.nanos.merge("caller", work.nanos(), Long::plus)
                recordGain(gain, work)
                if (work.phase() != null && work.nanos() > 0) {
                    val handler = work.handler()
                    val phase = phases.getOrPut(PhaseKey(work.phase(), handler?.name(), handler?.resolved() ?: false,
                        window.betweenTicks(), handler?.dispatchRoot()), ::PhaseSum)
                    if (phase.sample.isEmpty() && handler != null) phase.sample = handler.sample()
                    val part = phase.ticks.getOrPut(number, ::CoverageSum)
                    count(part, work, granularity, window.partial())
                    val point = work.point()
                    if (point != null && granularity == "world") {
                        val world = phase.worlds.getOrPut(point.dimension()) { sortedMapOf() }
                        count(world.getOrPut(number, ::CoverageSum), work, granularity, window.partial())
                    }
                    if (location != null) {
                        val spatial = phase.places.getOrPut(PhasePoint(location, work.operation())) { sortedMapOf() }
                        addSample(spatial.getOrPut(number, ::Sample), work)
                    }
                }
                if (location == null) continue
                val rows = if (window.betweenTicks()) betweenPlaces else places
                val sample = rows.getOrPut(location) { sortedMapOf() }.getOrPut(number, ::Sample)
                addSample(sample, work)
            }
        }
        fun coverage(rows: Map<Int, CoverageSum>) = rows.map { (tick, value) ->
            fun nanos(kind: String) = value.nanos[kind] ?: 0
            LocationsReport.Coverage(tick, value.elapsed, nanos("exact"), nanos("chunk"), nanos("world"),
                nanos("unknown"), nanos("outside"), value.partial, nanos("caller"))
        }
        val (blocks, entities) = entries(places)
        val (extraBlocks, extraEntities) = entries(betweenPlaces)
        val phaseReport = LocationsReport.PhaseReport(result.phases(), phases.map { (key, phase) ->
            LocationsReport.PhaseHandler(key.phase, key.name, key.resolved, phase.sample, coverage(phase.ticks),
                phase.places.map { (location, samples) ->
                    LocationsReport.PhaseLocation(location.location.point.dimension(), location.operation, entry(location.location, samples))
                }, phase.worlds.mapValues { coverage(it.value) }, key.betweenTicks, key.dispatchRoot)
        }, result.handlerOverflow())
        val spatialGain = spatialGain(tickGain, false) + spatialGain(betweenGain, true)
        val memoryCutoff = result.memoryCutoff()?.let {
            LocationsReport.MemoryCutoff(it.reservedBytes(), it.requestedBytes(), it.limitBytes())
        }
        return LocationProfile.Export(LocationsReport(scoped, coverage(ticks), coverage(between),
            extraBlocks, extraEntities, result.hooks(), result.skippedClasses(), result.cutoff(), queueSources, lateClasses,
            phaseReport, spatialGain, result.uninstrumentedReceiverTypes(), memoryCutoff),
            blocks.mapKeys { ResourceLocation.tryParse(it.key)!! },
            entities.mapKeys { ResourceLocation.tryParse(it.key)!! })
    }

    private fun spatialGain(gains: Map<Int, GainSum>, between: Boolean) = gains.map { (tick, g) ->
        LocationsReport.SpatialGain(tick, between, g.partial, g.outsideExact, g.outsideChunk,
            g.newExact, g.exactFromChunk, g.changedExact, g.newChunk)
    }

    private fun recordGain(gain: GainSum, work: Work) {
        val previous = work.previousPoint()?.takeIf { it.included() }
        if (work.granularity() == "exact") {
            gain.outsideExact += work.nanos() - work.tickerNanos()
            val next = work.point()
            when {
                previous?.x() == null -> gain.newExact += work.nanos()
                previous.y() == null -> gain.exactFromChunk += work.nanos()
                previous.dimension() != next.dimension() || previous.x() != next.x() ||
                    previous.y() != next.y() || previous.z() != next.z() -> gain.changedExact += work.nanos()
            }
        } else if (work.granularity() == "chunk") {
            gain.outsideChunk += work.nanos() - work.tickerNanos()
            if (previous?.x() == null) gain.newChunk += work.nanos()
        }
    }

    private fun count(sum: CoverageSum, work: Work, granularity: String, partial: Boolean) {
        sum.elapsed += work.nanos()
        sum.partial = sum.partial || partial
        sum.nanos.merge(granularity, work.nanos(), Long::plus)
        if (work.callerPoint() != null) sum.nanos.merge("caller", work.nanos(), Long::plus)
    }

    private fun addSample(sample: Sample, work: Work) {
        sample.nanos += work.nanos()
        sample.calls += work.calls()
    }

    private fun entries(rows: Map<MapPoint, Map<Int, Sample>>): Pair<Map<String, List<ProfilingData.Entry>>, Map<String, List<ProfilingData.Entry>>> {
        val blocks = LinkedHashMap<String, MutableList<ProfilingData.Entry>>()
        val entities = LinkedHashMap<String, MutableList<ProfilingData.Entry>>()
        for ((location, samples) in rows) {
            val selected = if (location.point.entityId() == null) blocks else entities
            selected.getOrPut(location.point.dimension()) { ArrayList() }.add(entry(location, samples))
        }
        return blocks to entities
    }

    private val emptyTrace = ProfilingData.SerializedTraceMap("", "", emptyList(), 0)

    private fun entry(location: MapPoint, samples: Map<Int, Sample>): ProfilingData.Entry {
        val point = location.point
        val times = LongArray(samples.size)
        val firstTick = samples.keys.first()
        var sparseTicks: IntArray? = null
        var calls: MutableMap<Int, Int>? = null
        var total = 0.0
        var peak = 0L
        var index = 0
        for ((tick, sample) in samples) {
            if (sparseTicks == null && tick != firstTick + index)
                sparseTicks = IntArray(samples.size) { firstTick + it }
            sparseTicks?.set(index, tick)
            if (sample.calls != 1) {
                if (calls == null) calls = HashMap()
                calls[index] = sample.calls
            }
            times[index++] = sample.nanos
            total += sample.nanos
            peak = maxOf(peak, sample.nanos)
        }
        val chunks = point.y() == null
        val pos = BlockPos(point.x() + if (chunks) 8 else 0, point.y() ?: 0, point.z() + if (chunks) 8 else 0)
        return ProfilingData.Entry(point.entityId(), pos, point.label(), total / times.size,
            times.size, emptyTrace, peak, ProfilingData.TickHistory(firstTick, times, sparseTicks, calls.orEmpty()),
            entityUuid = point.entityUuid(), locationKind = point.kind(),
            locationAttribution = if (location.caller) "caller" else null,
            locationTargetDimension = location.targetDimension,
            locationDetail = point.lookup()?.let {
                ProfilingData.LocationDetail(it.api(), it.side(), it.block(), it.blockEntity(), it.entity())
            })
    }
}

private const val SCOPE_OVERLAP = "chunk_scope_overlap"

private inline fun <T : Any> cachedTypeName(names: IdentityHashMap<T, String>, type: T, read: () -> String): String =
    names[type] ?: read().also { if (names.size < 512) names[type] = it }
