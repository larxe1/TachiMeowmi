package app.tachimeowmi.extension

import eu.kanade.tachiyomi.extension.model.Extension
import io.kotest.matchers.shouldBe
import mihon.domain.extension.model.ContentWarning
import mihon.domain.extension.model.ExtensionStore
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import java.util.Locale

@Execution(ExecutionMode.CONCURRENT)
class MeowmiStoreOverlapTest {

    private val alphaKey = "aaaa1111aaaa1111aaaa1111aaaa1111aaaa1111aaaa1111aaaa1111aaaa1111"
    private val betaKey = "bbbb2222bbbb2222bbbb2222bbbb2222bbbb2222bbbb2222bbbb2222bbbb2222"
    private val gammaKey = "cccc3333cccc3333cccc3333cccc3333cccc3333cccc3333cccc3333cccc3333"

    private val alphaStore = testStore(
        indexUrl = "https://example.invalid/alpha/index.min.json",
        name = "Alpha Store",
        signingKey = alphaKey,
    )

    private val betaStore = testStore(
        indexUrl = "https://example.invalid/beta/index.min.json",
        name = "Beta Store",
        signingKey = betaKey,
    )

    private val gammaStore = testStore(
        indexUrl = "https://example.invalid/gamma/index.min.json",
        name = "Gamma Store",
        signingKey = gammaKey,
    )

    // Rule 1: Offers grouped by pkgName & signingKey, priority order never sorted by versionCode

    @Test
    fun `offersByPackage groups by pkgName and dedupes signingKey by max versionCode then libVersion`() {
        val alphaUpperStore = testStore(
            indexUrl = "https://example.invalid/alpha-mirror/index.min.json",
            name = "Alpha Mirror",
            signingKey = "  ${alphaKey.uppercase(Locale.ROOT)}  ",
        )
        val alphaOld = availableExt(
            pkgName = "com.example.ext.alpha",
            versionCode = 10L,
            libVersion = 1.5,
            store = alphaStore,
        )
        val alphaNewerLib = availableExt(
            pkgName = "com.example.ext.alpha",
            versionCode = 10L,
            libVersion = 1.6,
            store = alphaUpperStore,
        )
        val alphaNewerVersion = availableExt(
            pkgName = "com.example.ext.alpha",
            versionCode = 11L,
            libVersion = 1.4,
            store = alphaStore,
        )
        val betaOffer = availableExt(
            pkgName = "com.example.ext.alpha",
            versionCode = 5L,
            libVersion = 1.5,
            store = betaStore,
        )
        val otherPkgSameLibTie = availableExt(
            pkgName = "com.example.ext.beta",
            versionCode = 4L,
            libVersion = 1.4,
            store = alphaStore,
        )
        val otherPkgHigherLib = availableExt(
            pkgName = "com.example.ext.beta",
            versionCode = 4L,
            libVersion = 1.5,
            store = alphaUpperStore,
        )

        val grouped = MeowmiStoreOverlap.offersByPackage(
            listOf(
                alphaOld,
                alphaNewerLib,
                alphaNewerVersion,
                betaOffer,
                otherPkgSameLibTie,
                otherPkgHigherLib,
            ),
        )

        grouped["com.example.ext.alpha"] shouldBe listOf(alphaNewerVersion, betaOffer)
        grouped["com.example.ext.beta"] shouldBe listOf(otherPkgHigherLib)
    }

    @Test
    fun `sortOffersByPriority ranks by priorityOrder and never by versionCode`() {
        val alphaLowVersion = availableExt(
            pkgName = "com.example.ext.alpha",
            versionCode = 1L,
            store = alphaStore,
        )
        val betaHighVersion = availableExt(
            pkgName = "com.example.ext.alpha",
            versionCode = 999L,
            store = betaStore,
        )
        val gammaMidVersion = availableExt(
            pkgName = "com.example.ext.alpha",
            versionCode = 500L,
            store = gammaStore,
        )

        val sorted = MeowmiStoreOverlap.sortOffersByPriority(
            offers = listOf(betaHighVersion, gammaMidVersion, alphaLowVersion),
            priorityOrder = listOf("  ${alphaKey.uppercase(Locale.ROOT)} ", gammaKey, alphaKey),
        )

        sorted shouldBe listOf(alphaLowVersion, gammaMidVersion, betaHighVersion)
    }

