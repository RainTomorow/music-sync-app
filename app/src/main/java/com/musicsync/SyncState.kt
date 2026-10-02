package com.musicsync
import kotlinx.coroutines.flow.MutableStateFlow

data class Conflict(
    val file: String,
    val localTime: Long,
    val remoteTime: Long,
    val localSize: Long,
    val remoteSize: Long
)

data class PendingDeletion(
    val file: String,
    /** true: delete from the Pi (it was deleted on the phone). false: delete from the phone. */
    val onPi: Boolean,
    val time: Long,
    val size: Long
)

data class DeletionRequest(
    val items: List<PendingDeletion>,
    /** MERGE copies kept files back to the side they were deleted from; PUSH/PULL leave them alone. */
    val keptAreRestored: Boolean
)

object SyncState {
    val isSyncing = MutableStateFlow(false)
    val logs = MutableStateFlow("Ready to sync.")
    val progress = MutableStateFlow(0f)

    val pendingConflicts = MutableStateFlow<List<Conflict>?>(null)
    var resolvedConflicts: Map<String, Boolean>? = null

    val pendingDeletions = MutableStateFlow<DeletionRequest?>(null)
    /** Items the user approved for deletion, set before pendingDeletions is cleared. */
    var approvedDeletions: Set<PendingDeletion> = emptySet()
}
