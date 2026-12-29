package app.tachimeowmi.sync

/**
 * Decides which linked-source works of a merged sync file this device applies, and in what shape.
 *
 * Two devices can change the same title before they sync, and the merged file may then hold works that
 * contradict each other: a source leading one work while listed as a backup of another, or one backup
 * listed twice. Applying such works one after the other would move a title back and forth on every
 * sync. Here each source goes to the most recently changed work that lists it, so the outcome is the
 * same however often and in whatever order it is applied.
 */
internal object MeowmiSyncedWorks {

    /** A work to apply, with the backups it keeps. The source leading the work is not among them. */
    data class PlannedWork(
        val work: SyncUnifiedWorkV1,
        val backups: List<SyncWorkSourceV1>,
    )

    data class Plan(
        val works: List<PlannedWork>,
        /** Every source, as (source id, url), that a planned work leads or keeps as a backup. */
        val linkedKeys: Set<Pair<Long, String>>,
    )

    private val newestFirst = compareByDescending<SyncUnifiedWorkV1> { it.updatedAt }
        .thenBy { it.primarySource }
        .thenBy { it.primaryUrl }

    private val byPriority = compareBy<SyncWorkSourceV1>({ it.priority }, { it.source }, { it.url })

    fun plan(works: List<SyncUnifiedWorkV1>): Plan {
        val owners = HashSet<Pair<Long, String>>()
        val planned = ArrayList<PlannedWork>(works.size)
        for (work in works.sortedWith(newestFirst)) {
            val primaryKey = work.primarySource to work.primaryUrl
            // A source that a more recently changed work already holds no longer leads a work of its own.
            if (!owners.add(primaryKey)) continue

            val backups = ArrayList<SyncWorkSourceV1>(work.sources.size)
            for (source in work.sources.sortedWith(byPriority)) {
                val key = source.source to source.url
                if (key == primaryKey || !owners.add(key)) continue
                backups.add(source)
            }
            planned.add(PlannedWork(work, backups))
        }
        return Plan(works = planned, linkedKeys = owners)
    }
}
