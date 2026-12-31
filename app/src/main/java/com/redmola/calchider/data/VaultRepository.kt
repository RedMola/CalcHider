package com.redmola.calchider.data

import android.app.Application
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.LruCache
import android.util.Size
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import com.redmola.calchider.security.BackupCodec
import com.redmola.calchider.security.CryptoManager
import com.redmola.calchider.security.VaultCodec
import com.redmola.calchider.security.VaultRandomReader
import com.redmola.calchider.security.VaultSession
import com.redmola.calchider.util.ImageUtils
import com.redmola.calchider.util.DuplicatePhotoFinder
import com.redmola.calchider.util.MediaSniffer
import com.redmola.calchider.util.SimilarPhotoFinder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale
import java.util.UUID
import kotlin.math.max
import kotlin.math.min

/**
 * Stores hidden media as encrypted files in app-private storage.
 * Each vault ("main" and the optional "decoy" vault) has its own directory
 * files/vault[_decoy]/<id>.enc, files/vault[_decoy]/<id>.thumb.enc and encrypted index.
 */
class VaultRepository private constructor(private val app: Application) {

    data class SourceMeta(
        val safeName: String,
        val size: Long,
        val mimeType: String,
        val isVideo: Boolean,
        val isImage: Boolean
    )

    data class SharedFile(val uri: Uri, val mimeType: String, val name: String)

    private val indexMutex = Mutex()
    private val shareDir = File(app.cacheDir, "share")

