package com.etv.tv

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.etv.tv.databinding.SearchResultItemBinding
import com.etv.tv.models.TVModel

class SearchResultAdapter(
    private val items: MutableList<TVModel>,
    private val onClick: (Int) -> Unit
) : RecyclerView.Adapter<SearchResultAdapter.VH>() {

    class VH(val binding: SearchResultItemBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val b = SearchResultItemBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return VH(b)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val tv = items[position].tv
        holder.binding.name.text = tv.name.ifEmpty { tv.title }
        holder.binding.group.text = tv.group
        holder.binding.root.setOnClickListener { onClick(position) }
        holder.binding.root.setOnFocusChangeListener { v, hasFocus ->
            v.isActivated = hasFocus
        }
    }
}
