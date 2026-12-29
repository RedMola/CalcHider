package com.redmola.calchider.util

import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import com.redmola.calchider.R
import com.redmola.calchider.data.VaultRepository

/** Opens the system share sheet for decrypted vault files. */
object ShareHelper {

    fun share(activity: Activity, files: List<VaultRepository.SharedFile>) {
        if (files.isEmpty()) return
        val uris = ArrayList<Uri>()
        val mimeTypes = HashSet<String>()
        files.forEach { file ->
            uris.add(file.uri)
            mimeTypes.add(file.mimeType)
        }
        val intent = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND)
                .putExtra(Intent.EXTRA_STREAM, uris[0])
                .setType(files[0].mimeType)
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE)
                .putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                .setType(if (mimeTypes.size == 1) mimeTypes.first() else "*/*")
        }
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val clip = ClipData.newUri(activity.contentResolver, "shared", uris[0])
        for (i in 1 until uris.size) clip.addItem(ClipData.Item(uris[i]))
        intent.clipData = clip
        runCatching {
            activity.startActivity(Intent.createChooser(intent, activity.getString(R.string.share_title)))
        }.onFailure {
            Toast.makeText(activity, R.string.share_failed, Toast.LENGTH_SHORT).show()
        }
    }
}
