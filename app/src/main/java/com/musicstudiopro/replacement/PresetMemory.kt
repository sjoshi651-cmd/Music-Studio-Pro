package com.musicstudiopro.replacement

import com.musicstudiopro.soundpacks.SoundFontPresets
import org.json.JSONObject
import java.io.File

/** A project-local UI default, not an applied replacement or a preview approval. */
internal object PresetMemory {
    fun encode(value:ReplacementSession.Instrument?):JSONObject? = value?.let {
        JSONObject().put("font",it.soundFontId).put("bank",it.bank).put("program",it.program)
    }
    fun decode(value:JSONObject?):ReplacementSession.Instrument? = value?.let {
        ReplacementSession.Instrument(it.getString("font"),it.getInt("bank"),it.getInt("program"))
    }
    fun checkedIndex(file:File,presets:List<SoundFontPresets.Preset>,last:ReplacementSession.Instrument?):Int =
        if(last==null || file.absolutePath!=last.soundFontId) -1
        else presets.indexOfFirst { it.bank==last.bank && it.program==last.program }
    fun rememberedFont(fonts:List<Pair<File,List<SoundFontPresets.Preset>>>,last:ReplacementSession.Instrument?):Int =
        fonts.indexOfFirst { (file,presets) -> checkedIndex(file,presets,last)>=0 }
}
