package com.redmola.calchider.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.ImageView
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import com.redmola.calchider.R
import com.redmola.calchider.data.VaultItem
import com.redmola.calchider.data.VaultRepository
import com.redmola.calchider.databinding.ItemDateHeaderBinding
import com.redmola.calchider.databinding.ItemMediaBinding
import com.redmola.calchider.util.DateGrouper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class MediaAdapter(
    private val repository: VaultRepository,
    private val onClick: (VaultItem) -> Unit,
    private val onLongClick: (VaultItem) -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private sealed class Row {
        data class Header(val label: String) : Row()
        data class Item(val item: VaultItem) : Row()
    }

    private val rows = ArrayList<Row>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var selectionMode = false
    private var selectedIds: Set<String> = emptySet()

    /** [groupByDate] inserts a date header row before each day/week/month group. */
    fun submit(items: List<VaultItem>, groupByDate: Boolean = false) {
        rows.clear()
        if (groupByDate) {
            val now = System.currentTimeMillis()
            var lastLabel: String? = null
            for (item in items) {
                val label = DateGrouper.label(item.addedAt, now)
                if (label != lastLabel) {
                    rows.add(Row.Header(label))
                    lastLabel = label
                }
                rows.add(Row.Item(item))
            }
        } else {
            for (item in items) rows.add(Row.Item(item))
        }
        notifyDataSetChanged()
    }

    fun isHeader(position: Int): Boolean = rows.getOrNull(position) is Row.Header

    fun updateSelection(mode: Boolean, ids: Set<String>) {
        val snapshot = ids.toSet()
        if (selectionMode == mode && selectedIds == snapshot) return
        selectionMode = mode
        selectedIds = snapshot
        notifyDataSetChanged()
    }

    override fun getItemViewType(position: Int): Int =
        if (rows[position] is Row.Header) TYPE_HEADER else TYPE_ITEM

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == TYPE_HEADER) {
            HeaderViewHolder(ItemDateHeaderBinding.inflate(inflater, parent, false))
        } else {
            MediaViewHolder(ItemMediaBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = rows[position]) {
            is Row.Header -> (holder as HeaderViewHolder).bind(row.label)
            is Row.Item -> (holder as MediaViewHolder).bind(row.item)
        }
    }

    override fun getItemCount(): Int = rows.size

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        super.onDetachedFromRecyclerView(recyclerView)
        scope.cancel()
    }

    inner class HeaderViewHolder(private val binding: ItemDateHeaderBinding) : RecyclerView.ViewHolder(binding.root) {
        fun bind(label: String) {
            binding.dateHeader.text = label
        }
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

    companion object {
        private const val TYPE_HEADER = 0
        private const val TYPE_ITEM = 1
    }
}
