package com.musicsync

import android.app.Activity
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.sftp.SFTPClient
import net.schmizz.sshj.xfer.LocalDestFile
import net.schmizz.sshj.xfer.LocalSourceFile
import net.schmizz.sshj.xfer.LocalFileFilter
import net.schmizz.sshj.xfer.InMemoryDestFile
import net.schmizz.sshj.xfer.InMemorySourceFile
import net.schmizz.sshj.transport.verification.PromiscuousVerifier
import net.schmizz.sshj.sftp.FileAttributes
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.Security
import org.bouncycastle.jce.provider.BouncyCastleProvider
import kotlin.system.exitProcess

enum class SyncMode { PUSH, PULL, MERGE }

class MainActivity : ComponentActivity() {
    private var sdCardUri: Uri? = null
    
    private val documentTreeLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            result.data?.data?.let { uri ->
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                val prefs = getSharedPreferences("MusicSyncPrefs", Context.MODE_PRIVATE)
                prefs.edit().putString("sdCardUri", uri.toString()).apply()
                sdCardUri = uri
            }
        }
    }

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
        
        val prefs = getSharedPreferences("MusicSyncPrefs", Context.MODE_PRIVATE)
        prefs.getString("sdCardUri", null)?.let {
            sdCardUri = Uri.parse(it)
        }

        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    SyncScreen(this, prefs)
                }
            }
        }
    }
    
    fun pickSdCardFolder() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
        documentTreeLauncher.launch(intent)
    }
    
    fun getSdCardUri(): Uri? = sdCardUri
}

@Composable
fun SyncScreen(activity: MainActivity, prefs: android.content.SharedPreferences) {
    val pendingConflicts by SyncState.pendingConflicts.collectAsState()
    
    if (pendingConflicts != null) {
        ConflictScreen(pendingConflicts!!)
        return
    }

    val logs by SyncState.logs.collectAsState()
    val progress by SyncState.progress.collectAsState()
    val isSyncing by SyncState.isSyncing.collectAsState()
    
    var useSdCard by remember { mutableStateOf(prefs.getBoolean("useSdCard", false)) }

    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(
                checked = useSdCard,
                onCheckedChange = { checked -> 
                    useSdCard = checked
                    prefs.edit().putBoolean("useSdCard", checked).apply()
                    if (checked && activity.getSdCardUri() == null) {
                        activity.pickSdCardFolder()
                    }
                }
            )
            Text("Use SD Card Folder")
        }
        
        if (useSdCard && activity.getSdCardUri() == null) {
            Text("Please select your SD Card Music folder!", color = MaterialTheme.colorScheme.error)
        }

        Spacer(modifier = Modifier.height(16.dp))

        val doSync = { mode: SyncMode ->
            if (!isSyncing && (!useSdCard || activity.getSdCardUri() != null)) {
                val intent = Intent(activity, SyncService::class.java).apply {
                    putExtra("MODE", mode.name)
                    putExtra("USE_SD", useSdCard)
                    activity.getSdCardUri()?.let { putExtra("SD_URI", it.toString()) }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    activity.startForegroundService(intent)
                } else {
                    activity.startService(intent)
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
            LinearProgressIndicator(progress = progress, modifier = Modifier.fillMaxWidth().height(8.dp), color = MaterialTheme.colorScheme.primary)
            Spacer(modifier = Modifier.height(12.dp))
        }
        Text(text = logs, modifier = Modifier.padding(16.dp))
    }
}

@Composable
fun ConflictScreen(conflicts: List<Conflict>) {
    val resolved = remember { mutableStateMapOf<String, Boolean>() }
    
    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        Text("Conflicts Found", style = MaterialTheme.typography.headlineMedium)
        Text("Select which version to keep for each file.")
        Spacer(modifier = Modifier.height(16.dp))
        
        androidx.compose.foundation.lazy.LazyColumn(modifier = Modifier.weight(1f)) {
            items(conflicts.size) { i ->
                val c = conflicts[i]
                Card(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    Column(modifier = Modifier.padding(8.dp)) {
                        Text(c.file, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = resolved[c.file] == true, onClick = { resolved[c.file] = true })
                            Text("Local", fontSize = androidx.compose.ui.unit.TextUnit(14f, androidx.compose.ui.unit.TextUnitType.Sp))
                            Spacer(modifier = Modifier.width(8.dp))
                            RadioButton(selected = resolved[c.file] == false, onClick = { resolved[c.file] = false })
                            Text("Remote", fontSize = androidx.compose.ui.unit.TextUnit(14f, androidx.compose.ui.unit.TextUnitType.Sp))
                        }
                    }
                }
            }
        }
        
        Button(
            onClick = {
                SyncState.resolvedConflicts = resolved.toMap()
                SyncState.pendingConflicts.value = null
            },
            modifier = Modifier.fillMaxWidth().height(50.dp)
        ) {
            Text("Resolve & Continue Sync")
        }
    }
}

