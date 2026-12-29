package com.redmola.calchider.vault

import android.Manifest
import android.app.Activity
import android.app.RecoverableSecurityException
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.view.LayoutInflater
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SearchView
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.core.view.isVisible
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.redmola.calchider.CalculatorActivity
import com.redmola.calchider.R
import com.redmola.calchider.data.MediaCategory
import com.redmola.calchider.data.PinManager
import com.redmola.calchider.data.VaultFolder
import com.redmola.calchider.data.VaultItem
import com.redmola.calchider.data.VaultRepository
import com.redmola.calchider.databinding.ActivityVaultBinding
import com.redmola.calchider.databinding.DialogChangePinBinding
import com.redmola.calchider.databinding.DialogTextInputBinding
import com.redmola.calchider.security.VaultSession
import com.redmola.calchider.ui.FolderAdapter
import com.redmola.calchider.ui.FolderRow
import com.redmola.calchider.ui.GridSpacingDecoration
import com.redmola.calchider.ui.MediaAdapter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import java.io.IOException

class VaultActivity : AppCompatActivity() {

    private enum class SortMode { NEWEST, OLDEST, NAME, SIZE }

    private lateinit var binding: ActivityVaultBinding
    private lateinit var repository: VaultRepository
    private lateinit var pinManager: PinManager
    private lateinit var adapter: MediaAdapter
    private lateinit var folderAdapter: FolderAdapter

    private var importing = false
    private var allItems: List<VaultItem> = emptyList()
    private var folders: List<VaultFolder> = emptyList()
    private var currentFolderId: String? = null
    private var selectedFilter: String? = null
    private var searchQuery = ""
    private var sortMode = SortMode.NEWEST
    private var visibleIds: List<String> = emptyList()

    private var selectionMode = false
    private val selectedIds = LinkedHashSet<String>()

    private var deleteBatchMode = false
    private var deleteTotal = 0
    private var deleteSuccess = 0
    private val deleteQueue = ArrayDeque<Uri>()
    private var deleteFinishedCallback: ((Int) -> Unit)? = null

