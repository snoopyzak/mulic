package com.metrolist.desktop.ui.screens.settings

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.metrolist.desktop.mulic.MulicDesktopDriveSyncManager
import com.metrolist.shared.db.MusicDatabase
import com.metrolist.shared.generated.resources.Res
import com.metrolist.shared.generated.resources.cancel
import com.metrolist.shared.generated.resources.mulic_drive_backup_auto
import com.metrolist.shared.generated.resources.mulic_drive_backup_auto_desc
import com.metrolist.shared.generated.resources.mulic_drive_backup_last
import com.metrolist.shared.generated.resources.mulic_drive_backup_now
import com.metrolist.shared.generated.resources.mulic_drive_backup_now_desc
import com.metrolist.shared.generated.resources.mulic_drive_backup_success
import com.metrolist.shared.generated.resources.mulic_drive_backup_uploading
import com.metrolist.shared.generated.resources.mulic_drive_desktop_browser_sign_in
import com.metrolist.shared.generated.resources.mulic_drive_desktop_not_configured
import com.metrolist.shared.generated.resources.mulic_drive_desktop_waiting_browser
import com.metrolist.shared.generated.resources.mulic_drive_restore_confirm_message
import com.metrolist.shared.generated.resources.mulic_drive_restore_confirm_title
import com.metrolist.shared.generated.resources.mulic_drive_restore_downloading
import com.metrolist.shared.generated.resources.mulic_drive_restore_now
import com.metrolist.shared.generated.resources.mulic_drive_restore_now_desc
import com.metrolist.shared.generated.resources.mulic_drive_sync_auto
import com.metrolist.shared.generated.resources.mulic_drive_sync_auto_desc
import com.metrolist.shared.generated.resources.mulic_drive_sync_connect
import com.metrolist.shared.generated.resources.mulic_drive_sync_connected
import com.metrolist.shared.generated.resources.mulic_drive_sync_disconnect
import com.metrolist.shared.generated.resources.mulic_drive_sync_disconnect_desc
import com.metrolist.shared.generated.resources.mulic_drive_sync_now
import com.metrolist.shared.generated.resources.mulic_drive_sync_summary
import com.metrolist.shared.generated.resources.mulic_drive_sync_summary_with_settings
import com.metrolist.shared.generated.resources.mulic_drive_sync_switch_account
import com.metrolist.shared.generated.resources.mulic_drive_sync_switch_account_desc
import com.metrolist.shared.generated.resources.mulic_drive_sync_syncing
import com.metrolist.shared.generated.resources.mulic_drive_sync_title
import com.metrolist.shared.generated.resources.mulic_offline_yt_history_all_synced
import com.metrolist.shared.generated.resources.mulic_offline_yt_history_pending
import com.metrolist.shared.generated.resources.mulic_offline_yt_history_sync_now
import com.metrolist.shared.generated.resources.mulic_offline_yt_history_synced_toast
import com.metrolist.shared.generated.resources.mulic_offline_yt_history_title
import com.metrolist.shared.generated.resources.mulic_offline_yt_history_toggle
import com.metrolist.shared.generated.resources.mulic_offline_yt_history_toggle_desc
import com.metrolist.shared.mulic.MulicFeatures
import com.metrolist.shared.playback.MulicOfflineHistoryBridge
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.state.GlobalYouTubeRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun MulicDesktopCloudSyncSection(
    database: MusicDatabase,
    colorScheme: ColorScheme,
) {
    val scope = rememberCoroutineScope()
    val settings = Settings.shared
    var statusMessage by remember { mutableStateOf<String?>(null) }

    if (MulicFeatures.OFFLINE_YOUTUBE_HISTORY_SYNC) {
        val historyChanges by MulicOfflineHistoryBridge.changes.collectAsState()
        var pendingCount by remember { mutableIntStateOf(0) }
        var isFlushingHistory by remember { mutableStateOf(false) }

        LaunchedEffect(historyChanges) {
            pendingCount = withContext(Dispatchers.IO) { MulicOfflineHistoryBridge.pendingCount() }
        }

        val pendingLabel =
            if (pendingCount > 0) {
                stringResource(Res.string.mulic_offline_yt_history_pending, pendingCount)
            } else {
                stringResource(Res.string.mulic_offline_yt_history_all_synced)
            }

        Material3SettingsGroup(
            title = stringResource(Res.string.mulic_offline_yt_history_title),
            colorScheme = colorScheme,
            searchKeywords = listOf("offline", "history", "recap", "youtube", "sync"),
            items =
                listOf(
                    Material3SettingsItem(
                        title = { Text(stringResource(Res.string.mulic_offline_yt_history_toggle)) },
                        description = { Text(stringResource(Res.string.mulic_offline_yt_history_toggle_desc)) },
                        trailingContent = { SettingsSwitch(settings.queueYouTubeHistoryWhenOffline) },
                        onClick = { settings.queueYouTubeHistoryWhenOffline = !settings.queueYouTubeHistoryWhenOffline },
                    ),
                    Material3SettingsItem(
                        title = { Text(stringResource(Res.string.mulic_offline_yt_history_sync_now)) },
                        description = { Text(pendingLabel) },
                        enabled = !isFlushingHistory && pendingCount > 0,
                        onClick = {
                            scope.launch {
                                isFlushingHistory = true
                                val flushed =
                                    withContext(Dispatchers.IO) {
                                        MulicOfflineHistoryBridge.drainPendingNow(GlobalYouTubeRepository.instance)
                                    }
                                pendingCount = withContext(Dispatchers.IO) { MulicOfflineHistoryBridge.pendingCount() }
                                isFlushingHistory = false
                                statusMessage = getString(Res.string.mulic_offline_yt_history_synced_toast, flushed)
                            }
                        },
                    ),
                ),
        )
    }

    if (MulicFeatures.DRIVE_APPDATA_STATS_SYNC) {
        val driveState by MulicDesktopDriveSyncManager.state.collectAsState()
        val configured = remember { MulicDesktopDriveSyncManager.isConfigured() }
        var showRestoreConfirm by remember { mutableStateOf(false) }
        val isBusy =
            driveState.isConnecting ||
                driveState.isSyncing ||
                driveState.isBackingUp ||
                driveState.isRestoringBackup

        LaunchedEffect(Unit) {
            MulicDesktopDriveSyncManager.refreshState()
        }

        val items =
            if (driveState.connectedEmail == null) {
                listOf(
                    Material3SettingsItem(
                        title = { Text(stringResource(Res.string.mulic_drive_sync_connect)) },
                        description = {
                            Text(
                                when {
                                    !configured -> stringResource(Res.string.mulic_drive_desktop_not_configured)
                                    driveState.isConnecting -> stringResource(Res.string.mulic_drive_desktop_waiting_browser)
                                    !driveState.lastError.isNullOrBlank() -> driveState.lastError.orEmpty()
                                    else -> stringResource(Res.string.mulic_drive_desktop_browser_sign_in)
                                },
                            )
                        },
                        enabled = configured && !isBusy,
                        onClick = {
                            scope.launch {
                                MulicDesktopDriveSyncManager
                                    .connectAndSync(database)
                                    .onSuccess { outcome ->
                                        statusMessage = formatSyncOutcome(outcome.totalMergedEvents, outcome.importedLocally, outcome.settingsImported)
                                    }.onFailure { error ->
                                        statusMessage = error.message
                                    }
                            }
                        },
                    ),
                )
            } else {
                val summaryParts = driveState.lastSyncSummary.split(":")
                val syncStatus =
                    when {
                        driveState.isSyncing -> stringResource(Res.string.mulic_drive_sync_syncing)
                        !driveState.lastError.isNullOrBlank() -> driveState.lastError.orEmpty()
                        summaryParts.size >= 3 -> {
                            val total = summaryParts[0].toIntOrNull() ?: 0
                            val imported = summaryParts[1].toIntOrNull() ?: 0
                            val settingsImported = summaryParts[2].toIntOrNull() ?: 0
                            if (settingsImported > 0) {
                                stringResource(Res.string.mulic_drive_sync_summary_with_settings, total, imported, settingsImported)
                            } else {
                                stringResource(Res.string.mulic_drive_sync_summary, total, imported)
                            }
                        }
                        summaryParts.size == 2 -> {
                            val total = summaryParts[0].toIntOrNull() ?: 0
                            val imported = summaryParts[1].toIntOrNull() ?: 0
                            stringResource(Res.string.mulic_drive_sync_summary, total, imported)
                        }
                        else -> stringResource(Res.string.mulic_drive_sync_connected, driveState.connectedEmail.orEmpty())
                    }
                listOf(
                    Material3SettingsItem(
                        title = { Text(stringResource(Res.string.mulic_drive_sync_now)) },
                        description = {
                            Text("${stringResource(Res.string.mulic_drive_sync_connected, driveState.connectedEmail.orEmpty())} • $syncStatus")
                        },
                        enabled = !isBusy,
                        onClick = {
                            scope.launch {
                                MulicDesktopDriveSyncManager
                                    .syncNow(database)
                                    .onSuccess { outcome ->
                                        statusMessage = formatSyncOutcome(outcome.totalMergedEvents, outcome.importedLocally, outcome.settingsImported)
                                    }.onFailure { error -> statusMessage = error.message }
                            }
                        },
                    ),
                    Material3SettingsItem(
                        title = { Text(stringResource(Res.string.mulic_drive_sync_auto)) },
                        description = { Text(stringResource(Res.string.mulic_drive_sync_auto_desc)) },
                        trailingContent = { SettingsSwitch(driveState.autoSyncEnabled) },
                        onClick = { MulicDesktopDriveSyncManager.setAutoSyncEnabled(!driveState.autoSyncEnabled) },
                    ),
                    Material3SettingsItem(
                        title = { Text(stringResource(Res.string.mulic_drive_backup_now)) },
                        description = {
                            Text(
                                when {
                                    driveState.isBackingUp -> stringResource(Res.string.mulic_drive_backup_uploading)
                                    !driveState.remoteBackupModifiedTime.isNullOrBlank() ->
                                        stringResource(Res.string.mulic_drive_backup_last, driveState.remoteBackupModifiedTime.orEmpty())
                                    else -> stringResource(Res.string.mulic_drive_backup_now_desc)
                                },
                            )
                        },
                        enabled = !isBusy,
                        onClick = {
                            scope.launch {
                                MulicDesktopDriveSyncManager
                                    .backupToDriveNow()
                                    .onSuccess { statusMessage = getString(Res.string.mulic_drive_backup_success) }
                                    .onFailure { error -> statusMessage = error.message }
                            }
                        },
                    ),
                    Material3SettingsItem(
                        title = { Text(stringResource(Res.string.mulic_drive_backup_auto)) },
                        description = { Text(stringResource(Res.string.mulic_drive_backup_auto_desc)) },
                        trailingContent = { SettingsSwitch(settings.autoDriveBackupEnabled) },
                        onClick = { settings.autoDriveBackupEnabled = !settings.autoDriveBackupEnabled },
                    ),
                    Material3SettingsItem(
                        title = { Text(stringResource(Res.string.mulic_drive_restore_now)) },
                        description = {
                            Text(
                                if (driveState.isRestoringBackup) {
                                    stringResource(Res.string.mulic_drive_restore_downloading)
                                } else {
                                    stringResource(Res.string.mulic_drive_restore_now_desc)
                                },
                            )
                        },
                        enabled = !isBusy,
                        onClick = { showRestoreConfirm = true },
                    ),
                    Material3SettingsItem(
                        title = { Text(stringResource(Res.string.mulic_drive_sync_switch_account)) },
                        description = {
                            Text(
                                if (driveState.isConnecting) {
                                    stringResource(Res.string.mulic_drive_desktop_waiting_browser)
                                } else {
                                    stringResource(Res.string.mulic_drive_sync_switch_account_desc)
                                },
                            )
                        },
                        enabled = configured && !isBusy,
                        onClick = {
                            scope.launch {
                                MulicDesktopDriveSyncManager
                                    .switchAccount(database)
                                    .onSuccess { outcome ->
                                        statusMessage = formatSyncOutcome(outcome.totalMergedEvents, outcome.importedLocally, outcome.settingsImported)
                                    }.onFailure { error ->
                                        statusMessage = error.message
                                    }
                            }
                        },
                    ),
                    Material3SettingsItem(
                        title = { Text(stringResource(Res.string.mulic_drive_sync_disconnect)) },
                        description = { Text(stringResource(Res.string.mulic_drive_sync_disconnect_desc)) },
                        enabled = !isBusy,
                        onClick = { scope.launch { MulicDesktopDriveSyncManager.disconnect() } },
                    ),
                )
            }

        Material3SettingsGroup(
            title = stringResource(Res.string.mulic_drive_sync_title),
            colorScheme = colorScheme,
            searchKeywords = listOf("google", "drive", "backup", "restore", "stats", "sync", "cloud"),
            items = items,
        )

        if (showRestoreConfirm) {
            AlertDialog(
                onDismissRequest = { showRestoreConfirm = false },
                title = { Text(stringResource(Res.string.mulic_drive_restore_confirm_title)) },
                text = { Text(stringResource(Res.string.mulic_drive_restore_confirm_message)) },
                confirmButton = {
                    TextButton(
                        onClick = {
                            showRestoreConfirm = false
                            scope.launch {
                                MulicDesktopDriveSyncManager
                                    .restoreFromDriveNow()
                                    .onFailure { error -> statusMessage = error.message }
                            }
                        },
                    ) {
                        Text(stringResource(Res.string.mulic_drive_restore_now))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showRestoreConfirm = false }) {
                        Text(stringResource(Res.string.cancel))
                    }
                },
            )
        }
    }

    statusMessage?.let { message ->
        Text(text = message, color = colorScheme.onSurfaceVariant)
    }
}

private suspend fun formatSyncOutcome(
    totalMergedEvents: Int,
    importedLocally: Int,
    settingsImported: Int,
): String =
    if (settingsImported > 0) {
        getString(
            Res.string.mulic_drive_sync_summary_with_settings,
            totalMergedEvents,
            importedLocally,
            settingsImported,
        )
    } else {
        getString(
            Res.string.mulic_drive_sync_summary,
            totalMergedEvents,
            importedLocally,
        )
    }
