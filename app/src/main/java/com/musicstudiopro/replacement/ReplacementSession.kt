package com.musicstudiopro.replacement

/** Session state only. Rendering and playback are supplied by the audio engine. */
class ReplacementSession(trackIds: List<String>) {
    data class Instrument(val soundFontId: String, val bank: Int, val program: Int) {
        init { require(soundFontId.isNotBlank()); require(bank in 0..16383); require(program in 0..127) }
    }
    data class Track(val id: String, val instrument: Instrument? = null,
                     val revision: Long = 0, val previewed: Boolean = false,
                     val confirmed: Boolean = false)
    data class PreviewTicket(val trackId: String, val revision: Long, val instrument: Instrument?)
    private var revision = 0L
    private var tracks = trackIds.map { Track(it) }
    private val undo = mutableListOf<List<Track>>()
    private val redo = mutableListOf<List<Track>>()
    init { require(trackIds.isNotEmpty() && trackIds.distinct().size == trackIds.size && trackIds.none { it.isBlank() }) }
    data class History(val current: List<Track>, val undo: List<List<Track>>, val redo: List<List<Track>>)
    fun history(): History = History(snapshot(), undo.map { it.toList() }, redo.map { it.toList() })
    fun restoreHistory(history: History) {
        val ids = tracks.map { it.id }
        val all = listOf(history.current) + history.undo + history.redo
        require(all.all { state -> state.map { it.id } == ids }) { "Track layout changed" }
        fun clean(state: List<Track>) = state.map {
            it.copy(revision = ++revision, previewed = false,
                confirmed = it.confirmed && it.instrument == null)
        }
        tracks = clean(history.current)
        undo.clear()
        undo.addAll(history.undo.map { clean(it) })
        redo.clear()
        redo.addAll(history.redo.map { clean(it) })
    }
    fun snapshot(): List<Track> = tracks.toList()
    private fun track(id: String): Track = tracks.first { it.id == id }
    private fun replace(value: Track) { tracks = tracks.map { if (it.id == value.id) value else it } }
    private fun remember() { undo.add(snapshot()); redo.clear() }
    fun select(id: String, instrument: Instrument?) {
        val old = track(id)
        if (old.instrument == instrument) return
        remember()
        replace(old.copy(instrument = instrument, revision = ++revision, previewed = false, confirmed = false))
    }
    fun keepOriginal(id: String) {
        val old = track(id)
        remember()
        replace(old.copy(instrument = null, revision = ++revision, previewed = false, confirmed = true))
    }
    fun previewTicket(id: String): PreviewTicket = track(id).let { PreviewTicket(it.id, it.revision, it.instrument) }
    /** Call only after successful playback of the matching rendered preview. */
    fun previewCompleted(ticket: PreviewTicket): Boolean {
        val current = track(ticket.trackId)
        if (current.revision != ticket.revision || current.instrument != ticket.instrument) return false
        replace(current.copy(previewed = true))
        return true
    }
    fun confirm(id: String) {
        val current = track(id)
        require(current.instrument == null || current.previewed) { "Listen to replacement preview first" }
        // Confirmation is not an instrument edit: preserve undo and redo history.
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
    fun readyForFinalMix(): Boolean = tracks.all { it.confirmed }
    fun finalSelection(): Map<String, Instrument?> {
        check(readyForFinalMix()) { "Confirm every track first" }
        return tracks.associate { it.id to it.instrument }
    }
}