    @Test
    fun `sortOffersByPriority tie-breaks unlisted stores by normalized signingKey`() {
        val betaOffer = availableExt(pkgName = "com.example.ext.alpha", versionCode = 100L, store = betaStore)
        val gammaOffer = availableExt(pkgName = "com.example.ext.alpha", versionCode = 1L, store = gammaStore)
        val alphaOffer = availableExt(pkgName = "com.example.ext.alpha", versionCode = 50L, store = alphaStore)

        val sorted = MeowmiStoreOverlap.sortOffersByPriority(
            offers = listOf(gammaOffer, betaOffer, alphaOffer),
            priorityOrder = emptyList(),
        )

        sorted shouldBe listOf(alphaOffer, betaOffer, gammaOffer)
    }

    @Test
    fun `findNewerAlternative returns max versionCode from different signingKey with earlier-index tie-break`() {
        val preferred = availableExt(pkgName = "com.example.ext.alpha", versionCode = 10L, store = alphaStore)
        val sameKeyHigher = availableExt(
            pkgName = "com.example.ext.alpha",
            versionCode = 99L,
            store = alphaStore.copy(
                indexUrl = "https://example.invalid/alpha-2/index.min.json",
                signingKey = alphaKey.uppercase(Locale.ROOT),
            ),
        )
        val betaEqual = availableExt(pkgName = "com.example.ext.alpha", versionCode = 10L, store = betaStore)
        val betaNewer = availableExt(pkgName = "com.example.ext.alpha", versionCode = 20L, store = betaStore)
        val gammaSameNewer = availableExt(pkgName = "com.example.ext.alpha", versionCode = 20L, store = gammaStore)
        val gammaNewest = availableExt(pkgName = "com.example.ext.alpha", versionCode = 25L, store = gammaStore)

        MeowmiStoreOverlap.findNewerAlternative(
            preferred = preferred,
            orderedOffers = listOf(preferred, sameKeyHigher, betaEqual),
        ) shouldBe null

        MeowmiStoreOverlap.findNewerAlternative(
            preferred = preferred,
            orderedOffers = listOf(preferred, betaNewer, gammaSameNewer),
        ) shouldBe betaNewer

        MeowmiStoreOverlap.findNewerAlternative(
            preferred = preferred,
            orderedOffers = listOf(preferred, gammaSameNewer, betaNewer),
        ) shouldBe gammaSameNewer

        MeowmiStoreOverlap.findNewerAlternative(
            preferred = preferred,
            orderedOffers = listOf(preferred, betaNewer, gammaNewest),
        ) shouldBe gammaNewest
    }

    // Rule 2: Installed package always wins

    @Test
    fun `decide returns Installed when offers are empty or package is already installed`() {
        val alphaOffer = availableExt(pkgName = "com.example.ext.alpha", versionCode = 10L, store = alphaStore)
        val betaOffer = availableExt(pkgName = "com.example.ext.alpha", versionCode = 20L, store = betaStore)

        MeowmiStoreOverlap.decide(
            offers = emptyList(),
            installedPkgNames = emptySet(),
            priorityOrder = listOf(alphaKey, betaKey),
        ) shouldBe StoreOfferDecision.Installed

        MeowmiStoreOverlap.decide(
            offers = listOf(alphaOffer, betaOffer),
            installedPkgNames = setOf("com.example.ext.alpha"),
            priorityOrder = listOf(alphaKey, betaKey),
            requireExplicitPriority = true,
            priorityCustomized = false,
        ) shouldBe StoreOfferDecision.Installed
    }

    // Rule 3: Same signing key / publisher mirrors

    @Test
    fun `decide collapses same-signingKey mirror offers into Single with highest build`() {
        val mirrorStore = testStore(
            indexUrl = "https://example.invalid/alpha-mirror/index.min.json",
            name = "Alpha Mirror",
            signingKey = "  ${alphaKey.uppercase(Locale.ROOT)}\n",
        )
        val olderOffer = availableExt(
            pkgName = "com.example.ext.alpha",
            versionCode = 12L,
            libVersion = 1.4,
            store = alphaStore,
        )
        val newerOffer = availableExt(
            pkgName = "com.example.ext.alpha",
            versionCode = 12L,
            libVersion = 1.5,
            store = mirrorStore,
        )

        val decision = MeowmiStoreOverlap.decide(
            offers = listOf(olderOffer, newerOffer),
            installedPkgNames = emptySet(),
            priorityOrder = listOf(alphaKey),
            requireExplicitPriority = true,
            priorityCustomized = false,
        )

        decision shouldBe StoreOfferDecision.Single(newerOffer)
    }

