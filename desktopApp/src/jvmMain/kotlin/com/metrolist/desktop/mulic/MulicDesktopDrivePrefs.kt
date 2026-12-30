package com.metrolist.desktop.mulic

import com.metrolist.shared.mulic.settingsEditedSince
import com.metrolist.shared.utils.OsUtil
import com.metrolist.shared.utils.XdgUtils
import com.metrolist.shared.utils.moveReplacing
import com.sun.jna.platform.win32.Crypt32Util
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.util.Base64
import java.util.Properties
import java.util.UUID

/**
 * Desktop persistence for Mulic's hidden Google Drive `appDataFolder` sync and backup.
 * On Windows, the OAuth refresh token is encrypted at rest using DPAPI (Crypt32Util).
 */
internal object MulicDesktopDrivePrefs {
    private const val KEY_CONNECTED_EMAIL = "connected_email"
    private const val KEY_AUTO_SYNC = "auto_sync_enabled"
    private const val KEY_LAST_SYNC_MS = "last_sync_epoch_ms"
    private const val KEY_LAST_SYNC_SUMMARY = "last_sync_summary"
    private const val KEY_LAST_ERROR = "last_error"
    private const val KEY_DEVICE_ID = "device_id"
    private const val KEY_DELETED_KEYS = "deleted_keys"
    private const val KEY_SETTINGS_TIMESTAMPS = "settings_timestamps"
    private const val KEY_REMOTE_BACKUP_MODIFIED = "remote_backup_modified_time"
    private const val KEY_REMOTE_BACKUP_SIZE = "remote_backup_size_bytes"
    private const val KEY_REFRESH_TOKEN = "refresh_token"
    private const val KEY_REFRESH_TOKEN_DPAPI = "refresh_token_dpapi"
    private const val DPAPI_ENTROPY = "MulicDesktopDriveSyncV1"

    private val lock = Any()
    private val file: File
        get() = File(XdgUtils.getXdgStateHome(), "mulic/drive-sync.properties")

    private fun load(): Properties {
        val props = Properties()
        val target = file
        if (target.isFile) {
            runCatching { target.inputStream().buffered().use(props::load) }
        }
        return props
    }

