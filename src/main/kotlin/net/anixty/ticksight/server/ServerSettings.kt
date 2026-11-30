package net.anixty.ticksight.server

import dev.architectury.platform.Platform
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import net.anixty.ticksight.TickSight
import org.apache.logging.log4j.LogManager
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.AtomicMoveNotSupportedException
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

val configFile = Platform.getConfigFolder().resolve("ticksight.json")
private val playerIdPattern = Regex("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")
private val settingsJson = Json { encodeDefaults = true }
@Volatile var ServerSettings = loadSettings()

internal const val NANOS_PER_MILLISECOND = 1_000_000.0
internal const val MIN_SAMPLING_INTERVAL_MS = 1.0 / NANOS_PER_MILLISECOND
// Keep the converted delay within Double's exact integer range. A delay plus
// jitter then fits comfortably in the signed Long used for nanoTime differences.
internal const val MAX_SAMPLING_DELAY_MS = (1L shl 53) / NANOS_PER_MILLISECOND
// Keep the config usable before the optional bootstrap agent is attached.
internal const val MAX_AGENT_BATCH_LIMIT = 256
internal const val MAX_AGENT_PREPARE_THREADS = 8
internal const val LEGACY_RECORDING_MEMORY_SETTING = "callTraceMemoryLimitMiB"
private const val DEFAULT_AGENT_PREPARE_THREADS = 4

@Serializable
enum class StartupAgentMode(val token: String) {
    @SerialName("off") OFF("off"),
    @SerialName("locations") LOCATIONS("locations"),
    @SerialName("calls") CALLS("calls"),
    @SerialName("all") ALL("all");

    internal val mode get() = AgentModes.entries.firstOrNull { it.command == token }

    companion object {
        internal fun fromToken(token: String) = entries.firstOrNull { it.token == token }
    }
}

