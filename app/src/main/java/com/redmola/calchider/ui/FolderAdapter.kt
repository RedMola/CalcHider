package com.redmola.calchider.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.redmola.calchider.R
import com.redmola.calchider.data.VaultFolder
import com.redmola.calchider.databinding.ItemFolderBinding

data class FolderRow(val folder: VaultFolder, val count: Int)

class FolderAdapter(
    private val onClick: (VaultFolder) -> Unit,
    private val onLongClick: (VaultFolder) -> Unit
) : RecyclerView.Adapter<FolderAdapter.FolderViewHolder>() {

    private val rows = ArrayList<FolderRow>()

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

    inner class FolderViewHolder(private val binding: ItemFolderBinding) : RecyclerView.ViewHolder(binding.root) {
        fun bind(row: FolderRow) {
            binding.folderName.text = row.folder.name
            binding.folderCount.text = binding.root.context.resources.getQuantityString(
                R.plurals.vault_count, row.count, row.count
            )
            binding.root.setOnClickListener { onClick(row.folder) }
            binding.root.setOnLongClickListener {
                onLongClick(row.folder)
                true
            }
        }
    }
}
