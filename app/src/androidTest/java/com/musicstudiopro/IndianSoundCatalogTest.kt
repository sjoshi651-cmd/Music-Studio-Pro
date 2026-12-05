package com.musicstudiopro

import com.musicstudiopro.soundpacks.IndianSoundCatalog
import org.junit.Assert.*
import org.junit.Test

class IndianSoundCatalogTest {
    @Test fun matchesNamedPresetsAndAliases() {
        assertTrue(IndianSoundCatalog.matches("Studio TABLA 01", "Tabla"))
        assertTrue(IndianSoundCatalog.matches("Tambura Drone", "Tanpura"))
        assertTrue(IndianSoundCatalog.matches("Bamboo Flute", "Bansuri"))
        assertTrue(IndianSoundCatalog.matches("Dholki Kit", "Dholak"))
        assertFalse(IndianSoundCatalog.matches("Dholak Kit", "Dhol"))
        assertFalse(IndianSoundCatalog.matches("Unknown preset", "Tabla"))
    }
    @Test fun categoriesAndStylesReferenceCatalog() {
        val names = IndianSoundCatalog.categories.flatMap { it.instruments }.toSet()
        assertEquals(7, IndianSoundCatalog.categories.size)
        assertEquals(7, IndianSoundCatalog.styles.size)
        assertTrue(IndianSoundCatalog.styles.values.flatten().all { it in names })
        assertTrue("Indian Percussion" in IndianSoundCatalog.categoriesFor("Tabla Kit"))
        assertTrue(IndianSoundCatalog.categoriesFor("Unknown preset").isEmpty())
    }
}
