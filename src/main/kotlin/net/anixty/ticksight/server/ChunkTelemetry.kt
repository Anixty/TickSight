package net.anixty.ticksight.server

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap
import kotlinx.serialization.Serializable
import kotlin.math.ceil
import kotlin.math.floor

/** Server-thread observations at the end of a recorded tick, independent of object timings. */
@Serializable
data class ChunkTelemetry(
    val version: Int,
    val capturePoint: String,
    val scope: TelemetryScope,
    val dimensions: List<String>,
    val capabilities: TelemetryCapabilities,
    val states: List<TelemetryChunkState>,
    val ticketSources: List<TelemetryTicketSource>,
    val watcherSets: List<List<String>>,
    val directTicketSets: List<List<Int>>,
    val influences: List<TelemetryInfluence>,
    val influenceSets: List<List<Int>>,
    val frames: List<TelemetryFrame>,
    val completeThroughTick: Int,
    val truncated: TelemetryCutoff? = null,
    val actors: List<TelemetryActor> = emptyList()
)

/** XZ projection of the command scope. Bounds are block coordinates, max exclusive. */
@Serializable
data class TelemetryScope(
    val kind: String,
    val dimension: String? = null,
    val minX: Double? = null,
    val maxX: Double? = null,
    val minZ: Double? = null,
    val maxZ: Double? = null,
    val centerX: Double? = null,
    val centerZ: Double? = null,
    val radius: Double? = null,
    val rects: List<XzRect>? = null
) {
    internal fun chunkBounds(): ChunkBounds? {
        if (minX != null && maxX != null && minZ != null && maxZ != null)
            return ChunkBounds(floor(minX / 16).toInt(), (ceil(maxX / 16) - 1).toInt(),
                floor(minZ / 16).toInt(), (ceil(maxZ / 16) - 1).toInt())
        if (radius != null && centerX != null && centerZ != null)
            return ChunkBounds(floor((centerX - radius) / 16).toInt(), floor((centerX + radius) / 16).toInt(),
                floor((centerZ - radius) / 16).toInt(), floor((centerZ + radius) / 16).toInt())
        return null
    }

    fun contains(dimension: String, x: Double, z: Double): Boolean {
        if (this.dimension != null && this.dimension != dimension) return false
        if (minX != null && maxX != null && minX >= maxX || minZ != null && maxZ != null && minZ >= maxZ) return false
        if (minX != null && x < minX || maxX != null && x >= maxX ||
            minZ != null && z < minZ || maxZ != null && z >= maxZ) return false
        if (rects != null && rects.none { it.contains(x, z) }) return false
        if (radius != null && centerX != null && centerZ != null) {
            val dx = x - centerX; val dz = z - centerZ
            if (dx * dx + dz * dz > radius * radius) return false
        }
        return true
    }

    fun intersectsChunk(dimension: String, x: Int, z: Int, margin: Double = 0.0): Boolean {
        if (this.dimension != null && this.dimension != dimension) return false
        if (minX != null && maxX != null && minX >= maxX || minZ != null && maxZ != null && minZ >= maxZ) return false
        val startX = (x - margin) * 16; val startZ = (z - margin) * 16
        val endX = (x + margin + 1) * 16; val endZ = (z + margin + 1) * 16
        if (minX != null && endX <= minX || maxX != null && startX >= maxX ||
            minZ != null && endZ <= minZ || maxZ != null && startZ >= maxZ) return false
        if (rects != null && rects.none { it.intersects(startX, startZ, endX, endZ) }) return false
        if (radius != null && centerX != null && centerZ != null) {
            val dx = centerX - centerX.coerceIn(startX, endX)
            val dz = centerZ - centerZ.coerceIn(startZ, endZ)
            val distanceSquared = dx * dx + dz * dz
            if (distanceSquared > radius * radius || distanceSquared == radius * radius && (centerX >= endX || centerZ >= endZ)) return false
        }
        return true
    }
}

internal data class ChunkBounds(val minX: Int, val maxX: Int, val minZ: Int, val maxZ: Int) {
    fun fits(limit: Long): Boolean {
        val width = maxX.toLong() - minX + 1
        val depth = maxZ.toLong() - minZ + 1
        return width <= 0 || depth <= 0 || width <= limit / depth
    }
}

@Serializable
data class TelemetryCapabilities(
    val holders: String,
    val generationStatus: String,
    val tickets: String,
    val ticketOwners: String,
    val watchers: String,
    val clientRender: Boolean,
    val simulationLevel: Boolean,
    val pendingSends: String,
    val layers: RecordingLayers
)

