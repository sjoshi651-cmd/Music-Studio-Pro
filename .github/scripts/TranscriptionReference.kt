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
    require(args.size>=3)
    val input=readFloats(args[1])
    when(args[0]) {
        "resample" -> {
            val values=ArrayList<Float>()
            val r=BasicPitchEngine.Resampler(args[3].toInt(),args[4].toInt()){values.add(it)}
            input.forEach{r.accept(it)};r.finish()
            writeFloats(args[2],values.toFloatArray())
        }
        "decode" -> {
            require(input.size%440==0)
            val d=BasicPitchEngine.NoteDecoder()
            for(i in 0 until input.size/440){
                val s=i*440
                d.accept(i.toLong(),input.copyOfRange(s,s+88),input.copyOfRange(s+88,s+176),input.copyOfRange(s+176,s+440))
            }
            val notes=d.finish(args[3].toDouble())
            File(args[2]).writeText(notes.joinToString("\n"){listOf(it.start,it.end,it.pitch,it.velocity,it.bends.joinToString(",")).joinToString("\t")})
        }
        else -> error("Unknown operation")
    }
}
