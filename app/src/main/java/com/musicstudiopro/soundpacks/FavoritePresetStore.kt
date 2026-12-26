package com.musicstudiopro.soundpacks

import android.content.Context
import java.io.File
import java.util.Base64

/** App-wide, private, independent of project selections. Keys include the bank,
 * program and preset name, so identical labels in different fonts do not alias. */
internal class FavoritePresetStore(context:Context) {
    private val prefs=context.getSharedPreferences("favorite-presets-v1",Context.MODE_PRIVATE)
    fun keys():Set<String> = synchronized(lock) {prefs.getStringSet("keys",emptySet()).orEmpty().toSet()}
    fun toggle(key:String):Set<String> = synchronized(lock) {
        val next=keys().toMutableSet()
        if(!next.add(key))next.remove(key)
        check(prefs.edit().putStringSet("keys",next).commit()) {"Cannot save favorite presets"}
        next.toSet()
    }
    fun renamed(old:File,new:File) = synchronized(lock) {
        val oldPrefix=prefix(old)
        val newPrefix=prefix(new)
        val next=keys().map{if(it.startsWith(oldPrefix)) newPrefix+it.removePrefix(oldPrefix) else it}.toSet()
        check(prefs.edit().putStringSet("keys",next).commit()) {"Cannot migrate favorite presets"}
    }
    fun removed(file:File) = synchronized(lock) {
        val next=keys().filterNot{it.startsWith(prefix(file))}.toSet()
        check(prefs.edit().putStringSet("keys",next).commit()) {"Cannot remove favorite presets"}
    }
    companion object {
        private val lock=Any()
        private fun encode(value:String)=Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray(Charsets.UTF_8))
        private fun prefix(file:File)=encode(file.absoluteFile.normalize().path)+":"
        fun key(file:File,bank:Int,program:Int,name:String)=prefix(file)+"$bank:$program:"+encode(name)
    }
}
