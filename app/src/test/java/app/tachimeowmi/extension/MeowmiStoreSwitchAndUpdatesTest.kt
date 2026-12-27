package app.tachimeowmi.extension

import app.tachimeowmi.data.selectAutoUpdatableExtensions
import eu.kanade.tachiyomi.extension.model.Extension
import io.kotest.matchers.shouldBe
import mihon.domain.extension.model.ContentWarning
import mihon.domain.extension.model.ExtensionStore
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import tachiyomi.domain.source.model.StubSource
import java.util.Locale

@Execution(ExecutionMode.CONCURRENT)
class MeowmiStoreSwitchAndUpdatesTest {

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

    // Rule 6: Import wizard partitioning by covering stores and explicit store priority

    @Test
    fun `partitionImportWizardOffers returns empty partition with zero unmatched when stubIds is empty`() {
        val alphaOffer = availableExt(
            pkgName = "com.example.ext.alpha",
            name = "Alpha Reader",
            sources = listOf(availableSource(id = 101L, lang = "en", name = "Alpha Reader")),
            store = alphaStore,
        )

        val result = MeowmiStoreOverlap.partitionImportWizardOffers(
            stubIds = emptySet(),
            available = listOf(alphaOffer),
            installedPkgNames = emptySet(),
            priorityOrder = listOf(alphaKey),
            priorityCustomized = false,
        )

        result shouldBe ImportWizardPartition(
            readyToInstall = emptyList(),
            needsStoreChoice = emptyList(),
            unmatchedStubCount = 0,
        )
    }

    @Test
    fun `partitionImportWizardOffers skips installed packages under any signer and counts their stubs as covered`() {
        val installedAlpha = availableExt(
            pkgName = "com.example.ext.alpha",
            name = "Alpha Reader",
            sources = listOf(availableSource(id = 101L, lang = "en", name = "Alpha Reader")),
            store = alphaStore,
        )
        val installedBeta = availableExt(
            pkgName = "com.example.ext.alpha",
            name = "Alpha Reader",
            versionCode = 50L,
            sources = listOf(
                availableSource(id = 101L, lang = "en", name = "Alpha Reader"),
                availableSource(id = 102L, lang = "en", name = "Alpha Extra"),
            ),
            store = betaStore,
        )

        val result = MeowmiStoreOverlap.partitionImportWizardOffers(
            stubIds = setOf(101L, 102L),
            available = listOf(installedAlpha, installedBeta),
            installedPkgNames = setOf("com.example.ext.alpha"),
            priorityOrder = listOf(alphaKey, betaKey),
            priorityCustomized = false,
        )

        result shouldBe ImportWizardPartition(
            readyToInstall = emptyList(),
            needsStoreChoice = emptyList(),
            unmatchedStubCount = 0,
        )
    }

    @Test
    fun `partitionImportWizardOffers puts single-store matches into readyToInstall sorted by name then pkgName`() {
        val zetaOffer = availableExt(
            pkgName = "com.example.ext.zeta",
            name = "Zeta Reader",
            sources = listOf(availableSource(id = 301L, lang = "en", name = "Zeta Reader")),
            store = alphaStore,
        )
        val betaSameNameB = availableExt(
            pkgName = "com.example.ext.beta.b",
            name = "alpha reader",
            sources = listOf(availableSource(id = 202L, lang = "en", name = "alpha reader")),
            store = betaStore,
        )
        val betaSameNameA = availableExt(
            pkgName = "com.example.ext.beta.a",
            name = "Alpha Reader",
            sources = listOf(availableSource(id = 201L, lang = "en", name = "Alpha Reader")),
            store = gammaStore,
        )

        val result = MeowmiStoreOverlap.partitionImportWizardOffers(
            stubIds = setOf(201L, 202L, 301L),
            available = listOf(zetaOffer, betaSameNameB, betaSameNameA),
            installedPkgNames = emptySet(),
            priorityOrder = listOf(alphaKey, betaKey, gammaKey),
            priorityCustomized = false,
        )

        result shouldBe ImportWizardPartition(
            readyToInstall = listOf(betaSameNameA, betaSameNameB, zetaOffer),
            needsStoreChoice = emptyList(),
            unmatchedStubCount = 0,
        )
    }

