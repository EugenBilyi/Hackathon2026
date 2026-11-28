package dev.wearable.phone

import android.content.Context
import android.util.Base64
import dev.wearable.protocol.CompanionAuth

internal class PairingSecretStore(context: Context) {
    private val preferences = context.getSharedPreferences("pairing", Context.MODE_PRIVATE)

    fun get(): ByteArray? = preferences.getString("secret", null)?.let {
        Base64.decode(it, Base64.NO_WRAP).takeIf { bytes -> bytes.size == CompanionAuth.SECRET_BYTES }
    }

    fun put(secret: ByteArray) {
        require(secret.size == CompanionAuth.SECRET_BYTES)
        check(preferences.edit().putString("secret", Base64.encodeToString(secret, Base64.NO_WRAP)).commit())
    }
}