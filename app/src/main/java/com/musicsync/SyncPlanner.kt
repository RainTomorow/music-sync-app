package com.musicsync

import java.io.File

// --- SYNC PLANNING ---
// Pure decision logic (no network or storage access) so it can be unit tested.

/** Relative path -> (mtime in seconds, size in bytes). */
typealias FileStates = Map<String, Pair<Long, Long>>

/** Both sides of a file right after the last successful sync. */
data class ManifestEntry(val localTime: Long, val localSize: Long, val remoteTime: Long, val remoteSize: Long)

data class Rename(val from: String, val to: String)

class SyncPlan {
    val toUpload = mutableListOf<String>()
    val toDownload = mutableListOf<String>()
    val conflicts = mutableListOf<Conflict>()
    /** Deleted on the phone since the last sync: remove from the Pi. */
    val deleteRemote = mutableListOf<String>()
    /** Deleted on the Pi since the last sync: remove from the phone. */
    val deleteLocal = mutableListOf<String>()
    /** Moved/renamed on the phone: repeat the move on the Pi instead of re-uploading. */
    val renameRemote = mutableListOf<Rename>()
    /** Moved/renamed on the Pi: repeat the move on the phone instead of re-downloading. */
    val renameLocal = mutableListOf<Rename>()
}

fun isPlaylist(path: String) = path.endsWith(".m3u", true) || path.endsWith(".m3u8", true)

// Hidden files/folders (.trash, .nomedia, .thumbnails) and leftovers from interrupted transfers are never synced.
fun isIgnoredName(name: String) = name.startsWith(".") || name.endsWith(".tmp", ignoreCase = true)

// FAT32/exFAT round mtimes to 2s. Playlist sizes differ between sides because of path translation.
fun differs(path: String, aTime: Long, aSize: Long, bTime: Long, bSize: Long): Boolean =
    kotlin.math.abs(aTime - bTime) > 2L || (!isPlaylist(path) && aSize != bSize)

/**
 * PUSH: a full overwrite of the Pi from the phone. Every phone file is uploaded, even one the Pi already
 *       has an identical copy of, and every file that exists only on the Pi is removed from it (moved to
 *       the Pi's trash), so the Pi ends up an exact copy.
 * PULL: the same in the other direction: every Pi file is downloaded and the phone ends up an exact copy.
 * MERGE: two-way. A file on only one side is copied to the other, unless it was on both sides at the last
 *        sync (then it was deleted on the other side, and the user chooses: delete it here too, or restore it;
 *        with [autoMergeNewer], a copy edited since the last sync is restored without asking).
 *        A file that differs between the sides is a conflict the user resolves, or, with
 *        [autoMergeNewer], the newer copy wins; copies with the same time but different content still ask.
 *
 * In MERGE, deletions are only ever inferred for files in [manifest] (seen on both sides at the last
 * successful sync), so a missing manifest means nothing is deleted.
 */
fun planSync(
    mode: SyncMode,
    local: FileStates,
    remote: FileStates,
    manifest: Map<String, ManifestEntry>,
    canRenameLocal: Boolean = true,
    autoMergeNewer: Boolean = false
): SyncPlan {
    val plan = SyncPlan()
    val newLocal = mutableListOf<String>()
    val newRemote = mutableListOf<String>()

    for (f in local.keys + remote.keys) {
        val l = local[f]
        val r = remote[f]
        val m = manifest[f]
        // MERGE only: in sync at the last sync and untouched on both sides since. The content is the same even if
        // the times don't match (e.g. an SD-card copy whose mtime couldn't be set). Not a change, not a conflict.
        if (mode == SyncMode.MERGE && l != null && r != null && m != null &&
            !differs(f, l.first, l.second, m.localTime, m.localSize) &&
            !differs(f, r.first, r.second, m.remoteTime, m.remoteSize)
        ) continue

        when (mode) {
            SyncMode.PUSH -> when {
                l != null -> plan.toUpload.add(f)
                else -> plan.deleteRemote.add(f)
            }

            SyncMode.PULL -> when {
                r != null -> plan.toDownload.add(f)
                else -> plan.deleteLocal.add(f)
            }

            SyncMode.MERGE -> when {
                l != null && r != null -> {
                    if (!differs(f, l.first, l.second, r.first, r.second)) continue
                    val timeGap = l.first - r.first
                    when {
                        autoMergeNewer && timeGap > 2L -> plan.toUpload.add(f)
                        autoMergeNewer && timeGap < -2L -> plan.toDownload.add(f)
                        else -> plan.conflicts.add(Conflict(f, l.first, r.first, l.second, r.second))
                    }
                }

                l != null -> if (m == null) {
                    plan.toUpload.add(f); newLocal.add(f)
                } else {
                    // Was on both sides, now gone from the Pi: deleted there. The user chooses delete or restore,
                    // except that with autoMergeNewer a phone copy edited since the last sync is restored.
                    val localChanged = differs(f, l.first, l.second, m.localTime, m.localSize)
                    if (autoMergeNewer && localChanged) plan.toUpload.add(f) else plan.deleteLocal.add(f)
                }

                r != null -> if (m == null) {
                    plan.toDownload.add(f); newRemote.add(f)
                } else {
                    // Was on both sides, now gone from the phone: deleted here. The user chooses delete or restore,
                    // except that with autoMergeNewer a Pi copy edited since the last sync is restored.
                    val remoteChanged = differs(f, r.first, r.second, m.remoteTime, m.remoteSize)
                    if (autoMergeNewer && remoteChanged) plan.toDownload.add(f) else plan.deleteRemote.add(f)
                }
            }
        }
    }

    // MERGE: a file about to be removed from one side plus a new file on that side with the same size and
    // mtime is a move: repeat the move instead of transferring the file again. PUSH/PULL transfer everything,
    // so newLocal/newRemote stay empty there and nothing is matched.
    // What the file being removed looked like on the side the new file appeared on.
    val goneFromPhone = { d: String -> manifest[d]?.let { Pair(it.localTime, it.localSize) } ?: remote.getValue(d) }
    val goneFromPi = { d: String -> manifest[d]?.let { Pair(it.remoteTime, it.remoteSize) } ?: local.getValue(d) }
    matchRenames(plan.deleteRemote, newLocal, plan.toUpload, plan.renameRemote, local, goneFromPhone)
    if (canRenameLocal) {
        matchRenames(plan.deleteLocal, newRemote, plan.toDownload, plan.renameLocal, remote, goneFromPi)
    }
    return plan
}

