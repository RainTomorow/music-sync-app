package com.musicsync

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.sftp.SFTPClient
import net.schmizz.sshj.transport.verification.PromiscuousVerifier
import net.schmizz.sshj.sftp.FileAttributes
import java.io.File
import java.security.Security
import org.bouncycastle.jce.provider.BouncyCastleProvider
import kotlin.system.exitProcess

enum class SyncMode { PUSH, PULL, MERGE }

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        
        Security.removeProvider("BC")
        Security.insertProviderAt(BouncyCastleProvider(), 1)
        
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (!Environment.isExternalStorageManager()) {
                val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
                val uri = Uri.fromParts("package", packageName, null)
                intent.data = uri
                startActivity(intent)
            }
        }

        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    SyncScreen(this)
                }
            }
        }
    }
}

@Composable
fun SyncScreen(activity: MainActivity) {
    var logs by remember { mutableStateOf("Ready to sync.") }
    var progress by remember { mutableStateOf(0f) }
    var isSyncing by remember { mutableStateOf(false) }
    val coroutineScope = rememberCoroutineScope()

    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        val doSync = { mode: SyncMode ->
            if (!isSyncing) {
                isSyncing = true
                progress = 0f
                coroutineScope.launch {
                    try {
                        logs = "Connecting to Raspberry Pi..."
                        withContext(Dispatchers.IO) {
                            syncMusic(mode) { status, percent ->
                                logs = status
                                progress = percent
                            }
                        }
                        logs = "Sync complete! Closing app..."
                        progress = 1f
                        kotlinx.coroutines.delay(1500)
                        activity.finishAffinity()
                        exitProcess(0)
                    } catch (e: Exception) {
                        logs = "Error: ${e.message}"
                        isSyncing = false
                    }
                }
            }
        }

        Button(onClick = { doSync(SyncMode.PUSH) }, modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp).height(50.dp), enabled = !isSyncing) {
            Text("PUSH TO PI (Device -> Pi)")
        }
        Button(onClick = { doSync(SyncMode.PULL) }, modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp).height(50.dp), enabled = !isSyncing) {
            Text("PULL FROM PI (Pi -> Device)")
        }
        Button(onClick = { doSync(SyncMode.MERGE) }, modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp).height(50.dp), enabled = !isSyncing) {
            Text("MERGE (Two-Way Sync)")
        }
        
        Spacer(modifier = Modifier.height(20.dp))
        if (isSyncing && progress > 0f && progress < 1f) {
            LinearProgressIndicator(
                progress = progress,
                modifier = Modifier.fillMaxWidth().height(8.dp),
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(modifier = Modifier.height(12.dp))
        }
        Text(text = logs, modifier = Modifier.padding(16.dp))
    }
}

fun getRemoteFiles(sftp: SFTPClient, dir: String): Map<String, Pair<Long, Long>> {
    val result = mutableMapOf<String, Pair<Long, Long>>()
    try {
        val files = sftp.ls(dir)
        for (f in files) {
            if (f.name == "." || f.name == "..") continue
            val fullPath = "$dir/${f.name}"
            if (f.isDirectory) {
                result.putAll(getRemoteFiles(sftp, fullPath))
            } else {
                result[fullPath] = Pair(f.attributes.mtime ?: 0L, f.attributes.size ?: 0L)
            }
        }
    } catch(e: Exception) {}
    return result
}

fun getLocalFiles(dir: File, basePath: String): Map<String, Pair<Long, Long>> {
    val result = mutableMapOf<String, Pair<Long, Long>>()
    val files = dir.listFiles() ?: return result
    for (f in files) {
        val relPath = if (basePath.isEmpty()) f.name else "$basePath/${f.name}"
        if (f.isDirectory) {
            result.putAll(getLocalFiles(f, relPath))
        } else {
            result[relPath] = Pair(f.lastModified() / 1000L, f.length())
        }
    }
    return result
}