    @Test
    fun `findSamePublisherStore matches normalized signingKey and ignores blank or no_signing_key`() {
        val noKeyStore = testStore(
            indexUrl = "https://example.invalid/legacy/index.min.json",
            name = "Legacy Store",
            signingKey = "NO_SIGNING_KEY",
        )
        val blankKeyStore = testStore(
            indexUrl = "https://example.invalid/blank/index.min.json",
            name = "Blank Store",
            signingKey = "   ",
        )
        val existing = listOf(noKeyStore, blankKeyStore, alphaStore, betaStore)

        MeowmiStoreOverlap.findSamePublisherStore(existing, "  ${alphaKey.uppercase(Locale.ROOT)} ") shouldBe alphaStore
        MeowmiStoreOverlap.findSamePublisherStore(existing, gammaKey) shouldBe null
        MeowmiStoreOverlap.findSamePublisherStore(existing, "") shouldBe null
        MeowmiStoreOverlap.findSamePublisherStore(existing, "   ") shouldBe null
        MeowmiStoreOverlap.findSamePublisherStore(existing, "NO_SIGNING_KEY") shouldBe null
        MeowmiStoreOverlap.findSamePublisherStore(existing, "  no_signing_key  ") shouldBe null
    }

    // Rule 4: Strictest content warning across all offers

    @Test
    fun `strictestWarning ranks SAFE below MIXED below NSFW and defaults empty to SAFE`() {
        val safeOffer = availableExt(
            pkgName = "com.example.ext.alpha",
            contentWarning = ContentWarning.SAFE,
            store = alphaStore,
        )
        val mixedOffer = availableExt(
            pkgName = "com.example.ext.alpha",
            contentWarning = ContentWarning.MIXED,
            store = betaStore,
        )
        val nsfwOffer = availableExt(
            pkgName = "com.example.ext.alpha",
            contentWarning = ContentWarning.NSFW,
            store = gammaStore,
        )

        MeowmiStoreOverlap.strictestWarning(emptyList()) shouldBe ContentWarning.SAFE
        MeowmiStoreOverlap.strictestWarning(listOf(safeOffer)) shouldBe ContentWarning.SAFE
        MeowmiStoreOverlap.strictestWarning(listOf(safeOffer, mixedOffer)) shouldBe ContentWarning.MIXED
        MeowmiStoreOverlap.strictestWarning(listOf(mixedOffer, safeOffer)) shouldBe ContentWarning.MIXED
        MeowmiStoreOverlap.strictestWarning(listOf(safeOffer, nsfwOffer, mixedOffer)) shouldBe ContentWarning.NSFW
    }

    @Test
    fun `buildAvailableEntries enforces strictest content warning across overlapping stores`() {
        val alphaSafe = availableExt(
            pkgName = "com.example.ext.alpha",
            name = "Alpha Ext",
            contentWarning = ContentWarning.SAFE,
            sources = listOf(availableSource(id = 101L, lang = "en", name = "Alpha Source")),
            store = alphaStore,
        )
        val betaNsfw = availableExt(
            pkgName = "com.example.ext.alpha",
            name = "Alpha Ext",
            contentWarning = ContentWarning.NSFW,
            sources = listOf(availableSource(id = 101L, lang = "en", name = "Alpha Source")),
            store = betaStore,
        )

        val hiddenWhenSafeOnly = MeowmiStoreOverlap.buildAvailableEntries(
            available = listOf(alphaSafe, betaNsfw),
            installedPkgNames = emptySet(),
            enabledLanguages = setOf("en"),
            enabledContentWarnings = setOf(ContentWarning.SAFE, ContentWarning.MIXED),
            priorityOrder = listOf(alphaKey, betaKey),
        )
        hiddenWhenSafeOnly shouldBe emptyList()

        val shownWhenNsfwEnabled = MeowmiStoreOverlap.buildAvailableEntries(
            available = listOf(alphaSafe, betaNsfw),
            installedPkgNames = emptySet(),
            enabledLanguages = setOf("en"),
            enabledContentWarnings = setOf(ContentWarning.SAFE, ContentWarning.NSFW),
            priorityOrder = listOf(alphaKey, betaKey),
        )
        shownWhenNsfwEnabled.size shouldBe 1
        shownWhenNsfwEnabled.first().displayExtension.contentWarning shouldBe ContentWarning.NSFW
        shownWhenNsfwEnabled.first().meta.strictestWarning shouldBe ContentWarning.NSFW
        shownWhenNsfwEnabled.first().meta.preferredOffer shouldBe alphaSafe
    }

