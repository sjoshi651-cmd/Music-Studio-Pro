package com.musicstudiopro

import java.io.File

class FluidSynthEngine {
    companion object {
        init { System.loadLibrary("musicstudio_synth") }
    }
    private external fun renderNative(sf: String, midi: String, out: String, rate: Int, maxFrames: Long, bank: Int, program: Int, cancelled: () -> Boolean): Long

    @Synchronized
    fun render(soundFont: File, midi: File, output: File, sampleRate: Int = 44100,
               maxFrames: Long = sampleRate.toLong() * 3600, bank: Int = 0, program: Int = -1, cancelled: () -> Boolean = { false }): Long {
        require(soundFont.isFile && soundFont.length() in 12L..com.musicstudiopro.soundpacks.SoundPackManager.MAX_BYTES)
        require(midi.isFile && midi.length() > 0)
        require(sampleRate in 8000..96000 && maxFrames > 0)
        require(bank in 0..16383 && program in -1..127)
        require(output.canonicalFile != soundFont.canonicalFile && output.canonicalFile != midi.canonicalFile)
        val parent = requireNotNull(output.absoluteFile.parentFile)
        require(parent.isDirectory || parent.mkdirs())
        val tmp = File.createTempFile("synth-", ".pcm", parent)
        try {
            if(cancelled()) throw java.util.concurrent.CancellationException()
            val frames = renderNative(soundFont.absolutePath, midi.absolutePath, tmp.absolutePath, sampleRate, maxFrames, bank, program, cancelled)
            if(frames == -10L || cancelled()) throw java.util.concurrent.CancellationException()
            check(frames > 0 && tmp.length() == frames * 4) { "FluidSynth render failed: $frames" }
            java.nio.file.Files.move(tmp.toPath(), output.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            return frames
        } finally { tmp.delete() }
    }
}
