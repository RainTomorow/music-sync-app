package com.musicsync
import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Environment
import androidx.documentfile.provider.DocumentFile
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.sftp.SFTPClient
import net.schmizz.sshj.xfer.InMemoryDestFile
import net.schmizz.sshj.xfer.InMemorySourceFile
import net.schmizz.sshj.transport.verification.PromiscuousVerifier
import net.schmizz.sshj.sftp.FileAttributes
import java.io.File
import java.io.InputStream
import java.io.OutputStream

// --- CORE SYNC ENGINE ---

// Leftovers from interrupted atomic transfers; never treat them as real files.
fun isTempFile(name: String) = name.endsWith(".tmp", ignoreCase = true)

fun getRemoteFiles(sftp: SFTPClient, dir: String): Map<String, Pair<Long, Long>> {
    val result = mutableMapOf<String, Pair<Long, Long>>()
    // Let listing failures abort the sync: a partial remote map would make MERGE/PUSH re-upload everything.
    val files = try {
        sftp.ls(dir)
    } catch (e: Exception) {
        throw java.io.IOException("Failed to list '$dir' on the Pi: ${e.message}", e)
    }
    for (f in files) {
        if (f.name == "." || f.name == "..") continue
        val fullPath = "$dir/${f.name}"
        if (f.isDirectory) {
            result.putAll(getRemoteFiles(sftp, fullPath))
        } else if (!isTempFile(f.name)) {
            result[fullPath] = Pair(f.attributes.mtime ?: 0L, f.attributes.size ?: 0L)
        }
    }
    return result
}

fun getLocalFilesStandard(dir: File, basePath: String): Map<String, Pair<Long, Long>> {
    val result = mutableMapOf<String, Pair<Long, Long>>()
    val files = dir.listFiles() ?: return result
    for (f in files) {
        val relPath = if (basePath.isEmpty()) f.name else "$basePath/${f.name}"
        if (f.isDirectory) {
            result.putAll(getLocalFilesStandard(f, relPath))
        } else if (!isTempFile(f.name)) {
            result[relPath] = Pair(f.lastModified() / 1000L, f.length())
        }
    }
    return result
}