    // Rule 5: Priority lifecycle & explicit choice mode

    @Test
    fun `resolvePriorityOrder and sortStoresByPriority keep saved order and append new stores`() {
        val alphaMirror = alphaStore.copy(
            indexUrl = "https://example.invalid/alpha-mirror/index.min.json",
            name = "Alpha Mirror",
            signingKey = alphaKey.uppercase(Locale.ROOT),
        )
        val blankStore = testStore(
            indexUrl = "https://example.invalid/blank/index.min.json",
            name = "Blank Store",
            signingKey = "   ",
        )
        val stores = listOf(alphaStore, blankStore, betaStore, alphaMirror, gammaStore)
        val saved = listOf("  ${gammaKey.uppercase(Locale.ROOT)} ", "stale-key", "", gammaKey, betaKey)

        MeowmiStoreOverlap.resolvePriorityOrder(stores, saved) shouldBe listOf(
            gammaKey,
            betaKey,
            alphaKey,
        )

        MeowmiStoreOverlap.sortStoresByPriority(stores, saved) shouldBe listOf(
            gammaStore,
            betaStore,
            alphaStore,
            alphaMirror,
            blankStore,
        )
    }

    @Test
    fun `appendStoreToPriority appends normalized new key only when non-empty and absent`() {
        val stores = listOf(alphaStore, betaStore)
        val saved = listOf(betaKey)

        MeowmiStoreOverlap.appendStoreToPriority(
            stores = stores,
            savedPriority = saved,
            newSigningKey = "  ${gammaKey.uppercase(Locale.ROOT)} ",
        ) shouldBe listOf(betaKey, alphaKey, gammaKey)

        MeowmiStoreOverlap.appendStoreToPriority(
            stores = stores,
            savedPriority = saved,
            newSigningKey = alphaKey.uppercase(Locale.ROOT),
        ) shouldBe listOf(betaKey, alphaKey)

        MeowmiStoreOverlap.appendStoreToPriority(
            stores = stores,
            savedPriority = saved,
            newSigningKey = "   ",
        ) shouldBe listOf(betaKey, alphaKey)
    }

    @Test
    fun `prunePriority removes keys absent from remainingStores without appending unlisted stores`() {
        val remaining = listOf(betaStore, gammaStore)
        val saved = listOf(
            "  ${alphaKey.uppercase(Locale.ROOT)} ",
            betaKey,
            betaKey.uppercase(Locale.ROOT),
            "",
            "unknown-key",
        )

        MeowmiStoreOverlap.prunePriority(remaining, saved) shouldBe listOf(betaKey)
    }

    @Test
    fun `moveStoreKey swaps valid moves and returns null on invalid or out-of-bounds moves`() {
        val keys = listOf(" ${alphaKey.uppercase(Locale.ROOT)} ", betaKey, alphaKey, "", gammaKey)

        MeowmiStoreOverlap.moveStoreKey(
            keys,
            betaKey.uppercase(Locale.ROOT),
            -1,
        ) shouldBe listOf(betaKey, alphaKey, gammaKey)
        MeowmiStoreOverlap.moveStoreKey(keys, betaKey, 1) shouldBe listOf(alphaKey, gammaKey, betaKey)
        MeowmiStoreOverlap.moveStoreKey(keys, alphaKey, -1) shouldBe null
        MeowmiStoreOverlap.moveStoreKey(keys, gammaKey, 1) shouldBe null
        MeowmiStoreOverlap.moveStoreKey(keys, "missing-key", -1) shouldBe null
        MeowmiStoreOverlap.moveStoreKey(keys, "   ", 1) shouldBe null
    }

