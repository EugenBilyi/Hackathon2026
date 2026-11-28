package dev.wearable.phone

import android.content.Context
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ServerConfigStoreTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext.createDeviceProtectedStorageContext()

    @Test
    fun parsesAdminSetupCode() {
        val config = ServerConfig.fromSetupUri(Uri.parse("wearable://setup?server=https%3A%2F%2Fexample.com&token=abc-123_x"))
        assertEquals(ServerConfig("https://example.com", "abc-123_x"), config)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsCleartextServerInSetupCode() {
        ServerConfig.fromSetupUri(Uri.parse("wearable://setup?server=http%3A%2F%2Fexample.com&token=abc"))
    }

    @Test
    fun storesTokenEncryptedAndSurvivesReopen() {
        val token = "secret-token-value-for-test"
        ServerConfigStore(context).apply { clear(); put(ServerConfig("https://example.com", token)) }
        val raw = context.getSharedPreferences("server", Context.MODE_PRIVATE).all.values.joinToString()
        assertFalse(raw.contains(token))
        assertEquals(token, ServerConfigStore(context).get()?.token)
        ServerConfigStore(context).clear()
        assertNull(ServerConfigStore(context).get())
    }
}
