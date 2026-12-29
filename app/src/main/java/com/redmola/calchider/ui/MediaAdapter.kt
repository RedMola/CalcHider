package com.redmola.calchider.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.ImageView
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import com.redmola.calchider.R
import com.redmola.calchider.data.VaultItem
import com.redmola.calchider.data.VaultRepository
import com.redmola.calchider.databinding.ItemMediaBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class MediaAdapter(
    private val repository: VaultRepository,
    private val onClick: (VaultItem) -> Unit,
    private val onLongClick: (VaultItem) -> Unit
) : RecyclerView.Adapter<MediaAdapter.MediaViewHolder>() {

    private val items = ArrayList<VaultItem>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var selectionMode = false
    private var selectedIds: Set<String> = emptySet()

    fun submit(newItems: List<VaultItem>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    fun updateSelection(mode: Boolean, ids: Set<String>) {
        val snapshot = ids.toSet()
        if (selectionMode == mode && selectedIds == snapshot) return
        selectionMode = mode
        selectedIds = snapshot
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): MediaViewHolder {
        val binding = ItemMediaBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return MediaViewHolder(binding)
    }

    override fun onBindViewHolder(holder: MediaViewHolder, position: Int) {
        holder.bind(items[position])
    }

    override fun getItemCount(): Int = items.size

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        super.onDetachedFromRecyclerView(recyclerView)
        scope.cancel()
    }

    inner class MediaViewHolder(private val binding: ItemMediaBinding) : RecyclerView.ViewHolder(binding.root) {
        fun bind(item: VaultItem) {
            val selecting = selectionMode
            val selected = selecting && selectedIds.contains(item.id)
            binding.selectIcon.isVisible = selecting
            binding.selectIcon.setImageResource(
                if (selected) R.drawable.ic_check_circle else R.drawable.ic_unselected_circle
            )
            binding.thumbImage.alpha = if (selected) 0.55f else 1f
            binding.videoBadge.isVisible = item.isVideo
            binding.thumbImage.tag = item.id
            binding.thumbImage.scaleType = ImageView.ScaleType.FIT_CENTER
            binding.thumbImage.setImageResource(
                when {
                    item.isVideo -> R.drawable.ic_video_placeholder
                    item.mimeType.startsWith("image/") -> R.drawable.ic_image_placeholder
                    else -> R.drawable.ic_file_placeholder
                }
            )
            binding.root.setOnClickListener { onClick(item) }
            binding.root.setOnLongClickListener {
                onLongClick(item)
                true
            }
            scope.launch {
                val bitmap = repository.loadThumbnail(item.id)
                if (bitmap != null && binding.thumbImage.tag == item.id) {
                    binding.thumbImage.scaleType = ImageView.ScaleType.CENTER_CROP
                    binding.thumbImage.setImageBitmap(bitmap)
                }
            }
        }
    }
}
