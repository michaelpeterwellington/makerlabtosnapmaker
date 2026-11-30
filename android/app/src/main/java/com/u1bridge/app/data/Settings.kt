package com.u1bridge.app.data

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.content.edit
import com.u1bridge.app.backend.BackendConfig
import com.u1bridge.app.printer.PrinterAddress
import com.u1bridge.app.printer.PrinterConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class AppSettings(
    val backendUrl: String = "",
    val backendSecret: String = "",
    val printerHost: String = "",
    val printerPort: Int = PrinterAddress.DEFAULT_PORT,
    val moonrakerApiKey: String = "",
    val ntfyUrl: String = "",
    val startImmediately: Boolean = false,
    val keepCreatorSettings: Boolean = true,
    val bedLevelDefault: Boolean = true,
    /** Slice with the built-in slicer (default) instead of the remote backend. */
    val sliceLocally: Boolean = true,
    /** Debug builds only: the fake slicer engine (G-code not printable). */
    val useFakeSlicer: Boolean = false,
) {
    val printerAddress: PrinterAddress? get() = PrinterAddress.parse(printerHost, printerPort)
    val printerConfig: PrinterConfig? get() = printerAddress?.let { PrinterConfig(it, moonrakerApiKey.ifBlank { null }) }
    val backendConfig: BackendConfig?
        get() = if (backendUrl.isBlank()) null else BackendConfig(backendUrl.trim(), backendSecret.trim())
    val backendReady: Boolean get() = backendUrl.isNotBlank() && backendSecret.isNotBlank()
    /** Local slicing needs only the printer; the backend URL/secret matter only for remote slicing. */
    val isConfigured: Boolean get() = printerAddress != null && (sliceLocally || backendReady)
}

/**
 * Encrypts small strings with an AES-256-GCM key that lives in the Android Keystore
 * (never leaves secure hardware where available). Output: base64(iv ‖ ciphertext).
 */
class SecretBox(private val alias: String = "u1bridge_secrets") {
    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val out = cipher.iv + cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(out, Base64.NO_WRAP)
    }

    fun decrypt(encoded: String): String? = runCatching {
        val bytes = Base64.decode(encoded, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, 12))
        String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8)
    }.getOrNull()
}

/** Plain settings in SharedPreferences; the backend secret and Moonraker API key encrypted with [SecretBox]. */
class SettingsRepository(context: Context) {
    private val prefs: SharedPreferences = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val secure: SharedPreferences = context.getSharedPreferences("secure", Context.MODE_PRIVATE)
    private val box = SecretBox()

    private val _settings = MutableStateFlow(load())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()
    val current: AppSettings get() = _settings.value

    private fun secret(key: String): String = secure.getString(key, null)?.let { box.decrypt(it) }.orEmpty()

    private fun load() = AppSettings(
        backendUrl = prefs.getString("backend_url", "").orEmpty(),
        backendSecret = secret("backend_secret"),
        printerHost = prefs.getString("printer_host", "").orEmpty(),
        printerPort = prefs.getInt("printer_port", PrinterAddress.DEFAULT_PORT),
        moonrakerApiKey = secret("moonraker_api_key"),
        ntfyUrl = prefs.getString("ntfy_url", "").orEmpty(),
        startImmediately = prefs.getBoolean("start_immediately", false),
        keepCreatorSettings = prefs.getBoolean("keep_creator", true),
        bedLevelDefault = prefs.getBoolean("bed_level_default", true),
        sliceLocally = prefs.getBoolean("slice_locally", true),
        useFakeSlicer = prefs.getBoolean("fake_slicer", false),
    )

    fun update(transform: (AppSettings) -> AppSettings) {
        val old = _settings.value
        val s = transform(old)
        prefs.edit {
            putString("backend_url", s.backendUrl.trim())
            putString("printer_host", s.printerHost.trim())
            putInt("printer_port", s.printerPort)
            putString("ntfy_url", s.ntfyUrl.trim())
            putBoolean("start_immediately", s.startImmediately)
            putBoolean("keep_creator", s.keepCreatorSettings)
            putBoolean("bed_level_default", s.bedLevelDefault)
            putBoolean("slice_locally", s.sliceLocally)
            putBoolean("fake_slicer", s.useFakeSlicer)
        }
        if (s.backendSecret != old.backendSecret || s.moonrakerApiKey != old.moonrakerApiKey) {
            secure.edit {
                putString("backend_secret", box.encrypt(s.backendSecret.trim()))
                putString("moonraker_api_key", box.encrypt(s.moonrakerApiKey.trim()))
            }
        }
        _settings.value = s.copy(backendSecret = s.backendSecret.trim(), moonrakerApiKey = s.moonrakerApiKey.trim())
    }
}
