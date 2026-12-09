package com.clonetheapp.ui

import android.content.Context
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextWatcher
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import android.widget.ImageView
import android.widget.ListView
import android.widget.TextView
import com.clonetheapp.R
import com.clonetheapp.adapters.AppEntry
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText

/**
 * Search-enabled installed-app picker (plan Task 3 Step 4). The dialog owns no
 * source state: it reports exactly one chosen [AppEntry] and dismisses, so the
 * shell binds pipelineSource/pipelineInstalledPkg exactly once.
 */
class InstalledAppPicker(
    private val context: Context,
    private val entries: List<AppEntry>,
    private val onChoose: (AppEntry) -> Unit,
) {
    private val model = AppPickerModel(entries)

    fun show() {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_app_picker, null)
        val search = view.findViewById<TextInputEditText>(R.id.edt_search)
        val list = view.findViewById<CappedListView>(R.id.list_apps)
        val empty = view.findViewById<View>(R.id.txt_picker_empty)
        val rows = RowAdapter()
        list.adapter = rows
        list.maxHeightPx = minOf(
            360 * context.resources.displayMetrics.density,
            context.resources.displayMetrics.heightPixels * 0.42f,
        ).toInt()
        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(R.string.choose_installed)
            .setView(view)
            .setNegativeButton(R.string.cancel, null)
            .create()

        fun refresh() {
            val visible = model.visible()
            rows.submit(visible)
            list.visibility = if (visible.isEmpty()) View.GONE else View.VISIBLE
            empty.visibility = if (visible.isEmpty()) View.VISIBLE else View.GONE
        }

        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(text: Editable?) {
                model.query = text?.toString()?.trim().orEmpty()
                refresh()
            }
        })
        var chosen = false
        list.setOnItemClickListener { _, _, position, _ ->
            if (chosen) return@setOnItemClickListener
            val entry = model.select(position) ?: return@setOnItemClickListener
            chosen = true
            onChoose(entry)
            dialog.dismiss()
        }
        refresh()
        dialog.show()
        dialog.window?.let { window ->
            WindowCompat.setDecorFitsSystemWindows(window, false)
            val decor = window.decorView
            val content = window.findViewById<View>(android.R.id.content)
            val baseLeft = content.paddingLeft
            val baseTop = content.paddingTop
            val baseRight = content.paddingRight
            val baseBottom = content.paddingBottom
            ViewCompat.setOnApplyWindowInsetsListener(decor) { _, insets ->
                val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
                val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
                content.setPadding(
                    baseLeft + bars.left,
                    baseTop + bars.top,
                    baseRight + bars.right,
                    baseBottom + maxOf(bars.bottom, ime.bottom),
                )
                insets
            }
            ViewCompat.requestApplyInsets(decor)
        }
    }

    /** Rows are lazy per position; icons are loaded and cached per package. */
    private inner class RowAdapter : BaseAdapter() {
        private var items: List<AppEntry> = emptyList()
        private val icons = mutableMapOf<String, Drawable>()

        fun submit(newItems: List<AppEntry>) {
            items = newItems
            notifyDataSetChanged()
        }

        override fun getCount(): Int = items.size

        override fun getItem(position: Int): AppEntry = items[position]

        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view = convertView ?: LayoutInflater.from(parent.context).inflate(R.layout.row_installed_app, parent, false)
            val entry = items[position]
            view.findViewById<TextView>(R.id.txt_app_label).text = entry.label
            view.findViewById<TextView>(R.id.txt_app_subtitle).text = entry.versionName?.let {
                context.getString(R.string.app_subtitle_versioned, entry.packageName, it)
            } ?: entry.packageName
            view.findViewById<View>(R.id.txt_app_split_badge).visibility =
                if (entry.isSplit) View.VISIBLE else View.GONE
            view.findViewById<ImageView>(R.id.img_app_icon).apply {
                if (background == null) {
                    background = GradientDrawable().apply {
                        cornerRadius = 10 * context.resources.displayMetrics.density
                        setColor(context.getColor(R.color.surface_container))
                    }
                }
                setImageDrawable(iconFor(entry.packageName))
            }
            return view
        }

        private fun iconFor(packageName: String): Drawable {
            icons[packageName]?.let { return it }
            val pm = context.packageManager
            val drawable = runCatching { pm.getApplicationIcon(packageName) }
                .getOrElse { pm.defaultActivityIcon }
            icons[packageName] = drawable
            return drawable
        }
    }
}

/**
 * ListView capped to [maxHeightPx] so the dialog actions below it stay on
 * screen even for a long installed-app list (plan's ~360dp list cap).
 */
class CappedListView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : ListView(context, attrs) {
    var maxHeightPx: Int = Int.MAX_VALUE

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val parentLimit = when (MeasureSpec.getMode(heightMeasureSpec)) {
            MeasureSpec.UNSPECIFIED -> Int.MAX_VALUE
            else -> MeasureSpec.getSize(heightMeasureSpec)
        }
        val heightLimit = minOf(maxHeightPx, parentLimit)
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(heightLimit, MeasureSpec.AT_MOST))
    }
}
