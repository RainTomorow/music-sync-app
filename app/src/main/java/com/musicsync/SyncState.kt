package com.musicsync
import kotlinx.coroutines.flow.MutableStateFlow

object SyncState {
    val isSyncing = MutableStateFlow(false)
    val logs = MutableStateFlow("Ready to sync.")
    val progress = MutableStateFlow(0f)
}
