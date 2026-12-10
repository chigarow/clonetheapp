package com.clonetheapp.ui

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.TextView
import com.clonetheapp.R
import com.clonetheapp.adapters.HistoryEntry
import com.clonetheapp.adapters.HistoryStatus

/** History rows in the existing picker-row style: plain BaseAdapter over immutable rows. */
class HistoryAdapter(
    private val context: Context,
    private val onUpdate: (HistoryEntry) -> Unit,
) : BaseAdapter() {
    private var items: List<HistoryRowModel> = emptyList()

    fun submit(rows: List<HistoryRowModel>) {
        items = rows
        notifyDataSetChanged()
    }

    override fun getCount(): Int = items.size

    override fun getItem(position: Int): HistoryRowModel = items[position]

    override fun getItemId(position: Int): Long = position.toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val view = convertView ?: LayoutInflater.from(parent.context).inflate(R.layout.row_history, parent, false)
        val row = items[position]
        val entry = row.entry
        view.findViewById<TextView>(R.id.txt_history_label).text = row.displayLabel
        view.findViewById<TextView>(R.id.txt_history_subtitle).text = subtitle(row)
        view.findViewById<TextView>(R.id.txt_history_status).text = statusLine(row.status)
        view.findViewById<Button>(R.id.btn_history_update).apply {
            visibility = if (row.status == HistoryStatus.UpdateAvailable) View.VISIBLE else View.GONE
            isEnabled = row.status == HistoryStatus.UpdateAvailable
            setOnClickListener { onUpdate(entry) }
        }
        return view
    }

    private fun subtitle(row: HistoryRowModel): String {
        val entry = row.entry
        val text = StringBuilder(context.getString(R.string.history_subtitle, entry.originalLabel, entry.clonePackage))
        row.sourceVersionCode?.let { text.append(context.getString(R.string.history_subtitle_version, it)) }
        when (entry.lastInstall) {
            "pending" -> text.append(" · ").append(context.getString(R.string.history_install_pending))
            "failed" -> text.append(" · ").append(context.getString(R.string.history_install_failed))
        }
        return text.toString()
    }

    private fun statusLine(status: HistoryStatus): String = when (status) {
        HistoryStatus.UpdateAvailable -> "" // the button is the signal
        HistoryStatus.UpToDate -> context.getString(R.string.history_status_up_to_date)
        HistoryStatus.NotInstalled -> context.getString(R.string.history_status_not_installed)
        HistoryStatus.SourceMissing -> context.getString(R.string.history_status_source_missing)
        HistoryStatus.NotUpdatable -> context.getString(R.string.history_status_not_updatable)
    }
}
