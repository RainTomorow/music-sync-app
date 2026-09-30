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
                coroutineScope.launch {
                    try {
                        logs = "Connecting to Raspberry Pi..."
                        withContext(Dispatchers.IO) {
                            syncMusic(mode) { progress ->
                                logs = progress
                            }
                        }
                        logs = "Sync complete! Closing app..."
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
        Text(text = logs, modifier = Modifier.padding(16.dp))
    }
}

fun getRemoteFiles(sftp: SFTPClient, dir: String): Map<String, Long> {
    val result = mutableMapOf<String, Long>()
    try {
        val files = sftp.ls(dir)
        for (f in files) {
            if (f.name == "." || f.name == "..") continue
            val fullPath = "$dir/${f.name}"
            if (f.isDirectory) {
                result.putAll(getRemoteFiles(sftp, fullPath))
            } else {
                result[fullPath] = f.attributes.mtime ?: 0L
            }
        }
    } catch(e: Exception) {}
    return result
}

fun getLocalFiles(dir: File, basePath: String): Map<String, Long> {
    val result = mutableMapOf<String, Long>()
    val files = dir.listFiles() ?: return result
    for (f in files) {
        val relPath = if (basePath.isEmpty()) f.name else "$basePath/${f.name}"
        if (f.isDirectory) {
            result.putAll(getLocalFiles(f, relPath))
        } else {
            result[relPath] = f.lastModified() / 1000L
        }
    }
    return result
}

suspend fun syncMusic(mode: SyncMode, onProgress: suspend (String) -> Unit) {
    val ssh = SSHClient()
    ssh.addHostKeyVerifier(PromiscuousVerifier())
    
    try {
        ssh.connect("raspberrypi.local") // You can swap this to "raspberrypi.local" if mDNS is reliable on your network
        ssh.authPassword("pi", "<password>")
        val sftp: SFTPClient = ssh.newSFTPClient()
        
        val localMusicDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), "")
        if (!localMusicDir.exists()) localMusicDir.mkdirs()
        
        onProgress("Scanning local and remote directories...")
        val remoteMap = getRemoteFiles(sftp, "Music").mapKeys { it.key.removePrefix("Music/") }
        val localMap = getLocalFiles(localMusicDir, "")
        
        val allFiles = localMap.keys + remoteMap.keys
        var uploads = 0
        var downloads = 0
        
        for (f in allFiles) {
            val localTime = localMap[f] ?: 0L
            val remoteTime = remoteMap[f] ?: 0L
            
            val localPath = File(localMusicDir, f).absolutePath
            val remotePath = "Music/$f"
            
            var shouldUpload = false
            var shouldDownload = false
            
            when (mode) {
                SyncMode.PUSH -> {
                    if (localTime > 0 && (remoteTime == 0L || localTime > remoteTime)) shouldUpload = true
                }
                SyncMode.PULL -> {
                    if (remoteTime > 0 && (localTime == 0L || remoteTime > localTime)) shouldDownload = true
                }
                SyncMode.MERGE -> {
                    if (localTime > 0 && remoteTime == 0L) shouldUpload = true
                    else if (remoteTime > 0 && localTime == 0L) shouldDownload = true
                    else if (localTime > remoteTime) shouldUpload = true
                    else if (remoteTime > localTime) shouldDownload = true
                }
            }
            
            if (shouldUpload) {
                onProgress("Uploading: $f")
                val remoteDir = remotePath.substringBeforeLast('/', "")
                if (remoteDir.isNotEmpty()) {
                    ssh.startSession().use { session ->
                        session.exec("mkdir -p \"$remoteDir\"").join(5, java.util.concurrent.TimeUnit.SECONDS)
                    }
                }
                sftp.put(localPath, remotePath)
                val attrs = FileAttributes.Builder().withAtimeMtime(localTime, localTime).build()
                sftp.setattr(remotePath, attrs)
                uploads++
            }
            
            if (shouldDownload) {
                onProgress("Downloading: $f")
                File(localPath).parentFile?.mkdirs()
                sftp.get(remotePath, localPath)
                File(localPath).setLastModified(remoteTime * 1000L)
                downloads++
            }
        }
        sftp.close()
        onProgress("Finished! Uploaded: $uploads, Downloaded: $downloads")
    } finally {
        ssh.disconnect()
    }
}