    @Test
    fun `decide handles Preferred and NeedsChoice based on explicit priority flags`() {
        val alphaOffer = availableExt(pkgName = "com.example.ext.alpha", versionCode = 5L, store = alphaStore)
        val betaOffer = availableExt(pkgName = "com.example.ext.alpha", versionCode = 12L, store = betaStore)

        val needsChoice = MeowmiStoreOverlap.decide(
            offers = listOf(betaOffer, alphaOffer),
            installedPkgNames = emptySet(),
            priorityOrder = listOf(alphaKey, betaKey),
            requireExplicitPriority = true,
            priorityCustomized = false,
        )
        needsChoice shouldBe StoreOfferDecision.NeedsChoice(listOf(alphaOffer, betaOffer))

        val preferredWhenCustomized = MeowmiStoreOverlap.decide(
            offers = listOf(betaOffer, alphaOffer),
            installedPkgNames = emptySet(),
            priorityOrder = listOf(alphaKey, betaKey),
            requireExplicitPriority = true,
            priorityCustomized = true,
        )
        preferredWhenCustomized shouldBe StoreOfferDecision.Preferred(
            offer = alphaOffer,
            allOffers = listOf(alphaOffer, betaOffer),
            newerAlternative = betaOffer,
        )

        val preferredByDefault = MeowmiStoreOverlap.decide(
            offers = listOf(betaOffer, alphaOffer),
            installedPkgNames = emptySet(),
            priorityOrder = listOf(betaKey, alphaKey),
        )
        preferredByDefault shouldBe StoreOfferDecision.Preferred(
            offer = betaOffer,
            allOffers = listOf(betaOffer, alphaOffer),
            newerAlternative = null,
        )
    }

    // Rule 9: Available entry expansion, store overlaps, orphan removal counts, libVersion formatting

    @Test
    fun `buildAvailableEntries dedupes packages, expands languages and sources, and sorts deterministically`() {
        val alphaOffer = availableExt(
            pkgName = "com.example.ext.alpha",
            name = "Shared Package",
            versionCode = 10L,
            sources = listOf(
                availableSource(id = 1L, lang = "en", name = "Zeta Reader"),
                availableSource(id = 2L, lang = "en", name = "alpha reader"),
            ),
            store = alphaStore,
        )
        val betaOffer = availableExt(
            pkgName = "com.example.ext.alpha",
            name = "Shared Package",
            versionCode = 20L,
            sources = listOf(
                availableSource(id = 1L, lang = "en", name = "Zeta Reader"),
                availableSource(id = 3L, lang = "pt-BR", name = "Leitor Beta"),
                availableSource(id = 4L, lang = "fr", name = "Ignored French"),
            ),
            store = betaStore,
        )
        val installedOffer = availableExt(
            pkgName = "com.example.ext.installed",
            name = "Already Installed",
            versionCode = 5L,
            sources = listOf(availableSource(id = 9L, lang = "en", name = "Already Installed")),
            store = alphaStore,
        )
        val sameNameGamma = availableExt(
            pkgName = "com.example.ext.gamma",
            name = "alpha reader",
            versionCode = 2L,
            sources = listOf(availableSource(id = 30L, lang = "en", name = "alpha reader")),
            store = gammaStore,
        )

        val entries = MeowmiStoreOverlap.buildAvailableEntries(
            available = listOf(betaOffer, alphaOffer, installedOffer, sameNameGamma),
            installedPkgNames = setOf("com.example.ext.installed"),
            enabledLanguages = setOf("en", "pt-BR"),
            enabledContentWarnings = setOf(ContentWarning.SAFE),
            priorityOrder = listOf(alphaKey, betaKey, gammaKey),
        )

        entries.map { it.displayExtension.pkgName } shouldBe listOf(
            "com.example.ext.alpha-2",
            "com.example.ext.gamma-30",
            "com.example.ext.alpha-3",
            "com.example.ext.alpha-1",
        )

        val enAlphaEntry = entries[0]
        enAlphaEntry.displayExtension.name shouldBe "alpha reader"
        enAlphaEntry.displayExtension.lang shouldBe "en"
        enAlphaEntry.displayExtension.sources.map { it.id } shouldBe listOf(2L)
        enAlphaEntry.meta.basePkgName shouldBe "com.example.ext.alpha"
        enAlphaEntry.meta.preferredOffer shouldBe alphaOffer
        enAlphaEntry.meta.allOffers shouldBe listOf(alphaOffer, betaOffer)
        enAlphaEntry.meta.storeCount shouldBe 2
        enAlphaEntry.meta.newerAlternative shouldBe betaOffer

        val ptBrFallbackEntry = entries[2]
        ptBrFallbackEntry.displayExtension.name shouldBe "Leitor Beta"
        ptBrFallbackEntry.displayExtension.lang shouldBe "pt-BR"
        ptBrFallbackEntry.meta.preferredOffer shouldBe betaOffer
        ptBrFallbackEntry.meta.allOffers shouldBe listOf(alphaOffer, betaOffer)
        ptBrFallbackEntry.meta.newerAlternative shouldBe null
    }

