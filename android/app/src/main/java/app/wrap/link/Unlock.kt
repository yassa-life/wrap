package app.wrap.link

import android.app.Activity
import android.content.Context
import android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_STRONG
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.concurrent.thread

/** Only shows Android's fingerprint window, for the home screen widget. */
class UnlockActivity : Activity() {
    override fun onCreate(b: android.os.Bundle?) {
        super.onCreate(b)
        thread { runCatching { Core.begin(this) } }
        Unlock.run(this, { android.widget.Toast.makeText(applicationContext, it, android.widget.Toast.LENGTH_LONG).show(); finish() }) { finish() }
    }
}

/** Unlocks the laptop. The laptop's password never comes here: this phone keeps the key that opens it, and Android only lets that out after a fingerprint. */
// shortcut: one laptop, store a key per device id when someone links two
object Unlock {
    private const val NAME = "laptop-unlock"
    private fun saved(c: Context) = c.getSharedPreferences(NAME, Context.MODE_PRIVATE)
    fun ready(c: Context) = saved(c).contains("key")

    /** The first time this fetches the key that the laptop has just made, after that it unlocks. `say` is called on the main thread. */
    fun run(a: Activity, say: (String) -> Unit, cancelled: () -> Unit = {}) {
        val old = saved(a).getString("key", null)?.split(' ')?.map { Base64.decode(it, Base64.NO_WRAP) }
        val cipher = runCatching {
            Cipher.getInstance("AES/GCM/NoPadding").apply { if (old == null) init(Cipher.ENCRYPT_MODE, lock()) else init(Cipher.DECRYPT_MODE, lock(), GCMParameterSpec(128, old[0])) }
        }.getOrElse {
            if (it is KeyPermanentlyInvalidatedException) { forget(a); return say("The fingerprints on this phone changed. Set up phone unlock again on the laptop's Wrap page.") }
            return say("Add a fingerprint in the phone's settings first.")
        }
        BiometricPrompt.Builder(a).setTitle(if (old == null) "Set up laptop unlock" else "Unlock laptop").setAllowedAuthenticators(BIOMETRIC_STRONG).setConfirmationRequired(false)
            .setNegativeButton("Cancel", a.mainExecutor) { _, _ -> cancelled() }.build()
            .authenticate(BiometricPrompt.CryptoObject(cipher), CancellationSignal(), a.mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationError(code: Int, text: CharSequence) { if (code != BiometricPrompt.BIOMETRIC_ERROR_CANCELED && code != BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED) say(text.toString()) else cancelled() }
                override fun onAuthenticationSucceeded(r: BiometricPrompt.AuthenticationResult) { thread {
                    val text = runCatching {
                        if (old == null) {
                            val sealed = cipher.doFinal(Core.go("unlock_key").getString("key").toByteArray())
                            saved(a).edit().putString("key", listOf(cipher.iv, sealed).joinToString(" ") { Base64.encodeToString(it, Base64.NO_WRAP) }).apply()
                            "Ready. Lock the laptop and tap Unlock to try it."
                        } else if (Core.go("unlock", "key" to String(cipher.doFinal(old[1]))).optBoolean("stale")) { forget(a); "Phone unlock was set up again on the laptop. Tap Unlock once more to fetch the new key." }
                        else "Unlocking the laptop"
                    }.getOrElse { it.message ?: "The laptop could not be reached" }
                    a.runOnUiThread { say(text) }
                } }
            })
    }
    fun forget(c: Context) { saved(c).edit().clear().apply(); runCatching { KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(NAME) } }

    private fun lock(): SecretKey = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.getKey(NAME, null) as SecretKey?
        ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(NAME, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT).setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setUserAuthenticationRequired(true).setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG).setUnlockedDeviceRequired(true).build())
        }.generateKey()
}
