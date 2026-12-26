package app.tachimeowmi.data

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import tachiyomi.domain.source.service.SourceManager
import java.util.concurrent.atomic.AtomicInteger

@Inject
@SingleIn(AppScope::class)
class MeowmiSourceHealthTracker(
    private val database: MeowmiMetaDatabase,
) {
    private val lock = Any()

    private val _healthFlow = MutableStateFlow(database.getAllSourceHealth())
    val healthFlow: StateFlow<Map<Long, SourceHealthRecord>> = _healthFlow.asStateFlow()

    fun getHealth(sourceId: Long): SourceHealthRecord? = _healthFlow.value[sourceId]

    fun recordSuccess(sourceId: Long, speedKbps: Int = 0) {
        synchronized(lock) {
            val now = System.currentTimeMillis()
            val prev = _healthFlow.value[sourceId]
            val updatedSpeed = computeRollingSpeed(prev?.avgSpeedKbps ?: 0, speedKbps)
            val record = SourceHealthRecord(
                sourceId = sourceId,
                status = SourceHealthStatus.HEALTHY,
                consecutiveFailures = 0,
                lastError = null,
                avgSpeedKbps = updatedSpeed,
                lastCheckedAt = now,
                lastSuccessAt = now,
            )
            persistAndEmit(record)
        }
    }

    fun recordFailure(sourceId: Long, error: Throwable) {
        synchronized(lock) {
            val now = System.currentTimeMillis()
            val prev = _healthFlow.value[sourceId]
            val previousFailures = prev?.consecutiveFailures ?: 0
            val newStatus = classifyFailure(error, previousFailures)
            val record = SourceHealthRecord(
                sourceId = sourceId,
                status = newStatus,
                consecutiveFailures = previousFailures + 1,
                lastError = error.message?.take(240) ?: error::class.simpleName,
                avgSpeedKbps = prev?.avgSpeedKbps ?: 0,
                lastCheckedAt = now,
                lastSuccessAt = prev?.lastSuccessAt ?: 0L,
            )
            persistAndEmit(record)
        }
    }

    fun recordSlowDownload(sourceId: Long, speedKbps: Int) {
        synchronized(lock) {
            val now = System.currentTimeMillis()
            val prev = _healthFlow.value[sourceId]
            val updatedSpeed = computeRollingSpeed(prev?.avgSpeedKbps ?: 0, speedKbps)
            val status = when {
                speedKbps in 1..SLOW_SPEED_THRESHOLD_MAX_KBPS -> SourceHealthStatus.THROTTLED
                prev == null -> SourceHealthStatus.HEALTHY
                prev.status == SourceHealthStatus.THROTTLED && prev.consecutiveFailures == 0 -> {
                    SourceHealthStatus.HEALTHY
                }
                else -> prev.status
            }
            val record = SourceHealthRecord(
                sourceId = sourceId,
                status = status,
                consecutiveFailures = prev?.consecutiveFailures ?: 0,
                lastError = if (status == SourceHealthStatus.THROTTLED &&
                    speedKbps in 1..SLOW_SPEED_THRESHOLD_MAX_KBPS
                ) {
                    "Slow download ($speedKbps KB/s)"
                } else {
                    prev?.lastError
                },
                avgSpeedKbps = updatedSpeed,
                lastCheckedAt = now,
                lastSuccessAt = prev?.lastSuccessAt ?: now,
            )
            persistAndEmit(record)
        }
    }

    suspend fun probeInstalledSources(
        sourceManager: SourceManager,
        onProgress: (Int, Int) -> Unit = { _, _ -> },
    ): Map<Long, SourceHealthRecord> = withContext(Dispatchers.IO) {
        val onlineSources = sourceManager.getOnlineSources()
        val total = onlineSources.size
        if (total == 0) {
            onProgress(0, 0)
            return@withContext _healthFlow.value
        }

        val semaphore = Semaphore(PROBE_MAX_CONCURRENCY)
        val completed = AtomicInteger(0)

        coroutineScope {
            onlineSources.map { source ->
                async {
                    semaphore.withPermit {
                        try {
                            withTimeout(PROBE_TIMEOUT_MS) {
                                source.getPopularManga(1)
                            }
                            recordSuccess(source.id)
                        } catch (e: TimeoutCancellationException) {
                            recordFailure(source.id, e)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            recordFailure(source.id, e)
                        } finally {
                            onProgress(completed.incrementAndGet(), total)
                            delay(PROBE_PACING_DELAY_MS)
                        }
                    }
                }
            }.awaitAll()
        }

        _healthFlow.value
    }

    private fun persistAndEmit(record: SourceHealthRecord) {
        database.upsertSourceHealth(record)
        val updated = LinkedHashMap(_healthFlow.value)
        updated[record.sourceId] = record
        _healthFlow.value = updated
    }

    private fun computeRollingSpeed(previousAvg: Int, sampleKbps: Int): Int {
        if (sampleKbps <= 0) return previousAvg
        return if (previousAvg > 0) (previousAvg * 2 + sampleKbps) / 3 else sampleKbps
    }

    companion object {
        const val SLOW_SPEED_THRESHOLD_MAX_KBPS = 49
        private const val PROBE_MAX_CONCURRENCY = 2
        private const val PROBE_PACING_DELAY_MS = 400L
        private const val PROBE_TIMEOUT_MS = 12_000L

        /**
         * Pure failure classification helper.
         *
         * - Cloudflare challenges (`Cloudflare`, `cf_`, `HTTP error 403`, `503` challenge) -> [SourceHealthStatus.CLOUDFLARE]
         * - Rate limits (`429`, `Too Many Requests`, `rate limit`) -> [SourceHealthStatus.THROTTLED]
         * - Hard network/HTTP/parse failures -> [SourceHealthStatus.DEAD] once consecutive failures reach 2+,
         *   otherwise [SourceHealthStatus.THROTTLED] on the first transient strike.
         */
        fun classifyFailure(error: Throwable, previousFailures: Int): SourceHealthStatus {
            val chain = generateSequence(error) { it.cause }.toList()
            val combinedText = chain.joinToString(" ") { t ->
                "${t::class.simpleName.orEmpty()} ${t.message.orEmpty()}"
            }.lowercase()

            val isCloudflare = combinedText.contains("cloudflare") ||
                combinedText.contains("cf_") ||
                combinedText.contains("cf-chl") ||
                combinedText.contains("just a moment") ||
                combinedText.contains("http error 403") ||
                combinedText.contains("403 forbidden") ||
                (
                    combinedText.contains(
                        "403",
                    ) && (combinedText.contains("http") || combinedText.contains("challenge"))
                    ) ||
                (
                    combinedText.contains("503") &&
                        (
                            combinedText.contains("challenge") ||
                                combinedText.contains("ddos") ||
                                combinedText.contains("bypass") ||
                                combinedText.contains("service temporarily unavailable")
                            )
                    )
            if (isCloudflare) {
                return SourceHealthStatus.CLOUDFLARE
            }

            val isThrottled = combinedText.contains("429") ||
                combinedText.contains("too many requests") ||
                combinedText.contains("rate limit") ||
                combinedText.contains("ratelimit") ||
                combinedText.contains("throttl")
            if (isThrottled) {
                return SourceHealthStatus.THROTTLED
            }

            // Network, HTTP 404/410/5xx, timeout, and parse failures escalate to DEAD on strike 2+.
            val consecutiveFailures = previousFailures + 1
            return if (consecutiveFailures >= 2) {
                SourceHealthStatus.DEAD
            } else {
                SourceHealthStatus.THROTTLED
            }
        }
    }
}
