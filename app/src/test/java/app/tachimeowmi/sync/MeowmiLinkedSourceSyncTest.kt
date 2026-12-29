package app.tachimeowmi.sync

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode

/**
 * Linked sources as they travel between devices: which of the merged works a device applies, and the
 * title name that travels with a link. Every source and title name here is invented.
 */
@Execution(ExecutionMode.CONCURRENT)
class MeowmiLinkedSourceSyncTest {

    private val lanternfish = 11L to "/lanternfish/clockwork-orchard"
    private val quillpaper = 12L to "/quillpaper/clockwork-orchard"
    private val saltglass = 14L to "/saltglass/clockwork-orchard"
    private val unrelated = 14L to "/saltglass/paper-lighthouse"

    /** A work led by the first of [sources], the rest being its backups in priority order. */
    private fun work(
        updatedAt: Long,
        vararg sources: Pair<Long, String>,
        titled: Boolean = false,
    ) = SyncUnifiedWorkV1(
        primarySource = sources.first().first,
        primaryUrl = sources.first().second,
        updatedAt = updatedAt,
        sources = sources.mapIndexed { index, (source, url) ->
            SyncWorkSourceV1(
                source = source,
                url = url,
                priority = index,
                title = "Clockwork Orchard".takeIf { titled },
            )
        },
    )

    private fun List<SyncWorkSourceV1>.keys() = map { it.source to it.url }

    private fun MeowmiSyncedWorks.Plan.shape() = works.map { planned ->
        (planned.work.primarySource to planned.work.primaryUrl) to planned.backups.keys()
    }

    @Test
    fun `a work is applied with its backups in order and without the source that leads it`() {
        val plan = MeowmiSyncedWorks.plan(listOf(work(5_000L, lanternfish, quillpaper, saltglass)))

        plan.shape() shouldContainExactly listOf(lanternfish to listOf(quillpaper, saltglass))
        plan.linkedKeys shouldContainExactlyInAnyOrder setOf(lanternfish, quillpaper, saltglass)
    }

    @Test
    fun `a source that used to lead a title still counts as linked after it was moved down`() {
        // Promoting Quillpaper on another device leaves an "ended" marker for Lanternfish, the old
        // lead. Lanternfish is still part of the title, so that marker must not take the title apart.
        val plan = MeowmiSyncedWorks.plan(listOf(work(7_000L, quillpaper, lanternfish)))

        (lanternfish in plan.linkedKeys) shouldBe true
        // Control: a source no work lists is not linked, so a marker for it is acted on.
        (saltglass in plan.linkedKeys) shouldBe false
    }

    @Test
    fun `of two works that claim each other only the one changed last is applied`() {
        val older = work(5_000L, lanternfish, quillpaper)
        val newer = work(7_000L, quillpaper, lanternfish)
        val expected = listOf(quillpaper to listOf(lanternfish))

        MeowmiSyncedWorks.plan(listOf(older, newer)).shape() shouldContainExactly expected
        MeowmiSyncedWorks.plan(listOf(newer, older)).shape() shouldContainExactly expected
    }

    @Test
    fun `a backup two works both list stays with the one changed last`() {
        val older = work(5_000L, lanternfish, saltglass)
        val newer = work(7_000L, quillpaper, saltglass)

        val plan = MeowmiSyncedWorks.plan(listOf(older, newer))

        plan.shape() shouldContainExactly listOf(
            quillpaper to listOf(saltglass),
            lanternfish to emptyList(),
        )
    }

    @Test
    fun `works changed at the same moment are settled the same way in any order`() {
        val first = work(5_000L, lanternfish, quillpaper)
        val second = work(5_000L, quillpaper, lanternfish)
        val expected = listOf(lanternfish to listOf(quillpaper))

        MeowmiSyncedWorks.plan(listOf(first, second)).shape() shouldContainExactly expected
        MeowmiSyncedWorks.plan(listOf(second, first)).shape() shouldContainExactly expected
    }

