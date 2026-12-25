/*
 * User configuration (one remote, one target in v1), kept outside the database
 * so that the database stays a disposable cache.
 *
 * The S3 secret is stored only as AES-GCM ciphertext under a non-exportable
 * Android Keystore key; it is decrypted when a client is built.
 * [StatusStore] holds the shell's own observations (foreground start denied,
 * daily foreground limit hit) that feed the attention states.
 */
package mediabackup.app.data

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import mediabackup.core.Target
import mediabackup.s3.Credentials
import mediabackup.s3.S3Config
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

const val TARGET_ID = 1L

data class Config(
    val endpoint: String,
    val region: String,
    val bucket: String,
    val accessKeyId: String,
    val secretCiphertext: String,
    val folder: String,
    val prefix: String,
    val requireCharging: Boolean,
    val paused: Boolean,
    val setupAtMs: Long,
    /** Background uploads wait while Android reports the phone as warm (thermal status ≥ moderate). */
    val pauseWhenWarm: Boolean = true,
) {
    val target get() = Target(TARGET_ID, folder, prefix)

    fun s3Config(secrets: SecretBox) =
        S3Config(endpoint, region, bucket, Credentials(accessKeyId, secrets.decrypt(secretCiphertext)))
}

class ConfigStore(context: Context) {
    private val prefs: SharedPreferences = context.getSharedPreferences("config", Context.MODE_PRIVATE)
    private val state = MutableStateFlow(read())

    val config: StateFlow<Config?> get() = state

    fun current(): Config? = state.value

    /** Forgets the remote and target; setup starts from scratch. */
    fun clear() {
        prefs.edit(commit = true) { clear() }
        state.value = null
    }

    fun save(config: Config) {
        prefs.edit(commit = true) {
            putString("endpoint", config.endpoint)
            putString("region", config.region)
            putString("bucket", config.bucket)
            putString("accessKeyId", config.accessKeyId)
            putString("secretCiphertext", config.secretCiphertext)
            putString("folder", config.folder)
            putString("prefix", config.prefix)
            putBoolean("requireCharging", config.requireCharging)
            putBoolean("paused", config.paused)
            putLong("setupAtMs", config.setupAtMs)
            putBoolean("pauseWhenWarm", config.pauseWhenWarm)
        }
        state.value = config
    }

    private fun read(): Config? {
        val endpoint = prefs.getString("endpoint", null) ?: return null
        return Config(
            endpoint = endpoint,
            region = prefs.getString("region", "")!!,
            bucket = prefs.getString("bucket", "")!!,
            accessKeyId = prefs.getString("accessKeyId", "")!!,
            secretCiphertext = prefs.getString("secretCiphertext", "")!!,
            folder = prefs.getString("folder", DEFAULT_FOLDER)!!,
            prefix = prefs.getString("prefix", "")!!,
            requireCharging = prefs.getBoolean("requireCharging", false),
            paused = prefs.getBoolean("paused", true),
            setupAtMs = prefs.getLong("setupAtMs", 0),
            pauseWhenWarm = prefs.getBoolean("pauseWhenWarm", true),
        )
    }

    companion object {
        const val DEFAULT_FOLDER = "DCIM/Camera/"
    }
}

class StatusStore(context: Context) {
    private val prefs = context.getSharedPreferences("status", Context.MODE_PRIVATE)

    var foregroundDenied: Boolean
        get() = prefs.getBoolean("foregroundDenied", false)
        set(value) = prefs.edit { putBoolean("foregroundDenied", value) }

    var dailyFgsLimitHit: Boolean
        get() = prefs.getBoolean("dailyFgsLimitHit", false)
        set(value) = prefs.edit { putBoolean("dailyFgsLimitHit", value) }

    /** Attention kinds already notified, so the watchdog notifies once per new problem. */
    var notified: Set<String>
        get() = prefs.getStringSet("notified", emptySet())!!
        set(value) = prefs.edit { putStringSet("notified", value) }
}

class SecretBox {
    private val keyStore by lazy { KeyStore.getInstance("AndroidKeyStore").apply { load(null) } }

    private fun key(): SecretKey =
        (keyStore.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey
            ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
                init(
                    KeyGenParameterSpec
                        .Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .build(),
                )
                generateKey()
            }

    fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key()) }
        return Base64.getEncoder().encodeToString(cipher.iv + cipher.doFinal(plain.toByteArray()))
    }

    fun decrypt(encoded: String): String {
        val bytes = Base64.getDecoder().decode(encoded)
        val cipher =
            Cipher.getInstance(TRANSFORMATION).apply {
                init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, IV_BYTES))
            }
        return String(cipher.doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES))
    }

    private companion object {
        const val ALIAS = "s3-secret"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
    }
}