    @Test
    fun `partitionImportWizardOffers routes overlapping stores to needsStoreChoice when priority is not customized`() {
        val alphaLowerVersion = availableExt(
            pkgName = "com.example.ext.shared",
            name = "Shared Reader",
            versionCode = 2L,
            lang = "en",
            sources = listOf(availableSource(id = 401L, lang = "en", name = "Shared Reader")),
            store = alphaStore,
        )
        val betaMuchHigherVersion = availableExt(
            pkgName = "com.example.ext.shared",
            name = "Shared Reader",
            versionCode = 999L,
            lang = "en",
            sources = listOf(availableSource(id = 401L, lang = "en", name = "Shared Reader")),
            store = betaStore,
        )
        val gammaChoice = availableExt(
            pkgName = "com.example.ext.another",
            name = "another reader",
            versionCode = 1L,
            lang = "ja",
            sources = listOf(availableSource(id = 402L, lang = "ja", name = "another reader")),
            store = gammaStore,
        )
        val alphaChoice = availableExt(
            pkgName = "com.example.ext.another",
            name = "Another Reader",
            versionCode = 50L,
            lang = "ja",
            sources = listOf(availableSource(id = 402L, lang = "ja", name = "Another Reader")),
            store = alphaStore,
        )

        val result = MeowmiStoreOverlap.partitionImportWizardOffers(
            stubIds = setOf(401L, 402L),
            available = listOf(betaMuchHigherVersion, alphaLowerVersion, gammaChoice, alphaChoice),
            installedPkgNames = emptySet(),
            priorityOrder = listOf(alphaKey, betaKey, gammaKey),
            priorityCustomized = false,
        )

        result.readyToInstall shouldBe emptyList()
        result.unmatchedStubCount shouldBe 0
        result.needsStoreChoice shouldBe listOf(
            ImportWizardStoreChoice(
                pkgName = "com.example.ext.another",
                displayName = "Another Reader",
                lang = "ja",
                offers = listOf(alphaChoice, gammaChoice),
            ),
            ImportWizardStoreChoice(
                pkgName = "com.example.ext.shared",
                displayName = "Shared Reader",
                lang = "en",
                offers = listOf(alphaLowerVersion, betaMuchHigherVersion),
            ),
        )
    }

    @Test
    fun `partitionImportWizardOffers picks highest priority store when priorityCustomized is true`() {
        val alphaLowVersion = availableExt(
            pkgName = "com.example.ext.shared",
            name = "Shared Reader",
            versionCode = 3L,
            sources = listOf(availableSource(id = 501L, lang = "en", name = "Shared Reader")),
            store = alphaStore,
        )
        val betaHugeVersion = availableExt(
            pkgName = "com.example.ext.shared",
            name = "Shared Reader",
            versionCode = 500L,
            sources = listOf(availableSource(id = 501L, lang = "en", name = "Shared Reader")),
            store = betaStore,
        )

        val result = MeowmiStoreOverlap.partitionImportWizardOffers(
            stubIds = setOf(501L),
            available = listOf(betaHugeVersion, alphaLowVersion),
            installedPkgNames = emptySet(),
            priorityOrder = listOf(alphaKey, betaKey),
            priorityCustomized = true,
        )

        result shouldBe ImportWizardPartition(
            readyToInstall = listOf(alphaLowVersion),
            needsStoreChoice = emptyList(),
            unmatchedStubCount = 0,
        )
    }

    @Test
    fun `partitionImportWizardOffers resolves directly when only one publisher covers the missing stub ID`() {
        val alphaCoversStub = availableExt(
            pkgName = "com.example.ext.partial",
            name = "Partial Reader",
            versionCode = 5L,
            sources = listOf(availableSource(id = 601L, lang = "en", name = "Partial Source A")),
            store = alphaStore,
        )
        val betaDifferentSource = availableExt(
            pkgName = "com.example.ext.partial",
            name = "Partial Reader",
            versionCode = 99L,
            sources = listOf(availableSource(id = 602L, lang = "en", name = "Partial Source B")),
            store = betaStore,
        )

        val result = MeowmiStoreOverlap.partitionImportWizardOffers(
            stubIds = setOf(601L),
            available = listOf(betaDifferentSource, alphaCoversStub),
            installedPkgNames = emptySet(),
            priorityOrder = listOf(betaKey, alphaKey),
            priorityCustomized = false,
        )

        result shouldBe ImportWizardPartition(
            readyToInstall = listOf(alphaCoversStub),
            needsStoreChoice = emptyList(),
            unmatchedStubCount = 0,
        )
    }

