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
import androidx.compose.foundation.clickable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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

    val pendingDeletions by SyncState.pendingDeletions.collectAsState()
    if (pendingDeletions != null) {
        DeletionScreen(pendingDeletions!!)
        return
    }

    var showSettings by remember { mutableStateOf(false) }
    if (showSettings) {
        SettingsScreen(onClose = { showSettings = false })
        return
    }
    val piTrusted = remember(showSettings) { PiSettings.load(activity).trustedFingerprint(activity) != null }

    val logs by SyncState.logs.collectAsState()
    val progress by SyncState.progress.collectAsState()
    val isSyncing by SyncState.isSyncing.collectAsState()
    
    var useSdCard by remember { mutableStateOf(prefs.getBoolean("useSdCard", false)) }

    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        OutlinedButton(onClick = { showSettings = true }, enabled = !isSyncing, modifier = Modifier.fillMaxWidth()) {
            Text("Pi Connection Settings")
        }
        if (!piTrusted) {
            Text("Set up the Pi connection first: add the app's key on the Pi and confirm the Pi's fingerprint.",
                color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 4.dp))
        }
        Spacer(modifier = Modifier.height(16.dp))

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
        var autoMergeNewer by remember { mutableStateOf(prefs.getBoolean(PREF_AUTO_MERGE_NEWER, false)) }
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Checkbox(
                checked = autoMergeNewer,
                enabled = !isSyncing,
                onCheckedChange = { checked ->
                    autoMergeNewer = checked
                    prefs.edit().putBoolean(PREF_AUTO_MERGE_NEWER, checked).apply()
                }
            )
            Text("Auto-merge newer files (don't ask when one copy is newer)")
        }
        
        Spacer(modifier = Modifier.height(20.dp))
        if (isSyncing && progress > 0f && progress < 1f) {
            LinearProgressIndicator(progress = progress, modifier = Modifier.fillMaxWidth().height(8.dp), color = MaterialTheme.colorScheme.primary)
            Spacer(modifier = Modifier.height(12.dp))
        }
        Text(text = logs, modifier = Modifier.padding(16.dp))
    }
}

fun formatSize(b: Long): String {
    return if (b >= 1048576) String.format("%.2f MB", b / 1048576.0) else "${b / 1024} KB"
}

@Composable
private fun DeletionRow(
    item: PendingDeletion,
    selected: androidx.compose.runtime.snapshots.SnapshotStateMap<PendingDeletion, Boolean>,
    sdf: java.text.SimpleDateFormat,
    askEach: Boolean
) {
    if (askEach) {
        // MERGE: the file is gone from one side. Delete it from the other side too, or copy it back.
        Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
            Text(item.file, fontSize = 14.sp)
            Text("${formatSize(item.size)} · ${sdf.format(java.util.Date(item.time * 1000L))}", fontSize = 11.sp)
            Row(verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected = selected[item] == true, onClick = { selected[item] = true })
                Text(if (item.onPi) "Delete from Pi" else "Delete from phone", fontSize = 13.sp,
                    modifier = Modifier.clickable { selected[item] = true })
                Spacer(modifier = Modifier.width(12.dp))
                RadioButton(selected = selected[item] == false, onClick = { selected[item] = false })
                Text(if (item.onPi) "Restore to phone" else "Restore to Pi", fontSize = 13.sp,
                    modifier = Modifier.clickable { selected[item] = false })
            }
        }
        return
    }
    Row(
        modifier = Modifier.fillMaxWidth().clickable { selected[item] = selected[item] != true },
        verticalAlignment = Alignment.CenterVertically
    ) {
        Checkbox(checked = selected[item] == true, onCheckedChange = { selected[item] = it })
        Column {
            Text(item.file, fontSize = 14.sp)
            Text("${formatSize(item.size)} · ${sdf.format(java.util.Date(item.time * 1000L))}", fontSize = 11.sp)
        }
    }
}

