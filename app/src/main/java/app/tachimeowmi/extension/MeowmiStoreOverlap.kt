package app.tachimeowmi.extension

import eu.kanade.tachiyomi.extension.model.Extension
import mihon.domain.extension.model.ContentWarning
import mihon.domain.extension.model.ExtensionStore

sealed interface StoreOfferDecision {
    data object Installed : StoreOfferDecision

    data class Single(
        val offer: Extension.Available,
    ) : StoreOfferDecision

    data class Preferred(
        val offer: Extension.Available,
        val allOffers: List<Extension.Available>,
        val newerAlternative: Extension.Available?,
    ) : StoreOfferDecision

    data class NeedsChoice(
        val offers: List<Extension.Available>,
    ) : StoreOfferDecision
}

data class StoreOverlapInfo(
    val otherStoreName: String,
    val sharedPackageCount: Int,
)

data class AvailableRowMeta(
    val basePkgName: String,
    val preferredOffer: Extension.Available,
    val allOffers: List<Extension.Available>,
    val strictestWarning: ContentWarning,
    val newerAlternative: Extension.Available?,
) {
    val storeCount: Int
        get() = allOffers.size
}

data class AvailableExtensionEntry(
    val displayExtension: Extension.Available,
    val meta: AvailableRowMeta,
)

data class ImportWizardStoreChoice(
    val pkgName: String,
    val displayName: String,
    val lang: String,
    val offers: List<Extension.Available>,
)

data class ImportWizardPartition(
    val readyToInstall: List<Extension.Available>,
    val needsStoreChoice: List<ImportWizardStoreChoice>,
    val unmatchedStubCount: Int,
)

data class SwitchStoreTarget(
    val offer: Extension.Available,
    val missingInUseSourceIds: Set<Long>,
    val affectedLibraryMangaCount: Int,
    val missingTotalSourceCount: Int,
)

object MeowmiStoreOverlap {

    private const val NO_SIGNING_KEY = "no_signing_key"

    private val offerBuildComparator: Comparator<Extension.Available> =
        compareBy<Extension.Available> { it.versionCode }.thenBy { it.libVersion }

    private val overlapComparator: Comparator<StoreOverlapInfo> =
        compareByDescending<StoreOverlapInfo> { it.sharedPackageCount }
            .thenBy(String.CASE_INSENSITIVE_ORDER) { it.otherStoreName }

    fun offersByPackage(available: Collection<Extension.Available>): Map<String, List<Extension.Available>> {
        return available
            .groupBy { it.pkgName }
            .mapValues { (_, pkgOffers) -> dedupeOffersBySigningKey(pkgOffers) }
    }

    fun strictestWarning(offers: Collection<Extension.Available>): ContentWarning {
        return offers.maxByOrNull { contentWarningRank(it.contentWarning) }?.contentWarning
            ?: ContentWarning.SAFE
    }

    fun resolvePriorityOrder(
        stores: List<ExtensionStore>,
        savedPriority: List<String>,
    ): List<String> {
        val storeKeys = stores
            .map { normalizeKey(it.signingKey) }
            .filter { it.isNotEmpty() }
            .distinct()
        val storeKeySet = storeKeys.toSet()

        val savedPresent = savedPriority
            .map(::normalizeKey)
            .filter { it.isNotEmpty() && it in storeKeySet }
            .distinct()
        val savedPresentSet = savedPresent.toSet()

        val remaining = storeKeys.filter { it !in savedPresentSet }
        return savedPresent + remaining
    }

    fun sortStoresByPriority(
        stores: List<ExtensionStore>,
        savedPriority: List<String>,
    ): List<ExtensionStore> {
        val rankByKey = buildPriorityRankMap(resolvePriorityOrder(stores, savedPriority))
        return stores.sortedBy { store ->
            rankByKey[normalizeKey(store.signingKey)] ?: Int.MAX_VALUE
        }
    }

    fun appendStoreToPriority(
        stores: List<ExtensionStore>,
        savedPriority: List<String>,
        newSigningKey: String,
    ): List<String> {
        val resolved = resolvePriorityOrder(stores, savedPriority)
        val normalizedNew = normalizeKey(newSigningKey)
        if (normalizedNew.isEmpty() || normalizedNew in resolved) {
            return resolved
        }
        return resolved + normalizedNew
    }