    private val thumbnailCache = object : LruCache<String, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 1024 / 10).toInt()
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }

    private fun currentSlot(): String = VaultSession.vaultSlot

    private fun vaultDir(slot: String): File =
        File(app.filesDir, if (slot == VaultSession.SLOT_DECOY) "vault_decoy" else "vault")

    private fun indexFile(slot: String): File =
        File(app.filesDir, if (slot == VaultSession.SLOT_DECOY) "vault_decoy_index.enc" else "vault_index.enc")

    private fun tmpDir(slot: String): File =
        File(app.cacheDir, if (slot == VaultSession.SLOT_DECOY) "vault_tmp_decoy" else "vault_tmp")

    private fun cacheKey(slot: String, id: String): String = "$slot/$id"

    suspend fun loadIndex(): VaultIndex {
        val slot = currentSlot()
        return withContext(Dispatchers.IO) { indexMutex.withLock { readIndex(slot) } }
    }

    suspend fun loadItems(): List<VaultItem> {
        val slot = currentSlot()
        return withContext(Dispatchers.IO) {
            indexMutex.withLock { readIndex(slot) }.items.filter { it.deletedAt == null }.sortedByDescending { it.addedAt }
        }
    }

    suspend fun getItem(id: String, slot: String = currentSlot()): VaultItem? = withContext(Dispatchers.IO) {
        indexMutex.withLock { readIndex(slot) }.items.firstOrNull { it.id == id }
    }

    // region Folders, categories, item edits

    suspend fun createFolder(name: String): Result<VaultFolder> {
        val slot = currentSlot()
        return withContext(Dispatchers.IO) {
            runCatching {
                val trimmed = name.trim().take(MAX_FOLDER_NAME_LENGTH)
                if (trimmed.isEmpty()) throw IllegalArgumentException("Folder name is empty")
                val folder = VaultFolder(UUID.randomUUID().toString(), trimmed, System.currentTimeMillis())
                indexMutex.withLock {
                    val index = readIndex(slot)
                    writeIndex(index.copy(folders = index.folders + folder), slot)
                }
                folder
            }
        }
    }

    suspend fun renameFolder(id: String, newName: String) {
        val slot = currentSlot()
        withContext(Dispatchers.IO) {
            val trimmed = newName.trim().take(MAX_FOLDER_NAME_LENGTH)
            if (trimmed.isEmpty()) return@withContext
            indexMutex.withLock {
                val index = readIndex(slot)
                writeIndex(
                    index.copy(folders = index.folders.map { if (it.id == id) it.copy(name = trimmed) else it }),
                    slot
                )
            }
        }
    }

    suspend fun deleteFolder(id: String) {
        val slot = currentSlot()
        withContext(Dispatchers.IO) {
            indexMutex.withLock {
                val index = readIndex(slot)
                writeIndex(
                    index.copy(
                        items = index.items.map { if (it.folderId == id) it.copy(folderId = null) else it },
                        folders = index.folders.filterNot { it.id == id }
                    ),
                    slot
                )
            }
        }
    }

    suspend fun moveItems(ids: Collection<String>, folderId: String?) {
        if (ids.isEmpty()) return
        val slot = currentSlot()
        withContext(Dispatchers.IO) {
            indexMutex.withLock {
                val index = readIndex(slot)
                val target = folderId?.takeIf { id -> index.folders.any { it.id == id } }
                writeIndex(
                    index.copy(items = index.items.map { if (it.id in ids) it.copy(folderId = target) else it }),
                    slot
                )
            }
        }
    }

    suspend fun updateCategoryFor(ids: Collection<String>, category: String) {
        if (ids.isEmpty()) return
        val slot = currentSlot()
        withContext(Dispatchers.IO) {
            indexMutex.withLock {
                val index = readIndex(slot)
                writeIndex(
                    index.copy(items = index.items.map { if (it.id in ids) it.copy(category = category) else it }),
                    slot
                )
            }
        }
    }

    suspend fun updateFavorite(ids: Collection<String>, favorite: Boolean) {
        if (ids.isEmpty()) return
        val slot = currentSlot()
        withContext(Dispatchers.IO) {
            indexMutex.withLock {
                val index = readIndex(slot)
                writeIndex(
                    index.copy(items = index.items.map { if (it.id in ids) it.copy(favorite = favorite) else it }),
                    slot
                )
            }
        }
    }

    suspend fun renameItem(id: String, newName: String): Boolean {
        val slot = currentSlot()
        val trimmed = newName.trim()
        if (trimmed.isEmpty()) return false
        val safe = sanitizeName(trimmed)
        return withContext(Dispatchers.IO) {
            indexMutex.withLock {
                val index = readIndex(slot)
                if (index.items.none { it.id == id }) return@withLock false
                writeIndex(index.copy(items = index.items.map { if (it.id == id) it.copy(name = safe) else it }), slot)
                true
            }
        }
    }

    suspend fun addCategory(name: String): Result<VaultCategory> {
        val slot = currentSlot()
        return withContext(Dispatchers.IO) {
            runCatching {
                val trimmed = name.trim().take(MAX_CATEGORY_NAME_LENGTH)
                if (trimmed.isEmpty()) throw IllegalArgumentException("Category name is empty")
                val category = VaultCategory(UUID.randomUUID().toString(), trimmed)
                indexMutex.withLock {
                    val index = readIndex(slot)
                    writeIndex(index.copy(categories = index.categories + category), slot)
                }
                category
            }
        }
    }

    suspend fun renameCategory(id: String, newName: String) {
        val slot = currentSlot()
        withContext(Dispatchers.IO) {
            val trimmed = newName.trim().take(MAX_CATEGORY_NAME_LENGTH)
            if (trimmed.isEmpty()) return@withContext
            indexMutex.withLock {
                val index = readIndex(slot)
                writeIndex(
                    index.copy(categories = index.categories.map { if (it.id == id) it.copy(name = trimmed) else it }),
                    slot
                )
            }
        }
    }

    suspend fun deleteCategory(id: String) {
        val slot = currentSlot()
        val key = MediaCategory.customKey(id)
        withContext(Dispatchers.IO) {
            indexMutex.withLock {
                val index = readIndex(slot)
                writeIndex(
                    index.copy(
                        items = index.items.map { if (it.category == key) it.copy(category = MediaCategory.OTHER) else it },
                        categories = index.categories.filterNot { it.id == id }
                    ),
                    slot
                )
            }
        }
    }

    // endregion

    // region Trash

    suspend fun moveToTrash(ids: Collection<String>) {
        if (ids.isEmpty()) return
        val slot = currentSlot()
        val now = System.currentTimeMillis()
        withContext(Dispatchers.IO) {
            indexMutex.withLock {
                val index = readIndex(slot)
                writeIndex(
                    index.copy(items = index.items.map { if (it.id in ids && it.deletedAt == null) it.copy(deletedAt = now) else it }),
                    slot
                )
            }
        }
    }

    suspend fun restoreItems(ids: Collection<String>) {
        if (ids.isEmpty()) return
        val slot = currentSlot()
        withContext(Dispatchers.IO) {
            indexMutex.withLock {
                val index = readIndex(slot)
                val folderIds = index.folders.map { it.id }.toSet()
                writeIndex(
                    index.copy(
                        items = index.items.map { item ->
                            if (item.id in ids) {
                                item.copy(
                                    deletedAt = null,
                                    folderId = item.folderId?.takeIf { it in folderIds }
                                )
                            } else {
                                item
                            }
                        }
                    ),
                    slot
                )
            }
        }
    }

    /** Permanently deletes items that have been in the trash longer than the retention period. */
    suspend fun purgeExpiredTrash(slot: String = currentSlot()): Int {
        val now = System.currentTimeMillis()
        return withContext(Dispatchers.IO) {
            val removed = indexMutex.withLock {
                val index = readIndex(slot)
                val expired = index.items.filter { it.deletedAt != null && it.deletedAt <= now - TRASH_RETENTION_MS }
                if (expired.isEmpty()) return@withLock emptyList<VaultItem>()
                val expiredIds = expired.map { it.id }.toSet()
                writeIndex(index.copy(items = index.items.filterNot { it.id in expiredIds }), slot)
                expired
            }
            removed.forEach { deleteItemFiles(slot, it.id) }
            removed.size
        }
    }

    suspend fun emptyTrash(): Int {
        val slot = currentSlot()
        return withContext(Dispatchers.IO) {
            val removed = indexMutex.withLock {
                val index = readIndex(slot)
                val trashed = index.items.filter { it.deletedAt != null }
                if (trashed.isEmpty()) return@withLock emptyList<VaultItem>()
                writeIndex(index.copy(items = index.items.filter { it.deletedAt == null }), slot)
                trashed
            }
            removed.forEach { deleteItemFiles(slot, it.id) }
            removed.size
        }
    }

    private fun deleteItemFiles(slot: String, id: String) {
        File(vaultDir(slot), "$id.enc").delete()
        File(vaultDir(slot), "$id.thumb.enc").delete()
        deleteTemps(slot, id)
        thumbnailCache.remove(cacheKey(slot, id))
    }

    // endregion

    // region Import, duplicates, thumbnails

    suspend fun inspectSource(uri: Uri): SourceMeta = withContext(Dispatchers.IO) { resolveMeta(uri) }

    suspend fun findDuplicate(name: String, size: Long, slot: String = currentSlot()): VaultItem? {
        if (size <= 0) return null
        return withContext(Dispatchers.IO) {
            indexMutex.withLock { readIndex(slot) }.items.firstOrNull {
                it.deletedAt == null && it.name == name && it.size == size
            }
        }
    }

    private fun resolveMeta(uri: Uri): SourceMeta {
        val resolver = app.contentResolver
        val (displayName, declaredSize) = queryNameAndSize(uri)
        var mimeType = resolver.getType(uri)
        if (MediaSniffer.isGenericMime(mimeType)) {
            mimeType = guessMimeType(displayName)
        }
        if (mimeType == null) {
            // Files moved from other hider apps often have no or a fake extension:
            // look at the first bytes to find out whether it is a photo or a video.
            mimeType = sniffMime(uri)
        }
        val finalMime = (mimeType ?: "application/octet-stream").trim().lowercase(Locale.US)
            .ifEmpty { "application/octet-stream" }
        val isVideo = finalMime.startsWith("video/")
        val isImage = finalMime.startsWith("image/")
        var safeName = sanitizeName(displayName ?: defaultName(isVideo, isImage, finalMime))
        if (isImage || isVideo || finalMime.startsWith("audio/")) {
            safeName = MediaSniffer.ensureMediaExtension(safeName, finalMime)
        }
        return SourceMeta(safeName, declaredSize, finalMime, isVideo, isImage)
    }

    private fun sniffMime(uri: Uri): String? {
        return runCatching {
            app.contentResolver.openInputStream(uri)?.use { input -> MediaSniffer.sniffStream(input) }
        }.getOrNull()
    }

    suspend fun importUri(
        uri: Uri,
        folderId: String?,
        slot: String = currentSlot(),
        onProgress: ((copiedBytes: Long, totalBytes: Long) -> Unit)? = null
    ): Result<VaultItem> = withContext(Dispatchers.IO) {
        runCatching { importUriInternal(uri, folderId, slot, onProgress) }
    }

    private suspend fun importUriInternal(
        uri: Uri,
        folderId: String?,
        slot: String,
        onProgress: ((Long, Long) -> Unit)?
    ): VaultItem {
        val resolver = app.contentResolver
        val meta = resolveMeta(uri)
        val id = UUID.randomUUID().toString()
        val dir = vaultDir(slot)
        dir.mkdirs()
        val partialFile = File(dir, "$id.part")
        val dataFile = File(dir, "$id.enc")
        val thumbFile = File(dir, "$id.thumb.enc")
        try {
            var importedBytes = 0L
            resolver.openInputStream(uri)?.use { input ->
                FileOutputStream(partialFile).use { output ->
                    importedBytes = CryptoManager.encrypt(input, output) { copied ->
                        onProgress?.invoke(copied, meta.size)
                    }
                }
            } ?: throw IOException("파일을 읽을 수 없습니다")
            if (!partialFile.renameTo(dataFile)) throw IOException("파일을 저장할 수 없습니다")
            val thumbnail = try {
                createThumbnail(uri, meta.isVideo, meta.isImage)
            } catch (t: Throwable) {
                // A thumbnail is optional. Never fail the import because of it (e.g. out of memory).
                null
            }
            if (thumbnail != null) {
                thumbFile.writeBytes(CryptoManager.encryptBytes(thumbnail))
            }
            val item = VaultItem(
                id = id,
                name = meta.safeName,
                mimeType = meta.mimeType,
                size = if (importedBytes > 0) importedBytes else max(0L, dataFile.length() - VaultCodec.HEADER_V3_BYTES),
                addedAt = System.currentTimeMillis(),
                isVideo = meta.isVideo,
                folderId = null,
                category = MediaCategory.forImport(meta.isVideo, meta.isImage, meta.safeName)
            )
            indexMutex.withLock {
                val index = readIndex(slot)
                val targetFolder = folderId?.takeIf { idToCheck -> index.folders.any { it.id == idToCheck } }
                val stored = item.copy(folderId = targetFolder)
                writeIndex(index.copy(items = index.items + stored), slot)
            }
            return item
        } catch (t: Throwable) {
            partialFile.delete()
            dataFile.delete()
            thumbFile.delete()
            throw t
        }
    }

    suspend fun loadThumbnail(id: String, slot: String = currentSlot()): Bitmap? = withContext(Dispatchers.IO) {
        val key = cacheKey(slot, id)
        thumbnailCache.get(key)?.let { return@withContext it }
        val thumbFile = File(vaultDir(slot), "$id.thumb.enc")
        if (!thumbFile.exists()) return@withContext null
        val bitmap = runCatching {
            val bytes = CryptoManager.decryptBytes(thumbFile.readBytes())
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        }.getOrNull() ?: return@withContext null
        thumbnailCache.put(key, bitmap)
        bitmap
    }

    // endregion

    // region Open, delete and export

    suspend fun decryptToTemp(item: VaultItem, slot: String = currentSlot()): File = withContext(Dispatchers.IO) {
        val dataFile = File(vaultDir(slot), "${item.id}.enc")
        if (!dataFile.exists()) throw IOException("파일을 찾을 수 없습니다")
        deleteTemps(slot, item.id)
        decryptToFile(slot, item.id, dataFile, tmpDir(slot), extensionFor(item.mimeType, item.name))
    }

    /**
     * Opens a V3 vault file for random-access streaming, so media can play and seek without
     * decrypting and copying the whole file first. Returns null for legacy (V1/V2) files or
     * when the stored data is missing or unreadable.
     */
    fun openStreamReader(item: VaultItem, slot: String = currentSlot()): VaultRandomReader? {
        val dataFile = File(vaultDir(slot), "${item.id}.enc")
        if (!dataFile.exists()) return null
        return runCatching { CryptoManager.openRandomReader(dataFile) }.getOrNull()
    }

    suspend fun delete(item: VaultItem) {
        deleteItems(listOf(item.id))
    }

    /** Permanently deletes items (files and index entries). Use [moveToTrash] for normal deletes. */
    suspend fun deleteItems(ids: Collection<String>) {
        if (ids.isEmpty()) return
        val slot = currentSlot()
        withContext(Dispatchers.IO) {
            indexMutex.withLock {
                val index = readIndex(slot)
                writeIndex(index.copy(items = index.items.filterNot { it.id in ids }), slot)
            }
            ids.forEach { id -> deleteItemFiles(slot, id) }
        }
    }

    suspend fun exportToGallery(item: VaultItem, slot: String = currentSlot()): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val temp = decryptToTemp(item, slot)
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        exportToMediaStore(item, temp)
                    } else {
                        exportLegacy(item, temp)
                    }
                } finally {
                    temp.delete()
                }
            }
        }

    /** Decrypts items into the shared cache folder and returns content URIs for sharing. */
    suspend fun prepareShare(items: List<VaultItem>, slot: String = currentSlot()): Result<List<SharedFile>> =
        withContext(Dispatchers.IO) {
            runCatching {
                shareDir.deleteRecursively()
                shareDir.mkdirs()
                val used = HashSet<String>()
                val result = ArrayList<SharedFile>()
                for (item in items) {
                    val temp = decryptToTemp(item, slot)
                    try {
                        val name = uniqueName(item.name, used)
                        val target = File(shareDir, name)
                        temp.inputStream().use { input -> target.outputStream().use { output -> input.copyTo(output) } }
                        val uri = FileProvider.getUriForFile(app, "${app.packageName}.files", target)
                        result.add(SharedFile(uri, item.mimeType, name))
                    } finally {
                        temp.delete()
                    }
                }
                result
            }
        }

    private fun uniqueName(name: String, used: MutableSet<String>): String {
        if (used.add(name)) return name
        val base = name.substringBeforeLast('.', name)
        val ext = name.substringAfterLast('.', "")
        var counter = 1
        while (true) {
            val candidate = if (ext.isEmpty()) "$base (${counter})" else "$base (${counter}).$ext"
            if (used.add(candidate)) return candidate
            counter++
        }
    }

    private fun exportDirectoryType(item: VaultItem): String = when {
        item.isVideo -> Environment.DIRECTORY_MOVIES
        item.mimeType.startsWith("image/") -> Environment.DIRECTORY_PICTURES
        else -> Environment.DIRECTORY_DOWNLOADS
    }

    @Suppress("DEPRECATION")
    private fun exportLegacy(item: VaultItem, temp: File) {
        val type = exportDirectoryType(item)
        val dir = File(Environment.getExternalStoragePublicDirectory(type), "CalcHider")
        if (!dir.exists() && !dir.mkdirs()) throw IOException("저장 폴더를 만들 수 없습니다")
        var target = File(dir, item.name)
        var counter = 1
        while (target.exists()) {
            val base = item.name.substringBeforeLast('.', item.name)
            val ext = item.name.substringAfterLast('.', "bin")
            target = File(dir, "$base (${counter++}).$ext")
        }
        temp.inputStream().use { input -> target.outputStream().use { output -> input.copyTo(output) } }
        MediaScannerConnection.scanFile(app, arrayOf(target.absolutePath), arrayOf(item.mimeType), null)
    }

    private fun exportToMediaStore(item: VaultItem, temp: File) {
        val resolver = app.contentResolver
        val collection = when {
            item.isVideo -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            item.mimeType.startsWith("image/") -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            else -> MediaStore.Downloads.EXTERNAL_CONTENT_URI
        }
        val relative = exportDirectoryType(item)
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, item.name)
            put(MediaStore.MediaColumns.MIME_TYPE, item.mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "$relative/CalcHider")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val target = resolver.insert(collection, values) ?: throw IOException("갤러리에 저장할 수 없습니다")
        try {
            resolver.openOutputStream(target)?.use { output ->
                temp.inputStream().use { input -> input.copyTo(output) }
            } ?: throw IOException("갤러리에 쓸 수 없습니다")
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(target, values, null, null)
        } catch (e: Exception) {
            resolver.delete(target, null, null)
            throw e
        }
    }

    fun cleanupTemps() {
        for (slot in arrayOf(VaultSession.SLOT_MAIN, VaultSession.SLOT_DECOY)) {
            tmpDir(slot).deleteRecursively()
            vaultDir(slot).listFiles()?.filter { it.name.endsWith(".part") || it.name.endsWith(".tmp") }?.forEach { it.delete() }
        }
        shareDir.deleteRecursively()
    }

    private fun deleteTemps(slot: String, id: String) {
        tmpDir(slot).listFiles()?.filter { it.name.startsWith(id) }?.forEach { it.delete() }
    }

    // endregion

    // region Duplicate photos

    /**
     * Finds gallery photos whose content is byte-for-byte identical to an earlier copy
     * (same size and SHA-256). One photo per identical group is kept; the rest are returned.
     */
    suspend fun findDuplicatePhotoUris(): List<Uri> = withContext(Dispatchers.IO) {
        val entries = ArrayList<DuplicatePhotoFinder.Photo>()
        runCatching {
            val idCol = MediaStore.Images.Media._ID
            val sizeCol = MediaStore.Images.Media.SIZE
            val dateCol = MediaStore.Images.Media.DATE_ADDED
            app.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                arrayOf(idCol, sizeCol, dateCol),
                null,
                null,
                "$dateCol ASC"
            )?.use { cursor ->
                val idIndex = cursor.getColumnIndex(idCol)
                val sizeIndex = cursor.getColumnIndex(sizeCol)
                val dateIndex = cursor.getColumnIndex(dateCol)
                if (idIndex < 0 || sizeIndex < 0) return@use
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idIndex)
                    val size = if (cursor.isNull(sizeIndex)) 0L else cursor.getLong(sizeIndex)
                    val date = if (dateIndex >= 0 && !cursor.isNull(dateIndex)) cursor.getLong(dateIndex) else 0L
                    entries.add(DuplicatePhotoFinder.Photo(id, size, date))
                }
            }
        }
        val duplicateIds = DuplicatePhotoFinder.findDuplicates(entries) { id ->
            runCatching {
                val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                app.contentResolver.openInputStream(uri)?.use { input -> DuplicatePhotoFinder.sha256(input) }
            }.getOrNull()
        }
        duplicateIds.map { id -> ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id) }
    }

    /** Finds similar-looking gallery photos (dHash) and returns the smaller copies. */
    suspend fun findSimilarPhotoUris(): List<Uri> = withContext(Dispatchers.IO) {
        val entries = queryGalleryPhotos()
        val photos = ArrayList<SimilarPhotoFinder.Photo>()
        for (entry in entries) {
            val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, entry.id)
            val hash = photoDHash(uri) ?: continue
            photos.add(SimilarPhotoFinder.Photo(entry.id, hash, entry.size, entry.dateAdded))
        }
        SimilarPhotoFinder.findSimilar(photos).map { id ->
            ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
        }
    }

    private data class GalleryPhoto(val id: Long, val size: Long, val dateAdded: Long)

    private fun queryGalleryPhotos(): List<GalleryPhoto> {
        val result = ArrayList<GalleryPhoto>()
        runCatching {
            val idCol = MediaStore.Images.Media._ID
            val sizeCol = MediaStore.Images.Media.SIZE
            val dateCol = MediaStore.Images.Media.DATE_ADDED
            app.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                arrayOf(idCol, sizeCol, dateCol),
                null, null, "$dateCol ASC"
            )?.use { cursor ->
                val idIndex = cursor.getColumnIndex(idCol)
                val sizeIndex = cursor.getColumnIndex(sizeCol)
                val dateIndex = cursor.getColumnIndex(dateCol)
                if (idIndex < 0) return@use
                while (cursor.moveToNext()) {
                    val size = if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) cursor.getLong(sizeIndex) else 0L
                    val date = if (dateIndex >= 0 && !cursor.isNull(dateIndex)) cursor.getLong(dateIndex) else 0L
                    result.add(GalleryPhoto(cursor.getLong(idIndex), size, date))
                }
            }
        }
        return result
    }

    private fun photoDHash(uri: Uri): Long? = runCatching {
        val source = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            app.contentResolver.loadThumbnail(uri, Size(64, 64), null)
        } else {
            ImageUtils.decodeSampledFromUri(app.contentResolver, uri, 64)
        } ?: return@runCatching null
        val small = Bitmap.createScaledBitmap(source, 9, 8, true)
        if (small !== source) source.recycle()
        val pixels = IntArray(72)
        small.getPixels(pixels, 0, 9, 0, 0, 9, 8)
        small.recycle()
        val gray = IntArray(72) { i ->
            val color = pixels[i]
            (299 * ((color shr 16) and 0xFF) + 587 * ((color shr 8) and 0xFF) + 114 * (color and 0xFF)) / 1000
        }
        SimilarPhotoFinder.dHash(gray)
    }.getOrNull()

    // endregion

    // region Storage

    data class StorageInfo(
        val vaultBytes: Long,
        val tempBytes: Long,
        val activeCount: Int,
        val trashedCount: Int
    )

    suspend fun getStorageInfo(slot: String = currentSlot()): StorageInfo = withContext(Dispatchers.IO) {
        fun dirBytes(dir: File): Long =
            if (dir.exists()) dir.walkTopDown().filter { it.isFile }.sumOf { it.length() } else 0L
        val index = indexMutex.withLock { readIndex(slot) }
        StorageInfo(
            vaultBytes = dirBytes(vaultDir(slot)) + indexFile(slot).length(),
            tempBytes = dirBytes(tmpDir(slot)) + dirBytes(shareDir),
            activeCount = index.items.count { it.deletedAt == null },
            trashedCount = index.items.count { it.deletedAt != null }
        )
    }

    suspend fun cleanTempFiles(slot: String = currentSlot()) = withContext(Dispatchers.IO) {
        tmpDir(slot).deleteRecursively()
        shareDir.deleteRecursively()
    }

    // endregion

    // region Backup and restore

    /** Streams the whole vault (index, files, thumbnails) into an encrypted backup. */
    suspend fun createBackup(output: OutputStream, password: String, slot: String = currentSlot()): Result<Int> =
        withContext(Dispatchers.IO) {
            runCatching {
                val index = indexMutex.withLock { readIndex(slot) }
                val json = indexToJson(index).toByteArray(Charsets.UTF_8)
                BackupPayloadInputStream(json, index.items, vaultDir(slot)).use { payload ->
                    BackupCodec.encrypt(payload, output, password)
                }
                output.flush()
                index.items.size
            }
        }

    /** Replaces the vault in [slot] with the contents of an encrypted backup. Returns item count. */
    suspend fun restoreBackup(input: InputStream, password: String, slot: String = currentSlot()): Result<Int> =
        withContext(Dispatchers.IO) {
            val tmp = File(app.cacheDir, "backup_restore_$slot.bin")
            val restoreDir = File(app.filesDir, "vault_restore_$slot")
            val result = runCatching {
                tmp.delete()
                restoreDir.deleteRecursively()
                FileOutputStream(tmp).use { out -> BackupCodec.decrypt(input, out, password) }
                val index = DataInputStream(BufferedInputStream(FileInputStream(tmp))).use { din ->
                    val indexLen = din.readInt()
                    if (indexLen <= 0 || indexLen > MAX_BACKUP_INDEX_BYTES) throw IOException("백업 파일이 손상되었습니다")
                    val indexBytes = ByteArray(indexLen)
                    din.readFully(indexBytes)
                    val parsed = parseIndexJson(String(indexBytes, Charsets.UTF_8).trim())
                    restoreDir.mkdirs()
                    for (item in parsed.items) {
                        if (!isSafeId(item.id)) throw IOException("백업 파일이 손상되었습니다")
                        val dataLen = din.readLong()
                        if (dataLen < 0) throw IOException("백업 파일이 손상되었습니다")
                        copyExact(din, File(restoreDir, "${item.id}.enc"), dataLen)
                        when (val flag = din.read()) {
                            0 -> Unit
                            1 -> {
                                val thumbLen = din.readInt()
                                if (thumbLen !in 0..MAX_BACKUP_THUMB_BYTES) throw IOException("백업 파일이 손상되었습니다")
                                copyExact(din, File(restoreDir, "${item.id}.thumb.enc"), thumbLen.toLong())
                            }
                            else -> throw IOException("백업 파일이 손상되었습니다")
                        }
                    }
                    parsed
                }
                indexMutex.withLock {
                    val dir = vaultDir(slot)
                    dir.deleteRecursively()
                    dir.mkdirs()
                    restoreDir.listFiles()?.forEach { child -> child.renameTo(File(dir, child.name)) }
                    restoreDir.deleteRecursively()
                    writeIndex(index, slot)
                }
                tmpDir(slot).deleteRecursively()
                thumbnailCache.evictAll()
                index.items.size
            }
            tmp.delete()
            restoreDir.deleteRecursively()
            result
        }

    private fun isSafeId(id: String): Boolean = id.isNotEmpty() && id.length <= 64 && id.all {
        it.isLetterOrDigit() || it == '-' || it == '_'
    }

    private fun copyExact(input: InputStream, target: File, length: Long) {
        var remaining = length
        val buffer = ByteArray(64 * 1024)
        FileOutputStream(target).use { out ->
            while (remaining > 0) {
                val wanted = min(buffer.size.toLong(), remaining).toInt()
                val read = input.read(buffer, 0, wanted)
                if (read < 0) throw IOException("백업 파일이 손상되었습니다")
                out.write(buffer, 0, read)
                remaining -= read
            }
        }
    }

    /** Streams [indexJson] followed by each item's encrypted file and thumbnail. */
    private class BackupPayloadInputStream(
        indexJson: ByteArray,
        items: List<VaultItem>,
        private val vaultDir: File
    ) : InputStream() {
        private val iterator: Iterator<InputStream>
        private var current: InputStream? = null

        init {
            val header = ByteArrayOutputStream().apply {
                write(VaultCodec.intToBytes(indexJson.size))
                write(indexJson)
            }.toByteArray()
            val sequence = sequence<InputStream> {
                yield(ByteArrayInputStream(header))
                for (item in items) {
                    val dataFile = File(vaultDir, "${item.id}.enc")
                    if (!dataFile.exists()) throw IOException("파일을 찾을 수 없습니다: ${item.name}")
                    yield(ByteArrayInputStream(longToBytes(dataFile.length())))
                    yield(FileInputStream(dataFile))
                    val thumbFile = File(vaultDir, "${item.id}.thumb.enc")
                    if (thumbFile.exists()) {
                        yield(ByteArrayInputStream(byteArrayOf(1)))
                        yield(ByteArrayInputStream(VaultCodec.intToBytes(thumbFile.length().toInt())))
                        yield(FileInputStream(thumbFile))
                    } else {
                        yield(ByteArrayInputStream(byteArrayOf(0)))
                    }
                }
            }
            iterator = sequence.iterator()
        }

        private fun nextStream(): InputStream? = if (iterator.hasNext()) iterator.next() else null

        override fun read(): Int {
            val single = ByteArray(1)
            val read = read(single, 0, 1)
            return if (read <= 0) -1 else single[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            while (true) {
                val stream = current
                if (stream != null) {
                    val read = stream.read(b, off, len)
                    if (read >= 0) return read
                    runCatching { stream.close() }
                    current = null
                }
                current = nextStream() ?: return -1
            }
        }

        override fun close() {
            runCatching { current?.close() }
            current = null
        }

        private fun longToBytes(value: Long): ByteArray =
            ByteArray(8) { i -> (value ushr ((7 - i) * 8)).toByte() }
    }

    // endregion

    // region Index persistence

    private fun readIndex(slot: String): VaultIndex {
        val file = indexFile(slot)
        if (!file.exists()) return VaultIndex()
        return runCatching {
            parseIndexJson(String(CryptoManager.decryptBytes(file.readBytes()), Charsets.UTF_8).trim())
        }.getOrDefault(VaultIndex())
    }

    private fun parseIndexJson(json: String): VaultIndex {
        if (json.startsWith("[")) {
            // Old index format: a plain array of items without folders or categories.
            return VaultIndex(items = parseItems(JSONArray(json)))
        }
        val root = JSONObject(json)
        val items = parseItems(root.optJSONArray("items") ?: JSONArray())
        val foldersArray = root.optJSONArray("folders") ?: JSONArray()
        val folders = ArrayList<VaultFolder>(foldersArray.length())
        for (i in 0 until foldersArray.length()) {
            val obj = foldersArray.getJSONObject(i)
            folders.add(VaultFolder(id = obj.getString("id"), name = obj.getString("name"), createdAt = obj.optLong("createdAt")))
        }
        val categoriesArray = root.optJSONArray("categories") ?: JSONArray()
        val categories = ArrayList<VaultCategory>(categoriesArray.length())
        for (i in 0 until categoriesArray.length()) {
            val obj = categoriesArray.getJSONObject(i)
            categories.add(VaultCategory(id = obj.getString("id"), name = obj.getString("name")))
        }
        return VaultIndex(items = items, folders = folders.sortedBy { it.createdAt }, categories = categories)
    }

    private fun parseItems(array: JSONArray): List<VaultItem> {
        val items = ArrayList<VaultItem>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.getJSONObject(i)
            val isVideo = obj.optBoolean("video")
            val category = obj.optString("category", "").ifEmpty {
                if (isVideo) MediaCategory.VIDEO else MediaCategory.PHOTO
            }
            val folderId = if (obj.isNull("folder")) null else obj.optString("folder").takeIf { it.isNotEmpty() }
            val deletedAt = if (obj.has("deletedAt") && !obj.isNull("deletedAt")) {
                obj.optLong("deletedAt").takeIf { it > 0 }
            } else {
                null
            }
            items.add(
                VaultItem(
                    id = obj.getString("id"),
                    name = obj.getString("name"),
                    mimeType = obj.getString("mime"),
                    size = obj.optLong("size"),
                    addedAt = obj.optLong("addedAt"),
                    isVideo = isVideo,
                    folderId = folderId,
                    category = category,
                    favorite = obj.optBoolean("favorite"),
                    deletedAt = deletedAt
                )
            )
        }
        return items
    }

    private fun indexToJson(index: VaultIndex): String {
        val itemsArray = JSONArray()
        index.items.forEach { item ->
            itemsArray.put(
                JSONObject().apply {
                    put("id", item.id)
                    put("name", item.name)
                    put("mime", item.mimeType)
                    put("size", item.size)
                    put("addedAt", item.addedAt)
                    put("video", item.isVideo)
                    put("folder", item.folderId ?: JSONObject.NULL)
                    put("category", item.category)
                    put("favorite", item.favorite)
                    if (item.deletedAt != null) put("deletedAt", item.deletedAt) else put("deletedAt", JSONObject.NULL)
                }
            )
        }
        val foldersArray = JSONArray()
        index.folders.forEach { folder ->
            foldersArray.put(
                JSONObject().apply {
                    put("id", folder.id)
                    put("name", folder.name)
                    put("createdAt", folder.createdAt)
                }
            )
        }
        val categoriesArray = JSONArray()
        index.categories.forEach { category ->
            categoriesArray.put(
                JSONObject().apply {
                    put("id", category.id)
                    put("name", category.name)
                }
            )
        }
        val root = JSONObject().apply {
            put("items", itemsArray)
            put("folders", foldersArray)
            put("categories", categoriesArray)
        }
        return root.toString()
    }

    private fun writeIndex(index: VaultIndex, slot: String) {
        val bytes = CryptoManager.encryptBytes(indexToJson(index).toByteArray(Charsets.UTF_8))
        val temp = File(app.filesDir, if (slot == VaultSession.SLOT_DECOY) "vault_decoy_index.tmp" else "vault_index.tmp")
        temp.writeBytes(bytes)
        val target = indexFile(slot)
        if (!temp.renameTo(target)) {
            target.writeBytes(bytes)
            temp.delete()
        }
    }

    // endregion

    // region Media helpers

    private fun decryptToFile(slot: String, id: String, dataFile: File, targetDir: File, extension: String): File {
        targetDir.mkdirs()
        val target = File(targetDir, "$id$extension")
        try {
            FileInputStream(dataFile).use { input ->
                FileOutputStream(target).use { output -> CryptoManager.decrypt(input, output) }
            }
        } catch (e: Exception) {
            target.delete()
            throw e
        }
        return target
    }

    /**
     * Builds a thumbnail straight from the original MediaStore entry while it still exists.
     * This avoids decrypting the whole file to a temporary copy during import.
     */
    private fun createThumbnail(uri: Uri, isVideo: Boolean, isImage: Boolean): ByteArray? {
        if (!isVideo && !isImage) return null
        val fromStore = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                app.contentResolver.loadThumbnail(uri, Size(THUMBNAIL_MAX, THUMBNAIL_MAX), null)
            }.getOrNull()
        } else {
            null
        }
        val bitmap: Bitmap? = when {
            fromStore != null -> fromStore
            isVideo -> extractVideoFrame(uri)
            else -> ImageUtils.decodeSampledFromUri(app.contentResolver, uri, THUMBNAIL_MAX)
        }
        if (bitmap == null) return null
        var current: Bitmap = bitmap
        try {
            if (isImage && fromStore == null) {
                val rotated = ImageUtils.applyExifRotation(app.contentResolver, uri, current)
                if (rotated !== current) {
                    current.recycle()
                    current = rotated
                }
            }
            val scaled = ImageUtils.scaleDown(current, THUMBNAIL_MAX)
            if (scaled !== current) {
                current.recycle()
                current = scaled
            }
            val output = ByteArrayOutputStream()
            current.compress(Bitmap.CompressFormat.JPEG, 80, output)
            return output.toByteArray()
        } finally {
            runCatching { current.recycle() }
        }
    }

    private fun extractVideoFrame(uri: Uri): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(app, uri)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                var width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                var height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                if (rotation == 90 || rotation == 270) {
                    val swap = width
                    width = height
                    height = swap
                }
                if (width > 0 && height > 0) {
                    // Decode straight to thumbnail size so 4K/8K frames are never allocated in full.
                    val scale = THUMBNAIL_MAX.toFloat() / maxOf(width, height)
                    val targetWidth = (width * scale).toInt().coerceIn(1, THUMBNAIL_MAX)
                    val targetHeight = (height * scale).toInt().coerceIn(1, THUMBNAIL_MAX)
                    retriever.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, targetWidth, targetHeight)
                        ?: retriever.getScaledFrameAtTime(-1, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, targetWidth, targetHeight)
                } else {
                    val frame = retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        ?: retriever.getFrameAtTime()
                    frame?.let { ImageUtils.scaleDown(it, THUMBNAIL_MAX).also { scaled -> if (scaled !== it) it.recycle() } }
                }
            } else {
                val frame = retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    ?: retriever.getFrameAtTime()
                frame?.let { ImageUtils.scaleDown(it, THUMBNAIL_MAX).also { scaled -> if (scaled !== it) it.recycle() } }
            }
        } catch (t: Throwable) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun queryNameAndSize(uri: Uri): Pair<String?, Long> {
        return runCatching {
            app.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                    val name = if (nameIndex >= 0) cursor.getString(nameIndex) else null
                    val size = if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) cursor.getLong(sizeIndex) else -1L
                    Pair(name?.takeIf { it.isNotBlank() }, size)
                } else {
                    Pair(null, -1L)
                }
            }
        }.getOrNull() ?: Pair(null, -1L)
    }

    private fun sanitizeName(name: String): String {
        val cleaned = name.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001F]"), "_").trim()
        if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") return "media"
        return cleaned.take(120)
    }

    private fun defaultName(isVideo: Boolean, isImage: Boolean, mimeType: String): String {
        var ext = extensionFor(mimeType, "").removePrefix(".")
        if (ext == "bin") {
            ext = when {
                isVideo -> "mp4"
                isImage -> "jpg"
                else -> "bin"
            }
        }
        val prefix = when {
            isVideo -> "video"
            isImage -> "photo"
            else -> "file"
        }
        return "${prefix}_${System.currentTimeMillis()}.$ext"
    }

    private fun guessMimeType(name: String?): String? {
        val ext = name?.substringAfterLast('.', "")?.lowercase() ?: return null
        return when (ext) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "bmp" -> "image/bmp"
            "heic", "heif" -> "image/heic"
            "avif" -> "image/avif"
            "tif", "tiff" -> "image/tiff"
            "mp4" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "3gp" -> "video/3gpp"
            "mov" -> "video/quicktime"
            "m4v" -> "video/mp4"
            "avi" -> "video/x-msvideo"
            "ts" -> "video/mp2t"
            "mpg", "mpeg" -> "video/mpeg"
            "flv" -> "video/x-flv"
            "wmv", "asf" -> "video/x-ms-wmv"
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/mp4"
            "ogg", "oga" -> "audio/ogg"
            "ogv" -> "video/ogg"
            "flac" -> "audio/flac"
            "wav" -> "audio/wav"
            "amr" -> "audio/amr"
            else -> null
        }
    }

    private fun extensionFor(mimeType: String, name: String): String {
        val fromName = name.substringAfterLast('.', "").lowercase()
        if (fromName.length in 1..8 && fromName.all { it.isLetterOrDigit() }) return ".$fromName"
        val fromMime = MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType)
        if (!fromMime.isNullOrEmpty()) return ".$fromMime"
        return when (mimeType) {
            "image/jpeg" -> ".jpg"
            "image/png" -> ".png"
            "image/gif" -> ".gif"
            "image/webp" -> ".webp"
            "image/bmp" -> ".bmp"
            "image/heic", "image/heif" -> ".heic"
            "image/avif" -> ".avif"
            "image/tiff" -> ".tif"
            "video/mp4" -> ".mp4"
            "video/x-matroska" -> ".mkv"
            "video/webm" -> ".webm"
            "video/3gpp" -> ".3gp"
            "video/quicktime" -> ".mov"
            "video/x-msvideo" -> ".avi"
            "video/mp2t" -> ".ts"
            "video/mpeg" -> ".mpg"
            "video/x-flv" -> ".flv"
            "video/x-ms-wmv", "video/x-ms-asf" -> ".wmv"
            "video/ogg" -> ".ogg"
            "audio/mpeg" -> ".mp3"
            "audio/mp4" -> ".m4a"
            "audio/ogg" -> ".ogg"
            "audio/flac" -> ".flac"
            "audio/wav" -> ".wav"
            "audio/amr" -> ".amr"
            else -> ".bin"
        }
    }

    // endregion

    companion object {
        private const val THUMBNAIL_MAX = 512
        private const val MAX_FOLDER_NAME_LENGTH = 40
        private const val MAX_CATEGORY_NAME_LENGTH = 30
        const val TRASH_RETENTION_DAYS = 30
        const val TRASH_RETENTION_MS = TRASH_RETENTION_DAYS * 24L * 60L * 60L * 1000L
        private const val MAX_BACKUP_INDEX_BYTES = 32 * 1024 * 1024
        private const val MAX_BACKUP_THUMB_BYTES = 16 * 1024 * 1024

        @Volatile
        private var instance: VaultRepository? = null

        fun get(context: Context): VaultRepository {
            return instance ?: synchronized(this) {
                instance ?: VaultRepository(context.applicationContext as Application).also { instance = it }
            }
        }
    }
}
