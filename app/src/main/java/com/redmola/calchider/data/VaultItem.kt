package com.redmola.calchider.data

data class VaultItem(
    val id: String,
    val name: String,
    val mimeType: String,
    val size: Long,
    val addedAt: Long,
    val isVideo: Boolean,
    val folderId: String? = null,
    val category: String = MediaCategory.PHOTO,
    val favorite: Boolean = false,
    /** Set while the item is in the trash. Null for active items. */
    val deletedAt: Long? = null
)

data class VaultFolder(
    val id: String,
    val name: String,
    val createdAt: Long
)

data class VaultCategory(
    val id: String,
    val name: String
)

data class VaultIndex(
    val items: List<VaultItem> = emptyList(),
    val folders: List<VaultFolder> = emptyList(),
    val categories: List<VaultCategory> = emptyList()
)
