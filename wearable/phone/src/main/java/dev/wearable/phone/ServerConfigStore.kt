package dev.wearable.phone

import android.content.Context
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal data class ServerConfig(val server: String, val token: String) {
    companion object {
        /** Parses the admin QR payload `wearable://setup?server=https://…&token=…`. */
        fun fromSetupUri(uri: Uri): ServerConfig {
            require(uri.scheme == "wearable" && uri.host == "setup") { "Not a setup code" }
            val server = requireNotNull(uri.getQueryParameter("server")) { "Server missing" }
            val token = requireNotNull(uri.getQueryParameter("token")) { "Token missing" }
            HttpsJobsApi(server, token)
            return ServerConfig(server, token)
        }
    }
}

/** Keeps the server token encrypted with a non-exportable Android Keystore key. */
internal class ServerConfigStore(context: Context) {
    private val preferences = context.getSharedPreferences("server", Context.MODE_PRIVATE)

    fun get(): ServerConfig? {
        val server = preferences.getString(SERVER, null) ?: return null
        val sealed = preferences.getString(TOKEN, null) ?: return null
        val bytes = Base64.decode(sealed, Base64.NO_WRAP)
        val token = runCatching {
            Cipher.getInstance(TRANSFORMATION).run {
                init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, IV_BYTES))
                String(doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES), Charsets.UTF_8)
            }
        }.getOrNull() ?: return null
        return ServerConfig(server, token)
    }

    fun put(config: ServerConfig) {
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key()) }
        require(cipher.iv.size == IV_BYTES)
        val sealed = cipher.iv + cipher.doFinal(config.token.toByteArray(Charsets.UTF_8))
        check(preferences.edit()
            .putString(SERVER, config.server)
            .putString(TOKEN, Base64.encodeToString(sealed, Base64.NO_WRAP))
            .commit())
    }

    fun clear() {
        check(preferences.edit().clear().commit())
    }

    private fun key(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (keyStore.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE).run {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build())
            generateKey()
        }
    }

    private companion object {
        const val KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "server-token"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val SERVER = "server"
        const val TOKEN = "token"
    }
}
