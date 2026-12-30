package com.metrolist.desktop.mulic

import com.metrolist.desktop.backup.DesktopBackupRestoreManager
import com.metrolist.desktop.utils.AppLogger
import com.metrolist.desktop.utils.DesktopFontManager
import com.metrolist.shared.settings.FontOption
import com.metrolist.shared.db.MusicDatabase
import com.metrolist.shared.generated.resources.Res
import com.metrolist.shared.generated.resources.mulic_drive_restore_none
import com.metrolist.shared.generated.resources.mulic_drive_sync_unreadable
import com.metrolist.shared.mulic.MulicDriveAppDataFile
import com.metrolist.shared.mulic.MulicDriveRestClient
import com.metrolist.shared.mulic.MulicDriveUnauthorizedException
import com.metrolist.shared.mulic.MulicFeatures
import com.metrolist.shared.mulic.MulicHistoryDeletions
import com.metrolist.shared.mulic.MulicSettingsSyncMerger
import com.metrolist.shared.mulic.MulicSettingsSyncPayload
import com.metrolist.shared.mulic.MulicStatsSyncMerger
import com.metrolist.shared.mulic.MulicStatsSyncPayload
import com.metrolist.shared.mulic.deleteMulicStatsEvents
import com.metrolist.shared.mulic.exportMulicStatsEvents
import com.metrolist.shared.mulic.importMulicStatsEvents
import com.metrolist.shared.mulic.settingsEditedSince
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.utils.XdgUtils
import com.metrolist.shared.youtube.playback.PlaybackNetworkStateStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.getString
import java.io.File
import java.io.IOException

data class MulicDesktopDriveSyncUiState(
    val connectedEmail: String? = null,
    val autoSyncEnabled: Boolean = true,
    val isConnecting: Boolean = false,
    val isSyncing: Boolean = false,
    val isBackingUp: Boolean = false,
    val isRestoringBackup: Boolean = false,
    val lastSyncEpochMs: Long = 0L,
    val lastSyncSummary: String = "",
    val lastError: String? = null,
    val remoteBackupModifiedTime: String? = null,
    val remoteBackupSizeBytes: Long = 0L,
)

data class MulicDesktopDriveSyncOutcome(
    val totalMergedEvents: Int,
    val importedLocally: Int,
    val uploadedToDrive: Boolean,
    val settingsImported: Int = 0,
)

/**
 * Coordinates cross-platform Google Drive stats sync and full backup/restore on Desktop,
 * using the exact same `appDataFolder` files as Android (`mulic_stats_v1.json` and `mulic_backup_latest.zip`).
 */
object MulicDesktopDriveSyncManager {
    private const val AUTO_SYNC_INTERVAL_MS = 12L * 60L * 60L * 1_000L
    private const val RECONNECT_SYNC_COOLDOWN_MS = 20_000L
    private const val MAX_SYNC_ATTEMPTS = 3

    private data class StatsSyncStepResult(
        val totalMergedEvents: Int,
        val importedLocally: Int,
        val uploadedToDrive: Boolean,
        val latestFiles: List<MulicDriveAppDataFile>,
    )

    private val syncMutex = Mutex()
    private val _state = MutableStateFlow(MulicDesktopDriveSyncUiState())
    val state: StateFlow<MulicDesktopDriveSyncUiState> = _state.asStateFlow()

    @Volatile
    private var started = false

    @Volatile
    private var lastAutoSyncAttemptMs = 0L

    fun isConfigured(): Boolean = MulicDesktopDriveAuth.isConfigured()

    /** Tracks last-write timestamps for syncable settings so LWW merges preserve newer edits. */
    fun trackSettingsWrites() {
        Settings.shared.onPreferenceWritten = { key ->
            if (key !in Settings.shared.syncExcludedKeys) {
                MulicDesktopDrivePrefs.setSettingTimestamp(key, System.currentTimeMillis())
            }
        }
    }

