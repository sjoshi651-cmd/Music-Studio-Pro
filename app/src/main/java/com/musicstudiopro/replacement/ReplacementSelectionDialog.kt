package com.musicstudiopro.replacement

import android.content.Context
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import android.text.Editable
import android.text.TextWatcher

/** Displays actual discovered presets; caller owns session and rendering. */
object ReplacementSelectionDialog {
    fun show(context: Context, stem: String, catalog: ReplacementPresetCatalog.Result,
             percussion: Boolean, onSelect: (ReplacementPresetCatalog.Entry?) -> Unit) {
        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (16 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
        }
        val search = EditText(context).apply {
            hint = "Search instruments or categories"
            setSingleLine(true)
        }
        val status = TextView(context)
        val list = ListView(context)
        panel.addView(search)
        panel.addView(status)
        val unavailable = TextView(context)
        panel.addView(unavailable)
        panel.addView(list, LinearLayout.LayoutParams(-1,
            (300 * context.resources.displayMetrics.density).toInt()))
        var choices = emptyList<ReplacementPresetCatalog.Entry>()
        fun refresh(query: String) {
            choices = ReplacementPresetCatalog.choices(catalog, percussion, query.trim())
            status.text = if (choices.isEmpty()) "No matching installed presets"
                else "${choices.size} available presets"
            val matching = catalog.entries.filter { entry ->
                query.isBlank() || entry.preset.name.contains(query, true) ||
                    entry.categories.any { it.contains(query, true) } ||
                    com.musicstudiopro.soundpacks.IndianSoundCatalog.matches(entry.preset.name, query)
            }
            val loops = matching.count { it.kind == com.musicstudiopro.soundpacks.IndianSoundCatalog.PlaybackKind.LOOP_CANDIDATE }
            val drums = matching.count { it.kind == com.musicstudiopro.soundpacks.IndianSoundCatalog.PlaybackKind.PERCUSSION_UNVERIFIED }
            unavailable.text = if (loops + drums == 0) "" else
                "$loops loop candidates and $drums non-GM percussion presets require playback mapping before replacement."
            list.adapter = ArrayAdapter(context, android.R.layout.simple_list_item_1,
                choices.map { entry ->
                    "${entry.preset.name} — ${entry.file.name} [${entry.preset.bank}:${entry.preset.program}]"
                })
        }
        val dialog = AlertDialog.Builder(context).setTitle("Replace $stem")
            .setView(panel).setNegativeButton("Cancel", null)
            .setNeutralButton("Keep original") { _, _ -> onSelect(null) }.create()
        list.setOnItemClickListener { _, _, position, _ ->
            val selected = choices.getOrNull(position) ?: return@setOnItemClickListener
            dialog.dismiss()
            onSelect(selected)
        }
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                refresh(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) {}
        })
        refresh("")
        dialog.show()
    }
}