    @Test
    fun `partitionImportWizardOffers reports exact unmatchedStubCount for stubs absent from all stores`() {
        val installedOffer = availableExt(
            pkgName = "com.example.ext.installed",
            name = "Installed Reader",
            sources = listOf(availableSource(id = 701L, lang = "en", name = "Installed Reader")),
            store = alphaStore,
        )
        val singleOffer = availableExt(
            pkgName = "com.example.ext.single",
            name = "Single Reader",
            sources = listOf(availableSource(id = 702L, lang = "en", name = "Single Reader")),
            store = betaStore,
        )
        val multiOfferAlpha = availableExt(
            pkgName = "com.example.ext.multi",
            name = "Multi Reader",
            sources = listOf(availableSource(id = 703L, lang = "en", name = "Multi Reader")),
            store = alphaStore,
        )
        val multiOfferGamma = availableExt(
            pkgName = "com.example.ext.multi",
            name = "Multi Reader",
            sources = listOf(availableSource(id = 703L, lang = "en", name = "Multi Reader")),
            store = gammaStore,
        )

        val result = MeowmiStoreOverlap.partitionImportWizardOffers(
            stubIds = setOf(701L, 702L, 703L, 901L, 902L),
            available = listOf(installedOffer, singleOffer, multiOfferAlpha, multiOfferGamma),
            installedPkgNames = setOf("com.example.ext.installed"),
            priorityOrder = listOf(alphaKey, betaKey, gammaKey),
            priorityCustomized = false,
        )

        result.readyToInstall shouldBe listOf(singleOffer)
        result.needsStoreChoice shouldBe listOf(
            ImportWizardStoreChoice(
                pkgName = "com.example.ext.multi",
                displayName = "Multi Reader",
                lang = "en",
                offers = listOf(multiOfferAlpha, multiOfferGamma),
            ),
        )
        result.unmatchedStubCount shouldBe 2
    }

    // Rule 7: Updates and auto-updates never cross signing keys

    @Test
    fun `findListing and findUpdate never match a different signing key despite higher versionCode and libVersion`() {
        val installedLoaded = loadedExt(
            pkgName = "com.example.ext.alpha",
            versionCode = 10L,
            libVersion = 1.4,
            signatures = listOf(alphaKey),
        )
        val installedNotLoaded = notLoadedExt(
            pkgName = "com.example.ext.alpha",
            versionCode = 10L,
            libVersion = 1.4,
            signatures = listOf(alphaKey),
        )
        val otherSignerMuchNewer = availableExt(
            pkgName = "com.example.ext.alpha",
            versionCode = 999L,
            libVersion = 2.5,
            store = betaStore,
        )
        val thirdSignerMuchNewer = availableExt(
            pkgName = "com.example.ext.alpha",
            versionCode = 1000L,
            libVersion = 3.0,
            store = gammaStore,
        )
        val available = listOf(otherSignerMuchNewer, thirdSignerMuchNewer)

        installedLoaded.findListing(available) shouldBe null
        installedLoaded.findUpdate(available) shouldBe null
        installedNotLoaded.findListing(available) shouldBe null
        installedNotLoaded.findUpdate(available) shouldBe null
    }

    @Test
    fun `findUpdate matches higher versionCode from the same signing key for Loaded and NotLoaded`() {
        val installedLoaded = loadedExt(
            pkgName = "com.example.ext.alpha",
            versionCode = 10L,
            libVersion = 1.5,
            signatures = listOf(alphaKey),
        )
        val installedNotLoaded = notLoadedExt(
            pkgName = "com.example.ext.alpha",
            versionCode = 10L,
            libVersion = 1.5,
            signatures = listOf(alphaKey),
        )
        val sameSignerSameVersion = availableExt(
            pkgName = "com.example.ext.alpha",
            versionCode = 10L,
            libVersion = 1.5,
            store = alphaStore,
        )
        val sameSignerNewerVersion = availableExt(
            pkgName = "com.example.ext.alpha",
            versionCode = 11L,
            libVersion = 1.5,
            store = alphaStore,
        )
        val otherSignerMuchNewer = availableExt(
            pkgName = "com.example.ext.alpha",
            versionCode = 999L,
            libVersion = 2.0,
            store = betaStore,
        )

        installedLoaded.findUpdate(listOf(sameSignerSameVersion, otherSignerMuchNewer)) shouldBe null
        installedNotLoaded.findUpdate(listOf(sameSignerSameVersion, otherSignerMuchNewer)) shouldBe null

        val availableWithUpdate = listOf(sameSignerSameVersion, sameSignerNewerVersion, otherSignerMuchNewer)
        installedLoaded.findUpdate(availableWithUpdate) shouldBe sameSignerNewerVersion
        installedNotLoaded.findUpdate(availableWithUpdate) shouldBe sameSignerNewerVersion
    }

