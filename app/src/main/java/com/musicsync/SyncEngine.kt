package com.musicsync
import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Environment
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.flow.first
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.sftp.SFTPClient
import net.schmizz.sshj.xfer.InMemoryDestFile
import net.schmizz.sshj.xfer.InMemorySourceFile
import net.schmizz.sshj.sftp.FileAttributes
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit

// --- CORE SYNC ENGINE ---

const val REMOTE_ROOT = "Music"
/** Merge: let the newer copy win instead of asking. */
const val PREF_AUTO_MERGE_NEWER = "autoMergeNewer"
// Files deleted from the Pi by a sync are moved here, not erased. The web app already ignores this folder.
const val REMOTE_TRASH = "Music/.trash"

fun getRemoteFiles(sftp: SFTPClient, dir: String): Map<String, Pair<Long, Long>> {
    val result = mutableMapOf<String, Pair<Long, Long>>()
    // Let listing failures abort the sync: a partial remote map would make MERGE/PUSH re-upload everything.
    val files = try {
        sftp.ls(dir)
    } catch (e: Exception) {
        throw IOException("Failed to list '$dir' on the Pi: ${e.message}", e)
    }
    for (f in files) {
        if (isIgnoredName(f.name)) continue
        val fullPath = "$dir/${f.name}"
        if (f.isDirectory) {
            result.putAll(getRemoteFiles(sftp, fullPath))
        } else {
            result[fullPath] = Pair(f.attributes.mtime ?: 0L, f.attributes.size ?: 0L)
        }
    }
    return result
}

fun getLocalFilesStandard(dir: File, basePath: String): Map<String, Pair<Long, Long>> {
    val result = mutableMapOf<String, Pair<Long, Long>>()
    val files = dir.listFiles() ?: return result
    for (f in files) {
        if (isIgnoredName(f.name)) continue
        val relPath = if (basePath.isEmpty()) f.name else "$basePath/${f.name}"
        if (f.isDirectory) {
            result.putAll(getLocalFilesStandard(f, relPath))
        } else {
            result[relPath] = Pair(f.lastModified() / 1000L, f.length())
        }
    }
    return result
}

fun getLocalFilesSaf(dir: DocumentFile, basePath: String): Map<String, Pair<Long, Long>> {
    val result = mutableMapOf<String, Pair<Long, Long>>()
    val files = dir.listFiles()
    for (f in files) {
        val name = f.name ?: continue
        if (isIgnoredName(name)) continue
        val relPath = if (basePath.isEmpty()) name else "$basePath/$name"
        if (f.isDirectory) {
            result.putAll(getLocalFilesSaf(f, relPath))
        } else {
            result[relPath] = Pair(f.lastModified() / 1000L, f.length())
        }
    }
    return result
}

fun getOrCreateSafFile(root: DocumentFile, path: String): DocumentFile {
    val parts = path.split("/")
    var current = root
    for (i in parts.indices) {
        val part = parts[i]
        if (part.isEmpty()) continue
        val isLast = (i == parts.size - 1)
        var next = current.findFile(part)
        if (next == null) {
            next = if (isLast) current.createFile("application/octet-stream", part)!! else current.createDirectory(part)!!
        }
        current = next
    }
    return current
}

fun findSafFile(root: DocumentFile, path: String): DocumentFile? {
    var current = root
    for (part in path.split("/")) {
        if (part.isEmpty()) continue
        current = current.findFile(part) ?: return null
    }
    return current
}

class SafSourceFile(val contentResolver: ContentResolver, val file: DocumentFile) : InMemorySourceFile() {
    override fun getName() = file.name!!
    override fun getLength() = file.length()
    override fun getInputStream() = contentResolver.openInputStream(file.uri)!!
}

class StringSourceFile(private val fileName: String, val content: String) : InMemorySourceFile() {
    override fun getName() = fileName
    override fun getLength() = content.toByteArray().size.toLong()
    override fun getInputStream() = java.io.ByteArrayInputStream(content.toByteArray())
}

fun convertToRelativePath(line: String, knownPaths: Set<String>): String {
    val norm = line.replace("\\", "/")
    for (rel in knownPaths) {
        if (norm.endsWith(rel.replace("\\", "/"), ignoreCase = true)) {
            return rel
        }
    }
    val idx = norm.lastIndexOf("/Music/", ignoreCase = true)
    if (idx != -1) return norm.substring(idx + 7)
    return line
}