    fun start(
        scope: CoroutineScope,
        database: MusicDatabase,
    ) {
        if (!MulicFeatures.DRIVE_APPDATA_STATS_SYNC || started) return
        started = true
        MulicHistoryDeletions.recorder = { keys ->
            if (MulicDesktopDrivePrefs.connectedEmail != null || MulicDesktopDrivePrefs.lastSyncEpochMs > 0L) {
                MulicDesktopDrivePrefs.addDeletedKeys(keys)
            }
        }
        refreshState()
        scope.launch(Dispatchers.IO) {
            if (shouldAutoSync()) {
                lastAutoSyncAttemptMs = System.currentTimeMillis()
                syncNow(database).onFailure { error ->
                    AppLogger.warning("MulicDriveSync", "Initial Drive sync failed", error)
                }
            }
            while (isActive) {
                delay(AUTO_SYNC_INTERVAL_MS)
                if (shouldAutoSync()) {
                    lastAutoSyncAttemptMs = System.currentTimeMillis()
                    syncNow(database).onFailure { error ->
                        AppLogger.warning("MulicDriveSync", "Periodic Drive sync failed", error)
                    }
                }
            }
        }
        scope.launch(Dispatchers.IO) {
            var wasConnected = PlaybackNetworkStateStore.current.connected
            PlaybackNetworkStateStore.state.collect { network ->
                val reconnected = !wasConnected && network.connected
                wasConnected = network.connected
                if (!reconnected || !shouldAutoSync()) return@collect
                val now = System.currentTimeMillis()
                val lastActivityMs = maxOf(lastAutoSyncAttemptMs, MulicDesktopDrivePrefs.lastSyncEpochMs)
                if (now - lastActivityMs < RECONNECT_SYNC_COOLDOWN_MS) return@collect
                lastAutoSyncAttemptMs = now
                syncNow(database).onFailure { error ->
                    AppLogger.warning("MulicDriveSync", "Reconnect Drive sync failed", error)
                }
            }
        }
    }

    private fun shouldAutoSync(): Boolean =
        MulicDesktopDrivePrefs.connectedEmail != null &&
            MulicDesktopDrivePrefs.autoSyncEnabled &&
            MulicDesktopDriveAuth.isConfigured() &&
            PlaybackNetworkStateStore.current.connected

    fun refreshState() {
        _state.value =
            _state.value.copy(
                connectedEmail = MulicDesktopDrivePrefs.connectedEmail,
                autoSyncEnabled = MulicDesktopDrivePrefs.autoSyncEnabled,
                lastSyncEpochMs = MulicDesktopDrivePrefs.lastSyncEpochMs,
                lastSyncSummary = MulicDesktopDrivePrefs.lastSyncSummary,
                lastError = MulicDesktopDrivePrefs.lastError,
                remoteBackupModifiedTime = MulicDesktopDrivePrefs.remoteBackupModifiedTime,
                remoteBackupSizeBytes = MulicDesktopDrivePrefs.remoteBackupSizeBytes,
            )
    }

    fun setAutoSyncEnabled(enabled: Boolean) {
        MulicDesktopDrivePrefs.autoSyncEnabled = enabled
        refreshState()
    }

    suspend fun disconnect() {
        val token = MulicDesktopDriveAuth.signOut()
        MulicDesktopDrivePrefs.connectedEmail = null
        MulicDesktopDrivePrefs.lastError = null
        _state.value =
            MulicDesktopDriveSyncUiState(
                connectedEmail = null,
                autoSyncEnabled = MulicDesktopDrivePrefs.autoSyncEnabled,
                lastSyncEpochMs = MulicDesktopDrivePrefs.lastSyncEpochMs,
                lastSyncSummary = MulicDesktopDrivePrefs.lastSyncSummary,
                lastError = null,
                remoteBackupModifiedTime = MulicDesktopDrivePrefs.remoteBackupModifiedTime,
                remoteBackupSizeBytes = MulicDesktopDrivePrefs.remoteBackupSizeBytes,
            )
        if (!token.isNullOrBlank()) MulicDesktopDriveAuth.revoke(token)
    }