    @Test
    fun `selectAutoUpdatableExtensions never triggers on cross-signer higher versions and skips shared extensions`() {
        val otherSignerHugeUpdate = availableExt(
            pkgName = "com.example.ext.cross",
            versionCode = 500L,
            libVersion = 2.5,
            store = betaStore,
        )
        val sameSignerUpdate = availableExt(
            pkgName = "com.example.ext.private.loaded",
            versionCode = 20L,
            libVersion = 1.5,
            store = alphaStore,
        )
        val sameSignerSharedUpdate = availableExt(
            pkgName = "com.example.ext.shared.loaded",
            versionCode = 20L,
            libVersion = 1.5,
            store = alphaStore,
        )
        val sameSignerNotLoadedUpdate = availableExt(
            pkgName = "com.example.ext.private.notloaded",
            versionCode = 20L,
            libVersion = 1.5,
            store = alphaStore,
        )
        val available = listOf(
            otherSignerHugeUpdate,
            sameSignerUpdate,
            sameSignerSharedUpdate,
            sameSignerNotLoadedUpdate,
        )

        val crossSignerBase = loadedExt(
            pkgName = "com.example.ext.cross",
            versionCode = 10L,
            libVersion = 1.5,
            isShared = false,
            signatures = listOf(alphaKey),
        )
        val crossSignerLoaded = crossSignerBase.copy(
            hasUpdate = crossSignerBase.findUpdate(available) != null,
        )

        val privateLoadedBase = loadedExt(
            pkgName = "com.example.ext.private.loaded",
            versionCode = 10L,
            libVersion = 1.5,
            isShared = false,
            signatures = listOf(alphaKey),
        )
        val privateLoaded = privateLoadedBase.copy(
            hasUpdate = privateLoadedBase.findUpdate(available) != null,
        )

        val sharedLoadedBase = loadedExt(
            pkgName = "com.example.ext.shared.loaded",
            versionCode = 10L,
            libVersion = 1.5,
            isShared = true,
            signatures = listOf(alphaKey),
        )
        val sharedLoaded = sharedLoadedBase.copy(
            hasUpdate = sharedLoadedBase.findUpdate(available) != null,
        )

        val privateNotLoadedBase = notLoadedExt(
            pkgName = "com.example.ext.private.notloaded",
            versionCode = 10L,
            libVersion = 1.5,
            isShared = false,
            signatures = listOf(alphaKey),
        )
        val privateNotLoaded = privateNotLoadedBase.copy(
            hasUpdate = privateNotLoadedBase.findUpdate(available) != null,
        )

        val sharedNotLoaded = notLoadedExt(
            pkgName = "com.example.ext.shared.notloaded",
            versionCode = 10L,
            libVersion = 1.5,
            isShared = true,
            signatures = listOf(alphaKey),
            hasUpdate = true,
        )

        crossSignerLoaded.hasUpdate shouldBe false
        privateLoaded.hasUpdate shouldBe true
        sharedLoaded.hasUpdate shouldBe true
        privateNotLoaded.hasUpdate shouldBe true

        val selected = selectAutoUpdatableExtensions(
            loaded = listOf(crossSignerLoaded, privateLoaded, sharedLoaded),
            notLoaded = listOf(privateNotLoaded, sharedNotLoaded),
        )

        selected shouldBe listOf(privateLoaded, privateNotLoaded)
    }

    // Rule 8: Switch store target discovery and library compatibility impact

