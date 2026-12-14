package com.musicstudiopro
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
fun readFloats(path:String):FloatArray {
    val bytes=File(path).readBytes()
    require(bytes.size%4==0)
    val b=ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
    return FloatArray(b.remaining()).also{b.get(it)}
}
fun writeFloats(path:String,values:FloatArray) {
    val b=ByteBuffer.allocate(values.size*4).order(ByteOrder.LITTLE_ENDIAN)
    b.asFloatBuffer().put(values)
    File(path).writeBytes(b.array())
}
fun main(args:Array<String>) {
    require(args.size==3)
    val input=readFloats(args[1])
    val output=when(args[0]){
        "encode" -> DrumSepSpectral.encode(input)
        "decode" -> DrumSepSpectral.decode(input)
        else -> error("Unknown operation")
    }
    require(output.all{it.isFinite()})
    writeFloats(args[2],output)
}