@Composable
fun DeletionScreen(request: DeletionRequest) {
    // MERGE asks about each file with nothing pre-selected; PUSH/PULL pre-select every removal.
    val askEach = request.keptAreRestored
    val selected = remember(request) {
        mutableStateMapOf<PendingDeletion, Boolean>().apply { if (!askEach) request.items.forEach { put(it, true) } }
    }
    val sdf = remember { java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault()) }
    val onPi = request.items.filter { it.onPi }
    val onPhone = request.items.filter { !it.onPi }

    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        Text(if (askEach) "Deleted on One Side" else "Confirm Deletions", style = MaterialTheme.typography.headlineMedium)
        Text(
            if (askEach) "These files were deleted on one side since the last sync. Choose for each: delete it on the other side too, or restore it."
            else "Checked files will be deleted. Unchecked files are left as they are."
        )

        Spacer(modifier = Modifier.height(12.dp))

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = { request.items.forEach { selected[it] = true } },
                modifier = Modifier.weight(1f)
            ) {
                Text("Delete All")
            }
            OutlinedButton(
                onClick = { request.items.forEach { selected[it] = false } },
                modifier = Modifier.weight(1f)
            ) {
                Text(if (askEach) "Restore All" else "Keep All")
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        androidx.compose.foundation.lazy.LazyColumn(modifier = Modifier.weight(1f)) {
            if (onPi.isNotEmpty()) {
                item {
                    Column {
                        Text(if (askEach) "Deleted on the phone (${onPi.size})" else "Not on the phone → remove from Pi (${onPi.size})",
                            style = MaterialTheme.typography.titleMedium)
                        Text("Deleting moves them to Music/.trash on the Pi, so they can be recovered.", fontSize = 12.sp)
                    }
                }
                items(onPi.size) { i -> DeletionRow(onPi[i], selected, sdf, askEach) }
            }
            if (onPhone.isNotEmpty()) {
                item {
                    Column(modifier = Modifier.padding(top = 12.dp)) {
                        Text(if (askEach) "Deleted on the Pi (${onPhone.size})" else "Not on the Pi → remove from phone (${onPhone.size})",
                            style = MaterialTheme.typography.titleMedium)
                        Text("Deleting removes them from the phone permanently.", fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                    }
                }
                items(onPhone.size) { i -> DeletionRow(onPhone[i], selected, sdf, askEach) }
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        val unanswered = if (askEach) request.items.count { it !in selected } else 0
        Button(
            onClick = {
                SyncState.approvedDeletions = selected.filterValues { it }.keys.toSet()
                SyncState.pendingDeletions.value = null
            },
            enabled = unanswered == 0,
            modifier = Modifier.fillMaxWidth().height(50.dp)
        ) {
            val count = selected.count { it.value }
            val kept = request.items.size - count
            val keptWord = if (askEach) "restore" else "keep"
            Text(when {
                unanswered > 0 -> "Choose for $unanswered more file(s)"
                count > 0 -> "Delete $count, $keptWord $kept & continue"
                else -> "${keptWord.replaceFirstChar { it.uppercase() }} all & continue"
            })
        }
    }
}

@Composable
fun ConflictScreen(conflicts: List<Conflict>) {
    val resolved = remember { mutableStateMapOf<String, Boolean>() }
    val sdf = remember { java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault()) }

    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        Text("Conflicts Found", style = MaterialTheme.typography.headlineMedium)
        Text("Select which version to keep for each file.")
        
        Spacer(modifier = Modifier.height(12.dp))
        
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = { conflicts.forEach { resolved[it.file] = true } },
                modifier = Modifier.weight(1f)
            ) {
                Text("All Local")
            }
            OutlinedButton(
                onClick = { conflicts.forEach { resolved[it.file] = false } },
                modifier = Modifier.weight(1f)
            ) {
                Text("All Remote")
            }
        }
        
        Spacer(modifier = Modifier.height(12.dp))
        
        androidx.compose.foundation.lazy.LazyColumn(modifier = Modifier.weight(1f)) {
            items(conflicts.size) { i ->
                val c = conflicts[i]
                Card(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text(c.file, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
                        Spacer(modifier = Modifier.height(8.dp))
                        
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            // Local Box
                            val isLocalSelected = resolved[c.file] == true
                            val isLocalNewer = c.localTime > c.remoteTime
                            Card(
                                modifier = Modifier
                                    .weight(1f)
                                    .clickable { resolved[c.file] = true },
                                colors = CardDefaults.cardColors(
                                    containerColor = if (isLocalSelected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant
                                )
                            ) {
                                Column(modifier = Modifier.padding(8.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        RadioButton(selected = isLocalSelected, onClick = { resolved[c.file] = true })
                                        Text(
                                            "Local" + if (isLocalNewer) " (Newer)" else "",
                                            fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                                            fontSize = 13.sp
                                        )
                                    }
                                    Text("Size: ${formatSize(c.localSize)} (${c.localSize} B)", fontSize = 11.sp)
                                    Text("Date: ${sdf.format(java.util.Date(c.localTime * 1000L))}", fontSize = 11.sp)
                                }
                            }
                            
                            // Remote Box
                            val isRemoteSelected = resolved[c.file] == false
                            val isRemoteNewer = c.remoteTime > c.localTime
                            Card(
                                modifier = Modifier
                                    .weight(1f)
                                    .clickable { resolved[c.file] = false },
                                colors = CardDefaults.cardColors(
                                    containerColor = if (isRemoteSelected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant
                                )
                            ) {
                                Column(modifier = Modifier.padding(8.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        RadioButton(selected = isRemoteSelected, onClick = { resolved[c.file] = false })
                                        Text(
                                            "Remote" + if (isRemoteNewer) " (Newer)" else "",
                                            fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                                            fontSize = 13.sp
                                        )
                                    }
                                    Text("Size: ${formatSize(c.remoteSize)} (${c.remoteSize} B)", fontSize = 11.sp)
                                    Text("Date: ${sdf.format(java.util.Date(c.remoteTime * 1000L))}", fontSize = 11.sp)
                                }
                            }
                        }
                    }
                }
            }
        }
        
        Spacer(modifier = Modifier.height(12.dp))
        
        Button(
            onClick = {
                SyncState.resolvedConflicts = resolved.toMap()
                SyncState.pendingConflicts.value = null
            },
            modifier = Modifier.fillMaxWidth().height(50.dp)
        ) {
            val remaining = conflicts.count { !resolved.containsKey(it.file) }
            Text(if (remaining > 0) "Resolve & Continue ($remaining unselected)" else "Resolve & Continue Sync")
        }
    }
}

