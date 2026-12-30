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
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.redmola.calchider.CalculatorActivity
import com.redmola.calchider.R
import com.redmola.calchider.data.AppPreferences
import com.redmola.calchider.data.ImportCoordinator
import com.redmola.calchider.data.MediaCategory
import com.redmola.calchider.data.PinManager
import com.redmola.calchider.data.VaultCategory
import com.redmola.calchider.data.VaultFolder
import com.redmola.calchider.data.VaultItem
import com.redmola.calchider.data.VaultRepository
import com.redmola.calchider.databinding.ActivityVaultBinding
import com.redmola.calchider.databinding.DialogChangePinBinding
import com.redmola.calchider.databinding.DialogTextInputBinding
import com.redmola.calchider.security.BackupCodec
import com.redmola.calchider.security.VaultSession
import com.redmola.calchider.ui.FolderAdapter
import com.redmola.calchider.ui.FolderRow
import com.redmola.calchider.ui.GridSpacingDecoration
import com.redmola.calchider.ui.MediaAdapter
import com.redmola.calchider.util.BiometricHelper
import com.redmola.calchider.util.DisguiseManager
import com.redmola.calchider.util.ShareHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class VaultActivity : AppCompatActivity() {

    private enum class SortMode { NEWEST, OLDEST, NAME, SIZE, FAVORITE }

    private lateinit var binding: ActivityVaultBinding
    private lateinit var repository: VaultRepository
    private lateinit var pinManager: PinManager
    private lateinit var adapter: MediaAdapter
    private lateinit var folderAdapter: FolderAdapter

    private var exporting = false
    private var allItems: List<VaultItem> = emptyList()
    private var folders: List<VaultFolder> = emptyList()
    private var customCategories: List<VaultCategory> = emptyList()
    private var currentFolderId: String? = null
    private var selectedFilter: String? = null
    private var searchQuery = ""
    private var sortMode = SortMode.NEWEST
    private var gridColumns = 3
    private var groupByDate = false
    private var deleteOriginals = true
    private var viewingTrash = false
    private var visibleIds: List<String> = emptyList()

    private var selectionMode = false
    private val selectedIds = LinkedHashSet<String>()

    private val customChipFilters = HashMap<Int, String?>()
    private var customChipSignature = ""

    private var deleteBatchMode = false
    private var deleteTotal = 0
    private var deleteSuccess = 0
    private val deleteQueue = ArrayDeque<Uri>()
    private var deleteFinishedCallback: ((Int) -> Unit)? = null

    private var pendingBackupPassword: String? = null

    private val pickerResult = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode != Activity.RESULT_OK || data == null) return@registerForActivityResult
        when (data.getStringExtra(PickerActivity.EXTRA_REQUEST)) {
            PickerActivity.REQUEST_FILES -> {
                VaultSession.enterExternalFlow()
                runCatching { documentPicker.launch(arrayOf("*/*")) }
                    .onFailure { VaultSession.exitExternalFlow() }
            }
            PickerActivity.REQUEST_FOLDER -> {
                VaultSession.enterExternalFlow()
                runCatching { folderPicker.launch(null) }
                    .onFailure { VaultSession.exitExternalFlow() }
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
        VaultSession.exitExternalFlow()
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
        VaultSession.exitExternalFlow()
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
        VaultSession.exitExternalFlow()
        if (hasMediaAccess()) openPickerScreen()
        else Toast.makeText(this, R.string.permission_media_required, Toast.LENGTH_LONG).show()
    }

    private val notificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { VaultSession.exitExternalFlow() }

    private var pendingPhotoDeleteUris: List<Uri>? = null
    private var pendingPhotoDeleteMessageRes: Int = R.string.duplicates_deleted
    private var photoScanAction: (() -> Unit)? = null

    private val photoScanPermissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        VaultSession.exitExternalFlow()
        val action = photoScanAction
        photoScanAction = null
        if (hasPhotoScanAccess()) {
            action?.invoke()
        } else {
            Toast.makeText(this, R.string.permission_photo_required, Toast.LENGTH_LONG).show()
        }
    }

    private val legacyWritePermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        VaultSession.exitExternalFlow()
        val uris = pendingPhotoDeleteUris
        pendingPhotoDeleteUris = null
        if (granted && uris != null) {
            runPhotoDeletion(uris, pendingPhotoDeleteMessageRes)
        } else if (!granted) {
            Toast.makeText(this, R.string.duplicates_delete_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private val backupCreate = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        VaultSession.exitExternalFlow()
        val password = pendingBackupPassword
        pendingBackupPassword = null
        if (uri != null && password != null) startBackup(uri, password)
    }

    private val restoreOpen = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        VaultSession.exitExternalFlow()
        if (uri != null) onRestoreFilePicked(uri)
    }

    private val deleteSender = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        VaultSession.exitExternalFlow()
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
        loadPreferences()

        adapter = MediaAdapter(
            repository = repository,
            onClick = { item -> onItemClick(item) },
            onLongClick = { item -> onItemLongClick(item) }
        )
        val gridManager = GridLayoutManager(this, gridColumns)
        gridManager.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int): Int =
                if (adapter.isHeader(position)) gridManager.spanCount else 1
        }
        binding.recyclerView.layoutManager = gridManager
        binding.recyclerView.adapter = adapter
        binding.recyclerView.addItemDecoration(
            GridSpacingDecoration(resources.getDimensionPixelSize(R.dimen.grid_spacing))
        )

        folderAdapter = FolderAdapter(
            repository = repository,
            onClick = { folder -> openFolder(folder) },
            onLongClick = { folder -> showFolderOptions(folder) }
        )
        binding.folderRecyclerView.layoutManager =
            LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.folderRecyclerView.adapter = folderAdapter

        binding.categoryGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            val newFilter = filterForChip(checkedIds.firstOrNull())
            if (newFilter != selectedFilter) {
                selectedFilter = newFilter
                if (!viewingTrash) renderState()
            }
        }

        binding.toolbar.setNavigationOnClickListener { handleBack() }
        binding.toolbar.setOnMenuItemClickListener { menuItem -> onMenuItemClicked(menuItem.itemId) }

        binding.addFolderButton.setOnClickListener { showNewFolderDialog() }
        binding.addFab.setOnClickListener { launchPicker() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    selectionMode -> exitSelection()
                    viewingTrash -> exitTrash()
                    currentFolderId != null -> closeFolder()
                    else -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        })
        observeImportState()
    }

    override fun onStart() {
        super.onStart()
        if (!VaultSession.isUnlocked) redirectToCalculator()
    }

    override fun onResume() {
        super.onResume()
        // Do not reset the external-flow guard here: a picker launched from a result
        // callback (e.g. in-app picker -> system file picker) resumes this activity just
        // before the external app comes to the foreground, and resetting it here locked
        // the vault while the file manager was open. Each launcher callback resets it.
        if (VaultSession.isUnlocked) {
            applyMenuForMode()
            refreshAll()
            importPendingShare()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing) VaultSession.lock()
    }

    // region Toolbar, navigation and state

    private fun onMenuItemClicked(itemId: Int): Boolean = when (itemId) {
        R.id.action_new_folder -> {
            showNewFolderDialog()
            true
        }
        R.id.action_migrate -> {
            showMigrateDialog()
            true
        }
        R.id.action_sort -> {
            showSortDialog()
            true
        }
        R.id.action_grid_size -> {
            showGridSizeDialog()
            true
        }
        R.id.action_manage_categories -> {
            showCategoryManageDialog()
            true
        }
        R.id.action_change_pin -> {
            showChangePinDialog()
            true
        }
        R.id.action_decoy_pin -> {
            showDecoyPinDialog()
            true
        }
        R.id.action_biometric -> {
            toggleBiometric()
            true
        }
        R.id.action_backup -> {
            askBackupPassword()
            true
        }
        R.id.action_restore -> {
            VaultSession.enterExternalFlow()
            runCatching { restoreOpen.launch(arrayOf("*/*")) }.onFailure { VaultSession.exitExternalFlow() }
            true
        }
        R.id.action_remove_duplicates -> {
            onRemoveDuplicatePhotos()
            true
        }
        R.id.action_similar_photos -> {
            onRemoveSimilarPhotos()
            true
        }
        R.id.action_group_by_date -> {
            toggleGroupByDate()
            true
        }
        R.id.action_delete_originals -> {
            toggleDeleteOriginals()
            true
        }
        R.id.action_storage -> {
            showStorageDialog()
            true
        }
        R.id.action_auto_lock -> {
            showAutoLockDialog()
            true
        }
        R.id.action_disguise -> {
            showDisguiseDialog()
            true
        }
        R.id.action_sel_all -> {
            toggleSelectAll()
            true
        }
        R.id.action_trash -> {
            enterTrash()
            true
        }
        R.id.action_empty_trash -> {
            confirmEmptyTrash()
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
        R.id.action_sel_export -> {
            exportSelection()
            true
        }
        R.id.action_sel_share -> {
            shareSelection()
            true
        }
        R.id.action_sel_delete -> {
            confirmDeleteSelection()
            true
        }
        R.id.action_sel_restore -> {
            restoreSelection()
            true
        }
        else -> false
    }

    private fun handleBack() {
        when {
            selectionMode -> exitSelection()
            viewingTrash -> exitTrash()
            currentFolderId != null -> closeFolder()
            else -> finish()
        }
    }

    private fun loadPreferences() {
        val prefs = getSharedPreferences(PREFS_UI, Context.MODE_PRIVATE)
        val saved = prefs.getString(KEY_SORT, null)
        sortMode = runCatching { SortMode.valueOf(saved.orEmpty()) }.getOrDefault(SortMode.NEWEST)
        gridColumns = prefs.getInt(KEY_GRID_COLUMNS, 3).coerceIn(MIN_GRID_COLUMNS, MAX_GRID_COLUMNS)
        groupByDate = prefs.getBoolean(KEY_GROUP_BY_DATE, false)
        deleteOriginals = prefs.getBoolean(KEY_DELETE_ORIGINALS, true)
    }

    private fun applyMenuForMode() {
        if (!::binding.isInitialized) return
        binding.toolbar.menu.clear()
        when {
            selectionMode && viewingTrash -> {
                binding.toolbar.navigationIcon = ContextCompat.getDrawable(this, R.drawable.ic_close)
                binding.toolbar.inflateMenu(R.menu.menu_selection_trash)
            }
            selectionMode -> {
                binding.toolbar.navigationIcon = ContextCompat.getDrawable(this, R.drawable.ic_close)
                binding.toolbar.inflateMenu(R.menu.menu_selection)
            }
            viewingTrash -> {
                binding.toolbar.navigationIcon = ContextCompat.getDrawable(this, R.drawable.ic_arrow_back)
                binding.toolbar.inflateMenu(R.menu.menu_trash)
            }
            else -> {
                binding.toolbar.navigationIcon = ContextCompat.getDrawable(this, R.drawable.ic_arrow_back)
                binding.toolbar.inflateMenu(R.menu.menu_vault)
                setupSearch()
                updateBiometricMenuTitle()
                binding.toolbar.menu.findItem(R.id.action_group_by_date)?.isChecked = groupByDate
                binding.toolbar.menu.findItem(R.id.action_delete_originals)?.isChecked = deleteOriginals
            }
        }
    }

    private fun setupSearch() {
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

    private fun updateBiometricMenuTitle() {
        binding.toolbar.menu.findItem(R.id.action_biometric)?.setTitle(
            if (pinManager.isBiometricEnabled()) R.string.action_biometric_disable else R.string.action_biometric_enable
        )
    }

    private fun refreshAll() {
        lifecycleScope.launch {
            repository.purgeExpiredTrash()
            val index = repository.loadIndex()
            allItems = index.items
            folders = index.folders
            customCategories = index.categories
            rebuildCustomChips()
            renderState()
            renderOverlay()
        }
    }

    private fun rebuildCustomChips() {
        val signature = customCategories.joinToString("|") { "${it.id}:${it.name}" }
        if (signature == customChipSignature) return
        customChipSignature = signature
        val group = binding.categoryGroup
        customChipFilters.clear()
        for (i in group.childCount - 1 downTo 0) {
            if (group.getChildAt(i).tag == TAG_CUSTOM_CHIP) group.removeViewAt(i)
        }
        val inflater = LayoutInflater.from(this)
        for (category in customCategories) {
            val key = MediaCategory.customKey(category.id)
            val chip = inflater.inflate(R.layout.chip_filter, group, false) as Chip
            chip.id = View.generateViewId()
            chip.text = category.name
            chip.tag = TAG_CUSTOM_CHIP
            customChipFilters[chip.id] = key
            if (selectedFilter == key) chip.isChecked = true
            group.addView(chip)
        }
    }

    private fun renderState() {
        if (!::repository.isInitialized || !::folderAdapter.isInitialized) return
        if (!viewingTrash && currentFolderId != null && folders.none { it.id == currentFolderId }) {
            currentFolderId = null
        }
        if (selectedFilter != null && MediaCategory.isCustom(selectedFilter) &&
            customCategories.none { MediaCategory.customKey(it.id) == selectedFilter }
        ) {
            selectedFilter = null
            binding.categoryGroup.check(R.id.chipAll)
        }
        val folder = if (viewingTrash) null else folders.firstOrNull { it.id == currentFolderId }
        val atRoot = !viewingTrash && folder == null
        (binding.categoryGroup.parent as? View)?.isVisible = !viewingTrash
        if (!selectionMode) {
            binding.toolbar.title = when {
                viewingTrash -> getString(R.string.trash_title)
                searchQuery.isNotEmpty() -> getString(R.string.search_title)
                atRoot -> getString(R.string.vault_title)
                else -> folder?.name.orEmpty()
            }
            binding.foldersSection.isVisible = atRoot && searchQuery.isEmpty()
            binding.addFab.isVisible = !viewingTrash
            binding.addFab.isEnabled = !ImportCoordinator.isRunning && !exporting
        } else {
            binding.foldersSection.isVisible = false
            binding.addFab.isVisible = false
        }
        if (atRoot) {
            folderAdapter.submit(
                folders.map { f ->
                    val itemsInFolder = allItems.filter { it.folderId == f.id && it.deletedAt == null }
                    FolderRow(f, itemsInFolder.size, itemsInFolder.maxByOrNull { it.addedAt }?.id)
                }
            )
        }
        val activeItems = allItems.filter { if (viewingTrash) it.deletedAt != null else it.deletedAt == null }
        val visible = activeItems
            .filter { item ->
                if (viewingTrash) {
                    searchQuery.isEmpty() || item.name.contains(searchQuery, ignoreCase = true)
                } else if (searchQuery.isNotEmpty()) {
                    // Search covers the whole vault (all folders and categories).
                    item.name.contains(searchQuery, ignoreCase = true)
                } else {
                    item.folderId == currentFolderId && matchesFilter(item)
                }
            }
            .let { list -> sortItems(list) }
        visibleIds = visible.map { it.id }
        adapter.submit(visible, groupByDate && !viewingTrash)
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

    private fun sortItems(list: List<VaultItem>): List<VaultItem> {
        if (viewingTrash) return list.sortedByDescending { it.deletedAt ?: 0L }
        return when (sortMode) {
            SortMode.NEWEST -> list.sortedByDescending { it.addedAt }
            SortMode.OLDEST -> list.sortedBy { it.addedAt }
            SortMode.NAME -> list.sortedBy { it.name.lowercase() }
            SortMode.SIZE -> list.sortedByDescending { it.size }
            SortMode.FAVORITE -> list.sortedWith(
                compareByDescending<VaultItem> { it.favorite }.thenByDescending { it.addedAt }
            )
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
            viewingTrash -> {
                titleRes = R.string.trash_empty_title
                hintRes = R.string.trash_empty_hint
            }
            searchQuery.isNotEmpty() -> {
                titleRes = R.string.vault_empty_search
                hintRes = R.string.vault_empty_search_hint
            }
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

    private fun filterForChip(chipId: Int?): String? {
        if (chipId != null && customChipFilters.containsKey(chipId)) return customChipFilters[chipId]
        return when (chipId) {
            R.id.chipFavorite -> FILTER_FAVORITE
            R.id.chipPhoto -> MediaCategory.PHOTO
            R.id.chipVideo -> MediaCategory.VIDEO
            R.id.chipScreenshot -> MediaCategory.SCREENSHOT
            R.id.chipDownload -> MediaCategory.DOWNLOAD
            R.id.chipOther -> MediaCategory.OTHER
            else -> null
        }
    }

    private fun openFolder(folder: VaultFolder) {
        currentFolderId = folder.id
        searchQuery = ""
        applyMenuForMode()
        renderState()
    }

    private fun closeFolder() {
        currentFolderId = null
        searchQuery = ""
        applyMenuForMode()
        renderState()
    }

    private fun enterTrash() {
        viewingTrash = true
        currentFolderId = null
        searchQuery = ""
        selectedFilter = null
        binding.categoryGroup.check(R.id.chipAll)
        applyMenuForMode()
        renderState()
    }

    private fun exitTrash() {
        viewingTrash = false
        searchQuery = ""
        selectedFilter = null
        binding.categoryGroup.check(R.id.chipAll)
        applyMenuForMode()
        renderState()
    }

    private fun onItemClick(item: VaultItem) {
        if (selectionMode) toggleSelection(item)
        else if (viewingTrash) showTrashItemOptions(item)
        else openViewer(item)
    }

    private fun onItemLongClick(item: VaultItem) {
        when {
            selectionMode -> toggleSelection(item)
            viewingTrash -> showTrashItemOptions(item)
            else -> showItemOptions(item)
        }
    }

    // endregion

    // region Selection mode

    private fun enterSelection(item: VaultItem) {
        selectionMode = true
        selectedIds.clear()
        selectedIds.add(item.id)
        searchQuery = ""
        applyMenuForMode()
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
        applyMenuForMode()
        renderState()
    }

    private fun toggleSelectAll() {
        if (visibleIds.isNotEmpty() && selectedIds.containsAll(visibleIds)) {
            exitSelection()
            return
        }
        selectedIds.clear()
        selectedIds.addAll(visibleIds)
        binding.toolbar.title = getString(R.string.selection_count, selectedIds.size)
        adapter.updateSelection(true, selectedIds)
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

    private fun exportSelection() {
        val items = allItems.filter { it.id in selectedIds }
        if (items.isEmpty()) return
        exitSelection()
        exportItemsList(items)
    }

    private fun shareSelection() {
        val items = allItems.filter { it.id in selectedIds }
        if (items.isEmpty()) return
        exitSelection()
        shareItems(items)
    }

    private fun restoreSelection() {
        val ids = selectedIds.toList()
        if (ids.isEmpty()) return
        lifecycleScope.launch {
            repository.restoreItems(ids)
            exitSelection()
            refreshAll()
            Toast.makeText(this@VaultActivity, R.string.restored, Toast.LENGTH_SHORT).show()
        }
    }

    private fun confirmDeleteSelection() {
        val ids = selectedIds.toList()
        if (ids.isEmpty()) return
        if (viewingTrash) {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.selection_delete_title)
                .setMessage(getString(R.string.selection_delete_permanent_message, ids.size))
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
        } else {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.vault_delete_title)
                .setMessage(getString(R.string.selection_trash_message, ids.size))
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.trash_move) { _, _ ->
                    lifecycleScope.launch {
                        repository.moveToTrash(ids)
                        exitSelection()
                        refreshAll()
                        Toast.makeText(this@VaultActivity, R.string.trashed, Toast.LENGTH_SHORT).show()
                    }
                }
                .show()
        }
    }

    // endregion

    // region Sort, grid, folders, categories and item dialogs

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
        SortMode.FAVORITE -> R.string.sort_favorite
    }

    private fun showGridSizeDialog() {
        val options = (MIN_GRID_COLUMNS..MAX_GRID_COLUMNS).toList()
        val labels = options.map { getString(R.string.grid_columns, it) }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.action_grid_size)
            .setSingleChoiceItems(labels, options.indexOf(gridColumns).coerceAtLeast(0)) { dialog, which ->
                dialog.dismiss()
                val columns = options[which]
                if (columns != gridColumns) {
                    gridColumns = columns
                    getSharedPreferences(PREFS_UI, Context.MODE_PRIVATE)
                        .edit()
                        .putInt(KEY_GRID_COLUMNS, columns)
                        .apply()
                    (binding.recyclerView.layoutManager as? GridLayoutManager)?.spanCount = columns
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showMigrateDialog() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.migrate_title)
            .setMessage(R.string.migrate_message)
            .setPositiveButton(R.string.migrate_pick_files) { _, _ ->
                VaultSession.enterExternalFlow()
                runCatching { documentPicker.launch(arrayOf("*/*")) }.onFailure { VaultSession.exitExternalFlow() }
            }
            .setNeutralButton(R.string.migrate_pick_folder) { _, _ ->
                VaultSession.enterExternalFlow()
                runCatching { folderPicker.launch(null) }.onFailure { VaultSession.exitExternalFlow() }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showNewFolderDialog() {
        showNameDialog(
            getString(R.string.folder_new_title),
            getString(R.string.folder_name_hint),
            getString(R.string.folder_name_error),
            ""
        ) { name ->
            lifecycleScope.launch {
                repository.createFolder(name)
                refreshAll()
            }
        }
    }

    private fun showNameDialog(
        title: String,
        hint: String,
        errorText: String,
        initial: String,
        onConfirm: (String) -> Unit
    ) {
        val dialogBinding = DialogTextInputBinding.inflate(LayoutInflater.from(this))
        dialogBinding.inputLayout.hint = hint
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
                    dialogBinding.inputLayout.error = errorText
                } else {
                    onConfirm(name)
                    dialog.dismiss()
                }
            }
        }
        dialog.show()
    }

    private fun showFolderOptions(folder: VaultFolder) {
        val options = arrayOf(
            getString(R.string.folder_rename),
            getString(R.string.folder_export),
            getString(R.string.delete)
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(folder.name)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> showNameDialog(
                        getString(R.string.folder_rename),
                        getString(R.string.folder_name_hint),
                        getString(R.string.folder_name_error),
                        folder.name
                    ) { name ->
                        lifecycleScope.launch {
                            repository.renameFolder(folder.id, name)
                            refreshAll()
                        }
                    }
                    1 -> exportFolder(folder)
                    2 -> confirmDeleteFolder(folder)
                }
            }
            .show()
    }

    private fun exportFolder(folder: VaultFolder) {
        val items = allItems.filter { it.folderId == folder.id && it.deletedAt == null }
        if (items.isEmpty()) {
            Toast.makeText(this, R.string.folder_export_empty, Toast.LENGTH_SHORT).show()
            return
        }
        exportItemsList(items)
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

    private fun showCategoryManageDialog() {
        val entries = ArrayList<String>()
        entries.add(getString(R.string.category_add))
        customCategories.forEach { entries.add(it.name) }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.category_manage_title)
            .setItems(entries.toTypedArray()) { _, which ->
                if (which == 0) showNewCategoryDialog() else showCategoryOptions(customCategories[which - 1])
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showNewCategoryDialog() {
        showNameDialog(
            getString(R.string.category_new_title),
            getString(R.string.category_name_hint),
            getString(R.string.category_name_error),
            ""
        ) { name ->
            lifecycleScope.launch {
                repository.addCategory(name)
                refreshAll()
            }
        }
    }

    private fun showCategoryOptions(category: VaultCategory) {
        val options = arrayOf(getString(R.string.category_rename), getString(R.string.delete))
        MaterialAlertDialogBuilder(this)
            .setTitle(category.name)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> showNameDialog(
                        getString(R.string.category_rename),
                        getString(R.string.category_name_hint),
                        getString(R.string.category_name_error),
                        category.name
                    ) { name ->
                        lifecycleScope.launch {
                            repository.renameCategory(category.id, name)
                            refreshAll()
                        }
                    }
                    1 -> MaterialAlertDialogBuilder(this)
                        .setTitle(R.string.category_delete_title)
                        .setMessage(getString(R.string.category_delete_message, category.name))
                        .setNegativeButton(R.string.cancel, null)
                        .setPositiveButton(R.string.delete) { _, _ ->
                            lifecycleScope.launch {
                                repository.deleteCategory(category.id)
                                if (selectedFilter == MediaCategory.customKey(category.id)) {
                                    selectedFilter = null
                                    binding.categoryGroup.check(R.id.chipAll)
                                }
                                refreshAll()
                                Toast.makeText(this@VaultActivity, R.string.category_deleted, Toast.LENGTH_SHORT).show()
                            }
                        }
                        .show()
                }
            }
            .show()
    }

    private fun categoryLabel(category: String?): String {
        if (MediaCategory.isCustom(category) && category != null) {
            val id = MediaCategory.customId(category)
            return customCategories.firstOrNull { it.id == id }?.name ?: getString(R.string.cat_other)
        }
        return getString(MediaCategory.labelRes(category))
    }

    private fun showItemOptions(item: VaultItem) {
        val favoriteLabel = getString(if (item.favorite) R.string.action_unfavorite else R.string.action_favorite)
        val options = arrayOf(
            favoriteLabel,
            getString(R.string.item_rename),
            getString(R.string.item_info),
            getString(R.string.item_change_category),
            getString(R.string.item_move_folder),
            getString(R.string.action_share),
            getString(R.string.item_select_multiple),
            getString(R.string.delete)
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(item.name)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> toggleFavorite(item)
                    1 -> showRenameDialog(item)
                    2 -> showItemInfo(item)
                    3 -> showCategoryDialog(listOf(item.id), item.category)
                    4 -> showMoveDialog(listOf(item.id), item.folderId)
                    5 -> shareItems(listOf(item))
                    6 -> enterSelection(item)
                    7 -> confirmDelete(item)
                }
            }
            .show()
    }

    private fun showTrashItemOptions(item: VaultItem) {
        val options = arrayOf(
            getString(R.string.action_item_restore),
            getString(R.string.action_delete_permanent),
            getString(R.string.item_select_multiple)
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(item.name)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> restoreItem(item)
                    1 -> confirmPermanentDelete(item)
                    2 -> enterSelection(item)
                }
            }
            .show()
    }

    private fun showRenameDialog(item: VaultItem) {
        showNameDialog(
            getString(R.string.rename_title),
            getString(R.string.rename_hint),
            getString(R.string.rename_error),
            item.name
        ) { name ->
            lifecycleScope.launch {
                val renamed = repository.renameItem(item.id, name)
                if (renamed) {
                    refreshAll()
                    Toast.makeText(this@VaultActivity, R.string.renamed, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun showItemInfo(item: VaultItem) {
        val folderName = item.folderId?.let { id -> folders.firstOrNull { it.id == id }?.name }
            ?: getString(R.string.info_folder_root)
        var message = getString(
            R.string.info_message,
            item.name,
            formatBytes(item.size),
            item.mimeType,
            formatDate(item.addedAt),
            folderName,
            categoryLabel(item.category),
            getString(if (item.favorite) R.string.info_yes else R.string.info_no)
        )
        if (item.deletedAt != null) {
            message += "\n" + getString(R.string.info_trashed, formatDate(item.deletedAt))
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.info_title)
            .setMessage(message)
            .setPositiveButton(R.string.confirm, null)
            .show()
    }

    private fun formatBytes(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024) return String.format(Locale.US, "%.1f MB", mb)
        return String.format(Locale.US, "%.2f GB", mb / 1024.0)
    }

    private fun formatDate(timeMs: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(timeMs))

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
        val keys = ArrayList<String>()
        val labels = ArrayList<String>()
        MediaCategory.ALL.forEach { category ->
            keys.add(category)
            labels.add(getString(MediaCategory.labelRes(category)))
        }
        customCategories.forEach { category ->
            keys.add(MediaCategory.customKey(category.id))
            labels.add(category.name)
        }
        val checked = if (currentCategory != null) keys.indexOf(currentCategory).coerceAtLeast(0) else 0
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.item_change_category)
            .setSingleChoiceItems(labels.toTypedArray(), checked) { dialog, which ->
                dialog.dismiss()
                val category = keys[which]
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

    private fun confirmDelete(item: VaultItem) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.vault_delete_title)
            .setMessage(getString(R.string.vault_trash_message, item.name))
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.trash_move) { _, _ ->
                lifecycleScope.launch {
                    repository.moveToTrash(listOf(item.id))
                    refreshAll()
                    Toast.makeText(this@VaultActivity, R.string.trashed, Toast.LENGTH_SHORT).show()
                }
            }
            .show()
    }

    private fun confirmPermanentDelete(item: VaultItem) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.vault_delete_title)
            .setMessage(getString(R.string.item_delete_permanent_message, item.name))
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.delete) { _, _ ->
                lifecycleScope.launch {
                    repository.deleteItems(listOf(item.id))
                    refreshAll()
                    Toast.makeText(this@VaultActivity, R.string.vault_deleted, Toast.LENGTH_SHORT).show()
                }
            }
            .show()
    }

    private fun restoreItem(item: VaultItem) {
        lifecycleScope.launch {
            repository.restoreItems(listOf(item.id))
            refreshAll()
            Toast.makeText(this@VaultActivity, R.string.restored, Toast.LENGTH_SHORT).show()
        }
    }

    private fun confirmEmptyTrash() {
        val count = allItems.count { it.deletedAt != null }
        if (count == 0) return
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.trash_empty_menu_confirm_title)
            .setMessage(getString(R.string.trash_empty_menu_confirm_message, count))
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.delete) { _, _ ->
                lifecycleScope.launch {
                    repository.emptyTrash()
                    refreshAll()
                    Toast.makeText(this@VaultActivity, R.string.trash_emptied, Toast.LENGTH_SHORT).show()
                }
            }
            .show()
    }

    // endregion

    // region Duplicate photos

    private fun onRemoveDuplicatePhotos() = runPhotoScan { scanDuplicatePhotos() }

    private fun onRemoveSimilarPhotos() = runPhotoScan { scanSimilarPhotos() }

    private fun runPhotoScan(scan: () -> Unit) {
        if (ImportCoordinator.isRunning || exporting) return
        if (!hasPhotoScanAccess()) {
            photoScanAction = scan
            VaultSession.enterExternalFlow()
            runCatching { photoScanPermissions.launch(requiredPhotoScanPermissions()) }
                .onFailure {
                    photoScanAction = null
                    VaultSession.exitExternalFlow()
                }
            return
        }
        scan()
    }

    private fun scanSimilarPhotos() {
        if (exporting) return
        exporting = true
        renderOverlay()
        binding.progressText.setText(R.string.similar_scanning)
        lifecycleScope.launch {
            val uris = withContext(Dispatchers.IO) { repository.findSimilarPhotoUris() }
            exporting = false
            renderOverlay()
            if (uris.isEmpty()) {
                Toast.makeText(this@VaultActivity, R.string.similar_none, Toast.LENGTH_SHORT).show()
                return@launch
            }
            MaterialAlertDialogBuilder(this@VaultActivity)
                .setTitle(R.string.similar_delete_title)
                .setMessage(getString(R.string.similar_delete_message, uris.size))
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.delete) { _, _ ->
                    deletePhotos(uris, R.string.similar_deleted)
                }
                .show()
        }
    }

    private fun requiredPhotoScanPermissions(): Array<String> = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> arrayOf(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
        )
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> arrayOf(
            Manifest.permission.READ_MEDIA_IMAGES
        )
        else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    private fun hasPhotoScanAccess(): Boolean = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ->
            isGranted(Manifest.permission.READ_MEDIA_IMAGES) ||
                isGranted(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU ->
            isGranted(Manifest.permission.READ_MEDIA_IMAGES)
        else -> isGranted(Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    private fun scanDuplicatePhotos() {
        if (exporting) return
        exporting = true
        renderOverlay()
        binding.progressText.setText(R.string.duplicates_scanning)
        lifecycleScope.launch {
            val uris = repository.findDuplicatePhotoUris()
            exporting = false
            renderOverlay()
            if (uris.isEmpty()) {
                Toast.makeText(this@VaultActivity, R.string.duplicates_none, Toast.LENGTH_SHORT).show()
                return@launch
            }
            MaterialAlertDialogBuilder(this@VaultActivity)
                .setTitle(R.string.duplicates_delete_title)
                .setMessage(getString(R.string.duplicates_delete_message, uris.size))
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.delete) { _, _ ->
                    deletePhotos(uris, R.string.duplicates_deleted)
                }
                .show()
        }
    }

    private fun deletePhotos(uris: List<Uri>, deletedMessageRes: Int) {
        pendingPhotoDeleteMessageRes = deletedMessageRes
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            !isGranted(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        ) {
            pendingPhotoDeleteUris = uris
            VaultSession.enterExternalFlow()
            runCatching { legacyWritePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE) }
                .onFailure {
                    pendingPhotoDeleteUris = null
                    VaultSession.exitExternalFlow()
                }
            return
        }
        runPhotoDeletion(uris, deletedMessageRes)
    }

    private fun runPhotoDeletion(uris: List<Uri>, deletedMessageRes: Int) {
        deleteOriginals(uris) { deleted ->
            val message = if (deleted > 0) {
                getString(deletedMessageRes, deleted)
            } else {
                getString(R.string.duplicates_delete_failed)
            }
            Toast.makeText(this@VaultActivity, message, Toast.LENGTH_LONG).show()
        }
    }

    // region Display, import and device options

    private fun toggleGroupByDate() {
        groupByDate = !groupByDate
        getSharedPreferences(PREFS_UI, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_GROUP_BY_DATE, groupByDate).apply()
        binding.toolbar.menu.findItem(R.id.action_group_by_date)?.isChecked = groupByDate
        renderState()
    }

    private fun toggleDeleteOriginals() {
        deleteOriginals = !deleteOriginals
        getSharedPreferences(PREFS_UI, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_DELETE_ORIGINALS, deleteOriginals).apply()
        binding.toolbar.menu.findItem(R.id.action_delete_originals)?.isChecked = deleteOriginals
        Toast.makeText(
            this,
            if (deleteOriginals) R.string.delete_originals_on else R.string.delete_originals_off,
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun showStorageDialog() {
        if (exporting) return
        exporting = true
        renderOverlay()
        lifecycleScope.launch {
            val info = repository.getStorageInfo()
            exporting = false
            renderOverlay()
            val message = getString(
                R.string.storage_message,
                formatBytes(info.vaultBytes),
                info.activeCount,
                info.trashedCount,
                formatBytes(info.tempBytes)
            )
            MaterialAlertDialogBuilder(this@VaultActivity)
                .setTitle(R.string.storage_title)
                .setMessage(message)
                .setNeutralButton(R.string.storage_clean) { _, _ ->
                    lifecycleScope.launch {
                        repository.cleanTempFiles()
                        Toast.makeText(this@VaultActivity, R.string.storage_cleaned, Toast.LENGTH_SHORT).show()
                    }
                }
                .setPositiveButton(R.string.confirm, null)
                .show()
        }
    }

    private fun showAutoLockDialog() {
        val minutes = intArrayOf(0, 1, 5, 10, 30)
        val labels = minutes.map {
            if (it == 0) getString(R.string.autolock_immediate) else getString(R.string.autolock_minutes, it)
        }.toTypedArray()
        val appPrefs = getSharedPreferences(AppPreferences.FILE, Context.MODE_PRIVATE)
        val currentMs = appPrefs.getLong(AppPreferences.KEY_AUTO_LOCK_MS, 0L)
        val checked = minutes.indexOf((currentMs / 60_000L).toInt()).coerceAtLeast(0)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.action_auto_lock)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                dialog.dismiss()
                val value = minutes[which] * 60_000L
                appPrefs.edit().putLong(AppPreferences.KEY_AUTO_LOCK_MS, value).apply()
                VaultSession.autoLockTimeoutMs = value
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showDisguiseDialog() {
        val profiles = listOf(
            DisguiseManager.PROFILE_CALCULATOR,
            DisguiseManager.PROFILE_NOTES,
            DisguiseManager.PROFILE_CLOCK
        )
        val labels = arrayOf(
            getString(R.string.disguise_calculator),
            getString(R.string.disguise_notes),
            getString(R.string.disguise_clock)
        )
        val checked = profiles.indexOf(DisguiseManager.current(this)).coerceAtLeast(0)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.disguise_title)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                dialog.dismiss()
                val applied = DisguiseManager.apply(this, profiles[which])
                Toast.makeText(
                    this,
                    if (applied) R.string.disguise_changed else R.string.disguise_failed,
                    Toast.LENGTH_LONG
                ).show()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    // endregion

    // endregion

    // region Export and share

    private fun exportItemsList(items: List<VaultItem>) {
        if (items.isEmpty() || exporting) return
        exporting = true
        renderOverlay()
        binding.progressText.text = getString(R.string.export_progress, 1, items.size)
        lifecycleScope.launch {
            var ok = 0
            for ((index, item) in items.withIndex()) {
                binding.progressText.text = getString(R.string.export_progress, index + 1, items.size)
                if (repository.exportToGallery(item).isSuccess) ok++
            }
            exporting = false
            renderOverlay()
            val message = when {
                ok == items.size -> getString(R.string.export_many_ok, ok)
                ok > 0 -> getString(R.string.export_many_partial, ok, items.size - ok)
                else -> getString(R.string.export_many_failed)
            }
            Toast.makeText(this@VaultActivity, message, Toast.LENGTH_LONG).show()
        }
    }

    private fun shareItems(items: List<VaultItem>) {
        if (items.isEmpty()) return
        lifecycleScope.launch {
            val files = repository.prepareShare(items).getOrNull()
            if (files.isNullOrEmpty()) {
                Toast.makeText(this@VaultActivity, R.string.share_failed, Toast.LENGTH_SHORT).show()
            } else {
                ShareHelper.share(this@VaultActivity, files)
            }
        }
    }

    // endregion

    // region Picker and import

    /** Imports photos/videos shared from the gallery once the vault has been unlocked. */
    private fun importPendingShare() {
        if (!VaultSession.isUnlocked || ImportCoordinator.isRunning || exporting) return
        val shared = PendingShare.take()
        if (shared.isEmpty()) return
        // Wait for the first layout so progress and dialogs have a window to attach to.
        binding.root.post {
            if (ImportCoordinator.isRunning || exporting) {
                // An import started in the meantime: keep the share for the next idle moment.
                PendingShare.addAll(shared)
            } else {
                importMedia(shared)
            }
        }
    }

    private fun launchPicker() {
        if (ImportCoordinator.isRunning || exporting) return
        if (hasMediaAccess()) {
            openPickerScreen()
        } else {
            VaultSession.enterExternalFlow()
            mediaPermissions.launch(requiredMediaPermissions())
        }
    }

    private fun openPickerScreen() {
        if (!VaultSession.isUnlocked || !hasMediaAccess()) return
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

    private fun observeImportState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    ImportCoordinator.progress.collect { renderOverlay() }
                }
                launch {
                    ImportCoordinator.completion.collect { completion ->
                        if (completion != null) handleImportCompletion(completion)
                    }
                }
            }
        }
    }

    private fun renderOverlay() {
        if (!::binding.isInitialized) return
        val progress = ImportCoordinator.progress.value
        val show = progress != null || exporting
        binding.progressOverlay.isVisible = show
        binding.addFab.isEnabled = !show && !selectionMode
        if (progress != null) {
            binding.progressText.text = formatImportProgress(progress)
        }
    }

    private fun formatImportProgress(progress: ImportCoordinator.Progress): String {
        return if (progress.totalBytes > 0) {
            val percent = ((progress.copied * 100) / progress.totalBytes).toInt().coerceIn(0, 100)
            getString(R.string.vault_importing_progress, progress.position, progress.total, percent)
        } else {
            getString(
                R.string.vault_importing_bytes,
                progress.position,
                progress.total,
                progress.copied / (1024 * 1024)
            )
        }
    }

    private fun handleImportCompletion(completion: ImportCoordinator.Completion) {
        if (ImportCoordinator.completion.value !== completion) return
        val taken = ImportCoordinator.takeCompletion() ?: return
        if (taken.pendingDeleteUris.isNotEmpty()) {
            exporting = true
            renderOverlay()
            binding.progressText.setText(R.string.vault_deleting_originals)
            deleteOriginals(taken.pendingDeleteUris) { deleted ->
                exporting = false
                finishImport(
                    taken.imported,
                    taken.failed,
                    taken.deletedOriginals + deleted,
                    taken.failedDetails,
                    taken.skipped
                )
            }
        } else {
            finishImport(taken.imported, taken.failed, taken.deletedOriginals, taken.failedDetails, taken.skipped)
        }
    }

    private fun finishImport(
        imported: Int,
        failedImports: Int,
        deleted: Int,
        failedDetails: List<String>,
        skipped: Int
    ) {
        renderOverlay()
        refreshAll()
        val parts = ArrayList<String>()
        if (imported > 0) {
            if (deleted >= imported) {
                parts.add(resources.getQuantityString(R.plurals.vault_hide_ok, imported, imported))
            } else {
                parts.add(getString(R.string.vault_hide_keep_original, imported, imported - deleted))
            }
        }
        if (skipped > 0) {
            parts.add(getString(R.string.import_skipped, skipped))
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
        // A share that arrived while the previous import was running can start now.
        importPendingShare()
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            VaultSession.enterExternalFlow()
            runCatching { notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS) }
                .onFailure { VaultSession.exitExternalFlow() }
        }
    }

    private fun importMedia(uris: List<Uri>) {
        if (ImportCoordinator.isRunning || exporting || uris.isEmpty()) return
        val targetFolder = currentFolderId
        lifecycleScope.launch {
            if (uris.size == 1) {
                val meta = repository.inspectSource(uris[0])
                val duplicate = repository.findDuplicate(meta.safeName, meta.size)
                if (duplicate == null) {
                    startImport(uris, emptyList(), 0, targetFolder)
                } else {
                    showDuplicateDialog(uris, listOf(uris[0] to duplicate), targetFolder)
                }
                return@launch
            }
            val duplicates = withContext(Dispatchers.IO) {
                uris.mapNotNull { uri ->
                    val meta = repository.inspectSource(uri)
                    val duplicate = repository.findDuplicate(meta.safeName, meta.size)
                    if (duplicate != null) Pair(uri, duplicate) else null
                }
            }
            if (duplicates.isEmpty()) {
                startImport(uris, emptyList(), 0, targetFolder)
            } else {
                showDuplicateDialog(uris, duplicates, targetFolder)
            }
        }
    }

    private fun showDuplicateDialog(
        uris: List<Uri>,
        duplicates: List<Pair<Uri, VaultItem>>,
        targetFolder: String?
    ) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.import_duplicate_title)
            .setMessage(getString(R.string.import_duplicate_message, duplicates.size))
            .setPositiveButton(R.string.import_overwrite) { _, _ ->
                startImport(uris, duplicates.map { it.second.id }, 0, targetFolder)
            }
            .setNeutralButton(R.string.import_skip) { _, _ ->
                val duplicateUris = duplicates.map { it.first }.toSet()
                startImport(uris.filterNot { it in duplicateUris }, emptyList(), duplicates.size, targetFolder)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun startImport(uris: List<Uri>, overwriteIds: List<String>, skipped: Int, folderId: String?) {
        if (uris.isEmpty()) {
            if (skipped > 0) {
                Toast.makeText(this, getString(R.string.import_skipped, skipped), Toast.LENGTH_LONG).show()
            }
            return
        }
        if (ImportCoordinator.isRunning) return
        requestNotificationPermissionIfNeeded()
        val slot = VaultSession.vaultSlot
        lifecycleScope.launch {
            if (overwriteIds.isNotEmpty()) repository.deleteItems(overwriteIds)
            runCatching {
                ImportService.start(this@VaultActivity, ArrayList(uris), folderId, slot, skipped, deleteOriginals)
            }.onFailure {
                Toast.makeText(this@VaultActivity, R.string.vault_import_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun collectDirectory(treeUri: Uri) {
        if (ImportCoordinator.isRunning) return
        exporting = true
        renderOverlay()
        binding.progressText.setText(R.string.picker_folder_loading)
        lifecycleScope.launch {
            val uris = withContext(Dispatchers.IO) { collectTreeUris(treeUri) }
            exporting = false
            renderOverlay()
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
                // Skip gallery marker files used by other hider apps to hide folders.
                if (child.name == ".nomedia") continue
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
            VaultSession.exitExternalFlow()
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

    // region PIN, decoy vault, biometric and backup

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
                val current = dialogBinding.currentPinInput.text?.toString().orEmpty()
                val pin = dialogBinding.newPinInput.text?.toString().orEmpty()
                val confirm = dialogBinding.confirmPinInput.text?.toString().orEmpty()
                dialogBinding.currentPinLayout.error = null
                dialogBinding.newPinLayout.error = null
                dialogBinding.confirmPinLayout.error = null
                when {
                    pinManager.verifySlot(current) != VaultSession.SLOT_MAIN -> {
                        dialogBinding.currentPinLayout.error = getString(R.string.pin_error_current)
                    }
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

    private fun showDecoyPinDialog() {
        val dialogBinding = DialogTextInputBinding.inflate(LayoutInflater.from(this))
        dialogBinding.inputLayout.hint = getString(R.string.decoy_pin_hint)
        dialogBinding.inputEdit.inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        val builder = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.decoy_pin_title)
            .setView(dialogBinding.root)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.confirm, null)
        if (pinManager.hasDecoyPin()) builder.setNeutralButton(R.string.decoy_pin_remove, null)
        val dialog = builder.create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val text = dialogBinding.inputEdit.text?.toString().orEmpty()
                when {
                    text.length !in PinManager.MIN_LENGTH..PinManager.MAX_LENGTH || !text.all { it.isDigit() } -> {
                        dialogBinding.inputLayout.error = getString(
                            R.string.pin_error_length,
                            PinManager.MIN_LENGTH,
                            PinManager.MAX_LENGTH
                        )
                    }
                    pinManager.verifySlot(text) == VaultSession.SLOT_MAIN -> {
                        dialogBinding.inputLayout.error = getString(R.string.decoy_pin_same_error)
                    }
                    else -> {
                        pinManager.setDecoyPin(text)
                        dialog.dismiss()
                        Toast.makeText(this, R.string.decoy_pin_set, Toast.LENGTH_LONG).show()
                    }
                }
            }
            if (pinManager.hasDecoyPin()) {
                dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                    pinManager.clearDecoyPin()
                    dialog.dismiss()
                    Toast.makeText(this, R.string.decoy_pin_removed, Toast.LENGTH_SHORT).show()
                }
            }
        }
        dialog.show()
    }

    private fun toggleBiometric() {
        if (pinManager.isBiometricEnabled()) {
            pinManager.setBiometricEnabled(false)
            updateBiometricMenuTitle()
            Toast.makeText(this, R.string.biometric_disabled, Toast.LENGTH_SHORT).show()
            return
        }
        if (!BiometricHelper.isAvailable(this)) {
            Toast.makeText(this, R.string.biometric_unavailable, Toast.LENGTH_SHORT).show()
            return
        }
        BiometricHelper.show(
            this,
            onSuccess = {
                pinManager.setBiometricEnabled(true)
                updateBiometricMenuTitle()
                Toast.makeText(this, R.string.biometric_enabled, Toast.LENGTH_LONG).show()
            },
            onError = {
                Toast.makeText(this, R.string.biometric_failed, Toast.LENGTH_SHORT).show()
            }
        )
    }

    private fun showPasswordDialog(titleRes: Int, hintRes: Int, onConfirm: (String) -> Unit) {
        val dialogBinding = DialogTextInputBinding.inflate(LayoutInflater.from(this))
        dialogBinding.inputLayout.hint = getString(hintRes)
        dialogBinding.inputEdit.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(titleRes)
            .setView(dialogBinding.root)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.confirm, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val text = dialogBinding.inputEdit.text?.toString().orEmpty()
                if (text.length < BackupCodec.MIN_PASSWORD_LENGTH) {
                    dialogBinding.inputLayout.error = getString(R.string.backup_password_error)
                } else {
                    onConfirm(text)
                    dialog.dismiss()
                }
            }
        }
        dialog.show()
    }

    private fun askBackupPassword() {
        showPasswordDialog(R.string.backup_password_set_title, R.string.backup_password_hint) { password ->
            pendingBackupPassword = password
            VaultSession.enterExternalFlow()
            runCatching { backupCreate.launch("calchider_backup_${backupTimestamp()}.chb") }
                .onFailure {
                    pendingBackupPassword = null
                    VaultSession.exitExternalFlow()
                }
        }
    }

    private fun backupTimestamp(): String =
        SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())

    private fun startBackup(uri: Uri, password: String) {
        if (exporting) return
        exporting = true
        renderOverlay()
        binding.progressText.setText(R.string.backup_running)
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val stream = contentResolver.openOutputStream(uri) ?: throw IOException("open failed")
                    stream.use { out -> repository.createBackup(out, password).getOrThrow() }
                }
            }
            exporting = false
            renderOverlay()
            Toast.makeText(
                this@VaultActivity,
                if (result.isSuccess) R.string.backup_ok else R.string.backup_failed,
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun onRestoreFilePicked(uri: Uri) {
        showPasswordDialog(R.string.backup_password_input_title, R.string.backup_password_hint) { password ->
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.restore_confirm_title)
                .setMessage(R.string.restore_confirm_message)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.confirm) { _, _ -> performRestore(uri, password) }
                .show()
        }
    }

    private fun performRestore(uri: Uri, password: String) {
        if (exporting) return
        exporting = true
        renderOverlay()
        binding.progressText.setText(R.string.restore_running)
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val stream = contentResolver.openInputStream(uri) ?: throw IOException("open failed")
                    stream.use { input -> repository.restoreBackup(input, password).getOrThrow() }
                }
            }
            exporting = false
            renderOverlay()
            if (result.isSuccess) {
                Toast.makeText(
                    this@VaultActivity,
                    getString(R.string.restore_ok, result.getOrDefault(0)),
                    Toast.LENGTH_LONG
                ).show()
                refreshAll()
            } else {
                Toast.makeText(this@VaultActivity, R.string.restore_failed, Toast.LENGTH_LONG).show()
            }
        }
    }

    // endregion

    private fun redirectToCalculator() {
        startActivity(
            Intent(this, CalculatorActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        )
        finish()
    }

    companion object {
        private const val FILTER_FAVORITE = "favorite"
        private const val MAX_TREE_FILES = 1000
        private const val MAX_TREE_DEPTH = 16
        private const val PREFS_UI = "vault_ui"
        private const val KEY_SORT = "sort"
        private const val KEY_GRID_COLUMNS = "grid_columns"
        private const val KEY_GROUP_BY_DATE = "group_by_date"
        private const val KEY_DELETE_ORIGINALS = "delete_originals"
        private const val MIN_GRID_COLUMNS = 2
        private const val MAX_GRID_COLUMNS = 5
        private const val TAG_CUSTOM_CHIP = "custom_category_chip"
    }
}