    @Test
    fun `works that share no source are all applied as they are`() {
        val orchard = work(5_000L, lanternfish, quillpaper)
        val lighthouse = work(7_000L, unrelated, 11L to "/lanternfish/paper-lighthouse")

        val plan = MeowmiSyncedWorks.plan(listOf(orchard, lighthouse))

        plan.shape() shouldContainExactlyInAnyOrder listOf(
            lanternfish to listOf(quillpaper),
            unrelated to listOf(11L to "/lanternfish/paper-lighthouse"),
        )
        MeowmiSyncedWorks.plan(emptyList()).works.shouldBeEmpty()
    }

    @Test
    fun `the name of a linked title survives a merge of links changed at the same moment`() {
        val named = SyncEnvelopeV1(unifiedWorks = listOf(work(5_000L, lanternfish, quillpaper, titled = true)))
        val unnamed = SyncEnvelopeV1(unifiedWorks = listOf(work(5_000L, lanternfish, quillpaper, saltglass)))

        val titles = listOf("Clockwork Orchard", "Clockwork Orchard", null)
        MeowmiSyncMerger.merge(named, unnamed).unifiedWorks.single().sources.map { it.title } shouldBe titles
        MeowmiSyncMerger.merge(unnamed, named).unifiedWorks.single().sources.map { it.title } shouldBe titles
    }

    @Test
    fun `newer links win and keep a name only the older side knows`() {
        val olderNamed = SyncEnvelopeV1(unifiedWorks = listOf(work(5_000L, lanternfish, quillpaper, titled = true)))
        val newerUnnamed = SyncEnvelopeV1(unifiedWorks = listOf(work(7_000L, lanternfish, saltglass, quillpaper)))

        for (merged in listOf(
            MeowmiSyncMerger.merge(olderNamed, newerUnnamed),
            MeowmiSyncMerger.merge(newerUnnamed, olderNamed),
        )) {
            val sources = merged.unifiedWorks.single().sources
            sources.keys() shouldContainExactly listOf(lanternfish, saltglass, quillpaper)
            sources.map { it.title } shouldBe listOf("Clockwork Orchard", null, "Clockwork Orchard")
            merged.unifiedWorks.single().updatedAt shouldBe 7_000L
        }
    }

    @Test
    fun `a sync file from before names travelled with links still reads and a nameless link writes none`() {
        val legacyJson = """
            {
              "schemaVersion": 1,
              "unifiedWorks": [
                {
                  "primarySource": 11,
                  "primaryUrl": "/lanternfish/clockwork-orchard",
                  "updatedAt": 5000,
                  "sources": [
                    { "source": 11, "url": "/lanternfish/clockwork-orchard", "priority": 0 },
                    { "source": 12, "url": "/quillpaper/clockwork-orchard", "priority": 1 }
                  ]
                }
              ]
            }
        """.trimIndent()

        val legacy = MeowmiSyncCodec.decodeEnvelopeGzip(legacyJson.toByteArray(Charsets.UTF_8))
        legacy.unifiedWorks.single().sources.map { it.title } shouldBe listOf(null, null)

        val rewritten = MeowmiSyncCodec.gzipDecompress(MeowmiSyncCodec.encodeEnvelopeGzip(legacy))
            .toString(Charsets.UTF_8)
        rewritten shouldNotContain "\"title\""

        val named = SyncEnvelopeV1(unifiedWorks = listOf(work(5_000L, lanternfish, quillpaper, titled = true)))
        val encoded = MeowmiSyncCodec.encodeEnvelopeGzip(named)
        MeowmiSyncCodec.gzipDecompress(encoded).toString(Charsets.UTF_8) shouldContain
            "\"title\":\"Clockwork Orchard\""
        MeowmiSyncCodec.decodeEnvelopeGzip(encoded) shouldBe named
    }
}
