package com.musicstudiopro.replacement

import android.content.Context
import android.media.MediaPlayer
import android.net.Uri
import android.os.Handler
import android.os.Looper

/** Main-thread playback controller for already rendered, timeline-aligned audio. */
class PreviewPlayer(private val context: Context, private val onError: (String) -> Unit,
                    private val onHeard: (ReplacementSession.PreviewTicket) -> Unit,
                    private val beforePlay: () -> Unit = {}) : AutoCloseable {
    enum class Mode { ORIGINAL, REPLACEMENT }
    private val handler = Handler(Looper.getMainLooper())
    private var player: MediaPlayer? = null
    private var original: Uri? = null
    private var replacement: Uri? = null
    private var ticket: ReplacementSession.PreviewTicket? = null
    private var mode = Mode.ORIGINAL
    private var prepared = false
    private var seeking = false
    private var completed = false
    private var wantsPlayback = false
    private var savedPosition = 0
    companion object {
        private var active: PreviewPlayer? = null
        fun pauseActive() { active?.pause() }
    }
    private var loop: IntRange? = null
    private var heard = false
    private var lastPosition = 0
    private var playedMs = 0
    private val tick = object : Runnable {
        override fun run() {
            val p = player ?: return
            if (!prepared || !wantsPlayback || seeking || !p.isPlaying) return
            val pos = p.currentPosition
            val delta = pos - lastPosition
            if (mode == Mode.REPLACEMENT && delta in 1..500) playedMs += delta
            lastPosition = pos
            if (mode == Mode.REPLACEMENT && !heard && playedMs >= minOf(1000, p.duration.coerceAtLeast(1))) {
                heard = true
                ticket?.let(onHeard)
            }
            loop?.let { if (pos >= it.last) { seek(it.first) } }
            if (!seeking && wantsPlayback && player === p) handler.postDelayed(this, 100)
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
        savedPosition = 0
        loop = null
    }
    fun play(nextMode: Mode = mode) {
        val uri = (if (nextMode == Mode.ORIGINAL) original else replacement) ?: return
        val position = if (prepared && !seeking && !completed) player?.currentPosition ?: savedPosition else savedPosition
        beforePlay()
        active?.takeIf { it !== this }?.pause()
        releasePlayer()
        active = this
        wantsPlayback = true
        savedPosition = position
        mode = nextMode
        val p = MediaPlayer()
        player = p
        try {
            p.setDataSource(context, uri)
            p.setOnPreparedListener {
                if (player !== p) return@setOnPreparedListener
                prepared = true
                val start = savedPosition.coerceIn(0, (p.duration - 1).coerceAtLeast(0))
                savedPosition = start
                if (start > 0) seek(start) else {
                    lastPosition = 0
                    if (wantsPlayback) { p.start(); handler.post(tick) }
                }
            }
            p.setOnSeekCompleteListener {
                if (player !== p) return@setOnSeekCompleteListener
                seeking = false
                lastPosition = p.currentPosition
                savedPosition = lastPosition
                if (wantsPlayback) { p.start(); handler.removeCallbacks(tick); handler.post(tick) }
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
                    completed = true
                    savedPosition = 0
                    if (loop != null && wantsPlayback) seek(requireNotNull(loop).first)
                    else wantsPlayback = false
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
        wantsPlayback = false
        handler.removeCallbacks(tick)
        if (prepared) player?.let { p ->
            if (!seeking && !completed) savedPosition = p.currentPosition
            if (p.isPlaying) p.pause()
        } else releasePlayer()
        if (active === this) active = null
    }
    fun seek(ms: Int) {
        savedPosition = ms.coerceAtLeast(0)
        if (prepared) player?.let { p ->
            val target = savedPosition.coerceIn(0, (p.duration-1).coerceAtLeast(0))
            savedPosition = target
            handler.removeCallbacks(tick)
            seeking = true
            completed = false
            if (p.isPlaying) p.pause()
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
        completed = false
        seeking = false
        wantsPlayback = false
        if (active === this) active = null
        player?.release()
        player = null
    }
    override fun close() { releasePlayer(); original = null; replacement = null; ticket = null }
}
