package com.expressradar.hyper.capture

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

@Serializable
internal data class ActiveNotificationInstance(val originPostTime: Long, val lastSeenPostTime: Long)

@Serializable
internal data class NotificationSession(val generation: Long, val active: ActiveNotificationInstance? = null)

internal class NotificationSessionStore(context: Context) {
    private val file = context.noBackupFilesDir.resolve("notification_sessions.json")
    private val pending = file.resolveSibling("notification_sessions.json.new")

    fun load(): Map<String, NotificationSession> = try {
        Json.decodeFromString(Files.readAllBytes(file.toPath()).decodeToString())
    } catch (_: NoSuchFileException) {
        emptyMap()
    }

    fun save(sessions: Map<String, NotificationSession>) {
        val bytes = Json.encodeToString(sessions).encodeToByteArray()
        pending.outputStream().use { output ->
            output.write(bytes)
            output.fd.sync()
        }
        Files.move(pending.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
    }
}