suspend fun syncMusic(mode: SyncMode, onProgress: suspend (String, Float) -> Unit) {
    val ssh = SSHClient()
    ssh.addHostKeyVerifier(PromiscuousVerifier())
    
    try {
        ssh.connect("raspberrypi.local") // You can swap this to "raspberrypi.local" if mDNS is reliable on your network
        ssh.authPassword("pi", "<password>")
        val sftp: SFTPClient = ssh.newSFTPClient()
        
        val localMusicDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), "")
        if (!localMusicDir.exists()) localMusicDir.mkdirs()
        
        onProgress("Scanning local and remote directories...", 0f)
        val remoteMap = getRemoteFiles(sftp, "Music").mapKeys { it.key.removePrefix("Music/") }
        val localMap = getLocalFiles(localMusicDir, "")
        
        val allFiles = localMap.keys + remoteMap.keys
        
        val toUpload = mutableListOf<String>()
        val toDownload = mutableListOf<String>()
        
        for (f in allFiles) {
            val localPair = localMap[f] ?: Pair(0L, 0L)
            val remotePair = remoteMap[f] ?: Pair(0L, 0L)
            
            val localTime = localPair.first
            val localSize = localPair.second
            val remoteTime = remotePair.first
            val remoteSize = remotePair.second
            
            val isMismatch = (localSize != remoteSize) && (localTime > 0L && remoteTime > 0L)
            
            when (mode) {
                SyncMode.PUSH -> {
                    if (localTime > 0L && (remoteTime == 0L || localTime > remoteTime || isMismatch)) toUpload.add(f)
                }
                SyncMode.PULL -> {
                    if (remoteTime > 0L && (localTime == 0L || remoteTime > localTime || isMismatch)) toDownload.add(f)
                }
                SyncMode.MERGE -> {
                    if (localTime > 0L && remoteTime == 0L) toUpload.add(f)
                    else if (remoteTime > 0L && localTime == 0L) toDownload.add(f)
                    else if (localTime > remoteTime) toUpload.add(f)
                    else if (remoteTime > localTime) toDownload.add(f)
                    else if (isMismatch) toUpload.add(f) // Default to local if timestamps match but size differs
                }
            }
        }
        
        val totalOps = toUpload.size + toDownload.size
        var currentOp = 0
        
        if (totalOps == 0) {
            onProgress("Everything is up to date!", 1f)
            return
        }

        for (f in toUpload) {
            val progress = currentOp.toFloat() / totalOps.toFloat()
            onProgress("Uploading (${currentOp + 1}/$totalOps):\n$f", progress)
            
            val localPath = File(localMusicDir, f).absolutePath
            val remotePath = "Music/$f"
            val remoteDir = remotePath.substringBeforeLast('/', "")
            
            if (remoteDir.isNotEmpty()) {
                ssh.startSession().use { session ->
                    session.exec("mkdir -p \"$remoteDir\"").join(5, java.util.concurrent.TimeUnit.SECONDS)
                }
            }
            sftp.put(localPath, remotePath)
            
            val localTime = localMap[f] ?: 0L
            val attrs = FileAttributes.Builder().withAtimeMtime(localTime, localTime).build()
            sftp.setattr(remotePath, attrs)
            currentOp++
        }
        
        for (f in toDownload) {
            val progress = currentOp.toFloat() / totalOps.toFloat()
            onProgress("Downloading (${currentOp + 1}/$totalOps):\n$f", progress)
            
            val localPath = File(localMusicDir, f).absolutePath
            val remotePath = "Music/$f"
            
            File(localPath).parentFile?.mkdirs()
            sftp.get(remotePath, localPath)
            
            val remoteTime = remoteMap[f] ?: 0L
            File(localPath).setLastModified(remoteTime * 1000L)
            currentOp++
        }
        
        sftp.close()
        onProgress("Finished! Uploaded: ${toUpload.size}, Downloaded: ${toDownload.size}", 1f)
    } finally {
        ssh.disconnect()
    }
}
