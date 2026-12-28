package app.tachimeowmi.data

/**
 * Rules for what the Home screen shows depending on whether the Hidden Vault is locked.
 *
 * Locked: categories marked as hidden, and every title filed under one of them, are left out.
 * Unlocked: everything is shown together, the same way the desktop app does it, and the hidden
 * categories are only marked so they can be told apart.
 */
object MeowmiVaultVisibility {

    /** Ids of every category the user marked as hidden, whether or not the Vault is unlocked. */
    fun vaultCategoryIds(shelfMeta: Collection<ShelfCategoryMeta>): Set<Long> {
        return shelfMeta
            .filter { it.isHiddenVault }
            .mapTo(mutableSetOf()) { it.categoryId }
    }

    /** Ids that must be left out of Home right now. Empty once the Vault is unlocked. */
    fun categoryIdsToHide(vaultCategoryIds: Set<Long>, isVaultUnlocked: Boolean): Set<Long> {
        return if (isVaultUnlocked) emptySet() else vaultCategoryIds
    }

    /**
     * Drops every item filed under at least one hidden category. A title that sits in both a hidden
     * and a normal category stays hidden while the Vault is locked.
     */
    fun <T> visibleItems(
        items: List<T>,
        categoryIdsToHide: Set<Long>,
        categoryIdsOf: (T) -> Collection<Long>,
    ): List<T> {
        if (categoryIdsToHide.isEmpty()) return items
        return items.filterNot { item -> categoryIdsOf(item).any { it in categoryIdsToHide } }
    }
}
