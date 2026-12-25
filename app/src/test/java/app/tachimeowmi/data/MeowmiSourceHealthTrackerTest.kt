package app.tachimeowmi.data

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

@Execution(ExecutionMode.CONCURRENT)
class MeowmiSourceHealthTrackerTest {

    @Test
    fun `classifyFailure detects Cloudflare challenge errors`() {
        MeowmiSourceHealthTracker.classifyFailure(
            RuntimeException("Failed to bypass Cloudflare"),
            previousFailures = 0,
        ) shouldBe SourceHealthStatus.CLOUDFLARE

        MeowmiSourceHealthTracker.classifyFailure(
            RuntimeException("Missing cf_clearance cookie"),
            previousFailures = 0,
        ) shouldBe SourceHealthStatus.CLOUDFLARE

        MeowmiSourceHealthTracker.classifyFailure(
            RuntimeException("HTTP error 403"),
            previousFailures = 0,
        ) shouldBe SourceHealthStatus.CLOUDFLARE

        MeowmiSourceHealthTracker.classifyFailure(
            RuntimeException("HTTP error 503 challenge required"),
            previousFailures = 0,
        ) shouldBe SourceHealthStatus.CLOUDFLARE
    }

    @Test
    fun `classifyFailure detects HTTP 429 and rate limit throttling`() {
        MeowmiSourceHealthTracker.classifyFailure(
            RuntimeException("HTTP error 429"),
            previousFailures = 3,
        ) shouldBe SourceHealthStatus.THROTTLED

        MeowmiSourceHealthTracker.classifyFailure(
            RuntimeException("Too Many Requests from client"),
            previousFailures = 2,
        ) shouldBe SourceHealthStatus.THROTTLED

        MeowmiSourceHealthTracker.classifyFailure(
            RuntimeException("API rate limit exceeded"),
            previousFailures = 1,
        ) shouldBe SourceHealthStatus.THROTTLED
    }

    @Test
    fun `hard failures degrade to THROTTLED on first strike and DEAD on second consecutive strike`() {
        val hardErrors = listOf(
            UnknownHostException("source.invalid"),
            ConnectException("Connection refused"),
            SocketTimeoutException("Read timed out"),
            RuntimeException("HTTP error 404"),
            RuntimeException("HTTP error 410"),
            RuntimeException("HTTP error 500"),
            IllegalStateException("Unexpected HTML structure"),
        )

        hardErrors.forEach { error ->
            MeowmiSourceHealthTracker.classifyFailure(error, previousFailures = 0) shouldBe
                SourceHealthStatus.THROTTLED
            MeowmiSourceHealthTracker.classifyFailure(error, previousFailures = 1) shouldBe
                SourceHealthStatus.DEAD
        }
    }

    @Test
    fun `tracker records failure escalation to DEAD and recovers to HEALTHY on success`() {
        val tracker = MeowmiSourceHealthTracker(MeowmiMetaDatabase.createInMemory())
        val sourceId = 42L

        tracker.recordFailure(sourceId, UnknownHostException("offline.example"))
        val first = tracker.getHealth(sourceId)!!
        first.status shouldBe SourceHealthStatus.THROTTLED
        first.consecutiveFailures shouldBe 1

        tracker.recordFailure(sourceId, UnknownHostException("offline.example"))
        val second = tracker.getHealth(sourceId)!!
        second.status shouldBe SourceHealthStatus.DEAD
        second.consecutiveFailures shouldBe 2

        tracker.recordSuccess(sourceId, speedKbps = 640)
        val recovered = tracker.getHealth(sourceId)!!
        recovered.status shouldBe SourceHealthStatus.HEALTHY
        recovered.consecutiveFailures shouldBe 0
        recovered.lastError shouldBe null
        recovered.avgSpeedKbps shouldBe 640
    }

    @Test
    fun `recordSlowDownload marks THROTTLED below 50 KBps and updates rolling speed`() {
        val tracker = MeowmiSourceHealthTracker(MeowmiMetaDatabase.createInMemory())
        val sourceId = 99L

        tracker.recordSlowDownload(sourceId, speedKbps = 24)
        val slow = tracker.getHealth(sourceId)!!
        slow.status shouldBe SourceHealthStatus.THROTTLED
        slow.avgSpeedKbps shouldBe 24

        tracker.recordSlowDownload(sourceId, speedKbps = 49)
        val stillSlow = tracker.getHealth(sourceId)!!
        stillSlow.status shouldBe SourceHealthStatus.THROTTLED
        stillSlow.avgSpeedKbps shouldBe 32

        tracker.recordSlowDownload(sourceId, speedKbps = 120)
        val recovered = tracker.getHealth(sourceId)!!
        recovered.status shouldBe SourceHealthStatus.HEALTHY
        recovered.avgSpeedKbps shouldBe 61
    }
}