    suspend fun connectAndSync(
        database: MusicDatabase,
        selectAccount: Boolean = false,
    ): Result<MulicDesktopDriveSyncOutcome> {
        _state.value = _state.value.copy(isConnecting = true, lastError = null)
        return try {
            val email = MulicDesktopDriveAuth.signInWithBrowser(selectAccount = selectAccount)
            MulicDesktopDrivePrefs.connectedEmail = email
            MulicDesktopDrivePrefs.lastError = null
            _state.value = _state.value.copy(isConnecting = false, connectedEmail = email, lastError = null)
            syncNow(database)
        } catch (e: CancellationException) {
            _state.value = _state.value.copy(isConnecting = false)
            throw e
        } catch (e: Exception) {
            val message = e.message ?: "Google Drive sign-in failed."
            MulicDesktopDrivePrefs.lastError = message
            _state.value = _state.value.copy(isConnecting = false, lastError = message)
            Result.failure(e)
        }
    }

    suspend fun switchAccount(database: MusicDatabase): Result<MulicDesktopDriveSyncOutcome> =
        connectAndSync(database, selectAccount = true)

    private suspend fun <T> withAuthRetry(block: (token: String) -> T): T =
        withContext(Dispatchers.IO) {
            val firstToken = MulicDesktopDriveAuth.getValidAccessToken(forceRefresh = false)
            try {
                block(firstToken)
            } catch (_: MulicDriveUnauthorizedException) {
                val refreshed = MulicDesktopDriveAuth.getValidAccessToken(forceRefresh = true)
                block(refreshed)
            }
        }

    suspend fun syncNow(database: MusicDatabase): Result<MulicDesktopDriveSyncOutcome> {
        if (MulicDesktopDrivePrefs.connectedEmail == null) {
            return Result.failure(IllegalStateException("No Google Drive account connected."))
        }
        return syncMutex.withLock {
            _state.value = _state.value.copy(isSyncing = true, lastError = null)
            try {
                val statsResult = syncStats(database)
                val settingsImported = syncSettings(statsResult.latestFiles)

                val now = System.currentTimeMillis()
                val outcome =
                    MulicDesktopDriveSyncOutcome(
                        totalMergedEvents = statsResult.totalMergedEvents,
                        importedLocally = statsResult.importedLocally,
                        uploadedToDrive = statsResult.uploadedToDrive,
                        settingsImported = settingsImported,
                    )
                MulicDesktopDrivePrefs.lastSyncEpochMs = now
                MulicDesktopDrivePrefs.lastSyncSummary =
                    "${outcome.totalMergedEvents}:${outcome.importedLocally}:${outcome.settingsImported}"
                MulicDesktopDrivePrefs.lastError = null
                _state.value =
                    _state.value.copy(
                        isSyncing = false,
                        lastSyncEpochMs = now,
                        lastSyncSummary = MulicDesktopDrivePrefs.lastSyncSummary,
                        lastError = null,
                        remoteBackupModifiedTime = MulicDesktopDrivePrefs.remoteBackupModifiedTime,
                        remoteBackupSizeBytes = MulicDesktopDrivePrefs.remoteBackupSizeBytes,
                    )
                Result.success(outcome)
            } catch (e: CancellationException) {
                _state.value = _state.value.copy(isSyncing = false)
                throw e
            } catch (e: Exception) {
                val message = e.message ?: "Google Drive sync failed."
                MulicDesktopDrivePrefs.lastError = message
                _state.value = _state.value.copy(isSyncing = false, lastError = message)
                Result.failure(e)
            }
        }
    }

