package com.redmola.calchider.vault

import android.content.ContentUris
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.redmola.calchider.R
import com.redmola.calchider.databinding.ActivityPickerBinding
import com.redmola.calchider.security.VaultSession
import com.redmola.calchider.ui.GridSpacingDecoration
import com.redmola.calchider.ui.PickerAdapter
import com.redmola.calchider.ui.PickerItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * In-app gallery that lists photos and videos from MediaStore.
 * The overflow menu asks [VaultActivity] to open the system file picker or
 * folder picker itself, so that URI access grants stay valid during import.
 */
class PickerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPickerBinding
    private lateinit var adapter: PickerAdapter
    private val selected = LinkedHashSet<Uri>()
    private val items = ArrayList<PickerItem>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!VaultSession.isUnlocked) {
            finish()
            return
        }
        window.setFlags(
            WindowManager.LayoutParams.FLAG_SECURE,
            WindowManager.LayoutParams.FLAG_SECURE
        )
        binding = ActivityPickerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        adapter = PickerAdapter(
            contentResolver = contentResolver,
            isSelected = { item -> selected.contains(item.uri) },
            onClick = { item -> toggleSelection(item) }
        )
        binding.recyclerView.layoutManager = GridLayoutManager(this, GRID_COLUMNS)
        binding.recyclerView.adapter = adapter
        binding.recyclerView.addItemDecoration(
            GridSpacingDecoration(resources.getDimensionPixelSize(R.dimen.grid_spacing))
        )
        binding.toolbar.setNavigationOnClickListener { finish() }
        binding.toolbar.inflateMenu(R.menu.menu_picker)
        binding.toolbar.setOnMenuItemClickListener { menuItem ->
            when (menuItem.itemId) {
                R.id.action_pick_files -> {
                    sendRequest(REQUEST_FILES)
                    true
                }
                R.id.action_pick_folder -> {
                    sendRequest(REQUEST_FOLDER)
                    true
                }
                R.id.action_migrate -> {
                    showMigrateDialog()
                    true
                }
                else -> false
            }
        }
        binding.confirmButton.setOnClickListener { confirmSelection() }
        updateConfirmButton()
        loadMedia()
    }

    override fun onStart() {
        super.onStart()
        if (!VaultSession.isUnlocked) finish()
    }

    private fun loadMedia() {
        binding.progressBar.isVisible = true
        lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) { queryMedia() }
            items.clear()
            items.addAll(loaded)
            adapter.submit(items)
            binding.progressBar.isVisible = false
            binding.emptyView.isVisible = items.isEmpty()
            binding.recyclerView.isVisible = items.isNotEmpty()
        }
    }

    private fun queryMedia(): List<PickerItem> {
        val result = ArrayList<PickerItem>()
        queryImages(result)
        queryVideos(result)
        result.sortByDescending { it.dateAdded }
        return result
    }

    private fun queryImages(result: MutableList<PickerItem>) {
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.DATE_ADDED
        )
        runCatching {
            contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                null,
                null,
                "${MediaStore.Images.Media.DATE_ADDED} DESC"
            )?.use { cursor ->
                val idColumn = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                val nameColumn = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
                val dateColumn = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED)
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idColumn)
                    result.add(
                        PickerItem(
                            uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id),
                            id = id,
                            isVideo = false,
                            name = cursor.getString(nameColumn) ?: "image",
                            dateAdded = cursor.getLong(dateColumn)
                        )
                    )
                }
            }
        }
    }

    private fun queryVideos(result: MutableList<PickerItem>) {
        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.DATE_ADDED
        )
        runCatching {
            contentResolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                projection,
                null,
                null,
                "${MediaStore.Video.Media.DATE_ADDED} DESC"
            )?.use { cursor ->
                val idColumn = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                val nameColumn = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                val dateColumn = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_ADDED)
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idColumn)
                    result.add(
                        PickerItem(
                            uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id),
                            id = id,
                            isVideo = true,
                            name = cursor.getString(nameColumn) ?: "video",
                            dateAdded = cursor.getLong(dateColumn)
                        )
                    )
                }
            }
        }
    }

    private fun toggleSelection(item: PickerItem) {
        if (!selected.remove(item.uri)) selected.add(item.uri)
        val index = items.indexOf(item)
        if (index >= 0) adapter.notifyItemChanged(index)
        updateConfirmButton()
    }

    private fun updateConfirmButton() {
        binding.confirmButton.isEnabled = selected.isNotEmpty()
        binding.confirmButton.text = if (selected.isEmpty()) {
            getString(R.string.picker_confirm_empty)
        } else {
            getString(R.string.picker_confirm, selected.size)
        }
    }

    private fun confirmSelection() {
        if (selected.isEmpty()) return
        setResult(
            RESULT_OK,
            Intent().putParcelableArrayListExtra(EXTRA_URIS, ArrayList(selected.distinct()))
        )
        finish()
    }

    private fun showMigrateDialog() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.migrate_title)
            .setMessage(R.string.migrate_message)
            .setPositiveButton(R.string.migrate_pick_files) { _, _ -> sendRequest(REQUEST_FILES) }
            .setNeutralButton(R.string.migrate_pick_folder) { _, _ -> sendRequest(REQUEST_FOLDER) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun sendRequest(request: String) {
        setResult(RESULT_OK, Intent().putExtra(EXTRA_REQUEST, request))
        finish()
    }

    companion object {
        const val EXTRA_URIS = "uris"
        const val EXTRA_REQUEST = "request"
        const val REQUEST_FILES = "files"
        const val REQUEST_FOLDER = "folder"
        private const val GRID_COLUMNS = 3
    }
}
