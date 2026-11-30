package net.anixty.ticksight.server

import net.anixty.ticksight.TickSight
import java.io.IOException
import java.nio.file.StandardWatchEventKinds.ENTRY_CREATE
import java.nio.file.StandardWatchEventKinds.ENTRY_DELETE
import java.nio.file.StandardWatchEventKinds.ENTRY_MODIFY
import java.nio.file.StandardWatchEventKinds.OVERFLOW
import java.nio.file.WatchService

// Owned by the server thread. The OS queues directory events, including an editor's atomic rename.
private var watch: WatchService? = null

internal fun startSettingsWatch() {
    stopSettingsWatch()
    try {
        val service = configFile.fileSystem.newWatchService()
        watch = service
        configFile.toAbsolutePath().parent.register(service, ENTRY_CREATE, ENTRY_MODIFY, ENTRY_DELETE)
    } catch (error: Exception) {
        stopSettingsWatch()
        TickSight.LOGGER.warn("Could not watch ticksight.json for changes.", error)
    }
    // Catch edits made since mod initialization or while an integrated server was closed.
    reloadSettings()
}

internal fun pollSettingsWatch() {
    val key = watch?.poll() ?: return
    val changed = key.pollEvents().any { it.kind() == OVERFLOW || it.context() == configFile.fileName }
    if (!key.reset()) {
        stopSettingsWatch()
        TickSight.LOGGER.warn("The TickSight configuration directory is no longer available to watch.")
    }
    if (changed) reloadSettings()
}

internal fun stopSettingsWatch() {
    val service = watch ?: return
    watch = null
    try {
        service.close()
    } catch (error: IOException) {
        TickSight.LOGGER.warn("Could not close the TickSight settings watcher.", error)
    }
}
