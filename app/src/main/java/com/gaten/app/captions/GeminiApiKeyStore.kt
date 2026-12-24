package com.gaten.app.captions

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

interface GeminiCredentials {
    fun hasKey(): Boolean
    fun read(): String?
    fun save(key: String): Boolean
    fun clear(): Boolean
}

class GeminiApiKeyStore(context: Context) : GeminiCredentials {

    private val appContext = context.applicationContext
    private val file = File(File(appContext.noBackupFilesDir, DIR), KEY_FILE)

    override fun hasKey(): Boolean = file.isFile && hasKeystoreAlias()

    override fun read(): String? {
        val stored = try {
            if (file.isFile) file.readText() else return null
        } catch (_: IOException) {
            return null
        }
        val parts = stored.trim().split(':', limit = 2)
        if (parts.size != 2) {
            clearAndFallback()
            return null
        }
        return try {
            val key = key(createIfMissing = false)
            if (key == null) {
                clearAndFallback()
                return null
            }
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, base64(parts[0])))
            String(cipher.doFinal(base64(parts[1])), Charsets.UTF_8)
        } catch (_: GeneralSecurityException) {
            clearAndFallback()
            null
        } catch (_: IllegalArgumentException) {
            clearAndFallback()
            null
        }
    }

    override fun save(key: String): Boolean {
        try {
            val secretKey = key(createIfMissing = true)
            if (secretKey != null) {
                return encryptAndWrite(key, secretKey)
            }
        } catch (_: GeneralSecurityException) {
        } catch (_: IOException) {
            return false
        }
        return try {
            deleteAlias()
            val regenerated = generateKey()
            encryptAndWrite(key, regenerated)
        } catch (_: GeneralSecurityException) {
            false
        } catch (_: IOException) {
            false
        }
    }

    override fun clear(): Boolean {
        file.delete()
        deleteAlias()
        return !file.isFile && !hasKeystoreAlias()
    }

    private fun clearAndFallback() {
        clear()
        SpeechPreference.fallbackAfterGeminiKeyRemoval(appContext)
    }

    private fun encryptAndWrite(key: String, secretKey: SecretKey): Boolean {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey)
        val ciphertext = cipher.doFinal(key.toByteArray(Charsets.UTF_8))
        file.parentFile?.mkdirs()
        val temp = File.createTempFile(file.name, PART, file.parentFile)
        try {
            temp.writeText(
                "${Base64.encodeToString(cipher.iv, FLAGS)}:${Base64.encodeToString(ciphertext, FLAGS)}"
            )
            if (!temp.renameTo(file)) {
                file.delete()
                if (!temp.renameTo(file)) {
                    return false
                }
            }
        } finally {
            temp.delete()
        }
        return true
    }

    private fun hasKeystoreAlias(): Boolean = try {
        keystore().containsAlias(ALIAS)
    } catch (_: GeneralSecurityException) {
        false
    } catch (_: IOException) {
        false
    }

    private fun deleteAlias() {
        try {
            keystore().deleteEntry(ALIAS)
        } catch (_: GeneralSecurityException) {
        } catch (_: IOException) {
        }
    }

    private fun key(createIfMissing: Boolean): SecretKey? = try {
        val existing = keystore().getKey(ALIAS, null) as? SecretKey
        when {
            existing != null -> existing
            createIfMissing -> generateKey()
            else -> null
        }
    } catch (_: GeneralSecurityException) {
        null
    } catch (_: IOException) {
        null
    }

    private fun generateKey(): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }

    private fun keystore(): KeyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }

    private fun base64(text: String): ByteArray = Base64.decode(text, FLAGS)

    private companion object {
        const val KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "gaten-gemini-api-key"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val TAG_BITS = 128
        const val DIR = "gemini"
        const val KEY_FILE = "api_key"
        const val FLAGS = Base64.NO_WRAP
        const val PART = ".part"
    }
}

sealed interface GeminiKeyValidationResult {
    data object Valid : GeminiKeyValidationResult
    data class Invalid(val code: String, val message: String) : GeminiKeyValidationResult
}

object GeminiApiKeyValidator {

    private const val MODELS_URL = "https://generativelanguage.googleapis.com/v1beta/models?pageSize=1"
    private const val HEADER_API_KEY = "x-goog-api-key"
    private const val TIMEOUT_SECONDS = 10L

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .writeTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }

    fun hasValidCharacters(key: String): Boolean =
        key.isNotEmpty() && key.all { ch -> ch.code in 0x21..0x7E }

    fun validate(rawKey: String): GeminiKeyValidationResult {
        val trimmed = rawKey.trim()
        if (trimmed.isEmpty()) {
            return GeminiKeyValidationResult.Invalid("GEMINI_KEY_EMPTY", "Enter a Gemini API key.")
        }
        if (!hasValidCharacters(trimmed)) {
            return GeminiKeyValidationResult.Invalid(
                "GEMINI_KEY_INVALID",
                "API keys can only contain standard printable characters without spaces."
            )
        }
        return try {
            val request = Request.Builder()
                .url(MODELS_URL)
                .header(HEADER_API_KEY, trimmed)
                .get()
                .build()
            client.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    GeminiKeyValidationResult.Valid
                } else {
                    val kind = CaptionFailure.geminiFailureKindForHttpCode(response.code)
                    val code = when (kind) {
                        GeminiFailureKind.INVALID_KEY -> "GEMINI_KEY_INVALID"
                        GeminiFailureKind.QUOTA_EXCEEDED -> "GEMINI_QUOTA_EXCEEDED"
                        GeminiFailureKind.NETWORK -> "GEMINI_NETWORK_ERROR"
                        GeminiFailureKind.SERVER_CLOSED -> "GEMINI_SERVER_ERROR"
                    }
                    val message = when (kind) {
                        GeminiFailureKind.INVALID_KEY -> "That API key was rejected by Google."
                        GeminiFailureKind.QUOTA_EXCEEDED -> CaptionFailure.GEMINI_QUOTA_EXCEEDED
                        GeminiFailureKind.NETWORK -> CaptionFailure.GEMINI_NETWORK_ERROR
                        GeminiFailureKind.SERVER_CLOSED -> "Could not verify the API key right now. Try again."
                    }
                    GeminiKeyValidationResult.Invalid(code, message)
                }
            }
        } catch (_: IOException) {
            GeminiKeyValidationResult.Invalid("GEMINI_NETWORK_ERROR", CaptionFailure.GEMINI_NETWORK_ERROR)
        } catch (_: Exception) {
            GeminiKeyValidationResult.Invalid("GEMINI_SERVER_ERROR", "Could not verify the API key right now. Try again.")
        }
    }
}