    suspend fun backupToDriveNow(): Result<MulicDriveAppDataFile> {
        if (MulicDesktopDrivePrefs.connectedEmail == null) {
            return Result.failure(IllegalStateException("No Google Drive account connected."))
        }
        return syncMutex.withLock {
            _state.value = _state.value.copy(isBackingUp = true, lastError = null)
            val tempFile = File(File(XdgUtils.getXdgCacheHome(), "mulic"), MulicDriveRestClient.PRIMARY_BACKUP_FILE_NAME)
            try {
                tempFile.parentFile?.mkdirs()
                withContext(Dispatchers.IO) {
                    DesktopBackupRestoreManager.backup(tempFile).getOrThrow()
                }
                val files = withAuthRetry { token -> MulicDriveRestClient.listFiles(token) }
                val existing = files.firstOrNull { it.name == MulicDriveRestClient.PRIMARY_BACKUP_FILE_NAME }
                val uploaded =
                    withAuthRetry { token ->
                        MulicDriveRestClient.uploadFile(
                            accessToken = token,
                            existingFileId = existing?.id,
                            name = MulicDriveRestClient.PRIMARY_BACKUP_FILE_NAME,
                            mimeType = "application/zip",
                            source = tempFile,
                        )
                    }
                MulicDesktopDrivePrefs.remoteBackupModifiedTime = uploaded.modifiedTime
                MulicDesktopDrivePrefs.remoteBackupSizeBytes = uploaded.sizeBytes ?: tempFile.length()
                MulicDesktopDrivePrefs.lastError = null
                _state.value =
                    _state.value.copy(
                        isBackingUp = false,
                        lastError = null,
                        remoteBackupModifiedTime = MulicDesktopDrivePrefs.remoteBackupModifiedTime,
                        remoteBackupSizeBytes = MulicDesktopDrivePrefs.remoteBackupSizeBytes,
                    )
                Result.success(uploaded)
            } catch (e: CancellationException) {
                _state.value = _state.value.copy(isBackingUp = false)
                throw e
            } catch (e: Exception) {
                val message = e.message ?: "Google Drive backup failed."
                MulicDesktopDrivePrefs.lastError = message
                _state.value = _state.value.copy(isBackingUp = false, lastError = message)
                Result.failure(e)
            } finally {
                tempFile.delete()
            }
        }
    }

    suspend fun restoreFromDriveNow(): Result<Unit> {
        if (MulicDesktopDrivePrefs.connectedEmail == null) {
            return Result.failure(IllegalStateException("No Google Drive account connected."))
        }
        return syncMutex.withLock {
            _state.value = _state.value.copy(isRestoringBackup = true, lastError = null)
            val tempFile = File(File(XdgUtils.getXdgCacheHome(), "mulic"), "restore-${MulicDriveRestClient.PRIMARY_BACKUP_FILE_NAME}")
            try {
                tempFile.parentFile?.mkdirs()
                val files = withAuthRetry { token -> MulicDriveRestClient.listFiles(token) }
                val backupFile =
                    files.firstOrNull { it.name == MulicDriveRestClient.PRIMARY_BACKUP_FILE_NAME }
                        ?: throw IOException(getString(Res.string.mulic_drive_restore_none))
                MulicDesktopDrivePrefs.remoteBackupModifiedTime = backupFile.modifiedTime
                MulicDesktopDrivePrefs.remoteBackupSizeBytes = backupFile.sizeBytes ?: 0L
                withAuthRetry { token ->
                    MulicDriveRestClient.downloadFileToFile(token, backupFile.id, tempFile)
                }
                withContext(Dispatchers.IO) {
                    DesktopBackupRestoreManager.stageRestoreAndRestart(tempFile).getOrThrow()
                }
                _state.value =
                    _state.value.copy(
                        isRestoringBackup = false,
                        lastError = null,
                        remoteBackupModifiedTime = MulicDesktopDrivePrefs.remoteBackupModifiedTime,
                        remoteBackupSizeBytes = MulicDesktopDrivePrefs.remoteBackupSizeBytes,
                    )
                Result.success(Unit)
            } catch (e: CancellationException) {
                _state.value = _state.value.copy(isRestoringBackup = false)
                throw e
            } catch (e: Exception) {
                val message = e.message ?: "Google Drive restore failed."
                MulicDesktopDrivePrefs.lastError = message
                _state.value = _state.value.copy(isRestoringBackup = false, lastError = message)
                Result.failure(e)
            } finally {
                tempFile.delete()
            }
        }
    }