    @Test
    fun `computeStoreOverlaps counts shared distinct packages and sorts descending by count then store name`() {
        val alphaMirror = alphaStore.copy(
            indexUrl = "https://example.invalid/alpha-mirror/index.min.json",
            name = "Zeta Mirror",
            signingKey = alphaKey.uppercase(Locale.ROOT),
        )
        val isolatedStore = testStore(
            indexUrl = "https://example.invalid/delta/index.min.json",
            name = "Delta Store",
            signingKey = "4444444444444444444444444444444444444444444444444444444444444444",
        )
        val unlistedStore = testStore(
            indexUrl = "https://example.invalid/unlisted/index.min.json",
            name = "Unlisted Store",
            signingKey = "5555555555555555555555555555555555555555555555555555555555555555",
        )

        val available = listOf(
            availableExt(pkgName = "com.example.ext.alpha", store = alphaStore),
            availableExt(pkgName = "com.example.ext.alpha", store = alphaMirror),
            availableExt(pkgName = "com.example.ext.beta", store = alphaStore),
            availableExt(pkgName = "com.example.ext.gamma", store = alphaStore),
            availableExt(pkgName = "com.example.ext.alpha", store = betaStore),
            availableExt(pkgName = "com.example.ext.beta", store = betaStore),
            availableExt(pkgName = "com.example.ext.alpha", store = gammaStore),
            availableExt(pkgName = "com.example.ext.gamma", store = gammaStore),
            availableExt(pkgName = "com.example.ext.delta", store = isolatedStore),
            availableExt(pkgName = "com.example.ext.alpha", store = unlistedStore),
        )

        val overlaps = MeowmiStoreOverlap.computeStoreOverlaps(
            stores = listOf(alphaStore, alphaMirror, gammaStore, betaStore, isolatedStore),
            available = available,
        )

        overlaps[alphaKey] shouldBe listOf(
            StoreOverlapInfo(otherStoreName = "Beta Store", sharedPackageCount = 2),
            StoreOverlapInfo(otherStoreName = "Gamma Store", sharedPackageCount = 2),
        )
        overlaps[betaKey] shouldBe listOf(
            StoreOverlapInfo(otherStoreName = "Alpha Store", sharedPackageCount = 2),
            StoreOverlapInfo(otherStoreName = "Gamma Store", sharedPackageCount = 1),
        )
        overlaps[gammaKey] shouldBe listOf(
            StoreOverlapInfo(otherStoreName = "Alpha Store", sharedPackageCount = 2),
            StoreOverlapInfo(otherStoreName = "Beta Store", sharedPackageCount = 1),
        )
        overlaps[isolatedStore.signingKey] shouldBe emptyList()
    }

