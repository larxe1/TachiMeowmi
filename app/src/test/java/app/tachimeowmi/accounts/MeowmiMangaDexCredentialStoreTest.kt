package app.tachimeowmi.accounts

import app.tachimeowmi.accounts.MeowmiMangaDexApi.Response
import app.tachimeowmi.accounts.MeowmiMangaDexApi.SavedCredentials
import app.tachimeowmi.accounts.MeowmiMangaDexCredentialStore.CredentialStoreException
import app.tachimeowmi.accounts.MeowmiMangaDexCredentialStore.KeyProvider
import app.tachimeowmi.accounts.MeowmiMangaDexCredentialStore.Storage
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.Base64
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * Uses an ordinary software AES key in place of the Android Keystore, which only exists on a device.
 * So these tests cover the sealing, the saved format and the failure handling, not the Keystore
 * itself. Every credential here is made up.
 */
class MeowmiMangaDexCredentialStoreTest {

    private class MemoryStorage(var value: String? = null) : Storage {
        var writes = 0
        var deletes = 0
        override fun read(): String? = value
        override fun write(value: String) {
            this.value = value
            writes++
        }
        override fun delete() {
            value = null
            deletes++
        }
    }

    private fun newKey(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    private val key = newKey()
    private val storage = MemoryStorage()
    private val store = MeowmiMangaDexCredentialStore(storage) { key }
    private val full = SavedCredentials(CLIENT_ID, SECRET, REFRESH)

    private fun readableForms(value: String): List<String> {
        val decoded = Base64.getDecoder().decode(value.removePrefix(MeowmiMangaDexCredentialStore.VERSION_PREFIX))
        return listOf(value, decoded.toString(Charsets.ISO_8859_1), decoded.toString(Charsets.UTF_8))
    }

    @Test
    fun `a saved sign-in reads back exactly`() {
        store.load() shouldBe null

        store.save(full)

        store.load() shouldBe full
        MeowmiMangaDexCredentialStore(storage) { key }.load() shouldBe full
    }

    @Test
    fun `a sign-in without a refresh token reads back without one`() {
        store.save(full.copy(refreshToken = null))

        store.load() shouldBe SavedCredentials(CLIENT_ID, SECRET, null)
    }

    @Test
    fun `what is written does not contain the client id, the secret or the token in readable form`() {
        store.save(full)

        val written = storage.value!!
        written.startsWith(MeowmiMangaDexCredentialStore.VERSION_PREFIX) shouldBe true
        readableForms(written).forEach { form ->
            listOf(CLIENT_ID, SECRET, REFRESH, "clientSecret", "refreshToken").forEach { secret ->
                (secret in form) shouldBe false
            }
        }
    }

    @Test
    fun `saving the same sign-in twice writes different bytes`() {
        store.save(full)
        val first = storage.value
        store.save(full)

        (storage.value == first) shouldBe false
        store.load() shouldBe full
    }

    @Test
    fun `forgetting the session keeps the client and drops the refresh token`() {
        store.save(full)

        store.clearSession()

        store.load() shouldBe SavedCredentials(CLIENT_ID, SECRET, null)
        readableForms(storage.value!!).none { REFRESH in it } shouldBe true

        // Forgetting again changes nothing and writes nothing.
        val writes = storage.writes
        store.clearSession()
        storage.writes shouldBe writes
        store.load() shouldBe SavedCredentials(CLIENT_ID, SECRET, null)
    }

    @Test
    fun `forgetting the session on an empty store writes nothing`() {
        store.clearSession()

        storage.writes shouldBe 0
        storage.value shouldBe null
    }

    @Test
    fun `signing out removes the saved value`() {
        store.save(full)

        store.clearAll()

        storage.value shouldBe null
        store.load() shouldBe null
    }

    @Test
    fun `a damaged or unknown value reads as signed out instead of failing`() {
        store.save(full)
        val good = storage.value!!

        listOf(
            "",
            "v1:",
            "v1:not base64 at all!",
            "v1:" + Base64.getEncoder().encodeToString(ByteArray(5)),
            "v9:" + good.removePrefix("v1:"),
            good.dropLast(4),
            "plain text",
        ).forEach { bad ->
            storage.value = bad
            store.load() shouldBe null
        }
    }

    @Test
    fun `a value changed by even one byte is rejected`() {
        store.save(full)
        val bytes = Base64.getDecoder().decode(storage.value!!.removePrefix("v1:"))

        listOf(0, 12, bytes.size - 1).forEach { index ->
            val changed = bytes.copyOf().also { it[index] = (it[index].toInt() xor 0x01).toByte() }
            storage.value = "v1:" + Base64.getEncoder().encodeToString(changed)
            store.load() shouldBe null
        }
    }

    @Test
    fun `a value sealed with another key reads as signed out`() {
        store.save(full)

        MeowmiMangaDexCredentialStore(storage) { newKey() }.load() shouldBe null
    }

    @Test
    fun `an unavailable key reads as signed out and refuses to save without leaking anything`() {
        store.save(full)
        val broken = MeowmiMangaDexCredentialStore(storage, KeyProvider { error("keystore unavailable $SECRET") })

        broken.load() shouldBe null

        val before = storage.value
        val failure = assertThrows<CredentialStoreException> { broken.save(full) }
        storage.value shouldBe before
        listOf(CLIENT_ID, SECRET, REFRESH).none { it in failure.toString() } shouldBe true
    }

    @Test
    fun `forgetting the session removes everything when the trimmed value cannot be sealed`() {
        var failSealing = false
        val keyThatBreaks = KeyProvider {
            // Opening still works, but the next sealing does not.
            if (failSealing) error("keystore unavailable") else key.also { failSealing = true }
        }
        store.save(full)
        val fragile = MeowmiMangaDexCredentialStore(storage, keyThatBreaks)

        fragile.clearSession()

        // The refresh token must not survive a failed attempt to forget it.
        storage.value shouldBe null
        storage.deletes shouldBe 1
    }

    @Test
    fun `signing in through the client leaves no password and no readable secret in storage`() = runTest {
        val api = MeowmiMangaDexApi(
            transport = { Response(200, """{"access_token":"$ACCESS","refresh_token":"$REFRESH","expires_in":900}""") },
            credentials = store,
            userAgent = "TachiMeowmi/test (unit test)",
            nowMillis = { 0L },
            pause = {},
        )

        api.signIn("made-up-user", PASSWORD, CLIENT_ID, SECRET)

        store.load() shouldBe full
        api.isSignedIn() shouldBe true
        readableForms(storage.value!!).forEach { form ->
            listOf(PASSWORD, SECRET, REFRESH, ACCESS, CLIENT_ID, "made-up-user").forEach { secret ->
                (secret in form) shouldBe false
            }
        }

        api.signOut()
        storage.value shouldBe null
    }

    private companion object {
        const val PASSWORD = "made-up-password-9f2c"
        const val CLIENT_ID = "personal-client-made-up"
        const val SECRET = "made-up-secret-71ab"
        const val ACCESS = "made-up-access-token-55e0"
        const val REFRESH = "made-up-refresh-token-c3d4"
    }
}