    private suspend fun syncStats(database: MusicDatabase): StatsSyncStepResult {
        var files = withAuthRetry { token -> MulicDriveRestClient.listFiles(token) }
        for (attempt in 1..MAX_SYNC_ATTEMPTS) {
            val backupFile = files.firstOrNull { it.name == MulicDriveRestClient.PRIMARY_BACKUP_FILE_NAME }
            if (backupFile != null) {
                MulicDesktopDrivePrefs.remoteBackupModifiedTime = backupFile.modifiedTime
                MulicDesktopDrivePrefs.remoteBackupSizeBytes = backupFile.sizeBytes ?: 0L
            }
            val localEvents = database.exportMulicStatsEvents()
            val statsFiles =
                MulicDriveRestClient.sortOldestFirst(
                    files.filter { it.name == MulicDriveRestClient.PRIMARY_STATS_FILE_NAME },
                )
            val canonicalFile = statsFiles.lastOrNull()
            val expectedIds = statsFiles.map { it.id }.toSet()
            val expectedModifiedTime = canonicalFile?.modifiedTime
            val downloadedStats =
                statsFiles.map { file ->
                    file to withAuthRetry { token -> MulicDriveRestClient.downloadFileText(token, file.id) }
                }
            val remotePayloads =
                downloadedStats.mapNotNull { (_, raw) ->
                    raw.takeIf(String::isNotBlank)?.let { nonBlank ->
                        try {
                            MulicStatsSyncMerger.decodePayload(nonBlank)
                        } catch (e: IllegalArgumentException) {
                            throw IOException(getString(Res.string.mulic_drive_sync_unreadable), e)
                        }
                    }
                }
            val remotePayload = MulicStatsSyncMerger.mergeRemotePayloads(remotePayloads)
            val remoteEvents = remotePayload?.events.orEmpty()
            val mergeResult =
                MulicStatsSyncMerger.merge(
                    local = localEvents,
                    remote = remoteEvents,
                    localDeletedKeys = MulicDesktopDrivePrefs.deletedKeys,
                    remoteDeletedKeys = remotePayload?.deletedKeys.orEmpty(),
                )
            val needsUpload = canonicalFile == null || mergeResult.hasLocalAdditions || statsFiles.size > 1
            if (needsUpload) {
                val latestFiles = withAuthRetry { token -> MulicDriveRestClient.listFiles(token) }
                val latestStatsFiles =
                    MulicDriveRestClient.sortOldestFirst(
                        latestFiles.filter { it.name == MulicDriveRestClient.PRIMARY_STATS_FILE_NAME },
                    )
                val latestCanonical = latestStatsFiles.lastOrNull()
                val remoteChanged =
                    latestStatsFiles.map { it.id }.toSet() != expectedIds ||
                        latestCanonical?.modifiedTime != expectedModifiedTime
                if (remoteChanged) {
                    if (attempt < MAX_SYNC_ATTEMPTS) {
                        files = latestFiles
                        continue
                    }
                    throw IOException("Google Drive stats changed concurrently after $MAX_SYNC_ATTEMPTS attempts. Please retry sync.")
                }

                val now = System.currentTimeMillis()
                val canonicalRaw = downloadedStats.lastOrNull()?.second
                if (canonicalFile != null && !canonicalRaw.isNullOrBlank() && remoteEvents.isNotEmpty()) {
                    val snapshotName = "${MulicDriveRestClient.STATS_SNAPSHOT_PREFIX}$now.json"
                    runCatching {
                        withAuthRetry { token ->
                            MulicDriveRestClient.uploadFileText(token, null, snapshotName, canonicalRaw)
                        }
                        val snapshots =
                            latestFiles
                                .filter { it.name.startsWith(MulicDriveRestClient.STATS_SNAPSHOT_PREFIX) }
                                .sortedByDescending { it.name }
                        snapshots
                            .drop(MulicDriveRestClient.MAX_STATS_SNAPSHOTS - 1)
                            .forEach { old ->
                                runCatching { withAuthRetry { token -> MulicDriveRestClient.deleteFile(token, old.id) } }
                            }
                    }
                }
                val payload =
                    MulicStatsSyncPayload(
                        schemaVersion = 1,
                        updatedAtEpochMs = now,
                        deviceId = MulicDesktopDrivePrefs.deviceId,
                        events = mergeResult.mergedEvents,
                        deletedKeys = mergeResult.deletedKeys,
                    )
                val encoded = MulicStatsSyncMerger.encodePayload(payload)
                withAuthRetry { token ->
                    MulicDriveRestClient.uploadFileText(
                        accessToken = token,
                        existingFileId = canonicalFile?.id,
                        name = MulicDriveRestClient.PRIMARY_STATS_FILE_NAME,
                        jsonContent = encoded,
                    )
                }
                statsFiles.dropLast(1).forEach { duplicate ->
                    runCatching { withAuthRetry { token -> MulicDriveRestClient.deleteFile(token, duplicate.id) } }
                }
                database.deleteMulicStatsEvents(mergeResult.toDeleteLocally)
                MulicDesktopDrivePrefs.addDeletedKeys(mergeResult.deletedKeys)
                val importedCount =
                    if (mergeResult.toImportLocally.isNotEmpty()) {
                        database.importMulicStatsEvents(mergeResult.toImportLocally)
                    } else {
                        0
                    }
                return StatsSyncStepResult(
                    totalMergedEvents = mergeResult.mergedEvents.size,
                    importedLocally = importedCount,
                    uploadedToDrive = true,
                    latestFiles = latestFiles,
                )
            }

            database.deleteMulicStatsEvents(mergeResult.toDeleteLocally)
            MulicDesktopDrivePrefs.addDeletedKeys(mergeResult.deletedKeys)
            val importedCount =
                if (mergeResult.toImportLocally.isNotEmpty()) {
                    database.importMulicStatsEvents(mergeResult.toImportLocally)
                } else {
                    0
                }
            return StatsSyncStepResult(
                totalMergedEvents = mergeResult.mergedEvents.size,
                importedLocally = importedCount,
                uploadedToDrive = false,
                latestFiles = files,
            )
        }
        throw IOException("Google Drive stats changed concurrently after $MAX_SYNC_ATTEMPTS attempts. Please retry sync.")
    }

