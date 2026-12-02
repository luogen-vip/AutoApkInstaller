package com.auto.installer

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.checkbox.MaterialCheckBox
import java.io.File
import java.util.Locale

class ApkAdapter(
    private val items: MutableList<File>,
    private val onCheckedChange: () -> Unit
) : RecyclerView.Adapter<ApkAdapter.VH>() {

    val checked = HashSet<String>()

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val cb: MaterialCheckBox = v.findViewById(R.id.cbSelect)
        val name: TextView = v.findViewById(R.id.tvName)
        val info: TextView = v.findViewById(R.id.tvInfo)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(LayoutInflater.from(parent.context).inflate(R.layout.item_apk, parent, false))

    override fun getItemCount() = items.size

    override fun onBindViewHolder(h: VH, position: Int) {
        val f = items[position]
        val sizeMb = String.format(Locale.CHINA, "%.1f MB", f.length() / 1024.0 / 1024.0)
        h.name.text = f.name
        h.info.text = "${f.parent} · $sizeMb"
        h.cb.setOnCheckedChangeListener(null)
        h.cb.isChecked = checked.contains(f.absolutePath)
        h.cb.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked) checked.add(f.absolutePath) else checked.remove(f.absolutePath)
            onCheckedChange()
        }
        h.itemView.setOnClickListener {
            h.cb.isChecked = !h.cb.isChecked
        }
    }

    fun selectedFiles(): List<File> = items.filter { checked.contains(it.absolutePath) }

    fun selectedCount(): Int = checked.size

    fun selectAll(sel: Boolean) {
        checked.clear()
        if (sel) items.forEach { checked.add(it.absolutePath) }
        notifyDataSetChanged()
        onCheckedChange()
    }
}
