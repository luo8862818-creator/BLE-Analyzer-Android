package com.example.vs_sc

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.vs_sc.data.settings.AnalyzerSettingsStore
import com.example.vs_sc.data.settings.DeviceFilters
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class AnalyzerSettingsStoreTest {
    @Test
    fun migratesLegacySettingsAndRestoresEncryptedCredentialsAfterReopening() = runBlocking {
        val prefix = "settings-test-${UUID.randomUUID()}"
        val context = object : ContextWrapper(InstrumentationRegistry.getInstrumentation().targetContext) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                super.getSharedPreferences("$prefix-$name", mode)
        }
        val name = "$prefix.db"
        val legacy = context.getSharedPreferences("mqtt", Context.MODE_PRIVATE)
        assertTrue(legacy.edit().putString("broker", "mqtt://example.test:1883")
            .putString("publishTopic", "test/legacy").commit())
        try {
            val expected = AnalyzerSettingsStore(context, name).use { store ->
                val migrated = store.load()
                assertEquals("mqtt://example.test:1883", migrated.broker)
                assertEquals("test/legacy", migrated.publishTopic)
                val configured = migrated.copy(
                    username = "scanner", password = "test-密码", publishTopic = "test/new",
                    autoForward = true, historyLimit = 500, lastSelectedAddress = "48:52:01:00:06:3D",
                )
                store.save(configured, saveCredentials = true) { error("Unable to save settings") }
                val changed = configured.copy(historyLimit = 100,
                    deviceFilters = DeviceFilters(showSm02 = false, parseableOnly = true))
                store.save(changed, saveCredentials = false) { error("Unable to save history limit") }
                assertEquals(changed, store.load())
                store.readableDatabase.rawQuery("SELECT password FROM settings", null).use { row ->
                    assertTrue(row.moveToFirst())
                    assertNotEquals(configured.password, row.getString(0))
                }
                changed
            }
            AnalyzerSettingsStore(context, name).use { store -> assertEquals(expected, store.load()) }
        } finally {
            context.deleteDatabase(name)
            context.deleteSharedPreferences("$prefix-mqtt")
        }
    }

    @Test
    fun upgradesExistingSqliteDatabaseWithDefaultFilters() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "settings-v1-${UUID.randomUUID()}.db"
        try {
            context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { db ->
                db.execSQL(
                    """
                    CREATE TABLE settings (
                        id INTEGER PRIMARY KEY, broker TEXT, username TEXT, password TEXT,
                        publish_topic TEXT, auto_forward INTEGER, history_limit INTEGER, last_selected_address TEXT
                    )
                    """.trimIndent(),
                )
                db.execSQL("INSERT INTO settings VALUES (1, 'mqtt://example.test:1883', 'scanner', NULL, 'test/v1', 1, 500, '48:52:01:00:06:3D')")
                db.version = 1
            }
            AnalyzerSettingsStore(context, name).use { store ->
                val restored = store.load()
                assertEquals(DeviceFilters(), restored.deviceFilters)
                assertEquals("mqtt://example.test:1883", restored.broker)
                assertEquals("scanner", restored.username)
                assertEquals("test/v1", restored.publishTopic)
                assertTrue(restored.autoForward)
                assertEquals(500, restored.historyLimit)
                assertEquals("48:52:01:00:06:3D", restored.lastSelectedAddress)
            }
        } finally {
            context.deleteDatabase(name)
        }
        Unit
    }
}
