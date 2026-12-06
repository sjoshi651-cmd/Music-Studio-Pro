package com.musicstudiopro.replacement

import android.content.Context
import android.net.Uri
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File

/** Owner must close on selection changes, audio import, or activity destruction. */
class FullMixPlaybackPanel(
    context: Context,
    private val preview: FullMixPreview,
    private val request: FullMixPreview.Request,
    private val audio: ReplacementPreviewRenderer.PairAudio,
    private val onConfirmed: () -> Unit,
    private val onExport: (File) -> Unit,
    private val beforePlay: () -> Unit = {},
    private val onBollywood: ((File) -> Unit)? = null
) : AutoCloseable {
    val view = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val status = TextView(context)
    private val confirm = Button(context).apply { text = "Confirm current mix"; isEnabled = false }
    private val export = Button(context).apply { text = "Export WAV"; isEnabled = false }
    private val bollywood = Button(context).apply { text = "8. Add New Bollywood Sound (optional)"; isEnabled = false }
    private var closed = false
    private val player = PreviewPlayer(context, { message ->
        status.text = message
    }, {
        if (!closed && preview.playbackHeard(request.generation)) {
            confirm.isEnabled = true
            status.text = "Modified preview heard. Confirm or change instruments."
        }
    }, beforePlay)
    init {
        check(preview.accept(FullMixPreview.Result(request, audio.modified, audio.frames*1000/44100)))
        val track = request.tracks.first()
        player.setSources(Uri.fromFile(audio.original), Uri.fromFile(audio.modified),
            ReplacementSession.PreviewTicket(track.id, track.revision, track.instrument))
        view.addView(status)
        fun button(label: String, action: () -> Unit) {
            view.addView(Button(context).apply {
                text = label
                setOnClickListener {
                    if (!closed && preview.playable() != null) action()
                    else status.text = "Selection changed. Render a new preview."
                }
            })
        }
        button("A — Original mix") { player.play(PreviewPlayer.Mode.ORIGINAL) }
        button("B — Modified mix") { player.play(PreviewPlayer.Mode.REPLACEMENT) }
        button("Pause") { player.pause() }
        button("Restart") { player.seek(0) }
        view.addView(confirm)
        view.addView(export)
        if (onBollywood != null) view.addView(bollywood)
        bollywood.setOnClickListener {
            runCatching { check(!closed); player.pause(); onBollywood?.invoke(preview.exportSource()) }
                .onFailure { status.text = it.message ?: "Cannot open Bollywood editor" }
        }
        confirm.setOnClickListener {
            runCatching {
                check(!closed)
                request.tracks.forEach { preview.confirm(it.id) }
                onConfirmed()
                export.isEnabled = preview.readyForExport()
                bollywood.isEnabled = export.isEnabled
                status.text = "Current mix confirmed."
            }.onFailure { status.text = it.message ?: "Confirmation failed" }
        }
        export.setOnClickListener {
            runCatching { check(!closed); onExport(preview.exportSource()) }
                .onFailure { status.text = it.message ?: "Export failed" }
        }
        status.text = "Listen to A or B."
    }
    override fun close() {
        if (closed) return
        closed = true
        player.close()
        PreviewFileOwnership.closePreview(audio.original)
        PreviewFileOwnership.closePreview(audio.modified)
        confirm.isEnabled = false
        export.isEnabled = false
        bollywood.isEnabled = false
    }
}
