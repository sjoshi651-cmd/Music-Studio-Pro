package com.musicstudiopro.replacement

import java.io.File

/** Coordinates full-track rendering requests; renderer and playback are separate dependencies.
 * Call from a single owner thread. A render result is not proof of audio quality.
 */
class FullMixPreview(private val session: ReplacementSession, val durationMs: Long) {
    init { require(durationMs > 0) }
    data class Request(val generation: Long, val durationMs: Long,
        val tracks: List<ReplacementSession.Track>)
    data class Result(val request: Request, val audio: File, val durationMs: Long)
    private var generation = 0L
    private var pending: Request? = null
    private var current: Result? = null
    private var heard = false

    fun request(): Request {
        current = null
        heard = false
        return Request(++generation, durationMs, session.snapshot()).also { pending = it }
    }
    private fun matches(request: Request): Boolean {
        val now = session.snapshot()
        return request.tracks.map { Triple(it.id, it.revision, it.instrument) } ==
            now.map { Triple(it.id, it.revision, it.instrument) }
    }
    fun accept(result: Result): Boolean {
        if (result.request != pending || !matches(result.request)) return false
        if (result.durationMs != durationMs || !result.audio.isFile || result.audio.length() == 0L) return false
        current = result
        pending = null
        heard = false
        return true
    }
    fun playable(): Result? = current?.takeIf { matches(it.request) && it.audio.isFile }
    /** Invoke only after successful playback of this full mix, not a solo sample. */
    fun playbackHeard(generation: Long): Boolean {
        val result = playable() ?: return false
        if (result.request.generation != generation) return false
        heard = true
        return true
    }
    fun confirm(trackId: String) {
        check(playable() != null && heard) { "Listen to the current full-track mix first" }
        val ticket = session.previewTicket(trackId)
        check(session.previewCompleted(ticket))
        session.confirm(trackId)
    }
    fun readyForExport(): Boolean = playable() != null && heard && session.readyForFinalMix()
    fun exportSource(): File {
        check(readyForExport()) { "Confirm the current full-track mix first" }
        return checkNotNull(playable()).audio
    }
}
