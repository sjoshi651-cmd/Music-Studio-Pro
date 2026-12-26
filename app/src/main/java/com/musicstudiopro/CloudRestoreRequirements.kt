package com.musicstudiopro

import android.content.Context
import com.musicstudiopro.portable.ProjectDriveStorage
import com.musicstudiopro.replacement.InstrumentSynthesis
import com.musicstudiopro.soundpacks.ReservedSoundFonts
import com.musicstudiopro.soundpacks.SoundPackManager
import java.util.concurrent.CancellationException

/** Exact local readiness, independent of the selection checkbox. No user tick
 * can satisfy a required bank/program or a SHA-256 check. */
internal object CloudRestoreRequirements {
    data class Font(val sha:String,val required:List<ProjectDriveStorage.RequiredPreset>,
        val cloudBytes:Long?,val ready:Boolean,val detail:String,val blocked:Boolean=false) {
        val name get()=required.map{it.name}.distinct().joinToString(" / ")
        val presets get()=required.map{it.bank to it.program}.toSet()
        val downloadable get()=!ready && !blocked && cloudBytes!=null && cloudBytes in 12L..SoundPackManager.MAX_BYTES
    }
    data class Report(val exactLocalId:String?,val freeBytes:Long,val downloadBytes:Long?,val fonts:List<Font>) {
        val spaceReady get()=downloadBytes!=null && freeBytes>=downloadBytes
        val canRestore get()=exactLocalId==null && spaceReady && fonts.all{it.ready}
    }
    fun inspect(context:Context,row:ProjectDriveStorage.CatalogEntry,subject:String,cancelled:()->Boolean={false}):Report{
        val grouped=row.requiredPresets.groupBy{it.sha256}
        val synthesis=InstrumentSynthesis(context)
        val registry=ReservedSoundFonts(context)
        val installed=mutableMapOf<String,Set<Pair<Int,Int>>>()
        var scanError:String?=null
        if(grouped.isNotEmpty()){
            try{
                for(file in synthesis.soundFonts(cancelled)){
                    if(cancelled())throw CancellationException()
                    val sha=registry.digest(file,cancelled)
                    if(sha in grouped)installed[sha]=synthesis.presets(file).map{it.bank to it.program}.toSet()
                }
            }catch(e:CancellationException){throw e}
            catch(e:Exception){scanError=e.message?: "SoundFont library could not be checked"}
        }
        val fonts=grouped.map{(sha,required)->
            val expected=required.map{it.bank to it.program}.toSet()
            val found=installed[sha]
            val missing=if(found==null)expected else expected-found
            val bytes=required.first().cloudBytes
            when{
                found!=null && missing.isEmpty()->Font(sha,required,bytes,true,"Exact SHA-256 and all required presets verified.")
                found!=null->Font(sha,required,bytes,false,"Exact SF2 lacks "+missing.joinToString{ "bank ${it.first}, program ${it.second}" }+". This revision needs a corrected preset.",true)
                (ReservedSoundFonts.isReservedDigest(sha) || required.any{com.musicstudiopro.soundpacks.SoundFontPresets.isReservedName(it.name)})->Font(sha,required,bytes,false,"This bank is excluded from standard replacement.",true)
                bytes!=null && bytes !in 12L..SoundPackManager.MAX_BYTES->Font(sha,required,bytes,false,"Required SF2 size is outside the supported Android limit.",true)
                scanError!=null->Font(sha,required,bytes,false,"Library check incomplete: $scanError")
                bytes!=null && bytes in 12L..SoundPackManager.MAX_BYTES->Font(sha,required,bytes,false,"Missing — exact SF2 available in this private cloud revision.")
                else->Font(sha,required,bytes,false,"Missing — select the exact SF2 from your device or Google Drive. No supported SF2 file included in this revision.")
            }
        }
        return Report(ProjectStore(context).exactLocalRevision(subject,row),minOf(context.cacheDir.usableSpace,context.filesDir.usableSpace),row.downloadBytes,fonts)
    }
}
