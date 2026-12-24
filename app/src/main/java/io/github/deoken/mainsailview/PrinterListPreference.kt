package io.github.deoken.mainsailview

import android.annotation.SuppressLint
import android.content.Context
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.preference.Preference
import androidx.preference.PreferenceViewHolder
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

/** The printers in Settings: tap one to edit it, drag it by its handle to reorder. */
class PrinterListPreference(context: Context, private val onEdit: (Printer) -> Unit) : Preference(context) {

    private val printers = mutableListOf<Printer>()
    private val adapter = Adapter()

    private val dragging = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0) {
        override fun onMove(list: RecyclerView, from: RecyclerView.ViewHolder, to: RecyclerView.ViewHolder): Boolean {
            val a = from.bindingAdapterPosition
            val b = to.bindingAdapterPosition
            if (a == RecyclerView.NO_POSITION || b == RecyclerView.NO_POSITION) return false
            printers.add(b, printers.removeAt(a))
            adapter.notifyItemMoved(a, b)
            return true
        }

        override fun onSwiped(holder: RecyclerView.ViewHolder, direction: Int) {}

        override fun clearView(list: RecyclerView, holder: RecyclerView.ViewHolder) {
            super.clearView(list, holder)
            if (printers != Prefs.printers(context)) Prefs.savePrinters(context, printers)
        }
    })

    init {
        layoutResource = R.layout.preference_printers
        isSelectable = false
        isPersistent = false
    }

    @SuppressLint("NotifyDataSetChanged")
    fun show(list: List<Printer>) {
        printers.clear()
        printers.addAll(list)
        adapter.notifyDataSetChanged()
    }

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)
        val list = holder.itemView as RecyclerView
        if (list.adapter === adapter) return
        list.layoutManager = LinearLayoutManager(context)
        list.adapter = adapter
        dragging.attachToRecyclerView(list)
    }

    private class Row(view: View) : RecyclerView.ViewHolder(view) {
        val handle: View = view.findViewById(R.id.dragHandle)
        val name: TextView = view.findViewById(R.id.printerName)
        val address: TextView = view.findViewById(R.id.printerAddress)
    }

    private inner class Adapter : RecyclerView.Adapter<Row>() {
        override fun getItemCount() = printers.size

        @SuppressLint("ClickableViewAccessibility")
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Row {
            val row = Row(LayoutInflater.from(parent.context).inflate(R.layout.item_printer, parent, false))
            row.itemView.setOnClickListener { printers.getOrNull(row.bindingAdapterPosition)?.let(onEdit) }
            row.handle.setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN) dragging.startDrag(row)
                false
            }
            return row
        }

        override fun onBindViewHolder(row: Row, position: Int) {
            row.name.text = printers[position].name
            row.address.text = printers[position].url
            row.handle.visibility = if (printers.size > 1) View.VISIBLE else View.INVISIBLE
        }
    }
}