fun createSafDestFile(contentResolver: ContentResolver, docFile: DocumentFile): InMemoryDestFile {
    return object : InMemoryDestFile() {
        override fun getOutputStream(): OutputStream = getOutputStream(false)
        override fun getOutputStream(append: Boolean): OutputStream =
            // "wt" (not "w"): some providers don't truncate on "w", leaving stale bytes at the end
            contentResolver.openOutputStream(docFile.uri, if (append) "wa" else "wt")!!
        override fun getLength(): Long = docFile.length()
    }
}

// --- INTERRUPTED-TRANSFER SAFETY ---
// Every transfer is written to "<name>.tmp" first, checked against the expected size, and only then
// swapped in under the real name. So a killed app or dropped connection leaves at most a stray .tmp
// (never synced, see isIgnoredName), never a half-written song under its real name.

/** Leftovers from interrupted transfers this old are removed at the start of a sync. Younger ones may
 *  belong to a sync still running on another device, so they are left alone. */
const val STALE_TMP_AGE_SEC = 15 * 60L

/** Only names this app creates: "<file>.<ext>.tmp". */
fun isTransferLeftover(name: String) =
    name.endsWith(".tmp", ignoreCase = true) && name.dropLast(4).contains('.')

fun shellQuote(s: String) = "'" + s.replace("'", "'\\''") + "'"

/** Removes stale .tmp leftovers under [dir] on the Pi; hidden folders (.trash, ...) are skipped. */
fun cleanRemoteLeftovers(sftp: SFTPClient, dir: String, nowSec: Long): Int {
    var removed = 0
    val entries = try { sftp.ls(dir) } catch (e: Exception) { return 0 }
    for (e in entries) {
        if (e.name.startsWith(".")) continue
        val path = "$dir/${e.name}"
        if (e.isDirectory) {
            removed += cleanRemoteLeftovers(sftp, path, nowSec)
        } else if (isTransferLeftover(e.name) && nowSec - (e.attributes.mtime ?: nowSec) > STALE_TMP_AGE_SEC) {
            if (runCatching { sftp.rm(path) }.isSuccess) removed++
        }
    }
    return removed
}

fun cleanLocalLeftovers(dir: File, nowSec: Long): Int {
    var removed = 0
    for (f in dir.listFiles() ?: return 0) {
        if (f.name.startsWith(".")) continue
        if (f.isDirectory) removed += cleanLocalLeftovers(f, nowSec)
        else if (isTransferLeftover(f.name) && nowSec - f.lastModified() / 1000L > STALE_TMP_AGE_SEC && f.delete()) removed++
    }
    return removed
}

fun cleanSafLeftovers(dir: DocumentFile, nowSec: Long): Int {
    var removed = 0
    for (f in dir.listFiles()) {
        val name = f.name ?: continue
        if (name.startsWith(".")) continue
        if (f.isDirectory) removed += cleanSafLeftovers(f, nowSec)
        else if (isTransferLeftover(name) && nowSec - f.lastModified() / 1000L > STALE_TMP_AGE_SEC && f.delete()) removed++
    }
    return removed
}

/** Puts the finished SD-card temp file in place of [path]. SAF has no atomic replace, so the old copy is
 *  removed right before the rename; the gap is a single provider call. */
fun swapInSafFile(root: DocumentFile, path: String, tmpDoc: DocumentFile): DocumentFile {
    findSafFile(root, path)?.let { old ->
        if (!old.delete()) throw IOException("Couldn't replace $path on the SD card.")
    }
    if (!tmpDoc.renameTo(path.substringAfterLast('/'))) {
        throw IOException("Couldn't finish writing $path on the SD card (the download is kept as $path.tmp).")
    }
    return tmpDoc
}

/** Internal storage and each SD-card folder keep their own record of the last sync. */
fun manifestFileFor(context: Context, useSdCard: Boolean, sdCardUri: Uri?): File {
    val key = if (useSdCard && sdCardUri != null) "sd_" + Integer.toHexString(sdCardUri.toString().hashCode()) else "internal"
    return File(context.filesDir, "sync_manifest_$key.tsv")
}

