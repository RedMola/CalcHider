package com.redmola.calchider.data

import android.app.Application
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
import com.redmola.calchider.security.CryptoManager
import com.redmola.calchider.util.ImageUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import kotlin.math.max

/**
 * Stores hidden media as encrypted files in app-private storage.
 * Files: files/vault/<id>.enc and files/vault/<id>.thumb.enc. The index is encrypted too.
 */
class VaultRepository private constructor(private val app: Application) {

    private val vaultDir = File(app.filesDir, "vault")
    private val indexFile = File(app.filesDir, "vault_index.enc")
    private val tmpDir = File(app.cacheDir, "vault_tmp")
    private val indexMutex = Mutex()

    private val thumbnailCache = object : LruCache<String, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 1024 / 10).toInt()
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }

    suspend fun loadIndex(): VaultIndex = withContext(Dispatchers.IO) {
        indexMutex.withLock { readIndex() }
    }

    suspend fun loadItems(): List<VaultItem> = withContext(Dispatchers.IO) {
        indexMutex.withLock { readIndex() }.items.sortedByDescending { it.addedAt }
    }

    suspend fun getItem(id: String): VaultItem? = withContext(Dispatchers.IO) {
        indexMutex.withLock { readIndex() }.items.firstOrNull { it.id == id }
    }

    // region Folders and categories

    suspend fun createFolder(name: String): Result<VaultFolder> = withContext(Dispatchers.IO) {
        runCatching {
            val trimmed = name.trim().take(MAX_FOLDER_NAME_LENGTH)
            if (trimmed.isEmpty()) throw IllegalArgumentException("Folder name is empty")
            val folder = VaultFolder(UUID.randomUUID().toString(), trimmed, System.currentTimeMillis())
            indexMutex.withLock {
                val index = readIndex()
                writeIndex(index.copy(folders = index.folders + folder))
            }
            folder
        }
    }

    suspend fun renameFolder(id: String, newName: String) {
        withContext(Dispatchers.IO) {
            val trimmed = newName.trim().take(MAX_FOLDER_NAME_LENGTH)
            if (trimmed.isEmpty()) return@withContext
            indexMutex.withLock {
                val index = readIndex()
                writeIndex(
                    index.copy(
                        folders = index.folders.map { if (it.id == id) it.copy(name = trimmed) else it }
                    )
                )
            }
        }
    }

    suspend fun deleteFolder(id: String) {
        withContext(Dispatchers.IO) {
            indexMutex.withLock {
                val index = readIndex()
                writeIndex(
                    VaultIndex(
                        items = index.items.map { if (it.folderId == id) it.copy(folderId = null) else it },
                        folders = index.folders.filterNot { it.id == id }
                    )
                )
            }
        }
    }

    suspend fun moveItems(ids: Collection<String>, folderId: String?) {
        if (ids.isEmpty()) return
        withContext(Dispatchers.IO) {
            indexMutex.withLock {
                val index = readIndex()
                val target = folderId?.takeIf { id -> index.folders.any { it.id == id } }
                writeIndex(
                    index.copy(
                        items = index.items.map { if (it.id in ids) it.copy(folderId = target) else it }
                    )
                )
            }
        }
    }

    suspend fun updateCategoryFor(ids: Collection<String>, category: String) {
        if (ids.isEmpty()) return
        withContext(Dispatchers.IO) {
            indexMutex.withLock {
                val index = readIndex()
                writeIndex(
                    index.copy(
                        items = index.items.map { if (it.id in ids) it.copy(category = category) else it }
                    )
                )
            }
        }
    }

    suspend fun updateFavorite(ids: Collection<String>, favorite: Boolean) {
        if (ids.isEmpty()) return
        withContext(Dispatchers.IO) {
            indexMutex.withLock {
                val index = readIndex()
                writeIndex(
                    index.copy(
                        items = index.items.map { if (it.id in ids) it.copy(favorite = favorite) else it }
                    )
                )
            }
        }
    }

    suspend fun deleteItems(ids: Collection<String>) {
        if (ids.isEmpty()) return
        withContext(Dispatchers.IO) {
            indexMutex.withLock {
                val index = readIndex()
                writeIndex(index.copy(items = index.items.filterNot { it.id in ids }))
            }
            ids.forEach { id ->
                File(vaultDir, "$id.enc").delete()
                File(vaultDir, "$id.thumb.enc").delete()
                deleteTemps(id)
                thumbnailCache.remove(id)
            }
        }
    }

    // endregion

    suspend fun importUri(
        uri: Uri,
        folderId: String?,
        onProgress: ((copiedBytes: Long, totalBytes: Long) -> Unit)? = null
    ): Result<VaultItem> = withContext(Dispatchers.IO) {
        runCatching { importUriInternal(uri, folderId, onProgress) }
    }

    private suspend fun importUriInternal(
        uri: Uri,
        folderId: String?,
        onProgress: ((Long, Long) -> Unit)?
    ): VaultItem {
        val resolver = app.contentResolver
        val (displayName, declaredSize) = queryNameAndSize(uri)
        val mimeType = resolver.getType(uri) ?: guessMimeType(displayName) ?: "application/octet-stream"
        val isVideo = mimeType.startsWith("video/")
        val isImage = mimeType.startsWith("image/")
        val safeName = sanitizeName(displayName ?: defaultName(isVideo, isImage, mimeType))
        val id = UUID.randomUUID().toString()
        vaultDir.mkdirs()
        val partialFile = File(vaultDir, "$id.part")
        val dataFile = File(vaultDir, "$id.enc")
        val thumbFile = File(vaultDir, "$id.thumb.enc")
        try {
            var importedBytes = 0L
            resolver.openInputStream(uri)?.use { input ->
                FileOutputStream(partialFile).use { output ->
                    importedBytes = CryptoManager.encrypt(input, output) { copied ->
                        onProgress?.invoke(copied, declaredSize)
                    }
                }
            } ?: throw IOException("파일을 읽을 수 없습니다")
            if (!partialFile.renameTo(dataFile)) throw IOException("파일을 저장할 수 없습니다")
            val thumbnail = try {
                createThumbnail(uri, isVideo, isImage)
            } catch (t: Throwable) {
                // A thumbnail is optional. Never fail the import because of it (e.g. out of memory).
                null
            }
            if (thumbnail != null) {
                thumbFile.writeBytes(CryptoManager.encryptBytes(thumbnail))
            }
            val item = VaultItem(
                id = id,
                name = safeName,
                mimeType = mimeType,
                size = if (importedBytes > 0) importedBytes else max(0L, dataFile.length() - FILE_OVERHEAD_BYTES),
                addedAt = System.currentTimeMillis(),
                isVideo = isVideo,
                folderId = null,
                category = MediaCategory.forImport(isVideo, isImage, safeName)
            )
            indexMutex.withLock {
                val index = readIndex()
                val targetFolder = folderId?.takeIf { idToCheck -> index.folders.any { it.id == idToCheck } }
                val stored = item.copy(folderId = targetFolder)
                writeIndex(index.copy(items = index.items + stored))
            }
            return item
        } catch (t: Throwable) {
            partialFile.delete()
            dataFile.delete()
            thumbFile.delete()
            throw t
        }
    }

    suspend fun loadThumbnail(id: String): Bitmap? = withContext(Dispatchers.IO) {
        thumbnailCache.get(id)?.let { return@withContext it }
        val thumbFile = File(vaultDir, "$id.thumb.enc")
        if (!thumbFile.exists()) return@withContext null
        val bitmap = runCatching {
            val bytes = CryptoManager.decryptBytes(thumbFile.readBytes())
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        }.getOrNull() ?: return@withContext null
        thumbnailCache.put(id, bitmap)
        bitmap
    }

    suspend fun decryptToTemp(item: VaultItem): File = withContext(Dispatchers.IO) {
        val dataFile = File(vaultDir, "${item.id}.enc")
        if (!dataFile.exists()) throw IOException("파일을 찾을 수 없습니다")
        deleteTemps(item.id)
        decryptToFile(item.id, dataFile, tmpDir, extensionFor(item.mimeType, item.name))
    }

    suspend fun delete(item: VaultItem) {
        deleteItems(listOf(item.id))
    }

    suspend fun exportToGallery(item: VaultItem): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val temp = decryptToTemp(item)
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
        tmpDir.deleteRecursively()
        vaultDir.listFiles()?.filter { it.name.endsWith(".part") }?.forEach { it.delete() }
    }

    private fun deleteTemps(id: String) {
        tmpDir.listFiles()?.filter { it.name.startsWith(id) }?.forEach { it.delete() }
    }

    // region Index persistence

    private fun readIndex(): VaultIndex {
        if (!indexFile.exists()) return VaultIndex()
        return runCatching {
            val json = String(CryptoManager.decryptBytes(indexFile.readBytes()), Charsets.UTF_8).trim()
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
                folders.add(
                    VaultFolder(
                        id = obj.getString("id"),
                        name = obj.getString("name"),
                        createdAt = obj.optLong("createdAt")
                    )
                )
            }
            VaultIndex(items = items, folders = folders.sortedBy { it.createdAt })
        }.getOrDefault(VaultIndex())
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
                    favorite = obj.optBoolean("favorite")
                )
            )
        }
        return items
    }

    private fun writeIndex(index: VaultIndex) {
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
        val root = JSONObject().apply {
            put("items", itemsArray)
            put("folders", foldersArray)
        }
        val bytes = CryptoManager.encryptBytes(root.toString().toByteArray(Charsets.UTF_8))
        val temp = File(app.filesDir, "vault_index.tmp")
        temp.writeBytes(bytes)
        if (!temp.renameTo(indexFile)) {
            indexFile.writeBytes(bytes)
            temp.delete()
        }
    }

    // endregion

    private fun decryptToFile(id: String, dataFile: File, targetDir: File, extension: String): File {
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
        return cleaned.ifEmpty { "media" }.take(120)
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
            "mp4" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "3gp" -> "video/3gpp"
            "mov" -> "video/quicktime"
            "m4v" -> "video/mp4"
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
            "video/mp4" -> ".mp4"
            "video/x-matroska" -> ".mkv"
            "video/webm" -> ".webm"
            "video/3gpp" -> ".3gp"
            "video/quicktime" -> ".mov"
            else -> ".bin"
        }
    }

    companion object {
        private const val THUMBNAIL_MAX = 512
        // V2 file header: magic(4) + wrapIv(12) + wrappedKey(48) + dataIv(12) + GCM tag(16)
        private const val FILE_OVERHEAD_BYTES = 4L + 12L + 48L + 12L + 16L
        private const val MAX_FOLDER_NAME_LENGTH = 40

        @Volatile
        private var instance: VaultRepository? = null

        fun get(context: Context): VaultRepository {
            return instance ?: synchronized(this) {
                instance ?: VaultRepository(context.applicationContext as Application).also { instance = it }
            }
        }
    }
}
