package app.tachimeowmi.sync

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import logcat.LogPriority
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import tachiyomi.core.common.util.system.logcat
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class RemoteSyncPulse(
    val userId: String? = null,
    val deviceId: String,
    val platform: String? = null,
    val eventKind: String? = null,
    val driveSyncedAt: Long? = null,
    val mangaKey: String? = null,
    val mangaTitle: String? = null,
    val chapterNumber: Double? = null,
    val pageIndex: Int? = null,
    val pageCount: Int? = null,
    val updatedAt: String? = null,
)

@Inject
@SingleIn(AppScope::class)
class MeowmiSupabaseRealtimeClient(
    private val networkHelper: NetworkHelper,
) {
    private val wsClient: OkHttpClient by lazy {
        networkHelper.client.newBuilder()
            .readTimeout(0L, TimeUnit.MILLISECONDS)
            .pingInterval(HEARTBEAT_INTERVAL_MS, TimeUnit.MILLISECONDS)
            .build()
    }

    private val lock = Any()
    private val generation = AtomicLong(0L)
    private val refCounter = AtomicInteger(1)

    private var connectionJob: Job? = null
    private var activeSocket: WebSocket? = null

    private val _isConnected = MutableStateFlow(false)
    val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

    fun start(
        scope: CoroutineScope,
        localDeviceId: String,
        accessTokenProvider: suspend () -> String?,
        onRemotePulse: (RemoteSyncPulse) -> Unit,
    ) {
        if (!MeowmiSupabaseConfig.isConfigured || localDeviceId.isBlank()) {
            stop()
            return
        }

        val myGen = synchronized(lock) {
            stopLocked()
            val nextGen = generation.incrementAndGet()
            connectionJob = scope.launch(Dispatchers.IO) {
                runConnectionLoop(
                    scope = this,
                    myGen = nextGen,
                    localDeviceId = localDeviceId,
                    accessTokenProvider = accessTokenProvider,
                    onRemotePulse = onRemotePulse,
                )
            }
            nextGen
        }
        logcat(LogPriority.DEBUG) { "MeowmiSupabaseRealtimeClient started gen=$myGen" }
    }

    fun stop() {
        synchronized(lock) {
            stopLocked()
        }
    }

    private fun stopLocked() {
        generation.incrementAndGet()
        connectionJob?.cancel()
        connectionJob = null
        activeSocket?.close(WS_CLOSE_NORMAL, "closing")
        activeSocket = null
        _isConnected.value = false
    }

    private suspend fun runConnectionLoop(
        scope: CoroutineScope,
        myGen: Long,
        localDeviceId: String,
        accessTokenProvider: suspend () -> String?,
        onRemotePulse: (RemoteSyncPulse) -> Unit,
    ) {
        val backoffMs = AtomicLong(INITIAL_BACKOFF_MS)
        while (generation.get() == myGen) {
            val wsUrl = MeowmiSupabaseConfig.realtimeWebSocketUrl()
            if (wsUrl == null) {
                _isConnected.value = false
                return
            }

            val accessToken = try {
                accessTokenProvider()?.takeIf { it.isNotBlank() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logcat(LogPriority.WARN, e) { "MeowmiSupabaseRealtimeClient token lookup failed" }
                null
            }

            if (accessToken == null) {
                _isConnected.value = false
                val waitMs = backoffMs.get()
                delay(waitMs)
                backoffMs.set((waitMs * 2L).coerceAtMost(MAX_BACKOFF_MS))
                continue
            }

            val closedSignal = CompletableDeferred<Boolean>()
            val joinRef = refCounter.getAndIncrement().toString()
            var socket: WebSocket? = null
            var heartbeatJob: Job? = null

            try {
                val request = Request.Builder().url(wsUrl).build()
                socket = wsClient.newWebSocket(
                    request,
                    object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            if (generation.get() != myGen) {
                                webSocket.close(WS_CLOSE_NORMAL, "stale")
                                return
                            }
                            backoffMs.set(INITIAL_BACKOFF_MS)
                            webSocket.send(buildJoinMessage(accessToken = accessToken, ref = joinRef))
                            heartbeatJob?.cancel()
                            heartbeatJob = scope.launch(Dispatchers.IO) {
                                while (isActive && generation.get() == myGen) {
                                    delay(HEARTBEAT_INTERVAL_MS)
                                    val ref = refCounter.getAndIncrement().toString()
                                    if (!webSocket.send(buildHeartbeatMessage(ref))) {
                                        break
                                    }
                                }
                            }
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            if (generation.get() != myGen) return
                            if (isJoinAck(text, joinRef)) {
                                _isConnected.value = true
                                return
                            }
                            val pulse = parseRealtimePulseRecord(text) ?: return
                            if (pulse.deviceId != localDeviceId) {
                                onRemotePulse(pulse)
                            }
                        }

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(code, reason)
                        }

                        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                            if (generation.get() == myGen) {
                                _isConnected.value = false
                            }
                            closedSignal.complete(true)
                        }

                        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                            if (generation.get() == myGen) {
                                _isConnected.value = false
                                logcat(LogPriority.WARN, t) {
                                    "MeowmiSupabaseRealtimeClient socket failure (HTTP ${response?.code})"
                                }
                            }
                            closedSignal.complete(false)
                        }
                    },
                )
                synchronized(lock) {
                    if (generation.get() == myGen) {
                        activeSocket = socket
                    } else {
                        socket.close(WS_CLOSE_NORMAL, "stale")
                        return
                    }
                }
                closedSignal.await()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logcat(LogPriority.WARN, e) { "MeowmiSupabaseRealtimeClient connection error" }
            } finally {
                heartbeatJob?.cancel()
                socket?.close(WS_CLOSE_NORMAL, "closing")
                synchronized(lock) {
                    if (activeSocket === socket) {
                        activeSocket = null
                    }
                }
                if (generation.get() == myGen) {
                    _isConnected.value = false
                }
            }

            if (generation.get() != myGen) break
            val waitMs = backoffMs.get()
            delay(waitMs)
            backoffMs.set((waitMs * 2L).coerceAtMost(MAX_BACKOFF_MS))
        }
    }

    companion object {
        const val REALTIME_TOPIC = "realtime:public:meowmi_sync_pulses"
        const val HEARTBEAT_INTERVAL_MS = 30_000L
        const val INITIAL_BACKOFF_MS = 2_000L
        const val MAX_BACKOFF_MS = 60_000L

        private const val WS_CLOSE_NORMAL = 1000
        private val lenientJson = Json { ignoreUnknownKeys = true }

        internal fun buildJoinMessage(accessToken: String, ref: String): String {
            return buildJsonObject {
                put("topic", REALTIME_TOPIC)
                put("event", "phx_join")
                put(
                    "payload",
                    buildJsonObject {
                        put(
                            "config",
                            buildJsonObject {
                                put(
                                    "postgres_changes",
                                    buildJsonArray {
                                        add(
                                            buildJsonObject {
                                                put("event", "*")
                                                put("schema", "public")
                                                put("table", "meowmi_sync_pulses")
                                            },
                                        )
                                    },
                                )
                            },
                        )
                        put("access_token", accessToken)
                    },
                )
                put("ref", ref)
            }.toString()
        }

        internal fun buildHeartbeatMessage(ref: String): String {
            return buildJsonObject {
                put("topic", "phoenix")
                put("event", "heartbeat")
                put("payload", buildJsonObject {})
                put("ref", ref)
            }.toString()
        }

        internal fun isJoinAck(rawJson: String, joinRef: String): Boolean {
            return try {
                val root = lenientJson.parseToJsonElement(rawJson) as? JsonObject ?: return false
                if (root.string("event") != "phx_reply") return false
                if (root.string("ref") != joinRef) return false
                val payload = root["payload"] as? JsonObject ?: return false
                payload.string("status") == "ok"
            } catch (_: Exception) {
                false
            }
        }

        internal fun parseRealtimePulseRecord(rawJson: String): RemoteSyncPulse? {
            return try {
                val root = lenientJson.parseToJsonElement(rawJson) as? JsonObject ?: return null
                val event = root.string("event") ?: return null
                if (event != "postgres_changes") return null
                val payload = root["payload"] as? JsonObject ?: return null
                val data = payload["data"] as? JsonObject ?: payload
                val changeType = data.string("type")?.uppercase()
                if (changeType != null && changeType != "INSERT" && changeType != "UPDATE") {
                    return null
                }
                val record = data["record"] as? JsonObject ?: return null
                val deviceId = record.string("device_id")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
                RemoteSyncPulse(
                    userId = record.string("user_id")?.trim()?.takeIf { it.isNotEmpty() },
                    deviceId = deviceId,
                    platform = record.string("platform")?.trim()?.takeIf { it.isNotEmpty() },
                    eventKind = record.string("event_kind")?.trim()?.takeIf { it.isNotEmpty() },
                    driveSyncedAt = record.long("drive_synced_at"),
                    mangaKey = record.string("manga_key")?.trim()?.takeIf { it.isNotEmpty() },
                    mangaTitle = record.string("manga_title")?.trim()?.takeIf { it.isNotEmpty() },
                    chapterNumber = record.double("chapter_number"),
                    pageIndex = record.int("page_index"),
                    pageCount = record.int("page_count"),
                    updatedAt = record.string("updated_at")?.trim()?.takeIf { it.isNotEmpty() },
                )
            } catch (_: Exception) {
                null
            }
        }

        private fun JsonObject.string(key: String): String? =
            (this[key] as? JsonPrimitive)?.contentOrNull

        private fun JsonObject.int(key: String): Int? =
            (this[key] as? JsonPrimitive)?.intOrNull

        private fun JsonObject.long(key: String): Long? =
            (this[key] as? JsonPrimitive)?.longOrNull

        private fun JsonObject.double(key: String): Double? =
            (this[key] as? JsonPrimitive)?.doubleOrNull
    }
}
