package app.tachimeowmi.extension

import dev.icerock.moko.resources.StringResource
import tachiyomi.i18n.MR
import java.util.Locale

data class KnownStoreDescription(
    val shortDescription: StringResource,
    val detailDescription: StringResource,
    val isKnown: Boolean,
)

object MeowmiKnownStores {

    private val unknownDescription = KnownStoreDescription(
        shortDescription = MR.strings.extensionStoresScreen_storeDescription_unknown,
        detailDescription = MR.strings.extensionStoresScreen_storeDescription_unknown_detail,
        isKnown = false,
    )

    private val descriptionsBySigningKey: Map<String, KnownStoreDescription> = mapOf(
        // Keiyoushi
        "9add655a78e96c4ec7a53ef89dccb557cb5d767489fac5e785d671a5a75d4da2" to KnownStoreDescription(
            shortDescription = MR.strings.extensionStoresScreen_storeDescription_keiyoushi,
            detailDescription = MR.strings.extensionStoresScreen_storeDescription_keiyoushi_detail,
            isKnown = true,
        ),
        // Cursed Yūzōnō
        "a5e2027162d4b7294d54fd069af923eee4078cc097765d3a0d84a747d3a8356e" to KnownStoreDescription(
            shortDescription = MR.strings.extensionStoresScreen_storeDescription_cursedYuzono,
            detailDescription = MR.strings.extensionStoresScreen_storeDescription_cursedYuzono_detail,
            isKnown = true,
        ),
        // FelipeGFA
        "9bf5754a79fd686cb77e6335a2a9e5351ad73ca824c27b09e7b3437f806fea77" to KnownStoreDescription(
            shortDescription = MR.strings.extensionStoresScreen_storeDescription_felipegfa,
            detailDescription = MR.strings.extensionStoresScreen_storeDescription_felipegfa_detail,
            isKnown = true,
        ),
        // Manti-X Extensions
        "ae85534898149ef7ee10cf060aa0b2b37b72f4c1ea7e06762a2fcf466b02d745" to KnownStoreDescription(
            shortDescription = MR.strings.extensionStoresScreen_storeDescription_mantiX,
            detailDescription = MR.strings.extensionStoresScreen_storeDescription_mantiX_detail,
            isKnown = true,
        ),
        // Suwayomi
        "263228f0827ca0b66e8aad8eba50d71c0f13927fe6912520f8a05f19667283bc" to KnownStoreDescription(
            shortDescription = MR.strings.extensionStoresScreen_storeDescription_suwayomi,
            detailDescription = MR.strings.extensionStoresScreen_storeDescription_suwayomi_detail,
            isKnown = true,
        ),
        // Kavita Extension Repo
        "5887aee6597996821a1f05ec0d88cac45ec2847143278ac6b1efc657bfad6be0" to KnownStoreDescription(
            shortDescription = MR.strings.extensionStoresScreen_storeDescription_kavita,
            detailDescription = MR.strings.extensionStoresScreen_storeDescription_kavita_detail,
            isKnown = true,
        ),
        // Uchiyomi
        "958f22770d87438dd4996b7e08e456c1c8d289610ac4fd2b81970fb7b27a1742" to KnownStoreDescription(
            shortDescription = MR.strings.extensionStoresScreen_storeDescription_uchiyomi,
            detailDescription = MR.strings.extensionStoresScreen_storeDescription_uchiyomi_detail,
            isKnown = true,
        ),
    )

    fun normalizeSigningKey(signingKey: String): String =
        signingKey.trim().lowercase(Locale.ROOT)

    fun descriptionFor(signingKey: String): KnownStoreDescription {
        val normalized = normalizeSigningKey(signingKey)
        if (normalized.isEmpty()) return unknownDescription
        return descriptionsBySigningKey[normalized] ?: unknownDescription
    }
}
