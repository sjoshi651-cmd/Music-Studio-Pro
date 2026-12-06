package com.musicstudiopro.bollywood

/** Independent edit history; an empty layer list leaves the confirmed replacement unchanged. */
class BollywoodLayerSession(val durationMs: Long) {
    init { require(durationMs > 0) }
    data class Layer(
        val id: String = java.util.UUID.randomUUID().toString(),
        val bank: Int, val program: Int,
        val startMs: Long, val endMs: Long,
        val volume: Double = 1.0, val pan: Double = 0.0,
        val transpose: Int = 0, val repeat: Boolean = false,
        val targetBpm: Double? = null,
        val note: Int = 60, val cycleMs: Long = 1000,
        val sourceBpm: Double? = null, val velocity: Int = 100
    )
    data class History(val current: List<Layer>, val undo: List<List<Layer>>, val redo: List<List<Layer>>)
    fun history() = History(snapshot(), undo.toList(), redo.toList())
    fun restore(history: History) {
        for (state in listOf(history.current) + history.undo + history.redo) {
            state.forEach { validate(it) }
            require(state.map { it.id }.distinct().size == state.size)
        }
        layers = history.current.toList()
        undo.clear(); history.undo.forEach { undo.addLast(it.toList()) }
        redo.clear(); history.redo.forEach { redo.addLast(it.toList()) }
        revision++
    }
    private var layers = emptyList<Layer>()
    private val undo = java.util.ArrayDeque<List<Layer>>()
    private val redo = java.util.ArrayDeque<List<Layer>>()
    var revision: Long = 0
        private set
    fun snapshot(): List<Layer> = layers.toList()
    private fun validate(layer: Layer) {
        require(layer.id.isNotBlank())
        require(layer.bank in 0..16383 && layer.program in 0..127)
        require(layer.startMs >= 0 && layer.endMs > layer.startMs && layer.endMs <= durationMs)
        require(layer.volume in 0.0..2.0 && layer.pan in -1.0..1.0)
        require(layer.transpose in -24..24)
        require(layer.targetBpm == null || layer.targetBpm in 30.0..300.0)
        require(layer.note in 0..127 && layer.note + layer.transpose in 0..127)
        require(layer.cycleMs in 40..120000 && layer.velocity in 1..127)
        require(layer.sourceBpm == null || layer.sourceBpm in 30.0..300.0)
        require(layer.targetBpm == null || layer.sourceBpm != null)
    }
    private fun change(next: List<Layer>) {
        next.forEach { validate(it) }
        require(next.map { it.id }.distinct().size == next.size)
        if (next == layers) return
        undo.addLast(layers)
        redo.clear()
        layers = next.toList()
        revision++
    }
    fun add(layer: Layer) = change(layers + layer)
    fun update(layer: Layer) {
        require(layers.any { it.id == layer.id })
        change(layers.map { if (it.id == layer.id) layer else it })
    }
    fun remove(id: String) = change(layers.filterNot { it.id == id })
    fun skip() = change(emptyList())
    fun undo(): Boolean {
        if (undo.isEmpty()) return false
        redo.addLast(layers)
        layers = undo.removeLast()
        revision++
        return true
    }
    fun redo(): Boolean {
        if (redo.isEmpty()) return false
        undo.addLast(layers)
        layers = redo.removeLast()
        revision++
        return true
    }
}