    private val pickerResult = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode != Activity.RESULT_OK || data == null) return@registerForActivityResult
        when (data.getStringExtra(PickerActivity.EXTRA_REQUEST)) {
            PickerActivity.REQUEST_FILES -> {
                VaultSession.enterExternalFlow()
                documentPicker.launch(arrayOf("*/*"))
            }
            PickerActivity.REQUEST_FOLDER -> {
                VaultSession.enterExternalFlow()
                folderPicker.launch(null)
            }
            else -> {
                val uris = IntentCompat.getParcelableArrayListExtra(data, PickerActivity.EXTRA_URIS, Uri::class.java).orEmpty()
                if (uris.isNotEmpty()) importMedia(uris)
            }
        }
    }

    private val documentPicker = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            uris.forEach { uri ->
                runCatching {
                    contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
            importMedia(uris)
        }
    }

    private val folderPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        if (treeUri != null) {
            runCatching {
                contentResolver.takePersistableUriPermission(treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            collectDirectory(treeUri)
        }
    }

    private val mediaPermissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (hasMediaAccess()) openPickerScreen()
        else Toast.makeText(this, R.string.permission_media_required, Toast.LENGTH_LONG).show()
    }

    private val deleteSender = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        if (deleteBatchMode) {
            val approved = if (result.resultCode == Activity.RESULT_OK) deleteTotal else 0
            finishDeletion(deleteSuccess + approved)
        } else {
            if (result.resultCode == Activity.RESULT_OK) deleteSuccess++
            continueDeletion()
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
        binding = ActivityVaultBinding.inflate(layoutInflater)
        setContentView(binding.root)
        repository = VaultRepository.get(this)
        pinManager = PinManager(this)
        loadSortPreference()

        adapter = MediaAdapter(
            repository = repository,
            onClick = { item -> onItemClick(item) },
            onLongClick = { item -> onItemLongClick(item) }
        )
        binding.recyclerView.layoutManager = GridLayoutManager(this, GRID_COLUMNS)
        binding.recyclerView.adapter = adapter
        binding.recyclerView.addItemDecoration(
            GridSpacingDecoration(resources.getDimensionPixelSize(R.dimen.grid_spacing))
        )

        folderAdapter = FolderAdapter(
            onClick = { folder -> openFolder(folder) },
            onLongClick = { folder -> showFolderOptions(folder) }
        )
        binding.folderRecyclerView.layoutManager =
            LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.folderRecyclerView.adapter = folderAdapter

        binding.categoryGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            selectedFilter = filterForChip(checkedIds.firstOrNull())
            renderState()
        }

        binding.toolbar.setNavigationOnClickListener { handleBack() }
        binding.toolbar.setOnMenuItemClickListener { menuItem ->
            when (menuItem.itemId) {
                R.id.action_new_folder -> {
                    showNewFolderDialog()
                    true
                }
                R.id.action_sort -> {
                    showSortDialog()
                    true
                }
                R.id.action_change_pin -> {
                    showChangePinDialog()
                    true
                }
                R.id.action_sel_favorite -> {
                    toggleSelectionFavorite()
                    true
                }
                R.id.action_sel_move -> {
                    showMoveDialogForSelection()
                    true
                }
                R.id.action_sel_category -> {
                    showCategoryDialogForSelection()
                    true
                }
                R.id.action_sel_delete -> {
                    confirmDeleteSelection()
                    true
                }
                else -> false
            }
        }
        inflateVaultMenu()

        binding.addFolderButton.setOnClickListener { showNewFolderDialog() }
        binding.addFab.setOnClickListener { launchPicker() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    selectionMode -> exitSelection()
                    currentFolderId != null -> closeFolder()
                    else -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        })
    }

    override fun onStart() {
        super.onStart()
        if (!VaultSession.isUnlocked) redirectToCalculator()
    }

    override fun onResume() {
        super.onResume()
        VaultSession.exitExternalFlow()
        if (VaultSession.isUnlocked) refreshAll()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing) VaultSession.lock()
    }

    // region Toolbar, navigation and state

    private fun handleBack() {
        when {
            selectionMode -> exitSelection()
            currentFolderId != null -> closeFolder()
            else -> finish()
        }
    }

    private fun loadSortPreference() {
        val prefs = getSharedPreferences(PREFS_UI, Context.MODE_PRIVATE)
        val saved = prefs.getString(KEY_SORT, null)
        sortMode = runCatching { SortMode.valueOf(saved.orEmpty()) }.getOrDefault(SortMode.NEWEST)
    }

    private fun inflateVaultMenu() {
        binding.toolbar.menu.clear()
        binding.toolbar.inflateMenu(R.menu.menu_vault)
        val searchItem = binding.toolbar.menu.findItem(R.id.action_search) ?: return
        val searchView = searchItem.actionView as? SearchView ?: return
        searchView.queryHint = getString(R.string.search_hint)
        if (searchQuery.isNotEmpty()) {
            searchView.setQuery(searchQuery, false)
        }
        searchView.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(query: String?): Boolean {
                searchView.clearFocus()
                return true
            }

            override fun onQueryTextChange(newText: String?): Boolean {
                val query = newText?.trim().orEmpty()
                if (query != searchQuery) {
                    searchQuery = query
                    renderState()
                }
                return true
            }
        })
    }

    private fun refreshAll() {
        lifecycleScope.launch {
            val index = repository.loadIndex()
            allItems = index.items
            folders = index.folders
            renderState()
        }
    }

    private fun renderState() {
        if (!::repository.isInitialized || !::folderAdapter.isInitialized) return
        if (currentFolderId != null && folders.none { it.id == currentFolderId }) {
            currentFolderId = null
        }
        val folder = folders.firstOrNull { it.id == currentFolderId }
        val atRoot = folder == null
        if (!selectionMode) {
            binding.toolbar.title = if (atRoot) getString(R.string.vault_title) else folder?.name.orEmpty()
            binding.foldersSection.isVisible = atRoot
            binding.addFab.isVisible = true
        } else {
            binding.foldersSection.isVisible = false
            binding.addFab.isVisible = false
        }
        if (atRoot) {
            folderAdapter.submit(
                folders.map { f -> FolderRow(f, allItems.count { it.folderId == f.id }) }
            )
        }
        val visible = allItems
            .filter { item ->
                item.folderId == currentFolderId &&
                    matchesFilter(item) &&
                    (searchQuery.isEmpty() || item.name.contains(searchQuery, ignoreCase = true))
            }
            .let { list ->
                when (sortMode) {
                    SortMode.NEWEST -> list.sortedByDescending { it.addedAt }
                    SortMode.OLDEST -> list.sortedBy { it.addedAt }
                    SortMode.NAME -> list.sortedBy { it.name.lowercase() }
                    SortMode.SIZE -> list.sortedByDescending { it.size }
                }
            }
        visibleIds = visible.map { it.id }
        adapter.submit(visible)
        adapter.updateSelection(selectionMode, selectedIds)
        if (!selectionMode) {
            binding.toolbar.subtitle = if (visible.isEmpty()) {
                null
            } else {
                resources.getQuantityString(R.plurals.vault_count, visible.size, visible.size)
            }
            binding.emptyView.isVisible = visible.isEmpty()
            binding.recyclerView.isVisible = visible.isNotEmpty()
            updateEmptyText(atRoot)
        }
    }

    private fun matchesFilter(item: VaultItem): Boolean = when (selectedFilter) {
        null -> true
        FILTER_FAVORITE -> item.favorite
        else -> item.category == selectedFilter
    }

    private fun updateEmptyText(atRoot: Boolean) {
        val titleRes: Int
        val hintRes: Int
        when {
            selectedFilter == FILTER_FAVORITE -> {
                titleRes = R.string.vault_empty_favorite
                hintRes = R.string.vault_empty_favorite_hint
            }
            atRoot && selectedFilter == null -> {
                titleRes = R.string.vault_empty_title
                hintRes = R.string.vault_empty_hint
            }
            atRoot || selectedFilter != null -> {
                titleRes = R.string.vault_empty_category
                hintRes = R.string.vault_empty_category_hint
            }
            else -> {
                titleRes = R.string.vault_empty_folder
                hintRes = R.string.vault_empty_folder_hint
            }
        }
        binding.emptyTitle.setText(titleRes)
        binding.emptyHint.setText(hintRes)
    }

    private fun filterForChip(chipId: Int?): String? = when (chipId) {
        R.id.chipFavorite -> FILTER_FAVORITE
        R.id.chipPhoto -> MediaCategory.PHOTO
        R.id.chipVideo -> MediaCategory.VIDEO
        R.id.chipScreenshot -> MediaCategory.SCREENSHOT
        R.id.chipDownload -> MediaCategory.DOWNLOAD
        R.id.chipOther -> MediaCategory.OTHER
        else -> null
    }

    private fun openFolder(folder: VaultFolder) {
        currentFolderId = folder.id
        searchQuery = ""
        inflateVaultMenu()
        renderState()
    }

    private fun closeFolder() {
        currentFolderId = null
        searchQuery = ""
        inflateVaultMenu()
        renderState()
    }

    private fun onItemClick(item: VaultItem) {
        if (selectionMode) toggleSelection(item) else openViewer(item)
    }

    private fun onItemLongClick(item: VaultItem) {
        if (selectionMode) toggleSelection(item) else showItemOptions(item)
    }

    // endregion

    // region Selection mode

    private fun enterSelection(item: VaultItem) {
        selectionMode = true
        selectedIds.clear()
        selectedIds.add(item.id)
        searchQuery = ""
        binding.toolbar.navigationIcon = ContextCompat.getDrawable(this, R.drawable.ic_close)
        binding.toolbar.menu.clear()
        binding.toolbar.inflateMenu(R.menu.menu_selection)
        binding.toolbar.title = getString(R.string.selection_count, selectedIds.size)
        binding.toolbar.subtitle = null
        binding.foldersSection.isVisible = false
        binding.addFab.isVisible = false
        binding.emptyView.isVisible = false
        adapter.updateSelection(true, selectedIds)
    }

    private fun toggleSelection(item: VaultItem) {
        if (!selectedIds.remove(item.id)) selectedIds.add(item.id)
        if (selectedIds.isEmpty()) {
            exitSelection()
            return
        }
        binding.toolbar.title = getString(R.string.selection_count, selectedIds.size)
        adapter.updateSelection(true, selectedIds)
    }

    private fun exitSelection() {
        if (!selectionMode) return
        selectionMode = false
        selectedIds.clear()
        adapter.updateSelection(false, emptySet())
        binding.toolbar.navigationIcon = ContextCompat.getDrawable(this, R.drawable.ic_arrow_back)
        inflateVaultMenu()
        renderState()
    }

    private fun toggleSelectionFavorite() {
        val ids = selectedIds.toList()
        if (ids.isEmpty()) return
        val makeFavorite = ids.any { id -> allItems.firstOrNull { it.id == id }?.favorite != true }
        lifecycleScope.launch {
            repository.updateFavorite(ids, makeFavorite)
            exitSelection()
            refreshAll()
            val message = if (makeFavorite) R.string.item_favorite_added else R.string.item_favorite_removed
            Toast.makeText(this@VaultActivity, message, Toast.LENGTH_SHORT).show()
        }
    }

    private fun showMoveDialogForSelection() {
        if (selectedIds.isEmpty()) return
        showMoveDialog(selectedIds.toList(), null)
    }

    private fun showCategoryDialogForSelection() {
        if (selectedIds.isEmpty()) return
        showCategoryDialog(selectedIds.toList(), null)
    }

    private fun confirmDeleteSelection() {
        val ids = selectedIds.toList()
        if (ids.isEmpty()) return
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.selection_delete_title)
            .setMessage(getString(R.string.selection_delete_message, ids.size))
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.delete) { _, _ ->
                lifecycleScope.launch {
                    repository.deleteItems(ids)
                    exitSelection()
                    refreshAll()
                    Toast.makeText(this@VaultActivity, R.string.vault_deleted, Toast.LENGTH_SHORT).show()
                }
            }
            .show()
    }

    // endregion

    // region Sort, folders and categories UI

    private fun showSortDialog() {
        val modes = SortMode.values()
        val labels = modes.map { getString(sortLabelRes(it)) }.toTypedArray()
        val checked = modes.indexOf(sortMode).coerceAtLeast(0)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.action_sort)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                dialog.dismiss()
                if (modes[which] != sortMode) {
                    sortMode = modes[which]
                    getSharedPreferences(PREFS_UI, Context.MODE_PRIVATE)
                        .edit()
                        .putString(KEY_SORT, sortMode.name)
                        .apply()
                    renderState()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun sortLabelRes(mode: SortMode): Int = when (mode) {
        SortMode.NEWEST -> R.string.sort_newest
        SortMode.OLDEST -> R.string.sort_oldest
        SortMode.NAME -> R.string.sort_name
        SortMode.SIZE -> R.string.sort_size
    }

    private fun showNewFolderDialog() {
        showFolderNameDialog(getString(R.string.folder_new_title), "") { name ->
            lifecycleScope.launch {
                repository.createFolder(name)
                refreshAll()
            }
        }
    }

    private fun showFolderNameDialog(title: String, initial: String, onConfirm: (String) -> Unit) {
        val dialogBinding = DialogTextInputBinding.inflate(LayoutInflater.from(this))
        dialogBinding.inputLayout.hint = getString(R.string.folder_name_hint)
        dialogBinding.inputEdit.setText(initial)
        dialogBinding.inputEdit.setSelection(initial.length)
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setView(dialogBinding.root)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.confirm, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val name = dialogBinding.inputEdit.text?.toString()?.trim().orEmpty()
                if (name.isEmpty()) {
                    dialogBinding.inputLayout.error = getString(R.string.folder_name_error)
                } else {
                    onConfirm(name)
                    dialog.dismiss()
                }
            }
        }
        dialog.show()
    }

    private fun showFolderOptions(folder: VaultFolder) {
        val options = arrayOf(getString(R.string.folder_rename), getString(R.string.delete))
        MaterialAlertDialogBuilder(this)
            .setTitle(folder.name)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> showFolderNameDialog(getString(R.string.folder_rename), folder.name) { name ->
                        lifecycleScope.launch {
                            repository.renameFolder(folder.id, name)
                            refreshAll()
                        }
                    }
                    1 -> confirmDeleteFolder(folder)
                }
            }
            .show()
    }

    private fun confirmDeleteFolder(folder: VaultFolder) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.folder_delete_title)
            .setMessage(getString(R.string.folder_delete_message, folder.name))
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.delete) { _, _ ->
                lifecycleScope.launch {
                    repository.deleteFolder(folder.id)
                    if (currentFolderId == folder.id) currentFolderId = null
                    refreshAll()
                    Toast.makeText(this@VaultActivity, R.string.folder_deleted, Toast.LENGTH_SHORT).show()
                }
            }
            .show()
    }

    private fun showItemOptions(item: VaultItem) {
        val favoriteLabel = getString(if (item.favorite) R.string.action_unfavorite else R.string.action_favorite)
        val options = arrayOf(
            favoriteLabel,
            getString(R.string.item_change_category),
            getString(R.string.item_move_folder),
            getString(R.string.item_select_multiple),
            getString(R.string.delete)
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(item.name)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> toggleFavorite(item)
                    1 -> showCategoryDialog(listOf(item.id), item.category)
                    2 -> showMoveDialog(listOf(item.id), item.folderId)
                    3 -> enterSelection(item)
                    4 -> confirmDelete(item)
                }
            }
            .show()
    }

    private fun toggleFavorite(item: VaultItem) {
        val next = !item.favorite
        lifecycleScope.launch {
            repository.updateFavorite(listOf(item.id), next)
            refreshAll()
            val message = if (next) R.string.item_favorite_added else R.string.item_favorite_removed
            Toast.makeText(this@VaultActivity, message, Toast.LENGTH_SHORT).show()
        }
    }

    private fun showCategoryDialog(ids: List<String>, currentCategory: String?) {
        val categories = MediaCategory.ALL
        val labels = categories.map { getString(MediaCategory.labelRes(it)) }.toTypedArray()
        val checked = if (currentCategory != null) categories.indexOf(currentCategory).coerceAtLeast(0) else 0
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.item_change_category)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                dialog.dismiss()
                val category = categories[which]
                if (ids.size > 1 || category != currentCategory) {
                    lifecycleScope.launch {
                        repository.updateCategoryFor(ids, category)
                        exitSelection()
                        refreshAll()
                    }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showMoveDialog(ids: List<String>, currentFolderIdOfItems: String?) {
        val names = ArrayList<String>()
        val folderIds = ArrayList<String?>()
        names.add(getString(R.string.folder_root))
        folderIds.add(null)
        folders.forEach { folder ->
            names.add(folder.name)
            folderIds.add(folder.id)
        }
        val checked = folderIds.indexOf(currentFolderIdOfItems).coerceAtLeast(0)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.item_move_folder)
            .setSingleChoiceItems(names.toTypedArray(), checked) { dialog, which ->
                dialog.dismiss()
                val target = folderIds[which]
                if (ids.size > 1 || target != currentFolderIdOfItems) {
                    lifecycleScope.launch {
                        repository.moveItems(ids, target)
                        exitSelection()
                        refreshAll()
                        Toast.makeText(this@VaultActivity, R.string.item_moved, Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    // endregion

    // region Picker and import

    private fun launchPicker() {
        if (importing) return
        if (hasMediaAccess()) {
            openPickerScreen()
        } else {
            VaultSession.enterExternalFlow()
            mediaPermissions.launch(requiredMediaPermissions())
        }
    }

    private fun openPickerScreen() {
        pickerResult.launch(Intent(this, PickerActivity::class.java))
    }

    private fun requiredMediaPermissions(): Array<String> = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> arrayOf(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VIDEO,
            Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
        )
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> arrayOf(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VIDEO
        )
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> arrayOf(
            Manifest.permission.READ_EXTERNAL_STORAGE
        )
        else -> arrayOf(
            Manifest.permission.READ_EXTERNAL_STORAGE,
            Manifest.permission.WRITE_EXTERNAL_STORAGE
        )
    }

    private fun hasMediaAccess(): Boolean = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ->
            isGranted(Manifest.permission.READ_MEDIA_IMAGES) ||
                isGranted(Manifest.permission.READ_MEDIA_VIDEO) ||
                isGranted(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU ->
            isGranted(Manifest.permission.READ_MEDIA_IMAGES) ||
                isGranted(Manifest.permission.READ_MEDIA_VIDEO)
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
            isGranted(Manifest.permission.READ_EXTERNAL_STORAGE)
        else ->
            isGranted(Manifest.permission.READ_EXTERNAL_STORAGE) &&
                isGranted(Manifest.permission.WRITE_EXTERNAL_STORAGE)
    }

    private fun isGranted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun importMedia(uris: List<Uri>) {
        importing = true
        binding.addFab.isEnabled = false
        binding.progressOverlay.isVisible = true
        val targetFolder = currentFolderId
        lifecycleScope.launch {
            var success = 0
            var failure = 0
            val importedUris = ArrayList<Uri>()
            val failedDetails = ArrayList<String>()
            for (uri in uris) {
                val position = success + failure + 1
                binding.progressText.text = resources.getQuantityString(
                    R.plurals.vault_importing,
                    uris.size,
                    position,
                    uris.size
                )
                val result = repository.importUri(uri, targetFolder) { copied, total ->
                    val text = if (total > 0) {
                        val percent = ((copied * 100) / total).toInt().coerceIn(0, 100)
                        getString(R.string.vault_importing_progress, position, uris.size, percent)
                    } else {
                        getString(R.string.vault_importing_bytes, position, uris.size, copied / (1024 * 1024))
                    }
                    runOnUiThread {
                        if (importing) binding.progressText.text = text
                    }
                }
                if (result.isSuccess) {
                    success++
                    importedUris.add(uri)
                } else {
                    failure++
                    failedDetails.add(describeFailure(uri, result.exceptionOrNull()))
                }
            }
            if (importedUris.isEmpty()) {
                finishImport(success, failure, 0, failedDetails)
            } else {
                binding.progressText.text = getString(R.string.vault_deleting_originals)
                deleteOriginals(importedUris) { deleted ->
                    finishImport(success, failure, deleted, failedDetails)
                }
            }
        }
    }

    private fun describeFailure(uri: Uri, error: Throwable?): String {
        val name = runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            ?: getString(R.string.vault_import_failed_unknown_file)
        val reason = when (error) {
            is OutOfMemoryError -> getString(R.string.import_error_memory)
            is SecurityException -> getString(R.string.import_error_permission)
            is FileNotFoundException -> getString(R.string.import_error_not_found)
            is IOException -> error.message?.takeIf { it.isNotBlank() } ?: getString(R.string.import_error_io)
            else -> error?.message?.takeIf { it.isNotBlank() } ?: getString(R.string.import_error_unknown)
        }
        return getString(R.string.vault_import_failed_detail_item, name, reason)
    }

    private fun finishImport(
        imported: Int,
        failedImports: Int,
        deleted: Int,
        failedDetails: List<String>
    ) {
        importing = false
        binding.addFab.isEnabled = true
        binding.progressOverlay.isVisible = false
        refreshAll()
        val parts = ArrayList<String>()
        if (imported > 0) {
            if (deleted >= imported) {
                parts.add(resources.getQuantityString(R.plurals.vault_hide_ok, imported, imported))
            } else {
                parts.add(getString(R.string.vault_hide_keep_original, imported, imported - deleted))
            }
        }
        if (failedImports > 0) {
            val detail = failedDetails.firstOrNull()
            parts.add(
                if (detail != null) getString(R.string.vault_import_failed_detail, failedImports, detail)
                else getString(R.string.vault_import_failed, failedImports)
            )
        }
        if (parts.isNotEmpty()) {
            Toast.makeText(this, parts.joinToString("\n"), Toast.LENGTH_LONG).show()
        }
    }

    private fun collectDirectory(treeUri: Uri) {
        binding.addFab.isEnabled = false
        binding.progressOverlay.isVisible = true
        binding.progressText.setText(R.string.picker_folder_loading)
        lifecycleScope.launch {
            val uris = withContext(Dispatchers.IO) { collectTreeUris(treeUri) }
            binding.progressOverlay.isVisible = false
            binding.addFab.isEnabled = true
            if (uris.isEmpty()) {
                Toast.makeText(this@VaultActivity, R.string.picker_folder_empty, Toast.LENGTH_SHORT).show()
            } else {
                importMedia(uris)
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

    // endregion

    // region Delete originals from MediaStore

    private fun deleteOriginals(uris: List<Uri>, onFinished: (Int) -> Unit) {
        deleteFinishedCallback = onFinished
        deleteSuccess = 0
        deleteQueue.clear()
        // SAF documents (file picker or folder picker): delete directly through DocumentsContract.
        val safUris = uris.filter { runCatching { DocumentsContract.isDocumentUri(this, it) }.getOrDefault(false) }
        val mediaUris = uris.filterNot { it in safUris }
        for (uri in safUris) {
            val deleted = runCatching { DocumentsContract.deleteDocument(contentResolver, uri) }.getOrDefault(false)
            if (deleted) deleteSuccess++
        }
        if (mediaUris.isEmpty()) {
            finishDeletion(deleteSuccess)
            return
        }
        deleteTotal = mediaUris.size
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            deleteBatchMode = true
            val sender = runCatching {
                MediaStore.createDeleteRequest(contentResolver, mediaUris).intentSender
            }.getOrNull()
            if (sender == null || !launchDeleteSender(sender)) {
                finishDeletion(deleteSuccess)
            }
        } else {
            deleteBatchMode = false
            deleteQueue.addAll(mediaUris)
            continueDeletion()
        }
    }

    private fun launchDeleteSender(sender: IntentSender): Boolean {
        return try {
            VaultSession.enterExternalFlow()
            deleteSender.launch(IntentSenderRequest.Builder(sender).build())
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun continueDeletion() {
        while (deleteQueue.isNotEmpty()) {
            val uri = deleteQueue.removeFirst()
            try {
                val rows = contentResolver.delete(uri, null, null)
                if (rows > 0) deleteSuccess++
            } catch (e: RecoverableSecurityException) {
                // Android 10: the system asks the user to allow the delete.
                if (launchDeleteSender(e.userAction.actionIntent.intentSender)) return
            } catch (e: Exception) {
                // Not allowed to delete this file: the original stays in the gallery.
            }
        }
        finishDeletion(deleteSuccess)
    }

    private fun finishDeletion(deleted: Int) {
        val callback = deleteFinishedCallback
        deleteFinishedCallback = null
        callback?.invoke(deleted)
    }

    // endregion

    private fun openViewer(item: VaultItem) {
        val ids = ArrayList(visibleIds)
        if (item.id !in ids) ids.add(item.id)
        startActivity(
            Intent(this, ViewerActivity::class.java)
                .putExtra(ViewerActivity.EXTRA_ITEM_ID, item.id)
                .putStringArrayListExtra(ViewerActivity.EXTRA_ITEM_IDS, ids)
        )
    }

    private fun confirmDelete(item: VaultItem) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.vault_delete_title)
            .setMessage(getString(R.string.vault_delete_message, item.name))
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.delete) { _, _ ->
                lifecycleScope.launch {
                    repository.delete(item)
                    refreshAll()
                    Toast.makeText(this@VaultActivity, R.string.vault_deleted, Toast.LENGTH_SHORT).show()
                }
            }
            .show()
    }

    private fun showChangePinDialog() {
        val dialogBinding = DialogChangePinBinding.inflate(LayoutInflater.from(this))
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.pin_change_title)
            .setView(dialogBinding.root)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.confirm, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val pin = dialogBinding.newPinInput.text?.toString().orEmpty()
                val confirm = dialogBinding.confirmPinInput.text?.toString().orEmpty()
                dialogBinding.newPinLayout.error = null
                dialogBinding.confirmPinLayout.error = null
                when {
                    pin.length !in PinManager.MIN_LENGTH..PinManager.MAX_LENGTH -> {
                        dialogBinding.newPinLayout.error = getString(
                            R.string.pin_error_length,
                            PinManager.MIN_LENGTH,
                            PinManager.MAX_LENGTH
                        )
                    }
                    pin != confirm -> {
                        dialogBinding.confirmPinLayout.error = getString(R.string.pin_error_mismatch)
                    }
                    else -> {
                        pinManager.setPin(pin)
                        Toast.makeText(this, R.string.pin_changed, Toast.LENGTH_SHORT).show()
                        dialog.dismiss()
                    }
                }
            }
        }
        dialog.show()
    }

    private fun redirectToCalculator() {
        startActivity(
            Intent(this, CalculatorActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        )
        finish()
    }

    companion object {
        private const val GRID_COLUMNS = 3
        private const val FILTER_FAVORITE = "favorite"
        private const val MAX_TREE_FILES = 1000
        private const val MAX_TREE_DEPTH = 16
        private const val PREFS_UI = "vault_ui"
        private const val KEY_SORT = "sort"
    }
}