    @Test
    fun `findSwitchStoreTargets excludes same-signer case-insensitively and ignores blank or no_signing_key`() {
        val installed = loadedExt(
            pkgName = "com.example.ext.alpha",
            signatures = listOf("  ${alphaKey.uppercase(Locale.ROOT)} "),
            sources = listOf(stubSource(id = 1L, name = "Source One")),
        )
        val sameSignerLower = availableExt(
            pkgName = "com.example.ext.alpha",
            versionCode = 100L,
            sources = listOf(availableSource(id = 1L, lang = "en", name = "Source One")),
            store = alphaStore,
        )
        val sameSignerUpper = availableExt(
            pkgName = "com.example.ext.alpha",
            versionCode = 101L,
            sources = listOf(availableSource(id = 1L, lang = "en", name = "Source One")),
            store = alphaStore.copy(
                indexUrl = "https://example.invalid/alpha-mirror/index.min.json",
                signingKey = alphaKey.uppercase(Locale.ROOT),
            ),
        )
        val blankKeyStore = testStore(
            indexUrl = "https://example.invalid/blank/index.min.json",
            name = "Blank Store",
            signingKey = "   ",
        )
        val noKeyStore = testStore(
            indexUrl = "https://example.invalid/legacy/index.min.json",
            name = "Legacy Store",
            signingKey = "NO_SIGNING_KEY",
        )
        val blankOffer = availableExt(
            pkgName = "com.example.ext.alpha",
            sources = listOf(availableSource(id = 1L, lang = "en", name = "Source One")),
            store = blankKeyStore,
        )
        val noKeyOffer = availableExt(
            pkgName = "com.example.ext.alpha",
            sources = listOf(availableSource(id = 1L, lang = "en", name = "Source One")),
            store = noKeyStore,
        )
        val otherPkgBeta = availableExt(
            pkgName = "com.example.ext.other",
            sources = listOf(availableSource(id = 1L, lang = "en", name = "Source One")),
            store = betaStore,
        )
        val validBetaOffer = availableExt(
            pkgName = "com.example.ext.alpha",
            sources = listOf(availableSource(id = 1L, lang = "en", name = "Source One")),
            store = betaStore,
        )

        val targets = MeowmiStoreOverlap.findSwitchStoreTargets(
            installed = installed,
            available = listOf(
                sameSignerLower,
                sameSignerUpper,
                blankOffer,
                noKeyOffer,
                otherPkgBeta,
                validBetaOffer,
            ),
            libraryCountBySourceId = mapOf(1L to 4),
            priorityOrder = listOf(alphaKey, betaKey),
        )

        targets shouldBe listOf(
            SwitchStoreTarget(
                offer = validBetaOffer,
                missingInUseSourceIds = emptySet(),
                affectedLibraryMangaCount = 0,
                missingTotalSourceCount = 0,
            ),
        )
    }

    @Test
    fun `findSwitchStoreTargets sorts alternatives by store priority and not versionCode`() {
        val installed = loadedExt(
            pkgName = "com.example.ext.alpha",
            signatures = listOf(alphaKey),
            sources = listOf(stubSource(id = 10L, name = "Source Ten")),
        )
        val betaHighVersion = availableExt(
            pkgName = "com.example.ext.alpha",
            versionCode = 999L,
            sources = listOf(availableSource(id = 10L, lang = "en", name = "Source Ten")),
            store = betaStore,
        )
        val gammaLowVersion = availableExt(
            pkgName = "com.example.ext.alpha",
            versionCode = 2L,
            sources = listOf(availableSource(id = 10L, lang = "en", name = "Source Ten")),
            store = gammaStore,
        )

        val targets = MeowmiStoreOverlap.findSwitchStoreTargets(
            installed = installed,
            available = listOf(betaHighVersion, gammaLowVersion),
            libraryCountBySourceId = emptyMap(),
            priorityOrder = listOf(gammaKey, betaKey),
        )

        targets.map { it.offer } shouldBe listOf(gammaLowVersion, betaHighVersion)
    }

