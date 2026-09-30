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
    var logs by remember { mutableStateOf("Ready to sync.") }
    var progress by remember { mutableStateOf(0f) }
    var isSyncing by remember { mutableStateOf(false) }
    
    var useSdCard by remember { mutableStateOf(prefs.getBoolean("useSdCard", false)) }
    val coroutineScope = rememberCoroutineScope()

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
                isSyncing = true
                progress = 0f
                coroutineScope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            syncMusic(activity, useSdCard, mode) { status, percent ->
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
            LinearProgressIndicator(progress = progress, modifier = Modifier.fillMaxWidth().height(8.dp), color = MaterialTheme.colorScheme.primary)
            Spacer(modifier = Modifier.height(12.dp))
        }
        Text(text = logs, modifier = Modifier.padding(16.dp))
    }
}

// --- CORE SYNC ENGINE ---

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

fun getLocalFilesStandard(dir: File, basePath: String): Map<String, Pair<Long, Long>> {
    val result = mutableMapOf<String, Pair<Long, Long>>()
    val files = dir.listFiles() ?: return result
    for (f in files) {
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
        if (f.name == null) continue
        val relPath = if (basePath.isEmpty()) f.name!! else "$basePath/${f.name}"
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

class SafSourceFile(val contentResolver: ContentResolver, val file: DocumentFile) : LocalSourceFile {
    override fun getName() = file.name!!
    override fun getLength() = file.length()
    override fun getInputStream() = contentResolver.openInputStream(file.uri)!!
    override fun getChildren(filter: LocalFileFilter?) = mutableListOf<LocalSourceFile>()
    override fun isFile() = true
    override fun isDirectory() = false
    override fun providesAtimeMtime() = false
    override fun getLastAccessTime() = file.lastModified() / 1000L
    override fun getLastModifiedTime() = file.lastModified() / 1000L
    override fun getPermissions() = 0
}

fun createSafDestFile(contentResolver: ContentResolver, docFile: DocumentFile): LocalDestFile {
    return object : LocalDestFile {
        override fun getOutputStream(): OutputStream = contentResolver.openOutputStream(docFile.uri, "w")!!
        override fun getChild(name: String): LocalDestFile {
            val newFile = docFile.findFile(name) ?: docFile.createFile("application/octet-stream", name)!!
            return createSafDestFile(contentResolver, newFile)
        }
        override fun getTargetDirectory(): LocalDestFile = this
        override fun setPermissions(perms: Int) {}
        override fun setLastAccessedTime(t: Long) {}
        override fun setLastModifiedTime(t: Long) {}
    }
}

suspend fun syncMusic(activity: MainActivity, useSdCard: Boolean, mode: SyncMode, onProgress: suspend (String, Float) -> Unit) {
    onProgress("Connecting to raspberrypi.local...", 0f)
    val ssh = SSHClient()
    ssh.addHostKeyVerifier(PromiscuousVerifier())
    
    try {
        ssh.connect("raspberrypi.local") 
        ssh.authPassword("pi", "<password>")
        val sftp = ssh.newSFTPClient()
        
        onProgress("Scanning local and remote directories...", 0f)
        val remoteMap = getRemoteFiles(sftp, "Music").mapKeys { it.key.removePrefix("Music/") }
        
        val localMap = mutableMapOf<String, Pair<Long, Long>>()
        val standardDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), "")
        var safRoot: DocumentFile? = null
        
        if (useSdCard) {
            safRoot = DocumentFile.fromTreeUri(activity, activity.getSdCardUri()!!)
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
        
        for (f in allFiles) {
            val localPair = localMap[f] ?: Pair(0L, 0L)
            val remotePair = remoteMap[f] ?: Pair(0L, 0L)
            val localTime = localPair.first
            val localSize = localPair.second
            val remoteTime = remotePair.first
            val remoteSize = remotePair.second
            val isMismatch = (localSize != remoteSize) && (localTime > 0L && remoteTime > 0L)
            
            when (mode) {
                SyncMode.PUSH -> { if (localTime > 0L && (remoteTime == 0L || localTime > remoteTime || isMismatch)) toUpload.add(f) }
                SyncMode.PULL -> { if (remoteTime > 0L && (localTime == 0L || remoteTime > localTime || isMismatch)) toDownload.add(f) }
                SyncMode.MERGE -> {
                    if (localTime > 0L && remoteTime == 0L) toUpload.add(f)
                    else if (remoteTime > 0L && localTime == 0L) toDownload.add(f)
                    else if (localTime > remoteTime) toUpload.add(f)
                    else if (remoteTime > localTime) toDownload.add(f)
                    else if (isMismatch) toUpload.add(f) 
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
            val remoteDir = remotePath.substringBeforeLast('/', "")
            if (remoteDir.isNotEmpty()) {
                ssh.startSession().use { session -> session.exec("mkdir -p \"$remoteDir\"").join(5, java.util.concurrent.TimeUnit.SECONDS) }
            }
            
            if (useSdCard && safRoot != null) {
                val safFile = getOrCreateSafFile(safRoot, f)
                sftp.put(SafSourceFile(activity.contentResolver, safFile), remotePath)
            } else {
                val localPath = File(standardDir, f).absolutePath
                sftp.put(localPath, remotePath)
            }
            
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
            
            if (useSdCard && safRoot != null) {
                val safFile = getOrCreateSafFile(safRoot, f)
                sftp.get(remotePath, createSafDestFile(activity.contentResolver, safFile))
                // Note: SAF doesn't easily let us alter lastModifiedTime, but SSHJ destination wrapper might ignore it.
            } else {
                val localPath = File(standardDir, f).absolutePath
                File(localPath).parentFile?.mkdirs()
                sftp.get(remotePath, localPath)
                File(localPath).setLastModified(remoteTime * 1000L)
            }
            currentOp++
        }
        
        sftp.close()
        onProgress("Finished! Uploaded: ${toUpload.size}, Downloaded: ${toDownload.size}", 1f)
    } finally {
        ssh.disconnect()
    }
}
