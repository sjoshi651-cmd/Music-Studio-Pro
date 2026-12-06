package com.musicstudiopro.replacement

import android.content.Context
import android.media.MediaPlayer
import android.net.Uri
import android.os.Handler
import android.os.Looper

/** Main-thread playback controller for already rendered, timeline-aligned audio. */
class PreviewPlayer(private val context: Context, private val onError: (String) -> Unit,
                    private val onHeard: (ReplacementSession.PreviewTicket) -> Unit) : AutoCloseable {
    enum class Mode { ORIGINAL, REPLACEMENT }
    private val handler = Handler(Looper.getMainLooper())
    private var player: MediaPlayer? = null
    private var original: Uri? = null
    private var replacement: Uri? = null
    private var ticket: ReplacementSession.PreviewTicket? = null
    private var mode = Mode.ORIGINAL
    private var prepared = false
    private var loop: IntRange? = null
    private var heard = false
    private var lastPosition = 0
    private var playedMs = 0
    private val tick = object : Runnable {
        override fun run() {
            val p = player ?: return
            if (!prepared || !p.isPlaying) return
            val pos = p.currentPosition
            val delta = pos - lastPosition
            if (mode == Mode.REPLACEMENT && delta in 1..500) playedMs += delta
            lastPosition = pos
            if (mode == Mode.REPLACEMENT && !heard && playedMs >= minOf(1000, p.duration.coerceAtLeast(1))) {
                heard = true
                ticket?.let(onHeard)
            }
            loop?.let { if (pos >= it.last) { p.seekTo(it.first); lastPosition = it.first } }
            handler.postDelayed(this, 100)
        }
    }
    fun setSources(original: Uri, replacement: Uri, ticket: ReplacementSession.PreviewTicket) {
        releasePlayer()
        this.original = original
        this.replacement = replacement
        this.ticket = ticket
        heard = false
        playedMs = 0
        mode = Mode.ORIGINAL
    }
    fun play(nextMode: Mode = mode) {
        val uri = (if (nextMode == Mode.ORIGINAL) original else replacement) ?: return
        val position = if (prepared) player?.currentPosition ?: 0 else 0
        releasePlayer()
        mode = nextMode
        val p = MediaPlayer()
        player = p
        try {
            p.setDataSource(context, uri)
            p.setOnPreparedListener {
                if (player !== p) return@setOnPreparedListener
                prepared = true
                val start = position.coerceIn(0, (p.duration - 1).coerceAtLeast(0))
                p.seekTo(start)
                lastPosition = start
                p.start()
                handler.post(tick)
            }
            p.setOnCompletionListener {
                if (player === p) {
                    handler.removeCallbacks(tick)
                    if (mode == Mode.REPLACEMENT && !heard) {
                        val remaining = p.duration - lastPosition
                        if (remaining in 1..500) playedMs += remaining
                        if (playedMs >= minOf(1000, p.duration.coerceAtLeast(1))) {
                            heard = true
                            ticket?.let(onHeard)
                        }
                    }
                    loop?.let { range -> p.seekTo(range.first); lastPosition = range.first; p.start(); handler.post(tick) }
                }
            }
            p.setOnErrorListener { _, what, extra ->
                if (player === p) { releasePlayer(); onError("Playback error: $what / $extra") }
                true
            }
            p.prepareAsync()
        } catch (e: Exception) {
            releasePlayer()
            onError(e.message ?: "Preview failed")
        }
    }
    fun pause() {
        handler.removeCallbacks(tick)
        if (prepared) player?.pause()
        else releasePlayer() // Cancel asynchronous preparation so playback cannot start after pause.
    }
    fun seek(ms: Int) {
        if (prepared) player?.let { p ->
            val target = ms.coerceIn(0, p.duration.coerceAtLeast(0))
            lastPosition = target
            p.seekTo(target)
        }
    }
    fun setLoop(startMs: Int, endMs: Int) {
        require(startMs >= 0 && endMs > startMs)
        loop = startMs..endMs
    }
    fun clearLoop() { loop = null }
    private fun releasePlayer() {
        handler.removeCallbacks(tick)
        prepared = false
        player?.release()
        player = null
    }
    override fun close() { releasePlayer(); original = null; replacement = null; ticket = null }
}
