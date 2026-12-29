package com.redmola.calchider.vault

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.redmola.calchider.CalculatorActivity
import com.redmola.calchider.R
import com.redmola.calchider.data.PinManager
import com.redmola.calchider.data.VaultItem
import com.redmola.calchider.data.VaultRepository
import com.redmola.calchider.databinding.ActivityVaultBinding
import com.redmola.calchider.databinding.DialogChangePinBinding
import com.redmola.calchider.security.VaultSession
import com.redmola.calchider.ui.GridSpacingDecoration
import com.redmola.calchider.ui.MediaAdapter
import kotlinx.coroutines.launch

class VaultActivity : AppCompatActivity() {

    private lateinit var binding: ActivityVaultBinding
    private lateinit var repository: VaultRepository
    private lateinit var pinManager: PinManager
    private lateinit var adapter: MediaAdapter
    private var importing = false

    private val pickMedia = registerForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(MAX_PICK_COUNT)
    ) { uris ->
        if (uris.isNotEmpty()) importMedia(uris)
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
            onLongClick = { item -> confirmDelete(item) }
        )
        binding.recyclerView.layoutManager = GridLayoutManager(this, GRID_COLUMNS)
        binding.recyclerView.adapter = adapter
        binding.recyclerView.addItemDecoration(
            GridSpacingDecoration(resources.getDimensionPixelSize(R.dimen.grid_spacing))
        )

        binding.toolbar.setNavigationOnClickListener { finish() }
        binding.toolbar.inflateMenu(R.menu.menu_vault)
        binding.toolbar.setOnMenuItemClickListener { menuItem ->
            when (menuItem.itemId) {
                R.id.action_change_pin -> {
                    showChangePinDialog()
                    true
                }
                else -> false
            }
        }
        binding.addFab.setOnClickListener { launchPicker() }
    }

    override fun onStart() {
        super.onStart()
        if (!VaultSession.isUnlocked) redirectToCalculator()
    }

    override fun onResume() {
        super.onResume()
        VaultSession.exitExternalFlow()
        if (VaultSession.isUnlocked) refresh()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing) VaultSession.lock()
    }

    private fun refresh() {
        lifecycleScope.launch {
            val items = repository.loadItems()
            adapter.submit(items)
            binding.emptyView.isVisible = items.isEmpty()
            binding.recyclerView.isVisible = items.isNotEmpty()
            binding.toolbar.subtitle = if (items.isEmpty()) {
                null
            } else {
                resources.getQuantityString(R.plurals.vault_count, items.size, items.size)
            }
        }
    }

    private fun launchPicker() {
        if (importing) return
        VaultSession.enterExternalFlow()
        pickMedia.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
    }

    private fun importMedia(uris: List<Uri>) {
        importing = true
        binding.addFab.isEnabled = false
        binding.progressOverlay.isVisible = true
        lifecycleScope.launch {
            var success = 0
            var failure = 0
            for (uri in uris) {
                binding.progressText.text = resources.getQuantityString(
                    R.plurals.vault_importing,
                    uris.size,
                    success + failure + 1,
                    uris.size
                )
                val result = repository.importUri(uri)
                if (result.isSuccess) success++ else failure++
            }
            importing = false
            binding.addFab.isEnabled = true
            binding.progressOverlay.isVisible = false
            refresh()
            val message = if (failure == 0 && success > 0) {
                resources.getQuantityString(R.plurals.vault_import_ok, success, success)
            } else {
                getString(R.string.vault_import_partial, success, failure)
            }
            Toast.makeText(this@VaultActivity, message, Toast.LENGTH_SHORT).show()
        }
    }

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
                    refresh()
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
        private const val MAX_PICK_COUNT = 50
    }
}