    private suspend fun syncSettings(files: List<MulicDriveAppDataFile>): Int {
        var currentFiles = files
        for (attempt in 1..MAX_SYNC_ATTEMPTS) {
            val settingsFiles =
                MulicDriveRestClient.sortOldestFirst(
                    currentFiles.filter { it.name == MulicDriveRestClient.PRIMARY_SETTINGS_FILE_NAME },
                )
            val canonicalFile = settingsFiles.lastOrNull()
            val expectedIds = settingsFiles.map { it.id }.toSet()
            val expectedModifiedTime = canonicalFile?.modifiedTime
            val downloadedSettings =
                settingsFiles.map { file ->
                    file to withAuthRetry { token -> MulicDriveRestClient.downloadFileText(token, file.id) }
                }
            val remotePayloads = ArrayList<MulicSettingsSyncPayload>(downloadedSettings.size)
            for ((_, raw) in downloadedSettings) {
                if (raw.isNotBlank()) {
                    val decoded =
                        try {
                            MulicSettingsSyncMerger.decodePayload(raw)
                        } catch (e: IllegalArgumentException) {
                            // Abort settings upload so corrupt or newer-schema remote data is never overwritten.
                            AppLogger.warning("MulicDriveSync", "Skipping settings sync: remote payload unreadable", e)
                            return 0
                        }
                    remotePayloads.add(decoded)
                }
            }
            val remotePayload = MulicSettingsSyncMerger.mergeRemotePayloads(remotePayloads)
            val localTimestamps = MulicDesktopDrivePrefs.settingsTimestamps
            val mergeResult =
                MulicSettingsSyncMerger.merge(
                    local = Settings.shared.exportSyncSettings(),
                    localTimestamps = localTimestamps,
                    localDeviceId = MulicDesktopDrivePrefs.deviceId,
                    remote = remotePayload,
                    excludedKeys = Settings.shared.syncExcludedKeys,
                )
            val needsUpload = canonicalFile == null || mergeResult.needsUpload || settingsFiles.size > 1
            if (needsUpload) {
                val latestFiles = withAuthRetry { token -> MulicDriveRestClient.listFiles(token) }
                val latestSettingsFiles =
                    MulicDriveRestClient.sortOldestFirst(
                        latestFiles.filter { it.name == MulicDriveRestClient.PRIMARY_SETTINGS_FILE_NAME },
                    )
                val latestCanonical = latestSettingsFiles.lastOrNull()
                val remoteChanged =
                    latestSettingsFiles.map { it.id }.toSet() != expectedIds ||
                        latestCanonical?.modifiedTime != expectedModifiedTime
                if (remoteChanged) {
                    if (attempt < MAX_SYNC_ATTEMPTS) {
                        currentFiles = latestFiles
                        continue
                    }
                    throw IOException("Google Drive settings changed concurrently after $MAX_SYNC_ATTEMPTS attempts. Please retry sync.")
                }

                val now = System.currentTimeMillis()
                val canonicalRaw = downloadedSettings.lastOrNull()?.second
                if (canonicalFile != null && !canonicalRaw.isNullOrBlank()) {
                    val snapshotName = "${MulicDriveRestClient.SETTINGS_SNAPSHOT_PREFIX}$now.json"
                    runCatching {
                        withAuthRetry { token ->
                            MulicDriveRestClient.uploadFileText(token, null, snapshotName, canonicalRaw)
                        }
                        val snapshots =
                            latestFiles
                                .filter { it.name.startsWith(MulicDriveRestClient.SETTINGS_SNAPSHOT_PREFIX) }
                                .sortedByDescending { it.name }
                        snapshots
                            .drop(MulicDriveRestClient.MAX_SETTINGS_SNAPSHOTS - 1)
                            .forEach { old ->
                                runCatching { withAuthRetry { token -> MulicDriveRestClient.deleteFile(token, old.id) } }
                            }
                    }
                }
                val payload =
                    MulicSettingsSyncPayload(
                        schemaVersion = 1,
                        updatedAtEpochMs = now,
                        deviceId = MulicDesktopDrivePrefs.deviceId,
                        entries = mergeResult.mergedEntries,
                    )
                val encoded = MulicSettingsSyncMerger.encodePayload(payload)
                withAuthRetry { token ->
                    MulicDriveRestClient.uploadFileText(
                        accessToken = token,
                        existingFileId = canonicalFile?.id,
                        name = MulicDriveRestClient.PRIMARY_SETTINGS_FILE_NAME,
                        jsonContent = encoded,
                    )
                }
                settingsFiles.dropLast(1).forEach { duplicate ->
                    runCatching { withAuthRetry { token -> MulicDriveRestClient.deleteFile(token, duplicate.id) } }
                }
            }

            val unavailableFonts =
                mergeResult.toApplyLocally
                    .filter { setting ->
                        if (setting.key == "appFont") {
                            val option = FontOption.entries.firstOrNull { it.name == setting.value }
                            option != null && !DesktopFontManager.isAvailable(option)
                        } else {
                            false
                        }
                    }.mapTo(mutableSetOf()) { it.key }
            val applicable = mergeResult.withoutApplying(unavailableFonts, localTimestamps)
            val editedDuringSync = MulicDesktopDrivePrefs.settingsTimestamps.settingsEditedSince(localTimestamps).keys
            val toApply = applicable.toApplyLocally.filterNot { it.key in editedDuringSync }
            val appliedCount =
                if (toApply.isNotEmpty()) {
                    Settings.shared.importSyncSettings(toApply)
                } else {
                    0
                }
            MulicDesktopDrivePrefs.replaceSettingsTimestamps(applicable.mergedTimestamps, readBefore = localTimestamps)
            return appliedCount
        }
        throw IOException("Google Drive settings changed concurrently after $MAX_SYNC_ATTEMPTS attempts. Please retry sync.")
    }
}
