package com.example.vs_sc.data.settings

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.example.vs_sc.data.ble.BleScanScope
import com.example.vs_sc.data.mqtt.DEFAULT_MQTT_TOPIC
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal data class DeviceFilters(
    val showSc02: Boolean = true,
    val showSm02: Boolean = true,
    val parseableOnly: Boolean = false,
) {
    val scanDeviceNames: List<String> get() = buildList {
        if (showSc02) add("SC02")
        if (showSm02) add("SM02")
    }

    fun scanScope(targetType: String?, targetAddress: String?): BleScanScope {
        val names = scanDeviceNames
        return BleScanScope(names, targetAddress.takeIf { targetType in names })
    }
}

internal data class AnalyzerSettings(
    val broker: String? = null,
    val username: String = "",
    val password: String = "",
    val publishTopic: String = DEFAULT_MQTT_TOPIC,
    val autoForward: Boolean = false,
    val historyLimit: Int = 200,
    val lastSelectedAddress: String? = null,
    val deviceFilters: DeviceFilters = DeviceFilters(),
)

internal class AnalyzerSettingsStore(
    private val context: Context,
    databaseName: String = "analyzer_settings.db",
) : SQLiteOpenHelper(context, databaseName, null, 2) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE settings (
                id INTEGER PRIMARY KEY CHECK (id = 1),
                broker TEXT,
                username TEXT NOT NULL DEFAULT '',
                password TEXT,
                publish_topic TEXT NOT NULL,
                auto_forward INTEGER NOT NULL DEFAULT 0,
                history_limit INTEGER NOT NULL DEFAULT 200,
                last_selected_address TEXT,
                show_sc02 INTEGER NOT NULL DEFAULT 1,
                show_sm02 INTEGER NOT NULL DEFAULT 1,
                parseable_only INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent(),
        )
        val legacy = context.getSharedPreferences("mqtt", Context.MODE_PRIVATE)
        db.insertOrThrow("settings", null, ContentValues().apply {
            put("id", 1)
            put("broker", legacy.getString("broker", null))
            put("publish_topic", legacy.getString("publishTopic", null) ?: DEFAULT_MQTT_TOPIC)
        })
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE settings ADD COLUMN show_sc02 INTEGER NOT NULL DEFAULT 1")
            db.execSQL("ALTER TABLE settings ADD COLUMN show_sm02 INTEGER NOT NULL DEFAULT 1")
            db.execSQL("ALTER TABLE settings ADD COLUMN parseable_only INTEGER NOT NULL DEFAULT 0")
        }
    }

    suspend fun load(onPasswordError: () -> Unit = {}): AnalyzerSettings = disk.async {
        readableDatabase.rawQuery(
            """
            SELECT broker, username, password, publish_topic, auto_forward, history_limit, last_selected_address,
                show_sc02, show_sm02, parseable_only
            FROM settings WHERE id = 1
            """.trimIndent(),
            null,
        ).use { row ->
            check(row.moveToFirst())
            AnalyzerSettings(
                broker = row.getString(0),
                username = row.getString(1),
                password = row.getString(2)?.let { encrypted ->
                    runCatching { PasswordCipher.decrypt(encrypted) }.onFailure { onPasswordError() }.getOrNull()
                }.orEmpty(),
                publishTopic = row.getString(3),
                autoForward = row.getInt(4) != 0,
                historyLimit = row.getInt(5).coerceIn(1, 1000),
                lastSelectedAddress = row.getString(6),
                deviceFilters = DeviceFilters(row.getInt(7) != 0, row.getInt(8) != 0, row.getInt(9) != 0),
            )
        }
    }.await()

    fun save(settings: AnalyzerSettings, saveCredentials: Boolean, onError: () -> Unit) {
        disk.launch {
            try {
                check(writableDatabase.update("settings", ContentValues().apply {
                    put("broker", settings.broker)
                    put("username", settings.username)
                    if (saveCredentials) {
                        put("password", settings.password.takeIf(String::isNotEmpty)?.let(PasswordCipher::encrypt))
                    }
                    put("publish_topic", settings.publishTopic)
                    put("auto_forward", settings.autoForward)
                    put("history_limit", settings.historyLimit)
                    put("last_selected_address", settings.lastSelectedAddress)
                    put("show_sc02", settings.deviceFilters.showSc02)
                    put("show_sm02", settings.deviceFilters.showSm02)
                    put("parseable_only", settings.deviceFilters.parseableOnly)
                }, "id = 1", null) == 1)
            } catch (_: Exception) {
                onError()
            }
        }
    }

    companion object {
        // Serialize disk operations and let a save finish if the Activity is closed immediately.
        private val disk = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
        private var instance: AnalyzerSettingsStore? = null

        @Synchronized
        fun get(context: Context): AnalyzerSettingsStore =
            instance ?: AnalyzerSettingsStore(context.applicationContext).also { instance = it }
    }
}

private object PasswordCipher {
    private const val ALIAS = "vs_sc_mqtt_password"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"

    fun encrypt(password: String): String {
        val key = existingKey() ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build())
            generateKey()
        }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        return encode(cipher.iv) + ":" + encode(cipher.doFinal(password.toByteArray(Charsets.UTF_8)))
    }

    fun decrypt(value: String): String {
        val (iv, encrypted) = value.split(':', limit = 2)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, checkNotNull(existingKey()), GCMParameterSpec(128, decode(iv)))
        return cipher.doFinal(decode(encrypted)).toString(Charsets.UTF_8)
    }

    private fun existingKey(): SecretKey? = KeyStore.getInstance("AndroidKeyStore").run {
        load(null)
        getKey(ALIAS, null) as? SecretKey
    }

    private fun encode(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.NO_WRAP)
    private fun decode(value: String) = Base64.decode(value, Base64.NO_WRAP)
}
