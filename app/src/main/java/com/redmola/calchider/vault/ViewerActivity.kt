package com.redmola.calchider.vault

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.widget.MediaController
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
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
import com.redmola.calchider.security.VaultSession
import com.redmola.calchider.util.ImageUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class ViewerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityViewerBinding
    private lateinit var repository: VaultRepository
    private var item: VaultItem? = null
    private var tempFile: File? = null
    private var loadJob: Job? = null
    private var pendingExport: VaultItem? = null

    private val writePermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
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

        binding.viewerToolbar.setNavigationOnClickListener { finish() }
        binding.viewerToolbar.inflateMenu(R.menu.menu_viewer)
        binding.viewerToolbar.setOnMenuItemClickListener { menuItem ->
            val current = item
            when (menuItem.itemId) {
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

        val itemId = intent.getStringExtra(EXTRA_ITEM_ID)
        if (itemId == null) {
            finish()
            return
        }
        loadItem(itemId)
    }

    override fun onStart() {
        super.onStart()
        if (!VaultSession.isUnlocked) redirectToCalculator()
    }

    override fun onResume() {
        super.onResume()
        VaultSession.exitExternalFlow()
    }

    override fun onStop() {
        super.onStop()
        if (::binding.isInitialized) binding.videoView.pause()
    }

    override fun onDestroy() {
        super.onDestroy()
        loadJob?.cancel()
        if (::binding.isInitialized) binding.videoView.stopPlayback()
        tempFile?.delete()
        tempFile = null
    }

    private fun loadItem(itemId: String) {
        binding.progressBar.isVisible = true
        loadJob = lifecycleScope.launch {
            val found = repository.getItem(itemId)
            if (found == null) {
                Toast.makeText(this@ViewerActivity, R.string.vault_file_missing, Toast.LENGTH_SHORT).show()
                finish()
                return@launch
            }
            item = found
            binding.viewerToolbar.title = found.name
            val file = runCatching { repository.decryptToTemp(found) }.getOrNull()
            if (file == null) {
                Toast.makeText(this@ViewerActivity, R.string.vault_load_failed, Toast.LENGTH_SHORT).show()
                finish()
                return@launch
            }
            tempFile = file
            if (found.isVideo) {
                showVideo(file)
            } else {
                showImage(file)
            }
            binding.progressBar.isVisible = false
        }
    }

    private fun showImage(file: File) {
        showImageJob = lifecycleScope.launch {
            binding.progressBar.isVisible = true
            val bitmap = withContext(Dispatchers.IO) {
                ImageUtils.decodeSampled(file, MAX_IMAGE_DIMENSION)?.let {
                    ImageUtils.applyExifRotation(file, it)
                }
            }
            binding.progressBar.isVisible = false
            if (bitmap == null) {
                Toast.makeText(this@ViewerActivity, R.string.vault_load_failed, Toast.LENGTH_SHORT).show()
                finish()
                return@launch
            }
            binding.imageView.setImageBitmap(bitmap)
            binding.imageView.isVisible = true
        }
    }

    private var showImageJob: Job? = null

    private fun showVideo(file: File) {
        binding.imageView.isVisible = false
        binding.videoView.isVisible = true
        val controller = MediaController(this)
        controller.setAnchorView(binding.videoView)
        binding.videoView.setMediaController(controller)
        binding.videoView.setVideoPath(file.absolutePath)
        binding.videoView.setOnPreparedListener { player: MediaPlayer ->
            binding.progressBar.isVisible = false
            player.setVideoScalingMode(MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT)
            binding.videoView.start()
            controller.show(0)
        }
        binding.videoView.setOnErrorListener { _, _, _ ->
            Toast.makeText(this, R.string.vault_load_failed, Toast.LENGTH_SHORT).show()
            finish()
            true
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
            writePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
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
            .setMessage(getString(R.string.vault_delete_message, vaultItem.name))
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.delete) { _, _ ->
                lifecycleScope.launch {
                    repository.delete(vaultItem)
                    Toast.makeText(this@ViewerActivity, R.string.vault_deleted, Toast.LENGTH_SHORT).show()
                    finish()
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
        private const val MAX_IMAGE_DIMENSION = 2048
    }
}
