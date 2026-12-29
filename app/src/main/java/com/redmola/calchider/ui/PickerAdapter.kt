package com.redmola.calchider.ui

import android.content.ContentResolver
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.ImageView
import androidx.recyclerview.widget.RecyclerView
import com.redmola.calchider.R
import com.redmola.calchider.databinding.ItemPickerBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class PickerItem(
    val uri: Uri,
    val id: Long,
    val isVideo: Boolean,
    val name: String,
    val dateAdded: Long
)

class PickerAdapter(
    private val contentResolver: ContentResolver,
    private val isSelected: (PickerItem) -> Boolean,
    private val onClick: (PickerItem) -> Unit
) : RecyclerView.Adapter<PickerAdapter.PickerViewHolder>() {

    private val items = ArrayList<PickerItem>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val cache = object : LruCache<String, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 1024 / 10).toInt()
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }

    fun submit(newItems: List<PickerItem>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PickerViewHolder {
        val binding = ItemPickerBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return PickerViewHolder(binding)
    }

    override fun onBindViewHolder(holder: PickerViewHolder, position: Int) {
        holder.bind(items[position])
    }

    override fun getItemCount(): Int = items.size

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        super.onDetachedFromRecyclerView(recyclerView)
        scope.cancel()
    }

    inner class PickerViewHolder(private val binding: ItemPickerBinding) : RecyclerView.ViewHolder(binding.root) {
        fun bind(item: PickerItem) {
            val selected = isSelected(item)
            binding.checkIcon.setImageResource(
                if (selected) R.drawable.ic_check_circle else R.drawable.ic_unselected_circle
            )
            binding.thumbImage.alpha = if (selected) 0.55f else 1f
            val key = item.uri.toString()
            binding.thumbImage.tag = key
            binding.thumbImage.scaleType = ImageView.ScaleType.FIT_CENTER
            binding.thumbImage.setImageResource(
                if (item.isVideo) R.drawable.ic_video_placeholder else R.drawable.ic_image_placeholder
            )
            binding.root.setOnClickListener { onClick(item) }

            val cached = cache.get(key)
            if (cached != null) {
                showBitmap(binding, key, cached)
            } else {
                scope.launch {
                    val bitmap = withContext(Dispatchers.IO) { loadThumbnail(item) }
                    if (bitmap != null) {
                        cache.put(key, bitmap)
                        if (binding.thumbImage.tag == key) showBitmap(binding, key, bitmap)
                    }
                }
            }
        }
    }

    private fun showBitmap(binding: ItemPickerBinding, key: String, bitmap: Bitmap) {
        if (binding.thumbImage.tag != key) return
        binding.thumbImage.scaleType = ImageView.ScaleType.CENTER_CROP
        binding.thumbImage.setImageBitmap(bitmap)
    }

    @Suppress("DEPRECATION")
    private fun loadThumbnail(item: PickerItem): Bitmap? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                contentResolver.loadThumbnail(item.uri, Size(256, 256), null)
            } else if (item.isVideo) {
                MediaStore.Video.Thumbnails.getThumbnail(
                    contentResolver, item.id, MediaStore.Video.Thumbnails.MINI_KIND, null
                )
            } else {
                MediaStore.Images.Thumbnails.getThumbnail(
                    contentResolver, item.id, MediaStore.Images.Thumbnails.MINI_KIND, null
                )
            }
        } catch (t: Throwable) {
            null
        }
    }
}