    private fun save(props: Properties) {
        val target = file
        target.parentFile?.mkdirs()
        // Written next to the file and moved over it: closing the app mid-write would otherwise lose the sign-in and deletions.
        val temporary = Files.createTempFile(target.parentFile.toPath(), "drive-sync-", ".tmp")
        try {
            temporary.toFile().outputStream().buffered().use { output ->
                props.store(output, "Mulic Google Drive Sync")
            }
            if (!OsUtil.isWindows) {
                runCatching {
                    Files.setPosixFilePermissions(
                        temporary,
                        setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                    )
                }
            }
            moveReplacing(temporary, target.toPath())
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    private fun update(block: (Properties) -> Unit) =
        synchronized(lock) {
            val props = load()
            block(props)
            save(props)
        }

    var connectedEmail: String?
        get() = synchronized(lock) { load().getProperty(KEY_CONNECTED_EMAIL)?.takeIf(String::isNotBlank) }
        set(value) = update { if (value.isNullOrBlank()) it.remove(KEY_CONNECTED_EMAIL) else it.setProperty(KEY_CONNECTED_EMAIL, value) }

    var autoSyncEnabled: Boolean
        get() = synchronized(lock) { load().getProperty(KEY_AUTO_SYNC)?.toBooleanStrictOrNull() ?: true }
        set(value) = update { it.setProperty(KEY_AUTO_SYNC, value.toString()) }

    var lastSyncEpochMs: Long
        get() = synchronized(lock) { load().getProperty(KEY_LAST_SYNC_MS)?.toLongOrNull() ?: 0L }
        set(value) = update { it.setProperty(KEY_LAST_SYNC_MS, value.toString()) }

    var lastSyncSummary: String
        get() = synchronized(lock) { load().getProperty(KEY_LAST_SYNC_SUMMARY).orEmpty() }
        set(value) = update { it.setProperty(KEY_LAST_SYNC_SUMMARY, value) }

    var lastError: String?
        get() = synchronized(lock) { load().getProperty(KEY_LAST_ERROR)?.takeIf(String::isNotBlank) }
        set(value) = update { if (value.isNullOrBlank()) it.remove(KEY_LAST_ERROR) else it.setProperty(KEY_LAST_ERROR, value) }

    var remoteBackupModifiedTime: String?
        get() = synchronized(lock) { load().getProperty(KEY_REMOTE_BACKUP_MODIFIED)?.takeIf(String::isNotBlank) }
        set(value) =
            update {
                if (value.isNullOrBlank()) it.remove(KEY_REMOTE_BACKUP_MODIFIED) else it.setProperty(KEY_REMOTE_BACKUP_MODIFIED, value)
            }

    var remoteBackupSizeBytes: Long
        get() = synchronized(lock) { load().getProperty(KEY_REMOTE_BACKUP_SIZE)?.toLongOrNull() ?: 0L }
        set(value) = update { it.setProperty(KEY_REMOTE_BACKUP_SIZE, value.toString()) }

    val deletedKeys: Set<String>
        get() =
            synchronized(lock) {
                load()
                    .getProperty(KEY_DELETED_KEYS)
                    ?.split('\n')
                    ?.map(String::trim)
                    ?.filter(String::isNotBlank)
                    ?.toSet()
                    .orEmpty()
            }

    fun addDeletedKeys(keys: Set<String>) =
        update { props ->
            if (keys.isEmpty()) return@update
            val current =
                props
                    .getProperty(KEY_DELETED_KEYS)
                    ?.split('\n')
                    ?.map(String::trim)
                    ?.filter(String::isNotBlank)
                    ?.toSet()
                    .orEmpty()
            if (!current.containsAll(keys)) {
                props.setProperty(KEY_DELETED_KEYS, (current + keys).joinToString("\n"))
            }
        }

    val settingsTimestamps: Map<String, Long>
        get() = synchronized(lock) { decodeTimestamps(load().getProperty(KEY_SETTINGS_TIMESTAMPS)) }

    fun setSettingTimestamp(
        key: String,
        epochMs: Long,
    ) = update { props ->
        val current = decodeTimestamps(props.getProperty(KEY_SETTINGS_TIMESTAMPS)).toMutableMap()
        current[key] = epochMs
        props.setProperty(KEY_SETTINGS_TIMESTAMPS, encodeTimestamps(current))
    }

    /** Stores the timestamps of a finished sync, keeping those of settings edited since it read [readBefore]. */
    fun replaceSettingsTimestamps(
        timestamps: Map<String, Long>,
        readBefore: Map<String, Long>,
    ) = update { props ->
        val edited = decodeTimestamps(props.getProperty(KEY_SETTINGS_TIMESTAMPS)).settingsEditedSince(readBefore)
        props.setProperty(KEY_SETTINGS_TIMESTAMPS, encodeTimestamps(timestamps + edited))
    }

    private fun decodeTimestamps(raw: String?): Map<String, Long> {
        if (raw.isNullOrBlank()) return emptyMap()
        return raw
            .lineSequence()
            .mapNotNull { line ->
                val sep = line.lastIndexOf('=')
                if (sep <= 0) return@mapNotNull null
                val key = line.substring(0, sep)
                val value = line.substring(sep + 1).toLongOrNull() ?: return@mapNotNull null
                key to value
            }.toMap()
    }

    private fun encodeTimestamps(map: Map<String, Long>): String =
        map.entries
            .sortedBy { it.key }
            .joinToString("\n") { "${it.key}=${it.value}" }

    val deviceId: String
        get() =
            synchronized(lock) {
                val props = load()
                val existing = props.getProperty(KEY_DEVICE_ID)?.takeIf(String::isNotBlank)
                if (existing != null) return existing
                val generated = UUID.randomUUID().toString()
                props.setProperty(KEY_DEVICE_ID, generated)
                save(props)
                generated
            }

    var refreshToken: String?
        get() =
            synchronized(lock) {
                val props = load()
                if (OsUtil.isWindows) {
                    val encoded = props.getProperty(KEY_REFRESH_TOKEN_DPAPI)?.takeIf(String::isNotBlank) ?: return@synchronized null
                    runCatching {
                        val protectedBytes = Base64.getDecoder().decode(encoded)
                        val plain =
                            Crypt32Util.cryptUnprotectData(
                                protectedBytes,
                                DPAPI_ENTROPY.toByteArray(Charsets.UTF_8),
                                0,
                                null,
                            )
                        String(plain, Charsets.UTF_8).takeIf(String::isNotBlank)
                    }.getOrNull()
                } else {
                    props.getProperty(KEY_REFRESH_TOKEN)?.takeIf(String::isNotBlank)
                }
            }
        set(value) =
            update { props ->
                props.remove(KEY_REFRESH_TOKEN)
                props.remove(KEY_REFRESH_TOKEN_DPAPI)
                if (value.isNullOrBlank()) return@update
                if (OsUtil.isWindows) {
                    val protectedBytes =
                        Crypt32Util.cryptProtectData(
                            value.toByteArray(Charsets.UTF_8),
                            DPAPI_ENTROPY.toByteArray(Charsets.UTF_8),
                            0,
                            null,
                            null,
                        )
                    props.setProperty(KEY_REFRESH_TOKEN_DPAPI, Base64.getEncoder().encodeToString(protectedBytes))
                } else {
                    props.setProperty(KEY_REFRESH_TOKEN, value)
                }
            }
}
