package com.musicstudiopro.replacement

import org.json.JSONArray
import org.json.JSONObject

/** Each MIDI has its own ranked shortlist and tried identities, independent of manual selection. */
data class BestInstrumentHistory(val ranked:List<ReplacementSession.Instrument>,
                                 val tried:Set<ReplacementSession.Instrument> = emptySet()) {
    init { require(ranked.size<=24 && ranked.distinct().size==ranked.size && tried.all { it in ranked }) }
    fun remaining(available:Set<ReplacementSession.Instrument>) = ranked.filter { it !in tried && it in available }
    fun mark(attempted:Collection<ReplacementSession.Instrument>) = copy(tried=tried+attempted)
    companion object {
        fun encode(histories:Map<String,BestInstrumentHistory>):JSONObject = JSONObject().apply {
            for((id,h) in histories) put(id,JSONObject()
                .put("ranked",JSONArray().apply { h.ranked.forEach { put(PresetMemory.encode(it)) } })
                .put("tried",JSONArray().apply { h.tried.forEach { put(PresetMemory.encode(it)) } }))
        }
        fun decode(json:JSONObject?,tracks:Set<String>):Map<String,BestInstrumentHistory> {
            if(json==null)return emptyMap()
            fun read(a:JSONArray):List<ReplacementSession.Instrument> {
                require(a.length()<=24)
                return (0 until a.length()).map { requireNotNull(PresetMemory.decode(a.getJSONObject(it))) }
            }
            return tracks.mapNotNull { id ->
                val h=json.optJSONObject(id) ?: return@mapNotNull null
                id to BestInstrumentHistory(read(h.getJSONArray("ranked")),read(h.getJSONArray("tried")).toSet())
            }.toMap()
        }
    }
}
