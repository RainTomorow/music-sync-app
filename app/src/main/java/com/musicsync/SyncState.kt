package com.musicsync
import kotlinx.coroutines.flow.MutableStateFlow

data class Conflict(
    val file: String,
    val localTime: Long,
    val remoteTime: Long,
    val localSize: Long,
    val remoteSize: Long
)

object SyncState {
    val isSyncing = MutableStateFlow(false)
    val logs = MutableStateFlow("Ready to sync.")
    val progress = MutableStateFlow(0f)
    
    val pendingConflicts = MutableStateFlow<List<Conflict>?>(null)
    var resolvedConflicts: Map<String, Boolean>? = null
}
