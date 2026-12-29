package com.redmola.calchider.data

data class VaultItem(
    val id: String,
    val name: String,
    val mimeType: String,
    val size: Long,
    val addedAt: Long,
    val isVideo: Boolean
)