fun getLocalFilesSaf(dir: DocumentFile, basePath: String): Map<String, Pair<Long, Long>> {
    val result = mutableMapOf<String, Pair<Long, Long>>()
    val files = dir.listFiles()
    for (f in files) {
        if (f.name == null) continue
        val relPath = if (basePath.isEmpty()) f.name!! else "$basePath/${f.name}"
        if (f.isDirectory) {
            result.putAll(getLocalFilesSaf(f, relPath))
        } else if (!isTempFile(f.name!!)) {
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
        val remoteMap = getRemoteFiles(sftp, "Music").mapKeys { it.key.removePrefix("Music/") }
        
        val localMap = mutableMapOf<String, Pair<Long, Long>>()
        val standardDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), "")
        var safRoot: DocumentFile? = null
        
        if (useSdCard && sdCardUri != null) {
            safRoot = DocumentFile.fromTreeUri(context, sdCardUri)
            if (safRoot != null) {
                localMap.putAll(getLocalFilesSaf(safRoot, ""))
            }
        } else {
            if (!standardDir.exists()) standardDir.mkdirs()
            localMap.putAll(getLocalFilesStandard(standardDir, ""))
        }
        
        val allFiles = localMap.keys + remoteMap.keys
        val toUpload = mutableListOf<String>()
        val toDownload = mutableListOf<String>()
        val conflicts = mutableListOf<Conflict>()
        
        for (f in allFiles) {
            val localPair = localMap[f] ?: Pair(0L, 0L)
            val remotePair = remoteMap[f] ?: Pair(0L, 0L)
            val localTime = localPair.first
            val localSize = localPair.second
            val remoteTime = remotePair.first
            val remoteSize = remotePair.second
            
            val existsBoth = localTime > 0L && remoteTime > 0L
            val isPlaylistFile = f.endsWith(".m3u", true) || f.endsWith(".m3u8", true)
            
            val isDifferent = if (isPlaylistFile) {
                kotlin.math.abs(localTime - remoteTime) > 2L
            } else {
                localSize != remoteSize || kotlin.math.abs(localTime - remoteTime) > 2L
            }
            
            if (mode == SyncMode.MERGE && existsBoth && isDifferent) {
                conflicts.add(Conflict(f, localTime, remoteTime, localSize, remoteSize))
            } else {
                when (mode) {
                    SyncMode.PUSH -> { if (localTime > 0L && (remoteTime == 0L || isDifferent)) toUpload.add(f) }
                    SyncMode.PULL -> { if (remoteTime > 0L && (localTime == 0L || isDifferent)) toDownload.add(f) }
                    SyncMode.MERGE -> {
                        if (localTime > 0L && remoteTime == 0L) toUpload.add(f)
                        else if (remoteTime > 0L && localTime == 0L) toDownload.add(f)
                    }
                }
            }
        }
        
        if (conflicts.isNotEmpty()) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                SyncState.pendingConflicts.value = conflicts
            }
            onProgress("Action Required: ${conflicts.size} conflicts found. Check the app to resolve.", 0f)
            
            while (SyncState.pendingConflicts.value != null) {
                kotlinx.coroutines.delay(1000)
            }
            
            val resolved = SyncState.resolvedConflicts ?: emptyMap()
            for (c in conflicts) {
                if (resolved[c.file] == true) {
                    toUpload.add(c.file)
                } else if (resolved[c.file] == false) {
                    toDownload.add(c.file)
                }
            }
        }
        
        val totalOps = toUpload.size + toDownload.size
        var currentOp = 0
        if (totalOps == 0) {
            onProgress("Everything is up to date!", 1f)
            return
        }

        // UPLOADS
        for (f in toUpload) {
            val progress = currentOp.toFloat() / totalOps.toFloat()
            onProgress("Uploading (${currentOp + 1}/$totalOps):\n$f", progress)
            
            val remotePath = "Music/$f"
            val tmpRemotePath = "$remotePath.tmp"
            val remoteDir = remotePath.substringBeforeLast('/', "")
            if (remoteDir.isNotEmpty()) {
                val escapedDir = remoteDir.replace("'", "'\\''")
                ssh.startSession().use { session -> session.exec("mkdir -p '$escapedDir'").join(5, java.util.concurrent.TimeUnit.SECONDS) }
            }
            
            val isPlaylist = f.endsWith(".m3u", true) || f.endsWith(".m3u8", true)
            
            if (isPlaylist) {
                val content = if (useSdCard && safRoot != null) {
                    val safFile = getOrCreateSafFile(safRoot, f)
                    context.contentResolver.openInputStream(safFile.uri)?.bufferedReader()?.use { it.readText() } ?: ""
                } else {
                    val localPath = File(standardDir, f).absolutePath
                    File(localPath).readText()
                }
                
                val processed = content.split("\n").joinToString("\n") { line ->
                    val trimmed = line.trim()
                    if (trimmed.isEmpty() || trimmed.startsWith("#")) trimmed
                    else convertToRelativePath(trimmed, allFiles)
                }
                sftp.put(StringSourceFile(File(f).name, processed), tmpRemotePath)
            } else {
                if (useSdCard && safRoot != null) {
                    val safFile = getOrCreateSafFile(safRoot, f)
                    sftp.put(SafSourceFile(context.contentResolver, safFile), tmpRemotePath)
                } else {
                    val localPath = File(standardDir, f).absolutePath
                    sftp.put(localPath, tmpRemotePath)
                }
            }
            
            try { sftp.rm(remotePath) } catch (e: Exception) {}
            sftp.rename(tmpRemotePath, remotePath)
            
            val localTime = localMap[f]?.first ?: 0L
            sftp.setattr(remotePath, FileAttributes.Builder().withAtimeMtime(localTime, localTime).build())
            currentOp++
        }
        
        // DOWNLOADS
        for (f in toDownload) {
            val progress = currentOp.toFloat() / totalOps.toFloat()
            onProgress("Downloading (${currentOp + 1}/$totalOps):\n$f", progress)
            
            val remotePath = "Music/$f"
            val remoteTime = remoteMap[f]?.first ?: 0L
            
            val isPlaylist = f.endsWith(".m3u", true) || f.endsWith(".m3u8", true)
            val safFile = if (useSdCard && safRoot != null) getOrCreateSafFile(safRoot, f) else null

            if (isPlaylist) {
                val tempFile = File.createTempFile("playlist", ".m3u", context.cacheDir)
                sftp.get(remotePath, tempFile.absolutePath)
                val content = tempFile.readText()
                tempFile.delete()
                
                val rootPrefix = if (useSdCard && sdCardUri != null) {
                    val pathStr = sdCardUri.path ?: ""
                    val volId = pathStr.substringAfter("/tree/").substringBefore(":")
                    if (volId == "primary") "/storage/emulated/0/Music/" else "/storage/$volId/Music/"
                } else {
                    File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), "").absolutePath + "/"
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
                    val localPath = File(standardDir, f).absolutePath
                    val targetFile = File(localPath)
                    targetFile.parentFile?.mkdirs()
                    targetFile.writeText(processed)
                    targetFile.setLastModified(remoteTime * 1000L)
                }
            } else {
                if (safFile != null) {
                    // Note: For SAF we download straight to the file because DocumentFile renaming is complex
                    sftp.get(remotePath, createSafDestFile(context.contentResolver, safFile))
                } else {
                    val localPath = File(standardDir, f).absolutePath
                    val tmpLocalPath = "$localPath.tmp"
                    File(localPath).parentFile?.mkdirs()
                    sftp.get(remotePath, tmpLocalPath)
                    val tmpFile = File(tmpLocalPath)
                    val targetFile = File(localPath)
                    if (targetFile.exists()) targetFile.delete()
                    tmpFile.renameTo(targetFile)
                    targetFile.setLastModified(remoteTime * 1000L)
                }
            }

            // SAF can't set modification times (and setLastModified can fail on some storage), so the local
            // copy may carry the download time. Align the Pi to it, or the next MERGE flags this file as a conflict.
            val actualLocalTime = (safFile?.lastModified() ?: File(standardDir, f).lastModified()) / 1000L
            if (actualLocalTime > 0L && kotlin.math.abs(actualLocalTime - remoteTime) > 2L) {
                sftp.setattr(remotePath, FileAttributes.Builder().withAtimeMtime(actualLocalTime, actualLocalTime).build())
            }
            currentOp++
        }
        
        sftp.close()
        onProgress("Finished! Uploaded: ${toUpload.size}, Downloaded: ${toDownload.size}", 1f)
    } finally {
        ssh.disconnect()
    }
}