package com.musicstudiopro

import java.io.File

/** Non-destructive per-project selection rules. */
internal object ProjectTrackState {
    fun newMidiSelection(selected: Collection<String>, stems: Map<String,File>, completed: Map<String,File>): List<Pair<String,File>> =
        selected.distinct().filterNot { completed[it]?.let(MidiWriter::isComplete) == true }
            .mapNotNull { id -> stems[id]?.let { id to it } }

    fun mergeMidi(completed: MutableMap<String,File>, newly: Map<String,File>) {
        require(newly.values.all { MidiWriter.isComplete(it) })
        for ((id,file) in newly) if (completed[id]?.let(MidiWriter::isComplete) != true) completed[id]=file
    }

    fun includedTracks(originals: Map<String,File>, included: Set<String>): Map<String,File> {
        require(included.all { it in originals })
        return originals.filterKeys { it in included }
    }
}
