package com.musicsync

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun SettingsScreen(onClose: () -> Unit) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val saved = remember { PiSettings.load(context) }

    var host by remember { mutableStateOf(saved.host) }
    var port by remember { mutableStateOf(saved.port.toString()) }
    var user by remember { mutableStateOf(saved.user) }
    var status by remember { mutableStateOf("") }
    var offeredFingerprint by remember { mutableStateOf<String?>(null) }
    var testing by remember { mutableStateOf(false) }
    var trustedFingerprint by remember { mutableStateOf(saved.trustedFingerprint(context)) }
    val publicKey = remember { AppKey.authorizedKeysLine(context) }

    fun current(): PiSettings? {
        val p = port.trim().toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        if (host.isBlank() || user.isBlank()) return null
        return PiSettings(host.trim(), p, user.trim())
    }

    fun saveIfValid(): PiSettings? {
        val s = current() ?: run { status = "Enter a host, a user and a port between 1 and 65535."; return null }
        s.save(context)
        trustedFingerprint = s.trustedFingerprint(context)
        return s
    }

    fun test() {
        val s = saveIfValid() ?: return
        testing = true
        offeredFingerprint = null
        status = "Connecting to ${s.host}..."
        scope.launch {
            // (message, fingerprint to offer for trusting); state is updated back on the main thread
            val (message, offer) = withContext(Dispatchers.IO) {
                try {
                    connectToPi(context, s).use { ssh -> ssh.newSFTPClient().use { it.ls(REMOTE_ROOT) } }
                    Pair("Connected and logged in. The Pi's $REMOTE_ROOT folder is reachable.", null)
                } catch (e: UntrustedPiException) {
                    // A changed identity is never offered here: the user has to Forget the old one on purpose.
                    Pair(e.message ?: "The Pi isn't trusted.", if (s.trustedFingerprint(context) == null) e.fingerprint else null)
                } catch (e: Exception) {
                    Pair(e.message ?: e.toString(), null)
                }
            }
            status = message
            offeredFingerprint = offer
            testing = false
        }
    }

    Column(modifier = Modifier.fillMaxSize().padding(16.dp).verticalScroll(rememberScrollState())) {
        Text("Pi Connection", style = MaterialTheme.typography.headlineMedium)
        Spacer(modifier = Modifier.height(12.dp))

        OutlinedTextField(value = host, onValueChange = { host = it }, label = { Text("Pi address (IP or hostname)") },
            singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(value = port, onValueChange = { port = it.filter(Char::isDigit) }, label = { Text("SSH port") },
            singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth())
        OutlinedTextField(value = user, onValueChange = { user = it }, label = { Text("User on the Pi") },
            singleLine = true, modifier = Modifier.fillMaxWidth())

        Spacer(modifier = Modifier.height(16.dp))
        Text("This phone's SSH key", style = MaterialTheme.typography.titleMedium)
        Text("Add this line to ~/.ssh/authorized_keys of that user on the Pi. The app has no password.", fontSize = 12.sp)
        Text(publicKey, fontFamily = FontFamily.Monospace, fontSize = 11.sp, modifier = Modifier.padding(vertical = 6.dp))
        OutlinedButton(onClick = { clipboard.setText(AnnotatedString(publicKey)); status = "Key copied." }) {
            Text("Copy key")
        }

        Spacer(modifier = Modifier.height(16.dp))
        Text("Pi identity", style = MaterialTheme.typography.titleMedium)
        Text(trustedFingerprint?.let { "Trusted: $it" } ?: "Not trusted yet. Tap Test connection.", fontSize = 12.sp)
        if (trustedFingerprint != null) {
            TextButton(onClick = { current()?.forget(context); trustedFingerprint = null; status = "Forgot the Pi's identity." }) {
                Text("Forget (after reinstalling the Pi)")
            }
        }

        offeredFingerprint?.let { fp ->
            Card(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text("Trust this Pi?", style = MaterialTheme.typography.titleMedium)
                    Text(fp, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                    Text("Check it on the Pi with: ssh-keygen -lf /etc/ssh/ssh_host_ed25519_key.pub", fontSize = 12.sp)
                    Button(onClick = {
                        current()?.let { it.trust(context, fp); trustedFingerprint = fp }
                        offeredFingerprint = null
                        test()
                    }) { Text("Trust and retry") }
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))
        Button(onClick = { test() }, enabled = !testing, modifier = Modifier.fillMaxWidth().height(50.dp)) {
            Text(if (testing) "Testing..." else "Save & test connection")
        }
        OutlinedButton(onClick = { if (saveIfValid() != null) onClose() }, enabled = !testing,
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp).height(50.dp)) {
            Text("Save & back")
        }
        if (status.isNotEmpty()) Text(status, modifier = Modifier.padding(top = 12.dp))
    }
}