    fun prunePriority(
        remainingStores: List<ExtensionStore>,
        savedPriority: List<String>,
    ): List<String> {
        val remainingKeys = remainingStores
            .map { normalizeKey(it.signingKey) }
            .filter { it.isNotEmpty() }
            .toSet()
        return savedPriority
            .map(::normalizeKey)
            .filter { it.isNotEmpty() && it in remainingKeys }
            .distinct()
    }

    fun moveStoreKey(
        orderedKeys: List<String>,
        signingKey: String,
        direction: Int,
    ): List<String>? {
        val normalizedOrder = orderedKeys
            .map(::normalizeKey)
            .filter { it.isNotEmpty() }
            .distinct()
        val targetKey = normalizeKey(signingKey)
        val idx = normalizedOrder.indexOf(targetKey)
        val target = idx + direction
        if (idx < 0 || target !in normalizedOrder.indices) {
            return null
        }
        val mutable = normalizedOrder.toMutableList()
        val moved = mutable[idx]
        mutable[idx] = mutable[target]
        mutable[target] = moved
        return mutable
    }

    fun sortOffersByPriority(
        offers: List<Extension.Available>,
        priorityOrder: List<String>,
    ): List<Extension.Available> {
        val rankByKey = buildPriorityRankMap(priorityOrder)
        return offers.sortedWith(
            compareBy<Extension.Available> { offer ->
                rankByKey[normalizeKey(offer.store.signingKey)] ?: Int.MAX_VALUE
            }.thenBy { offer ->
                normalizeKey(offer.store.signingKey)
            },
        )
    }

    fun findNewerAlternative(
        preferred: Extension.Available,
        orderedOffers: List<Extension.Available>,
    ): Extension.Available? {
        val preferredKey = normalizeKey(preferred.store.signingKey)
        var best: Extension.Available? = null
        for (offer in orderedOffers) {
            if (normalizeKey(offer.store.signingKey) == preferredKey) continue
            if (offer.versionCode <= preferred.versionCode) continue
            if (best == null || offer.versionCode > best.versionCode) {
                best = offer
            }
        }
        return best
    }

    fun decide(
        offers: List<Extension.Available>,
        installedPkgNames: Set<String>,
        priorityOrder: List<String>,
        requireExplicitPriority: Boolean = false,
        priorityCustomized: Boolean = true,
    ): StoreOfferDecision {
        if (offers.isEmpty() || offers.any { it.pkgName in installedPkgNames }) {
            return StoreOfferDecision.Installed
        }
        val deduped = dedupeOffersBySigningKey(offers)
        if (deduped.size == 1) {
            return StoreOfferDecision.Single(deduped.first())
        }
        val ordered = sortOffersByPriority(deduped, priorityOrder)
        if (requireExplicitPriority && !priorityCustomized) {
            return StoreOfferDecision.NeedsChoice(ordered)
        }
        val preferred = ordered.first()
        return StoreOfferDecision.Preferred(
            offer = preferred,
            allOffers = ordered,
            newerAlternative = findNewerAlternative(preferred, ordered),
        )
    }

    fun buildAvailableEntries(
        available: Collection<Extension.Available>,
        installedPkgNames: Set<String>,
        enabledLanguages: Set<String>,
        enabledContentWarnings: Set<ContentWarning>,
        priorityOrder: List<String>,
    ): List<AvailableExtensionEntry> {
        val rankByKey = buildPriorityRankMap(priorityOrder)
        val entries = mutableListOf<AvailableExtensionEntry>()

        for ((pkgName, pkgOffers) in offersByPackage(available)) {
            if (pkgName in installedPkgNames) continue

            val strictest = strictestWarning(pkgOffers)
            if (strictest !in enabledContentWarnings) continue

            val orderedOffers = sortOffersByPriority(pkgOffers, priorityOrder)
            val enabledLangsInOffers = orderedOffers
                .flatMap { it.sources }
                .map { it.lang }
                .distinct()
                .filter { it in enabledLanguages }

            for (lang in enabledLangsInOffers) {
                val winnerForLang = orderedOffers.firstOrNull { offer ->
                    offer.sources.any { it.lang == lang }
                } ?: continue
                val newerForLang = findNewerAlternative(winnerForLang, orderedOffers)
                val meta = AvailableRowMeta(
                    basePkgName = pkgName,
                    preferredOffer = winnerForLang,
                    allOffers = orderedOffers,
                    strictestWarning = strictest,
                    newerAlternative = newerForLang,
                )
                for (source in winnerForLang.sources.filter { it.lang == lang }) {
                    val displayExtension = winnerForLang.copy(
                        name = source.name,
                        lang = source.lang,
                        pkgName = "$pkgName-${source.id}",
                        contentWarning = strictest,
                        sources = listOf(source),
                    )
                    entries.add(
                        AvailableExtensionEntry(
                            displayExtension = displayExtension,
                            meta = meta,
                        ),
                    )
                }
            }
        }

        return entries.sortedWith(
            compareBy<AvailableExtensionEntry, String>(String.CASE_INSENSITIVE_ORDER) {
                it.displayExtension.name
            }.thenBy { entry ->
                rankByKey[normalizeKey(entry.displayExtension.store.signingKey)] ?: Int.MAX_VALUE
            }.thenBy { entry ->
                normalizeKey(entry.displayExtension.store.signingKey)
            },
        )
    }

