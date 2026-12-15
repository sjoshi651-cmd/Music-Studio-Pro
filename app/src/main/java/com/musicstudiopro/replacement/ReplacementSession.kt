package com.musicstudiopro.replacement

/** Session state only. Rendering and playback are supplied by the audio engine. */
class ReplacementSession(trackIds: List<String>, originalsConfirmed: Boolean = false) {
    data class Instrument(val soundFontId: String, val bank: Int, val program: Int) {
        init { require(soundFontId.isNotBlank()); require(bank in 0..16383); require(program in 0..127) }
    }
    data class Track(val id: String, val instrument: Instrument? = null,
                     val revision: Long = 0, val previewed: Boolean = false,
                     val confirmed: Boolean = false)
    data class PreviewTicket(val trackId: String, val revision: Long, val instrument: Instrument?)
    private var revision = 0L
    private var tracks = trackIds.map { Track(it, confirmed = originalsConfirmed) }
    private val undo = mutableListOf<List<Track>>()
    private val redo = mutableListOf<List<Track>>()
    init { require(trackIds.isNotEmpty() && trackIds.distinct().size == trackIds.size && trackIds.none { it.isBlank() }) }
    fun snapshot(): List<Track> = tracks.toList()
    /** Preserve existing approvals only for unchanged inputs; discard obsolete topology history. */
    internal fun inheritUnchanged(saved:List<Track>) {
        require(saved.map{it.id}.distinct().size==saved.size && saved.all{s->tracks.any{it.id==s.id}})
        require(saved.none{it.instrument!=null && it.confirmed && !it.previewed})
        val byId=saved.associateBy{it.id}
        tracks=tracks.map{current->byId[current.id]?.copy(revision=++revision) ?: current}
        undo.clear();redo.clear()
    }
    private fun track(id: String): Track = tracks.first { it.id == id }
    private fun replace(value: Track) { tracks = tracks.map { if (it.id == value.id) value else it } }
    private fun remember() { undo.add(snapshot()); redo.clear() }
    fun select(id: String, instrument: Instrument?, force: Boolean = false) {
        val old = track(id)
        if (!force && old.instrument == instrument) return
        remember()
        replace(old.copy(instrument = instrument, revision = ++revision, previewed = false, confirmed = false))
    }
    fun keepOriginal(id: String) {
        val old = track(id)
        remember()
        replace(old.copy(instrument = null, revision = ++revision, previewed = false, confirmed = true))
    }
    fun previewTicket(id: String): PreviewTicket = track(id).let { PreviewTicket(it.id, it.revision, it.instrument) }
    /** Call only after a successful render of the matching revision; listening is optional. */
    fun previewRendered(ticket: PreviewTicket): Boolean {
        val current = track(ticket.trackId)
        if (current.revision != ticket.revision || current.instrument != ticket.instrument) return false
        replace(current.copy(previewed = true))
        return true
    }
    fun confirm(id: String) {
        val current = track(id)
        require(current.instrument == null || current.previewed) { "Render the current replacement preview first" }
        remember()
        replace(current.copy(confirmed = true))
    }
    private fun restore(saved: List<Track>) {
        tracks = saved.map { it.copy(revision = ++revision, previewed = false,
            confirmed = it.confirmed && it.instrument == null) }
    }
    fun undo(): Boolean {
        if (undo.isEmpty()) return false
        redo.add(snapshot())
        restore(undo.removeAt(undo.lastIndex))
        return true
    }
    fun redo(): Boolean {
        if (redo.isEmpty()) return false
        undo.add(snapshot())
        restore(redo.removeAt(redo.lastIndex))
        return true
    }
    /** Read-only audition selection: confirmation is required only for final export. */
    fun groupSelection(ids: Set<String>): Map<String, Instrument?> {
        require(ids.isNotEmpty() && ids.all { id -> tracks.any { it.id == id } })
        return tracks.filter { it.id in ids }.associate { it.id to it.instrument }
    }
    fun readyForFinalMix(): Boolean = tracks.all { it.confirmed }
    fun finalSelection(): Map<String, Instrument?> {
        check(readyForFinalMix()) { "Confirm every track first" }
        return tracks.associate { it.id to it.instrument }
    }
}
