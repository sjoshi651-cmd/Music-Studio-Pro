package com.musicstudiopro

import ai.onnxruntime.OrtSession

/** Use identical options for the audited specialist graph and numerical parity test.
 * Disable weight prepacking (extra native allocations); allow semantics-preserving
 * graph fusions to avoid unnecessary intermediate buffers.
 */
internal object RoformerSessionOptions {
    fun configure(options:OrtSession.SessionOptions,threads:Int=1) {
        require(threads in 1..4)
        options.setIntraOpNumThreads(threads)
        options.setInterOpNumThreads(1)
        options.setMemoryPatternOptimization(false)
        options.setCPUArenaAllocator(false)
        options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.EXTENDED_OPT)
        options.addConfigEntry("session.disable_prepacking","1")
        options.addConfigEntry("session.intra_op.allow_spinning","0")
        options.addConfigEntry("session.inter_op.allow_spinning","0")
    }
}