    @Test
    fun `countInstalledOrphanedOnRemoval counts distinct matching packages and respects remaining mirrors`() {
        val loadedAlpha = loadedExt(
            pkgName = "com.example.ext.alpha",
            signatures = listOf("  ${alphaKey.uppercase(Locale.ROOT)} "),
        )
        val duplicatePkgAlpha = loadedExt(
            pkgName = "com.example.ext.alpha",
            signatures = listOf(alphaKey),
        )
        val notLoadedMultiSig = notLoadedExt(
            pkgName = "com.example.ext.beta",
            signatures = listOf(betaKey, alphaKey.uppercase(Locale.ROOT)),
        )
        val loadedBetaOnly = loadedExt(
            pkgName = "com.example.ext.gamma",
            signatures = listOf(betaKey),
        )
        val installed = listOf(loadedAlpha, duplicatePkgAlpha, notLoadedMultiSig, loadedBetaOnly)

        MeowmiStoreOverlap.countInstalledOrphanedOnRemoval(
            storeToRemove = alphaStore,
            allStores = listOf(alphaStore, betaStore),
            installed = installed,
        ) shouldBe 2

        val alphaMirror = alphaStore.copy(
            indexUrl = "https://example.invalid/alpha-mirror/index.min.json",
            signingKey = alphaKey.uppercase(Locale.ROOT),
        )
        MeowmiStoreOverlap.countInstalledOrphanedOnRemoval(
            storeToRemove = alphaStore,
            allStores = listOf(alphaStore, alphaMirror, betaStore),
            installed = installed,
        ) shouldBe 0

        val noKeyStore = testStore(
            indexUrl = "https://example.invalid/legacy/index.min.json",
            name = "Legacy Store",
            signingKey = "NO_SIGNING_KEY",
        )
        val blankKeyStore = testStore(
            indexUrl = "https://example.invalid/blank/index.min.json",
            name = "Blank Store",
            signingKey = "  ",
        )
        MeowmiStoreOverlap.countInstalledOrphanedOnRemoval(
            storeToRemove = noKeyStore,
            allStores = listOf(noKeyStore),
            installed = listOf(loadedExt(pkgName = "com.example.ext.legacy", signatures = listOf("no_signing_key"))),
        ) shouldBe 0
        MeowmiStoreOverlap.countInstalledOrphanedOnRemoval(
            storeToRemove = blankKeyStore,
            allStores = listOf(blankKeyStore),
            installed = installed,
        ) shouldBe 0
    }

    @Test
    fun `formatLibVersion formats whole numbers with one decimal and preserves fractional values`() {
        MeowmiStoreOverlap.formatLibVersion(0.0) shouldBe "0.0"
        MeowmiStoreOverlap.formatLibVersion(1.0) shouldBe "1.0"
        MeowmiStoreOverlap.formatLibVersion(2.0) shouldBe "2.0"
        MeowmiStoreOverlap.formatLibVersion(1.5) shouldBe "1.5"
        MeowmiStoreOverlap.formatLibVersion(1.52) shouldBe "1.52"
    }

    private fun testStore(
        indexUrl: String,
        name: String,
        signingKey: String,
    ): ExtensionStore = ExtensionStore(
        indexUrl = indexUrl,
        name = name,
        badgeLabel = name.uppercase(Locale.ROOT),
        signingKey = signingKey,
        contact = ExtensionStore.Contact(
            website = "https://example.invalid",
            discord = null,
        ),
        isLegacy = false,
        extensionListUrl = null,
    )

    private fun availableSource(
        id: Long,
        lang: String,
        name: String,
    ): Extension.Available.Source = Extension.Available.Source(
        id = id,
        lang = lang,
        name = name,
        baseUrl = "https://example.invalid/source/$id",
    )

    private fun availableExt(
        pkgName: String,
        name: String = "Example Extension",
        versionCode: Long = 1L,
        libVersion: Double = 1.5,
        lang: String = "en",
        contentWarning: ContentWarning = ContentWarning.SAFE,
        sources: List<Extension.Available.Source> = listOf(availableSource(id = 1L, lang = lang, name = name)),
        store: ExtensionStore,
    ): Extension.Available = Extension.Available(
        name = name,
        pkgName = pkgName,
        versionName = "1.0.$versionCode",
        versionCode = versionCode,
        libVersion = libVersion,
        lang = lang,
        contentWarning = contentWarning,
        sources = sources,
        apkUrl = "https://example.invalid/apk/$pkgName-$versionCode.apk",
        iconUrl = "https://example.invalid/icon/$pkgName.png",
        store = store,
    )

    private fun loadedExt(
        pkgName: String,
        signatures: List<String>,
    ): Extension.Loaded = Extension.Loaded(
        name = pkgName,
        pkgName = pkgName,
        versionName = "1.0",
        versionCode = 1L,
        libVersion = 1.5,
        lang = "en",
        contentWarning = ContentWarning.SAFE,
        isShared = false,
        signatures = signatures,
        pkgFactory = null,
        sources = emptyList(),
    )

    private fun notLoadedExt(
        pkgName: String,
        signatures: List<String>,
    ): Extension.NotLoaded = Extension.NotLoaded(
        name = pkgName,
        pkgName = pkgName,
        versionName = "1.0",
        versionCode = 1L,
        isShared = false,
        contentWarning = ContentWarning.SAFE,
        signatures = signatures,
        reason = Extension.NotLoaded.Reason.Filtered,
    )
}
