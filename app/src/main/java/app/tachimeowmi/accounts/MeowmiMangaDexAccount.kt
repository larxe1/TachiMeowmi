package app.tachimeowmi.accounts

import android.content.Context
import app.tachimeowmi.accounts.MeowmiMangaDexApi.Request
import app.tachimeowmi.accounts.MeowmiMangaDexApi.Response
import app.tachimeowmi.accounts.MeowmiMangaDexApi.Transport
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * The one MangaDex account client of the app. It is created the first time the MangaDex Follows
 * screen needs it, with the encrypted store and a network connection of its own.
 */
@Inject
@SingleIn(AppScope::class)
class MeowmiMangaDexAccount(
    context: Context,
) {
    private val appContext = context.applicationContext ?: context

    val api: MeowmiMangaDexApi by lazy {
        MeowmiMangaDexApi(
            transport = OkHttpTransport(),
            credentials = MeowmiMangaDexCredentialStore.create(appContext),
            userAgent = USER_AGENT,
        )
    }

    /**
     * A plain connection used for nothing else. It deliberately does not reuse the app's shared
     * client: that one carries the reader's cookies and a browser-like identity, while MangaDex asks
     * for an honest app name. Redirects are not followed, so the account token can never be carried
     * to another address by one.
     */
    class OkHttpTransport(
        private val client: OkHttpClient = defaultClient(),
    ) : Transport {

        override suspend fun execute(request: Request): Response = withContext(Dispatchers.IO) {
            val builder = okhttp3.Request.Builder().url(request.url)
            request.headers.forEach { (name, value) -> builder.header(name, value) }
            if (request.method == "POST") {
                val form = FormBody.Builder()
                request.form.forEach { (name, value) -> form.add(name, value) }
                builder.post(form.build())
            } else {
                builder.get()
            }

            client.newCall(builder.build()).execute().use { response ->
                Response(
                    code = response.code,
                    body = response.body.string(),
                    headers = response.headers.names().associateWith { response.header(it).orEmpty() },
                )
            }
        }

        private companion object {
            fun defaultClient(): OkHttpClient {
                return OkHttpClient.Builder()
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .connectTimeout(30, TimeUnit.SECONDS)
                    .readTimeout(60, TimeUnit.SECONDS)
                    .callTimeout(90, TimeUnit.SECONDS)
                    .build()
            }
        }
    }

    private companion object {
        val USER_AGENT = "TachiMeowmi/${BuildConfig.VERSION_NAME.removePrefix("v")} (Android manga reader)"
    }
}
