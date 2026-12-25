package com.musicstudiopro.portable

import java.util.Locale
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.abs

/** One amplitude gain for every fader. Fixed-point units preserve the precise
 * old percentage gains and the new half-dB positions across project saves. */
object VolumeFader {
    const val UNITY=1_000_000
    const val MIN_GAIN=1_000 // minus 60 dB
    const val MAX_GAIN=15_848_932 // +24 dB, rounded to nearest gain unit
    const val MIN_DB=-60
    const val MAX_DB=24
    const val STEPS_PER_DB=2
    const val MAX_PROGRESS=1+(MAX_DB-MIN_DB)*STEPS_PER_DB
    const val UNITY_PROGRESS=1-MIN_DB*STEPS_PER_DB

    fun valid(value:Int)=value==0||value in MIN_GAIN..MAX_GAIN
    fun linear(value:Int):Float {
        require(valid(value))
        return value/UNITY.toFloat()
    }
    fun db(value:Int):Double {
        require(value in MIN_GAIN..MAX_GAIN)
        return 20*log10(value/UNITY.toDouble())
    }
    fun at(progress:Int):Int {
        require(progress in 0..MAX_PROGRESS)
        if(progress==0)return 0
        return (UNITY*10.0.pow((MIN_DB+(progress-1)/STEPS_PER_DB.toDouble())/20)).roundToInt()
            .coerceIn(MIN_GAIN,MAX_GAIN)
    }
    fun progress(value:Int):Int {
        require(valid(value))
        if(value==0)return 0
        return (1+((db(value)-MIN_DB)*STEPS_PER_DB).roundToInt()).coerceIn(1,MAX_PROGRESS)
    }
    fun label(value:Int):String {
        if(value==0)return "Mute"
        val db=db(value)
        return if(abs(db)<0.05)"0.0 dB" else String.format(Locale.ROOT,"%+.1f dB",db)
    }
    // Portable v1 stores gain on a percentage basis. Keep that schema and
    // retain its original integer values exactly; fractional values add
    // sufficient precision for dB controls and are invisible in Android UI.
    fun stored(value:Int):Double {
        require(valid(value))
        return value/10_000.0
    }
    fun fromStored(value:Double):Int {
        require(value.isFinite()&&value in 0.0..stored(MAX_GAIN)){"Invalid saved mixer gain"}
        val scaled=value*10_000
        val rounded=scaled.roundToInt()
        require(abs(scaled-rounded)<=0.00001&&valid(rounded)){"Invalid saved mixer precision"}
        return rounded
    }
}
