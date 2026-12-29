package com.redmola.calchider.vault

import android.content.ContentUris
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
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
 * Also offers the system file picker and folder picker (SAF) for files that
 * are not in MediaStore or for adding every file in a directory.
 * Returns the selected URIs so the vault can import them and delete the originals.
 */
class PickerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPickerBinding
    private lateinit var adapter: PickerAdapter
    private val selected = LinkedHashSet<Uri>()
    private val items = ArrayList<PickerItem>()

    private val documentPicker = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) returnResult(uris)
    }

    private val folderPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        if (treeUri != null) collectDirectory(treeUri)
    }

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
                    VaultSession.enterExternalFlow()
                    documentPicker.launch(arrayOf("*/*"))
                    true
                }
                R.id.action_pick_folder -> {
                    VaultSession.enterExternalFlow()
                    folderPicker.launch(null)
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

    override fun onResume() {
        super.onResume()
        VaultSession.exitExternalFlow()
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
        returnResult(selected)
    }

    private fun returnResult(uris: Collection<Uri>) {
        val unique = uris.distinct()
        unique.forEach { uri ->
            runCatching {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
        setResult(RESULT_OK, Intent().putParcelableArrayListExtra(EXTRA_URIS, ArrayList(unique)))
        finish()
    }

    private fun collectDirectory(treeUri: Uri) {
        binding.progressBar.isVisible = true
        lifecycleScope.launch {
            val uris = withContext(Dispatchers.IO) { collectTreeUris(treeUri) }
            binding.progressBar.isVisible = false
            if (uris.isEmpty()) {
                Toast.makeText(this@PickerActivity, R.string.picker_folder_empty, Toast.LENGTH_SHORT).show()
            } else {
                returnResult(uris)
            }
        }
    }

    private fun collectTreeUris(treeUri: Uri): List<Uri> {
        val result = ArrayList<Uri>()
        val root = runCatching { DocumentFile.fromTreeUri(this, treeUri) }.getOrNull() ?: return result
        collectFiles(root, result, 0)
        return result
    }

    private fun collectFiles(directory: DocumentFile, out: MutableList<Uri>, depth: Int) {
        if (depth > MAX_TREE_DEPTH) return
        val children = runCatching { directory.listFiles() }.getOrDefault(emptyArray())
        for (child in children) {
            if (out.size >= MAX_TREE_FILES) return
            if (child.isDirectory) {
                collectFiles(child, out, depth + 1)
            } else if (child.isFile) {
                out.add(child.uri)
            }
        }
    }

    companion object {
        const val EXTRA_URIS = "uris"
        private const val GRID_COLUMNS = 3
        private const val MAX_TREE_FILES = 1000
        private const val MAX_TREE_DEPTH = 16
    }
}
