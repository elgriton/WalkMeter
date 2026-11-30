package com.example.pedometer

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Keeps the bot token encrypted with a non-exportable Android Keystore key. */
object TelegramConfig {
    private const val PREFS = "telegram_config"
    private const val TOKEN = "token_encrypted"
    private const val CHAT_ID = "chat_id"
    private const val KEY_ALIAS = "pedometer_telegram_token"

    fun token(context: Context): String = runCatching {
        val encoded = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(TOKEN, null) ?: return ""
        val encrypted = Base64.decode(encoded, Base64.NO_WRAP)
        val iv = encrypted.copyOfRange(0, 12)
        val cipherText = encrypted.copyOfRange(12, encrypted.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
        String(cipher.doFinal(cipherText), StandardCharsets.UTF_8)
    }.getOrDefault("")

    fun chatId(context: Context): String = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(CHAT_ID, "") ?: ""

    fun save(context: Context, token: String, chatId: String): Boolean = runCatching {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val tokenValue = token.trim()
        val editor = prefs.edit().putString(CHAT_ID, chatId.trim())
        if (tokenValue.isBlank()) {
            editor.remove(TOKEN)
        } else {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val encrypted = cipher.iv + cipher.doFinal(tokenValue.toByteArray(StandardCharsets.UTF_8))
            editor.putString(TOKEN, Base64.encodeToString(encrypted, Base64.NO_WRAP))
        }
        editor.commit()
    }.getOrDefault(false)

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }
}

object TelegramBotApi {
    fun sendLocation(token: String, chatId: String, lat: Double, lon: Double, steps: Int): Boolean = runCatching {
        val latitude = "%.6f".format(java.util.Locale.US, lat)
        val longitude = "%.6f".format(java.util.Locale.US, lon)
        val mapUrl = "https://www.openstreetmap.org/?mlat=$latitude&mlon=$longitude#map=17/$latitude/$longitude"
        val message = "Текущая геопозиция прогулки:\n$mapUrl\nШагов: $steps"
        val body = JSONObject().put("chat_id", chatId).put("text", message).toString().toByteArray(StandardCharsets.UTF_8)
        val connection = URL("https://api.telegram.org/bot$token/sendMessage").openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 10_000
            connection.readTimeout = 10_000
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            connection.outputStream.use { it.write(body) }
            if (connection.responseCode !in 200..299) return false
            val response = connection.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
            JSONObject(response).optBoolean("ok", false)
        } finally {
            connection.disconnect()
        }
    }.getOrDefault(false)
}
