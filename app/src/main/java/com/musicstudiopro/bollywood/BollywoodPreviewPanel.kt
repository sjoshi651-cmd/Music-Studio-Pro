package com.musicstudiopro.bollywood

import android.content.Context
import android.net.Uri
import android.widget.*
import com.musicstudiopro.replacement.PreviewPlayer
import com.musicstudiopro.replacement.PreviewFileOwnership
import com.musicstudiopro.replacement.ReplacementSession
import java.io.File

class BollywoodPreviewPanel(context: Context, base: File, private val modified: File,
    private val current: () -> Boolean, private val export: (File) -> Unit): AutoCloseable {
    val view = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val status = TextView(context)
    private val confirm = Button(context).apply { text="Confirm Bollywood mix"; isEnabled=false }
    private val save = Button(context).apply { text="Export final WAV"; isEnabled=false }
    private var closed=false
    private val player = PreviewPlayer(context,{ status.text=it },{
        if(!closed && current()) confirm.isEnabled=true
    })
    init {
        player.setSources(Uri.fromFile(base),Uri.fromFile(modified),
            ReplacementSession.PreviewTicket("bollywood",0L,null))
        view.addView(status)
        fun button(label:String, action:()->Unit) {
            view.addView(Button(context).apply { text=label; setOnClickListener {
                if(!closed && current()) action()
            } })
        }
        button("A — Confirmed replacement") { player.play(PreviewPlayer.Mode.ORIGINAL) }
        button("B — With Bollywood sounds") { player.play(PreviewPlayer.Mode.REPLACEMENT) }
        button("Pause") { player.pause() }
        button("Restart") { player.seek(0) }
        view.addView(confirm); view.addView(save)
        confirm.setOnClickListener {
            if(!closed && current()) { save.isEnabled=true; status.text="Bollywood mix confirmed" }
        }
        save.setOnClickListener { if(!closed && current()) export(modified) }
    }
    override fun close() {
        if(closed)return
        closed=true; player.close(); confirm.isEnabled=false; save.isEnabled=false
        PreviewFileOwnership.closePreview(modified)
    }
}
