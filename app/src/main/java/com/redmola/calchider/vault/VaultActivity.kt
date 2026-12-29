package com.redmola.calchider.vault

import android.Manifest
import android.app.Activity
import android.app.RecoverableSecurityException
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.view.LayoutInflater
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.core.view.isVisible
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
import kotlinx.coroutines.launch

class VaultActivity : AppCompatActivity() {

    private lateinit var binding: ActivityVaultBinding
    private lateinit var repository: VaultRepository
    private lateinit var pinManager: PinManager
    private lateinit var adapter: MediaAdapter
    private lateinit var folderAdapter: FolderAdapter

    private var importing = false
    private var allItems: List<VaultItem> = emptyList()
    private var folders: List<VaultFolder> = emptyList()
    private var currentFolderId: String? = null
    private var selectedCategory: String? = null

    private var deleteBatchMode = false
    private var deleteTotal = 0
    private var deleteSuccess = 0
    private val deleteQueue = ArrayDeque<Uri>()
    private var deleteFinishedCallback: ((Int) -> Unit)? = null

    private val pickerResult = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val uris = result.data?.let {
                IntentCompat.getParcelableArrayListExtra(it, PickerActivity.EXTRA_URIS, Uri::class.java)
            }.orEmpty()
            if (uris.isNotEmpty()) importMedia(uris)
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
            val deleted = if (result.resultCode == Activity.RESULT_OK) deleteTotal else 0
            finishDeletion(deleted)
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

        adapter = MediaAdapter(
            repository = repository,
            onClick = { item -> openViewer(item) },
            onLongClick = { item -> showItemOptions(item) }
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
            selectedCategory = categoryForChip(checkedIds.firstOrNull())
            renderState()
        }

        binding.toolbar.setNavigationOnClickListener {
            if (currentFolderId != null) closeFolder() else finish()
        }
        binding.toolbar.inflateMenu(R.menu.menu_vault)
        binding.toolbar.setOnMenuItemClickListener { menuItem ->
            when (menuItem.itemId) {
                R.id.action_new_folder -> {
                    showNewFolderDialog()
                    true
                }
                R.id.action_change_pin -> {
                    showChangePinDialog()
                    true
                }
                else -> false
            }
        }
        binding.addFolderButton.setOnClickListener { showNewFolderDialog() }
        binding.addFab.setOnClickListener { launchPicker() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (currentFolderId != null) {
                    closeFolder()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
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

    // region State and filtering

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
        binding.toolbar.title = if (atRoot) getString(R.string.vault_title) else folder?.name.orEmpty()
        binding.foldersSection.isVisible = atRoot
        if (atRoot) {
            folderAdapter.submit(
                folders.map { f -> FolderRow(f, allItems.count { it.folderId == f.id }) }
            )
        }
        val visible = allItems
            .filter { it.folderId == currentFolderId && (selectedCategory == null || it.category == selectedCategory) }
            .sortedByDescending { it.addedAt }
        adapter.submit(visible)
        binding.toolbar.subtitle = if (visible.isEmpty()) {
            null
        } else {
            resources.getQuantityString(R.plurals.vault_count, visible.size, visible.size)
        }
        binding.emptyView.isVisible = visible.isEmpty()
        binding.recyclerView.isVisible = visible.isNotEmpty()
        updateEmptyText(atRoot)
    }

    private fun updateEmptyText(atRoot: Boolean) {
        val titleRes: Int
        val hintRes: Int
        when {
            atRoot && selectedCategory == null -> {
                titleRes = R.string.vault_empty_title
                hintRes = R.string.vault_empty_hint
            }
            atRoot || selectedCategory != null -> {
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

    private fun categoryForChip(chipId: Int?): String? = when (chipId) {
        R.id.chipPhoto -> MediaCategory.PHOTO
        R.id.chipVideo -> MediaCategory.VIDEO
        R.id.chipScreenshot -> MediaCategory.SCREENSHOT
        R.id.chipDownload -> MediaCategory.DOWNLOAD
        R.id.chipOther -> MediaCategory.OTHER
        else -> null
    }

    private fun openFolder(folder: VaultFolder) {
        currentFolderId = folder.id
        renderState()
    }

    private fun closeFolder() {
        currentFolderId = null
        renderState()
    }

    // endregion

    // region Folders and categories UI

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
        val options = arrayOf(
            getString(R.string.item_change_category),
            getString(R.string.item_move_folder),
            getString(R.string.delete)
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(item.name)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> showCategoryDialog(item)
                    1 -> showMoveDialog(item)
                    2 -> confirmDelete(item)
                }
            }
            .show()
    }

    private fun showCategoryDialog(item: VaultItem) {
        val categories = MediaCategory.ALL
        val labels = categories.map { getString(MediaCategory.labelRes(it)) }.toTypedArray()
        val checked = categories.indexOf(item.category).coerceAtLeast(0)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.item_change_category)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                dialog.dismiss()
                val category = categories[which]
                if (category != item.category) {
                    lifecycleScope.launch {
                        repository.updateCategory(item.id, category)
                        refreshAll()
                    }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showMoveDialog(item: VaultItem) {
        val names = ArrayList<String>()
        val ids = ArrayList<String?>()
        names.add(getString(R.string.folder_root))
        ids.add(null)
        folders.forEach { folder ->
            names.add(folder.name)
            ids.add(folder.id)
        }
        val checked = ids.indexOf(item.folderId).coerceAtLeast(0)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.item_move_folder)
            .setSingleChoiceItems(names.toTypedArray(), checked) { dialog, which ->
                dialog.dismiss()
                val target = ids[which]
                if (target != item.folderId) {
                    lifecycleScope.launch {
                        repository.moveItem(item.id, target)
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
            for (uri in uris) {
                binding.progressText.text = resources.getQuantityString(
                    R.plurals.vault_importing,
                    uris.size,
                    success + failure + 1,
                    uris.size
                )
                val result = repository.importUri(uri, targetFolder)
                if (result.isSuccess) {
                    success++
                    importedUris.add(uri)
                } else {
                    failure++
                }
            }
            if (importedUris.isEmpty()) {
                finishImport(success, failure, 0)
            } else {
                binding.progressText.text = getString(R.string.vault_deleting_originals)
                deleteOriginals(importedUris) { deleted ->
                    finishImport(success, failure, deleted)
                }
            }
        }
    }

    private fun finishImport(imported: Int, failedImports: Int, deleted: Int) {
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
            parts.add(getString(R.string.vault_import_failed, failedImports))
        }
        if (parts.isNotEmpty()) {
            Toast.makeText(this, parts.joinToString(" "), Toast.LENGTH_LONG).show()
        }
    }

    // endregion

    // region Delete originals from MediaStore

    private fun deleteOriginals(uris: List<Uri>, onFinished: (Int) -> Unit) {
        deleteFinishedCallback = onFinished
        deleteTotal = uris.size
        deleteSuccess = 0
        deleteQueue.clear()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            deleteBatchMode = true
            val sender = runCatching {
                MediaStore.createDeleteRequest(contentResolver, uris).intentSender
            }.getOrNull()
            if (sender == null || !launchDeleteSender(sender)) {
                finishDeletion(0)
            }
        } else {
            deleteBatchMode = false
            deleteQueue.addAll(uris)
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
        startActivity(
            Intent(this, ViewerActivity::class.java)
                .putExtra(ViewerActivity.EXTRA_ITEM_ID, item.id)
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
    }
}
