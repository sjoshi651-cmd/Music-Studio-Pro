package com.musicstudiopro.replacement

import android.content.Context

/** UI-thread selection state; discovery must be performed on a worker thread. */
class ReplacementSelectionController(
    private val session: ReplacementSession,
    private val catalog: ReplacementPresetCatalog.Result
) {
    fun show(context: Context, trackId: String, percussion: Boolean, changed: () -> Unit) {
        require(session.snapshot().any { it.id == trackId })
        ReplacementSelectionDialog.show(context, trackId, catalog, percussion) { entry ->
            if (entry == null) session.keepOriginal(trackId)
            else session.select(trackId, ReplacementSession.Instrument(
                entry.file.absolutePath, entry.preset.bank, entry.preset.program))
            changed()
        }
    }
    fun resolve(instrument: ReplacementSession.Instrument): InstrumentSynthesis.Choice {
        val entry = catalog.entries.firstOrNull {
            it.file.absolutePath == instrument.soundFontId &&
                it.preset.bank == instrument.bank && it.preset.program == instrument.program
        } ?: error("Selected SoundFont preset is unavailable")
        require(entry.file.isFile) { "Selected SoundFont is missing" }
        return InstrumentSynthesis.Choice(entry.file, entry.preset)
    }
    fun undo(): Boolean = session.undo()
    fun redo(): Boolean = session.redo()
}
