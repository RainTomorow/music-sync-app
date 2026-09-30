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
import java.io.File
import java.security.Security
import org.bouncycastle.jce.provider.BouncyCastleProvider
import kotlin.system.exitProcess

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        
        // Fix Android's outdated BouncyCastle provider for SSHJ X25519
        Security.removeProvider("BC")
        Security.insertProviderAt(BouncyCastleProvider(), 1)
        
        // Request broad storage permissions for Android 11+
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
        Button(
            onClick = {
                if (isSyncing) return@Button
                isSyncing = true
                coroutineScope.launch {
                    try {
                        logs = "Connecting to Raspberry Pi..."
                        withContext(Dispatchers.IO) {
                            syncMusic { progress ->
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
            },
            modifier = Modifier.fillMaxWidth().height(60.dp),
            enabled = !isSyncing
        ) {
            Text(if (isSyncing) "SYNCING..." else "SYNC MUSIC", style = MaterialTheme.typography.titleLarge)
        }
        Spacer(modifier = Modifier.height(20.dp))
        Text(text = logs, modifier = Modifier.padding(16.dp))
    }
}

suspend fun syncMusic(onProgress: suspend (String) -> Unit) {
    val ssh = SSHClient()
    ssh.addHostKeyVerifier(PromiscuousVerifier())
    
    try {
        // Use mDNS to automatically find the Pi without hardcoding a dynamic IP
        ssh.connect("raspberrypi.local")
        ssh.authPassword("pi", "<password>")
        val sftp: SFTPClient = ssh.newSFTPClient()
        
        val localMusicDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), "")
        if (!localMusicDir.exists()) localMusicDir.mkdirs()
        
        val remoteFiles = sftp.ls("Music")
        var count = 0
        
        for (remoteFile in remoteFiles) {
            if (remoteFile.isDirectory) continue
            val localFile = File(localMusicDir, remoteFile.name)
            
            // If it's a new file or the server has a newer version, download it
            val remoteTime = remoteFile.attributes.mtime
            if (!localFile.exists() || (remoteTime != null && remoteTime > localFile.lastModified() / 1000)) {
                onProgress("Downloading: ${remoteFile.name}")
                sftp.get("Music/${remoteFile.name}", localFile.absolutePath)
                count++
            }
        }
        sftp.close()
        onProgress("Downloaded $count new files.")
    } finally {
        ssh.disconnect()
    }
}
