@file:UseSerializers(
    EntitySerializer::class,
    ResourceLocationSerializer::class,
    BlockEntitySerializer::class,
    BlockPosSerializer::class
)

package net.anixty.ticksight.server

import it.unimi.dsi.fastutil.ints.Int2LongOpenHashMap
import net.anixty.ticksight.util.locationId

import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers
import kotlinx.serialization.json.*
import net.minecraft.core.BlockPos
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.resources.ResourceKey
//? if >=26.1 {
/*
import net.minecraft.resources.Identifier as ResourceLocation
*/
//?} else {
import net.minecraft.resources.ResourceLocation
//?}
import net.minecraft.world.entity.Entity
import net.minecraft.world.level.Level
import net.anixty.ticksight.net.*

fun getPosition(obj: Any?): BlockPos =
    when (obj) {
        is Entity -> obj.blockPosition()
        is BlockPos -> obj
        else -> BlockPos.ZERO
    }

@Serializable
data class ProfilingData(
    val entities: Map<ResourceLocation, List<Entry>>,
    val blocks: Map<ResourceLocation, List<Entry>>,
    val traces: SerializedTraceMap?,
    val ticks: Int,
    val peakMode: Boolean = false,
    val timelineTicks: Int,
    val callTrace: CallTraceReport? = null,
    val tickStarts: TickTimeline? = null,
    val chunkTelemetry: ChunkTelemetry? = null,
    val locations: LocationsReport? = null
) {
    internal fun forOverlay(): ProfilingData {
        val spatial = locations
        if (spatial != null) return copy(entities = emptyMap(), blocks = positionOverlay(spatial),
            callTrace = null, chunkTelemetry = null, locations = null)
        return copy(
            entities = entities.mapValues { (_, entries) -> entries.map { it.copy(tickHistory = null, callTargetId = null) } },
            blocks = blocks.mapValues { (_, entries) -> entries.map { it.copy(tickHistory = null, callTargetId = null) } },
            callTrace = null, chunkTelemetry = null
        )
    }

    /** The in-world renderer draws block coordinates. Chunk-only work has no measured Y.
     * A moving entity contributes at each observed position, including work between ticks. */
    private fun positionOverlay(spatial: LocationsReport): Map<ResourceLocation, List<Entry>> {
        val places = LinkedHashMap<ResourceLocation, MutableMap<BlockPos, MutableList<Entry>>>()
        fun add(dimension: ResourceLocation, entries: List<Entry>) {
            val byPosition = places.getOrPut(dimension) { LinkedHashMap() }
            for (entry in entries) if (entry.locationKind != "chunk") {
                byPosition.getOrPut(entry.position) { ArrayList() }.add(entry)
            }
        }
        for ((dimension, entries) in blocks) add(dimension, entries)
        for ((dimension, entries) in entities) add(dimension, entries)
        for ((dimension, entries) in spatial.betweenBlocks) add(ResourceLocation.tryParse(dimension)!!, entries)
        for ((dimension, entries) in spatial.betweenEntities) add(ResourceLocation.tryParse(dimension)!!, entries)
        return places.mapValues { (_, positions) -> positions.values.map { entries ->
            val first = entries.first()
            // Native location rows always have a history. Combine measurements from the same
            // server tick before computing a peak, and count that tick only once for averages.
            val representative = first.copy(entityId = null, entityUuid = null, locationDetail = null,
                locationKind = if (first.locationAttribution == "host") first.locationKind else "mapped_position",
                tickHistory = null, callTargetId = null)
            if (entries.size == 1) representative else {
                val byTick = Int2LongOpenHashMap()
                for (entry in entries) {
                    val history = checkNotNull(entry.tickHistory)
                    history.times.forEachIndexed { index, time ->
                        byTick.addTo(history.ticks?.get(index) ?: (history.firstTick + index), time)
                    }
                }
                val hasCaller = entries.any { it.locationAttribution == "caller" }
                val callerOnly = hasCaller && entries.all { it.locationAttribution == "caller" }
                val hasHost = entries.any { it.locationAttribution == "host" }
                val hostOnly = hasHost && entries.all { it.locationAttribution == "host" }
                representative.copy(type = if (entries.all { it.type == first.type }) first.type else "Mapped work",
                    locationAttribution = if (callerOnly) "caller" else if (hostOnly) "host" else null,
                    locationTargetDimension = first.locationTargetDimension?.takeIf { target ->
                        callerOnly && entries.all { it.locationTargetDimension == target }
                    },
                    locationKind = when {
                        hasHost && !hostOnly -> "mapped_position_with_host"
                        hostOnly && entries.all { it.locationKind == first.locationKind } -> first.locationKind
                        hostOnly -> "mapped_context"
                        hasCaller && !callerOnly -> "mapped_position_with_call_source"
                        else -> "mapped_position"
                    },
                    rate = byTick.values.sumOf { it.toDouble() } / byTick.size, ticks = byTick.size,
                    peak = byTick.values.maxOrNull() ?: 0)
            }
        } }
    }

    companion object {
        fun create(
            entities: Map<Entity, Profiler.TimingData>,
            blocks: Map<ResourceKey<Level>, Map<Profiler.BlockTarget, Profiler.TimingData>>,
            ticks: Int,
            traceMap: TraceMap? = null,
            peakMode: Boolean = false,
            timelineTicks: Int,
            callTrace: CallTraceReport? = null,
            tickStarts: TickTimeline? = null,
            chunkTelemetry: ChunkTelemetry? = null
        ): ProfilingData {
            val entityEntries =
                entities
                    .asIterable()
                    .groupBy { it.key.level().dimension().locationId() }
                    .mapValues { (_, entries) ->
                        entries.map { (entity, data) ->
                            Entry(entity, BuiltInRegistries.ENTITY_TYPE.getKey(entity.type).toString(), data, "entity")
                        }
                    }

            val blockEntries =
                blocks
                    .map { (level, posMap) ->
                        level.locationId() to posMap.map { (target, data) -> Entry(target.position, data.name, data, target.locationKind) }
                    }
                    .toMap()

            return ProfilingData(
                entityEntries,
                blockEntries,
                traceMap?.let { SerializedTraceMap.create(it) },
                ticks,
                peakMode,
                timelineTicks,
                callTrace,
                tickStarts,
                chunkTelemetry
            )
        }
    }

    @Serializable
    data class Entry(
        val entityId: Int? = null,
        val position: BlockPos,
        val type: String,
        val rate: Double,
        val ticks: Int,
        val traces: SerializedTraceMap,
        val peak: Long,
        val tickHistory: TickHistory? = null,
        val callTargetId: Int? = null,
        val entityUuid: String? = null,
        val locationKind: String? = null,
        val locationDetail: LocationDetail? = null,
        val locationAttribution: String? = null,
        val locationTargetDimension: String? = null
    ) {
        @JvmOverloads constructor(
            obj: Any,
            type: String,
            data: Profiler.TimingData,
            locationKind: String? = null
        ) : this(
            (obj as? Entity)?.id,
            getPosition(obj),
            type,
            data.time.toDouble() / data.ticks.toDouble(),
            data.ticks,
            data.serializedTrace(),
            data.peak,
            data.tickHistory(),
            data.callTargetId,
            (obj as? Entity)?.uuid?.toString(),
            locationKind
        )
    }

    @Serializable
    data class LocationDetail(
        val api: String? = null,
        val side: String? = null,
        val block: String? = null,
        val blockEntity: String? = null,
        val entity: String? = null,
        val component: String? = null,
        val item: String? = null,
        val portKey: String? = null
    )

    @Serializable
    data class TickHistory(
        val firstTick: Int,
        val times: LongArray,
        // Null for consecutive ticks. Calls and traces use the same array index as times.
        val ticks: IntArray? = null,
        val calls: Map<Int, Int> = emptyMap(),
        val traces: Map<Int, SerializedTraceMap> = emptyMap()
    )

    @Serializable
    data class SerializedTraceMap(
        val className: String,
        val methodName: String,
        val children: List<SerializedTraceMap>,
        val count: Int
    ) {
        companion object {
            fun create(traceMap: TraceMap): SerializedTraceMap {
                // A timing-only report has no sampled methods to remap or mappings to download.
                if (traceMap.count > 0) Remapper.transform(traceMap)

                return SerializedTraceMap(
                    traceMap.className,
                    traceMap.methodName,
                    traceMap.children
                        .map { (_, map) ->
                            SerializedTraceMap.create(map)
                        }
                        .sortedByDescending { it.count },
                    traceMap.count
                )
            }
        }

        val classMethod
            get() = "$className.$methodName"
    }
}

@Serializable data class DataWithDiagnostics(val data: ProfilingData, val diagnostics: JsonObject)