    @Test
    fun `findSwitchStoreTargets reports zero affected library entries when sources match or missing ones are unused`() {
        val installed = loadedExt(
            pkgName = "com.example.ext.alpha",
            signatures = listOf(alphaKey),
            sources = listOf(
                stubSource(id = 11L, name = "Used Matching"),
                stubSource(id = 12L, name = "Unused Missing Zero"),
                stubSource(id = 13L, name = "Unused Missing Absent"),
            ),
        )
        val betaExactMatch = availableExt(
            pkgName = "com.example.ext.alpha",
            sources = listOf(
                availableSource(id = 11L, lang = "en", name = "Used Matching"),
                availableSource(id = 12L, lang = "en", name = "Unused Missing Zero"),
                availableSource(id = 13L, lang = "en", name = "Unused Missing Absent"),
            ),
            store = betaStore,
        )
        val gammaDropsUnused = availableExt(
            pkgName = "com.example.ext.alpha",
            sources = listOf(
                availableSource(id = 11L, lang = "en", name = "Used Matching"),
                availableSource(id = 99L, lang = "en", name = "Extra Target Source"),
            ),
            store = gammaStore,
        )

        val targets = MeowmiStoreOverlap.findSwitchStoreTargets(
            installed = installed,
            available = listOf(gammaDropsUnused, betaExactMatch),
            libraryCountBySourceId = mapOf(11L to 7, 12L to 0),
            priorityOrder = listOf(betaKey, gammaKey),
        )

        targets shouldBe listOf(
            SwitchStoreTarget(
                offer = betaExactMatch,
                missingInUseSourceIds = emptySet(),
                affectedLibraryMangaCount = 0,
                missingTotalSourceCount = 0,
            ),
            SwitchStoreTarget(
                offer = gammaDropsUnused,
                missingInUseSourceIds = emptySet(),
                affectedLibraryMangaCount = 0,
                missingTotalSourceCount = 2,
            ),
        )
    }

    @Test
    fun `findSwitchStoreTargets reports exact missingInUseSourceIds, affectedLibraryMangaCount, and total missing`() {
        val installed = loadedExt(
            pkgName = "com.example.ext.alpha",
            signatures = listOf(alphaKey),
            sources = listOf(
                stubSource(id = 21L, name = "Kept Source"),
                stubSource(id = 22L, name = "Missing Used A"),
                stubSource(id = 23L, name = "Missing Used B"),
                stubSource(id = 24L, name = "Missing Unused"),
            ),
        )
        val betaMissingThree = availableExt(
            pkgName = "com.example.ext.alpha",
            sources = listOf(
                availableSource(id = 21L, lang = "en", name = "Kept Source"),
                availableSource(id = 30L, lang = "en", name = "New Source"),
            ),
            store = betaStore,
        )

        val targets = MeowmiStoreOverlap.findSwitchStoreTargets(
            installed = installed,
            available = listOf(betaMissingThree),
            libraryCountBySourceId = mapOf(
                21L to 12,
                22L to 3,
                23L to 5,
                24L to 0,
            ),
            priorityOrder = listOf(betaKey),
        )

        targets shouldBe listOf(
            SwitchStoreTarget(
                offer = betaMissingThree,
                missingInUseSourceIds = setOf(22L, 23L),
                affectedLibraryMangaCount = 8,
                missingTotalSourceCount = 3,
            ),
        )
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

    private fun stubSource(
        id: Long,
        name: String,
        lang: String = "en",
    ): StubSource = StubSource(
        id = id,
        lang = lang,
        name = name,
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
        versionCode: Long = 1L,
        libVersion: Double = 1.5,
        isShared: Boolean = false,
        sources: List<StubSource> = emptyList(),
        hasUpdate: Boolean = false,
    ): Extension.Loaded = Extension.Loaded(
        name = pkgName,
        pkgName = pkgName,
        versionName = "1.0.$versionCode",
        versionCode = versionCode,
        libVersion = libVersion,
        lang = "en",
        contentWarning = ContentWarning.SAFE,
        isShared = isShared,
        signatures = signatures,
        pkgFactory = null,
        sources = sources,
        hasUpdate = hasUpdate,
    )

    private fun notLoadedExt(
        pkgName: String,
        signatures: List<String>,
        versionCode: Long = 1L,
        libVersion: Double? = 1.5,
        isShared: Boolean = false,
        hasUpdate: Boolean = false,
    ): Extension.NotLoaded = Extension.NotLoaded(
        name = pkgName,
        pkgName = pkgName,
        versionName = "1.0.$versionCode",
        versionCode = versionCode,
        isShared = isShared,
        contentWarning = ContentWarning.SAFE,
        signatures = signatures,
        libVersion = libVersion,
        hasUpdate = hasUpdate,
        reason = Extension.NotLoaded.Reason.Filtered,
    )
}
