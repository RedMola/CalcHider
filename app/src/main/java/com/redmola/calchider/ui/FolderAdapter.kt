package com.redmola.calchider.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.redmola.calchider.R
import com.redmola.calchider.data.VaultFolder
import com.redmola.calchider.data.VaultRepository
import com.redmola.calchider.databinding.ItemFolderBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

data class FolderRow(val folder: VaultFolder, val count: Int, val coverId: String? = null)

class FolderAdapter(
    private val repository: VaultRepository,
    private val onClick: (VaultFolder) -> Unit,
    private val onLongClick: (VaultFolder) -> Unit
) : RecyclerView.Adapter<FolderAdapter.FolderViewHolder>() {

    private val rows = ArrayList<FolderRow>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    fun submit(newRows: List<FolderRow>) {
        rows.clear()
        rows.addAll(newRows)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): FolderViewHolder {
        val binding = ItemFolderBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return FolderViewHolder(binding)
    }

    override fun onBindViewHolder(holder: FolderViewHolder, position: Int) {
        holder.bind(rows[position])
    }

    override fun getItemCount(): Int = rows.size

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        super.onDetachedFromRecyclerView(recyclerView)
        scope.cancel()
    }

    inner class FolderViewHolder(private val binding: ItemFolderBinding) : RecyclerView.ViewHolder(binding.root) {
        fun bind(row: FolderRow) {
            binding.folderName.text = row.folder.name
            binding.folderCount.text = binding.root.context.resources.getQuantityString(
                R.plurals.vault_count, row.count, row.count
            )
            val coverId = row.coverId
            binding.folderCover.tag = coverId
            binding.folderCover.setImageResource(R.drawable.ic_folder)
            if (coverId != null) {
                scope.launch {
                    val bitmap = repository.loadThumbnail(coverId)
                    if (bitmap != null && binding.folderCover.tag == coverId) {
                        binding.folderCover.setImageBitmap(bitmap)
                    }
                }
            }
            binding.root.setOnClickListener { onClick(row.folder) }
            binding.root.setOnLongClickListener {
                onLongClick(row.folder)
                true
            }
        }
    }
}
