package app.tachimeowmi.accounts

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.core.content.edit
import app.tachimeowmi.accounts.MeowmiMangaDexApi.SavedCredentials
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Keeps the MangaDex refresh token and the user's client id and secret encrypted on this device.
 *
 * The value is sealed with AES-GCM under a key from [keyProvider]. On a phone that key lives in the
 * Android Keystore and cannot be copied out, so the saved value is useless on any other device. The
 * value sits in its own preference file that the app's settings system does not know about, which
 * keeps it out of Drive sync, chapter backups and .tachibk backups. The account password is never
 * given to this class.
 *
 * Anything that cannot be opened (a damaged value, a replaced key) reads as "signed out" instead of
 * crashing; the user simply signs in again.
 */
class MeowmiMangaDexCredentialStore(
    private val storage: Storage,
    private val keyProvider: KeyProvider,
) : MeowmiMangaDexApi.CredentialStore {

    /** Where the sealed text is kept. One value only. */
    interface Storage {
        fun read(): String?
        fun write(value: String)
        fun delete()
    }

    fun interface KeyProvider {
        fun key(): SecretKey
    }

    /** Fixed text only: the reason is never the saved value or any part of it. */
    class CredentialStoreException : Exception("The MangaDex sign-in could not be saved securely on this device.")

    @Synchronized
    override fun load(): SavedCredentials? {
        val sealed = storage.read() ?: return null
        return try {
            decode(open(sealed))
        } catch (_: Exception) {
            null
        }
    }

    @Synchronized
    override fun save(credentials: SavedCredentials) {
        val sealed = try {
            seal(encode(credentials))
        } catch (_: Exception) {
            throw CredentialStoreException()
        }
        storage.write(sealed)
    }

    @Synchronized
    override fun clearSession() {
        val current = load()
        if (current == null) {
            // Nothing readable is left, so there is no client to keep either.
            storage.delete()
        } else if (current.refreshToken != null) {
            try {
                save(current.copy(refreshToken = null))
            } catch (_: CredentialStoreException) {
                // If the trimmed value cannot be sealed, remove everything rather than keep a token
                // that was meant to be forgotten.
                storage.delete()
            }
        }
    }

    @Synchronized
    override fun clearAll() {
        storage.delete()
    }

    private fun seal(plain: ByteArray): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        // The cipher picks a fresh random IV every time; the Android Keystore insists on that.
        cipher.init(Cipher.ENCRYPT_MODE, keyProvider.key())
        cipher.updateAAD(ASSOCIATED_DATA)
        val iv = cipher.iv
        check(iv.size == IV_SIZE_BYTES)
        val sealed = cipher.doFinal(plain)
        return VERSION_PREFIX + Base64.getEncoder().encodeToString(iv + sealed)
    }

    private fun open(value: String): ByteArray {
        require(value.startsWith(VERSION_PREFIX))
        val bytes = Base64.getDecoder().decode(value.removePrefix(VERSION_PREFIX))
        require(bytes.size > IV_SIZE_BYTES)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        val spec = GCMParameterSpec(TAG_SIZE_BITS, bytes, 0, IV_SIZE_BYTES)
        cipher.init(Cipher.DECRYPT_MODE, keyProvider.key(), spec)
        cipher.updateAAD(ASSOCIATED_DATA)
        return cipher.doFinal(bytes, IV_SIZE_BYTES, bytes.size - IV_SIZE_BYTES)
    }

    private fun encode(credentials: SavedCredentials): ByteArray {
        val json = buildJsonObject {
            put(KEY_CLIENT_ID, credentials.clientId)
            put(KEY_CLIENT_SECRET, credentials.clientSecret)
            credentials.refreshToken?.let { put(KEY_REFRESH_TOKEN, it) }
        }
        return json.toString().toByteArray(Charsets.UTF_8)
    }

    private fun decode(plain: ByteArray): SavedCredentials? {
        val json = Json.parseToJsonElement(plain.toString(Charsets.UTF_8)) as? JsonObject ?: return null
        val clientId = json.text(KEY_CLIENT_ID) ?: return null
        val clientSecret = json.text(KEY_CLIENT_SECRET) ?: return null
        return SavedCredentials(clientId, clientSecret, json.text(KEY_REFRESH_TOKEN))
    }

    private fun JsonObject.text(key: String): String? {
        return (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.takeIf { it.isNotEmpty() }
    }

    /** A key that stays inside the Android Keystore. It is created the first time it is needed. */
    class AndroidKeyStoreKeyProvider(private val alias: String = KEY_ALIAS) : KeyProvider {
        override fun key(): SecretKey {
            val keyStore = KeyStore.getInstance(ANDROID_KEY_STORE).apply { load(null) }
            (keyStore.getKey(alias, null) as? SecretKey)?.let { return it }

            val spec = KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(KEY_SIZE_BITS)
                .build()
            return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEY_STORE)
                .apply { init(spec) }
                .generateKey()
        }
    }

    /** A preference file of its own, written straight away so a sign-out is gone at once. */
    class PreferenceStorage(context: Context) : Storage {
        private val prefs = (context.applicationContext ?: context)
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        override fun read(): String? = prefs.getString(PREF_KEY, null)

        override fun write(value: String) {
            prefs.edit(commit = true) { putString(PREF_KEY, value) }
        }

        override fun delete() {
            prefs.edit(commit = true) { remove(PREF_KEY) }
        }
    }

    companion object {
        const val PREFS_NAME = "meowmi_mangadex_account"
        const val KEY_ALIAS = "meowmi_mangadex_account_key"
        const val VERSION_PREFIX = "v1:"

        private const val PREF_KEY = "sealed"
        private const val ANDROID_KEY_STORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val KEY_SIZE_BITS = 256
        private const val IV_SIZE_BYTES = 12
        private const val TAG_SIZE_BITS = 128
        private const val KEY_CLIENT_ID = "clientId"
        private const val KEY_CLIENT_SECRET = "clientSecret"
        private const val KEY_REFRESH_TOKEN = "refreshToken"
        private val ASSOCIATED_DATA = "meowmi-mangadex-account-v1".toByteArray(Charsets.UTF_8)

        fun create(context: Context): MeowmiMangaDexCredentialStore {
            return MeowmiMangaDexCredentialStore(PreferenceStorage(context), AndroidKeyStoreKeyProvider())
        }
    }
}
