package com.musicstudiopro.soundpacks

import android.content.Context
import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class PresetBrowserRegressionTest {
    @Test fun searchAllBanksSortAndBrowseWithoutLosingCustomPresets() {
        val a=File("/fixture/A.sf2")
        val b=File("/fixture/B.sf2")
        val piano=SoundFontPresets.Preset("Grand Piano",0,0)
        val electric=SoundFontPresets.Preset("Electric Piano",0,4)
        val guitar=SoundFontPresets.Preset("Nylon Guitar",0,24)
        val custom=SoundFontPresets.Preset("Custom Crystal",42,73)
        val entries=listOf(PresetBrowserCatalog.Entry(a,piano,300,100),
            PresetBrowserCatalog.Entry(b,electric,100,200),
            PresetBrowserCatalog.Entry(a,guitar,300,100),
            PresetBrowserCatalog.Entry(b,custom,100,200))
        assertEquals(setOf(a,b),PresetBrowserCatalog.filter(entries,"PIANO").map {it.file}.toSet())
        assertEquals(listOf("Electric Piano","Grand Piano"),PresetBrowserCatalog.filter(entries,"piano").map {it.preset.name})
        assertEquals(listOf("Grand Piano","Electric Piano"),PresetBrowserCatalog.filter(entries,"piano",sort=PresetBrowserCatalog.Sort.NAME_DESC).map {it.preset.name})
        assertEquals(b,PresetBrowserCatalog.filter(entries,"",category="Piano",sort=PresetBrowserCatalog.Sort.DATE_DESC).first().file)
        assertEquals(a,PresetBrowserCatalog.filter(entries,"",category="Piano",sort=PresetBrowserCatalog.Sort.DATE_ASC).first().file)
        assertEquals(a,PresetBrowserCatalog.filter(entries,"piano",sort=PresetBrowserCatalog.Sort.SIZE_DESC).first().file)
        assertEquals(b,PresetBrowserCatalog.filter(entries,"piano",sort=PresetBrowserCatalog.Sort.SIZE_ASC).first().file)
        assertEquals(listOf(guitar),PresetBrowserCatalog.filter(entries,"guitar").map {it.preset})
        assertEquals(listOf(custom),PresetBrowserCatalog.filter(entries,"",category="Custom Crystal").map {it.preset})
        assertTrue("Tabla" in PresetBrowserCatalog.categories(entries))
        assertTrue("Custom Crystal" in PresetBrowserCatalog.categories(entries))
        assertEquals("🎹",InstrumentLabels.icon("piano"))
        assertEquals("🎸",InstrumentLabels.icon("guitar"))
        assertEquals("🎻",InstrumentLabels.icon("violin"))
        assertEquals("🪘",InstrumentLabels.icon("tabla"))
        assertEquals(4,entries.map{it.identity}.distinct().size)
    }

    @Test fun fallbackIconsLastAcrossSortsAndEndlessBatches() {
        val fonts=(0 until 4).map {File("/fixture/Bank"+it+".sf2")}
        val entries=(0 until 127).map { i ->
            val name=when(i%4){0->"Piano "+i;1->"Guitar "+i;2->"Custom Crystal "+i;else->"Clarinet "+i}
            PresetBrowserCatalog.Entry(fonts[i%4],SoundFontPresets.Preset(name,42,i),1000L-i,500L+i)
        }
        for(sort in PresetBrowserCatalog.Sort.values()) {
            val ordered=PresetBrowserCatalog.filter(entries,"",sort=sort)
            assertEquals(entries.map {it.identity}.toSet(),ordered.map {it.identity}.toSet())
            val firstFallback=ordered.indexOfFirst {it.icon==InstrumentLabels.FALLBACK_ICON}
            assertTrue(firstFallback>0)
            assertTrue(ordered.drop(firstFallback).all {it.icon==InstrumentLabels.FALLBACK_ICON})
            assertTrue(ordered.take(firstFallback).none {it.icon==InstrumentLabels.FALLBACK_ICON})
            val streamed=mutableListOf<PresetBrowserCatalog.Entry>()
            var shown=0
            while(shown<ordered.size) {
                val next=PresetBrowserCatalog.nextVisibleCount(ordered.size,shown,shown-1)
                assertTrue(next>shown && next-shown<=PresetBrowserCatalog.BATCH_SIZE)
                streamed.addAll(ordered.subList(shown,next));shown=next
            }
            assertEquals(ordered,streamed)
            assertEquals(shown,PresetBrowserCatalog.nextVisibleCount(ordered.size,shown,shown-1))
        }
        val categories=PresetBrowserCatalog.categories(entries)
        val firstFallback=categories.indexOfFirst {InstrumentLabels.iconForCategory(it)==InstrumentLabels.FALLBACK_ICON}
        assertTrue(firstFallback>0)
        assertTrue(categories.drop(firstFallback).all {InstrumentLabels.iconForCategory(it)==InstrumentLabels.FALLBACK_ICON})
        assertTrue("Custom Crystal 2" in categories)
        assertEquals(30,PresetBrowserCatalog.nextVisibleCount(127,30,5))
        assertEquals(60,PresetBrowserCatalog.nextVisibleCount(127,30,25))
        assertEquals(0,PresetBrowserCatalog.nextVisibleCount(0,0,-1))
        val filtered=PresetBrowserCatalog.filter(entries,"piano",category="Piano")
        assertTrue(filtered.isNotEmpty() && filtered.all {it.category=="Piano"})
    }

    @Test fun namedFileAndFolderImportsPreserveSourceAndReservedIdentity() {
        val target=InstrumentationRegistry.getInstrumentation().targetContext
        val prefix="sf-browser-"+UUID.randomUUID()
        val dir=File(target.cacheDir,prefix).apply {check(mkdirs())}
        val context=object:ContextWrapper(target) {
            override fun getFilesDir():File=dir
            override fun getExternalFilesDirs(type:String?):Array<File> = emptyArray()
            override fun getSharedPreferences(name:String,mode:Int)=target.getSharedPreferences("$prefix-$name",mode)
        }
        try {
            val manager=SoundPackManager(context)
            val header=byteArrayOf(82,73,70,70,4,0,0,0,115,102,98,107)
            val source=File(dir,"original.sf2").apply {writeBytes(header)}
            val renamed=source.inputStream().use {manager.importNamed(it,source.name,"Concert Piano.sf2")}
            assertEquals("Concert Piano.sf2",renamed.name)
            val folder=manager.createImportFolder("My Instruments")
            val sub=manager.createImportSubfolder(folder,"Keys")
            val first=source.inputStream().use {manager.importNamed(it,"Grand.sf2","Grand.sf2",folder)}
            val second=source.inputStream().use {manager.importNamed(it,"Grand.sf2","Grand.sf2",sub)}
            assertEquals("My Instruments/Grand.sf2",manager.displayName(first))
            assertEquals("My Instruments/Keys/Grand.sf2",manager.displayName(second))
            assertEquals(setOf(renamed,first,second),manager.installed().toSet())
            assertTrue(runCatching {manager.createImportFolder("../outside")}.isFailure)
            assertTrue(runCatching {manager.importNamed(header.inputStream(),"Grand.sf2","Grand.sf2",folder)}.isFailure)
            val reserved=manager.importNamed((header+byteArrayOf(1,2,3)).inputStream(),"SSCANINDIA.sf2","Indian bank",folder)
            assertTrue(SoundFontPresets.isReservedName(reserved.name))
            assertFalse(ReservedSoundFonts(context).allows(reserved))
            assertArrayEquals(header,source.readBytes())
            assertEquals(first.name,manager.uninstall(first))
            assertTrue(second.exists())
        } finally {
            dir.deleteRecursively()
            target.deleteSharedPreferences("$prefix-model-storage")
            target.deleteSharedPreferences("$prefix-reserved-soundfont-identities")
        }
    }
}
