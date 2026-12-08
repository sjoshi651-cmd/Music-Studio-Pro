package com.musicstudiopro

/** Native kernels preserve the existing transform and PCM conventions. */
internal object NativeAudioDsp {
    val available=runCatching { System.loadLibrary("musicstudio_dsp") }.isSuccess
    val neonAvailable:Boolean get()=available && neonNative()
    private external fun fftNative(real:DoubleArray,imag:DoubleArray,inverse:Boolean):Boolean
    private external fun unpackNative(bytes:ByteArray,audio:FloatArray,frames:Int,window:Int):Boolean
    private external fun neonNative():Boolean
    fun fft(real:DoubleArray,imag:DoubleArray,inverse:Boolean):Boolean =
        available && real.size<=16384 && fftNative(real,imag,inverse)
    fun unpack(bytes:ByteArray,audio:FloatArray,frames:Int,window:Int):Boolean =
        available && unpackNative(bytes,audio,frames,window)
}
