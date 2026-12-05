package com.musicsync

import android.content.Context
import net.i2p.crypto.eddsa.EdDSAPrivateKey
import net.i2p.crypto.eddsa.EdDSAPublicKey
import net.i2p.crypto.eddsa.spec.EdDSANamedCurveTable
import net.i2p.crypto.eddsa.spec.EdDSAPrivateKeySpec
import net.i2p.crypto.eddsa.spec.EdDSAPublicKeySpec
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.common.Buffer
import net.schmizz.sshj.transport.verification.HostKeyVerifier
import net.schmizz.sshj.userauth.keyprovider.KeyPairWrapper
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.security.KeyPair
import java.security.MessageDigest
import java.security.PublicKey
import java.security.SecureRandom
import java.util.Base64

// --- CONNECTION SETTINGS, SSH KEY AND PI IDENTITY ---
// No password is stored anywhere: the app logs in with its own SSH key, and only to a Pi
// whose host key fingerprint the user has confirmed once.

private const val PREFS = "MusicSyncPrefs"

data class PiSettings(val host: String, val port: Int, val user: String) {
    /** Host keys are pinned per address, so pointing the app at another machine needs a new confirmation. */
    val pinKey: String get() = "hostKey_${host.lowercase()}:$port"

    companion object {
        const val DEFAULT_HOST = "raspberrypi.local"
        const val DEFAULT_PORT = 22
        const val DEFAULT_USER = "pi"

        fun load(context: Context): PiSettings {
            val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            return PiSettings(
                p.getString("piHost", DEFAULT_HOST) ?: DEFAULT_HOST,
                p.getInt("piPort", DEFAULT_PORT),
                p.getString("piUser", DEFAULT_USER) ?: DEFAULT_USER
            )
        }
    }

    fun save(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("piHost", host.trim())
            .putInt("piPort", port)
            .putString("piUser", user.trim())
            .apply()
    }

    fun trustedFingerprint(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(pinKey, null)

    fun trust(context: Context, fingerprint: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(pinKey, fingerprint).apply()
    }

    fun forget(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(pinKey).apply()
    }
}

/** The app's Ed25519 login key. Its 32-byte seed lives in no-backup app storage, so it never leaves the phone. */
object AppKey {
    private const val FILE = "ssh_key_ed25519.seed"
    private const val COMMENT = "music-sync-android"
    private val curve = EdDSANamedCurveTable.getByName(EdDSANamedCurveTable.ED_25519)

    fun keyPair(context: Context): KeyPair {
        val file = File(context.noBackupFilesDir, FILE)
        val seed = if (file.exists() && file.length() == 32L) {
            file.readBytes()
        } else {
            ByteArray(32).also {
                SecureRandom().nextBytes(it)
                file.writeBytes(it)
            }
        }
        val privSpec = EdDSAPrivateKeySpec(seed, curve)
        return KeyPair(EdDSAPublicKey(EdDSAPublicKeySpec(privSpec.a, curve)), EdDSAPrivateKey(privSpec))
    }

    /** The line to add to ~/.ssh/authorized_keys on the Pi. */
    fun authorizedKeysLine(context: Context): String {
        val pub = keyPair(context).public as EdDSAPublicKey
        val blob = ByteArrayOutputStream()
        DataOutputStream(blob).use { out ->
            val type = "ssh-ed25519".toByteArray()
            out.writeInt(type.size); out.write(type)
            out.writeInt(pub.abyte.size); out.write(pub.abyte)
        }
        return "ssh-ed25519 " + Base64.getEncoder().encodeToString(blob.toByteArray()) + " " + COMMENT
    }
}

fun fingerprintOf(key: PublicKey): String {
    val blob = Buffer.PlainBuffer().putPublicKey(key).compactData
    val digest = MessageDigest.getInstance("SHA-256").digest(blob)
    return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest)
}

/** Accepts only the pinned key; remembers what the Pi presented so the UI can offer to trust it. */
class PinnedHostKeyVerifier(private val expected: String?) : HostKeyVerifier {
    var seen: String? = null
        private set

    override fun verify(hostname: String?, port: Int, key: PublicKey): Boolean {
        val fp = fingerprintOf(key)
        seen = fp
        return expected != null && expected == fp
    }

    override fun findExistingAlgorithms(hostname: String?, port: Int): List<String> = emptyList()
}

class UntrustedPiException(val fingerprint: String?, message: String) : IOException(message)

/**
 * Connects and logs in with the app key. Throws [UntrustedPiException] when the Pi's identity hasn't been
 * confirmed yet or has changed; the caller decides whether to show the fingerprint for confirmation.
 */
fun connectToPi(context: Context, settings: PiSettings = PiSettings.load(context)): SSHClient {
    val expected = settings.trustedFingerprint(context)
    val verifier = PinnedHostKeyVerifier(expected)
    val ssh = SSHClient()
    ssh.addHostKeyVerifier(verifier)
    // Fail instead of hanging the foreground service forever if the Pi is offline or stalls mid-transfer
    ssh.connectTimeout = 10_000
    ssh.timeout = 30_000
    try {
        ssh.connect(settings.host, settings.port)
    } catch (e: Exception) {
        runCatching { ssh.disconnect() }
        val seen = verifier.seen
        if (seen != null && seen != expected) {
            throw UntrustedPiException(
                seen,
                if (expected == null) "This Pi isn't trusted yet. Open Settings, tap Test connection and confirm its fingerprint."
                else "The Pi's identity changed (expected $expected, got $seen). If you didn't reinstall the Pi, " +
                    "something else may be answering at ${settings.host}. Not connecting."
            )
        }
        throw IOException("Can't reach ${settings.host}:${settings.port}: ${e.message}", e)
    }
    try {
        ssh.authPublickey(settings.user, KeyPairWrapper(AppKey.keyPair(context)))
    } catch (e: Exception) {
        runCatching { ssh.disconnect() }
        throw IOException(
            "The Pi refused the app's key for user '${settings.user}'. Add the key from Settings to " +
                "~/.ssh/authorized_keys on the Pi.", e
        )
    }
    return ssh
}