suspend fun syncMusic(context: Context, sdCardUri: Uri?, useSdCard: Boolean, mode: SyncMode, onProgress: suspend (String, Float) -> Unit) {
    val settings = PiSettings.load(context)
    onProgress("Connecting to ${settings.host}...", 0f)
    val ssh = connectToPi(context, settings)

    try {
        val sftp = ssh.newSFTPClient()

        onProgress("Cleaning up unfinished transfers...", 0f)
        val nowSec = System.currentTimeMillis() / 1000L
        cleanRemoteLeftovers(sftp, REMOTE_ROOT, nowSec)

        onProgress("Scanning local and remote directories...", 0f)
        val remoteMap = getRemoteFiles(sftp, REMOTE_ROOT).mapKeys { it.key.removePrefix("$REMOTE_ROOT/") }.toMutableMap()

        val localMap = mutableMapOf<String, Pair<Long, Long>>()
        val standardDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), "")
        val safRoot: DocumentFile? = if (useSdCard) {
            val root = sdCardUri?.let { DocumentFile.fromTreeUri(context, it) }
            if (root == null || !root.canRead()) {
                throw IOException("Can't access the SD card folder. Is the card inserted? If so, re-select the folder.")
            }
            root
        } else null

        if (safRoot != null) {
            cleanSafLeftovers(safRoot, nowSec)
            localMap.putAll(getLocalFilesSaf(safRoot, ""))
        } else {
            if (!standardDir.exists()) standardDir.mkdirs()
            cleanLocalLeftovers(standardDir, nowSec)
            localMap.putAll(getLocalFilesStandard(standardDir, ""))
        }

        val manifestFile = manifestFileFor(context, useSdCard, sdCardUri)
        val manifest = loadManifest(manifestFile)
        // A missing SD card or revoked storage permission looks exactly like "every file was deleted".
        if (manifest.isNotEmpty() && localMap.isEmpty()) {
            throw IOException("The phone's music folder looks empty, but ${manifest.size} files were synced before. " +
                "Stopped so nothing gets deleted on the Pi. Check the storage permission / SD card.")
        }
        if (manifest.isNotEmpty() && remoteMap.isEmpty()) {
            throw IOException("The Pi's Music folder looks empty, but ${manifest.size} files were synced before. " +
                "Stopped so nothing gets deleted on the phone.")
        }
        // Push/Pull make the other side an exact copy, so an empty source would wipe it.
        if (mode == SyncMode.PUSH && localMap.isEmpty() && remoteMap.isNotEmpty()) {
            throw IOException("The phone's music folder is empty, so Push would remove everything from the Pi. " +
                "Stopped. Check the storage permission / SD card.")
        }
        if (mode == SyncMode.PULL && remoteMap.isEmpty() && localMap.isNotEmpty()) {
            throw IOException("The Pi's Music folder is empty, so Pull would remove everything from the phone. Stopped.")
        }

        // SAF has no reliable move, so Pi-side renames fall back to download + delete on the SD card.
        val autoMergeNewer = context.getSharedPreferences("MusicSyncPrefs", Context.MODE_PRIVATE)
            .getBoolean(PREF_AUTO_MERGE_NEWER, false)
        val plan = planSync(mode, localMap, remoteMap, manifest, canRenameLocal = safRoot == null,
            autoMergeNewer = autoMergeNewer)
        val knownPaths = localMap.keys + remoteMap.keys

        if (plan.conflicts.isNotEmpty()) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                SyncState.pendingConflicts.value = plan.conflicts
            }
            onProgress("Action Required: ${plan.conflicts.size} conflicts found. Check the app to resolve.", 0f)
            SyncState.pendingConflicts.first { it == null }

            val resolved = SyncState.resolvedConflicts ?: emptyMap()
            for (c in plan.conflicts) {
                if (resolved[c.file] == true) {
                    plan.toUpload.add(c.file)
                } else if (resolved[c.file] == false) {
                    plan.toDownload.add(c.file)
                }
            }
        }

        val deletions = plan.deleteRemote.map { f -> remoteMap.getValue(f).let { PendingDeletion(f, true, it.first, it.second) } } +
            plan.deleteLocal.map { f -> localMap.getValue(f).let { PendingDeletion(f, false, it.first, it.second) } }
        var approved: Set<PendingDeletion> = emptySet()
        if (deletions.isNotEmpty()) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                SyncState.pendingDeletions.value = DeletionRequest(deletions, keptAreRestored = mode == SyncMode.MERGE)
            }
            onProgress("Action Required: ${deletions.size} deletions to confirm. Check the app.", 0f)
            SyncState.pendingDeletions.first { it == null }

            approved = SyncState.approvedDeletions.intersect(deletions.toSet())
            // In MERGE, a file the user keeps is copied back to the side it was deleted from.
            if (mode == SyncMode.MERGE) {
                for (d in deletions) {
                    if (d in approved) continue
                    if (d.onPi) plan.toDownload.add(d.file) else plan.toUpload.add(d.file)
                }
            }
        }

        val transferred = mutableSetOf<String>()
        val baseline = manifest.toMutableMap()
        val knownRemoteDirs = mutableSetOf<String>()

        fun ensureRemoteParent(remotePath: String) {
            val dir = remotePath.substringBeforeLast('/', "")
            if (dir.isNotEmpty() && knownRemoteDirs.add(dir)) sftp.mkdirs(dir)
        }

        // Remove folders left empty by moves/deletions, up to (not including) the Music root.
        fun pruneEmptyRemoteDirs(remotePath: String) {
            var dir = remotePath.substringBeforeLast('/', "")
            while (dir.startsWith("$REMOTE_ROOT/") && dir != REMOTE_TRASH) {
                try {
                    if (sftp.ls(dir).any { it.name != "." && it.name != ".." }) return
                    sftp.rmdir(dir)
                } catch (e: Exception) {
                    return
                }
                knownRemoteDirs.remove(dir)
                dir = dir.substringBeforeLast('/')
            }
        }

        fun pruneEmptyLocalDirs(relPath: String) {
            var dir = relPath.substringBeforeLast('/', "")
            while (dir.isNotEmpty()) {
                if (safRoot != null) {
                    val doc = findSafFile(safRoot, dir) ?: return
                    if (doc.listFiles().isNotEmpty() || !doc.delete()) return
                } else {
                    val file = File(standardDir, dir)
                    if (file.list()?.isEmpty() != true || !file.delete()) return
                }
                dir = dir.substringBeforeLast('/', "")
            }
        }

        // Moves [src] over [dst] on the Pi in one step: rename(2) replaces the target atomically, so the
        // file is never missing. SFTP v3 has no overwriting rename, hence the shell; if that fails
        // (e.g. no POSIX shell), fall back to delete + rename.
        fun replaceRemote(src: String, dst: String) {
            val moved = runCatching {
                ssh.startSession().use { session ->
                    val cmd = session.exec("mv -f -- ${shellQuote(src)} ${shellQuote(dst)}")
                    cmd.join(60, TimeUnit.SECONDS)
                    cmd.exitStatus == 0
                }
            }.getOrDefault(false)
            if (moved) return
            // The mv may still have gone through (e.g. timed out waiting for its exit status).
            if (sftp.statExistence(src) == null && sftp.statExistence(dst) != null) return
            try { sftp.rm(dst) } catch (e: Exception) {}
            sftp.rename(src, dst)
        }

        fun upload(f: String) {
            val remotePath = "$REMOTE_ROOT/$f"
            val tmpRemotePath = "$remotePath.tmp"
            ensureRemoteParent(remotePath)
            val safFile = safRoot?.let { findSafFile(it, f) ?: throw IOException("Missing on the SD card: $f") }
            val expectedSize: Long

            if (isPlaylist(f)) {
                val content = if (safFile != null) {
                    context.contentResolver.openInputStream(safFile.uri)?.bufferedReader()?.use { it.readText() } ?: ""
                } else {
                    File(standardDir, f).readText()
                }

                val processed = content.split("\n").joinToString("\n") { line ->
                    val trimmed = line.trim()
                    if (trimmed.isEmpty() || trimmed.startsWith("#")) trimmed
                    else convertToRelativePath(trimmed, knownPaths)
                }
                val source = StringSourceFile(File(f).name, processed)
                expectedSize = source.length
                sftp.put(source, tmpRemotePath)
            } else {
                if (safFile != null) {
                    expectedSize = safFile.length()
                    sftp.put(SafSourceFile(context.contentResolver, safFile), tmpRemotePath)
                } else {
                    val file = File(standardDir, f)
                    expectedSize = file.length()
                    sftp.put(file.absolutePath, tmpRemotePath)
                }
            }

            // Only a complete copy may replace the Pi's file.
            val sent = sftp.stat(tmpRemotePath).size
            if (sent != expectedSize) {
                runCatching { sftp.rm(tmpRemotePath) }
                throw IOException("Upload of $f was incomplete ($sent of $expectedSize bytes). " +
                    "The Pi's copy was left untouched; sync again.")
            }
            replaceRemote(tmpRemotePath, remotePath)

            val localTime = localMap[f]?.first ?: 0L
            sftp.setattr(remotePath, FileAttributes.Builder().withAtimeMtime(localTime, localTime).build())
            val attrs = sftp.stat(remotePath)
            remoteMap[f] = Pair(attrs.mtime, attrs.size)
            transferred.add(f)
        }

        fun download(f: String) {
            val remotePath = "$REMOTE_ROOT/$f"
            val remoteTime = remoteMap[f]?.first ?: 0L
            val localFile = File(standardDir, f)
            // Downloads go to "<name>.tmp" first and replace the real file only once complete, on internal
            // storage and on the SD card alike. A half-written phone copy must never look like a local
            // edit, or the next Push would upload it over the Pi's good copy.
            val expectedSize = sftp.stat(remotePath).size
            fun checkComplete(got: Long) {
                if (got != expectedSize) throw IOException("Download of $f was incomplete ($got of $expectedSize " +
                    "bytes). The phone's copy was left untouched; sync again.")
            }
            var safFile: DocumentFile? = null

            if (isPlaylist(f)) {
                val tempFile = File.createTempFile("playlist", ".m3u", context.cacheDir)
                val content = try {
                    sftp.get(remotePath, tempFile.absolutePath)
                    checkComplete(tempFile.length())
                    tempFile.readText()
                } finally {
                    tempFile.delete()
                }

                val rootPrefix = if (useSdCard && sdCardUri != null) {
                    val pathStr = sdCardUri.path ?: ""
                    val volId = pathStr.substringAfter("/tree/").substringBefore(":")
                    if (volId == "primary") "/storage/emulated/0/Music/" else "/storage/$volId/Music/"
                } else {
                    standardDir.absolutePath + "/"
                }

                val processed = content.split("\n").joinToString("\n") { line ->
                    val trimmed = line.trim()
                    if (trimmed.isEmpty() || trimmed.startsWith("#")) trimmed
                    else {
                        val norm = trimmed.replace("\\", "/")
                        if (norm.startsWith("/")) norm else rootPrefix + norm
                    }
                }

                if (safRoot != null) {
                    val tmpDoc = getOrCreateSafFile(safRoot, "$f.tmp")
                    context.contentResolver.openOutputStream(tmpDoc.uri, "wt")?.use { it.write(processed.toByteArray()) }
                        ?: throw IOException("Can't write $f on the SD card.")
                    safFile = swapInSafFile(safRoot, f, tmpDoc)
                } else {
                    val tmpFile = File(localFile.path + ".tmp")
                    localFile.parentFile?.mkdirs()
                    tmpFile.writeText(processed)
                    Files.move(tmpFile.toPath(), localFile.toPath(),
                        StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                    localFile.setLastModified(remoteTime * 1000L)
                }
            } else {
                if (safRoot != null) {
                    val tmpDoc = getOrCreateSafFile(safRoot, "$f.tmp")
                    sftp.get(remotePath, createSafDestFile(context.contentResolver, tmpDoc))
                    checkComplete(tmpDoc.length())
                    safFile = swapInSafFile(safRoot, f, tmpDoc)
                } else {
                    val tmpFile = File(localFile.path + ".tmp")
                    localFile.parentFile?.mkdirs()
                    sftp.get(remotePath, tmpFile.absolutePath)
                    checkComplete(tmpFile.length())
                    // Same-folder rename: replaces the old copy in one step, so it is never missing.
                    Files.move(tmpFile.toPath(), localFile.toPath(),
                        StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                    localFile.setLastModified(remoteTime * 1000L)
                }
            }

            // SAF can't set modification times (and setLastModified can fail on some storage), so the local
            // copy may carry the download time. Align the Pi to it, or the next MERGE flags this file as a conflict.
            val actualLocalTime = (safFile?.lastModified() ?: localFile.lastModified()) / 1000L
            var newRemoteTime = remoteTime
            if (actualLocalTime > 0L && kotlin.math.abs(actualLocalTime - remoteTime) > 2L) {
                sftp.setattr(remotePath, FileAttributes.Builder().withAtimeMtime(actualLocalTime, actualLocalTime).build())
                newRemoteTime = actualLocalTime
            }
            localMap[f] = Pair(actualLocalTime, safFile?.length() ?: localFile.length())
            remoteMap[f] = Pair(newRemoteTime, remoteMap[f]?.second ?: 0L)
            transferred.add(f)
        }

        fun trashRemote(f: String) {
            val remotePath = "$REMOTE_ROOT/$f"
            val trashPath = "$REMOTE_TRASH/$f"
            ensureRemoteParent(trashPath)
            try { sftp.rm(trashPath) } catch (e: Exception) {}
            sftp.rename(remotePath, trashPath)
            remoteMap.remove(f)
            pruneEmptyRemoteDirs(remotePath)
        }

        fun deleteLocal(f: String) {
            val deleted = if (safRoot != null) {
                findSafFile(safRoot, f)?.delete() ?: true
            } else {
                File(standardDir, f).let { !it.exists() || it.delete() }
            }
            if (!deleted) throw IOException("Could not delete from the phone: $f")
            localMap.remove(f)
            pruneEmptyLocalDirs(f)
        }

        fun renameRemote(r: Rename) {
            val from = "$REMOTE_ROOT/${r.from}"
            val to = "$REMOTE_ROOT/${r.to}"
            try {
                ensureRemoteParent(to)
                sftp.rename(from, to)
                remoteMap.remove(r.from)?.let { remoteMap[r.to] = it }
                pruneEmptyRemoteDirs(from)
            } catch (e: Exception) {
                // The content now lives at the new path on the phone, so the old Pi copy is safe to trash.
                upload(r.to)
                trashRemote(r.from)
            }
        }

        fun renameLocal(r: Rename) {
            val from = File(standardDir, r.from)
            val to = File(standardDir, r.to)
            to.parentFile?.mkdirs()
            if (from.renameTo(to)) {
                localMap.remove(r.from)?.let { localMap[r.to] = it }
            } else {
                // The content now lives at the new path on the Pi, so the old local copy is safe to delete.
                download(r.to)
                from.delete()
                localMap.remove(r.from)
            }
            pruneEmptyLocalDirs(r.from)
        }

        val approvedOnPi = approved.filter { it.onPi }.map { it.file }
        val approvedOnPhone = approved.filter { !it.onPi }.map { it.file }
        val totalOps = plan.renameRemote.size + plan.renameLocal.size + plan.toUpload.size + plan.toDownload.size + approved.size
        var currentOp = 0
        suspend fun step(label: String, f: String) {
            onProgress("$label (${currentOp + 1}/$totalOps):\n$f", currentOp.toFloat() / totalOps.toFloat())
        }

        // Moves first, then copies, deletions last: an interrupted sync never deletes before it has copied.
        for (r in plan.renameRemote) {
            step("Moving on Pi", "${r.from}\n→ ${r.to}")
            renameRemote(r)
            manifest[r.from]?.let { baseline[r.to] = it }
            currentOp++
        }
        for (r in plan.renameLocal) {
            step("Moving on phone", "${r.from}\n→ ${r.to}")
            renameLocal(r)
            manifest[r.from]?.let { baseline[r.to] = it }
            currentOp++
        }
        for (f in plan.toUpload) {
            step("Uploading", f)
            upload(f)
            currentOp++
        }
        for (f in plan.toDownload) {
            step("Downloading", f)
            download(f)
            currentOp++
        }
        for (f in approvedOnPi) {
            step("Moving to Pi trash", f)
            trashRemote(f)
            currentOp++
        }
        for (f in approvedOnPhone) {
            step("Deleting from phone", f)
            deleteLocal(f)
            currentOp++
        }

        saveManifest(manifestFile, buildManifest(localMap, remoteMap, baseline, transferred))
        sftp.close()

        if (totalOps == 0) {
            onProgress("Everything is up to date!", 1f)
        } else {
            val moved = plan.renameRemote.size + plan.renameLocal.size
            onProgress("Finished! Uploaded: ${plan.toUpload.size}, Downloaded: ${plan.toDownload.size}, " +
                "Moved: $moved, Deleted on Pi: ${approvedOnPi.size}, Deleted on phone: ${approvedOnPhone.size}", 1f)
        }
    } finally {
        ssh.disconnect()
    }
}
