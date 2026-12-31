package com.redmola.calchider.vault

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.drawable.Animatable
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.media.AudioManager
import android.media.MediaDataSource
import android.media.MediaPlayer
import android.os.Build
import android.os.Bundle
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.MediaController
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.redmola.calchider.CalculatorActivity
import com.redmola.calchider.R
import com.redmola.calchider.data.VaultItem
import com.redmola.calchider.data.VaultRepository
import com.redmola.calchider.databinding.ActivityViewerBinding
import com.redmola.calchider.security.VaultRandomReader
import com.redmola.calchider.security.VaultSession
import com.redmola.calchider.ui.MovieDrawable
import com.redmola.calchider.util.ImageUtils
import com.redmola.calchider.util.MediaSniffer
import com.redmola.calchider.util.ShareHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

class ViewerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityViewerBinding
    private lateinit var repository: VaultRepository
    private lateinit var playbackPrefs: SharedPreferences
    private var item: VaultItem? = null
    private var tempFile: File? = null
    private var itemIds = ArrayList<String>()
    private var currentIndex = -1
    private var loadJob: Job? = null
    private var imageJob: Job? = null
    private var slideshowJob: Job? = null
    private var slideshow = false
    private var currentIsImage = false
    private var animatedDrawable: Animatable? = null
    private var playbackWatchdog: Job? = null
    private var mediaPlayer: MediaPlayer? = null
    private var mediaController: MediaController? = null
    private var playbackSpeed = 1f
    private var gestureStartY = 0f
    private var gestureBaseBrightness = 0.5f
    private var gestureBaseVolume = 0
    private var gestureChangesBrightness = false
    private var pendingExport: VaultItem? = null

    private val writePermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        VaultSession.exitExternalFlow()
        val target = pendingExport
        pendingExport = null
        if (granted && target != null) {
            exportItem(target)
        } else if (!granted) {
            Toast.makeText(this, R.string.export_permission_denied, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!VaultSession.isUnlocked) {
            redirectToCalculator()
            return
        }
        window.setFlags(
            WindowManager.LayoutParams.FLAG_SECURE,
            WindowManager.LayoutParams.FLAG_SECURE
        )
        binding = ActivityViewerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        repository = VaultRepository.get(this)
        playbackPrefs = getSharedPreferences(PREFS_PLAYBACK, Context.MODE_PRIVATE)

        binding.viewerToolbar.setNavigationOnClickListener { finish() }
        binding.viewerToolbar.inflateMenu(R.menu.menu_viewer)
        binding.viewerToolbar.setOnMenuItemClickListener { menuItem ->
            val current = item
            when (menuItem.itemId) {
                R.id.action_speed -> {
                    showSpeedDialog()
                    true
                }
                R.id.action_favorite -> {
                    toggleFavorite()
                    true
                }
                R.id.action_share -> {
                    if (current != null) shareItem(current)
                    true
                }
                R.id.action_slideshow -> {
                    toggleSlideshow()
                    true
                }
                R.id.action_export -> {
                    if (current != null) requestExport(current)
                    true
                }
                R.id.action_delete -> {
                    if (current != null) confirmDelete(current)
                    true
                }
                else -> false
            }
        }
        binding.prevButton.setOnClickListener {
            stopSlideshow()
            navigate(-1)
        }
        binding.nextButton.setOnClickListener {
            stopSlideshow()
            navigate(1)
        }
        binding.imageView.onHorizontalFling = { direction ->
            if (itemIds.size > 1) {
                stopSlideshow()
                navigate(direction)
            }
        }
        binding.videoView.setOnTouchListener { _, event ->
            handlePlaybackGesture(event)
            true
        }

        val startId = intent.getStringExtra(EXTRA_ITEM_ID)
        val passedIds = intent.getStringArrayListExtra(EXTRA_ITEM_IDS).orEmpty()
        itemIds = ArrayList(passedIds.distinct())
        if (startId != null && startId !in itemIds) itemIds.add(startId)
        val startIndex = if (startId != null) itemIds.indexOf(startId) else -1
        if (startIndex < 0) {
            finish()
            return
        }
        updateSlideshowMenu()
        showAt(startIndex)
    }

    override fun onStart() {
        super.onStart()
        if (!VaultSession.isUnlocked) redirectToCalculator()
    }

    override fun onResume() {
        super.onResume()
        // The external-flow guard is reset in the permission launcher callback, not here:
        // onResume can run while a system screen is about to come to the foreground.
        if (currentIsImage) animatedDrawable?.start()
        if (slideshow && currentIsImage) scheduleSlideshow()
    }

    override fun onStop() {
        super.onStop()
        if (::binding.isInitialized) {
            saveVideoPosition()
            slideshowJob?.cancel()
            slideshowJob = null
            animatedDrawable?.stop()
            binding.videoView.pause()
            mediaController?.hide()
        }
    }

    override fun onPause() {
        // Hide the floating playback controls before the activity window goes away.
        mediaController?.hide()
        super.onPause()
    }

    override fun onDestroy() {
        // Release the player and hide the controller window before the activity window goes.
        loadJob?.cancel()
        imageJob?.cancel()
        slideshowJob?.cancel()
        if (::binding.isInitialized) binding.videoView.stopPlayback()
        tempFile?.delete()
        tempFile = null
        super.onDestroy()
    }

    private fun showAt(index: Int) {
        if (index !in itemIds.indices) return
        clearMedia()
        currentIndex = index
        val itemId = itemIds[index]
        binding.progressBar.isVisible = true
        updateNavButtons()
        loadJob = lifecycleScope.launch {
            val found = repository.getItem(itemId)
            if (found == null) {
                Toast.makeText(this@ViewerActivity, R.string.vault_file_missing, Toast.LENGTH_SHORT).show()
                val removed = itemIds.indexOf(itemId)
                if (removed >= 0) itemIds.removeAt(removed)
                if (itemIds.isEmpty()) {
                    finish()
                } else {
                    showAt(removed.coerceIn(0, itemIds.size - 1))
                }
                return@launch
            }
            item = found
            binding.viewerToolbar.title = found.name
            updateFavoriteMenu(found)
            val storedMime = found.mimeType.lowercase(Locale.US)
            // New (V3) files can be read at any byte position: video and audio play straight
            // from the encrypted file, instead of decrypting a full temp copy first.
            val streamReader = withContext(Dispatchers.IO) { repository.openStreamReader(found) }
            if (streamReader != null) {
                var handedOff = false
                try {
                    val actualMime = withContext(Dispatchers.IO) { sniffReaderMime(streamReader) }
                    val effectiveMime = resolveMime(actualMime, storedMime, found)
                    when {
                        effectiveMime == null -> {
                            stopSlideshow()
                            showUnsupported(R.string.viewer_unsupported, actualMime ?: storedMime)
                        }
                        effectiveMime.startsWith("image/") -> openDecrypted(found, effectiveMime, actualMime)
                        else -> {
                            stopSlideshow()
                            handedOff = true
                            showPlayback(found, effectiveMime, VaultMediaDataSource(streamReader), null)
                        }
                    }
                } finally {
                    if (!handedOff) runCatching { streamReader.close() }
                }
            } else {
                // Older V1/V2 vault files are encrypted as one piece and must be fully
                // decrypted before they can be read, so fall back to a temp copy.
                openDecrypted(found, null, null)
            }
        }
    }

    /** Decrypts the item to a temp file and shows it (images, and legacy V1/V2 files). */
    private suspend fun openDecrypted(found: VaultItem, knownMime: String?, knownActualMime: String?) {
        val file = runCatching { repository.decryptToTemp(found) }.getOrNull()
        if (file == null) {
            stopSlideshow()
            showUnsupported(R.string.vault_load_failed, found.mimeType)
            return
        }
        tempFile = file
        // Trust the file contents over the stored type: files moved from other apps
        // may carry a wrong or missing extension/mime. Older imports also may not
        // have been sniffed, so this makes them open without re-importing.
        val actualMime = knownActualMime ?: withContext(Dispatchers.IO) { sniffFileMime(file) }
        val storedMime = found.mimeType.lowercase(Locale.US)
        val effectiveMime = knownMime ?: resolveMime(actualMime, storedMime, found)
        val playableFile = withContext(Dispatchers.IO) { renameTempForMime(file, actualMime) }
        when {
            effectiveMime == null -> {
                stopSlideshow()
                showUnsupported(R.string.viewer_unsupported, actualMime ?: storedMime)
            }
            effectiveMime.startsWith("image/") -> showImage(playableFile, effectiveMime)
            else -> {
                stopSlideshow()
                showPlayback(found, effectiveMime, null, playableFile)
            }
        }
    }

    private fun resolveMime(actualMime: String?, storedMime: String, found: VaultItem): String? =
        actualMime ?: when {
            found.isVideo -> "video/*"
            storedMime.startsWith("image/") || storedMime.startsWith("video/") ||
                storedMime.startsWith("audio/") -> storedMime
            else -> null
        }

    /** Sniffs the real type from the first bytes read out of the encrypted file. */
    private fun sniffReaderMime(reader: VaultRandomReader): String? = runCatching {
        val header = ByteArray(MediaSniffer.HEADER_BYTES)
        var total = 0
        while (total < header.size) {
            val read = reader.read(total.toLong(), header, total, header.size - total)
            if (read <= 0) break
            total += read
        }
        if (total == 0) null else MediaSniffer.sniffMime(header.copyOf(total))
    }.getOrNull()

    private fun sniffFileMime(file: File): String? = runCatching {
        file.inputStream().use { input -> MediaSniffer.sniffStream(input) }
    }.getOrNull()

    /**
     * Gives the temp file an extension that matches its real content. Some parsers pick a
     * container by extension, and older imports from other apps may still end in ".bin".
     */
    private fun renameTempForMime(file: File, mime: String?): File {
        val ext = mime?.let { MediaSniffer.extensionFor(it) } ?: return file
        if (file.extension.equals(ext, ignoreCase = true)) return file
        val target = File(file.parentFile, "${file.nameWithoutExtension}.$ext")
        if (target.exists()) target.delete()
        if (!runCatching { file.renameTo(target) }.getOrDefault(false)) return file
        tempFile = target
        return target
    }

    /** Short description of the detected format, shown on error screens to aid reporting. */
    private fun formatLabel(mime: String?): String {
        val base = mime?.substringBefore(';')?.trim()?.lowercase(Locale.US).orEmpty()
        if (base.isNotEmpty() && base != "application/octet-stream" && base != "*/*") {
            val kind = when {
                base.startsWith("image/") -> "사진"
                base.startsWith("video/") -> "동영상"
                base.startsWith("audio/") -> "오디오"
                else -> "파일"
            }
            return "$kind · $base"
        }
        val ext = item?.name?.substringAfterLast('.', "")?.lowercase(Locale.US).orEmpty()
        return if (ext.isNotEmpty()) "알 수 없는 형식 (확장자 .$ext)" else "알 수 없는 형식"
    }

    private fun showUnsupported(messageRes: Int, mime: String?) {
        currentIsImage = false
        binding.imageView.isVisible = false
        binding.videoView.isVisible = false
        val detail = getString(R.string.viewer_format_detail, formatLabel(mime))
        binding.unsupportedView.text = getString(messageRes) + "\n\n" + detail
        binding.unsupportedView.isVisible = true
        binding.progressBar.isVisible = false
    }

    private fun clearMedia() {
        saveVideoPosition()
        loadJob?.cancel()
        loadJob = null
        imageJob?.cancel()
        imageJob = null
        slideshowJob?.cancel()
        slideshowJob = null
        playbackWatchdog?.cancel()
        playbackWatchdog = null
        mediaPlayer = null
        mediaController = null
        currentIsImage = false
        animatedDrawable?.stop()
        animatedDrawable = null
        binding.progressBar.isVisible = false
        binding.videoView.stopPlayback()
        binding.videoView.isVisible = false
        binding.imageView.setImageDrawable(null)
        binding.imageView.isVisible = false
        binding.unsupportedView.isVisible = false
        tempFile?.delete()
        tempFile = null
        item = null
    }

    private fun showImage(file: File, mime: String) {
        val animated = isAnimatedType(mime, item?.name)
        imageJob = lifecycleScope.launch {
            binding.progressBar.isVisible = true
            val loaded: Any? = withContext(Dispatchers.IO) {
                if (animated) loadAnimatedImage(file) ?: loadViewerBitmap(file) else loadViewerBitmap(file)
            }
            binding.progressBar.isVisible = false
            when (loaded) {
                is Bitmap -> {
                    binding.imageView.setImageBitmap(loaded)
                    binding.imageView.isVisible = true
                }
                is Drawable -> {
                    binding.imageView.setImageDrawable(loaded)
                    binding.imageView.isVisible = true
                    if (loaded is Animatable) {
                        animatedDrawable = loaded
                        loaded.start()
                    }
                }
                else -> {
                    stopSlideshow()
                    showUnsupported(R.string.viewer_image_failed, mime)
                    return@launch
                }
            }
            currentIsImage = true
            scheduleSlideshow()
        }
    }

    private fun isAnimatedType(mime: String, name: String?): Boolean {
        val lowerMime = mime.lowercase(Locale.US)
        val lowerName = name?.lowercase(Locale.US).orEmpty()
        return lowerMime == "image/gif" || lowerMime == "image/webp" ||
            lowerName.endsWith(".gif") || lowerName.endsWith(".webp")
    }

    /**
     * Decodes GIF and WebP images as animated drawables so they keep playing.
     * Android 9+ uses ImageDecoder; Android 8-9 uses Movie for GIFs.
     */
    private fun loadAnimatedImage(file: File): Drawable? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            for (dimension in intArrayOf(ANIMATED_IMAGE_MAX, 640, 400)) {
                val drawable = runCatching { decodeAnimated(file, dimension) }.getOrNull()
                if (drawable != null) return drawable
            }
            return null
        }
        return runCatching { MovieDrawable.fromFile(file, ANIMATED_IMAGE_MAX) }.getOrNull()
    }

    /** Decodes at up to [maxDimension] px with a software bitmap (needed by animated images). */
    @RequiresApi(Build.VERSION_CODES.P)
    private fun scaledDecoderListener(maxDimension: Int) =
        ImageDecoder.OnHeaderDecodedListener { decoder, info, _ ->
            val width = info.size.width
            val height = info.size.height
            val longest = maxOf(width, height)
            if (longest > maxDimension && longest > 0) {
                val ratio = maxDimension.toFloat() / longest
                decoder.setTargetSize(
                    (width * ratio).toInt().coerceAtLeast(1),
                    (height * ratio).toInt().coerceAtLeast(1)
                )
            }
            decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE)
        }

    @RequiresApi(Build.VERSION_CODES.P)
    private fun decodeAnimated(file: File, maxDimension: Int): Drawable? {
        val source = ImageDecoder.createSource(file)
        val drawable = ImageDecoder.decodeDrawable(source, scaledDecoderListener(maxDimension)) ?: return null
        if (drawable is AnimatedImageDrawable) {
            drawable.repeatCount = AnimatedImageDrawable.REPEAT_INFINITE
        }
        return drawable
    }

    /**
     * Decodes an image for the screen. If memory runs out (very large photos), retries with
     * a smaller size instead of crashing or showing "Failed to allocate".
     */
    private fun loadViewerBitmap(file: File): Bitmap? {
        val attempts = intArrayOf(viewerMaxDimension(), 1024, 640)
        for (dimension in attempts) {
            try {
                val decoded = ImageUtils.decodeSampled(file, dimension)
                if (decoded != null) {
                    val rotated = ImageUtils.applyExifRotation(file, decoded)
                    if (rotated !== decoded) decoded.recycle()
                    return rotated
                }
            } catch (t: Throwable) {
                // Try again with a smaller bitmap.
            }
            // BitmapFactory cannot read every format (for example HEIF/AVIF on newer
            // Android). ImageDecoder handles those and rotates EXIF by itself.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val viaDecoder = runCatching { decodeWithImageDecoder(file, dimension) }.getOrNull()
                if (viaDecoder != null) return viaDecoder
            }
        }
        return null
    }

    @RequiresApi(Build.VERSION_CODES.P)
    private fun decodeWithImageDecoder(file: File, maxDimension: Int): Bitmap? {
        val source = ImageDecoder.createSource(file)
        return ImageDecoder.decodeBitmap(source, scaledDecoderListener(maxDimension))
    }

    private fun viewerMaxDimension(): Int {
        val maxMemoryMb = (Runtime.getRuntime().maxMemory() / (1024 * 1024)).toInt()
        return when {
            maxMemoryMb >= 256 -> 2048
            maxMemoryMb >= 160 -> 1536
            else -> 1024
        }
    }

    /**
     * Plays videos and audio files through VaultPlayerView (audio plays with a black picture).
     * With a [source], the player reads straight from the encrypted vault file; otherwise it
     * plays the decrypted [tempSource] file.
     */
    private fun showPlayback(
        vaultItem: VaultItem,
        mime: String,
        source: MediaDataSource?,
        tempSource: File?
    ) {
        currentIsImage = false
        binding.imageView.isVisible = false
        binding.videoView.isVisible = true
        val controller = MediaController(this)
        controller.setAnchorView(binding.videoView)
        binding.videoView.setMediaController(controller)
        mediaController = controller
        binding.videoView.setOnPreparedListener { player: MediaPlayer ->
            playbackWatchdog?.cancel()
            playbackWatchdog = null
            mediaPlayer = player
            binding.progressBar.isVisible = false
            runCatching { player.setVideoScalingMode(MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT) }
            if (playbackSpeed != 1f) applyPlaybackSpeed()
            // Resume where the user stopped last time.
            val saved = playbackPrefs.getLong(vaultItem.id, 0L)
            val duration = runCatching { player.duration }.getOrDefault(0)
            if (saved > 1000L && (duration <= 0 || saved < duration - 1500L)) {
                runCatching { binding.videoView.seekTo(saved.toInt()) }
            }
            binding.videoView.start()
            controller.show(3000)
        }
        binding.videoView.setOnCompletionListener {
            playbackPrefs.edit().remove(vaultItem.id).apply()
        }
        binding.videoView.setOnErrorListener { _, _, _ ->
            // Some codecs cannot be decoded on every device. Keep the viewer open so
            // the user can swipe or tap to another file or export this one.
            playbackWatchdog?.cancel()
            playbackWatchdog = null
            mediaPlayer = null
            binding.videoView.isVisible = false
            showUnsupported(R.string.playback_failed, mime)
            true
        }
        // Do not spin forever if the device neither prepares nor reports an error.
        playbackWatchdog?.cancel()
        playbackWatchdog = lifecycleScope.launch {
            delay(PLAYBACK_TIMEOUT_MS)
            playbackWatchdog = null
            runCatching { binding.videoView.stopPlayback() }
            binding.videoView.isVisible = false
            showUnsupported(R.string.playback_failed, mime)
        }
        if (source != null) {
            binding.videoView.setDataSource(source)
        } else if (tempSource != null) {
            binding.videoView.setVideoPath(tempSource.absolutePath)
        }
    }

    private fun showSpeedDialog() {
        if (!binding.videoView.isVisible || currentIsImage) return
        val speeds = floatArrayOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)
        val labels = speeds.map { getString(R.string.speed_format, formatSpeed(it)) }.toTypedArray()
        val checked = speeds.indexOfFirst { it == playbackSpeed }.coerceAtLeast(0)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.action_speed)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                dialog.dismiss()
                playbackSpeed = speeds[which]
                applyPlaybackSpeed()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun formatSpeed(speed: Float): String =
        if (speed == speed.toInt().toFloat()) speed.toInt().toString() else speed.toString()

    private fun applyPlaybackSpeed() {
        val player = mediaPlayer ?: return
        runCatching {
            val params = player.playbackParams
            params.speed = playbackSpeed
            params.pitch = 1f
            player.playbackParams = params
        }
    }

    /** Vertical drag on the video: left half changes brightness, right half changes volume. */
    private fun handlePlaybackGesture(event: MotionEvent) {
        if (!binding.videoView.isVisible || currentIsImage) return
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                gestureStartY = event.y
                gestureChangesBrightness = event.x < binding.videoView.width / 2f
                val attrs = window.attributes
                gestureBaseBrightness = if (attrs.screenBrightness > 0f) attrs.screenBrightness else 0.5f
                val audio = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                gestureBaseVolume = audio?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 0
            }
            MotionEvent.ACTION_UP -> mediaController?.show(3000)
            MotionEvent.ACTION_MOVE -> {
                val height = binding.videoView.height.coerceAtLeast(1)
                val delta = (gestureStartY - event.y) / height
                if (kotlin.math.abs(delta) < 0.01f) return
                if (gestureChangesBrightness) {
                    val value = (gestureBaseBrightness + delta).coerceIn(0.01f, 1f)
                    window.attributes = window.attributes.apply { screenBrightness = value }
                    Toast.makeText(
                        this,
                        getString(R.string.playback_brightness, (value * 100).toInt()),
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    val audio = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
                    val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                    val target = (gestureBaseVolume + delta * max).toInt().coerceIn(0, max)
                    runCatching { audio.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0) }
                    Toast.makeText(
                        this,
                        getString(R.string.playback_volume, (target * 100) / max),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private fun saveVideoPosition() {
        val current = item ?: return
        if (!current.isVideo) return
        runCatching {
            val position = binding.videoView.getCurrentPosition()
            val duration = binding.videoView.getDuration()
            if (position > 0) {
                if (duration > 0 && position >= duration - 2000) {
                    playbackPrefs.edit().remove(current.id).apply()
                } else {
                    playbackPrefs.edit().putLong(current.id, position.toLong()).apply()
                }
            }
        }
    }

    private fun scheduleSlideshow() {
        slideshowJob?.cancel()
        slideshowJob = null
        if (!slideshow || !currentIsImage) return
        slideshowJob = lifecycleScope.launch {
            delay(SLIDESHOW_DELAY_MS)
            if (!slideshow) return@launch
            if (currentIsImage && currentIndex < itemIds.size - 1) {
                showAt(currentIndex + 1)
            } else {
                stopSlideshow()
            }
        }
    }

    private fun toggleSlideshow() {
        if (slideshow) {
            stopSlideshow()
            return
        }
        slideshow = true
        updateSlideshowMenu()
        if (currentIsImage) scheduleSlideshow()
    }

    private fun stopSlideshow() {
        if (!slideshow) return
        slideshow = false
        slideshowJob?.cancel()
        slideshowJob = null
        updateSlideshowMenu()
    }

    private fun updateSlideshowMenu() {
        if (!::binding.isInitialized) return
        binding.viewerToolbar.menu.findItem(R.id.action_slideshow)?.setTitle(
            if (slideshow) R.string.action_slideshow_stop else R.string.action_slideshow_start
        )
    }

    private fun updateNavButtons() {
        val multiple = itemIds.size > 1
        binding.prevButton.isVisible = multiple
        binding.nextButton.isVisible = multiple
        binding.prevButton.isEnabled = currentIndex > 0
        binding.nextButton.isEnabled = currentIndex < itemIds.size - 1
        binding.prevButton.alpha = if (binding.prevButton.isEnabled) 1f else 0.35f
        binding.nextButton.alpha = if (binding.nextButton.isEnabled) 1f else 0.35f
        binding.imageView.onHorizontalFling = if (multiple) { direction ->
            stopSlideshow()
            navigate(direction)
        } else {
            null
        }
    }

    private fun navigate(delta: Int) {
        val target = currentIndex + delta
        if (target in itemIds.indices) showAt(target)
    }

    private fun toggleFavorite() {
        val current = item ?: return
        val next = !current.favorite
        lifecycleScope.launch {
            repository.updateFavorite(listOf(current.id), next)
            val updated = current.copy(favorite = next)
            item = updated
            updateFavoriteMenu(updated)
            val message = if (next) R.string.item_favorite_added else R.string.item_favorite_removed
            Toast.makeText(this@ViewerActivity, message, Toast.LENGTH_SHORT).show()
        }
    }

    private fun updateFavoriteMenu(vaultItem: VaultItem) {
        binding.viewerToolbar.menu.findItem(R.id.action_favorite)?.setTitle(
            if (vaultItem.favorite) R.string.action_unfavorite else R.string.action_favorite
        )
    }

    private fun shareItem(vaultItem: VaultItem) {
        lifecycleScope.launch {
            val result = repository.prepareShare(listOf(vaultItem))
            val files = result.getOrNull()
            if (files.isNullOrEmpty()) {
                Toast.makeText(this@ViewerActivity, R.string.share_failed, Toast.LENGTH_SHORT).show()
            } else {
                ShareHelper.share(this@ViewerActivity, files)
            }
        }
    }

    private fun requestExport(vaultItem: VaultItem) {
        val hasPermission = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED
        if (hasPermission) {
            exportItem(vaultItem)
        } else {
            pendingExport = vaultItem
            VaultSession.enterExternalFlow()
            runCatching { writePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE) }
                .onFailure {
                    pendingExport = null
                    VaultSession.exitExternalFlow()
                }
        }
    }

    private fun exportItem(vaultItem: VaultItem) {
        lifecycleScope.launch {
            val result = repository.exportToGallery(vaultItem)
            val message = if (result.isSuccess) R.string.export_ok else R.string.export_failed
            Toast.makeText(this@ViewerActivity, message, Toast.LENGTH_SHORT).show()
        }
    }

    private fun confirmDelete(vaultItem: VaultItem) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.vault_delete_title)
            .setMessage(getString(R.string.vault_trash_message, vaultItem.name))
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.trash_move) { _, _ ->
                lifecycleScope.launch {
                    repository.moveToTrash(listOf(vaultItem.id))
                    Toast.makeText(this@ViewerActivity, R.string.trashed, Toast.LENGTH_SHORT).show()
                    val removedIndex = itemIds.indexOf(vaultItem.id)
                    if (removedIndex >= 0) itemIds.removeAt(removedIndex)
                    if (itemIds.isEmpty()) {
                        finish()
                    } else {
                        stopSlideshow()
                        showAt(removedIndex.coerceIn(0, itemIds.size - 1))
                    }
                }
            }
            .show()
    }

    private fun redirectToCalculator() {
        startActivity(
            Intent(this, CalculatorActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        )
        finish()
    }

    companion object {
        const val EXTRA_ITEM_ID = "item_id"
        const val EXTRA_ITEM_IDS = "item_ids"
        private const val PREFS_PLAYBACK = "vault_playback"
        private const val SLIDESHOW_DELAY_MS = 3000L
        private const val ANIMATED_IMAGE_MAX = 1024
        private const val PLAYBACK_TIMEOUT_MS = 15_000L
    }
}