@Serializable
data class TelemetryChunkKey(val dimension: Int, val x: Int, val z: Int)

@Serializable
data class TelemetryChunkUpdate(val dimension: Int, val x: Int, val z: Int, val state: Int)

@Serializable
data class TelemetryPlayer(val uuid: String, val name: String, val dimension: String, val x: Double, val y: Double, val z: Double)

/** Identity for a real watcher/ticket owner; no out-of-scope position or movement is disclosed. */
@Serializable
data class TelemetryActor(val uuid: String, val name: String)

@Serializable
data class TelemetryInfluence(val source: Int, val distance: Long, val computedLevel: Int, val relation: String, val channel: String)

@Serializable
data class TelemetryChunkState(
    val loaded: Boolean?,
    val fullStatus: String?,
    val generationStatus: String?,
    val targetGenerationStatus: String?,
    val ticketLevel: Int?,
    val simulationLevel: Int?,
    val fullReady: Boolean?,
    val blockTickingReady: Boolean?,
    val entityTickingReady: Boolean?,
    val visibleHolder: Boolean?,
    val watcherSet: Int?,
    val directTicketSet: Int?,
    val influenceSet: Int?,
    val blockTicking: Boolean?,
    val entityTicking: Boolean?,
    val forcedTicking: Boolean? = null,
    val managedSources: List<TelemetryManagedSource> = emptyList(),
    val pendingUnload: Boolean? = null,
    val inViewSet: Int? = null,
    val pendingSendSet: Int? = null
)

@Serializable
data class TelemetryManagedSource(
    val kind: String,
    val mode: String,
    val modId: String,
    val key: String?,
    val keyClass: String?,
    val owner: TelemetryTicketOwner?
)

@Serializable
data class TelemetryTicketOwner(val kind: String, val uuid: String? = null, val name: String? = null)

@Serializable
data class TelemetryTicketSource(
    val dimension: String,
    val x: Int,
    val z: Int,
    val type: String,
    val level: Int,
    val channel: String,
    val typeId: String? = null,
    val key: String? = null,
    val keyClass: String? = null,
    val owner: TelemetryTicketOwner? = null,
    val outsideScope: Boolean = false,
    val forceTicks: Boolean? = null,
    val modId: String? = null
)

@Serializable
data class TelemetryFrame(
    val tick: Int,
    val chunks: List<TelemetryChunkUpdate>,
    val removedChunks: List<TelemetryChunkKey>,
    val players: List<TelemetryPlayer>,
    val removedPlayers: List<String>,
    val baseline: Boolean = false,
    val scope: TelemetryScope? = null
)

@Serializable
data class TelemetryCutoff(val tick: Int, val reason: String)