/**
 * A file that disappeared from one side plus a new file on that same side with the same size and mtime
 * is a move/rename. Only unambiguous one-to-one matches count; everything else stays a delete + transfer.
 */
private fun matchRenames(
    deleted: MutableList<String>,
    added: List<String>,
    transfers: MutableList<String>,
    renames: MutableList<Rename>,
    current: FileStates,
    lastSeen: (String) -> Pair<Long, Long>
) {
    fun same(d: String, n: String): Boolean {
        val (time, size) = lastSeen(d)
        val (newTime, newSize) = current.getValue(n)
        return size == newSize && kotlin.math.abs(time - newTime) <= 2L
    }
    val candidates = deleted.toList()
    for (d in candidates) {
        val n = added.singleOrNull { same(d, it) } ?: continue
        if (candidates.count { same(it, n) } != 1) continue
        renames.add(Rename(d, n))
        deleted.remove(d)
        transfers.remove(n)
    }
}

/**
 * What to remember for the next sync: every file present on both sides that is either in sync now,
 * was transferred this run, or was already recorded and hasn't changed since. Unresolved conflicts are
 * left out so they come up again instead of being silently accepted as the new baseline.
 */
fun buildManifest(
    local: FileStates,
    remote: FileStates,
    previous: Map<String, ManifestEntry>,
    transferred: Set<String>
): Map<String, ManifestEntry> {
    val result = mutableMapOf<String, ManifestEntry>()
    for ((f, l) in local) {
        val r = remote[f] ?: continue
        val current = ManifestEntry(l.first, l.second, r.first, r.second)
        val old = previous[f]
        result[f] = when {
            f in transferred || !differs(f, l.first, l.second, r.first, r.second) -> current
            old != null && !differs(f, l.first, l.second, old.localTime, old.localSize) &&
                !differs(f, r.first, r.second, old.remoteTime, old.remoteSize) -> old
            else -> continue
        }
    }
    return result
}

fun loadManifest(file: File): Map<String, ManifestEntry> {
    if (!file.exists()) return emptyMap()
    val result = mutableMapOf<String, ManifestEntry>()
    file.forEachLine { line ->
        val p = line.split('\t')
        if (p.size != 5) return@forEachLine
        val nums = p.drop(1).map { it.toLongOrNull() ?: return@forEachLine }
        result[p[0]] = ManifestEntry(nums[0], nums[1], nums[2], nums[3])
    }
    return result
}

fun saveManifest(file: File, entries: Map<String, ManifestEntry>) {
    val tmp = File(file.path + ".tmp")
    tmp.bufferedWriter().use { w ->
        for ((path, e) in entries) {
            if ('\t' in path || '\n' in path) continue
            w.write("$path\t${e.localTime}\t${e.localSize}\t${e.remoteTime}\t${e.remoteSize}\n")
        }
    }
    if (!tmp.renameTo(file)) {
        file.delete()
        tmp.renameTo(file)
    }
}
