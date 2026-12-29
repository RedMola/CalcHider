package com.redmola.calchider.vault

import android.net.Uri

/**
 * Photos/videos shared into the app from the gallery share sheet (ACTION_SEND /
 * ACTION_SEND_MULTIPLE) that wait until the vault is unlocked, because files can only
 * be encrypted after the PIN has unlocked the vault.
 */
object PendingShare {
    private val uris = ArrayList<Uri>()

    @Synchronized
    fun addAll(newUris: List<Uri>) {
        for (uri in newUris) {
            if (uri !in uris) uris.add(uri)
        }
    }

    /** Returns the pending shared media and clears the list. */
    @Synchronized
    fun take(): List<Uri> {
        val copy = uris.toList()
        uris.clear()
        return copy
    }

    @Synchronized
    fun clear() = uris.clear()
}