/** Delta/dictionary encoder; never publishes a half-captured frame. No Minecraft references. */
internal class TelemetryTimeline(val scope: TelemetryScope, private var maxBytes: Long, ticketDataRecorded: Boolean = true,
    visibilityRecorded: Boolean = true, private var maxWireBytes: Long = maxBytes) {
    private val states = LinkedHashMap<TelemetryChunkState, Int>()
    private val sources = if (ticketDataRecorded) LinkedHashMap<TelemetryTicketSource, Int>() else null
    private val watchers = if (visibilityRecorded) LinkedHashMap<List<String>, Int>() else null
    private val directTickets = if (ticketDataRecorded) LinkedHashMap<List<Int>, Int>() else null
    private val influences = if (ticketDataRecorded) LinkedHashMap<TelemetryInfluence, Int>() else null
    private val influenceSets = if (ticketDataRecorded) LinkedHashMap<List<Int>, Int>() else null
    private val frames = ArrayList<TelemetryFrame>()
    // One primitive comparison table per dimension. The sign bit marks this frame;
    // dictionary ids are nonnegative list indexes and cannot reach Int.MAX_VALUE.
    private inner class ChunkIndex : Long2IntOpenHashMap(1) {
        init { defaultReturnValue(-1) }
        val tableBytes: Long get() = 32L + 12L * (n.toLong() + 1)

        override fun rehash(newN: Int) {
            val old = tableBytes
            ensureMemory(32L + 12L * (newN.toLong() + 1))
            super.rehash(newN)
            indexBytes += tableBytes - old
        }
    }
    private val liveChunks = HashMap<Int, ChunkIndex>()
    private var indexBytes = 0L
    private var trackedChunks = 0
    private var frameMark = 0
    private var frameTick = 0
    private var observed = 0
    private var updates = ArrayList<TelemetryChunkUpdate>()
    private var previousPlayers: Map<String, TelemetryPlayer> = emptyMap()
    private var previousScope = scope
    private var retained = 0L
    private var wire = 0L
    private var working = 0L
    private var temporary = 0L
    var cutoff: TelemetryCutoff? = null
        private set

    fun stop(tick: Int, reason: String) {
        if (cutoff != null) return
        cutoff = TelemetryCutoff(tick, reason)
        // Committed frames own their deltas. Discard staging and the mutable comparison index.
        updates = ArrayList()
        liveChunks.clear()
        previousPlayers = emptyMap()
        indexBytes = 0
    }
    private fun ensureMemory(bytes: Long) {
        if (bytes > maxBytes - retained - indexBytes - previousPlayers.size * 160L - working - temporary)
            throw TelemetryLimit("memory")
    }
    private fun reserve(memoryBytes: Long, wireBytes: Long) {
        ensureMemory(memoryBytes)
        if (wireBytes > maxWireBytes - wire) throw TelemetryLimit("report_size")
        retained += memoryBytes
        wire += wireBytes
    }

    fun beginFrame(tick: Int, memoryLimit: Long = maxBytes, wireLimit: Long = maxWireBytes) {
        check(cutoff == null)
        require(tick > frameTick)
        frameTick = tick
        maxBytes = memoryLimit
        maxWireBytes = wireLimit
        frameMark = frameMark xor Int.MIN_VALUE
        observed = 0
        working = 0
        temporary = 0
        updates = ArrayList()
        reserve(256L, 256L)
    }
    fun dimensionStart() = working
    fun finishDimension(start: Long) { working = start }
    fun actor(value: TelemetryActor) {
        val bytes = 160L + textBytes(value.uuid) + 2 * textBytes(value.name)
        reserve(bytes, bytes)
    }
    fun work(bytes: Long) {
        ensureMemory(bytes)
        working += bytes
    }
    fun temporary(bytes: Long) {
        ensureMemory(bytes - temporary)
        temporary = bytes
    }

    private fun textBytes(value: String?): Long {
        if (value == null) return 4
        var bytes = 2L
        for (c in value) bytes += when {
            c == '"' || c == '\\' -> 2
            c.code < 32 -> 6
            c.code < 128 -> 1
            c.code < 2048 -> 2
            else -> 3 // Also bounds the pair of UTF-16 surrogates used for a four-byte code point.
        }
        return bytes
    }

    fun watcherSet(value: List<String>): Int {
        val table = checkNotNull(watchers)
        return table[value] ?: run {
            reserve(80L + 96L * value.size, 4L + 42L * value.size)
            table.size.also { table[value.toList()] = it }
        }
    }

    fun trackedWatcherSet(view: List<String>, pending: List<String>, viewId: Int): Int {
        if (pending.isEmpty()) return viewId
        if (pending.size == view.size) return watcherSet(emptyList())
        // Both lists follow the same player order. Pending sends are a subset of the view.
        temporary(32L + 8L * (view.size - pending.size))
        try {
            val tracked = ArrayList<String>(view.size - pending.size)
            var next = 0
            for (uuid in view) {
                if (next < pending.size && uuid == pending[next]) next++ else tracked.add(uuid)
            }
            return watcherSet(tracked)
        } finally { temporary = 0 }
    }

    fun directTicketSet(value: List<Int>): Int {
        val table = checkNotNull(directTickets)
        return table[value] ?: run {
            reserve(80L + 24L * value.size, 4L + 12L * value.size)
            table.size.also { table[value.toList()] = it }
        }
    }

    fun influenceSet(value: List<TelemetryInfluence>): Int {
        val links = checkNotNull(influences)
        val sets = checkNotNull(influenceSets)
        if (value.isEmpty()) return sets[emptyList()] ?: run {
            reserve(80L, 4L)
            sets.size.also { sets[emptyList()] = it }
        }
        // Candidate link objects, the sorted list and the new ref list overlap with dictionary allocation.
        temporary(80L + value.size * 160L)
        try {
            val refs = value.map { link -> links[link] ?: run {
                reserve(112L, 144L)
                links.size.also { links[link] = it }
            } }
            return sets[refs] ?: run {
                reserve(80L + 24L * refs.size, 4L + 12L * refs.size)
                sets.size.also { sets[refs] = it }
            }
        } finally { temporary = 0 }
    }

    fun state(value: TelemetryChunkState): Int = states[value] ?: run {
        val strings = textBytes(value.fullStatus) + textBytes(value.generationStatus) + textBytes(value.targetGenerationStatus)
        val managed = value.managedSources.sumOf { 384L + 6L * (it.modId.length + (it.key?.length ?: 0) + (it.keyClass?.length ?: 0)) }
        reserve(256L + 2L * strings + managed, 448L + strings + managed)
        states.size.also { states[value] = it }
    }

    fun source(value: TelemetryTicketSource): Int {
        val table = checkNotNull(sources)
        return table[value] ?: run {
        // Conservative retained/wire bound including JSON escaping, rather than an unbounded string cache.
        val strings = textBytes(value.dimension) + textBytes(value.type) + textBytes(value.typeId) + textBytes(value.modId) +
            textBytes(value.key) + textBytes(value.keyClass) + textBytes(value.owner?.name)
        reserve(320L + 2L * strings, 320L + strings)
            table.size.also { table[value] = it }
        }
    }

    fun observeChunk(dimension: Int, packed: Long, state: Int) {
        val index = liveChunks.getOrPut(dimension) {
            ensureMemory(384L)
            ChunkIndex().also { indexBytes += 256L + it.tableBytes }
        }
        val prior = index.put(packed, state or frameMark)
        if (prior == -1) trackedChunks++ else check((prior and Int.MIN_VALUE) != frameMark)
        observed++
        if (prior != -1 && (prior and Int.MAX_VALUE) == state) return
        reserve(64L, 80L)
        updates.add(TelemetryChunkUpdate(dimension, packed.toInt(), (packed shr 32).toInt(), state))
    }

    fun finishFrame(scope: TelemetryScope, players: List<TelemetryPlayer>,
               checkBudget: () -> Unit = {}, beforeCommit: () -> Unit = {}) {
        val removed = ArrayList<TelemetryChunkKey>()
        if (observed != trackedChunks) for ((dimension, index) in liveChunks) {
            val iterator = index.long2IntEntrySet().fastIterator()
            while (iterator.hasNext()) {
                checkBudget()
                val item = iterator.next()
                if ((item.intValue and Int.MIN_VALUE) == frameMark) continue
                reserve(48L, 64L)
                val key = item.longKey
                removed.add(TelemetryChunkKey(dimension, key.toInt(), (key shr 32).toInt()))
                iterator.remove()
                trackedChunks--
            }
        }
        work(players.size * 160L)
        val nextPlayers = players.associateBy { checkBudget(); it.uuid }
        val playerUpdates = players.filter {
            checkBudget()
            previousPlayers[it.uuid] != it
        }
        val removedPlayers = previousPlayers.keys.filter { checkBudget(); it !in nextPlayers }
        val playerBytes = playerUpdates.sumOf { 384L + (it.name.length + it.dimension.length) * 6L } + removedPlayers.size * 80L
        reserve(playerBytes, playerBytes)
        beforeCommit()
        frames.add(TelemetryFrame(frameTick, updates, removed, playerUpdates, removedPlayers, frames.isEmpty(),
            scope.takeUnless { it == previousScope }))
        previousPlayers = nextPlayers
        previousScope = scope
        working = 0
    }

    fun snapshot(dimensions: List<String>, capabilities: TelemetryCapabilities, actors: List<TelemetryActor> = emptyList()): ChunkTelemetry {
        // A budget failure may intern a value before the frame can commit. Publish only referenced facts.
        // This runs on the existing report worker, after all Minecraft access has stopped.
        val allStates = states.keys.toList()
        val allSources = sources?.keys?.toList().orEmpty()
        val allWatchers = watchers?.keys?.toList().orEmpty()
        val allDirect = directTickets?.keys?.toList().orEmpty()
        val allInfluences = influences?.keys?.toList().orEmpty()
        val allInfluenceSets = influenceSets?.keys?.toList().orEmpty()
        val usedStates = BooleanArray(allStates.size)
        frames.forEach { frame -> frame.chunks.forEach { usedStates[it.state] = true } }
        val usedWatchers = BooleanArray(allWatchers.size)
        val usedDirect = BooleanArray(allDirect.size)
        val usedInfluenceSets = BooleanArray(allInfluenceSets.size)
        allStates.forEachIndexed { index, state -> if (usedStates[index]) {
            state.watcherSet?.let { usedWatchers[it] = true }
            state.inViewSet?.let { usedWatchers[it] = true }
            state.pendingSendSet?.let { usedWatchers[it] = true }
            state.directTicketSet?.let { usedDirect[it] = true }
            state.influenceSet?.let { usedInfluenceSets[it] = true }
        } }
        val usedSources = BooleanArray(allSources.size)
        val usedInfluences = BooleanArray(allInfluences.size)
        allDirect.forEachIndexed { index, values -> if (usedDirect[index]) values.forEach { usedSources[it] = true } }
        allInfluenceSets.forEachIndexed { index, values -> if (usedInfluenceSets[index]) values.forEach { usedInfluences[it] = true } }
        allInfluences.forEachIndexed { index, value -> if (usedInfluences[index]) usedSources[value.source] = true }
        fun publishedActors(states: List<TelemetryChunkState>, watchers: List<List<String>>,
                            sources: List<TelemetryTicketSource>): List<TelemetryActor> {
            if (actors.isEmpty()) return emptyList()
            val referenced = HashSet<String>()
            states.forEach { state ->
                state.watcherSet?.let { referenced.addAll(watchers[it]) }
                state.inViewSet?.let { referenced.addAll(watchers[it]) }
                state.pendingSendSet?.let { referenced.addAll(watchers[it]) }
                state.managedSources.forEach { it.owner?.uuid?.let(referenced::add) }
            }
            sources.forEach { it.owner?.uuid?.let(referenced::add) }
            frames.forEach { frame -> frame.players.forEach { referenced.add(it.uuid) } }
            return actors.filter { it.uuid in referenced }
        }
        // A fully referenced dictionary already uses its published ids. Reuse its
        // immutable states and links while the object histories are being exported.
        if (listOf(usedStates, usedSources, usedWatchers, usedDirect, usedInfluences, usedInfluenceSets).all { used -> used.all { it } })
            return ChunkTelemetry(2, "server_tick_end", scope, dimensions, capabilities, allStates, allSources, allWatchers,
                allDirect, allInfluences, allInfluenceSets, frames.toList(), frames.lastOrNull()?.tick ?: 0, cutoff,
                publishedActors(allStates, allWatchers, allSources))
        fun ids(used: BooleanArray): IntArray {
            var next = 0
            return IntArray(used.size) { index -> if (used[index]) next++ else -1 }
        }
        val stateIds = ids(usedStates); val sourceIds = ids(usedSources)
        val watcherIds = ids(usedWatchers); val directIds = ids(usedDirect)
        val influenceIds = ids(usedInfluences); val influenceSetIds = ids(usedInfluenceSets)
        val keptWatchers = allWatchers.filterIndexed { index, _ -> usedWatchers[index] }
        val keptDirect = allDirect.filterIndexed { index, _ -> usedDirect[index] }.map { values -> values.map { sourceIds[it] } }
        val keptInfluences = allInfluences.filterIndexed { index, _ -> usedInfluences[index] }.map { it.copy(source = sourceIds[it.source]) }
        val keptInfluenceSets = allInfluenceSets.filterIndexed { index, _ -> usedInfluenceSets[index] }.map { values -> values.map { influenceIds[it] } }
        val keptStates = allStates.filterIndexed { index, _ -> usedStates[index] }.map { state -> state.copy(
            watcherSet = state.watcherSet?.let { watcherIds[it] }, directTicketSet = state.directTicketSet?.let { directIds[it] }, influenceSet = state.influenceSet?.let { influenceSetIds[it] },
            inViewSet = state.inViewSet?.let { watcherIds[it] }, pendingSendSet = state.pendingSendSet?.let { watcherIds[it] }
        ) }
        val keptSources = allSources.filterIndexed { index, _ -> usedSources[index] }
        val publishedFrames = if (usedStates.indices.all { !usedStates[it] || stateIds[it] == it }) frames.toList()
            else frames.map { frame -> frame.copy(chunks = frame.chunks.map { it.copy(state = stateIds[it.state]) }) }
        return ChunkTelemetry(2, "server_tick_end", scope, dimensions, capabilities, keptStates, keptSources,
            keptWatchers, keptDirect, keptInfluences, keptInfluenceSets,
            publishedFrames,
            frames.lastOrNull()?.tick ?: 0, cutoff, publishedActors(keptStates, keptWatchers, keptSources))
    }
}

internal class TelemetryLimit(val reason: String) : RuntimeException(null, null, false, false)
