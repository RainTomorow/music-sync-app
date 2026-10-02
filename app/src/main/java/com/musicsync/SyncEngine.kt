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
import net.schmizz.sshj.transport.verification.PromiscuousVerifier
import net.schmizz.sshj.sftp.FileAttributes
import java.io.File
import java.io.IOException
import java.io.OutputStream

// --- CORE SYNC ENGINE ---

const val REMOTE_ROOT = "Music"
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

/** Internal storage and each SD-card folder keep their own record of the last sync. */
fun manifestFileFor(context: Context, useSdCard: Boolean, sdCardUri: Uri?): File {
    val key = if (useSdCard && sdCardUri != null) "sd_" + Integer.toHexString(sdCardUri.toString().hashCode()) else "internal"
    return File(context.filesDir, "sync_manifest_$key.tsv")
}

suspend fun syncMusic(context: Context, sdCardUri: Uri?, useSdCard: Boolean, mode: SyncMode, onProgress: suspend (String, Float) -> Unit) {
    onProgress("Connecting to raspberrypi.local...", 0f)
    val ssh = SSHClient()
    ssh.addHostKeyVerifier(PromiscuousVerifier())
    // Fail instead of hanging the foreground service forever if the Pi is offline or stalls mid-transfer
    ssh.connectTimeout = 10_000
    ssh.timeout = 30_000

    try {
        ssh.connect("raspberrypi.local")
        ssh.authPassword("pi", "<password>")
        val sftp = ssh.newSFTPClient()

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
            localMap.putAll(getLocalFilesSaf(safRoot, ""))
        } else {
            if (!standardDir.exists()) standardDir.mkdirs()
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

        // SAF has no reliable move, so Pi-side renames fall back to download + delete on the SD card.
        val plan = planSync(mode, localMap, remoteMap, manifest, canRenameLocal = safRoot == null)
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

        fun upload(f: String) {
            val remotePath = "$REMOTE_ROOT/$f"
            val tmpRemotePath = "$remotePath.tmp"
            ensureRemoteParent(remotePath)
            val safFile = safRoot?.let { findSafFile(it, f) ?: throw IOException("Missing on the SD card: $f") }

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
                sftp.put(StringSourceFile(File(f).name, processed), tmpRemotePath)
            } else {
                if (safFile != null) {
                    sftp.put(SafSourceFile(context.contentResolver, safFile), tmpRemotePath)
                } else {
                    sftp.put(File(standardDir, f).absolutePath, tmpRemotePath)
                }
            }

            try { sftp.rm(remotePath) } catch (e: Exception) {}
            sftp.rename(tmpRemotePath, remotePath)

            val localTime = localMap[f]?.first ?: 0L
            sftp.setattr(remotePath, FileAttributes.Builder().withAtimeMtime(localTime, localTime).build())
            val attrs = sftp.stat(remotePath)
            remoteMap[f] = Pair(attrs.mtime, attrs.size)
            transferred.add(f)
        }

        fun download(f: String) {
            val remotePath = "$REMOTE_ROOT/$f"
            val remoteTime = remoteMap[f]?.first ?: 0L
            val safFile = safRoot?.let { getOrCreateSafFile(it, f) }
            val localFile = File(standardDir, f)

            if (isPlaylist(f)) {
                val tempFile = File.createTempFile("playlist", ".m3u", context.cacheDir)
                sftp.get(remotePath, tempFile.absolutePath)
                val content = tempFile.readText()
                tempFile.delete()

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

                if (safFile != null) {
                    context.contentResolver.openOutputStream(safFile.uri, "wt")?.use { it.write(processed.toByteArray()) }
                } else {
                    localFile.parentFile?.mkdirs()
                    localFile.writeText(processed)
                    localFile.setLastModified(remoteTime * 1000L)
                }
            } else {
                if (safFile != null) {
                    // Note: For SAF we download straight to the file because DocumentFile renaming is complex
                    sftp.get(remotePath, createSafDestFile(context.contentResolver, safFile))
                } else {
                    val tmpFile = File(localFile.path + ".tmp")
                    localFile.parentFile?.mkdirs()
                    sftp.get(remotePath, tmpFile.absolutePath)
                    if (localFile.exists()) localFile.delete()
                    tmpFile.renameTo(localFile)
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