    fun computeStoreOverlaps(
        stores: List<ExtensionStore>,
        available: Collection<Extension.Available>,
    ): Map<String, List<StoreOverlapInfo>> {
        val storeNameByKey = LinkedHashMap<String, String>()
        for (store in stores) {
            val key = normalizeKey(store.signingKey)
            if (key.isEmpty()) continue
            storeNameByKey.putIfAbsent(key, store.name)
        }

        val packagesByKey = HashMap<String, MutableSet<String>>()
        for (ext in available) {
            val key = normalizeKey(ext.store.signingKey)
            if (key.isEmpty()) continue
            packagesByKey.getOrPut(key) { HashSet() }.add(ext.pkgName)
        }

        val result = LinkedHashMap<String, List<StoreOverlapInfo>>()
        for (k1 in storeNameByKey.keys) {
            val pkgs1 = packagesByKey[k1].orEmpty()
            if (pkgs1.isEmpty()) {
                result[k1] = emptyList()
                continue
            }
            val overlaps = storeNameByKey.entries.mapNotNull { (k2, otherName) ->
                if (k2 == k1) return@mapNotNull null
                val pkgs2 = packagesByKey[k2].orEmpty()
                val shared = pkgs1.count { it in pkgs2 }
                if (shared > 0) {
                    StoreOverlapInfo(
                        otherStoreName = otherName,
                        sharedPackageCount = shared,
                    )
                } else {
                    null
                }
            }.sortedWith(overlapComparator)
            result[k1] = overlaps
        }
        return result
    }

    fun findSamePublisherStore(
        existingStores: List<ExtensionStore>,
        candidateSigningKey: String,
    ): ExtensionStore? {
        val targetKey = normalizeKey(candidateSigningKey)
        if (targetKey.isEmpty() || targetKey == NO_SIGNING_KEY) {
            return null
        }
        return existingStores.firstOrNull { normalizeKey(it.signingKey) == targetKey }
    }

    fun countInstalledOrphanedOnRemoval(
        storeToRemove: ExtensionStore,
        allStores: List<ExtensionStore>,
        installed: Collection<Extension.Installed>,
    ): Int {
        val targetKey = normalizeKey(storeToRemove.signingKey)
        if (targetKey.isEmpty() || targetKey == NO_SIGNING_KEY) {
            return 0
        }
        val hasRemainingSameKeyStore = allStores.any { other ->
            other.indexUrl != storeToRemove.indexUrl && normalizeKey(other.signingKey) == targetKey
        }
        if (hasRemainingSameKeyStore) {
            return 0
        }
        return installed
            .asSequence()
            .filter { ext -> ext.signatures.any { sig -> normalizeKey(sig) == targetKey } }
            .map { it.pkgName }
            .distinct()
            .count()
    }

    fun formatLibVersion(libVersion: Double): String {
        return if (libVersion % 1.0 == 0.0) {
            "${libVersion.toInt()}.0"
        } else {
            libVersion.toString()
        }
    }