@Serializable
data class ServerSettingsData(
    var traceInterval: Double = 3.0,
    var deviation: Double = 1.0,
    var allPlayersAllowed: Boolean = false,
    var allowedPlayers: MutableSet<String> = mutableSetOf(),
    var includeJvmArgs: Boolean = true,
    var uploadURL: String = "https://ticksight.anixty.net/v1/add",
    var callTraceTickLimitMs: Int = 1536,
    var callTraceMaxRepeats: Int = 128,
    var callTraceHardTickLimitMs: Int = 5000,
    var recordingMemoryLimitMiB: Int = 1024,
    var callTraceHeapReserveMiB: Int = 256,
    var agentRetransformBudgetMsPerTick: Int = 500,
    var agentMaxClassesPerBatch: Int = 64,
    var agentPrepareThreads: Int = DEFAULT_AGENT_PREPARE_THREADS,
    var agentResetTickLag: Boolean = true,
    var agentCacheMinMsPerTick: Double = 0.0,
    var agentCacheMaxMsPerTick: Double = 1.0,
    var agentProgressIntervalSeconds: Int = 7,
    var agentPrepareOnStart: StartupAgentMode = StartupAgentMode.OFF,
    var agentReminderIntervalSeconds: Int = 180
) {
    internal fun validate() {
        require(recordingMemoryLimitMiB >= 1) { "recordingMemoryLimitMiB must be positive." }
        require(agentReminderIntervalSeconds >= 0) { "agentReminderIntervalSeconds must be zero or positive." }
        require(traceInterval.isFinite() && traceInterval in MIN_SAMPLING_INTERVAL_MS..MAX_SAMPLING_DELAY_MS) {
            "traceInterval must be between 1 nanosecond and $MAX_SAMPLING_DELAY_MS milliseconds."
        }
        require(deviation.isFinite() && deviation in 0.0..MAX_SAMPLING_DELAY_MS) {
            "deviation must be between 0 and $MAX_SAMPLING_DELAY_MS milliseconds."
        }
        require(agentRetransformBudgetMsPerTick >= 1) { "agentRetransformBudgetMsPerTick must be at least 1." }
        require(agentMaxClassesPerBatch in 1..MAX_AGENT_BATCH_LIMIT) {
            "agentMaxClassesPerBatch must be between 1 and $MAX_AGENT_BATCH_LIMIT."
        }
        require(agentPrepareThreads in 1..MAX_AGENT_PREPARE_THREADS) {
            "agentPrepareThreads must be between 1 and $MAX_AGENT_PREPARE_THREADS."
        }
        require(agentCacheMinMsPerTick.isFinite() && agentCacheMaxMsPerTick.isFinite()
            && agentCacheMinMsPerTick in 0.0..agentCacheMaxMsPerTick) {
            "Locations cache budgets require 0 ≤ minimum ≤ maximum."
        }
    }

    fun sync() {
        validate()
        val pending = Files.createTempFile(configFile.parent, "ticksight-", ".pending")
        try {
            pending.writeText(settingsJson.encodeToString(this))
            try {
                Files.move(pending, configFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(pending, configFile, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(pending)
        }
    }
}

private fun readSettingsObject(): JsonObject {
    val stored = settingsJson.parseToJsonElement(configFile.readText()).jsonObject
    val legacy = stored[LEGACY_RECORDING_MEMORY_SETTING] ?: return stored
    val name = ServerSettingsData::recordingMemoryLimitMiB.name
    return JsonObject(stored - LEGACY_RECORDING_MEMORY_SETTING + (name to (stored[name] ?: legacy)))
}

fun loadSettings(): ServerSettingsData {
    if (!configFile.exists()) {
        val settings = ServerSettingsData()
        settings.sync()
        return settings
    }
    val stored = readSettingsObject()
    val rawMode = stored["agentPrepareOnStart"]
    val validMode = (rawMode as? JsonPrimitive)?.takeIf { it.isString }?.content?.let { StartupAgentMode.fromToken(it) }
    var settings = if (rawMode != null && validMode == null) {
        LogManager.getLogger("TickSight").warn("Invalid agentPrepareOnStart in ticksight.json. Use off, locations, calls or all. Saving off.")
        JsonObject(stored + ("agentPrepareOnStart" to JsonPrimitive(StartupAgentMode.OFF.token)))
    } else stored
    val rawThreads = stored["agentPrepareThreads"]
    val prepareThreads = (rawThreads as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
    if (rawThreads != null && (prepareThreads == null || prepareThreads !in 1..MAX_AGENT_PREPARE_THREADS)) {
        LogManager.getLogger("TickSight").warn("Invalid agentPrepareThreads in ticksight.json. Use 1–$MAX_AGENT_PREPARE_THREADS. Saving $DEFAULT_AGENT_PREPARE_THREADS.")
        settings = JsonObject(settings + ("agentPrepareThreads" to JsonPrimitive(DEFAULT_AGENT_PREPARE_THREADS)))
    }
    return settingsJson.decodeFromJsonElement<ServerSettingsData>(settings).also { it.sync() }
}

fun resetSettings() {
    saveSettings(ServerSettingsData())
}

internal fun settingsForEdit(): ServerSettingsData {
    // An editor may have saved just before the command, before its watch event reaches the server tick.
    reloadSettings()
    return ServerSettings.copy(allowedPlayers = ServerSettings.allowedPlayers.toMutableSet())
}

internal fun saveSettings(candidate: ServerSettingsData) {
    // A failed write must leave active settings in place.
    candidate.sync()
    publishSettings(candidate)
}

internal fun parsePlayerId(value: String): String {
    require(playerIdPattern.matches(value)) { "Use a JSON array of player UUIDs." }
    return java.util.UUID.fromString(value).toString()
}

internal fun validateUploadUrl(value: String) {
    if (value.isEmpty()) return
    val uri = java.net.URI.create(value)
    require(uri.isAbsolute && uri.scheme.lowercase() in listOf("http", "https") && !uri.host.isNullOrBlank() && uri.fragment == null) {
        "Use an absolute http(s) URL, or an empty quoted string to disable uploads."
    }
}

private fun publishSettings(candidate: ServerSettingsData) {
    val previous = ServerSettings
    if (previous == candidate) return
    ServerSettings = candidate
    if (previous.traceInterval != candidate.traceInterval || previous.deviation != candidate.deviation)
        TickSight.samplingSettingsChanged()
    if (previous.allPlayersAllowed != candidate.allPlayersAllowed || previous.allowedPlayers != candidate.allowedPlayers)
        refreshAvailability()
}

internal fun reloadSettings() {
    val updated = try {
        settingsJson.decodeFromJsonElement<ServerSettingsData>(readSettingsObject()).also { candidate ->
            candidate.validate()
            require(candidate.callTraceTickLimitMs > 0 && candidate.callTraceHardTickLimitMs > 0)
            require(candidate.callTraceHeapReserveMiB >= 0)
            require(candidate.callTraceMaxRepeats >= -1)
            validateUploadUrl(candidate.uploadURL)
            candidate.allowedPlayers = candidate.allowedPlayers.map(::parsePlayerId).toMutableSet()
        }
    } catch (error: IllegalArgumentException) {
        TickSight.LOGGER.warn("Invalid ticksight.json; keeping the current settings.")
        return
    } catch (error: java.io.IOException) {
        TickSight.LOGGER.warn("Could not read ticksight.json; keeping the current settings.", error)
        return
    }
    publishSettings(updated)
}
