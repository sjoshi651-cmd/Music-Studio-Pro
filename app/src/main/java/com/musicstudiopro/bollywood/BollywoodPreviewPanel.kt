package com.musicstudiopro.bollywood

import android.content.Context
import android.net.Uri
import android.widget.*
import com.musicstudiopro.replacement.PreviewPlayer
import com.musicstudiopro.replacement.PreviewFileOwnership
import com.musicstudiopro.replacement.ReplacementSession
import java.io.File

class BollywoodPreviewPanel(context: Context, base: File, private val modified: File,
    private val current: () -> Boolean, private val export: (File) -> Unit, beforePlay: () -> Unit = {}): AutoCloseable {
    val view = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val status = TextView(context)
    private val confirm = Button(context).apply { text="Confirm Bollywood mix"; isEnabled=false }
    private val save = Button(context).apply { text="Export final WAV"; isEnabled=false }
    private var closed=false
    private var heard=false
    private var confirmed=false
    private val player = PreviewPlayer(context,{ status.text=it },{
        if(!closed && current()) { heard=true; confirm.isEnabled=true; status.text="Modified preview heard. Confirm or edit layers." }
    }, beforePlay)
    init {
        com.musicstudiopro.replacement.ExportWavValidation.validate(base)
        com.musicstudiopro.replacement.ExportWavValidation.validate(modified)
        require(base.length()==modified.length()) { "Preview durations differ" }
        require(base.canonicalFile!=modified.canonicalFile)
        player.setSources(Uri.fromFile(base),Uri.fromFile(modified),
            ReplacementSession.PreviewTicket("bollywood",0L,null))
        view.addView(status)
        fun button(label:String, action:()->Unit) {
            view.addView(Button(context).apply { text=label; setOnClickListener {
                if(!closed && current()) runCatching { action() }.onFailure { status.text=it.message ?: "Playback failed" }
                else status.text="Layers changed. Render a new preview."
            } })
        }
        button("A — Confirmed replacement") { player.play(PreviewPlayer.Mode.ORIGINAL) }
        button("B — With Bollywood sounds") { player.play(PreviewPlayer.Mode.REPLACEMENT) }
        button("Pause") { player.pause() }
        button("Restart") { player.seek(0) }
        view.addView(confirm); view.addView(save)
        confirm.setOnClickListener {
            if(!closed && current() && heard) { confirmed=true; save.isEnabled=true; status.text="Bollywood mix confirmed" }
        }
        save.setOnClickListener {
            if(!closed && current() && confirmed) runCatching {
                com.musicstudiopro.replacement.ExportWavValidation.validate(modified)
                player.pause()
                export(modified)
            }.onFailure { status.text=it.message ?: "Export failed" }
        }
        status.text="Listen to A or B."
    }
    override fun close() {
        if(closed)return
        closed=true; confirmed=false; player.close(); confirm.isEnabled=false; save.isEnabled=false
        PreviewFileOwnership.closePreview(modified)
    }
}