    fun partitionImportWizardOffers(
        stubIds: Set<Long>,
        available: Collection<Extension.Available>,
        installedPkgNames: Set<String>,
        priorityOrder: List<String>,
        priorityCustomized: Boolean,
    ): ImportWizardPartition {
        if (stubIds.isEmpty()) {
            return ImportWizardPartition(
                readyToInstall = emptyList(),
                needsStoreChoice = emptyList(),
                unmatchedStubCount = 0,
            )
        }

        val readyToInstall = mutableListOf<Extension.Available>()
        val needsStoreChoice = mutableListOf<ImportWizardStoreChoice>()
        val coveredStubIds = HashSet<Long>()

        for ((pkgName, pkgOffers) in offersByPackage(available)) {
            val coveringOffers = pkgOffers.filter { offer ->
                offer.sources.any { it.id in stubIds }
            }
            if (coveringOffers.isEmpty()) continue

            for (offer in coveringOffers) {
                for (source in offer.sources) {
                    if (source.id in stubIds) {
                        coveredStubIds.add(source.id)
                    }
                }
            }

            when (
                val decision = decide(
                    offers = coveringOffers,
                    installedPkgNames = installedPkgNames,
                    priorityOrder = priorityOrder,
                    requireExplicitPriority = true,
                    priorityCustomized = priorityCustomized,
                )
            ) {
                StoreOfferDecision.Installed -> Unit
                is StoreOfferDecision.Single -> readyToInstall.add(decision.offer)
                is StoreOfferDecision.Preferred -> readyToInstall.add(decision.offer)
                is StoreOfferDecision.NeedsChoice -> {
                    val primary = decision.offers.first()
                    needsStoreChoice.add(
                        ImportWizardStoreChoice(
                            pkgName = pkgName,
                            displayName = primary.name,
                            lang = primary.lang,
                            offers = decision.offers,
                        ),
                    )
                }
            }
        }

        val sortedReady = readyToInstall.sortedWith(
            compareBy<Extension.Available, String>(String.CASE_INSENSITIVE_ORDER) { it.name }
                .thenBy { it.pkgName },
        )
        val sortedChoices = needsStoreChoice.sortedWith(
            compareBy<ImportWizardStoreChoice, String>(String.CASE_INSENSITIVE_ORDER) { it.displayName }
                .thenBy { it.pkgName },
        )
        val unmatchedStubCount = stubIds.count { it !in coveredStubIds }

        return ImportWizardPartition(
            readyToInstall = sortedReady,
            needsStoreChoice = sortedChoices,
            unmatchedStubCount = unmatchedStubCount,
        )
    }

    fun findSwitchStoreTargets(
        installed: Extension.Loaded,
        available: Collection<Extension.Available>,
        libraryCountBySourceId: Map<Long, Int>,
        priorityOrder: List<String>,
    ): List<SwitchStoreTarget> {
        val installedKeys = installed.signatures.mapTo(HashSet()) { normalizeKey(it) }
        val pkgOffers = offersByPackage(available)[installed.pkgName].orEmpty()
        val otherPublisherOffers = pkgOffers.filter { offer ->
            val key = normalizeKey(offer.store.signingKey)
            key.isNotEmpty() && key != NO_SIGNING_KEY && key !in installedKeys
        }
        val ordered = sortOffersByPriority(otherPublisherOffers, priorityOrder)
        val currentSourceIds = installed.sources.mapTo(HashSet()) { it.id }

        return ordered.map { offer ->
            val targetSourceIds = offer.sources.mapTo(HashSet()) { it.id }
            val missingSourceIds = currentSourceIds - targetSourceIds
            val missingInUseSourceIds = missingSourceIds.filterTo(HashSet()) { id ->
                (libraryCountBySourceId[id] ?: 0) > 0
            }
            val affectedLibraryMangaCount = missingInUseSourceIds.sumOf { id ->
                libraryCountBySourceId[id] ?: 0
            }
            SwitchStoreTarget(
                offer = offer,
                missingInUseSourceIds = missingInUseSourceIds,
                affectedLibraryMangaCount = affectedLibraryMangaCount,
                missingTotalSourceCount = missingSourceIds.size,
            )
        }
    }

    private fun dedupeOffersBySigningKey(offers: List<Extension.Available>): List<Extension.Available> {
        return offers
            .groupBy { normalizeKey(it.store.signingKey) }
            .values
            .map { sameKeyOffers -> sameKeyOffers.maxWith(offerBuildComparator) }
    }

    private fun buildPriorityRankMap(priorityOrder: List<String>): Map<String, Int> {
        return priorityOrder
            .map(::normalizeKey)
            .filter { it.isNotEmpty() }
            .distinct()
            .withIndex()
            .associate { (index, key) -> key to index }
    }

    private fun contentWarningRank(warning: ContentWarning): Int = when (warning) {
        ContentWarning.SAFE -> 0
        ContentWarning.MIXED -> 1
        ContentWarning.NSFW -> 2
    }

    private fun normalizeKey(signingKey: String): String =
        MeowmiKnownStores.normalizeSigningKey(signingKey)
}
